//! Pure-Rust GGUF (v2/v3) quantized Llama causal Transformer inference engine
//! with an incremental KV cache. `tap_lm.rs` decodes taps with it.
//!
//! Supports `F32`, `F16`, `Q8_0`, and `Q4_0` weights (compatible with tiny ~15-40M
//! English keyboard GGUF models such as FUTO's Llama-arch English LM or custom
//! distilled models from `training/distill_lm.py`).

use std::borrow::Cow;
use std::collections::HashMap;
use std::io::Write;
use std::path::Path;

use crate::mmap::MappedBytes;

mod batch;
mod kernels;

use batch::{Scratch, Tree};
pub(crate) use batch::{After, Branch, TREES, TREE_SLOTS};
use kernels::Isa;
#[cfg(all(test, target_arch = "aarch64"))]
pub(crate) use kernels::matvec_q8_0_sdot_4x;

const GGUF_MAGIC: &[u8; 4] = b"GGUF";
/// ggml tensors have at most 4 dimensions.
const MAX_TENSOR_DIMS: usize = 4;
/// Nested metadata arrays are skipped recursively; real files nest at most once.
const MAX_ARRAY_DEPTH: u32 = 4;
/// A keyboard-sized model needs a few MB. Refusing more keeps a corrupt header from aborting the
/// process on a failed allocation.
const MAX_KV_CACHE_BYTES: usize = 256 << 20;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum GgmlType {
    F32 = 0,
    F16 = 1,
    Q4_0 = 2,
    Q8_0 = 8,
    /// Q8_0 with every four rows stored as one (`kernels::pack`). Not a ggml type: other programs
    /// refuse a file with it instead of reading nonsense.
    Packed8 = 1008,
}

impl GgmlType {
    fn from_u32(v: u32) -> Option<Self> {
        match v {
            0 => Some(Self::F32),
            1 => Some(Self::F16),
            2 => Some(Self::Q4_0),
            8 => Some(Self::Q8_0),
            1008 => Some(Self::Packed8),
            _ => None,
        }
    }

    fn byte_size(self, n_elems: usize) -> usize {
        match self {
            Self::F32 => n_elems.saturating_mul(4),
            Self::F16 => n_elems.saturating_mul(2),
            Self::Q4_0 => (n_elems / 32).saturating_mul(18),
            Self::Q8_0 | Self::Packed8 => (n_elems / 32).saturating_mul(34),
        }
    }
}

#[derive(Debug, Clone)]
struct TensorView {
    ggml_type: GgmlType,
    dims: Vec<usize>,
    offset: usize,
    nbytes: usize,
    /// Where the file says which type this is.
    type_at: usize,
}

#[derive(Debug, Clone)]
struct LlamaConfig {
    vocab_size: usize,
    dim: usize,
    hidden_dim: usize,
    n_layers: usize,
    n_heads: usize,
    n_kv_heads: usize,
    max_seq_len: usize,
    rms_eps: f32,
    bos_token_id: usize,
}

#[derive(Debug, Clone)]
struct LayerTensors {
    attn_norm: Vec<f32>,
    ffn_norm: Vec<f32>,
    attn_q: TensorView,
    attn_k: TensorView,
    attn_v: TensorView,
    attn_output: TensorView,
    ffn_gate: TensorView,
    ffn_up: TensorView,
    ffn_down: TensorView,
}

/// Why a call that runs the network returned no result.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Halt {
    /// The caller's `stop` closure fired. Asking again continues with the steps already done.
    Stopped,
    /// The request cannot be answered. Repeating it unchanged fails again.
    Failed(&'static str),
}

/// Input for one KV slot: a vocabulary token, or a blend of letter embeddings standing for one tap.
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Slot {
    Token(usize),
    Mix(CharMix),
}

/// Up to four letters (`0..26`) with weights summing to 1; unused entries have weight 0.
#[derive(Debug, Clone, Copy, PartialEq, Default)]
pub struct CharMix {
    pub letters: [u8; 4],
    pub weights: [f32; 4],
}

/// Token ids of the tap-decoding protocol (see `tap_lm.rs`).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct TapTokens {
    /// Start of the tap section.
    pub xbu: usize,
    /// End of the taps, start of the word.
    pub xbc: usize,
    /// End of the word.
    pub xec: usize,
    /// The bare U+2581 token.
    pub space: usize,
    /// `<CHAR_A>`..`<CHAR_Z>`.
    pub chars: [usize; 26],
}

/// KV slots available to tap-decoding models, whatever `llama.context_length` says: RoPE has no
/// table to run out of, and 144 context characters + 40 taps + a 10-token word must fit.
const TAP_SEQ_LEN: usize = 256;

/// Incremental KV-cached Llama Transformer loaded from GGUF (zero-copy `mmap` backed!).
pub struct GgufTransformerLm {
    data: MappedBytes,
    tensor_data_offset: usize,
    token_embd: TensorView,
    output_weight: TensorView,
    output_norm: Vec<f32>,
    layers: Vec<LayerTensors>,
    cfg: LlamaConfig,
    /// Embedded SentencePiece model.
    spm: Option<SpmTokenizer>,
    /// Token texts by id.
    pieces: Vec<String>,
    /// `Ok` when the model can decode taps, otherwise why it cannot.
    tap: Result<TapTokens, String>,
    /// Dequantised `<CHAR_x>` embedding rows `[26 * dim]` (empty unless `tap` is `Ok`).
    char_embd: Vec<f32>,
    /// Transformer steps run since load.
    forwards: u64,
    passes: u64,
    isa: Isa,
    /// Precomputed RoPE `cos` & `sin` tables `[max_seq_len * (head_dim / 2)]` (0 trig calls per token!).
    rope_cos: Vec<f32>,
    rope_sin: Vec<f32>,

    // Persistent incremental F16 KV-cache across typing context (50% less RAM & memory bandwidth!):
    // `max_seq_len` slots for the text (the trunk), then `TREE_SLOTS` for each tree (`batch.rs`).
    cached: Vec<Slot>,
    k_cache: Vec<Vec<u16>>, // [layer][slot * kv_dim] IEEE-754 binary16
    v_cache: Vec<Vec<u16>>, // [layer][slot * kv_dim] IEEE-754 binary16
    trees: [Tree; TREES],
    /// See `mark_tokens`.
    marked: Vec<usize>,
    cached_hidden: Vec<f32>, // Final RMSNorm'd hidden state after `cached`
    has_cached_hidden: bool,

    scratch: Scratch,
}

impl std::fmt::Debug for GgufTransformerLm {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("GgufTransformerLm")
            .field("vocab_size", &self.cfg.vocab_size)
            .field("dim", &self.cfg.dim)
            .field("n_layers", &self.cfg.n_layers)
            .field("isa", &self.isa)
            .field("cached_len", &self.cached.len())
            .finish()
    }
}

impl GgufTransformerLm {
    /// Load a GGUF file. One that `pack_file` has seen is only mapped; the matrices of any other are
    /// packed in memory, which takes as much private memory as the file is long.
    pub fn load_file<P: AsRef<Path>>(path: P) -> Result<Self, String> {
        let data = MappedBytes::map_file(path)?;
        Self::from_mapped(data)
    }

    pub fn from_bytes(data: Vec<u8>) -> Result<Self, String> {
        Self::from_mapped(MappedBytes::Owned(data))
    }

    pub fn from_mapped(data: MappedBytes) -> Result<Self, String> {
        let mut lm = Self::parse(data)?;
        lm.pack();
        Ok(lm)
    }

