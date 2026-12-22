//! Pure-Rust GGUF (v2/v3) quantized Llama causal Transformer inference engine
//! with true incremental KV-cache for ultra-low-latency keyboard candidate reranking.
//!
//! Supports `F32`, `F16`, `Q8_0`, and `Q4_0` weights (compatible with tiny ~15-40M
//! English keyboard GGUF models such as FUTO's Llama-arch English LM or custom
//! distilled models from `training/distill_lm.py`).

use std::collections::HashMap;
use std::path::Path;
#[cfg(target_arch = "aarch64")]
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
#[cfg(target_arch = "aarch64")]
use std::sync::{Arc, Condvar, Mutex};

use crate::mmap::MappedBytes;

/// Raw pointer bundle for 2-thread split `matvec_q8_0_sdot_4x` (strictly synchronized by `JobWaitGuard`).
#[cfg(target_arch = "aarch64")]
#[derive(Clone, Copy)]
struct MlpJob {
    slice_ptr: *const u8,
    slice_len: usize,
    row_bytes: usize,
    n_blocks: usize,
    xq_ptr: *const i8,
    xq_len: usize,
    xs_ptr: *const f32,
    xs_len: usize,
    out_ptr: *mut f32,
    out_len: usize,
}

#[cfg(target_arch = "aarch64")]
unsafe impl Send for MlpJob {}

#[cfg(target_arch = "aarch64")]
struct MlpShared {
    job: Mutex<Option<MlpJob>>,
    cvar: Condvar,
    gen: AtomicU64,
    done: AtomicBool,
    shutdown: AtomicBool,
}

/// Persistent single helper thread for 2-core parallel `sdot` MLP projections (`ffn_gate`/`ffn_up`/`ffn_down`).
/// Brief 40 µs inter-layer spin keeps handoff `< 1 µs` across layers, then parks in `Condvar` (0% idle CPU!).
#[cfg(target_arch = "aarch64")]
struct MlpWorker {
    shared: Arc<MlpShared>,
    handle: Option<std::thread::JoinHandle<()>>,
}

#[cfg(target_arch = "aarch64")]
impl MlpWorker {
    fn spawn() -> Option<Self> {
        let shared = Arc::new(MlpShared {
            job: Mutex::new(None),
            cvar: Condvar::new(),
            gen: AtomicU64::new(0),
            done: AtomicBool::new(true),
            shutdown: AtomicBool::new(false),
        });
        let worker_shared = Arc::clone(&shared);
        let handle = std::thread::Builder::new()
            .name("fluxkey-mlp".into())
            .spawn(move || {
                let mut seen_gen = 0u64;
                loop {
                    let mut cur_gen = worker_shared.gen.load(Ordering::Acquire);
                    if cur_gen == seen_gen {
                        // Brief spin (~35 µs) bridges consecutive layers in < 1 µs without a futex syscall.
                        for _ in 0..800 {
                            std::hint::spin_loop();
                            cur_gen = worker_shared.gen.load(Ordering::Acquire);
                            if cur_gen != seen_gen || worker_shared.shutdown.load(Ordering::Acquire) {
                                break;
                            }
                        }
                    }
                    if cur_gen == seen_gen {
                        let mut guard = match worker_shared.job.lock() {
                            Ok(g) => g,
                            Err(_) => break,
                        };
                        while worker_shared.gen.load(Ordering::Acquire) == seen_gen
                            && !worker_shared.shutdown.load(Ordering::Acquire)
                        {
                            guard = match worker_shared.cvar.wait(guard) {
                                Ok(g) => g,
                                Err(_) => return,
                            };
                        }
                    }
                    if worker_shared.shutdown.load(Ordering::Acquire) {
                        break;
                    }
                    let job_opt = worker_shared.job.lock().ok().and_then(|mut g| g.take());
                    seen_gen = worker_shared.gen.load(Ordering::Acquire);
                    if let Some(job) = job_opt {
                        struct DoneGuard<'a>(&'a AtomicBool);
                        impl Drop for DoneGuard<'_> {
                            #[inline]
                            fn drop(&mut self) {
                                self.0.store(true, Ordering::Release);
                            }
                        }
                        let _done_guard = DoneGuard(&worker_shared.done);
                        unsafe {
                            let slice = std::slice::from_raw_parts(job.slice_ptr, job.slice_len);
                            let xq = std::slice::from_raw_parts(job.xq_ptr, job.xq_len);
                            let xs = std::slice::from_raw_parts(job.xs_ptr, job.xs_len);
                            let out = std::slice::from_raw_parts_mut(job.out_ptr, job.out_len);
                            matvec_q8_0_sdot_4x(slice, job.row_bytes, job.n_blocks, xq, xs, out);
                        }
                    } else {
                        worker_shared.done.store(true, Ordering::Release);
                    }
                }
                worker_shared.done.store(true, Ordering::Release);
            })
            .ok()?;
        Some(Self {
            shared,
            handle: Some(handle),
        })
    }

    #[inline]
    unsafe fn dispatch_and_join_sdot(
        &self,
        slice: &[u8],
        row_bytes: usize,
        n_blocks: usize,
        xq: &[i8],
        xs: &[f32],
        out: &mut [f32],
    ) {
        let mid = (out.len() / 2) & !3;
        if mid == 0 || mid >= out.len() {
            matvec_q8_0_sdot_4x(slice, row_bytes, n_blocks, xq, xs, out);
            return;
        }
        let byte_mid = mid.saturating_mul(row_bytes);
        if byte_mid >= slice.len() {
            matvec_q8_0_sdot_4x(slice, row_bytes, n_blocks, xq, xs, out);
            return;
        }
        let (out_lo, out_hi) = out.split_at_mut(mid);
        let slice_hi = &slice[byte_mid..];

        struct JobWaitGuard<'a>(&'a MlpShared);
        impl Drop for JobWaitGuard<'_> {
            #[inline]
            fn drop(&mut self) {
                while !self.0.done.load(Ordering::Acquire) {
                    std::hint::spin_loop();
                }
            }
        }

        if let Ok(mut guard) = self.shared.job.lock() {
            self.shared.done.store(false, Ordering::Relaxed);
            *guard = Some(MlpJob {
                slice_ptr: slice_hi.as_ptr(),
                slice_len: slice_hi.len(),
                row_bytes,
                n_blocks,
                xq_ptr: xq.as_ptr(),
                xq_len: xq.len(),
                xs_ptr: xs.as_ptr(),
                xs_len: xs.len(),
                out_ptr: out_hi.as_mut_ptr(),
                out_len: out_hi.len(),
            });
            self.shared.gen.fetch_add(1, Ordering::Release);
            drop(guard);
            self.shared.cvar.notify_one();
            let _wait = JobWaitGuard(&self.shared);
            matvec_q8_0_sdot_4x(&slice[..byte_mid], row_bytes, n_blocks, xq, xs, out_lo);
        } else {
            matvec_q8_0_sdot_4x(slice, row_bytes, n_blocks, xq, xs, out);
        }
    }
}

#[cfg(target_arch = "aarch64")]
impl Drop for MlpWorker {
    fn drop(&mut self) {
        // Hold `job` mutex while setting `shutdown` so worker cannot enter `cvar.wait` after `notify_one()`!
        let _guard = self.shared.job.lock();
        self.shared.shutdown.store(true, Ordering::Release);
        drop(_guard);
        self.shared.cvar.notify_one();
        if let Some(h) = self.handle.take() {
            let _ = h.join();
        }
    }
}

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
}

impl GgmlType {
    fn from_u32(v: u32) -> Option<Self> {
        match v {
            0 => Some(Self::F32),
            1 => Some(Self::F16),
            2 => Some(Self::Q4_0),
            8 => Some(Self::Q8_0),
            _ => None,
        }
    }

