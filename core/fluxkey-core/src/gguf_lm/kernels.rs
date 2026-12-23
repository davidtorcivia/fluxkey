//! Arithmetic of the transformer, several inputs at a time.
//!
//! A phone spends most of a step fetching weights from memory, so every matrix is read once and
//! applied to all inputs ("rows") of a batch: `matmul_q8` keeps four matrix rows in registers and
//! runs the inputs past them. The rows are stored for that (`pack`), so the weights are one stream
//! from start to end and no kernel has to gather its sums from several registers.
//!
//! Every kernel computes the same thing in the same order: exact integer sums over blocks of 32,
//! then `acc = fma(acc, matrix_scale * input_scale, sum)` block by block. Results are therefore
//! identical to the last bit on every CPU and whatever else is in the batch.
//!
//! `sdot`, `smmla` and the half-precision conversions are written as `asm!`: their intrinsics are
//! unstable (`vmmlaq_s32`) or need Rust 1.98 (`vdotq_s32`) and 1.94 (`vcvt_f32_f16`).

/// Most tokens in one pass; larger batches are split. Beyond this the buffers would leave the L2
/// cache, and a single pass would keep `stop` waiting.
pub const MAX_BATCH: usize = 32;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Isa {
    /// Plain Rust; also the reference in tests.
    Scalar,
    /// Any 64-bit ARM.
    #[cfg(target_arch = "aarch64")]
    Neon,
    /// FEAT_DotProd: nearly every phone since 2018.
    #[cfg(target_arch = "aarch64")]
    DotProd,
    /// FEAT_I8MM: Armv8.6/v9 cores (Cortex-X2, A710, A510 and later).
    #[cfg(target_arch = "aarch64")]
    I8mm,
    /// With FMA and F16C.
    #[cfg(target_arch = "x86_64")]
    Avx2,
}

impl Isa {
    /// What this CPU can run, best last.
    pub fn available() -> Vec<Self> {
        #[allow(unused_mut)]
        let mut list = vec![Self::Scalar];
        #[cfg(target_arch = "aarch64")]
        {
            use std::arch::is_aarch64_feature_detected as has;
            list.push(Self::Neon);
            if has!("dotprod") {
                list.push(Self::DotProd);
                if has!("i8mm") {
                    list.push(Self::I8mm);
                }
            }
        }
        #[cfg(target_arch = "x86_64")]
        if is_x86_feature_detected!("avx2")
            && is_x86_feature_detected!("fma")
            && is_x86_feature_detected!("f16c")
        {
            list.push(Self::Avx2);
        }
        list
    }

    pub fn detect() -> Self {
        Self::available().pop().unwrap_or(Self::Scalar)
    }
}