    /// Rewrite a model file with its Q8_0 matrices packed, the way the kernels read them. Do this
    /// once after the file was downloaded or imported, and check its digest before. The size stays
    /// the same. The old file is replaced at the end, so a crash leaves one or the other. Returns
    /// whether there was anything to do.
    pub fn pack_file<P: AsRef<Path>>(path: P) -> Result<bool, String> {
        let path = path.as_ref();
        let mut lm = Self::parse(MappedBytes::map_file(path)?)?;
        if !lm.pack() {
            return Ok(false);
        }
        let mut name = path.as_os_str().to_owned();
        name.push(".packing");
        let new = Path::new(&name);
        let written = std::fs::File::create(new)
            .and_then(|mut f| f.write_all(&lm.data).and_then(|()| f.sync_all()))
            .and_then(|()| std::fs::rename(new, path));
        written.map(|()| true).map_err(|e| {
            let _ = std::fs::remove_file(new);
            format!("failed to write the packed model: {e}")
        })
    }

    /// Pack all matrices that are plain Q8_0. False if there are none.
    fn pack(&mut self) -> bool {
        let matrices = self.layers.iter_mut().flat_map(|l| {
            let LayerTensors { attn_q, attn_k, attn_v, attn_output, ffn_gate, ffn_up, ffn_down, .. } = l;
            [attn_q, attn_k, attn_v, attn_output, ffn_gate, ffn_up, ffn_down]
        });
        let plain: Vec<&mut TensorView> = [&mut self.token_embd, &mut self.output_weight]
            .into_iter()
            .chain(matrices)
            .filter(|m| m.ggml_type == GgmlType::Q8_0)
            .collect();
        if plain.is_empty() {
            return false;
        }
        let mut data = match &mut self.data {
            MappedBytes::Owned(data) => std::mem::take(data),
            #[allow(unreachable_patterns)] // where files cannot be mapped
            mapped => mapped.to_vec(),
        };
        for m in plain {
            m.ggml_type = GgmlType::Packed8;
            let kind = (GgmlType::Packed8 as u32).to_le_bytes();
            // The embedding can be the output matrix too.
            if data[m.type_at..][..4] != kind {
                data[m.type_at..][..4].copy_from_slice(&kind);
                let start = self.tensor_data_offset + m.offset;
                kernels::pack(&mut data[start..start + m.nbytes], m.dims[0]);
            }
        }
        self.data = MappedBytes::Owned(data);
        true
    }

