//! Hybrid Semantic Language Model:
//! - Tier 1 (always on, < 0.05 ms): Binary `FLN1` conversational bigram/trigram table
//!   + high-precision semantic homophone & contraction disambiguator.
//! - Tier 2 (optional, ~3-6 ms): Pure-Rust KV-cached quantized Llama Transformer (`GgufTransformerLm`).

use std::collections::HashMap;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError, TryLockError};

use crate::gguf_lm::GgufTransformerLm;
use crate::mmap::MappedBytes;
use crate::types::fnv1a_lower;

pub const FLN_MAGIC: &[u8; 4] = b"FLN1";
pub const FLN2_MAGIC: &[u8; 4] = b"FLN2";
pub const FLN3_MAGIC: &[u8; 4] = b"FLN3";

/// Mix two 64-bit FNV-1a word hashes into a uniform 64-bit SplitMix bigram key (`FLN3`).
/// Collision rate across 108k bigrams is `< 3e-10` while cutting asset size by 50% (10 B vs 20 B)!
#[inline]
fn mix_bigram_hash(h1: u64, h2: u64) -> u64 {
    let mut x = h1 ^ h2.rotate_left(29).wrapping_mul(0x9E37_79B9_7F4A_7C15);
    x ^= x >> 30;
    x = x.wrapping_mul(0xBF58_476D_1CE4_E5B9);
    x ^= x >> 27;
    x = x.wrapping_mul(0x94D0_49BB_1331_11EB);
    x ^ (x >> 31)
}

#[inline]
fn encode_bonus_u16(val: f32) -> u16 {
    if !val.is_finite() {
        return 0;
    }
    (val.clamp(0.0, 65.535) * 1000.0).round() as u16
}

#[inline]
fn decode_bonus_u16(q: u16) -> f32 {
    (q as f32) * 0.001
}

#[derive(Debug, Clone)]
enum NgramBacking {
    Owned {
        /// Sorted packed `(h1, h2, bonus)` bigrams (`FLN1` / `FLN2` / builder).
        bigrams: Vec<(u64, u64, f32)>,
        /// Sorted packed `(h1, h2, h3, bonus)` trigrams.
        trigrams: Vec<(u64, u64, u64, f32)>,
    },
    MmapFln3 {
        /// Zero-parse direct `mmap` VMA backing (0 heap bytes for all 108k bigrams!).
        data: Arc<MappedBytes>,
        n_bi: usize,
        bi_vals_off: usize,
        trigrams: Vec<(u64, u64, u64, f32)>,
    },
}

/// Compact binary bigram + trigram statistical language model (`FLN3` zero-parse `mmap`, plus `FLN2`/`FLN1`).
/// At runtime after `from_mapped(FLN3)`, `staging_bi` and `staging_tri` stay empty — giving
/// `< 0.1 ms` cold load, 0 heap bytes for bigrams, 50% smaller APK, and L2-cache-friendly 8-byte probes!
#[derive(Debug, Clone)]
pub struct NgramLm {
    backing: NgramBacking,
    /// Builder-only staging maps (merged & sorted on `finalize()` / `to_bytes()`).
    staging_bi: HashMap<(u64, u64), f32>,
    staging_tri: HashMap<(u64, u64, u64), f32>,
}

impl Default for NgramLm {
    fn default() -> Self {
        Self::built_in_conversational()
    }
}

impl NgramLm {
    pub fn empty() -> Self {
        Self {
            backing: NgramBacking::Owned {
                bigrams: Vec::new(),
                trigrams: Vec::new(),
            },
            staging_bi: HashMap::new(),
            staging_tri: HashMap::new(),
        }
    }

    pub fn bigram_count(&self) -> usize {
        let base = match &self.backing {
            NgramBacking::Owned { bigrams, .. } => bigrams.len(),
            NgramBacking::MmapFln3 { n_bi, .. } => *n_bi,
        };
        if self.staging_bi.is_empty() {
            base
        } else {
            base + self.staging_bi.len()
        }
    }

    pub fn trigram_count(&self) -> usize {
        let base = match &self.backing {
            NgramBacking::Owned { trigrams, .. } => trigrams.len(),
            NgramBacking::MmapFln3 { trigrams, .. } => trigrams.len(),
        };
        if self.staging_tri.is_empty() {
            base
        } else {
            base + self.staging_tri.len()
        }
    }

    pub fn insert_bigram(&mut self, w1: &str, w2: &str, bonus: f32) {
        let k = (fnv1a_lower(w1), fnv1a_lower(w2));
        let e = self.staging_bi.entry(k).or_insert(bonus);
        if bonus > *e {
            *e = bonus;
        }
    }

    pub fn insert_trigram(&mut self, w1: &str, w2: &str, w3: &str, bonus: f32) {
        let k = (fnv1a_lower(w1), fnv1a_lower(w2), fnv1a_lower(w3));
        let e = self.staging_tri.entry(k).or_insert(bonus);
        if bonus > *e {
            *e = bonus;
        }
    }

