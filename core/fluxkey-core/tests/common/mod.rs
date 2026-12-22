//! Writes small random-weight GGUF keyboard models, tokenizer included, for the tests.

pub const FEATURES: &str =
    "base_v1 inverted_space xbu_char_autocorrect_v1 xc0_swipe_typing_v1 char_embed_mixing_v1";

pub struct Spec {
    pub features: &'static str,
    pub q8: bool,
    pub kv_heads: usize,
    pub seed: u64,
    /// The tokenizer keeps leading, trailing and repeated spaces.
    pub raw_spaces: bool,
    /// Extra metadata strings.
    pub extra: Vec<(&'static str, &'static str)>,
}

impl Default for Spec {
    fn default() -> Self {
        Self {
            features: FEATURES,
            q8: true,
            kv_heads: 2,
            seed: 1,
            raw_spaces: false,
            extra: Vec::new(),
        }
    }
}

pub const DIM: usize = 64;
const HEADS: usize = 4;
const HIDDEN: usize = 96;
const LAYERS: usize = 2;

pub struct Rng(pub u64);

impl Rng {
    pub fn next(&mut self) -> u64 {
        self.0 ^= self.0 << 13;
        self.0 ^= self.0 >> 7;
        self.0 ^= self.0 << 17;
        self.0
    }
    pub fn below(&mut self, n: usize) -> usize {
        (self.next() >> 20) as usize % n
    }
    pub fn unit(&mut self) -> f32 {
        (self.next() >> 40) as f32 / (1u64 << 24) as f32
    }
    fn normal(&mut self) -> f32 {
        (0..12).map(|_| self.unit()).sum::<f32>() - 6.0
    }
}

/// `(text, score, SentencePiece type)` in id order.
pub fn pieces() -> Vec<(String, f32, u64)> {
    let mut p: Vec<(String, f32, u64)> = vec![
        ("<unk>".into(), 0.0, 2),
        ("<s>".into(), 0.0, 3),
        ("</s>".into(), 0.0, 3),
    ];
    for s in ["<XBU>", "<XBC>", "<XEC>", "<XC0>"] {
        p.push((s.into(), 0.0, 3));
    }
    p.extend(('A'..='Z').map(|c| (format!("<CHAR_{c}>"), 0.0, 3)));
    let words = "the\u{2581} hello\u{2581} Hello\u{2581} I\u{2581} in\u{2581} you\u{2581} . , .\u{2581} \
                 ,\u{2581} -\u{2581} 't\u{2581} 's\u{2581} ing\u{2581} ed\u{2581} er\u{2581} ing th he key board\u{2581} type \
                 don com put US\u{2581} \u{2581} ' - ? 1 2";
    p.extend(
        words
            .split(' ')
            .filter(|w| !w.is_empty())
            .map(|w| (w.to_string(), 0.0, 1)),
    );
    p.extend(
        ('a'..='z')
            .chain('A'..='Z')
            .map(|c| (c.to_string(), 0.0, 1)),
    );
    for (i, x) in p.iter_mut().enumerate().filter(|(_, x)| x.2 == 1) {
        // Longer pieces score higher, so segmentation prefers them.
        x.1 = -12.0 + x.0.chars().count() as f32 - i as f32 * 0.001;
    }
    p
}

fn varint(out: &mut Vec<u8>, mut v: u64) {
    while v >= 0x80 {
        out.push(v as u8 | 0x80);
        v >>= 7;
    }
    out.push(v as u8);
}

fn field(out: &mut Vec<u8>, number: u64, bytes: &[u8]) {
    varint(out, number << 3 | 2);
    varint(out, bytes.len() as u64);
    out.extend(bytes);
}

fn spm_proto(raw_spaces: bool) -> Vec<u8> {
    let mut out = Vec::new();
    for (text, score, kind) in pieces() {
        let mut p = Vec::new();
        field(&mut p, 1, text.as_bytes());
        p.push(2 << 3 | 5);
        p.extend(score.to_le_bytes());
        varint(&mut p, 3 << 3);
        varint(&mut p, kind);
        field(&mut out, 1, &p);
    }
    let mut trainer = Vec::new();
    varint(&mut trainer, 24 << 3); // treat_whitespace_as_suffix
    varint(&mut trainer, 1);
    field(&mut out, 2, &trainer);
    if raw_spaces {
        // add_dummy_prefix and remove_extra_whitespaces off
        field(&mut out, 3, &[3 << 3, 0, 4 << 3, 0]);
    }
    out
}

fn string(out: &mut Vec<u8>, s: &str) {
    out.extend((s.len() as u64).to_le_bytes());
    out.extend(s.as_bytes());
}