    fn parse(data: MappedBytes) -> Result<Self, String> {
        if data.len() < 24 || &data[0..4] != GGUF_MAGIC {
            return Err("invalid GGUF magic".into());
        }
        let mut r = BinReader::new(&data);
        r.pos = 4;
        let version = r.u32()?;
        if version < 2 || version > 3 {
            return Err(format!("unsupported GGUF version {version}"));
        }
        let tensor_count = r.u64()? as usize;
        let kv_count = r.u64()? as usize;

        let mut kv_u32: HashMap<String, u32> = HashMap::new();
        let mut kv_f32: HashMap<String, f32> = HashMap::new();
        let mut kv_str: HashMap<String, String> = HashMap::new();
        let mut spm_proto: Option<&[u8]> = None;
        let mut tokens: Vec<String> = Vec::new();
        let mut scores: Vec<f32> = Vec::new();
        let mut alignment: usize = 32;

        for _ in 0..kv_count {
            let key = r.gguf_str()?;
            let vtype = r.u32()?;
            match vtype {
                4 => {
                    let v = r.u32()?;
                    if key == "general.alignment" {
                        alignment = (v as usize).max(1);
                    }
                    kv_u32.insert(key, v);
                }
                5 => {
                    let v = r.i32()?;
                    if v >= 0 {
                        kv_u32.insert(key, v as u32);
                    }
                }
                6 => {
                    let v = r.f32()?;
                    kv_f32.insert(key, v);
                }
                10 => {
                    let v = r.u64()?;
                    kv_u32.insert(key, v.min(u32::MAX as u64) as u32);
                }
                8 if key.starts_with("keyboardlm.") || key.starts_with("llama.") => {
                    let v = r.gguf_str()?;
                    kv_str.insert(key, v);
                }
                9 => {
                    // Array
                    let elem_type = r.u32()?;
                    let len = r.u64()? as usize;
                    if key == "tokenizer.ggml.tokens" && elem_type == 8 {
                        tokens.reserve(len.min(262_144));
                        for _ in 0..len {
                            tokens.push(r.gguf_str()?);
                        }
                    } else if key == "tokenizer.ggml.scores" && elem_type == 6 {
                        scores.reserve(len.min(262_144));
                        for _ in 0..len {
                            scores.push(r.f32()?);
                        }
                    } else if key == "keyboardlm.ext_tokenizer_data" && elem_type <= 1 {
                        spm_proto = Some(r.bytes(len)?);
                    } else {
                        for _ in 0..len {
                            r.skip_gguf_value(elem_type, 1)?;
                        }
                    }
                }
                other => {
                    r.skip_gguf_value(other, 0)?;
                }
            }
        }

        let mut tensors = HashMap::with_capacity(tensor_count.min(4096));
        for _ in 0..tensor_count {
            let name = r.gguf_str()?;
            let n_dims = r.u32()? as usize;
            if n_dims > MAX_TENSOR_DIMS {
                return Err(format!("tensor '{name}' has {n_dims} dimensions"));
            }
            let mut dims = Vec::with_capacity(n_dims);
            let mut n_elems = 1usize;
            for _ in 0..n_dims {
                let d = r.u64()? as usize;
                dims.push(d);
                n_elems = n_elems.saturating_mul(d);
            }
            let type_at = r.pos;
            let raw_type = r.u32()?;
            let offset = r.u64()? as usize;
            let ggml_type = GgmlType::from_u32(raw_type).ok_or_else(|| {
                format!("unsupported GGUF tensor quantization type {raw_type} for '{name}' (supported: F32, F16, Q8_0, Q4_0)")
            })?;
            let nbytes = ggml_type.byte_size(n_elems);
            tensors.insert(
                name,
                TensorView {
                    ggml_type,
                    dims,
                    offset,
                    nbytes,
                    type_at,
                },
            );
        }

        let tensor_data_offset = r
            .pos
            .checked_add(alignment - 1)
            .map(|v| (v / alignment) * alignment)
            .ok_or("GGUF alignment overflow")?;

        let dim = kv_u32
            .get("llama.embedding_length")
            .copied()
            .ok_or("missing llama.embedding_length")? as usize;
        let hidden_dim = kv_u32
            .get("llama.feed_forward_length")
            .copied()
            .ok_or("missing llama.feed_forward_length")? as usize;
        let n_layers = kv_u32
            .get("llama.block_count")
            .copied()
            .ok_or("missing llama.block_count")? as usize;
        let n_heads = kv_u32
            .get("llama.attention.head_count")
            .copied()
            .ok_or("missing llama.attention.head_count")? as usize;
        let n_kv_heads = kv_u32
            .get("llama.attention.head_count_kv")
            .copied()
            .unwrap_or(n_heads as u32) as usize;
        if dim == 0
            || hidden_dim == 0
            || n_layers == 0
            || n_heads == 0
            || n_kv_heads == 0
            || dim % n_heads != 0
            || n_heads % n_kv_heads != 0
        {
            return Err("invalid llama attention/dimension config in GGUF".into());
        }
        let head_dim = dim / n_heads;
        if head_dim < 2 || head_dim % 2 != 0 {
            return Err("head_dim must be even and >= 2 for RoPE".into());
        }

        if let Some(&n_rot) = kv_u32.get("llama.rope.dimension_count") {
            if n_rot as usize != head_dim {
                return Err(format!("llama.rope.dimension_count is {n_rot}, expected {head_dim}"));
            }
        }

        // The embedded SentencePiece model is authoritative: its ids are what the network saw. If it
        // cannot be read, context re-ranking still works on `tokenizer.ggml.tokens`; only tap
        // decoding needs the exact ids.
        let spm = match kv_str.get("keyboardlm.ext_tokenizer_type").map(String::as_str) {
            Some("sentencepiece") => spm_proto
                .ok_or_else(|| "missing keyboardlm.ext_tokenizer_data".to_string())
                .and_then(SpmTokenizer::from_proto),
            _ => Err("model embeds no SentencePiece tokenizer".to_string()),
        };
        if let Ok(spm) = &spm {
            tokens = spm.pieces.iter().map(|p| p.text.clone()).collect();
        }

        let features: Vec<&str> = kv_str
            .get("keyboardlm.features")
            .map(|f| f.split_ascii_whitespace().collect())
            .unwrap_or_default();
        let wants_taps = ["xbu_char_autocorrect_v1", "char_embed_mixing_v1"]
            .iter()
            .all(|f| features.contains(f));

        let mut max_seq_len = (kv_u32
            .get("llama.context_length")
            .copied()
            .unwrap_or(128) as usize)
            .clamp(8, 256); // Cap KV memory for mobile IME RAM budget!
        if wants_taps {
            max_seq_len = TAP_SEQ_LEN;
        }
        let rms_eps = kv_f32
            .get("llama.attention.layer_norm_rms_epsilon")
            .copied()
            .unwrap_or(1e-5);
        let rope_theta = kv_f32
            .get("llama.rope.freq_base")
            .copied()
            .unwrap_or(10_000.0);
        // Linear RoPE scaling divides positions by the factor. NTK/YaRN variants are not implemented.
        let rope_factor = kv_f32
            .get("llama.rope.scaling.factor")
            .or_else(|| kv_f32.get("llama.rope.scale_linear"))
            .copied()
            .filter(|f| f.is_finite() && *f > 0.0)
            .unwrap_or(1.0);
        let rope_scaling = kv_str.get("llama.rope.scaling.type").map(String::as_str);
        let rope_supported = matches!(rope_scaling, None | Some("none") | Some("linear"));
        let rope_factor = if rope_supported && rope_scaling != Some("none") {
            rope_factor
        } else {
            1.0
        };
        // The tap protocol fixes `<s>` at 1 whatever the GGUF says.
        let bos_token_id = kv_u32
            .get("tokenizer.ggml.bos_token_id")
            .copied()
            .filter(|_| !wants_taps)
            .unwrap_or(1) as usize;
        let vocab_size = if !tokens.is_empty() {
            tokens.len()
        } else {
            tensors
                .get("token_embd.weight")
                .and_then(|t| t.dims.get(1).copied())
                .ok_or("cannot determine vocab_size")?
        };

        // Validate every tensor slice fits inside `data` and pre-resolve per-layer views/norms
        // so inference performs zero HashMap lookups or format! allocations!
        let get_view = |name: &str| -> Result<TensorView, String> {
            let tv = tensors
                .get(name)
                .cloned()
                .ok_or_else(|| format!("missing required GGUF tensor '{name}'"))?;
            let end = tensor_data_offset
                .checked_add(tv.offset)
                .and_then(|s| s.checked_add(tv.nbytes))
                .ok_or_else(|| format!("tensor '{name}' offset overflow"))?;
            if end > data.len() {
                return Err(format!("tensor '{name}' exceeds file bounds"));
            }
            Ok(tv)
        };
        // `dims` are GGUF order: row length first.
        let get_matrix = |name: &str, cols: usize, rows: usize| -> Result<TensorView, String> {
            let tv = get_view(name)?;
            let quantised = matches!(tv.ggml_type, GgmlType::Q4_0 | GgmlType::Q8_0 | GgmlType::Packed8);
            if tv.dims != [cols, rows] || (quantised && cols % 32 != 0) {
                return Err(format!("tensor '{name}' is {:?}, expected [{cols}, {rows}]", tv.dims));
            }
            Ok(tv)
        };
        let load_norm = |name: &str| -> Result<Vec<f32>, String> {
            let tv = get_view(name)?;
            let slice = &data[tensor_data_offset + tv.offset..tensor_data_offset + tv.offset + tv.nbytes];
            let vec = decode_f32_or_f16(&tv, slice)
                .ok_or_else(|| format!("norm tensor '{name}' must be F32 or F16"))?;
            if vec.len() != dim {
                return Err(format!("norm tensor '{name}' length mismatch"));
            }
            Ok(vec)
        };

        let vocab_rows = tensors
            .get("token_embd.weight")
            .and_then(|t| t.dims.get(1).copied())
            .ok_or("missing token_embd.weight")?;
        let token_embd = get_matrix("token_embd.weight", dim, vocab_rows)?;
        let output_weight = if tensors.contains_key("output.weight") {
            get_matrix("output.weight", dim, vocab_rows)?
        } else {
            token_embd.clone()
        };
        let output_norm = load_norm("output_norm.weight")?;

        let kv_dim = head_dim * n_kv_heads;
        // Every layer needs its own tensors, so a larger count cannot be satisfied anyway.
        if n_layers > tensors.len() {
            return Err("llama.block_count exceeds tensor count".into());
        }
        if n_layers
            .saturating_mul(max_seq_len)
            .saturating_mul(kv_dim)
            .saturating_mul(4)
            > MAX_KV_CACHE_BYTES
        {
            return Err("GGUF model is too large for the KV cache budget".into());
        }
        let mut layers = Vec::with_capacity(n_layers);
        for l in 0..n_layers {
            layers.push(LayerTensors {
                attn_norm: load_norm(&format!("blk.{l}.attn_norm.weight"))?,
                ffn_norm: load_norm(&format!("blk.{l}.ffn_norm.weight"))?,
                attn_q: get_matrix(&format!("blk.{l}.attn_q.weight"), dim, dim)?,
                attn_k: get_matrix(&format!("blk.{l}.attn_k.weight"), dim, kv_dim)?,
                attn_v: get_matrix(&format!("blk.{l}.attn_v.weight"), dim, kv_dim)?,
                attn_output: get_matrix(&format!("blk.{l}.attn_output.weight"), dim, dim)?,
                ffn_gate: get_matrix(&format!("blk.{l}.ffn_gate.weight"), dim, hidden_dim)?,
                ffn_up: get_matrix(&format!("blk.{l}.ffn_up.weight"), dim, hidden_dim)?,
                ffn_down: get_matrix(&format!("blk.{l}.ffn_down.weight"), hidden_dim, dim)?,
            });
        }

        // Zeroed pages take no memory until they are written.
        let cache_slots = max_seq_len + TREES * TREE_SLOTS;
        let k_cache = (0..n_layers)
            .map(|_| vec![0u16; cache_slots * kv_dim])
            .collect();
        let v_cache = (0..n_layers)
            .map(|_| vec![0u16; cache_slots * kv_dim])
            .collect();

        // Precompute RoPE `cos`/`sin` tables ONCE at load time (~16 KB, eliminates all per-token trig!).
        let rope_half = head_dim / 2;
        let mut rope_cos = vec![0.0_f32; max_seq_len * rope_half];
        let mut rope_sin = vec![0.0_f32; max_seq_len * rope_half];
        let freqs: Vec<f32> = (0..rope_half)
            .map(|i| 1.0 / rope_theta.powf(((i * 2) as f32) / (head_dim as f32)))
            .collect();
        for pos in 0..max_seq_len {
            let base = pos * rope_half;
            let pf = pos as f32;
            for i in 0..rope_half {
                let (s, c) = (pf / rope_factor * freqs[i]).sin_cos();
                rope_cos[base + i] = c;
                rope_sin[base + i] = s;
            }
        }

        // Tap decoding is only offered when the whole protocol is known to be reproduced exactly.
        let tap = resolve_tap_tokens(&features, spm.as_ref().map_err(String::as_str), vocab_rows).and_then(|t| {
            if !rope_supported {
                return Err(format!("unsupported RoPE scaling {:?}", rope_scaling.unwrap_or("")));
            }
            // Biases, RoPE frequency tables or extra norms would be silently ignored below.
            let known = |n: &str| match n.strip_prefix("blk.").and_then(|r| r.split_once('.')) {
                Some((_, part)) => matches!(
                    part,
                    "attn_norm.weight" | "attn_q.weight" | "attn_k.weight" | "attn_v.weight"
                        | "attn_output.weight" | "ffn_norm.weight" | "ffn_gate.weight"
                        | "ffn_up.weight" | "ffn_down.weight"
                ),
                None => matches!(n, "token_embd.weight" | "output.weight" | "output_norm.weight"),
            };
            match tensors.keys().find(|n| !known(n)) {
                Some(n) => Err(format!("unexpected tensor '{n}'")),
                None => Ok(t),
            }
        });
        let mut char_embd = Vec::new();
        if let Ok(t) = &tap {
            char_embd = vec![0.0_f32; 26 * dim];
            for (row, &tid) in char_embd.chunks_exact_mut(dim).zip(&t.chars) {
                if !read_embedding_row_into(&data, tensor_data_offset, &token_embd, tid, row) {
                    return Err("cannot read letter embeddings".into());
                }
            }
        }

        Ok(Self {
            data,
            tensor_data_offset,
            token_embd,
            output_weight,
            output_norm,
            layers,
            cfg: LlamaConfig {
                vocab_size,
                dim,
                hidden_dim,
                n_layers,
                n_heads,
                n_kv_heads,
                max_seq_len,
                rms_eps,
                bos_token_id,
            },
            spm: spm.ok(),
            pieces: tokens,
            tap,
            char_embd,
            forwards: 0,
            passes: 0,
            isa: Isa::detect(),
            rope_cos,
            rope_sin,
            cached: Vec::with_capacity(max_seq_len),
            k_cache,
            v_cache,
            trees: Default::default(),
            marked: Vec::new(),
            cached_hidden: vec![0.0_f32; dim],
            has_cached_hidden: false,
            scratch: Scratch::default(),
        })
    }