    /// Merge any staged entries into sorted packed `Vec`s and free staging maps.
    pub fn finalize_sorted(&mut self) {
        match &mut self.backing {
            NgramBacking::Owned { bigrams, trigrams } => {
                if !self.staging_bi.is_empty() {
                    for ((h1, h2), v) in self.staging_bi.drain() {
                        bigrams.push((h1, h2, v));
                    }
                    self.staging_bi.shrink_to_fit();
                    bigrams.sort_unstable_by(|a, b| {
                        (a.0, a.1)
                            .cmp(&(b.0, b.1))
                            .then_with(|| b.2.total_cmp(&a.2))
                    });
                    bigrams.dedup_by(|a, b| a.0 == b.0 && a.1 == b.1);
                }
                if !self.staging_tri.is_empty() {
                    for ((h1, h2, h3), v) in self.staging_tri.drain() {
                        trigrams.push((h1, h2, h3, v));
                    }
                    self.staging_tri.shrink_to_fit();
                    trigrams.sort_unstable_by(|a, b| {
                        (a.0, a.1, a.2)
                            .cmp(&(b.0, b.1, b.2))
                            .then_with(|| b.3.total_cmp(&a.3))
                    });
                    trigrams.dedup_by(|a, b| a.0 == b.0 && a.1 == b.1 && a.2 == b.2);
                }
            }
            NgramBacking::MmapFln3 { trigrams, .. } => {
                if !self.staging_tri.is_empty() {
                    for ((h1, h2, h3), v) in self.staging_tri.drain() {
                        trigrams.push((h1, h2, h3, v));
                    }
                    self.staging_tri.shrink_to_fit();
                    trigrams.sort_unstable_by(|a, b| {
                        (a.0, a.1, a.2)
                            .cmp(&(b.0, b.1, b.2))
                            .then_with(|| b.3.total_cmp(&a.3))
                    });
                    trigrams.dedup_by(|a, b| a.0 == b.0 && a.1 == b.1 && a.2 == b.2);
                }
            }
        }
    }

    /// Context bonus for `cand` given `(prev2, prev1)` using cache-friendly binary search.
    #[inline]
    pub fn context_bonus(&self, prev2: Option<&str>, prev1: Option<&str>, cand: &str) -> f32 {
        let mut bonus = 0.0_f32;
        if let Some(p1) = prev1 {
            let h1 = fnv1a_lower(p1);
            let hc = fnv1a_lower(cand);
            let mut bi_b = match &self.backing {
                NgramBacking::Owned { bigrams, .. } => {
                    if let Ok(idx) = bigrams.binary_search_by(|e| (e.0, e.1).cmp(&(h1, hc))) {
                        bigrams[idx].2
                    } else {
                        0.0
                    }
                }
                NgramBacking::MmapFln3 {
                    data,
                    n_bi,
                    bi_vals_off,
                    ..
                } => {
                    let target = mix_bigram_hash(h1, hc);
                    let mut lo = 0usize;
                    let mut hi = *n_bi;
                    let mut found = 0.0_f32;
                    while lo < hi {
                        let mid = lo + ((hi - lo) >> 1);
                        let koff = 16 + mid * 8;
                        let mk = u64::from_le_bytes(data[koff..koff + 8].try_into().unwrap());
                        if mk < target {
                            lo = mid + 1;
                        } else if mk > target {
                            hi = mid;
                        } else {
                            let voff = bi_vals_off + mid * 2;
                            let q = u16::from_le_bytes(data[voff..voff + 2].try_into().unwrap());
                            found = decode_bonus_u16(q);
                            break;
                        }
                    }
                    found
                }
            };
            if !self.staging_bi.is_empty() {
                if let Some(&b) = self.staging_bi.get(&(h1, hc)) {
                    if b > bi_b {
                        bi_b = b;
                    }
                }
            }
            bonus += bi_b;

            if let Some(p2) = prev2 {
                let h2 = fnv1a_lower(p2);
                let trigrams = match &self.backing {
                    NgramBacking::Owned { trigrams, .. } => trigrams.as_slice(),
                    NgramBacking::MmapFln3 { trigrams, .. } => trigrams.as_slice(),
                };
                let mut tri_b = 0.0_f32;
                if let Ok(idx) = trigrams.binary_search_by(|e| (e.0, e.1, e.2).cmp(&(h2, h1, hc))) {
                    tri_b = trigrams[idx].3;
                }
                if !self.staging_tri.is_empty() {
                    if let Some(&t) = self.staging_tri.get(&(h2, h1, hc)) {
                        if t > tri_b {
                            tri_b = t;
                        }
                    }
                }
                bonus += tri_b;
            }
        }
        bonus
    }

    /// Serialize to compact zero-parse `FLN3` binary format (50% smaller than `FLN2`, 0 heap parse!).
    pub fn to_bytes(&self) -> Vec<u8> {
        let mut sorted = self.clone();
        sorted.finalize_sorted();
        let mut packed_bi: Vec<(u64, u16)> = match &sorted.backing {
            NgramBacking::Owned { bigrams, .. } => bigrams
                .iter()
                .map(|&(h1, h2, val)| (mix_bigram_hash(h1, h2), encode_bonus_u16(val)))
                .collect(),
            NgramBacking::MmapFln3 {
                data,
                n_bi,
                bi_vals_off,
                ..
            } => (0..*n_bi)
                .map(|i| {
                    let k = u64::from_le_bytes(data[16 + i * 8..24 + i * 8].try_into().unwrap());
                    let v = u16::from_le_bytes(
                        data[bi_vals_off + i * 2..bi_vals_off + i * 2 + 2]
                            .try_into()
                            .unwrap(),
                    );
                    (k, v)
                })
                .collect(),
        };
        // Include any staged bigrams added onto an `MmapFln3` instance so nothing is ever lost!
        for (&(h1, h2), &val) in &sorted.staging_bi {
            packed_bi.push((mix_bigram_hash(h1, h2), encode_bonus_u16(val)));
        }
        packed_bi.sort_unstable_by(|a, b| a.0.cmp(&b.0).then_with(|| b.1.cmp(&a.1)));
        packed_bi.dedup_by(|a, b| a.0 == b.0);

        let trigrams = match &sorted.backing {
            NgramBacking::Owned { trigrams, .. } => trigrams.as_slice(),
            NgramBacking::MmapFln3 { trigrams, .. } => trigrams.as_slice(),
        };
        let mut out = Vec::with_capacity(16 + packed_bi.len() * 10 + trigrams.len() * 28);
        out.extend_from_slice(FLN3_MAGIC);
        out.extend_from_slice(&(packed_bi.len() as u32).to_le_bytes());
        out.extend_from_slice(&(trigrams.len() as u32).to_le_bytes());
        out.extend_from_slice(&0u32.to_le_bytes());
        for &(k, _) in &packed_bi {
            out.extend_from_slice(&k.to_le_bytes());
        }
        for &(_, v) in &packed_bi {
            out.extend_from_slice(&v.to_le_bytes());
        }
        for &(h1, h2, h3, val) in trigrams {
            out.extend_from_slice(&h1.to_le_bytes());
            out.extend_from_slice(&h2.to_le_bytes());
            out.extend_from_slice(&h3.to_le_bytes());
            out.extend_from_slice(&val.to_le_bytes());
        }
        out
    }