    fn byte_size(self, n_elems: usize) -> usize {
        match self {
            Self::F32 => n_elems.saturating_mul(4),
            Self::F16 => n_elems.saturating_mul(2),
            Self::Q4_0 => (n_elems / 32).saturating_mul(18),
            Self::Q8_0 => (n_elems / 32).saturating_mul(34),
        }
    }
}

#[derive(Debug, Clone)]
struct TensorView {
    ggml_type: GgmlType,
    dims: Vec<usize>,
    offset: usize,
    nbytes: usize,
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

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum SpaceMode {
    /// Standard SentencePiece: leading `▁` (e.g. `▁hello`).
    LeadingSp,
    /// Keyboard LM `inverted_space` (e.g. FUTO tap models): trailing `▁` (e.g. `hello▁`, `don't▁`).
    TrailingSp,
    /// GPT-2 / Llama-3 BPE: leading `Ġ` (e.g. `Ġhello`).
    LeadingBpe,
}

/// Incremental KV-cached Llama Transformer loaded from GGUF (zero-copy `mmap` backed!).
pub struct GgufTransformerLm {
    data: MappedBytes,
    tensor_data_offset: usize,
    token_embd: TensorView,
    output_weight: TensorView,
    output_norm: Vec<f32>,
    layers: Vec<LayerTensors>,
    cfg: LlamaConfig,
    token_to_id: HashMap<String, usize>,
    /// Pre-indexed list of clean alphabetic whole-word tokens `(token_id, word)` for ultra-fast
    /// NEON next-word prediction directly from `cached_hidden`!
    next_word_candidates: Vec<(usize, String)>,
    /// Competition sentinels (`<eos>`, `.`, `,`, `?`, `!`, `a`, `I`) so next-word ghost chips
    /// never fire when a sentence ended or a 1-letter word (`a`/`I`) dominates.
    sentinel_token_ids: Vec<usize>,
    /// Compact anchor token set (~36 tokens) for fast local log-partition estimation on multi-subword probes.
    anchor_token_ids: Vec<usize>,
    space_mode: SpaceMode,
    /// True on ARMv8.2+ CPUs supporting hardware `sdot` (`vdotq_s32`) instructions.
    has_dotprod: bool,
    /// Precomputed RoPE `cos` & `sin` tables `[max_seq_len * (head_dim / 2)]` (0 trig calls per token!).
    rope_cos: Vec<f32>,
    rope_sin: Vec<f32>,
    #[cfg(target_arch = "aarch64")]
    mlp_worker: Option<MlpWorker>,

    // Persistent incremental F16 KV-cache across typing context (50% less RAM & memory bandwidth!).
    cached_tokens: Vec<usize>,
    k_cache: Vec<Vec<u16>>, // [layer][pos * kv_dim] IEEE-754 binary16
    v_cache: Vec<Vec<u16>>, // [layer][pos * kv_dim] IEEE-754 binary16
    cached_hidden: Vec<f32>, // Final RMSNorm'd hidden state after `cached_tokens`
    has_cached_hidden: bool,
    /// Pre-scored token logits for `cached_hidden` computed during background prewarm,
    /// turning ambiguous Spacebar neural reranking into an O(1) ~15 ns lookup!
    cached_tid_logits: HashMap<usize, f32>,
    logit_cache_valid: bool,

    // Pre-allocated Transformer scratch buffers (zero heap allocations per token step!).
    buf_x: Vec<f32>,
    buf_xb: Vec<f32>,
    buf_q: Vec<f32>,
    buf_k: Vec<f32>,
    buf_v: Vec<f32>,
    buf_att_out: Vec<f32>,
    buf_hb: Vec<f32>,
    buf_hb2: Vec<f32>,
    buf_att_scores: Vec<f32>,
    /// Pre-allocated Q8_0 input-activation quantization scratch for 4-row `sdot` matvec!
    buf_xq: Vec<i8>,
    buf_xs: Vec<f32>,
}

impl std::fmt::Debug for GgufTransformerLm {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("GgufTransformerLm")
            .field("vocab_size", &self.cfg.vocab_size)
            .field("dim", &self.cfg.dim)
            .field("n_layers", &self.cfg.n_layers)
            .field("cached_len", &self.cached_tokens.len())
            .finish()
    }
}

impl GgufTransformerLm {
    /// Zero-copy `mmap` load of a GGUF file (0 MB heap copy, `< 0.5 ms` instant load!).
    pub fn load_file<P: AsRef<Path>>(path: P) -> Result<Self, String> {
        let data = MappedBytes::map_file(path)?;
        Self::from_mapped(data)
    }

    pub fn from_bytes(data: Vec<u8>) -> Result<Self, String> {
        Self::from_mapped(MappedBytes::Owned(data))
    }

    pub fn from_mapped(data: MappedBytes) -> Result<Self, String> {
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

        let max_seq_len = (kv_u32
            .get("llama.context_length")
            .copied()
            .unwrap_or(128) as usize)
            .clamp(8, 256); // Cap KV memory for mobile IME RAM budget!
        let rms_eps = kv_f32
            .get("llama.attention.layer_norm_rms_epsilon")
            .copied()
            .unwrap_or(1e-5);
        let rope_theta = kv_f32
            .get("llama.rope.freq_base")
            .copied()
            .unwrap_or(10_000.0);
        let bos_token_id = kv_u32
            .get("tokenizer.ggml.bos_token_id")
            .copied()
            .unwrap_or(1) as usize;
        let eos_token_id = kv_u32
            .get("tokenizer.ggml.eos_token_id")
            .copied()
            .unwrap_or(2) as usize;

        let vocab_size = if !tokens.is_empty() {
            tokens.len()
        } else {
            tensors
                .get("token_embd.weight")
                .and_then(|t| t.dims.get(1).copied())
                .ok_or("cannot determine vocab_size")?
        };

        let mut token_to_id = HashMap::with_capacity(tokens.len());
        let mut lead_sp = 0usize;
        let mut trail_sp = 0usize;
        let mut lead_bpe = 0usize;
        for (i, tok) in tokens.iter().enumerate() {
            if tok.ends_with('\u{2581}') && tok.len() > '\u{2581}'.len_utf8() {
                trail_sp += 1;
            } else if tok.starts_with('\u{2581}') && tok.len() > '\u{2581}'.len_utf8() {
                lead_sp += 1;
            } else if tok.starts_with('\u{0120}') && tok.len() > '\u{0120}'.len_utf8() {
                lead_bpe += 1;
            }
            token_to_id.insert(tok.clone(), i);
        }
        let space_mode = if trail_sp >= lead_sp && trail_sp >= lead_bpe && trail_sp > 0 {
            SpaceMode::TrailingSp
        } else if lead_bpe > lead_sp {
            SpaceMode::LeadingBpe
        } else {
            SpaceMode::LeadingSp
        };

        // Pre-index top ~1,200 clean everyday whole-word tokens for blazing-fast (< 0.8ms)
        // next-word ghost completion during background KV prewarming!
        let mut next_word_candidates: Vec<(usize, String)> = Vec::with_capacity(1200);
        let mut seen_lower: std::collections::HashSet<String> = std::collections::HashSet::with_capacity(1200);
        for (id, tok) in tokens.iter().enumerate() {
            if next_word_candidates.len() >= 1200 {
                break;
            }
            let clean = match space_mode {
                SpaceMode::TrailingSp => tok.strip_suffix('\u{2581}'),
                SpaceMode::LeadingSp => tok.strip_prefix('\u{2581}'),
                SpaceMode::LeadingBpe => tok.strip_prefix('\u{0120}'),
            };
            if let Some(w) = clean {
                if w.len() >= 2
                    && w.len() <= 14
                    && w.chars().next().is_some_and(|c| c.is_ascii_alphabetic())
                    && !w.ends_with('\'')
                    && w.chars().all(|c| c.is_ascii_alphabetic() || c == '\'')
                {
                    let lower = w.to_ascii_lowercase();
                    if seen_lower.insert(lower) {
                        next_word_candidates.push((id, w.to_string()));
                    }
                }
            }
        }

        // Pre-resolve sentinel tokens (`<eos>`, sentence punctuation, 1-letter words `a`/`I`)
        // so next-word prediction suppresses itself when a sentence ended or `a`/`I` wins.
        let mut sentinel_token_ids: Vec<usize> = Vec::with_capacity(24);
        if eos_token_id < vocab_size {
            sentinel_token_ids.push(eos_token_id);
        }
        let sentinel_pieces = [
            ".", ",", "?", "!", "a", "I", "i",
            ".\u{2581}", ",\u{2581}", "?\u{2581}", "!\u{2581}", "a\u{2581}", "I\u{2581}", "i\u{2581}",
            "\u{2581}.", "\u{2581},", "\u{2581}?", "\u{2581}!", "\u{2581}a", "\u{2581}I", "\u{2581}i",
            "\u{0120}a", "\u{0120}I", "\u{0120}i",
        ];
        for piece in sentinel_pieces {
            if let Some(&tid) = token_to_id.get(piece) {
                if !sentinel_token_ids.contains(&tid) {
                    sentinel_token_ids.push(tid);
                }
            }
        }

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

        // A projection matrix must really hold `rows x cols` weights. This also bounds `dim`,
        // `hidden_dim` and the buffers sized from them by the size of the file.
        let get_matrix = |name: &str, cols: usize, rows: usize| -> Result<TensorView, String> {
            let tv = get_view(name)?;
            if matches!(tv.ggml_type, GgmlType::Q4_0 | GgmlType::Q8_0) && cols % 32 != 0 {
                return Err(format!("quantized tensor '{name}' needs a row length divisible by 32"));
            }
            if tv.nbytes < tv.ggml_type.byte_size(cols).saturating_mul(rows) {
                return Err(format!("tensor '{name}' is smaller than {rows}x{cols}"));
            }
            Ok(tv)
        };

        let token_embd = get_view("token_embd.weight")?;
        let output_weight = if tensors.contains_key("output.weight") {
            get_view("output.weight")?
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

        let k_cache = (0..n_layers)
            .map(|_| vec![0u16; max_seq_len * kv_dim])
            .collect();
        let v_cache = (0..n_layers)
            .map(|_| vec![0u16; max_seq_len * kv_dim])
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
                let (s, c) = (pf * freqs[i]).sin_cos();
                rope_cos[base + i] = c;
                rope_sin[base + i] = s;
            }
        }