    pub fn vocab_size(&self) -> usize {
        self.cfg.vocab_size
    }

    /// Token ids of the tap protocol, or why this model cannot decode taps.
    pub fn tap_tokens(&self) -> Result<&TapTokens, &str> {
        self.tap.as_ref().map_err(String::as_str)
    }

    pub fn supports_tap_decoding(&self) -> bool {
        self.tap.is_ok()
    }

    /// Token texts by id; may be shorter than `n_logits()` when the matrices are padded.
    pub fn pieces(&self) -> &[String] {
        &self.pieces
    }

    pub fn n_logits(&self) -> usize {
        self.output_weight.dims[1]
    }

    pub fn bos_token(&self) -> usize {
        self.cfg.bos_token_id
    }

    /// Transformer steps run since load.
    pub fn forward_count(&self) -> u64 {
        self.forwards
    }

    /// Number of KV slots available.
    pub fn max_slots(&self) -> usize {
        self.cfg.max_seq_len
    }

    /// Make the KV cache hold exactly `want`, reusing the longest shared prefix.
    ///
    /// With `need_hidden` the hidden state after the last slot is valid too, which can cost one
    /// repeated step. `stop` is polled before every layer; whatever ends the call early, whole
    /// batches finished so far stay valid and a later call continues from there.
    pub fn sync_slots(
        &mut self,
        want: &[Slot],
        need_hidden: bool,
        stop: &dyn Fn() -> bool,
    ) -> Result<(), Halt> {
        let mut common = self.shared_slots(want);
        let complete = common == want.len();
        if complete && need_hidden && !(self.cached.len() == common && self.has_cached_hidden) {
            common = common.saturating_sub(1);
        }
        self.truncate_slots(common);
        self.run_batches(&want[common..], &[], need_hidden, stop)
    }

    /// Drop KV slots from `len` on, and the trees that follow them.
    pub fn truncate_slots(&mut self, len: usize) {
        if len < self.cached.len() {
            self.cached.truncate(len);
            self.has_cached_hidden = false;
        }
        (0..TREES).for_each(|t| self.check_tree(t));
    }

    /// Weighted sum of `<CHAR_x>` embedding rows into the zeroed `x`.
    fn embed_mix(&self, mix: &CharMix, x: &mut [f32]) -> bool {
        let dim = self.cfg.dim;
        let mut used = false;
        for (&l, &w) in mix.letters.iter().zip(&mix.weights) {
            let start = l as usize * dim;
            let Some(row) = self.char_embd.get(start..start + dim) else {
                return false;
            };
            if w > 0.0 {
                used = true;
                for (o, &e) in x.iter_mut().zip(row) {
                    *o += w * e;
                }
            }
        }
        used
    }

    /// Tokens of `text` as in training: words are separated and terminated by one space. Nothing but
    /// `<s>` if the model does not embed its tokenizer.
    pub fn encode(&self, text: &str, add_bos: bool) -> Vec<usize> {
        let bos = Some(self.cfg.bos_token_id).filter(|&t| add_bos && t < self.cfg.vocab_size);
        let words = self.spm.as_ref().filter(|_| !text.is_empty());
        let words = words.map(|spm| spm.encode(&format!("{} ", text.trim())));
        bos.into_iter().chain(words.into_iter().flatten()).collect()
    }
}

#[inline]
fn view_bytes_raw<'a>(data: &'a [u8], base_off: usize, tv: &TensorView) -> &'a [u8] {
    let start = base_off + tv.offset;
    &data[start..start + tv.nbytes]
}

/// One row in the format `dot_quant_row` and `dequantize_row` read.
fn row_bytes<'a>(data: &'a [u8], base_off: usize, tv: &TensorView, row: usize) -> Option<Cow<'a, [u8]>> {
    let m = view_bytes_raw(data, base_off, tv);
    let cols = *tv.dims.first()?;
    if tv.ggml_type == GgmlType::Packed8 {
        return kernels::unpack_row(m, cols, row).map(Cow::Owned);
    }
    let len = tv.ggml_type.byte_size(cols);
    let start = row.checked_mul(len)?;
    m.get(start..start.checked_add(len)?).map(Cow::Borrowed)
}

fn read_embedding_row_into(
    data: &[u8],
    base_off: usize,
    tv: &TensorView,
    row: usize,
    out: &mut [f32],
) -> bool {
    if tv.dims.first() != Some(&out.len()) {
        return false;
    }
    let bytes = row_bytes(data, base_off, tv, row);
    bytes.map(|b| dequantize_row(tv.ggml_type, &b, out)).is_some()
}

/// Quantize f32 activations into Q8_0 blocks `(scale, i8[32])`. The other quantisers must agree with
/// this one.
#[inline]
pub(crate) fn quantize_x_q8_0(x: &[f32], xq: &mut [i8], xs: &mut [f32]) {
    for (b, (xc, qc)) in x.chunks_exact(32).zip(xq.chunks_exact_mut(32)).enumerate() {
        // The bits of magnitudes sort like integers, with NaN above everything else. The scale is then
        // NaN and so is every product with this block.
        let largest = xc.iter().map(|v| v.abs().to_bits()).max().unwrap_or(0);
        let scale = f32::from_bits(largest) / 127.0;
        let inv = if scale > 0.0 { 1.0 / scale } else { 0.0 };
        xs[b] = scale;
        for i in 0..32 {
            qc[i] = (xc[i] * inv).round().clamp(-127.0, 127.0) as i8;
        }
    }
}

fn decode_f32_or_f16(tv: &TensorView, slice: &[u8]) -> Option<Vec<f32>> {
    match tv.ggml_type {
        GgmlType::F32 => Some(
            slice
                .chunks_exact(4)
                .map(|c| f32::from_le_bytes(c.try_into().unwrap()))
                .collect(),
        ),
        GgmlType::F16 => Some(
            slice
                .chunks_exact(2)
                .map(|c| f16_to_f32(u16::from_le_bytes(c.try_into().unwrap())))
                .collect(),
        ),
        _ => None,
    }
}