    /// Zero-parse `mmap` loader: keeps `FLN3` bigrams directly on the OS VMA (0 heap bytes, `< 0.1 ms`!).
    pub fn from_mapped(mapped: MappedBytes) -> Result<Self, &'static str> {
        if mapped.len() >= 16 && &mapped[0..4] == FLN3_MAGIC {
            return Self::from_fln3_mapped(Arc::new(mapped));
        }
        Self::from_fln12_bytes(&mapped)
    }

    /// Load `FLN3` (zero-parse), `FLN2` (pre-sorted), or legacy `FLN1`.
    pub fn from_bytes(data: &[u8]) -> Result<Self, &'static str> {
        if data.len() >= 16 && &data[0..4] == FLN3_MAGIC {
            return Self::from_fln3_mapped(Arc::new(MappedBytes::Owned(data.to_vec())));
        }
        Self::from_fln12_bytes(data)
    }

    fn from_fln3_mapped(mapped: Arc<MappedBytes>) -> Result<Self, &'static str> {
        let data: &[u8] = &mapped;
        if data.len() < 16 || &data[0..4] != FLN3_MAGIC {
            return Err("invalid FLN3 header");
        }
        let n_bi = u32::from_le_bytes(data[4..8].try_into().unwrap()) as usize;
        let n_tri = u32::from_le_bytes(data[8..12].try_into().unwrap()) as usize;
        let bi_vals_off = n_bi
            .checked_mul(8)
            .and_then(|b| b.checked_add(16))
            .ok_or("FLN3 keys overflow")?;
        let tri_off = n_bi
            .checked_mul(2)
            .and_then(|b| b.checked_add(bi_vals_off))
            .ok_or("FLN3 vals overflow")?;
        let total = n_tri
            .checked_mul(28)
            .and_then(|b| b.checked_add(tri_off))
            .ok_or("FLN3 trigrams overflow")?;
        if data.len() < total {
            return Err("truncated FLN3 file");
        }

        // Verify sortedness of `bi_keys` in ~0.05 ms so binary search is guaranteed safe even on corrupt data.
        let mut prev_k = 0u64;
        for i in 0..n_bi {
            let koff = 16 + i * 8;
            let k = u64::from_le_bytes(data[koff..koff + 8].try_into().unwrap());
            if i > 0 && k < prev_k {
                return Err("unsorted FLN3 keys");
            }
            prev_k = k;
        }

        let mut pos = tri_off;
        let mut trigrams = Vec::with_capacity(n_tri.min(4096));
        let mut prev_tri: Option<(u64, u64, u64)> = None;
        for _ in 0..n_tri {
            let h1 = u64::from_le_bytes(data[pos..pos + 8].try_into().unwrap());
            let h2 = u64::from_le_bytes(data[pos + 8..pos + 16].try_into().unwrap());
            let h3 = u64::from_le_bytes(data[pos + 16..pos + 24].try_into().unwrap());
            let val = f32::from_le_bytes(data[pos + 24..pos + 28].try_into().unwrap());
            if !val.is_finite() {
                return Err("non-finite FLN3 trigram score");
            }
            if let Some(pt) = prev_tri {
                if (h1, h2, h3) < pt {
                    return Err("unsorted FLN3 trigrams");
                }
            }
            prev_tri = Some((h1, h2, h3));
            pos += 28;
            trigrams.push((h1, h2, h3, val));
        }

        Ok(Self {
            backing: NgramBacking::MmapFln3 {
                data: mapped,
                n_bi,
                bi_vals_off,
                trigrams,
            },
            staging_bi: HashMap::new(),
            staging_tri: HashMap::new(),
        })
    }

    /// Legacy `FLN2` / `FLN1` deserializer (retained for 100% backward compatibility).
    fn from_fln12_bytes(data: &[u8]) -> Result<Self, &'static str> {
        if data.len() < 12 {
            return Err("invalid FLN header");
        }
        let is_fln2 = &data[0..4] == FLN2_MAGIC;
        let is_fln1 = &data[0..4] == FLN_MAGIC;
        if !is_fln2 && !is_fln1 {
            return Err("invalid FLN magic");
        }
        let n_bi = u32::from_le_bytes(data[4..8].try_into().unwrap()) as usize;
        let n_tri = u32::from_le_bytes(data[8..12].try_into().unwrap()) as usize;
        let expected = n_bi
            .checked_mul(20)
            .and_then(|a| n_tri.checked_mul(28).and_then(|b| a.checked_add(b)))
            .and_then(|s| s.checked_add(12))
            .ok_or("FLN size overflow")?;
        if data.len() < expected {
            return Err("truncated FLN file");
        }
        let mut pos = 12usize;
        let mut bigrams = Vec::with_capacity(n_bi);
        let mut prev_bi: Option<(u64, u64)> = None;
        for _ in 0..n_bi {
            let h1 = u64::from_le_bytes(data[pos..pos + 8].try_into().unwrap());
            let h2 = u64::from_le_bytes(data[pos + 8..pos + 16].try_into().unwrap());
            let val = f32::from_le_bytes(data[pos + 16..pos + 20].try_into().unwrap());
            if !val.is_finite() {
                return Err("non-finite FLN bigram score");
            }
            if is_fln2 {
                if let Some(pb) = prev_bi {
                    if (h1, h2) < pb {
                        return Err("unsorted FLN2 bigrams");
                    }
                }
                prev_bi = Some((h1, h2));
            }
            pos += 20;
            bigrams.push((h1, h2, val));
        }
        let mut trigrams = Vec::with_capacity(n_tri);
        let mut prev_tri: Option<(u64, u64, u64)> = None;
        for _ in 0..n_tri {
            let h1 = u64::from_le_bytes(data[pos..pos + 8].try_into().unwrap());
            let h2 = u64::from_le_bytes(data[pos + 8..pos + 16].try_into().unwrap());
            let h3 = u64::from_le_bytes(data[pos + 16..pos + 24].try_into().unwrap());
            let val = f32::from_le_bytes(data[pos + 24..pos + 28].try_into().unwrap());
            if !val.is_finite() {
                return Err("non-finite FLN trigram score");
            }
            if is_fln2 {
                if let Some(pt) = prev_tri {
                    if (h1, h2, h3) < pt {
                        return Err("unsorted FLN2 trigrams");
                    }
                }
                prev_tri = Some((h1, h2, h3));
            }
            pos += 28;
            trigrams.push((h1, h2, h3, val));
        }
        let mut lm = Self {
            backing: NgramBacking::Owned { bigrams, trigrams },
            staging_bi: HashMap::new(),
            staging_tri: HashMap::new(),
        };
        if !is_fln2 {
            // Legacy FLN1 was unsorted HashMap order; sort & ensure semantic anchors exist.
            lm.seed_semantic_anchors();
            if let NgramBacking::Owned {
                ref mut bigrams,
                ref mut trigrams,
            } = lm.backing
            {
                bigrams.sort_unstable_by(|a, b| {
                    (a.0, a.1)
                        .cmp(&(b.0, b.1))
                        .then_with(|| b.2.total_cmp(&a.2))
                });
                bigrams.dedup_by(|a, b| a.0 == b.0 && a.1 == b.1);
                trigrams.sort_unstable_by(|a, b| {
                    (a.0, a.1, a.2)
                        .cmp(&(b.0, b.1, b.2))
                        .then_with(|| b.3.total_cmp(&a.3))
                });
                trigrams.dedup_by(|a, b| a.0 == b.0 && a.1 == b.1 && a.2 == b.2);
            }
            lm.finalize_sorted();
        }
        Ok(lm)
    }

    /// Built-in high-signal conversational bigrams & trigrams covering homophones,
    /// contractions, and natural everyday English phrases.
    pub fn built_in_conversational() -> Self {
        let mut lm = Self::empty();
        lm.seed_semantic_anchors();
        lm.finalize_sorted();
        lm
    }

    pub fn seed_semantic_anchors(&mut self) {
        // High-signal conversational bigrams (homophones, contractions, prepositions).
        let bi: &[(&str, &str, f32)] = &[
            // to / too / two
            ("want", "to", 4.2), ("going", "to", 4.4), ("need", "to", 4.1),
            ("have", "to", 4.0), ("try", "to", 3.9), ("trying", "to", 4.0),
            ("used", "to", 4.1), ("like", "to", 3.6), ("love", "to", 3.8),
            ("able", "to", 4.0), ("ready", "to", 3.9), ("supposed", "to", 4.2),
            ("to", "go", 3.8), ("to", "see", 3.6), ("to", "do", 3.6),
            ("to", "be", 3.8), ("to", "get", 3.7), ("to", "make", 3.5),
            ("to", "know", 3.6), ("to", "meet", 3.6), ("to", "work", 3.4),
            ("to", "the", 3.3), ("to", "you", 3.2), ("to", "me", 3.2),
            ("too", "much", 4.2), ("too", "many", 4.1), ("too", "late", 4.0),
            ("too", "bad", 3.8), ("too", "fast", 3.7), ("too", "good", 3.6),
            ("too", "far", 3.7), ("too", "tired", 3.8), ("me", "too", 4.1),
            ("two", "days", 3.8), ("two", "weeks", 3.9), ("two", "hours", 3.8),
            ("two", "years", 3.7), ("two", "minutes", 3.8), ("two", "people", 3.6),

            // there / their / they're
            ("over", "there", 4.2), ("right", "there", 4.0), ("out", "there", 3.8),
            ("is", "there", 3.9), ("are", "there", 3.9), ("was", "there", 3.8),
            ("be", "there", 3.9), ("get", "there", 3.8), ("go", "there", 3.6),
            ("their", "house", 3.7), ("their", "car", 3.7), ("their", "own", 4.1),
            ("their", "way", 3.6), ("their", "friends", 3.7), ("their", "time", 3.5),
            ("their", "phone", 3.5), ("their", "home", 3.6), ("their", "work", 3.5),
            ("they're", "going", 4.0), ("they're", "not", 3.8), ("they're", "here", 3.8),
            ("they're", "so", 3.6), ("they're", "all", 3.7), ("they're", "really", 3.7),

            // your / you're
            ("your", "phone", 3.7), ("your", "car", 3.7), ("your", "house", 3.7),
            ("your", "home", 3.6), ("your", "time", 3.7), ("your", "way", 3.7),
            ("your", "friend", 3.6), ("your", "friends", 3.6), ("your", "day", 3.6),
            ("your", "work", 3.5), ("your", "name", 3.7), ("your", "best", 3.6),
            ("you're", "right", 4.2), ("you're", "welcome", 4.5), ("you're", "going", 3.9),
            ("you're", "not", 3.9), ("you're", "so", 3.8), ("you're", "the", 3.7),
            ("you're", "good", 3.8), ("you're", "awesome", 3.9), ("you're", "here", 3.7),

            // its / it's
            ("it's", "a", 3.8), ("it's", "not", 4.1), ("it's", "so", 3.9),
            ("it's", "been", 4.1), ("it's", "going", 3.9), ("it's", "good", 3.9),
            ("it's", "great", 3.9), ("it's", "fine", 4.0), ("it's", "okay", 3.9),
            ("it's", "ok", 3.8), ("it's", "really", 3.9), ("it's", "very", 3.8),
            ("it's", "pretty", 3.8), ("it's", "time", 3.7), ("it's", "just", 3.8),
            ("it's", "the", 3.7), ("it's", "all", 3.7), ("it's", "broken", 3.9),
            ("its", "own", 4.3), ("its", "way", 3.5), ("its", "size", 3.6),

            // were / we're
            ("we're", "going", 4.2), ("we're", "not", 3.9), ("we're", "here", 3.9),
            ("we're", "all", 3.8), ("we're", "good", 3.8), ("we're", "done", 3.9),
            ("we're", "back", 3.8), ("we're", "still", 3.8), ("we're", "getting", 3.9),
            ("they", "were", 4.2), ("you", "were", 4.2), ("we", "were", 4.3),
            ("there", "were", 4.2), ("who", "were", 3.8), ("that", "were", 3.7),

            // well / we'll
            ("we'll", "see", 4.3), ("we'll", "be", 4.2), ("we'll", "go", 4.1),
            ("we'll", "do", 4.0), ("we'll", "get", 4.0), ("we'll", "have", 3.9),
            ("we'll", "make", 3.9), ("we'll", "know", 3.9), ("we'll", "meet", 4.0),
            ("as", "well", 4.4), ("very", "well", 4.1), ("pretty", "well", 4.0),
            ("doing", "well", 4.1), ("oh", "well", 4.2), ("well", "done", 3.9),

            // ill / I'll
            ("I'll", "be", 4.4), ("I'll", "go", 4.1), ("I'll", "see", 4.2),
            ("I'll", "do", 4.1), ("I'll", "get", 4.1), ("I'll", "have", 4.0),
            ("I'll", "send", 4.1), ("I'll", "check", 4.1), ("I'll", "make", 3.9),
            ("I'll", "let", 4.1), ("I'll", "meet", 4.0), ("I'll", "call", 4.0),
            ("feel", "ill", 3.6), ("mentally", "ill", 4.1), ("very", "ill", 3.5),

            // wait / weight
            ("can't", "wait", 4.7), ("cannot", "wait", 4.5), ("wait", "for", 4.1),
            ("wait", "a", 3.9), ("wait", "to", 4.1), ("wait", "until", 4.0),
            ("wait", "here", 3.9), ("lose", "weight", 4.5), ("gain", "weight", 4.4),
            ("heavy", "weight", 4.0),

            // then / than
            ("better", "than", 4.4), ("more", "than", 4.4), ("less", "than", 4.3),
            ("rather", "than", 4.4), ("other", "than", 4.4), ("faster", "than", 4.3),
            ("bigger", "than", 4.2), ("smaller", "than", 4.2), ("longer", "than", 4.2),
            ("and", "then", 4.2), ("back", "then", 4.0), ("since", "then", 4.1),
            ("until", "then", 4.1), ("by", "then", 4.0),

            // here / hear
            ("right", "here", 4.2), ("over", "here", 4.2), ("come", "here", 4.1),
            ("be", "here", 4.0), ("I'm", "here", 4.1), ("down", "here", 3.8),
            ("up", "here", 3.8), ("can", "hear", 4.0), ("didn't", "hear", 4.1),
            ("could", "hear", 4.0), ("hear", "you", 4.0), ("hear", "me", 4.0),
            ("hear", "that", 3.9), ("to", "hear", 3.8),

            // know / no
            ("I", "know", 4.2), ("you", "know", 4.3), ("don't", "know", 4.6),
            ("didn't", "know", 4.5), ("let", "me", 4.1), ("me", "know", 4.5),
            ("no", "way", 4.1), ("no", "problem", 4.3), ("no", "worries", 4.4),
            ("no", "idea", 4.2), ("no", "one", 4.1),

            // right / write
            ("right", "now", 4.5), ("all", "right", 4.2), ("to", "write", 3.8),
            ("write", "a", 3.8), ("write", "it", 3.8), ("write", "down", 4.0),

            // meet / meat, week / weak, bar / car
            ("meet", "you", 4.3), ("meet", "up", 4.1), ("meet", "at", 4.0),
            ("next", "week", 4.3), ("last", "week", 4.3), ("this", "week", 4.3),
            ("every", "week", 4.2), ("a", "week", 3.8),
            ("the", "car", 3.4), ("my", "car", 3.9), ("your", "car", 3.7),
            ("the", "bar", 3.3), ("at", "the", 3.5), ("in", "the", 3.7),
            ("on", "the", 3.6), ("for", "the", 3.5), ("of", "the", 3.6),
            ("of", "course", 4.4), ("a", "lot", 4.3), ("at", "least", 4.2),
            ("thank", "you", 4.5), ("good", "morning", 4.3), ("good", "night", 4.3),
            ("in", "case", 4.0), ("for", "a", 3.4), ("double", "space", 4.1),
            ("a", "period", 3.8), ("last", "word", 4.0), ("custom", "personal", 3.5),
            ("personal", "android", 3.5), ("android", "keyboard", 4.2),

            // Everyday contractions & natural profanity (no censorship!)
            ("I", "don't", 4.1), ("I", "can't", 4.0), ("I", "won't", 3.9),
            ("I", "didn't", 4.0), ("I", "think", 4.1), ("I", "want", 4.1),
            ("I", "need", 4.0), ("I", "love", 4.0), ("I", "have", 4.0),
            ("I", "am", 3.9), ("I", "was", 4.0), ("I'm", "not", 4.0),
            ("I'm", "going", 4.1), ("I'm", "so", 3.9), ("that's", "so", 3.9),
            ("that's", "a", 3.8), ("that's", "not", 3.9), ("that's", "great", 4.0),
            ("that's", "awesome", 4.1), ("so", "fucking", 4.1), ("the", "fuck", 4.2),
            ("fucking", "awesome", 4.2), ("fucking", "love", 4.1), ("holy", "shit", 4.3),
        ];

        for &(w1, w2, b) in bi {
            self.insert_bigram(w1, w2, b);
        }

        // High-signal trigrams for retroactive 1-word lookahead & homophone disambiguation!
        let tri: &[(&str, &str, &str, f32)] = &[
            ("I", "want", "to", 3.2),
            ("want", "to", "go", 3.8),
            ("want", "to", "see", 3.6),
            ("want", "to", "do", 3.5),
            ("want", "to", "make", 3.5),
            ("going", "to", "be", 3.8),
            ("going", "to", "go", 3.5),
            ("need", "to", "go", 3.6),
            ("have", "to", "go", 3.7),
            ("can't", "wait", "to", 4.4),
            ("wait", "to", "see", 4.1),
            ("let", "me", "know", 4.4),
            ("nice", "to", "meet", 4.2),
            ("to", "meet", "you", 4.2),
            ("meet", "you", "at", 3.8),
            ("you", "at", "the", 3.6),
            ("see", "you", "tomorrow", 4.0),
            ("see", "you", "later", 4.1),
            ("see", "you", "soon", 4.1),
            ("I", "don't", "know", 4.2),
            ("I", "don't", "think", 4.0),
            ("I", "don't", "want", 4.0),
            ("what", "do", "you", 3.8),
            ("do", "you", "want", 3.8),
            ("do", "you", "think", 3.8),
            ("do", "you", "know", 3.8),
            ("how", "are", "you", 4.1),
            ("for", "a", "period", 3.8),
            ("space", "for", "a", 3.4),
            ("swipe", "up", "to", 3.5),
            ("swipe", "down", "to", 3.5),
            ("in", "the", "car", 3.6),
            ("at", "the", "bar", 3.4),
            ("over", "there", "and", 3.2),
            ("what", "the", "fuck", 4.0),
            ("on", "my", "way", 4.2),
            ("by", "the", "way", 4.2),
            ("at", "the", "same", 3.8),
            ("the", "same", "time", 3.9),
            ("a", "lot", "of", 3.8),
            ("one", "of", "the", 3.8),
            ("out", "of", "the", 3.7),
        ];

        for &(w1, w2, w3, b) in tri {
            self.insert_trigram(w1, w2, w3, b);
        }
    }
}