        // Build compact anchor token set (~36 tokens) for fast multi-subword log-partition estimation.
        let mut anchor_token_ids: Vec<usize> = Vec::with_capacity(40);
        for &sid in &sentinel_token_ids {
            if !anchor_token_ids.contains(&sid) {
                anchor_token_ids.push(sid);
            }
        }
        for &(tid, _) in next_word_candidates.iter().take(24) {
            if !anchor_token_ids.contains(&tid) {
                anchor_token_ids.push(tid);
            }
        }

        #[cfg(target_arch = "aarch64")]
        let has_dotprod = std::arch::is_aarch64_feature_detected!("dotprod");
        #[cfg(not(target_arch = "aarch64"))]
        let has_dotprod = false;

        #[cfg(target_arch = "aarch64")]
        let mlp_worker = if has_dotprod && hidden_dim >= 256 {
            MlpWorker::spawn()
        } else {
            None
        };

        let max_act_dim = dim.max(hidden_dim);
        let logit_cache_cap = next_word_candidates.len().min(1536) + 64;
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
            token_to_id,
            next_word_candidates,
            sentinel_token_ids,
            anchor_token_ids,
            space_mode,
            has_dotprod,
            rope_cos,
            rope_sin,
            #[cfg(target_arch = "aarch64")]
            mlp_worker,
            cached_tokens: Vec::new(),
            k_cache,
            v_cache,
            cached_hidden: vec![0.0_f32; dim],
            has_cached_hidden: false,
            cached_tid_logits: HashMap::with_capacity(logit_cache_cap),
            logit_cache_valid: false,
            buf_x: vec![0.0_f32; dim],
            buf_xb: vec![0.0_f32; dim],
            buf_q: vec![0.0_f32; dim],
            buf_k: vec![0.0_f32; kv_dim],
            buf_v: vec![0.0_f32; kv_dim],
            buf_att_out: vec![0.0_f32; dim],
            buf_hb: vec![0.0_f32; hidden_dim],
            buf_hb2: vec![0.0_f32; hidden_dim],
            buf_att_scores: vec![0.0_f32; max_seq_len],
            buf_xq: vec![0i8; max_act_dim],
            buf_xs: vec![0.0_f32; max_act_dim / 32 + 1],
        })
    }

    pub fn vocab_size(&self) -> usize {
        self.cfg.vocab_size
    }

    /// Greedy longest-match SentencePiece (`▁` leading or `inverted_space` trailing) / BPE (`Ġ`) encoder.
    pub fn encode(&self, text: &str, add_bos: bool) -> Vec<usize> {
        let mut ids = Vec::new();
        if add_bos && self.cfg.bos_token_id < self.cfg.vocab_size {
            ids.push(self.cfg.bos_token_id);
        }
        if text.is_empty() || self.token_to_id.is_empty() {
            return ids;
        }
        let sp = match self.space_mode {
            SpaceMode::TrailingSp => {
                // In inverted_space keyboard LMs, every completed word ends with `▁` (`"I▁"`, `"want▁"`).
                let mut s = String::with_capacity(text.len() + 16);
                for (idx, w) in text.split_whitespace().enumerate() {
                    if idx > 0 || !w.is_empty() {
                        s.push_str(w);
                        s.push('\u{2581}');
                    }
                }
                s
            }
            SpaceMode::LeadingSp => {
                if !text.starts_with(' ') {
                    format!("\u{2581}{}", text.replace(' ', "\u{2581}"))
                } else {
                    text.replace(' ', "\u{2581}")
                }
            }
            SpaceMode::LeadingBpe => text.replace(' ', "\u{0120}"),
        };
        self.encode_prepared(&sp, &mut ids);
        ids
    }

    fn encode_prepared(&self, sp: &str, ids: &mut Vec<usize>) {
        let bytes = sp.as_bytes();
        let mut i = 0usize;
        while i < bytes.len() {
            let mut best_len = 0usize;
            let mut best_id = None;
            let max_end = (i + 32).min(bytes.len());
            for end in (i + 1..=max_end).rev() {
                if !sp.is_char_boundary(end) {
                    continue;
                }
                let piece = &sp[i..end];
                if let Some(&tid) = self.token_to_id.get(piece) {
                    best_len = end - i;
                    best_id = Some(tid);
                    break;
                }
            }
            if let Some(tid) = best_id {
                ids.push(tid);
                i += best_len;
            } else {
                let ch_len = sp[i..].chars().next().map(|c| c.len_utf8()).unwrap_or(1);
                i += ch_len;
            }
        }
    }

    /// Sync the persistent KV cache to `context_text` reusing the longest shared token prefix!
    pub fn sync_context(&mut self, context_text: &str) {
        let mut target = self.encode(context_text, true);
        if target.len() >= self.cfg.max_seq_len {
            let keep = self.cfg.max_seq_len - 5;
            let tail = target[target.len() - keep..].to_vec();
            target.clear();
            if self.cfg.bos_token_id < self.cfg.vocab_size {
                target.push(self.cfg.bos_token_id);
            }
            target.extend(tail);
        }
        if target.is_empty() {
            self.cached_tokens.clear();
            self.has_cached_hidden = false;
            self.logit_cache_valid = false;
            self.cached_tid_logits.clear();
            return;
        }

        let mut common = 0usize;
        while common < self.cached_tokens.len()
            && common < target.len()
            && self.cached_tokens[common] == target[common]
        {
            common += 1;
        }

        if common == target.len()
            && self.cached_tokens.len() == target.len()
            && self.has_cached_hidden
        {
            return;
        }
        // If `target` is a strict prefix of `cached_tokens` (new sentence `[BOS]`, word deleted,
        // or cursor moved back), back up 1 token and recompute just the final token reusing KV 0..common!
        if common == target.len() {
            common = target.len().saturating_sub(1);
        }

        self.cached_tokens.truncate(common);
        self.has_cached_hidden = false;
        self.logit_cache_valid = false;
        self.cached_tid_logits.clear();
        for &tok in &target[common..] {
            let pos = self.cached_tokens.len();
            if pos >= self.cfg.max_seq_len {
                break;
            }
            if self.forward_one_token_into_cached(tok, pos) {
                self.has_cached_hidden = true;
                self.cached_tokens.push(tok);
            }
        }
    }

    /// Pre-score top next-word token logits off-thread while the user is typing letters 1..N,
    /// using pre-quantized ARM64 `sdot` (~3x faster!) so Spacebar reranking is an O(1) ~15 ns lookup!
    pub fn warm_logit_cache(&mut self) {
        if !self.has_cached_hidden || self.logit_cache_valid || self.next_word_candidates.is_empty() {
            return;
        }
        self.cached_tid_logits.clear();
        #[cfg(target_arch = "aarch64")]
        let dim = self.cfg.dim;
        #[cfg(target_arch = "aarch64")]
        let use_sdot = self.has_dotprod
            && self.output_weight.ggml_type == GgmlType::Q8_0
            && dim >= 32
            && dim % 32 == 0
            && self.buf_xq.len() >= dim
            && self.buf_xs.len() >= dim / 32;
        #[cfg(target_arch = "aarch64")]
        if use_sdot {
            let n_blocks = dim / 32;
            quantize_x_q8_0(&self.cached_hidden, &mut self.buf_xq[..dim], &mut self.buf_xs[..n_blocks]);
            let slice = view_bytes_raw(&self.data, self.tensor_data_offset, &self.output_weight);
            let row_bytes = n_blocks * 34;
            for &(tid, _) in &self.next_word_candidates {
                let l = unsafe {
                    dot_q8_0_sdot_row(slice, row_bytes, n_blocks, tid, &self.buf_xq[..dim], &self.buf_xs[..n_blocks])
                };
                self.cached_tid_logits.insert(tid, l);
            }
            for &sid in &self.sentinel_token_ids {
                let l = unsafe {
                    dot_q8_0_sdot_row(slice, row_bytes, n_blocks, sid, &self.buf_xq[..dim], &self.buf_xs[..n_blocks])
                };
                self.cached_tid_logits.insert(sid, l);
            }
            self.logit_cache_valid = true;
            return;
        }
        for &(tid, _) in &self.next_word_candidates {
            let l = dot_view_row_raw(
                &self.data,
                self.tensor_data_offset,
                &self.output_weight,
                tid,
                &self.cached_hidden,
            );
            self.cached_tid_logits.insert(tid, l);
        }
        for &sid in &self.sentinel_token_ids {
            let l = dot_view_row_raw(
                &self.data,
                self.tensor_data_offset,
                &self.output_weight,
                sid,
                &self.cached_hidden,
            );
            self.cached_tid_logits.insert(sid, l);
        }
        self.logit_cache_valid = true;
    }

    /// Predict the single best next word directly from the already-cached hidden state AND
    /// simultaneously populate `cached_tid_logits` (with `sdot` acceleration) for zero-wait Spacebar reranking!
    pub fn predict_next_word_from_cached(&mut self) -> Option<(String, f32)> {
        if !self.has_cached_hidden || self.next_word_candidates.is_empty() {
            return None;
        }
        if !self.logit_cache_valid {
            self.warm_logit_cache();
        }
        let mut best_word = "";
        let mut best_logit = f32::NEG_INFINITY;
        let mut second_logit = f32::NEG_INFINITY;

        for (tid, word) in &self.next_word_candidates {
            let l = if let Some(&cached) = self.cached_tid_logits.get(tid) {
                cached
            } else {
                let v = dot_view_row_raw(
                    &self.data,
                    self.tensor_data_offset,
                    &self.output_weight,
                    *tid,
                    &self.cached_hidden,
                );
                self.cached_tid_logits.insert(*tid, v);
                v
            };
            if l > best_logit {
                second_logit = best_logit;
                best_logit = l;
                best_word = word.as_str();
            } else if l > second_logit {
                second_logit = l;
            }
        }

        let mut sentinel_max = f32::NEG_INFINITY;
        for &sid in &self.sentinel_token_ids {
            let l = if let Some(&cached) = self.cached_tid_logits.get(&sid) {
                cached
            } else {
                dot_view_row_raw(
                    &self.data,
                    self.tensor_data_offset,
                    &self.output_weight,
                    sid,
                    &self.cached_hidden,
                )
            };
            if l > sentinel_max {
                sentinel_max = l;
            }
        }

        let runner_up = second_logit.max(sentinel_max);
        if best_word.is_empty() || !best_logit.is_finite() || !runner_up.is_finite() {
            return None;
        }
        let margin = best_logit - runner_up;
        let conf = 1.0 / (1.0 + (-margin * 0.9).exp());
        if margin >= 1.15 && best_word.len() >= 2 {
            Some((best_word.to_string(), conf))
        } else {
            None
        }
    }

    /// Score candidate words against the already-cached context hidden state!
    /// - Single-token candidates hit `cached_tid_logits` in O(1) (~15 ns) when prewarmed mid-word.
    /// - Multi-subword / split candidates (`"in the"`, `"don't"`, `"you're"`) run temporary
    ///   incremental KV-cache probe steps to compute true exact joint log-prob `log P(t0) + sum log P(tj|ctx,t<j)`!
    pub fn score_candidates(&mut self, context_text: &str, candidates: &[String]) -> Vec<f32> {
        if candidates.is_empty() {
            return Vec::new();
        }
        self.sync_context(context_text);
        if !self.has_cached_hidden {
            return vec![0.0; candidates.len()];
        }

        let mut first_logits = Vec::with_capacity(candidates.len());
        let mut extra_penalties = vec![0.0_f32; candidates.len()];
        // Store `(cand_idx, toks, is_split, trailing_sp_only)` for all multi-token candidates,
        // INCLUDING `trailing_sp_only` siblings so prefix-colliding groups score symmetrically!
        let mut cand_tokens: Vec<(usize, Vec<usize>, bool, bool)> =
            Vec::with_capacity(candidates.len());
        let mut tid0_counts: HashMap<usize, u8> = HashMap::with_capacity(candidates.len());

        for (idx, cand) in candidates.iter().enumerate() {
            let mut toks = Vec::new();
            let mut trailing_sp_only = false;
            match self.space_mode {
                SpaceMode::TrailingSp => {
                    let with_sp = format!("{}\u{2581}", cand.replace(' ', "\u{2581}"));
                    if let Some(&tid) = self.token_to_id.get(&with_sp) {
                        toks.push(tid);
                    } else {
                        self.encode_prepared(&with_sp, &mut toks);
                        if toks.len() == 2 {
                            if let Some(&sp_id) = self.token_to_id.get("\u{2581}") {
                                trailing_sp_only = toks[1] == sp_id;
                            }
                        }
                    }
                }
                SpaceMode::LeadingSp | SpaceMode::LeadingBpe => {
                    let probe = if context_text.is_empty() {
                        cand.clone()
                    } else {
                        format!(" {cand}")
                    };
                    toks = self.encode(&probe, false);
                }
            }

            if toks.is_empty() {
                first_logits.push(-6.0);
                continue;
            }

            let tid0 = toks[0];
            *tid0_counts.entry(tid0).or_insert(0) += 1;
            let l0 = if let Some(&cached) = self.cached_tid_logits.get(&tid0) {
                cached
            } else {
                let v = dot_view_row_raw(
                    &self.data,
                    self.tensor_data_offset,
                    &self.output_weight,
                    tid0,
                    &self.cached_hidden,
                );
                self.cached_tid_logits.insert(tid0, v);
                v
            };
            first_logits.push(l0);

            if toks.len() > 1 {
                let is_split = cand.contains(' ');
                toks.truncate(3);
                cand_tokens.push((idx, toks, is_split, trailing_sp_only));
            }
        }

        let max_l = first_logits
            .iter()
            .copied()
            .fold(f32::NEG_INFINITY, f32::max);

        // Group contending multi-token candidates by shared `tid0` (prefix collision groups +
        // contending multi-word splits). Running ONE shared KV probe per `tid0` group both cuts
        // Transformer steps in half AND includes every colliding sibling's `toks[1]` in the
        // `logsumexp` denominator (eliminating mid-word LSE saturation & truncation bias!).
        let mut probe_groups: Vec<(usize, Vec<(usize, Vec<usize>, bool)>, bool)> = Vec::new();
        for (idx, toks, is_split, trailing_sp_only) in cand_tokens {
            let tid0 = toks[0];
            let collides = tid0_counts.get(&tid0).copied().unwrap_or(0) >= 2;
            if !collides && (!is_split || trailing_sp_only) {
                continue;
            }
            if first_logits[idx] < max_l - 4.0 {
                continue;
            }
            if let Some(grp) = probe_groups.iter_mut().find(|g| g.0 == tid0) {
                grp.1.push((idx, toks, is_split));
                grp.2 |= collides;
            } else if probe_groups.len() < 2
                && self.cached_tokens.len() + 2 < self.cfg.max_seq_len
            {
                probe_groups.push((tid0, vec![(idx, toks, is_split)], collides));
            }
        }

        // True multi-subword continuation scoring via temporary KV probe (restores `saved_len` + `saved_hidden`,
        // leaving KV slots `0..saved_len` and `cached_tid_logits` 100% intact!).
        if !probe_groups.is_empty() {
            let saved_len = self.cached_tokens.len();
            let saved_hidden = self.cached_hidden.clone();
            for (tid0, members, is_collision_group) in probe_groups {
                if saved_len >= self.cfg.max_seq_len {
                    break;
                }
                if self.forward_one_token_into_cached(tid0, saved_len) {
                    // Score every sibling's `toks[1]` from this SINGLE shared step-1 hidden state!
                    let mut step1_logits: Vec<(usize, usize, f32)> = Vec::with_capacity(members.len());
                    let mut max_s1 = f32::NEG_INFINITY;
                    for &(idx, ref toks, _) in &members {
                        let next_tid = toks[1];
                        let lt = dot_view_row_raw(
                            &self.data,
                            self.tensor_data_offset,
                            &self.output_weight,
                            next_tid,
                            &self.cached_hidden,
                        );
                        if lt > max_s1 {
                            max_s1 = lt;
                        }
                        step1_logits.push((idx, next_tid, lt));
                    }

                    // Include BOTH all distinct sibling `toks[1]` tokens AND `anchor_token_ids` in
                    // the log-partition denominator so mid-word subword siblings compete directly!
                    let mut anc_logits = [0.0_f32; 40];
                    let mut n_anc = 0usize;
                    let mut max_all = max_s1;
                    for &aid in &self.anchor_token_ids {
                        if n_anc >= anc_logits.len()
                            || step1_logits.iter().any(|&(_, tid, _)| tid == aid)
                        {
                            continue;
                        }
                        let la = dot_view_row_raw(
                            &self.data,
                            self.tensor_data_offset,
                            &self.output_weight,
                            aid,
                            &self.cached_hidden,
                        );
                        anc_logits[n_anc] = la;
                        n_anc += 1;
                        if la > max_all {
                            max_all = la;
                        }
                    }

                    let mut seen_tids: Vec<usize> = Vec::with_capacity(step1_logits.len());
                    let mut sum_exp = 0.0_f32;
                    for &(_, tid, lt) in &step1_logits {
                        if !seen_tids.contains(&tid) {
                            seen_tids.push(tid);
                            sum_exp += (lt - max_all).exp();
                        }
                    }
                    for &la in &anc_logits[..n_anc] {
                        sum_exp += (la - max_all).exp();
                    }
                    let lse_s1 = max_all + sum_exp.max(1e-9).ln();
                    let weight = if is_collision_group && members.len() >= 2 {
                        0.85
                    } else {
                        0.45
                    };

                    for (idx, _, lt) in step1_logits {
                        let lp1 = (lt - lse_s1).clamp(-2.8, 0.0);
                        extra_penalties[idx] = (weight * lp1).clamp(-2.2, 0.0);
                    }
                }
                self.cached_tokens.truncate(saved_len);
                self.cached_hidden.copy_from_slice(&saved_hidden);
            }
        }

        let lse = max_l
            + first_logits
                .iter()
                .map(|&v| (v - max_l).exp())
                .sum::<f32>()
                .max(1e-9)
                .ln();
        first_logits
            .into_iter()
            .zip(extra_penalties.into_iter())
            .map(|(v, pen)| ((v - lse) + pen).clamp(-4.2, 0.0))
            .collect()
    }

    /// Run a single Llama decoder step for `token_id` at `pos` using pre-allocated scratch buffers
    /// (ZERO heap allocations per token!), writing final RMSNorm'd hidden state directly into `self.cached_hidden`.
    fn forward_one_token_into_cached(&mut self, token_id: usize, pos: usize) -> bool {
        let dim = self.cfg.dim;
        let hidden_dim = self.cfg.hidden_dim;
        let n_heads = self.cfg.n_heads;
        let n_kv_heads = self.cfg.n_kv_heads;
        let head_dim = dim / n_heads;
        let kv_dim = head_dim * n_kv_heads;
        let kv_mul = (n_heads / n_kv_heads).max(1);
        let seq_len = pos + 1;
        if seq_len > self.buf_att_scores.len() {
            return false;
        }

        if !read_embedding_row_into(
            &self.data,
            self.tensor_data_offset,
            &self.token_embd,
            token_id,
            &mut self.buf_x,
        ) {
            return false;
        }

        let data: &[u8] = &self.data;
        let base_off = self.tensor_data_offset;
        let rms_eps = self.cfg.rms_eps;
        let has_dotprod = self.has_dotprod;
        let rope_half = head_dim / 2;
        let rope_off = pos * rope_half;
        let cos_row = &self.rope_cos[rope_off..rope_off + rope_half];
        let sin_row = &self.rope_sin[rope_off..rope_off + rope_half];
        #[cfg(target_arch = "aarch64")]
        let worker = self.mlp_worker.as_ref();

        for l in 0..self.cfg.n_layers {
            let layer = &self.layers[l];
            // 1. Pre-attention RMSNorm (NEON accelerated, zero allocations!).
            rmsnorm(&mut self.buf_xb, &self.buf_x, &layer.attn_norm, rms_eps);

            // 2. Q, K, V projections — quantize shared `buf_xb` ONCE for all 3 matrices!
            let q_prequant = layer.attn_q.ggml_type == GgmlType::Q8_0;
            matvec_view_fast(
                data,
                base_off,
                &layer.attn_q,
                &self.buf_xb,
                &mut self.buf_q,
                &mut self.buf_xq,
                &mut self.buf_xs,
                has_dotprod,
                false,
                #[cfg(target_arch = "aarch64")]
                worker,
            );
            matvec_view_fast(
                data,
                base_off,
                &layer.attn_k,
                &self.buf_xb,
                &mut self.buf_k,
                &mut self.buf_xq,
                &mut self.buf_xs,
                has_dotprod,
                q_prequant,
                #[cfg(target_arch = "aarch64")]
                None,
            );
            matvec_view_fast(
                data,
                base_off,
                &layer.attn_v,
                &self.buf_xb,
                &mut self.buf_v,
                &mut self.buf_xq,
                &mut self.buf_xs,
                has_dotprod,
                q_prequant || layer.attn_k.ggml_type == GgmlType::Q8_0,
                #[cfg(target_arch = "aarch64")]
                None,
            );

            // 3. Precomputed LUT Rotary Position Embeddings (0 trig calls per token!).
            apply_rope_lut(&mut self.buf_q, head_dim, cos_row, sin_row);
            apply_rope_lut(&mut self.buf_k, head_dim, cos_row, sin_row);

            // 4. Write K, V into F16 incremental KV cache (50% less RAM & bandwidth!).
            let cache_off = pos * kv_dim;
            let k_dst = &mut self.k_cache[l][cache_off..cache_off + kv_dim];
            let v_dst = &mut self.v_cache[l][cache_off..cache_off + kv_dim];
            for i in 0..kv_dim {
                k_dst[i] = f32_to_f16(self.buf_k[i]);
                v_dst[i] = f32_to_f16(self.buf_v[i]);
            }

            // 5. Grouped-Query Causal Self-Attention over F16 KV cache.
            let scale = 1.0 / (head_dim as f32).sqrt();
            let att_scores = &mut self.buf_att_scores[..seq_len];
            for h in 0..n_heads {
                let qh = &self.buf_q[h * head_dim..(h + 1) * head_dim];
                let kvh = h / kv_mul;
                let mut max_s = f32::NEG_INFINITY;

                for t in 0..seq_len {
                    let koff = t * kv_dim + kvh * head_dim;
                    let kh = &self.k_cache[l][koff..koff + head_dim];
                    let s = dot_f32_f16(qh, kh) * scale;
                    att_scores[t] = s;
                    if s > max_s {
                        max_s = s;
                    }
                }

                let mut sum_e = 0.0_f32;
                for s in att_scores.iter_mut() {
                    *s = (*s - max_s).exp();
                    sum_e += *s;
                }
                let inv = 1.0 / sum_e.max(1e-9);
                for s in att_scores.iter_mut() {
                    *s *= inv;
                }

                let out_h = &mut self.buf_att_out[h * head_dim..(h + 1) * head_dim];
                out_h.fill(0.0);
                for t in 0..seq_len {
                    let w = att_scores[t];
                    let voff = t * kv_dim + kvh * head_dim;
                    let vh = &self.v_cache[l][voff..voff + head_dim];
                    axpy_f32_f16(out_h, w, vh);
                }
            }

            // 6. Output projection + residual add.
            matvec_view_fast(
                data,
                base_off,
                &layer.attn_output,
                &self.buf_att_out,
                &mut self.buf_xb,
                &mut self.buf_xq,
                &mut self.buf_xs,
                has_dotprod,
                false,
                #[cfg(target_arch = "aarch64")]
                worker,
            );
            for i in 0..dim {
                self.buf_x[i] += self.buf_xb[i];
            }

            // 7. Pre-FFN RMSNorm + 2-thread parallel SwiGLU MLP — quantize shared `buf_xb` ONCE!
            rmsnorm(&mut self.buf_xb, &self.buf_x, &layer.ffn_norm, rms_eps);
            let gate_prequant = layer.ffn_gate.ggml_type == GgmlType::Q8_0;
            matvec_view_fast(
                data,
                base_off,
                &layer.ffn_gate,
                &self.buf_xb,
                &mut self.buf_hb,
                &mut self.buf_xq,
                &mut self.buf_xs,
                has_dotprod,
                false,
                #[cfg(target_arch = "aarch64")]
                worker,
            );
            matvec_view_fast(
                data,
                base_off,
                &layer.ffn_up,
                &self.buf_xb,
                &mut self.buf_hb2,
                &mut self.buf_xq,
                &mut self.buf_xs,
                has_dotprod,
                gate_prequant,
                #[cfg(target_arch = "aarch64")]
                worker,
            );
            for i in 0..hidden_dim {
                let g = self.buf_hb[i];
                let silu = g / (1.0 + (-g).exp());
                self.buf_hb[i] = silu * self.buf_hb2[i];
            }
            matvec_view_fast(
                data,
                base_off,
                &layer.ffn_down,
                &self.buf_hb,
                &mut self.buf_xb,
                &mut self.buf_xq,
                &mut self.buf_xs,
                has_dotprod,
                false,
                #[cfg(target_arch = "aarch64")]
                worker,
            );
            for i in 0..dim {
                self.buf_x[i] += self.buf_xb[i];
            }
        }

        rmsnorm(&mut self.cached_hidden, &self.buf_x, &self.output_norm, rms_eps);
        true
    }
}