#[inline]
fn dot_quant_row(t: GgmlType, row_bytes: &[u8], x: &[f32]) -> f32 {
    match t {
        GgmlType::F32 => {
            let mut sum = 0.0_f32;
            for (c, &xv) in row_bytes.chunks_exact(4).zip(x.iter()) {
                sum += f32::from_le_bytes(c.try_into().unwrap()) * xv;
            }
            sum
        }
        GgmlType::F16 => {
            let mut sum = 0.0_f32;
            for (c, &xv) in row_bytes.chunks_exact(2).zip(x.iter()) {
                sum += f16_to_f32(u16::from_le_bytes(c.try_into().unwrap())) * xv;
            }
            sum
        }
        GgmlType::Q8_0 | GgmlType::Packed8 => {
            // Each block = 2-byte f16 scale + 32 signed i8 weights (34 bytes total).
            #[cfg(target_arch = "aarch64")]
            {
                // SAFETY: NEON is mandatory on all aarch64 targets (Android arm64-v8a & Apple Silicon).
                unsafe { dot_q8_0_neon(row_bytes, x) }
            }
            #[cfg(not(target_arch = "aarch64"))]
            {
                let mut sum = 0.0_f32;
                for (blk, xs) in row_bytes.chunks_exact(34).zip(x.chunks_exact(32)) {
                    let d = f16_to_f32(u16::from_le_bytes([blk[0], blk[1]]));
                    let mut bsum = 0.0_f32;
                    for i in 0..32 {
                        bsum += (blk[2 + i] as i8 as f32) * xs[i];
                    }
                    sum += d * bsum;
                }
                sum
            }
        }
        GgmlType::Q4_0 => {
            // Each block = 2-byte f16 scale + 16 packed nibble bytes (32 4-bit weights, 18 bytes).
            let mut sum = 0.0_f32;
            for (blk, xs) in row_bytes.chunks_exact(18).zip(x.chunks_exact(32)) {
                let d = f16_to_f32(u16::from_le_bytes([blk[0], blk[1]]));
                let mut bsum = 0.0_f32;
                for i in 0..16 {
                    let byte = blk[2 + i];
                    let lo = ((byte & 0x0F) as i32 - 8) as f32;
                    let hi = (((byte >> 4) & 0x0F) as i32 - 8) as f32;
                    bsum += lo * xs[i] + hi * xs[i + 16];
                }
                sum += d * bsum;
            }
            sum
        }
    }
}

#[cfg(target_arch = "aarch64")]
#[inline]
unsafe fn dot_q8_0_neon(row_bytes: &[u8], x: &[f32]) -> f32 {
    use std::arch::aarch64::*;

    let mut total_acc = vdupq_n_f32(0.0);
    for (blk, xs) in row_bytes.chunks_exact(34).zip(x.chunks_exact(32)) {
        let d = f16_to_f32(u16::from_le_bytes([blk[0], blk[1]]));
        let qptr = blk.as_ptr().add(2) as *const i8;
        let xptr = xs.as_ptr();

        let mut bacc0 = vdupq_n_f32(0.0);
        let mut bacc1 = vdupq_n_f32(0.0);

        // Process 32 i8 weights in two 16-byte NEON loads -> 8x f32x4 FMA lanes.
        for half in 0..2 {
            let q16 = vld1q_s8(qptr.add(half * 16));
            let lo8 = vmovl_s8(vget_low_s8(q16));
            let hi8 = vmovl_s8(vget_high_s8(q16));

            let f0 = vcvtq_f32_s32(vmovl_s16(vget_low_s16(lo8)));
            let f1 = vcvtq_f32_s32(vmovl_s16(vget_high_s16(lo8)));
            let f2 = vcvtq_f32_s32(vmovl_s16(vget_low_s16(hi8)));
            let f3 = vcvtq_f32_s32(vmovl_s16(vget_high_s16(hi8)));

            let base = half * 16;
            bacc0 = vfmaq_f32(bacc0, f0, vld1q_f32(xptr.add(base)));
            bacc1 = vfmaq_f32(bacc1, f1, vld1q_f32(xptr.add(base + 4)));
            bacc0 = vfmaq_f32(bacc0, f2, vld1q_f32(xptr.add(base + 8)));
            bacc1 = vfmaq_f32(bacc1, f3, vld1q_f32(xptr.add(base + 12)));
        }
        let bsum = vaddq_f32(bacc0, bacc1);
        total_acc = vfmaq_f32(total_acc, bsum, vdupq_n_f32(d));
    }
    vaddvq_f32(total_acc)
}

fn dequantize_row(t: GgmlType, row_bytes: &[u8], out: &mut [f32]) {
    match t {
        GgmlType::F32 => {
            for (c, o) in row_bytes.chunks_exact(4).zip(out.iter_mut()) {
                *o = f32::from_le_bytes(c.try_into().unwrap());
            }
        }
        GgmlType::F16 => {
            for (c, o) in row_bytes.chunks_exact(2).zip(out.iter_mut()) {
                *o = f16_to_f32(u16::from_le_bytes(c.try_into().unwrap()));
            }
        }
        GgmlType::Q8_0 | GgmlType::Packed8 => {
            for (blk, os) in row_bytes.chunks_exact(34).zip(out.chunks_exact_mut(32)) {
                let d = f16_to_f32(u16::from_le_bytes([blk[0], blk[1]]));
                for i in 0..32 {
                    os[i] = d * (blk[2 + i] as i8 as f32);
                }
            }
        }
        GgmlType::Q4_0 => {
            for (blk, os) in row_bytes.chunks_exact(18).zip(out.chunks_exact_mut(32)) {
                let d = f16_to_f32(u16::from_le_bytes([blk[0], blk[1]]));
                for i in 0..16 {
                    let byte = blk[2 + i];
                    os[i] = d * (((byte & 0x0F) as i32 - 8) as f32);
                    os[i + 16] = d * ((((byte >> 4) & 0x0F) as i32 - 8) as f32);
                }
            }
        }
    }
}

/// Fast exact IEEE-754 f32 -> binary16 conversion (round-to-nearest-even) for F16 KV-cache storage.
#[inline]
pub fn f32_to_f16(v: f32) -> u16 {
    let bits = v.to_bits();
    let sign = ((bits >> 16) & 0x8000) as u16;
    let exp = ((bits >> 23) & 0xFF) as i32;
    let frac = bits & 0x007F_FFFF;
    if exp == 255 {
        return sign | 0x7C00 | if frac != 0 { 0x0200 } else { 0 };
    }
    let e = exp - 127 + 15;
    if e >= 31 {
        return sign | 0x7C00;
    }
    if e <= 0 {
        if e < -10 {
            return sign;
        }
        // Exact IEEE-754 binary16 subnormal round-to-nearest-even (`shift = 14 - e` in `14..=24`).
        let mant = frac | 0x0080_0000;
        let shift = (14 - e) as u32;
        let half = 1u32 << (shift - 1);
        let lsb = (mant >> shift) & 1;
        let rounded = (mant + (half - 1) + lsb) >> shift;
        return sign | (rounded as u16);
    }
    let rounded = frac + 0x0000_0FFF + ((frac >> 13) & 1);
    if rounded >= 0x0080_0000 {
        sign | (((e + 1) as u16) << 10)
    } else {
        sign | ((e as u16) << 10) | ((rounded >> 13) as u16)
    }
}

/// Exact IEEE-754 binary16 -> f32 conversion, without branches so that loops over it vectorise.
#[inline]
pub fn f16_to_f32(h: u16) -> f32 {
    let h = u32::from(h);
    // The exponent and fraction moved into place are 2^112 too small; the product normalises
    // subnormals as well.
    let magnitude = f32::from_bits((h & 0x7FFF) << 13) * f32::from_bits(0x7780_0000);
    let inf_or_nan = if h & 0x7C00 == 0x7C00 { 0x7F80_0000 } else { 0 };
    f32::from_bits(magnitude.to_bits() | inf_or_nan | (h & 0x8000) << 16)
}

struct BinReader<'a> {
    data: &'a [u8],
    pos: usize,
}

impl<'a> BinReader<'a> {
    fn new(data: &'a [u8]) -> Self {
        Self { data, pos: 0 }
    }