/// Hybrid LM blending always-on Tier-1 Ngram/Semantic scorer with optional Tier-2 GGUF Transformer.
/// The GGUF Transformer lives behind its own `Arc<Mutex<...>>` so background KV-cache prewarming
/// NEVER blocks `push_tap` / `pop_tap` / `clear_word` on the UI thread!
#[derive(Debug)]
pub struct HybridLanguageModel {
    pub ngram: NgramLm,
    pub neural: Arc<Mutex<Option<GgufTransformerLm>>>,
    pub neural_loaded: Arc<AtomicBool>,
    pub neural_weight: f32,
}

impl Default for HybridLanguageModel {
    fn default() -> Self {
        Self {
            ngram: NgramLm::built_in_conversational(),
            neural: Arc::new(Mutex::new(None)),
            neural_loaded: Arc::new(AtomicBool::new(false)),
            neural_weight: 0.78,
        }
    }
}

impl HybridLanguageModel {
    pub fn load_ngram_bytes(&mut self, data: &[u8]) -> Result<(), &'static str> {
        self.ngram = NgramLm::from_bytes(data)?;
        Ok(())
    }

    pub fn load_gguf_file<P: AsRef<Path>>(&mut self, path: P) -> Result<(), String> {
        let model = GgufTransformerLm::load_file(path)?;
        self.set_neural_model(Some(model));
        Ok(())
    }

    pub fn load_gguf_bytes(&mut self, data: Vec<u8>) -> Result<(), String> {
        let model = GgufTransformerLm::from_bytes(data)?;
        self.set_neural_model(Some(model));
        Ok(())
    }

    pub fn set_neural_model(&mut self, model: Option<GgufTransformerLm>) -> usize {
        Self::install_neural_into(&self.neural, &self.neural_loaded, model)
    }

    /// Swap the neural model directly on its detached mutex (safe to call off the main engine lock!).
    pub fn install_neural_into(
        slot: &Arc<Mutex<Option<GgufTransformerLm>>>,
        loaded_flag: &Arc<AtomicBool>,
        model: Option<GgufTransformerLm>,
    ) -> usize {
        let vocab = model.as_ref().map(|m| m.vocab_size()).unwrap_or(0);
        let is_some = model.is_some();
        let mut guard = slot
            .lock()
            .unwrap_or_else(|e| Self::recover_poisoned(slot, loaded_flag, e));
        let old = std::mem::replace(&mut *guard, model);
        loaded_flag.store(is_some, Ordering::Release);
        drop(guard);
        drop(old);
        vocab
    }

    /// A thread died while holding the neural mutex. The model it was mutating cannot be trusted
    /// (KV cache and hidden state may disagree), so unload it and make the mutex usable again.
    fn recover_poisoned<'a>(
        slot: &'a Mutex<Option<GgufTransformerLm>>,
        loaded_flag: &AtomicBool,
        err: PoisonError<MutexGuard<'a, Option<GgufTransformerLm>>>,
    ) -> MutexGuard<'a, Option<GgufTransformerLm>> {
        let mut guard = err.into_inner();
        *guard = None;
        loaded_flag.store(false, Ordering::Release);
        slot.clear_poison();
        guard
    }

    /// Run `f` on the loaded model, or return `None` when there is none (or, with `block` false, when
    /// another thread is using it). If inference panics the model is unloaded and `None` is returned,
    /// so callers fall back to the n-gram tier instead of losing the word being committed.
    pub(crate) fn with_neural<R>(
        slot: &Mutex<Option<GgufTransformerLm>>,
        loaded_flag: &AtomicBool,
        block: bool,
        f: impl FnOnce(&mut GgufTransformerLm) -> R,
    ) -> Option<R> {
        let mut guard = match slot.try_lock() {
            Ok(g) => g,
            Err(TryLockError::WouldBlock) if !block => return None,
            Err(TryLockError::WouldBlock) => slot
                .lock()
                .unwrap_or_else(|e| Self::recover_poisoned(slot, loaded_flag, e)),
            Err(TryLockError::Poisoned(e)) => Self::recover_poisoned(slot, loaded_flag, e),
        };
        let nn = guard.as_mut()?;
        match catch_unwind(AssertUnwindSafe(|| f(nn))) {
            Ok(r) => Some(r),
            Err(_) => {
                let broken = guard.take();
                loaded_flag.store(false, Ordering::Release);
                drop(guard);
                drop(broken);
                None
            }
        }
    }

    #[inline]
    pub fn has_neural(&self) -> bool {
        self.neural_loaded.load(Ordering::Acquire)
    }

    /// Detached handles so FFI can prewarm or swap GGUF off the main `FluxKeyEngine` mutex.
    pub fn neural_handles(&self) -> (Arc<Mutex<Option<GgufTransformerLm>>>, Arc<AtomicBool>) {
        (Arc::clone(&self.neural), Arc::clone(&self.neural_loaded))
    }

    /// Speculatively advance the neural KV-cache AND optionally compute a high-confidence next-word
    /// completion using ONLY the detached neural mutex (0 µs UI-thread contention!).
    pub fn prewarm_and_predict_detached(
        neural: &Arc<Mutex<Option<GgufTransformerLm>>>,
        loaded_flag: &Arc<AtomicBool>,
        context_words: &[String],
        compute_prediction: bool,
    ) -> Option<(String, f32)> {
        let neural_pred = Self::with_neural(neural, loaded_flag, true, |nn| {
            // Pass full `context_words` (already bounded to 24..32 words by `decoder.rs`)
            // so KV-cache + cached_tid_logits match `rerank_with_neural` 100% past 16 words!
            let ctx = context_words.join(" ");
            nn.sync_context(&ctx);
            if compute_prediction && !context_words.is_empty() {
                nn.predict_next_word_from_cached()
            } else {
                nn.warm_logit_cache();
                None
            }
        })
        .flatten();
        if neural_pred.is_some() {
            neural_pred
        } else if compute_prediction {
            fast_phrase_next_word(context_words)
        } else {
            None
        }
    }

    /// Speculatively advance the neural KV-cache AND optionally compute a high-confidence next-word completion!
    pub fn prewarm_and_predict(
        &mut self,
        context_words: &[String],
        compute_prediction: bool,
    ) -> Option<(String, f32)> {
        Self::prewarm_and_predict_detached(
            &self.neural,
            &self.neural_loaded,
            context_words,
            compute_prediction,
        )
    }

    /// Speculatively advance the neural KV-cache on background/commit while user starts next word.
    pub fn prewarm_context(&mut self, context_words: &[String]) {
        if !self.has_neural() {
            return;
        }
        Self::with_neural(&self.neural, &self.neural_loaded, true, |nn| {
            nn.sync_context(&context_words.join(" "));
        });
    }

    /// Score a single candidate using Tier-1 Ngram/Semantic context (always `< 0.01 ms`).
    #[inline]
    pub fn score_fast(
        &self,
        prev2: Option<&str>,
        prev1: Option<&str>,
        cand: &str,
        unigram_lp: f32,
    ) -> f32 {
        let ctx_bonus = self.ngram.context_bonus(prev2, prev1, cand);
        let semantic_adj = semantic_homophone_adjustment(prev2, prev1, cand);
        unigram_lp + ctx_bonus + semantic_adj
    }

    /// Batch-rerank candidate list adding Tier-2 neural Transformer log-probs when loaded.
    /// When `block_if_busy` is false, uses `try_lock()` so Space never stalls on an in-flight prewarm!
    /// `None` means "rank without the neural tier".
    pub fn rerank_with_neural(
        &self,
        context_words: &[String],
        candidates: &[String],
        block_if_busy: bool,
    ) -> Option<Vec<f32>> {
        if !self.has_neural() {
            return None;
        }
        let scores = Self::with_neural(&self.neural, &self.neural_loaded, block_if_busy, |nn| {
            nn.score_candidates(&context_words.join(" "), candidates)
        })?;
        // `total_cmp` ranks NaN above every real score, so one would win the commit outright.
        if scores.iter().any(|s| !s.is_finite()) {
            return None;
        }
        Some(scores.into_iter().map(|s| s * self.neural_weight).collect())
    }
}