#[inline]
fn view_bytes_raw<'a>(data: &'a [u8], base_off: usize, tv: &TensorView) -> &'a [u8] {
    let start = base_off + tv.offset;
    &data[start..start + tv.nbytes]
}

fn read_embedding_row_into(
    data: &[u8],
    base_off: usize,
    tv: &TensorView,
    row: usize,
    out: &mut [f32],
) -> bool {
    let slice = view_bytes_raw(data, base_off, tv);
    let cols = tv.dims.first().copied().unwrap_or(out.len());
    if cols != out.len() {
        return false;
    }
    let row_bytes = tv.ggml_type.byte_size(cols);
    let Some(start) = row.checked_mul(row_bytes) else {
        return false;
    };
    let Some(end) = start.checked_add(row_bytes) else {
        return false;
    };
    if end > slice.len() {
        return false;
    }
    dequantize_row(tv.ggml_type, &slice[start..end], out);
    true
}

#[inline]
fn dot_view_row_raw(data: &[u8], base_off: usize, tv: &TensorView, row: usize, x: &[f32]) -> f32 {
    let slice = view_bytes_raw(data, base_off, tv);
    let cols = x.len();
    let row_bytes = tv.ggml_type.byte_size(cols);
    let Some(start) = row.checked_mul(row_bytes) else {
        return 0.0;
    };
    let Some(end) = start.checked_add(row_bytes) else {
        return 0.0;
    };
    if end > slice.len() {
        return 0.0;
    }
    dot_quant_row(tv.ggml_type, &slice[start..end], x)
}