    fn u8(&mut self) -> Result<u8, String> {
        if self.pos >= self.data.len() {
            return Err("EOF reading u8".into());
        }
        let v = self.data[self.pos];
        self.pos += 1;
        Ok(v)
    }

    fn u16(&mut self) -> Result<u16, String> {
        if self.pos + 2 > self.data.len() {
            return Err("EOF reading u16".into());
        }
        let v = u16::from_le_bytes(self.data[self.pos..self.pos + 2].try_into().unwrap());
        self.pos += 2;
        Ok(v)
    }

    fn u32(&mut self) -> Result<u32, String> {
        if self.pos + 4 > self.data.len() {
            return Err("EOF reading u32".into());
        }
        let v = u32::from_le_bytes(self.data[self.pos..self.pos + 4].try_into().unwrap());
        self.pos += 4;
        Ok(v)
    }

    fn varint(&mut self) -> Result<u64, String> {
        let mut v = 0u64;
        for shift in (0..64).step_by(7) {
            let b = self.u8()?;
            v |= u64::from(b & 0x7F) << shift;
            if b & 0x80 == 0 {
                return Ok(v);
            }
        }
        Err("varint too long".into())
    }

    fn i32(&mut self) -> Result<i32, String> {
        Ok(self.u32()? as i32)
    }

    fn u64(&mut self) -> Result<u64, String> {
        if self.pos + 8 > self.data.len() {
            return Err("EOF reading u64".into());
        }
        let v = u64::from_le_bytes(self.data[self.pos..self.pos + 8].try_into().unwrap());
        self.pos += 8;
        Ok(v)
    }

    fn f32(&mut self) -> Result<f32, String> {
        Ok(f32::from_bits(self.u32()?))
    }

    fn bytes(&mut self, len: usize) -> Result<&'a [u8], String> {
        let end = self.pos.checked_add(len).filter(|&e| e <= self.data.len());
        let end = end.ok_or("EOF reading GGUF string or byte array")?;
        let b = &self.data[self.pos..end];
        self.pos = end;
        Ok(b)
    }

    fn gguf_str(&mut self) -> Result<String, String> {
        let len = self.u64()? as usize;
        let s = std::str::from_utf8(self.bytes(len)?).map_err(|_| "invalid utf8 in GGUF string")?;
        Ok(s.to_string())
    }

    fn skip_gguf_value(&mut self, vtype: u32, depth: u32) -> Result<(), String> {
        match vtype {
            0 | 1 | 7 => {
                self.u8()?;
            }
            2 | 3 => {
                self.u16()?;
            }
            4 | 5 | 6 => {
                self.u32()?;
            }
            8 => {
                let len = self.u64()? as usize;
                self.bytes(len)?;
            }
            9 => {
                if depth >= MAX_ARRAY_DEPTH {
                    return Err("GGUF metadata arrays nested too deeply".into());
                }
                let elem = self.u32()?;
                let len = self.u64()? as usize;
                for _ in 0..len {
                    self.skip_gguf_value(elem, depth + 1)?;
                }
            }
            10 | 11 | 12 => {
                self.u64()?;
            }
            _ => return Err(format!("unknown GGUF value type {vtype}")),
        }
        Ok(())
    }
}