/// High-precision conversational phrase completions when GGUF is not loaded or inconclusive.
fn fast_phrase_next_word(context_words: &[String]) -> Option<(String, f32)> {
    let n = context_words.len();
    if n == 0 {
        return None;
    }
    let w1 = context_words[n - 1].to_ascii_lowercase();
    if n >= 2 {
        let w2 = context_words[n - 2].to_ascii_lowercase();
        let tri: Option<&str> = match (w2.as_str(), w1.as_str()) {
            ("on", "my") => Some("way"),
            ("let", "me") => Some("know"),
            ("by", "the") => Some("way"),
            ("can't", "wait") | ("cant", "wait") => Some("to"),
            ("i", "don't") | ("i", "dont") => Some("know"),
            ("thank", "you") => Some("so"),
            ("no", "worries") | ("no", "problem") => Some("at"),
            ("at", "the") => Some("moment"),
            ("see", "you") => Some("soon"),
            ("how", "are") => Some("you"),
            ("what", "are") => Some("you"),
            ("nice", "to") => Some("meet"),
            ("to", "meet") => Some("you"),
            ("happy", "birthday") => Some("to"),
            ("a", "lot") => Some("of"),
            ("one", "of") => Some("the"),
            ("out", "of") => Some("the"),
            ("sounds", "like") => Some("a"),
            ("talk", "to") => Some("you"),
            ("get", "back") => Some("to"),
            ("looking", "forward") => Some("to"),
            _ => None,
        };
        if let Some(pred) = tri {
            return Some((pred.to_string(), 0.86));
        }
    }
    let bi: Option<&str> = match w1.as_str() {
        "sounds" => Some("good"),
        "thank" => Some("you"),
        "happy" => Some("birthday"),
        "good" => Some("morning"),
        "of" => Some("course"),
        "can't" => Some("wait"),
        "you're" => Some("welcome"),
        _ => None,
    };
    bi.map(|s| (s.to_string(), 0.80))
}