fn quantise(values: &[f32]) -> Vec<u8> {
    let mut out = Vec::new();
    for block in values.chunks(32) {
        let max = block.iter().fold(0.0_f32, |m, v| m.max(v.abs()));
        let scale = max / 127.0;
        out.extend(fluxkey_core::gguf_lm::f32_to_f16(scale).to_le_bytes());
        out.extend(block.iter().map(|v| (v / scale).round() as i8 as u8));
    }
    out
}

/// Byte offset at which the tensor data starts, and the file.
pub fn build(spec: &Spec) -> (usize, Vec<u8>) {
    let vocab = pieces().len();
    let kv = DIM / HEADS * spec.kv_heads;
    let mut tensors: Vec<(String, Vec<usize>)> = vec![
        ("token_embd.weight".into(), vec![DIM, vocab]),
        ("output.weight".into(), vec![DIM, vocab]),
        ("output_norm.weight".into(), vec![DIM]),
    ];
    for l in 0..LAYERS {
        for (name, dims) in [
            ("attn_norm", vec![DIM]),
            ("attn_q", vec![DIM, DIM]),
            ("attn_k", vec![DIM, kv]),
            ("attn_v", vec![DIM, kv]),
            ("attn_output", vec![DIM, DIM]),
            ("ffn_norm", vec![DIM]),
            ("ffn_gate", vec![DIM, HIDDEN]),
            ("ffn_up", vec![DIM, HIDDEN]),
            ("ffn_down", vec![HIDDEN, DIM]),
        ] {
            tensors.push((format!("blk.{l}.{name}.weight"), dims));
        }
    }

    let mut strings = vec![
        ("general.architecture", "llama"),
        ("keyboardlm.features", spec.features),
        ("keyboardlm.ext_tokenizer_type", "sentencepiece"),
    ];
    strings.extend(&spec.extra);
    let numbers = [
        ("llama.embedding_length", DIM),
        ("llama.feed_forward_length", HIDDEN),
        ("llama.block_count", LAYERS),
        ("llama.attention.head_count", HEADS),
        ("llama.attention.head_count_kv", spec.kv_heads),
        ("llama.context_length", 64),
        ("llama.rope.dimension_count", DIM / HEADS),
    ];

    let mut out = b"GGUF".to_vec();
    out.extend(3u32.to_le_bytes());
    out.extend((tensors.len() as u64).to_le_bytes());
    out.extend((strings.len() as u64 + numbers.len() as u64 + 2).to_le_bytes());
    for (k, v) in strings {
        string(&mut out, k);
        out.extend(8u32.to_le_bytes());
        string(&mut out, v);
    }
    for (k, v) in numbers {
        string(&mut out, k);
        out.extend(4u32.to_le_bytes());
        out.extend((v as u32).to_le_bytes());
    }
    string(&mut out, "tokenizer.ggml.tokens");
    out.extend(9u32.to_le_bytes());
    out.extend(8u32.to_le_bytes());
    out.extend((vocab as u64).to_le_bytes());
    for (text, ..) in pieces() {
        string(&mut out, &text);
    }
    let proto = spm_proto(spec.raw_spaces);
    string(&mut out, "keyboardlm.ext_tokenizer_data");
    out.extend(9u32.to_le_bytes());
    out.extend(0u32.to_le_bytes());
    out.extend((proto.len() as u64).to_le_bytes());
    out.extend(proto);

    let mut rng = Rng(spec.seed.wrapping_mul(0x9E37_79B9_7F4A_7C15) | 1);
    let mut data = Vec::new();
    for (name, dims) in &tensors {
        let n: usize = dims.iter().product();
        let norm = dims.len() == 1;
        let sd = match name.as_str() {
            "output.weight" => 0.35,
            "token_embd.weight" => 0.5,
            _ => 0.13,
        };
        let values: Vec<f32> = (0..n)
            .map(|_| {
                if norm {
                    1.0 + 0.1 * rng.normal()
                } else {
                    sd * rng.normal()
                }
            })
            .collect();
        string(&mut out, name);
        out.extend((dims.len() as u32).to_le_bytes());
        for &d in dims {
            out.extend((d as u64).to_le_bytes());
        }
        let q8 = spec.q8 && !norm;
        out.extend(if q8 { 8u32 } else { 0 }.to_le_bytes());
        out.extend((data.len() as u64).to_le_bytes());
        if q8 {
            data.extend(quantise(&values));
        } else {
            data.extend(values.iter().flat_map(|v| v.to_le_bytes()));
        }
        data.resize(data.len().next_multiple_of(32), 0);
    }
    out.resize(out.len().next_multiple_of(32), 0);
    let start = out.len();
    out.extend(data);
    (start, out)
}