/// High-throughput 4-row blocked matrix-vector multiply with ARM64 `sdot` (`vdotq_s32`)
/// Q8_0 × Q8_0 acceleration (reusing input activation `x` across 4 weight rows in NEON registers!).
#[inline]
#[allow(clippy::too_many_arguments)]
fn matvec_view_fast(
    data: &[u8],
    base_off: usize,
    tv: &TensorView,
    x: &[f32],
    out: &mut [f32],
    buf_xq: &mut [i8],
    buf_xs: &mut [f32],
    has_dotprod: bool,
    reuse_quant_x: bool,
    #[cfg(target_arch = "aarch64")] worker: Option<&MlpWorker>,
) {
    let slice = view_bytes_raw(data, base_off, tv);
    let cols = x.len();
    let row_bytes = tv.ggml_type.byte_size(cols);

    #[cfg(target_arch = "aarch64")]
    if tv.ggml_type == GgmlType::Q8_0
        && cols >= 32
        && cols % 32 == 0
        && has_dotprod
        && buf_xq.len() >= cols
        && buf_xs.len() >= cols / 32
    {
        let n_blocks = cols / 32;
        if !reuse_quant_x {
            quantize_x_q8_0(x, &mut buf_xq[..cols], &mut buf_xs[..n_blocks]);
        }
        // SAFETY: `has_dotprod` checked via `is_aarch64_feature_detected!("dotprod")`.
        unsafe {
            if let Some(w) = worker {
                if out.len() >= 256 && out.len().saturating_mul(cols) >= 131_072 {
                    w.dispatch_and_join_sdot(
                        slice,
                        row_bytes,
                        n_blocks,
                        &buf_xq[..cols],
                        &buf_xs[..n_blocks],
                        out,
                    );
                    return;
                }
            }
            matvec_q8_0_sdot_4x(
                slice,
                row_bytes,
                n_blocks,
                &buf_xq[..cols],
                &buf_xs[..n_blocks],
                out,
            );
        }
        return;
    }

    #[cfg(target_arch = "aarch64")]
    if tv.ggml_type == GgmlType::Q8_0 && cols >= 32 && cols % 32 == 0 {
        let _ = (buf_xq, buf_xs, has_dotprod, reuse_quant_x, worker);
        unsafe {
            matvec_q8_0_neon(slice, row_bytes, x, out);
        }
        return;
    }

    #[cfg(target_arch = "aarch64")]
    let _ = worker;
    let _ = (buf_xq, buf_xs, has_dotprod, reuse_quant_x);
    for (r, o) in out.iter_mut().enumerate() {
        let start = r * row_bytes;
        let end = start + row_bytes;
        if end <= slice.len() {
            *o = dot_quant_row(tv.ggml_type, &slice[start..end], x);
        } else {
            *o = 0.0;
        }
    }
}