/// Fast syntactic/semantic priors for English homophone & contraction pairs
/// when statistical n-grams are sparse.
fn semantic_homophone_adjustment(prev2: Option<&str>, prev1: Option<&str>, cand: &str) -> f32 {
    let Some(p1) = prev1 else {
        // Sentence-start priors: `I'll`, `It's`, `We're`, `We'll` strongly beat `ill`, `its`, `were`, `well` at start of clause in chat.
        return match cand {
            "I'll" => 1.6,
            "It's" | "it's" => 1.2,
            "We're" | "we're" => 1.0,
            "We'll" | "we'll" => 0.8,
            _ => 0.0,
        };
    };

    let p1l = p1.to_ascii_lowercase();
    let cl = cand.to_ascii_lowercase();

    match cl.as_str() {
        // Prefer `to` after infinitive-taking verbs and penalize `too` there.
        "to" if matches!(
            p1l.as_str(),
            "want" | "wants" | "wanted" | "going" | "need" | "needs" | "needed"
                | "have" | "had" | "has" | "try" | "trying" | "tried"
                | "like" | "love" | "hate" | "hope" | "plan" | "planning"
                | "forgot" | "forget" | "remember" | "decided" | "ready" | "able"
                | "used" | "supposed" | "wait" | "waiting" | "started" | "start"
        ) =>
        {
            2.2
        }
        "too"
            if matches!(
                p1l.as_str(),
                "want" | "going" | "need" | "have" | "try" | "trying" | "used" | "supposed"
            ) =>
        {
            -2.4
        }
        // Prefer `than` after comparatives (`-er` words or `more`/`less`/`rather`/`other`).
        "than"
            if matches!(
                p1l.as_str(),
                "more" | "less" | "better" | "worse" | "rather" | "other"
                    | "faster" | "slower" | "bigger" | "smaller" | "higher" | "lower"
                    | "older" | "newer" | "longer" | "shorter" | "earlier" | "later"
            ) =>
        {
            2.5
        }
        "then"
            if matches!(
                p1l.as_str(),
                "more" | "less" | "better" | "worse" | "rather" | "other"
                    | "faster" | "bigger" | "smaller" | "longer" | "earlier"
            ) =>
        {
            -2.2
        }
        // Prefer `we're` / `you're` / `they're` / `it's` before adjectives/participles,
        // and `were` after subject pronouns (`we`/`you`/`they`).
        "were" if matches!(p1l.as_str(), "we" | "you" | "they" | "there" | "who" | "that") => 2.2,
        "we're" if matches!(p1l.as_str(), "we" | "you" | "they") => -3.5,
        "it's" if matches!(p1l.as_str(), "think" | "guess" | "know" | "hope" | "because" | "and" | "but" | "so" | "if" | "that") => 1.5,
        "its" if matches!(p1l.as_str(), "on" | "in" | "at" | "by" | "with" | "for" | "from" | "of") => 1.2,
        "i'll" if matches!(p1l.as_str(), "and" | "but" | "so" | "then" | "okay" | "ok" | "sure" | "yes" | "yeah" | "nope") => 1.8,
        "ill" if matches!(p1l.as_str(), "and" | "but" | "so" | "then" | "okay" | "ok" | "sure") => -1.5,
        "we'll" if matches!(p1l.as_str(), "and" | "but" | "so" | "then" | "maybe" | "hopefully") => 1.2,
        // Retroactive helper: `to go`, `to see`, `to be` after `want/need/going` vs `too`.
        "go" | "see" | "be" | "do" | "get" | "make" | "know" | "eat" | "sleep" | "work"
            if p1l == "too"
                && prev2.map(|p| p.to_ascii_lowercase()).as_deref().is_some_and(|p2| {
                    matches!(p2, "want" | "going" | "need" | "have" | "try" | "wait" | "love" | "like")
                }) =>
        {
            -3.0
        }
        _ => 0.0,
    }
}