/// Defines a function of plain Rust that is also compiled for AVX2+FMA. On ARM the plain version
/// already uses NEON. `mul_add` is one instruction on both.
macro_rules! simd_fn {
    ($(#[$doc:meta])* pub fn $name:ident($($arg:ident: $ty:ty),* $(,)?) $(-> $ret:ty)? $body:block) => {
        $(#[$doc])*
        #[inline]
        pub fn $name(isa: Isa, $($arg: $ty),*) $(-> $ret)? {
            #[inline(always)]
            fn plain($($arg: $ty),*) $(-> $ret)? $body
            #[cfg(target_arch = "x86_64")]
            if isa == Isa::Avx2 {
                #[target_feature(enable = "avx2,fma,f16c")]
                unsafe fn wide($($arg: $ty),*) $(-> $ret)? {
                    plain($($arg),*)
                }
                // SAFETY: `Isa::Avx2` exists only where these features were detected.
                return unsafe { wide($($arg),*) };
            }
            let _ = isa;
            plain($($arg),*)
        }
    };
}

/// `e^x`, at most 2 units in the last place off; `x` is limited to -87.3..88. NaN stays NaN.
///
/// Arm's optimized-routines algorithm (as in ggml's `ggml_v_expf`) without its overflow branch.
#[inline(always)]
fn exp(x: f32) -> f32 {
    let x = if x < -87.3 { -87.3 } else { x };
    let x = if x > 88.0 { 88.0 } else { x };
    let shift = 12_582_912.0_f32; // 1.5 * 2^23: adding it rounds to an integer in the low bits
    let z = x.mul_add(std::f32::consts::LOG2_E, shift);
    let n = z - shift;
    // ln 2 in two parts
    let b = n.mul_add(-f32::from_bits(0x3F31_7200), x);
    let b = n.mul_add(-f32::from_bits(0x35BF_BE8E), b);
    let k = f32::from_bits((z.to_bits() << 23).wrapping_add(1.0_f32.to_bits()));
    let u = b * b;
    let hi = b.mul_add(f32::from_bits(0x3C07_2010), f32::from_bits(0x3D2B_9F17));
    let lo = b.mul_add(f32::from_bits(0x3E2A_AF33), f32::from_bits(0x3EFF_FEDB));
    let j = u.mul_add(hi.mul_add(u, lo), b * f32::from_bits(0x3F7F_FFF6));
    k.mul_add(j, k)
}

#[inline(always)]
fn add_up(lanes: [f32; 16]) -> f32 {
    let half: [f32; 8] = std::array::from_fn(|i| lanes[i] + lanes[i + 8]);
    let quarter: [f32; 4] = std::array::from_fn(|i| half[i] + half[i + 4]);
    (quarter[0] + quarter[2]) + (quarter[1] + quarter[3])
}

#[inline(always)]
fn dot_lanes(a: &[f32], b: &[f32]) -> f32 {
    let mut acc = [0.0_f32; 16];
    let (mut ca, mut cb) = (a.chunks_exact(16), b.chunks_exact(16));
    for (x, y) in (&mut ca).zip(&mut cb) {
        for i in 0..16 {
            acc[i] = x[i].mul_add(y[i], acc[i]);
        }
    }
    let rest = ca.remainder().iter().zip(cb.remainder());
    rest.fold(add_up(acc), |s, (x, y)| x.mul_add(*y, s))
}

simd_fn! {
    /// `out = x * w / sqrt(mean(x^2) + eps)`
    pub fn rmsnorm(out: &mut [f32], x: &[f32], w: &[f32], eps: f32) {
        let inv = 1.0 / (dot_lanes(x, x) / x.len() as f32 + eps).sqrt();
        for ((o, &x), &w) in out.iter_mut().zip(x).zip(w) {
            *o = x * inv * w;
        }
    }
}

simd_fn! {
    pub fn add_assign(a: &mut [f32], b: &[f32]) {
        a.iter_mut().zip(b).for_each(|(a, &b)| *a += b);
    }
}

simd_fn! {
    /// Rotate the pairs `(v[2i], v[2i+1])` of every head by the angles of one position.
    pub fn rope(v: &mut [f32], cos: &[f32], sin: &[f32]) {
        for head in v.chunks_exact_mut(2 * cos.len()) {
            for ((p, &c), &s) in head.chunks_exact_mut(2).zip(cos).zip(sin) {
                (p[0], p[1]) = (p[0] * c - p[1] * s, p[0] * s + p[1] * c);
            }
        }
    }
}

simd_fn! {
    /// SwiGLU: `gate = gate * sigmoid(gate) * up`
    pub fn silu_mul(gate: &mut [f32], up: &[f32]) {
        for (g, &u) in gate.iter_mut().zip(up) {
            *g = *g / (1.0 + exp(-*g)) * u;
        }
    }
}

simd_fn! {
    /// `out[t] = q . m[t] * scale` for consecutive rows of `m`.
    pub fn dot_rows(q: &[f32], m: &[f32], scale: f32, out: &mut [f32]) {
        for (o, k) in out.iter_mut().zip(m.chunks_exact(q.len())) {
            *o = dot_lanes(q, k) * scale;
        }
    }
}

simd_fn! {
    pub fn softmax(s: &mut [f32]) {
        let max = s.iter().copied().fold(f32::NEG_INFINITY, f32::max);
        s.iter_mut().for_each(|v| *v = exp(*v - max));
        let inv = 1.0 / s.iter().sum::<f32>();
        s.iter_mut().for_each(|v| *v *= inv);
    }
}

simd_fn! {
    /// `out = sum of w[t] * m[t]` over the rows given by `rows`, in that order.
    pub fn weighted_sum(w: &[f32], m: &[f32], rows: &[u32], out: &mut [f32]) {
        let width = out.len();
        let mut chunks = out.chunks_exact_mut(16);
        let mut at = 0;
        for o in &mut chunks {
            let mut acc = [0.0_f32; 16];
            for (&w, &t) in w.iter().zip(rows) {
                let from = t as usize * width + at;
                let v: &[f32; 16] = m[from..from + 16].try_into().unwrap();
                for i in 0..16 {
                    acc[i] = w.mul_add(v[i], acc[i]);
                }
            }
            o.copy_from_slice(&acc);
            at += 16;
        }
        for o in chunks.into_remainder() {
            let each = w.iter().zip(rows);
            *o = each.fold(0.0, |s, (&w, &t)| w.mul_add(m[t as usize * width + at], s));
            at += 1;
        }
    }
}

simd_fn! {
    /// Sum of `e^(l - c)`.
    pub fn exp_sum(l: &[f32], c: f32) -> f32 {
        let mut acc = [0.0_f32; 16];
        let mut chunks = l.chunks_exact(16);
        for x in &mut chunks {
            for i in 0..16 {
                acc[i] += exp(x[i] - c);
            }
        }
        chunks.remainder().iter().fold(add_up(acc), |s, &x| s + exp(x - c))
    }
}

simd_fn! {
    /// Largest value, ignoring NaN.
    pub fn max(l: &[f32]) -> f32 {
        let mut acc = [f32::NEG_INFINITY; 16];
        let mut chunks = l.chunks_exact(16);
        let larger = |m: f32, x: f32| if x > m { x } else { m };
        for x in &mut chunks {
            for i in 0..16 {
                acc[i] = larger(acc[i], x[i]);
            }
        }
        let rest = chunks.remainder().iter().fold(f32::NEG_INFINITY, |m, &x| larger(m, x));
        acc.into_iter().fold(rest, larger)
    }
}

/// IEEE half to single precision.
pub fn widen(isa: Isa, h: &[u16], out: &mut [f32]) {
    assert_eq!(h.len(), out.len());
    let mut done = 0;
    #[cfg(target_arch = "aarch64")]
    if isa != Isa::Scalar {
        // SAFETY: base Armv8.0 instructions; both slices hold the 4 values accessed.
        unsafe {
            while done + 4 <= h.len() {
                let v = arm::widen4(std::arch::aarch64::vld1_u16(h.as_ptr().add(done)));
                std::arch::aarch64::vst1q_f32(out.as_mut_ptr().add(done), v);
                done += 4;
            }
        }
    }
    #[cfg(target_arch = "x86_64")]
    if isa == Isa::Avx2 {
        // SAFETY: `Isa::Avx2` includes F16C.
        done = unsafe { x86::widen(h, out) };
    }
    let _ = isa;
    for (o, &h) in out[done..].iter_mut().zip(&h[done..]) {
        *o = super::f16_to_f32(h);
    }
}

/// IEEE single to half precision, rounding to nearest even.
pub fn narrow(isa: Isa, f: &[f32], out: &mut [u16]) {
    assert_eq!(f.len(), out.len());
    let mut done = 0;
    #[cfg(target_arch = "aarch64")]
    if isa != Isa::Scalar {
        // SAFETY: as in `widen`.
        unsafe {
            while done + 4 <= f.len() {
                let v = arm::narrow4(std::arch::aarch64::vld1q_f32(f.as_ptr().add(done)));
                std::arch::aarch64::vst1_u16(out.as_mut_ptr().add(done), v);
                done += 4;
            }
        }
    }
    #[cfg(target_arch = "x86_64")]
    if isa == Isa::Avx2 {
        // SAFETY: `Isa::Avx2` includes F16C.
        done = unsafe { x86::narrow(f, out) };
    }
    let _ = isa;
    for (o, &f) in out[done..].iter_mut().zip(&f[done..]) {
        *o = super::f32_to_f16(f);
    }
}

/// Inputs rounded to 8 bits: per block of 32 a scale and `i8` values in -127..=127.
#[derive(Default)]
pub struct Quantised {
    n: usize,
    blocks: usize,
    q: Vec<i8>,
    scales: Vec<f32>,
    /// For `smmla`: inputs 2k and 2k+1 merged in units of 8 bytes, scales as `[a, b, a, b]`.
    #[cfg(target_arch = "aarch64")]
    pairs: (Vec<i8>, Vec<f32>),
}

impl Quantised {
    /// Round the rows of `x`, `cols` values each.
    pub fn set(&mut self, isa: Isa, x: &[f32], cols: usize) {
        assert!(cols > 0 && cols % 32 == 0 && x.len() % cols == 0);
        (self.n, self.blocks) = (x.len() / cols, cols / 32);
        self.q.resize(x.len(), 0);
        self.scales.resize(x.len() / 32, 0.0);
        match isa {
            Isa::Scalar => super::quantize_x_q8_0(x, &mut self.q, &mut self.scales),
            // SAFETY: the `Isa` values exist only on CPUs with the features.
            #[cfg(target_arch = "aarch64")]
            _ => unsafe { arm::quantise(x, &mut self.q, &mut self.scales) },
            #[cfg(target_arch = "x86_64")]
            Isa::Avx2 => unsafe { x86::quantise(x, &mut self.q, &mut self.scales) },
        }
        #[cfg(target_arch = "aarch64")]
        if isa == Isa::I8mm {
            self.merge_pairs(cols);
        }
    }

    #[cfg(target_arch = "aarch64")]
    fn merge_pairs(&mut self, cols: usize) {
        let (q, s) = (&mut self.pairs.0, &mut self.pairs.1);
        q.clear();
        s.clear();
        for pair in self.q.chunks_exact(2 * cols) {
            let (a, b) = pair.split_at(cols);
            for (a, b) in a.chunks_exact(8).zip(b.chunks_exact(8)) {
                q.extend_from_slice(a);
                q.extend_from_slice(b);
            }
        }
        for pair in self.scales.chunks_exact(2 * self.blocks) {
            let (a, b) = pair.split_at(self.blocks);
            a.iter().zip(b).for_each(|(&a, &b)| s.extend([a, b, a, b]));
        }
    }
}

/// Bytes of one Q8_0 block: an f16 scale and 32 `i8`.
const BLOCK: usize = 34;

/// How far before their use the weights are fetched, in bytes. On x86, with the weights in no cache,
/// this takes a tap from 10.0 to 6.0 ms, although the hardware sees one plain stream. 2560 was worse
/// and 8192 no better there; ARM has not been measured.
#[cfg(any(target_arch = "aarch64", target_arch = "x86_64"))]
const AHEAD: usize = 4096;

/// Store every four rows of a Q8_0 matrix as one: per block of 32 columns the four scales, then four
/// bytes of each row in turn. This is ggml's `block_q8_0x4` with an interleave of 4, made for SDOT by
/// lane; `zip` turns it into what SMMLA wants. The size stays the same. Up to three rows at the end
/// stay as they are.
pub fn pack(m: &mut [u8], cols: usize) {
    let row = cols / 32 * BLOCK;
    let mut old = vec![0; 4 * row];
    for four in m.chunks_exact_mut(4 * row) {
        old.copy_from_slice(four);
        for (b, to) in four.chunks_exact_mut(4 * BLOCK).enumerate() {
            for r in 0..4 {
                let from = &old[r * row + b * BLOCK..][..BLOCK];
                to[2 * r..][..2].copy_from_slice(&from[..2]);
                for (c, bytes) in from[2..].chunks_exact(4).enumerate() {
                    to[8 + 16 * c + 4 * r..][..4].copy_from_slice(bytes);
                }
            }
        }
    }
}

/// Row `row` of a matrix `pack` has seen, as plain Q8_0 blocks. `None` if there is no such row.
pub fn unpack_row(m: &[u8], cols: usize, row: usize) -> Option<Vec<u8>> {
    let bytes = cols / 32 * BLOCK;
    let start = row.checked_mul(bytes).filter(|s| s + bytes <= m.len())?;
    let r = row % 4;
    let Some(four) = m[start - r * bytes..].get(..4 * bytes) else {
        return Some(m[start..start + bytes].to_vec());
    };
    let mut out = Vec::with_capacity(bytes);
    for block in four.chunks_exact(4 * BLOCK) {
        out.extend_from_slice(&block[2 * r..][..2]);
        block[8..].chunks_exact(16).for_each(|c| out.extend_from_slice(&c[4 * r..][..4]));
    }
    Some(out)
}

/// Packed matrix `m` times every input: `out[j * rows + r]` is matrix row `r` times input `j`, for
/// `rows = out.len() / inputs`. `m` starts at a multiple of four rows and `rows` is one too, unless
/// it reaches to the end of the matrix.
pub fn matmul_q8(isa: Isa, m: &[u8], x: &Quantised, out: &mut [f32]) {
    if x.n == 0 {
        return;
    }
    let (rows, row) = (out.len() / x.n, x.blocks * BLOCK);
    assert!(rows * x.n == out.len() && m.len() >= rows * row);
    let whole = rows / 4 * 4;
    // SAFETY: `out` has room for `whole <= rows` values from `j * rows` on for each input `j`.
    unsafe { whole_groups(isa, &m[..whole * row], x, out.as_mut_ptr(), rows) };
    if whole < rows {
        // Fill the last rows up to four.
        let mut w = m[whole * row..rows * row].to_vec();
        w.resize(4 * row, 0);
        pack(&mut w, x.blocks * 32);
        let mut last = vec![0.0; 4 * x.n];
        // SAFETY: as above, with room for four values per input.
        unsafe { whole_groups(isa, &w, x, last.as_mut_ptr(), 4) };
        for (o, l) in out.chunks_exact_mut(rows).zip(last.chunks_exact(4)) {
            o[whole..].copy_from_slice(&l[..rows - whole]);
        }
    }
}

/// Matrix row `r` times input `j`, to `out[j * stride + r]`, for all rows in `m` and all inputs.
///
/// # Safety
/// `out` must be writable at those places and `isa` be one of `Isa::available()`.
unsafe fn whole_groups(isa: Isa, m: &[u8], x: &Quantised, out: *mut f32, stride: usize) {
    match isa {
        Isa::Scalar => scalar(m, x, out, stride),
        #[cfg(target_arch = "aarch64")]
        Isa::Neon => arm::matmul_neon(m, x, out, stride),
        #[cfg(target_arch = "aarch64")]
        Isa::DotProd => arm::matmul_dotprod(m, x, out, stride),
        #[cfg(target_arch = "aarch64")]
        Isa::I8mm => arm::matmul_i8mm(m, x, out, stride),
        #[cfg(target_arch = "x86_64")]
        Isa::Avx2 => x86::matmul(m, x, out, stride),
    }
}

/// Defines a function that takes `m` four rows at a time past all inputs, as many inputs at once as
/// the kernels allow. Each kernel gets the four rows, the first input and where its results go.
#[cfg(any(target_arch = "aarch64", target_arch = "x86_64"))]
macro_rules! groups {
    ($features:literal, $name:ident: $($n:literal => $kernel:expr),+) => {
        #[target_feature(enable = $features)]
        pub unsafe fn $name(m: &[u8], x: &Quantised, out: *mut f32, stride: usize) {
            for (g, w) in m.chunks_exact(4 * x.blocks * BLOCK).enumerate() {
                let mut j = 0;
                $(while x.n - j >= $n {
                    $kernel(w.as_ptr(), x, j, out.add(j * stride + 4 * g), stride);
                    j += $n;
                })+
            }
        }
    };
}

unsafe fn scalar(m: &[u8], x: &Quantised, out: *mut f32, stride: usize) {
    for (g, four) in m.chunks_exact(4 * x.blocks * BLOCK).enumerate() {
        let inputs = x.q.chunks_exact(x.blocks * 32).zip(x.scales.chunks_exact(x.blocks));
        for (j, (q, scales)) in inputs.enumerate() {
            let mut acc = [0.0_f32; 4];
            let blocks = four.chunks_exact(4 * BLOCK).zip(q.chunks_exact(32));
            for ((w, q), &s) in blocks.zip(scales) {
                for (r, acc) in acc.iter_mut().enumerate() {
                    let d = super::f16_to_f32(u16::from_le_bytes([w[2 * r], w[2 * r + 1]]));
                    let product = |i: usize| {
                        i32::from(w[8 + i / 4 * 16 + r * 4 + i % 4] as i8) * i32::from(q[i])
                    };
                    let sum: i32 = (0..32).map(product).sum();
                    *acc = (d * s).mul_add(sum as f32, *acc);
                }
            }
            out.add(j * stride + 4 * g).cast::<[f32; 4]>().write_unaligned(acc);
        }
    }
}

/// The SDOT kernel on a single input, under the name the engine's own tests use.
///
/// # Safety
/// The CPU must have FEAT_DotProd.
#[cfg(all(test, target_arch = "aarch64"))]
pub(crate) unsafe fn matvec_q8_0_sdot_4x(
    m: &[u8],
    _row_bytes: usize,
    blocks: usize,
    q: &[i8],
    scales: &[f32],
    out: &mut [f32],
) {
    let (mut m, q, scales) = (m.to_vec(), q.to_vec(), scales.to_vec());
    pack(&mut m, blocks * 32);
    matmul_q8(Isa::DotProd, &m, &Quantised { n: 1, blocks, q, scales, ..Default::default() }, out);
}

#[cfg(target_arch = "aarch64")]
mod arm {
    use super::{Quantised, AHEAD, BLOCK};
    use std::arch::aarch64::*;
    use std::arch::asm;

    /// FCVTL, base Armv8.0.
    #[inline]
    #[target_feature(enable = "neon")]
    pub unsafe fn widen4(h: uint16x4_t) -> float32x4_t {
        let out: float32x4_t;
        asm!("fcvtl {0:v}.4s, {1:v}.4h", out(vreg) out, in(vreg) h, options(pure, nomem, nostack, preserves_flags));
        out
    }

    /// FCVTN, base Armv8.0. Rounds as FPCR says: to nearest even unless someone changed it.
    #[inline]
    #[target_feature(enable = "neon")]
    pub unsafe fn narrow4(f: float32x4_t) -> uint16x4_t {
        let out: uint16x4_t;
        asm!("fcvtn {0:v}.4h, {1:v}.4s", out(vreg) out, in(vreg) f, options(pure, nomem, nostack, preserves_flags));
        out
    }

    /// `b` contributes the four bytes of lane `L`.
    #[inline]
    #[target_feature(enable = "neon,dotprod")]
    unsafe fn sdot<const L: usize>(mut acc: int32x4_t, a: int8x16_t, b: int8x16_t) -> int32x4_t {
        asm!("sdot {0:v}.4s, {1:v}.16b, {2:v}.4b[{l}]", inout(vreg) acc, in(vreg) a, in(vreg) b, l = const L, options(pure, nomem, nostack, preserves_flags));
        acc
    }

    #[inline]
    #[target_feature(enable = "neon,i8mm")]
    unsafe fn smmla(mut acc: int32x4_t, a: int8x16_t, b: int8x16_t) -> int32x4_t {
        asm!("smmla {0:v}.4s, {1:v}.16b, {2:v}.16b", inout(vreg) acc, in(vreg) a, in(vreg) b, options(pure, nomem, nostack, preserves_flags));
        acc
    }

    #[target_feature(enable = "neon")]
    pub unsafe fn quantise(x: &[f32], q: &mut [i8], scales: &mut [f32]) {
        for ((x, q), s) in x.chunks_exact(32).zip(q.chunks_exact_mut(32)).zip(scales) {
            let v: [float32x4_t; 8] = std::array::from_fn(|i| vld1q_f32(x.as_ptr().add(4 * i)));
            // Unlike FMAXNM, FMAX passes NaN on, as the scalar version does.
            let m = v.iter().fold(vdupq_n_f32(0.0), |m, &v| vmaxq_f32(m, vabsq_f32(v)));
            let scale = vmaxvq_f32(m) / 127.0;
            *s = scale;
            let inv = if scale > 0.0 { 1.0 / scale } else { 0.0 };
            // FCVTAS rounds half away from zero, like `f32::round`.
            let r: [int16x4_t; 8] =
                std::array::from_fn(|i| vqmovn_s32(vcvtaq_s32_f32(vmulq_n_f32(v[i], inv))));
            for i in 0..4 {
                let bytes = vqmovn_s16(vcombine_s16(r[2 * i], r[2 * i + 1]));
                vst1_s8(q.as_mut_ptr().add(8 * i), bytes);
            }
        }
    }

    /// One block of four matrix rows: their scales, and the columns four at a time. The first input
    /// `j` has the weights still to come fetched. PRFM never faults.
    #[inline]
    #[target_feature(enable = "neon")]
    unsafe fn block(w: *const u8, b: usize, j: usize) -> (float32x4_t, [int8x16_t; 8]) {
        let w = w.add(b * 4 * BLOCK);
        if j == 0 {
            let next = w.wrapping_add(AHEAD);
            asm!("prfm pldl1keep, [{0}]", "prfm pldl1keep, [{0}, #64]", in(reg) next, options(readonly, nostack, preserves_flags));
        }
        (widen4(vld1_u16(w.cast())), std::array::from_fn(|c| vld1q_s8(w.add(8 + 16 * c).cast())))
    }

    /// The same bytes, eight columns of rows 0 and 1 per register, then those of rows 2 and 3.
    #[inline]
    #[target_feature(enable = "neon")]
    unsafe fn by_eight(c: [int8x16_t; 8]) -> [[int8x16_t; 4]; 2] {
        let c = c.map(|v| vreinterpretq_s32_s8(v));
        [
            std::array::from_fn(|i| vreinterpretq_s8_s32(vzip1q_s32(c[2 * i], c[2 * i + 1]))),
            std::array::from_fn(|i| vreinterpretq_s8_s32(vzip2q_s32(c[2 * i], c[2 * i + 1]))),
        ]
    }

    /// `N` inputs with SDOT: 16 products per instruction, and each sum is one register. As in ggml's
    /// `ggml_gemm_q8_0_4x4_q8_0`.
    #[inline]
    #[target_feature(enable = "neon,dotprod")]
    unsafe fn dotprod<const N: usize>(
        w: *const u8,
        x: &Quantised,
        j: usize,
        out: *mut f32,
        stride: usize,
    ) {
        let blocks = x.blocks;
        let q = x.q.as_ptr().add(j * blocks * 32);
        let scales = x.scales.as_ptr().add(j * blocks);
        let mut acc = [vdupq_n_f32(0.0); N];
        for b in 0..blocks {
            let (d, c) = block(w, b, j);
            let mut s = [vdupq_n_s32(0); N];
            for (half, c) in c.chunks_exact(4).enumerate() {
                let x: [int8x16_t; N] =
                    std::array::from_fn(|n| vld1q_s8(q.add((n * blocks + b) * 32 + half * 16)));
                // The inputs take turns, so that no sum waits for its own last instruction.
                (0..N).for_each(|n| s[n] = sdot::<0>(s[n], c[0], x[n]));
                (0..N).for_each(|n| s[n] = sdot::<1>(s[n], c[1], x[n]));
                (0..N).for_each(|n| s[n] = sdot::<2>(s[n], c[2], x[n]));
                (0..N).for_each(|n| s[n] = sdot::<3>(s[n], c[3], x[n]));
            }
            for n in 0..N {
                let scale = vmulq_n_f32(d, *scales.add(n * blocks + b));
                acc[n] = vfmaq_f32(acc[n], scale, vcvtq_f32_s32(s[n]));
            }
        }
        for (n, &a) in acc.iter().enumerate() {
            vst1q_f32(out.add(n * stride), a);
        }
    }

    /// `2 * P` inputs with SMMLA: 32 products per instruction, two matrix rows by two inputs.
    #[inline]
    #[target_feature(enable = "neon,dotprod,i8mm")]
    unsafe fn i8mm<const P: usize>(
        w: *const u8,
        x: &Quantised,
        j: usize,
        out: *mut f32,
        stride: usize,
    ) {
        let blocks = x.blocks;
        let q = x.pairs.0.as_ptr().add(j * blocks * 32);
        let scales = x.pairs.1.as_ptr().add(j * blocks * 2);
        // Per pair of inputs a, b: rows 0 and 1 as [0a, 0b, 1a, 1b], then rows 2 and 3.
        let mut acc = [[vdupq_n_f32(0.0); 2]; P];
        for b in 0..blocks {
            let (d, c) = block(w, b, j);
            let rows = by_eight(c);
            let d = [vzip1q_f32(d, d), vzip2q_f32(d, d)];
            for n in 0..P {
                let q = q.add((n * blocks + b) * 64);
                let x = [0, 16, 32, 48].map(|i| vld1q_s8(q.add(i)));
                let scale = vld1q_f32(scales.add((n * blocks + b) * 4));
                for two in 0..2 {
                    let mut s = vdupq_n_s32(0);
                    for i in 0..4 {
                        s = smmla(s, rows[two][i], x[i]);
                    }
                    let scale = vmulq_f32(d[two], scale);
                    acc[n][two] = vfmaq_f32(acc[n][two], scale, vcvtq_f32_s32(s));
                }
            }
        }
        for (n, a) in acc.iter().enumerate() {
            vst1q_f32(out.add(2 * n * stride), vuzp1q_f32(a[0], a[1]));
            vst1q_f32(out.add((2 * n + 1) * stride), vuzp2q_f32(a[0], a[1]));
        }
    }

    /// `N` inputs without SDOT, for Armv8.0 (Cortex-A53, A72, A73). Two products of at most
    /// 128 * 127 fit an `i16`.
    #[inline]
    #[target_feature(enable = "neon")]
    unsafe fn neon<const N: usize>(
        w: *const u8,
        x: &Quantised,
        j: usize,
        out: *mut f32,
        stride: usize,
    ) {
        let blocks = x.blocks;
        let q = x.q.as_ptr().add(j * blocks * 32);
        let scales = x.scales.as_ptr().add(j * blocks);
        let mut acc = [vdupq_n_f32(0.0); N];
        for b in 0..blocks {
            let (d, c) = block(w, b, j);
            let rows = by_eight(c);
            for n in 0..N {
                let q = q.add((n * blocks + b) * 32);
                let x: [int8x8_t; 4] = std::array::from_fn(|i| vld1_s8(q.add(8 * i)));
                let two = rows.map(|w| {
                    let a = vmlal_s8(vmull_s8(vget_low_s8(w[0]), x[0]), vget_low_s8(w[1]), x[1]);
                    let b = vmlal_s8(vmull_s8(vget_high_s8(w[0]), x[0]), vget_high_s8(w[1]), x[1]);
                    let c = vmlal_s8(vmull_s8(vget_low_s8(w[2]), x[2]), vget_low_s8(w[3]), x[3]);
                    let d = vmlal_s8(vmull_s8(vget_high_s8(w[2]), x[2]), vget_high_s8(w[3]), x[3]);
                    vpaddq_s32(vpadalq_s16(vpaddlq_s16(a), c), vpadalq_s16(vpaddlq_s16(b), d))
                });
                let scale = vmulq_n_f32(d, *scales.add(n * blocks + b));
                acc[n] = vfmaq_f32(acc[n], scale, vcvtq_f32_s32(vpaddq_s32(two[0], two[1])));
            }
        }
        for (n, &a) in acc.iter().enumerate() {
            vst1q_f32(out.add(n * stride), a);
        }
    }

    groups!("neon", matmul_neon: 4 => neon::<4>, 2 => neon::<2>, 1 => neon::<1>);
    groups!("neon,dotprod", matmul_dotprod:
        4 => dotprod::<4>, 3 => dotprod::<3>, 2 => dotprod::<2>, 1 => dotprod::<1>);
    groups!("neon,dotprod,i8mm", matmul_i8mm:
        8 => i8mm::<4>, 6 => i8mm::<3>, 4 => i8mm::<2>, 3 => dotprod::<3>, 2 => i8mm::<1>,
        1 => dotprod::<1>);
}

/// Used by the emulator and on development machines.
#[cfg(target_arch = "x86_64")]
mod x86 {
    use super::{Quantised, AHEAD, BLOCK};
    use std::arch::x86_64::*;

    /// Returns how many values were converted.
    #[target_feature(enable = "avx2,fma,f16c")]
    pub unsafe fn widen(h: &[u16], out: &mut [f32]) -> usize {
        let n = h.len().min(out.len()) / 8 * 8;
        for i in (0..n).step_by(8) {
            let v = _mm256_cvtph_ps(_mm_loadu_si128(h.as_ptr().add(i).cast()));
            _mm256_storeu_ps(out.as_mut_ptr().add(i), v);
        }
        n
    }

    #[target_feature(enable = "avx2,fma,f16c")]
    pub unsafe fn narrow(f: &[f32], out: &mut [u16]) -> usize {
        let n = f.len().min(out.len()) / 8 * 8;
        for i in (0..n).step_by(8) {
            let h = _mm256_cvtps_ph::<_MM_FROUND_TO_NEAREST_INT>(_mm256_loadu_ps(f.as_ptr().add(i)));
            _mm_storeu_si128(out.as_mut_ptr().add(i).cast(), h);
        }
        n
    }

    #[target_feature(enable = "avx2,fma,f16c")]
    pub unsafe fn quantise(x: &[f32], q: &mut [i8], scales: &mut [f32]) {
        let sign = _mm256_set1_ps(-0.0);
        // Largest float below 0.5: adding it and truncating rounds half away from zero.
        let half = _mm256_set1_ps(0.499_999_97);
        let order = _mm256_setr_epi32(0, 4, 1, 5, 2, 6, 3, 7);
        for ((xc, qc), s) in x.chunks_exact(32).zip(q.chunks_exact_mut(32)).zip(scales) {
            let v = [0, 8, 16, 24].map(|i| _mm256_loadu_ps(xc.as_ptr().add(i)));
            // The bits of magnitudes sort like integers, with NaN above everything else.
            let m = v.map(|a| _mm256_castps_si256(_mm256_andnot_ps(sign, a)));
            let m = _mm256_max_epi32(_mm256_max_epi32(m[0], m[1]), _mm256_max_epi32(m[2], m[3]));
            let m = _mm_max_epi32(_mm256_castsi256_si128(m), _mm256_extracti128_si256::<1>(m));
            let m = _mm_max_epi32(m, _mm_shuffle_epi32::<0b1110>(m));
            let m = _mm_max_epi32(m, _mm_shuffle_epi32::<0b01>(m));
            let scale = f32::from_bits(_mm_cvtsi128_si32(m) as u32) / 127.0;
            *s = scale;
            let inv = _mm256_set1_ps(if scale > 0.0 { 1.0 / scale } else { 0.0 });
            let r = v.map(|a| {
                let p = _mm256_mul_ps(a, inv);
                let bias = _mm256_or_ps(half, _mm256_and_ps(p, sign));
                _mm256_cvttps_epi32(_mm256_add_ps(p, bias))
            });
            let lo = _mm256_packs_epi32(r[0], r[1]);
            let hi = _mm256_packs_epi32(r[2], r[3]);
            let bytes = _mm256_permutevar8x32_epi32(_mm256_packs_epi16(lo, hi), order);
            _mm256_storeu_si256(qc.as_mut_ptr().cast(), bytes);
        }
    }

    #[inline]
    #[target_feature(enable = "avx2,fma,f16c")]
    unsafe fn avx2<const N: usize>(
        w: *const u8,
        x: &Quantised,
        j: usize,
        out: *mut f32,
        stride: usize,
    ) {
        let blocks = x.blocks;
        let q = x.q.as_ptr().add(j * blocks * 32);
        let scales = x.scales.as_ptr().add(j * blocks);
        let ones = _mm256_set1_epi16(1);
        // Four bytes of the input for all rows, and the next four in the upper half.
        let spread =
            [_mm256_setr_epi32(0, 0, 0, 0, 1, 1, 1, 1), _mm256_setr_epi32(2, 2, 2, 2, 3, 3, 3, 3)];
        let mut acc = [_mm_setzero_ps(); N];
        for b in 0..blocks {
            let w = w.add(b * 4 * BLOCK);
            if j == 0 {
                let next = w.wrapping_add(AHEAD);
                _mm_prefetch::<_MM_HINT_T0>(next.cast());
                _mm_prefetch::<_MM_HINT_T0>(next.wrapping_add(64).cast());
            }
            let d = _mm_cvtph_ps(_mm_loadl_epi64(w.cast()));
            let w = [0, 1, 2, 3].map(|i| _mm256_loadu_si256(w.add(8 + 32 * i).cast()));
            // `|w|` fits u8 even for -128, and pairs of products stay below i16 saturation
            // (2 * 128 * 127).
            let mag = w.map(|w| _mm256_abs_epi8(w));
            for n in 0..N {
                let x = _mm256_loadu_si256(q.add((n * blocks + b) * 32).cast());
                let x = [_mm256_castsi256_si128(x), _mm256_extracti128_si256::<1>(x)];
                let mut s = _mm256_setzero_si256();
                for i in 0..4 {
                    let x = _mm256_permutevar8x32_epi32(_mm256_castsi128_si256(x[i / 2]), spread[i % 2]);
                    let pairs = _mm256_maddubs_epi16(mag[i], _mm256_sign_epi8(x, w[i]));
                    s = _mm256_add_epi32(s, _mm256_madd_epi16(pairs, ones));
                }
                let s = _mm_add_epi32(_mm256_castsi256_si128(s), _mm256_extracti128_si256::<1>(s));
                let scale = _mm_mul_ps(d, _mm_set1_ps(*scales.add(n * blocks + b)));
                acc[n] = _mm_fmadd_ps(scale, _mm_cvtepi32_ps(s), acc[n]);
            }
        }
        for (n, &a) in acc.iter().enumerate() {
            _mm_storeu_ps(out.add(n * stride), a);
        }
    }

    groups!("avx2,fma,f16c", matmul:
        4 => avx2::<4>, 3 => avx2::<3>, 2 => avx2::<2>, 1 => avx2::<1>);
}

#[cfg(test)]
mod tests {
    use super::*;

    struct Rng(u32);
    impl Rng {
        fn next(&mut self) -> u32 {
            self.0 = self.0.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
            self.0 >> 8
        }
        /// -2..2
        fn float(&mut self) -> f32 {
            self.next() as f32 / 4_194_304.0 - 2.0
        }
        fn floats(&mut self, n: usize) -> Vec<f32> {
            (0..n).map(|_| self.float()).collect()
        }
    }

    fn bits(v: &[f32]) -> Vec<u32> {
        v.iter().map(|v| v.to_bits()).collect()
    }

    /// The definition, without `Quantised` or blocks of rows.
    fn naive(m: &[u8], cols: usize, x: &[f32], row: usize) -> f32 {
        let (mut q, mut s) = (vec![0i8; cols], vec![0f32; cols / 32]);
        super::super::quantize_x_q8_0(x, &mut q, &mut s);
        let mut acc = 0.0_f32;
        for (b, block) in m[row * cols / 32 * BLOCK..].chunks(BLOCK).take(cols / 32).enumerate() {
            let scale = super::super::f16_to_f32(u16::from_le_bytes([block[0], block[1]])) * s[b];
            let sum: i32 =
                (0..32).map(|i| i32::from(block[2 + i] as i8) * i32::from(q[b * 32 + i])).sum();
            acc = scale.mul_add(sum as f32, acc);
        }
        acc
    }

    #[test]
    fn matmul_is_the_same_everywhere() {
        // CI reads this line, so nobody takes a machine without I8MM for proof that it works.
        println!("kernels tested: {:?}", Isa::available());
        let mut rng = Rng(1);
        for extreme in [false, true] {
            for (rows, blocks) in [(1, 1), (3, 2), (4, 1), (7, 3), (12, 16), (5, 32)] {
                let cols = blocks * 32;
                let mut m = vec![0u8; rows * blocks * BLOCK];
                for block in m.chunks_exact_mut(BLOCK) {
                    let scale = super::super::f32_to_f16(rng.next() as f32 * 1e-10);
                    block[..2].copy_from_slice(&scale.to_le_bytes());
                    for b in &mut block[2..] {
                        *b = if extreme { [0x80, 0x7F][rng.next() as usize & 1] } else { rng.next() as u8 };
                    }
                }
                if extreme {
                    // The largest sums there are: -128 * -127 throughout.
                    m[2..BLOCK].fill(0x80);
                }
                let mut packed = m.clone();
                pack(&mut packed, cols);
                for (r, row) in m.chunks_exact(blocks * BLOCK).enumerate() {
                    assert_eq!(unpack_row(&packed, cols, r).unwrap(), row);
                }
                assert!(unpack_row(&packed, cols, rows).is_none());
                for n in 1..=17 {
                    let mut x = rng.floats(n * cols);
                    if extreme {
                        x.iter_mut().for_each(|v| *v = 3e4_f32.copysign(*v));
                        x[..32].fill(-3e4);
                    } else {
                        // Exact halves after scaling, an all-zero block.
                        x[..4].copy_from_slice(&[127.0, 0.5, -0.5, -2.5]);
                        let last = x.len() - 32;
                        x[last..].iter_mut().skip(if last == 0 { 4 } else { 0 }).for_each(|v| *v = 0.0);
                    }
                    let want: Vec<f32> = x
                        .chunks_exact(cols)
                        .flat_map(|x| (0..rows).map(|r| naive(&m, cols, x, r)).collect::<Vec<_>>())
                        .collect();
                    for isa in Isa::available() {
                        let mut rounded = Quantised::default();
                        rounded.set(isa, &x, cols);
                        let mut out = vec![9.0; n * rows];
                        matmul_q8(isa, &packed, &rounded, &mut out);
                        assert_eq!(bits(&out), bits(&want), "{isa:?} {rows}x{blocks} {n} {extreme}");
                    }
                }
            }
        }
    }

    #[test]
    fn half_precision_is_exact() {
        let all: Vec<u16> = (0..=u16::MAX).filter(|h| h & 0x7C00 != 0x7C00 || h & 0x3FF == 0).collect();
        let mut rng = Rng(2);
        let singles: Vec<f32> = (0..100_000)
            .map(|_| f32::from_bits(rng.next() << 8 ^ rng.next()))
            .filter(|v| !v.is_nan())
            .chain([0.0, -0.0, 65519.9, 65520.0, 5.96e-8, 2.98e-8, 2.99e-8, 1.0 + 1.0 / 2048.0])
            .collect();
        for isa in Isa::available() {
            let mut wide = vec![0.0; all.len()];
            widen(isa, &all, &mut wide);
            assert!(all.iter().zip(&wide).all(|(&h, w)| super::super::f16_to_f32(h).to_bits() == w.to_bits()));
            let mut back = vec![0; all.len()];
            narrow(isa, &wide, &mut back);
            assert!(back == all, "{isa:?}");
            let mut half = vec![0; singles.len()];
            narrow(isa, &singles, &mut half);
            for (&f, &h) in singles.iter().zip(&half) {
                assert_eq!(super::super::f32_to_f16(f), h, "{isa:?} {f:e}");
            }
        }
    }

    #[test]
    fn exponential_is_accurate() {
        let mut worst = 0.0_f64;
        for i in 0..200_000 {
            let x = -87.0 + i as f32 * (175.0 / 200_000.0);
            let want = f64::from(x).exp();
            worst = worst.max((f64::from(exp(x)) / want - 1.0).abs());
        }
        assert!(worst < 2.5e-7, "{worst:e}");
        assert_eq!(exp(0.0), 1.0);
        assert!(exp(f32::NAN).is_nan() && exp(1e9).is_finite() && exp(-1e9) < 1e-37);
    }

    /// The vector versions of the plain Rust kernels against simple loops, and each other.
    #[test]
    fn plain_kernels_are_the_same_everywhere() {
        let mut rng = Rng(3);
        let close = |a: f32, b: f64, size: f64| (f64::from(a) - b).abs() <= 1e-6 * size.max(1e-6);
        for width in [4, 16, 24, 64] {
            for slots in [1, 5, 33] {
                let (q, m) = (rng.floats(width), rng.floats(width * slots));
                let order: Vec<u32> = (0..slots as u32).rev().collect();
                let mut results: Vec<Vec<u32>> = Vec::new();
                for isa in Isa::available() {
                    let mut all = Vec::new();
                    let mut w = vec![0.0; slots];
                    dot_rows(isa, &q, &m, 0.5, &mut w);
                    for (t, &got) in w.iter().enumerate() {
                        let each = q.iter().zip(&m[t * width..]);
                        let want: f64 = each.map(|(&a, &b)| 0.5 * f64::from(a) * f64::from(b)).sum();
                        assert!(close(got, want, 4.0 * width as f64), "{got} {want}");
                    }
                    all.extend(&w);
                    softmax(isa, &mut w);
                    assert!((w.iter().sum::<f32>() - 1.0).abs() < 1e-6);
                    all.extend(&w);
                    let mut out = vec![9.0; width];
                    weighted_sum(isa, &w, &m, &order, &mut out);
                    for (i, &got) in out.iter().enumerate() {
                        let each = w.iter().zip(&order);
                        let want: f64 = each
                            .map(|(&w, &t)| f64::from(w) * f64::from(m[t as usize * width + i]))
                            .sum();
                        assert!(close(got, want, 2.0), "{got} {want}");
                    }
                    all.extend(&out);
                    let mut normed = vec![0.0; width];
                    rmsnorm(isa, &mut normed, &out, &q, 1e-5);
                    all.extend(&normed);
                    let mut gate = m[..width].to_vec();
                    silu_mul(isa, &mut gate, &q);
                    for i in 0..width {
                        let g = f64::from(m[i]);
                        assert!(close(gate[i], g / (1.0 + (-g).exp()) * f64::from(q[i]), 4.0));
                    }
                    all.extend(&gate);
                    let (cos, sin): (Vec<f32>, Vec<f32>) =
                        (0..width / 2).map(|i| ((i as f32).cos(), (i as f32).sin())).unzip();
                    rope(isa, &mut gate, &cos, &sin);
                    all.extend(&gate);
                    let sum = exp_sum(isa, &m, 1.0);
                    let want: f64 = m.iter().map(|&v| f64::from(v - 1.0).exp()).sum();
                    assert!(close(sum, want, want));
                    all.extend([sum, max(isa, &m)]);
                    results.push(bits(&all));
                }
                assert!(results.windows(2).all(|r| r[0] == r[1]), "{width} {slots}");
            }
        }
        for isa in Isa::available() {
            assert_eq!(max(isa, &[1.0, f32::NAN, 2.0, -3.0]), 2.0);
            assert!(exp_sum(isa, &[1.0, f32::NAN, 2.0], 2.0).is_nan());
        }
    }
}