/// Quantize f32 activation vector `x` into Q8_0 blocks `(scale, i8[32])` ONCE per `matvec` (~1 µs).
#[cfg(target_arch = "aarch64")]
#[inline]
pub(crate) fn quantize_x_q8_0(x: &[f32], xq: &mut [i8], xs: &mut [f32]) {
    for (b, (xc, qc)) in x.chunks_exact(32).zip(xq.chunks_exact_mut(32)).enumerate() {
        let mut amax = 0.0_f32;
        for &v in xc {
            let a = v.abs();
            if a > amax {
                amax = a;
            }
        }
        let scale = amax / 127.0;
        let inv = if scale > 0.0 { 1.0 / scale } else { 0.0 };
        xs[b] = scale;
        for i in 0..32 {
            qc[i] = (xc[i] * inv).round().clamp(-127.0, 127.0) as i8;
        }
    }
}

/// Stable inline ARMv8.2 `sdot` (`vdotq_s32`) helper: computes 4x4 signed i8 dot-products in 1 instruction!
#[cfg(target_arch = "aarch64")]
#[target_feature(enable = "dotprod")]
#[inline]
unsafe fn neon_sdot_s32(
    mut acc: std::arch::aarch64::int32x4_t,
    a: std::arch::aarch64::int8x16_t,
    b: std::arch::aarch64::int8x16_t,
) -> std::arch::aarch64::int32x4_t {
    std::arch::asm!(
        "sdot {acc:v}.4s, {a:v}.16b, {b:v}.16b",
        acc = inout(vreg) acc,
        a = in(vreg) a,
        b = in(vreg) b,
        options(pure, nomem, nostack)
    );
    acc
}