/// Look up every token of the tap protocol, or say what is missing.
fn resolve_tap_tokens(
    features: &[&str],
    spm: Result<&SpmTokenizer, &str>,
    vocab_rows: usize,
) -> Result<TapTokens, String> {
    for f in ["inverted_space", "xbu_char_autocorrect_v1", "char_embed_mixing_v1"] {
        if !features.contains(&f) {
            return Err(format!("model lacks feature '{f}'"));
        }
    }
    // This variant replaces the letter blend by a linear map of the raw coordinates.
    if features.iter().any(|f| f.starts_with("experiment_linear")) {
        return Err("coordinate-encoder models are not supported".into());
    }
    let spm = spm?;
    let id = |piece: &str| {
        spm.id_of(piece)
            .filter(|&i| i < vocab_rows)
            .ok_or_else(|| format!("model lacks token '{piece}'"))
    };
    let mut chars = [0usize; 26];
    for (c, letter) in chars.iter_mut().zip('A'..='Z') {
        *c = id(&format!("<CHAR_{letter}>"))?;
    }
    Ok(TapTokens {
        xbu: id("<XBU>")?,
        xbc: id("<XBC>")?,
        xec: id("<XEC>")?,
        space: id("\u{2581}")?,
        chars,
    })
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum PieceKind {
    Normal,
    Unknown,
    Control,
    UserDefined,
    Unused,
    Byte,
}

#[derive(Debug, Clone)]
struct SpmPiece {
    text: String,
    score: f32,
    kind: PieceKind,
}

/// SentencePiece inference (unigram Viterbi, BPE merges or characters) from a serialized
/// `ModelProto`, including its normaliser. Produces the same ids as the reference library.
#[derive(Debug, Clone)]
struct SpmTokenizer {
    pieces: Vec<SpmPiece>,
    /// Pieces that can match in text. Control, unknown and byte pieces are only in `reserved`.
    ids: HashMap<String, usize>,
    reserved: HashMap<String, usize>,
    unk: usize,
    model_type: u64,
    max_piece_len: usize,
    min_score: f32,
    max_score: f32,
    user_defined: Vec<String>,
    byte_fallback: bool,
    space_is_suffix: bool,
    add_dummy_prefix: bool,
    remove_extra_whitespaces: bool,
    escape_whitespaces: bool,
    /// Double-array trie of normalisation rules and the NUL-separated replacements it points into.
    rules: Vec<u32>,
    replacements: Vec<u8>,
}

/// One protobuf field.
enum Wire<'a> {
    Varint(u64),
    Bytes(&'a [u8]),
    Fixed32(u32),
    Fixed64,
}

/// Walk the fields of one protobuf message.
fn proto_fields<'a>(
    buf: &'a [u8],
    mut f: impl FnMut(u64, Wire<'a>) -> Result<(), String>,
) -> Result<(), String> {
    let mut r = BinReader::new(buf);
    while r.pos < buf.len() {
        let tag = r.varint()?;
        let value = match tag & 7 {
            0 => Wire::Varint(r.varint()?),
            1 => {
                r.u64()?;
                Wire::Fixed64
            }
            2 => {
                let len = r.varint()? as usize;
                Wire::Bytes(r.bytes(len)?)
            }
            5 => Wire::Fixed32(r.u32()?),
            t => return Err(format!("unsupported protobuf wire type {t}")),
        };
        f(tag >> 3, value)?;
    }
    Ok(())
}

const SP: char = '\u{2581}';

impl SpmTokenizer {
    const UNIGRAM: u64 = 1;
    const BPE: u64 = 2;
    const CHAR: u64 = 4;

    fn from_proto(proto: &[u8]) -> Result<Self, String> {
        let mut t = Self {
            pieces: Vec::new(),
            ids: HashMap::new(),
            reserved: HashMap::new(),
            unk: usize::MAX,
            model_type: Self::UNIGRAM,
            max_piece_len: 0,
            min_score: f32::MAX,
            // The reference starts from the smallest positive float, so this stays ~0 when every
            // score is negative.
            max_score: f32::MIN_POSITIVE,
            user_defined: Vec::new(),
            byte_fallback: false,
            space_is_suffix: false,
            add_dummy_prefix: true,
            remove_extra_whitespaces: true,
            escape_whitespaces: true,
            rules: Vec::new(),
            replacements: Vec::new(),
        };
        proto_fields(proto, |field, value| {
            match (field, value) {
                (1, Wire::Bytes(b)) => t.pieces.push(Self::parse_piece(b)?),
                (2, Wire::Bytes(b)) => proto_fields(b, |field, value| {
                    match (field, value) {
                        (3, Wire::Varint(v)) => t.model_type = v,
                        (24, Wire::Varint(v)) => t.space_is_suffix = v != 0,
                        (35, Wire::Varint(v)) => t.byte_fallback = v != 0,
                        _ => {}
                    }
                    Ok(())
                })?,
                (3, Wire::Bytes(b)) => proto_fields(b, |field, value| {
                    match (field, value) {
                        (2, Wire::Bytes(b)) => t.parse_charsmap(b)?,
                        (3, Wire::Varint(v)) => t.add_dummy_prefix = v != 0,
                        (4, Wire::Varint(v)) => t.remove_extra_whitespaces = v != 0,
                        (5, Wire::Varint(v)) => t.escape_whitespaces = v != 0,
                        _ => {}
                    }
                    Ok(())
                })?,
                _ => {}
            }
            Ok(())
        })?;
        if ![Self::UNIGRAM, Self::BPE, Self::CHAR].contains(&t.model_type) {
            return Err(format!("unsupported SentencePiece model type {}", t.model_type));
        }
        for (id, p) in t.pieces.iter().enumerate() {
            let in_text =
                matches!(p.kind, PieceKind::Normal | PieceKind::UserDefined | PieceKind::Unused);
            let map = if in_text { &mut t.ids } else { &mut t.reserved };
            if p.text.is_empty() || map.insert(p.text.clone(), id).is_some() {
                return Err(format!("empty or duplicate SentencePiece piece {id}"));
            }
            t.max_piece_len = t.max_piece_len.max(p.text.len());
            match p.kind {
                PieceKind::Normal => {
                    t.min_score = t.min_score.min(p.score);
                    t.max_score = t.max_score.max(p.score);
                }
                PieceKind::UserDefined => t.user_defined.push(p.text.clone()),
                PieceKind::Unknown => t.unk = id,
                _ => {}
            }
        }
        if t.unk == usize::MAX {
            return Err("SentencePiece model has no unknown piece".into());
        }
        Ok(t)
    }

    fn parse_piece(buf: &[u8]) -> Result<SpmPiece, String> {
        let mut p = SpmPiece {
            text: String::new(),
            score: 0.0,
            kind: PieceKind::Normal,
        };
        proto_fields(buf, |field, value| {
            match (field, value) {
                (1, Wire::Bytes(b)) => {
                    let s = std::str::from_utf8(b).map_err(|_| "invalid utf8 in piece")?;
                    p.text = s.to_string();
                }
                (2, Wire::Fixed32(v)) => p.score = f32::from_bits(v),
                (3, Wire::Varint(v)) => {
                    p.kind = match v {
                        1 => PieceKind::Normal,
                        2 => PieceKind::Unknown,
                        3 => PieceKind::Control,
                        4 => PieceKind::UserDefined,
                        5 => PieceKind::Unused,
                        6 => PieceKind::Byte,
                        _ => return Err(format!("unknown SentencePiece piece type {v}")),
                    }
                }
                _ => {}
            }
            Ok(())
        })?;
        if p.score.is_nan() {
            return Err("SentencePiece score is NaN".into());
        }
        Ok(p)
    }

    /// `<u32 trie bytes><trie units><replacement strings>`.
    fn parse_charsmap(&mut self, b: &[u8]) -> Result<(), String> {
        if b.is_empty() {
            return Ok(());
        }
        let mut r = BinReader::new(b);
        let trie_len = r.u32()? as usize;
        let trie = r.bytes(trie_len)?;
        self.rules = trie
            .chunks_exact(4)
            .map(|c| u32::from_le_bytes([c[0], c[1], c[2], c[3]]))
            .collect();
        self.replacements = b[r.pos..].to_vec();
        Ok(())
    }

    fn id_of(&self, piece: &str) -> Option<usize> {
        self.reserved.get(piece).or_else(|| self.ids.get(piece)).copied()
    }

    fn text_id(&self, piece: &str) -> Option<usize> {
        self.ids.get(piece).copied()
    }

    /// Longest user-defined symbol at the start of `s`, in bytes.
    fn user_defined_prefix(&self, s: &str) -> Option<usize> {
        let hits = self.user_defined.iter().filter(|u| s.starts_with(u.as_str()));
        hits.map(|u| u.len()).max()
    }

    /// Longest normalisation rule matching the start of `s`: `(bytes consumed, replacement)`.
    fn rule_at(&self, s: &[u8]) -> Option<(usize, &str)> {
        let offset = |u: u32| ((u >> 10) << ((u & (1 << 9)) >> 6)) as usize;
        let mut pos = offset(*self.rules.first()?);
        let mut best = None;
        for (i, &c) in s.iter().enumerate() {
            pos ^= c as usize;
            let Some(&unit) = self.rules.get(pos) else { break };
            if unit & 0x8000_00FF != c as u32 {
                break;
            }
            pos ^= offset(unit);
            if (unit >> 8) & 1 == 1 {
                let Some(&leaf) = self.rules.get(pos) else { break };
                best = Some((i + 1, (leaf & 0x7FFF_FFFF) as usize));
            }
        }
        let (len, at) = best?;
        let tail = self.replacements.get(at..)?;
        let end = tail.iter().position(|&b| b == 0).unwrap_or(tail.len());
        Some((len, std::str::from_utf8(&tail[..end]).ok()?))
    }

    /// Replacement for the start of `s` and how many bytes of `s` it covers.
    fn normalize_prefix<'a>(&'a self, s: &'a str) -> (&'a str, usize) {
        if let Some(n) = self.user_defined_prefix(s) {
            return (&s[..n], n);
        }
        match self.rule_at(s.as_bytes()) {
            Some((n, rep)) if s.is_char_boundary(n) => (rep, n),
            _ => {
                let n = s.chars().next().map_or(0, char::len_utf8);
                (&s[..n], n)
            }
        }
    }

    fn normalize(&self, text: &str) -> String {
        let mut rest = text;
        if self.remove_extra_whitespaces {
            while !rest.is_empty() {
                let (rep, n) = self.normalize_prefix(rest);
                if rep != " " {
                    break;
                }
                rest = &rest[n..];
            }
        }
        if rest.is_empty() {
            return String::new();
        }
        let space = if self.escape_whitespaces { SP } else { ' ' };
        let mut out = String::with_capacity(text.len() + 16);
        if self.add_dummy_prefix && !self.space_is_suffix {
            out.push(space);
        }
        let mut after_space = self.remove_extra_whitespaces;
        while !rest.is_empty() {
            let (mut rep, n) = self.normalize_prefix(rest);
            if after_space {
                rep = rep.trim_start_matches(' ');
            }
            if !rep.is_empty() {
                out.extend(rep.chars().map(|c| if c == ' ' { space } else { c }));
                after_space = self.remove_extra_whitespaces && rep.ends_with(' ');
            }
            rest = &rest[n..];
        }
        if self.remove_extra_whitespaces {
            out.truncate(out.trim_end_matches(space).len());
        }
        if self.add_dummy_prefix && self.space_is_suffix {
            out.push(space);
        }
        out
    }

    fn encode(&self, text: &str) -> Vec<usize> {
        let norm = self.normalize(text);
        let spans = match self.model_type {
            Self::BPE => self.bpe(&norm),
            Self::CHAR => {
                let ends = norm.char_indices().map(|(i, c)| (i, i + c.len_utf8()));
                ends.map(|(a, b)| (a, b, self.text_id(&norm[a..b]).unwrap_or(self.unk))).collect()
            }
            _ => self.viterbi(&norm),
        };
        let mut ids: Vec<usize> = Vec::with_capacity(spans.len());
        let mut after_unk = false;
        for (a, b, id) in spans {
            let unk = id == self.unk;
            if unk && self.byte_fallback {
                let bytes = norm.as_bytes()[a..b].iter();
                ids.extend(bytes.map(|v| self.id_of(&format!("<0x{v:02X}>")).unwrap_or(self.unk)));
            } else if !(unk && after_unk) {
                // A run of unknown characters is a single token.
                ids.push(id);
            }
            after_unk = unk;
        }
        ids
    }

    /// Highest-scoring segmentation. Ties keep the segmentation found first, scanning start
    /// positions left to right and lengths upwards.
    fn viterbi(&self, s: &str) -> Vec<(usize, usize, usize)> {
        #[derive(Clone, Copy)]
        struct Best {
            score: f32,
            start: usize,
            id: usize,
        }
        let mut best: Vec<Option<Best>> = vec![None; s.len() + 1];
        let offer = |best: &mut Vec<Option<Best>>, end: usize, score: f64, start, id| {
            if best[end].is_none_or(|b| score > f64::from(b.score)) {
                let score = score as f32;
                best[end] = Some(Best { score, start, id });
            }
        };
        let unk_score = self.min_score - 10.0;
        for (start, c) in s.char_indices() {
            let base = best[start].map_or(0.0, |b| b.score);
            let mut has_single = false;
            for (i, c2) in s[start..].char_indices() {
                let len = i + c2.len_utf8();
                if len > self.max_piece_len {
                    break;
                }
                let Some(id) = self.text_id(&s[start..start + len]) else { continue };
                let p = &self.pieces[id];
                if p.kind == PieceKind::Unused {
                    continue;
                }
                let score = if p.kind == PieceKind::UserDefined {
                    f64::from(len as f32 * self.max_score) - 0.1
                } else {
                    f64::from(p.score)
                };
                offer(&mut best, start + len, score + f64::from(base), start, id);
                has_single |= i == 0;
            }
            if !has_single {
                let score = f64::from(unk_score + base);
                offer(&mut best, start + c.len_utf8(), score, start, self.unk);
            }
        }
        let mut spans = Vec::new();
        let mut end = s.len();
        while let (true, Some(b)) = (end > 0, best[end]) {
            spans.push((b.start, end, b.id));
            end = b.start;
        }
        spans.reverse();
        spans
    }

    /// Byte-pair merges, best score first and leftmost on ties.
    fn bpe(&self, s: &str) -> Vec<(usize, usize, usize)> {
        #[derive(PartialEq)]
        struct Merge {
            score: f32,
            left: usize,
            right: usize,
            len: usize,
        }
        impl Eq for Merge {}
        impl PartialOrd for Merge {
            fn partial_cmp(&self, o: &Self) -> Option<std::cmp::Ordering> {
                Some(self.cmp(o))
            }
        }
        impl Ord for Merge {
            fn cmp(&self, o: &Self) -> std::cmp::Ordering {
                self.score.total_cmp(&o.score).then(o.left.cmp(&self.left))
            }
        }
        struct Sym {
            start: usize,
            end: usize,
            prev: Option<usize>,
            next: Option<usize>,
            frozen: bool,
        }

        let mut syms: Vec<Sym> = Vec::with_capacity(s.len());
        let mut at = 0;
        while at < s.len() {
            let user = self.user_defined_prefix(&s[at..]);
            let len = user.or_else(|| s[at..].chars().next().map(char::len_utf8)).unwrap_or(1);
            let i = syms.len();
            syms.push(Sym {
                start: at,
                end: at + len,
                prev: i.checked_sub(1),
                next: (at + len < s.len()).then_some(i + 1),
                frozen: user.is_some(),
            });
            at += len;
        }

        // How each `Unused` piece was assembled, so it can be taken apart again.
        let mut parts: HashMap<&str, usize> = HashMap::new();
        let mut agenda = std::collections::BinaryHeap::new();
        let mut consider = |syms: &[Sym],
                            agenda: &mut std::collections::BinaryHeap<Merge>,
                            left: Option<usize>,
                            right: Option<usize>| {
            let (Some(left), Some(right)) = (left, right) else { return };
            let (a, b) = (&syms[left], &syms[right]);
            if a.frozen || b.frozen {
                return;
            }
            let text = &s[a.start..b.end];
            if let Some(id) = self.text_id(text) {
                let p = &self.pieces[id];
                if p.kind == PieceKind::Unused {
                    parts.insert(text, a.end - a.start);
                }
                agenda.push(Merge { score: p.score, left, right, len: text.len() });
            }
        };
        for i in 1..syms.len() {
            consider(&syms, &mut agenda, Some(i - 1), Some(i));
        }
        while let Some(m) = agenda.pop() {
            let (l, r) = (&syms[m.left], &syms[m.right]);
            let stale = l.start == l.end || r.start == r.end || r.end - l.start != m.len;
            if stale || l.next != Some(m.right) {
                continue;
            }
            let (end, next) = (r.end, r.next);
            syms[m.right].start = end;
            syms[m.left].end = end;
            syms[m.left].next = next;
            if let Some(n) = next {
                syms[n].prev = Some(m.left);
            }
            let prev = syms[m.left].prev;
            consider(&syms, &mut agenda, prev, Some(m.left));
            consider(&syms, &mut agenda, Some(m.left), next);
        }

        let mut spans = Vec::new();
        let mut i = (!syms.is_empty()).then_some(0);
        while let Some(k) = i {
            let mut stack = vec![(syms[k].start, syms[k].end)];
            while let Some((a, b)) = stack.pop() {
                let id = self.text_id(&s[a..b]);
                let unused = id.is_some_and(|id| self.pieces[id].kind == PieceKind::Unused);
                match parts.get(&s[a..b]).filter(|_| unused) {
                    Some(&cut) => stack.extend([(a + cut, b), (a, a + cut)]),
                    None => spans.push((a, b, id.unwrap_or(self.unk))),
                }
            }
            i = syms[k].next;
        }
        spans
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Reference encodings come from the SentencePiece library. `unigram` has a normalisation rule
    /// trie; `bpe` has byte fallback, untouched whitespace and pieces marked unused.
    #[test]
    fn tokenizer_matches_sentencepiece() {
        for (proto, cases) in [
            (&include_bytes!("../tests/data/unigram.spm")[..], include_str!("../tests/data/unigram.txt")),
            (&include_bytes!("../tests/data/bpe.spm")[..], include_str!("../tests/data/bpe.txt")),
        ] {
            let spm = SpmTokenizer::from_proto(proto).unwrap();
            let lines: Vec<&str> = cases.lines().collect();
            for pair in lines.chunks_exact(2) {
                let text = format!("{} ", pair[0].replace("\\t", "\t"));
                let want: Vec<usize> =
                    pair[1].split_whitespace().map(|n| n.parse().unwrap()).collect();
                assert_eq!(spm.encode(&text), want, "{text:?}");
            }
        }
    }

    #[test]
    fn f16_conversion_is_exact() {
        for h in 0..=u16::MAX {
            let (exp, frac) = (i32::from(h >> 10 & 31), f64::from(h & 0x3FF));
            let sign = if h >> 15 == 1 { -1.0 } else { 1.0 };
            let got = f16_to_f32(h);
            assert_eq!(got.is_sign_negative(), h >> 15 == 1);
            match exp {
                31 if frac > 0.0 => assert!(got.is_nan()),
                31 => assert!(got.is_infinite()),
                0 => assert_eq!(f64::from(got), sign * frac * 2f64.powi(-24)),
                _ => assert_eq!(f64::from(got), sign * (1024.0 + frac) * 2f64.powi(exp - 25)),
            }
        }
    }

    #[test]
    fn damaged_tokenizer_never_panics() {
        for proto in [
            &include_bytes!("../tests/data/unigram.spm")[..],
            &include_bytes!("../tests/data/bpe.spm")[..],
        ] {
            for cut in (0..proto.len()).step_by(7) {
                if let Ok(t) = SpmTokenizer::from_proto(&proto[..cut]) {
                    t.encode("we’re here… ");
                }
            }
            let mut seed = 77u32;
            for _ in 0..3000 {
                let mut bad = proto.to_vec();
                for _ in 0..3 {
                    seed = seed.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
                    let at = (seed >> 8) as usize % bad.len();
                    bad[at] = seed as u8;
                }
                if let Ok(t) = SpmTokenizer::from_proto(&bad) {
                    t.encode("we’re here… e\u{301} ok! ");
                }
            }
        }
    }
}