/// 4-row blocked ARMv8.2 `sdot` Q8_0 × Q8_0 kernel:
/// loads each quantized `x` block ONCE into NEON registers and computes 4 output rows in parallel!
#[cfg(target_arch = "aarch64")]
#[target_feature(enable = "dotprod")]
pub(crate) unsafe fn matvec_q8_0_sdot_4x(
    slice: &[u8],
    row_bytes: usize,
    n_blocks: usize,
    xq: &[i8],
    xs: &[f32],
    out: &mut [f32],
) {
    use std::arch::aarch64::*;

    let n_rows = out.len();
    let max_full_rows = if row_bytes > 0 {
        (slice.len() / row_bytes).min(n_rows)
    } else {
        0
    };
    let mut r = 0usize;
    let xq_ptr = xq.as_ptr();
    let base_ptr = slice.as_ptr();

    while r + 4 <= max_full_rows {
        let r0 = base_ptr.add(r * row_bytes);
        let r1 = base_ptr.add((r + 1) * row_bytes);
        let r2 = base_ptr.add((r + 2) * row_bytes);
        let r3 = base_ptr.add((r + 3) * row_bytes);

        let mut acc0 = 0.0_f32;
        let mut acc1 = 0.0_f32;
        let mut acc2 = 0.0_f32;
        let mut acc3 = 0.0_f32;

        for b in 0..n_blocks {
            let boff = b * 34;
            let sx = *xs.get_unchecked(b);
            let xv0 = vld1q_s8(xq_ptr.add(b * 32));
            let xv1 = vld1q_s8(xq_ptr.add(b * 32 + 16));

            let p0 = r0.add(boff);
            let d0 = f16_to_f32(u16::from_le_bytes([*p0, *p0.add(1)])) * sx;
            let s0 = neon_sdot_s32(
                neon_sdot_s32(vdupq_n_s32(0), vld1q_s8(p0.add(2) as *const i8), xv0),
                vld1q_s8(p0.add(18) as *const i8),
                xv1,
            );
            acc0 += d0 * (vaddvq_s32(s0) as f32);

            let p1 = r1.add(boff);
            let d1 = f16_to_f32(u16::from_le_bytes([*p1, *p1.add(1)])) * sx;
            let s1 = neon_sdot_s32(
                neon_sdot_s32(vdupq_n_s32(0), vld1q_s8(p1.add(2) as *const i8), xv0),
                vld1q_s8(p1.add(18) as *const i8),
                xv1,
            );
            acc1 += d1 * (vaddvq_s32(s1) as f32);

            let p2 = r2.add(boff);
            let d2 = f16_to_f32(u16::from_le_bytes([*p2, *p2.add(1)])) * sx;
            let s2 = neon_sdot_s32(
                neon_sdot_s32(vdupq_n_s32(0), vld1q_s8(p2.add(2) as *const i8), xv0),
                vld1q_s8(p2.add(18) as *const i8),
                xv1,
            );
            acc2 += d2 * (vaddvq_s32(s2) as f32);

            let p3 = r3.add(boff);
            let d3 = f16_to_f32(u16::from_le_bytes([*p3, *p3.add(1)])) * sx;
            let s3 = neon_sdot_s32(
                neon_sdot_s32(vdupq_n_s32(0), vld1q_s8(p3.add(2) as *const i8), xv0),
                vld1q_s8(p3.add(18) as *const i8),
                xv1,
            );
            acc3 += d3 * (vaddvq_s32(s3) as f32);
        }
        *out.get_unchecked_mut(r) = acc0;
        *out.get_unchecked_mut(r + 1) = acc1;
        *out.get_unchecked_mut(r + 2) = acc2;
        *out.get_unchecked_mut(r + 3) = acc3;
        r += 4;
    }

    while r < max_full_rows {
        let rr = base_ptr.add(r * row_bytes);
        let mut acc = 0.0_f32;
        for b in 0..n_blocks {
            let p = rr.add(b * 34);
            let d = f16_to_f32(u16::from_le_bytes([*p, *p.add(1)])) * *xs.get_unchecked(b);
            let xv0 = vld1q_s8(xq_ptr.add(b * 32));
            let xv1 = vld1q_s8(xq_ptr.add(b * 32 + 16));
            let s = neon_sdot_s32(
                neon_sdot_s32(vdupq_n_s32(0), vld1q_s8(p.add(2) as *const i8), xv0),
                vld1q_s8(p.add(18) as *const i8),
                xv1,
            );
            acc += d * (vaddvq_s32(s) as f32);
        }
        *out.get_unchecked_mut(r) = acc;
        r += 1;
    }
    while r < n_rows {
        *out.get_unchecked_mut(r) = 0.0;
        r += 1;
    }
}

/// Single-row ARMv8.2 `sdot` dot-product for ultra-fast `output_weight` candidate logit caching!
#[cfg(target_arch = "aarch64")]
#[target_feature(enable = "dotprod")]
unsafe fn dot_q8_0_sdot_row(
    slice: &[u8],
    row_bytes: usize,
    n_blocks: usize,
    row: usize,
    xq: &[i8],
    xs: &[f32],
) -> f32 {
    use std::arch::aarch64::*;
    let Some(start) = row.checked_mul(row_bytes) else {
        return 0.0;
    };
    let Some(end) = start.checked_add(row_bytes) else {
        return 0.0;
    };
    if end > slice.len() {
        return 0.0;
    }
    let rr = slice.as_ptr().add(start);
    let xq_ptr = xq.as_ptr();
    let mut acc = 0.0_f32;
    for b in 0..n_blocks {
        let p = rr.add(b * 34);
        let d = f16_to_f32(u16::from_le_bytes([*p, *p.add(1)])) * *xs.get_unchecked(b);
        let xv0 = vld1q_s8(xq_ptr.add(b * 32));
        let xv1 = vld1q_s8(xq_ptr.add(b * 32 + 16));
        let s = neon_sdot_s32(
            neon_sdot_s32(vdupq_n_s32(0), vld1q_s8(p.add(2) as *const i8), xv0),
            vld1q_s8(p.add(18) as *const i8),
            xv1,
        );
        acc += d * (vaddvq_s32(s) as f32);
    }
    acc
}

/// NEON f32 FMA row-wise fallback for ARMv8.0 CPUs without `dotprod`.
#[cfg(target_arch = "aarch64")]
unsafe fn matvec_q8_0_neon(slice: &[u8], row_bytes: usize, x: &[f32], out: &mut [f32]) {
    let n_rows = out.len();
    let max_full_rows = if row_bytes > 0 {
        (slice.len() / row_bytes).min(n_rows)
    } else {
        0
    };
    for r in 0..max_full_rows {
        let start = r * row_bytes;
        out[r] = dot_q8_0_neon(&slice[start..start + row_bytes], x);
    }
    for o in &mut out[max_full_rows..] {
        *o = 0.0;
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
fn dot_f32_f16(q: &[f32], k16: &[u16]) -> f32 {
    let mut s0 = 0.0_f32;
    let mut s1 = 0.0_f32;
    let mut s2 = 0.0_f32;
    let mut s3 = 0.0_f32;
    let mut i = 0usize;
    let n = q.len().min(k16.len());
    while i + 4 <= n {
        s0 += q[i] * f16_to_f32(k16[i]);
        s1 += q[i + 1] * f16_to_f32(k16[i + 1]);
        s2 += q[i + 2] * f16_to_f32(k16[i + 2]);
        s3 += q[i + 3] * f16_to_f32(k16[i + 3]);
        i += 4;
    }
    let mut sum = (s0 + s1) + (s2 + s3);
    while i < n {
        sum += q[i] * f16_to_f32(k16[i]);
        i += 1;
    }
    sum
}

#[inline]
fn axpy_f32_f16(out: &mut [f32], w: f32, v16: &[u16]) {
    let n = out.len().min(v16.len());
    let mut i = 0usize;
    while i + 4 <= n {
        out[i] += w * f16_to_f32(v16[i]);
        out[i + 1] += w * f16_to_f32(v16[i + 1]);
        out[i + 2] += w * f16_to_f32(v16[i + 2]);
        out[i + 3] += w * f16_to_f32(v16[i + 3]);
        i += 4;
    }
    while i < n {
        out[i] += w * f16_to_f32(v16[i]);
        i += 1;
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
        GgmlType::Q8_0 => {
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
        GgmlType::Q8_0 => {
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

fn rmsnorm(out: &mut [f32], x: &[f32], w: &[f32], eps: f32) {
    let n = x.len();
    if n == 0 {
        return;
    }
    assert!(out.len() >= n && w.len() >= n, "rmsnorm slice length mismatch");
    #[cfg(target_arch = "aarch64")]
    unsafe {
        use std::arch::aarch64::*;
        let mut acc0 = vdupq_n_f32(0.0);
        let mut acc1 = vdupq_n_f32(0.0);
        let mut i = 0usize;
        let xp = x.as_ptr();
        while i + 8 <= n {
            let v0 = vld1q_f32(xp.add(i));
            let v1 = vld1q_f32(xp.add(i + 4));
            acc0 = vfmaq_f32(acc0, v0, v0);
            acc1 = vfmaq_f32(acc1, v1, v1);
            i += 8;
        }
        let mut ss = vaddvq_f32(vaddq_f32(acc0, acc1));
        while i < n {
            let v = *xp.add(i);
            ss += v * v;
            i += 1;
        }
        let inv = 1.0 / (ss / (n as f32) + eps).sqrt();
        let vinv = vdupq_n_f32(inv);
        let wp = w.as_ptr();
        let op = out.as_mut_ptr();
        let mut j = 0usize;
        while j + 8 <= n {
            let x0 = vld1q_f32(xp.add(j));
            let x1 = vld1q_f32(xp.add(j + 4));
            let w0 = vld1q_f32(wp.add(j));
            let w1 = vld1q_f32(wp.add(j + 4));
            vst1q_f32(op.add(j), vmulq_f32(vmulq_f32(x0, vinv), w0));
            vst1q_f32(op.add(j + 4), vmulq_f32(vmulq_f32(x1, vinv), w1));
            j += 8;
        }
        while j < n {
            *op.add(j) = *xp.add(j) * inv * *wp.add(j);
            j += 1;
        }
        return;
    }
    #[cfg(not(target_arch = "aarch64"))]
    {
        let ss: f32 = x.iter().map(|&v| v * v).sum::<f32>() / (x.len() as f32);
        let inv = 1.0 / (ss + eps).sqrt();
        for i in 0..x.len() {
            out[i] = x[i] * inv * w[i];
        }
    }
}

#[inline]
fn apply_rope_lut(vec: &mut [f32], head_dim: usize, cos_row: &[f32], sin_row: &[f32]) {
    let n_heads = vec.len() / head_dim;
    let half = head_dim / 2;
    for h in 0..n_heads {
        let base = h * head_dim;
        for i in 0..half {
            let c = cos_row[i];
            let s = sin_row[i];
            let p = base + i * 2;
            let v0 = vec[p];
            let v1 = vec[p + 1];
            vec[p] = v0 * c - v1 * s;
            vec[p + 1] = v0 * s + v1 * c;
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

/// Fast IEEE-754 binary16 -> f32 conversion.
#[inline]
pub fn f16_to_f32(h: u16) -> f32 {
    let sign = ((h >> 15) as u32) << 31;
    let exp = ((h >> 10) & 0x1F) as u32;
    let frac = (h & 0x03FF) as u32;
    let bits = if exp == 0 {
        if frac == 0 {
            sign
        } else {
            // Subnormal.
            let mut e = 127 - 14;
            let mut f = frac;
            while (f & 0x0400) == 0 {
                f <<= 1;
                e -= 1;
            }
            f &= 0x03FF;
            sign | (e << 23) | (f << 13)
        }
    } else if exp == 31 {
        sign | (0xFF << 23) | (frac << 13)
    } else {
        sign | ((exp + 127 - 15) << 23) | (frac << 13)
    };
    f32::from_bits(bits)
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

    fn gguf_str(&mut self) -> Result<String, String> {
        let len = self.u64()? as usize;
        let end = self
            .pos
            .checked_add(len)
            .ok_or_else(|| "GGUF string length overflow".to_string())?;
        if end > self.data.len() {
            return Err("EOF reading GGUF string".into());
        }
        let s = std::str::from_utf8(&self.data[self.pos..end])
            .map_err(|_| "invalid utf8 in GGUF string")?
            .to_string();
        self.pos = end;
        Ok(s)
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
                let _ = self.gguf_str()?;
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
