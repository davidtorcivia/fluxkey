//! Compact binary English lexicon (`FLX2` zero-parse mmap + `FLX1` legacy support),
//! contraction/apostrophe restoration, dual-channel cognitive/phonetic confusion penalties,
//! misspelling overrides, and emoji hints.

use std::collections::HashMap;
use std::sync::Arc;

use crate::mmap::MappedBytes;
use crate::types::letter_idx;

pub const FLX_MAGIC: &[u8; 4] = b"FLX1";
pub const FLX2_MAGIC: &[u8; 4] = b"FLX2";

pub const FLAG_IS_WORD: u8 = 1 << 0;
pub const FLAG_HAS_CANONICAL: u8 = 1 << 1;

const FLX2_NONE_WORD_ID: u32 = 0x7_FFFF;
const FLX2_ROOT_CH: u8 = 31;

#[derive(Debug, Clone, Copy)]
pub struct TrieNode {
    /// Lowercase letter index `0..26` (or `255` for root).
    pub ch: u8,
    pub flags: u8,
    pub num_children: u8,
    /// Quantized maximum word log-prob reachable in this subtree (packs into existing alignment byte:
    /// 0 bytes APK growth!). `0` = unset, `1..=255` -> `-((q - 1) as f32 * 0.1)` in `[-25.4, 0.0]`.
    pub max_subtree_q: u8,
    pub word_id: u32,
    pub first_child: u32,
}

#[inline]
fn pack_flx2_node(n: TrieNode) -> u64 {
    let ch = if n.ch < 26 { n.ch as u64 } else { FLX2_ROOT_CH as u64 };
    let is_word = ((n.flags & FLAG_IS_WORD) != 0) as u64;
    let num_ch = (n.num_children.min(26)) as u64;
    let mq = n.max_subtree_q as u64;
    let wid = if is_word != 0 {
        (n.word_id & FLX2_NONE_WORD_ID) as u64
    } else {
        FLX2_NONE_WORD_ID as u64
    };
    let fc = (n.first_child & 0x3F_FFFF) as u64;
    ch | (is_word << 5) | (num_ch << 6) | (mq << 11) | (wid << 19) | (fc << 38)
}

#[inline]
fn unpack_flx2_node(raw: u64) -> TrieNode {
    let ch5 = (raw & 0x1F) as u8;
    let ch = if ch5 < 26 { ch5 } else { 255 };
    let is_word = ((raw >> 5) & 1) as u8;
    let num_children = ((raw >> 6) & 0x1F) as u8;
    let max_subtree_q = ((raw >> 11) & 0xFF) as u8;
    let wid19 = ((raw >> 19) & (FLX2_NONE_WORD_ID as u64)) as u32;
    let first_child = ((raw >> 38) & 0x3F_FFFF) as u32;
    TrieNode {
        ch,
        flags: if is_word != 0 { FLAG_IS_WORD } else { 0 },
        num_children,
        max_subtree_q,
        word_id: if is_word != 0 { wid19 } else { u32::MAX },
        first_child,
    }
}

#[inline]
fn encode_word_lp_u16(lp: f32) -> u16 {
    if !lp.is_finite() {
        return u16::MAX;
    }
    ((-lp).clamp(0.0, 65.535) * 1000.0).round() as u16
}

#[inline]
fn decode_word_lp_u16(q: u16) -> f32 {
    -(q as f32) * 0.001
}

#[inline]
fn encode_subtree_lp(lp: f32) -> u8 {
    if !lp.is_finite() {
        return 255;
    }
    // Use `.floor()` on `-lp` so `decode(encode(lp)) >= lp` ALWAYS holds (strict A* admissibility!).
    let neg = (-lp).clamp(0.0, 25.4);
    ((neg * 10.0).floor() as u8).saturating_add(1)
}

#[inline]
fn decode_subtree_lp(q: u8) -> f32 {
    if q == 0 {
        -12.0
    } else {
        -((q - 1) as f32) * 0.1
    }
}

fn populate_subtree_heuristics(nodes: &mut [TrieNode], log_probs: &[f32]) {
    let mut sub_lp = vec![-25.4_f32; nodes.len()];
    // BFS layout guarantees parent index < every child index, so one reverse pass is exact O(N)!
    for i in (0..nodes.len()).rev() {
        let n = nodes[i];
        let mut best = if (n.flags & FLAG_IS_WORD) != 0 {
            log_probs.get(n.word_id as usize).copied().unwrap_or(-25.4)
        } else {
            -25.4
        };
        if n.num_children > 0 {
            let c0 = n.first_child as usize;
            let c1 = c0.saturating_add(n.num_children as usize).min(nodes.len());
            if c0 < c1 {
                for &child_lp in &sub_lp[c0..c1] {
                    if child_lp > best {
                        best = child_lp;
                    }
                }
            }
        }
        sub_lp[i] = best;
        nodes[i].max_subtree_q = encode_subtree_lp(best);
    }
}

/// Backing storage for `Lexicon`: either zero-parse `FLX2` direct `mmap` VMA (0 heap bytes!)
/// or owned `Vec`s (builder / built-in minimal / legacy `FLX1`).
#[derive(Debug, Clone)]
enum LexiconBacking {
    Owned {
        nodes: Vec<TrieNode>,
        words: Vec<String>,
        log_probs: Vec<f32>,
    },
    MmapFlx2 {
        data: Arc<MappedBytes>,
        n_nodes: usize,
        n_words: usize,
        word_meta_off: usize,
        word_lps_off: usize,
        word_pool_off: usize,
        word_pool_end: usize,
    },
}

/// Binary-loadable English lexicon with apostrophe variants, misspelling overrides, and emoji hints.
#[derive(Debug, Clone)]
pub struct Lexicon {
    backing: LexiconBacking,
    /// Extra apostrophe/casing variants indexed by lowercase alpha-only form (e.g. `"its"` -> `["it's"]`).
    pub variants: HashMap<String, Vec<(String, f32)>>,
    /// Direct cognitive misspelling table (`"definately"` -> `"definitely"`).
    pub misspellings: HashMap<String, String>,
    /// Word -> single high-signal emoji hint for the Ghost Micro-HUD.
    pub emoji_hints: HashMap<String, &'static str>,
    /// Entries of `EVERYDAY_WORDS` that the trie lacks or ranks lower, by number of letters. Beam
    /// search cannot reach them; the decoder scores their taps directly.
    everyday: Vec<Vec<EverydayWord>>,
}

/// A word of `EVERYDAY_WORDS`: `alpha` holds its lowercase letters only.
#[derive(Debug, Clone)]
pub struct EverydayWord {
    pub alpha: String,
    pub word: &'static str,
    pub lp: f32,
}

impl Lexicon {
    /// Build a lexicon from `(word, raw_frequency)` pairs.
    /// Words with apostrophes (e.g., `"don't"`, `"it's"`) are indexed under their alpha-only key
    /// (`"dont"`, `"its"`) so fast typists never need to touch the apostrophe key.
    pub fn build_from_entries<I, S>(entries: I) -> Self
    where
        I: IntoIterator<Item = (S, f64)>,
        S: AsRef<str>,
    {
        // Aggregate best canonical form & highest frequency per lowercase alpha-only key.
        let mut best_by_key: HashMap<String, (String, f64)> = HashMap::new();
        let mut variants: HashMap<String, Vec<(String, f32)>> = HashMap::new();
        let mut total_freq = 0.0_f64;

        let mut collected: Vec<(String, f64)> = Vec::new();
        for (raw_w, freq) in entries {
            let w = raw_w.as_ref().trim();
            if w.is_empty() || freq <= 0.0 {
                continue;
            }
            if !w.chars().all(|c| c.is_ascii_alphabetic() || c == '\'') {
                continue;
            }
            let alpha: String = w
                .chars()
                .filter(|c| c.is_ascii_alphabetic())
                .map(|c| c.to_ascii_lowercase())
                .collect();
            if alpha.is_empty() || alpha.len() > 28 {
                continue;
            }
            total_freq += freq;
            collected.push((w.to_string(), freq));
        }
        let log_total = total_freq.max(1.0).ln();

        for (w, freq) in collected {
            let alpha: String = w
                .chars()
                .filter(|c| c.is_ascii_alphabetic())
                .map(|c| c.to_ascii_lowercase())
                .collect();
            let lp = (freq.ln() - log_total) as f32;

            match best_by_key.get_mut(&alpha) {
                Some((existing_w, existing_f)) => {
                    if *existing_w != w {
                        if freq > *existing_f {
                            let old_w = std::mem::replace(existing_w, w);
                            let old_lp = (existing_f.ln() - log_total) as f32;
                            *existing_f = freq;
                            variants.entry(alpha).or_default().push((old_w, old_lp));
                        } else {
                            variants.entry(alpha).or_default().push((w, lp));
                        }
                    }
                }
                None => {
                    best_by_key.insert(alpha, (w, freq));
                }
            }
        }

        // Inject guaranteed core English contractions & ambiguous apostrophe pairs.
        Self::seed_contraction_variants(&mut best_by_key, &mut variants, log_total);

        // Build flat sorted trie for fast cache-local beam search.
        let mut keys: Vec<(String, String, f32)> = best_by_key
            .into_iter()
            .map(|(alpha, (canon, freq))| {
                let lp = (freq.max(1.0).ln() - log_total) as f32;
                (alpha, canon, lp)
            })
            .collect();
        keys.sort_by(|a, b| a.0.cmp(&b.0));

        // Build pointer-based temporary trie, then flatten in BFS order for contiguous children.
        #[derive(Default)]
        struct TempNode {
            ch: u8,
            word_id: Option<u32>,
            children: Vec<TempNode>,
        }

        let mut root = TempNode {
            ch: 255,
            word_id: None,
            children: Vec::new(),
        };
        let mut words = Vec::with_capacity(keys.len());
        let mut log_probs = Vec::with_capacity(keys.len());

        for (alpha, canon, lp) in keys {
            let wid = words.len() as u32;
            words.push(canon);
            log_probs.push(lp);

            let mut cur = &mut root;
            for b in alpha.bytes() {
                let c = b - b'a';
                let pos = cur.children.binary_search_by_key(&c, |n| n.ch);
                let idx = match pos {
                    Ok(i) => i,
                    Err(i) => {
                        cur.children.insert(
                            i,
                            TempNode {
                                ch: c,
                                word_id: None,
                                children: Vec::new(),
                            },
                        );
                        i
                    }
                };
                cur = &mut cur.children[idx];
            }
            cur.word_id = Some(wid);
        }

        // Flatten via BFS so every node's children occupy [first_child .. first_child + num_children).
        let mut nodes: Vec<TrieNode> = Vec::new();
        let mut queue: Vec<(&TempNode, usize)> = Vec::new();

        nodes.push(TrieNode {
            ch: 255,
            flags: 0,
            num_children: root.children.len() as u8,
            max_subtree_q: 0,
            word_id: u32::MAX,
            first_child: 0,
        });
        queue.push((&root, 0));

        let mut head = 0usize;
        while head < queue.len() {
            let (tnode, flat_idx) = queue[head];
            head += 1;

            if tnode.children.is_empty() {
                continue;
            }
            let first = nodes.len() as u32;
            nodes[flat_idx].first_child = first;
            nodes[flat_idx].num_children = tnode.children.len() as u8;

            for child in &tnode.children {
                let child_flat = nodes.len();
                let (flags, wid) = match child.word_id {
                    Some(id) => (FLAG_IS_WORD, id),
                    None => (0, u32::MAX),
                };
                nodes.push(TrieNode {
                    ch: child.ch,
                    flags,
                    num_children: child.children.len() as u8,
                    max_subtree_q: 0,
                    word_id: wid,
                    first_child: 0,
                });
                queue.push((child, child_flat));
            }
        }

        populate_subtree_heuristics(&mut nodes, &log_probs);

        Self {
            backing: LexiconBacking::Owned {
                nodes,
                words,
                log_probs,
            },
            variants,
            misspellings: default_misspellings(),
            emoji_hints: default_emoji_hints(),
            everyday: Vec::new(),
        }
        .with_everyday_words()
    }

    fn with_everyday_words(mut self) -> Self {
        let mut by_len: Vec<Vec<EverydayWord>> = Vec::new();
        for (word, lp) in everyday_words() {
            let alpha: String = word
                .chars()
                .filter(|c| c.is_ascii_alphabetic())
                .map(|c| c.to_ascii_lowercase())
                .collect();
            if self
                .lookup_trie(&alpha)
                .is_some_and(|(_, known, known_lp)| known.eq_ignore_ascii_case(word) && known_lp >= lp)
            {
                continue;
            }
            if by_len.len() <= alpha.len() {
                by_len.resize(alpha.len() + 1, Vec::new());
            }
            by_len[alpha.len()].push(EverydayWord { alpha, word, lp });
        }
        for words in &mut by_len {
            words.sort_by(|a, b| a.alpha.cmp(&b.alpha));
        }
        self.everyday = by_len;
        self
    }

    /// Everyday words of `letters` letters that the beam does not offer (well enough) by itself.
    pub fn everyday_of_len(&self, letters: usize) -> &[EverydayWord] {
        self.everyday.get(letters).map_or(&[], |v| v.as_slice())
    }

    fn seed_contraction_variants(
        best_by_key: &mut HashMap<String, (String, f64)>,
        variants: &mut HashMap<String, Vec<(String, f32)>>,
        log_total: f64,
    ) {
        // Unambiguous contractions: typing `dont` should almost always become `don't`.
        let forced_contractions: &[(&str, &str, f64)] = &[
            ("i", "I", 5_000_000.0),
            ("im", "I'm", 2_400_000.0),
            ("ive", "I've", 900_000.0),
            ("dont", "don't", 2_600_000.0),
            ("cant", "can't", 1_600_000.0),
            ("wont", "won't", 950_000.0),
            ("didnt", "didn't", 1_300_000.0),
            ("doesnt", "doesn't", 900_000.0),
            ("isnt", "isn't", 750_000.0),
            ("arent", "aren't", 550_000.0),
            ("wasnt", "wasn't", 650_000.0),
            ("werent", "weren't", 320_000.0),
            ("havent", "haven't", 520_000.0),
            ("hasnt", "hasn't", 300_000.0),
            ("hadnt", "hadn't", 240_000.0),
            ("couldnt", "couldn't", 600_000.0),
            ("wouldnt", "wouldn't", 680_000.0),
            ("shouldnt", "shouldn't", 420_000.0),
            ("thats", "that's", 1_700_000.0),
            ("whats", "what's", 950_000.0),
            ("whos", "who's", 340_000.0),
            ("wheres", "where's", 340_000.0),
            ("heres", "here's", 520_000.0),
            ("theres", "there's", 880_000.0),
            ("youre", "you're", 1_450_000.0),
            ("youve", "you've", 520_000.0),
            ("youd", "you'd", 360_000.0),
            ("youll", "you'll", 520_000.0),
            ("theyre", "they're", 920_000.0),
            ("theyve", "they've", 280_000.0),
            ("theyd", "they'd", 200_000.0),
            ("theyll", "they'll", 320_000.0),
            ("weve", "we've", 520_000.0),
            ("hes", "he's", 820_000.0),
            ("shes", "she's", 680_000.0),
            ("lets", "let's", 800_000.0),
            ("aint", "ain't", 220_000.0),
            ("yall", "y'all", 240_000.0),
        ];

        for &(alpha, canon, boost_freq) in forced_contractions {
            let cur_freq = best_by_key.get(alpha).map(|x| x.1).unwrap_or(0.0);
            let f = cur_freq.max(boost_freq);
            best_by_key.insert(alpha.to_string(), (canon.to_string(), f));
            // Drop any noisy unpunctuated variant (e.g. `dont`) so `don't` cleanly wins.
            if let Some(vlist) = variants.get_mut(alpha) {
                vlist.retain(|(vw, _)| !vw.eq_ignore_ascii_case(alpha));
            }
        }

        // Ambiguous contraction pairs: BOTH forms surface so the semantic LM decides!
        let ambiguous: &[(&str, &str, f64)] = &[
            ("its", "it's", 1_800_000.0),
            ("were", "we're", 900_000.0),
            ("well", "we'll", 650_000.0),
            ("ill", "I'll", 1_100_000.0),
            ("id", "I'd", 600_000.0),
            ("wed", "we'd", 220_000.0),
            ("hell", "he'll", 320_000.0),
            ("shell", "she'll", 260_000.0),
            ("lets", "lets", 350_000.0),
        ];
        for &(alpha, alt, freq) in ambiguous {
            let lp = (freq.ln() - log_total) as f32;
            let list = variants.entry(alpha.to_string()).or_default();
            if !list.iter().any(|(w, _)| w == alt) {
                list.push((alt.to_string(), lp));
            }
        }
    }

    #[inline]
    pub fn node_count(&self) -> usize {
        match &self.backing {
            LexiconBacking::Owned { nodes, .. } => nodes.len(),
            LexiconBacking::MmapFlx2 { n_nodes, .. } => *n_nodes,
        }
    }

    #[inline]
    pub fn word_count(&self) -> usize {
        match &self.backing {
            LexiconBacking::Owned { words, .. } => words.len(),
            LexiconBacking::MmapFlx2 { n_words, .. } => *n_words,
        }
    }

    #[inline]
    pub fn node(&self, idx: usize) -> TrieNode {
        match &self.backing {
            LexiconBacking::Owned { nodes, .. } => nodes.get(idx).copied().unwrap_or(TrieNode {
                ch: 255,
                flags: 0,
                num_children: 0,
                max_subtree_q: 255,
                word_id: u32::MAX,
                first_child: 0,
            }),
            LexiconBacking::MmapFlx2 { data, n_nodes, .. } => {
                if idx >= *n_nodes {
                    return TrieNode {
                        ch: 255,
                        flags: 0,
                        num_children: 0,
                        max_subtree_q: 255,
                        word_id: u32::MAX,
                        first_child: 0,
                    };
                }
                let off = 32 + idx * 8;
                let raw = u64::from_le_bytes(data[off..off + 8].try_into().unwrap());
                unpack_flx2_node(raw)
            }
        }
    }

    #[inline]
    pub fn word(&self, wid: usize) -> &str {
        match &self.backing {
            LexiconBacking::Owned { words, .. } => words.get(wid).map(|s| s.as_str()).unwrap_or(""),
            LexiconBacking::MmapFlx2 {
                data,
                n_words,
                word_meta_off,
                word_pool_off,
                word_pool_end,
                ..
            } => {
                if wid >= *n_words {
                    return "";
                }
                let moff = word_meta_off + wid * 4;
                let meta = u32::from_le_bytes(data[moff..moff + 4].try_into().unwrap());
                let off = (meta & 0x07FF_FFFF) as usize;
                let len = (meta >> 27) as usize;
                let s0 = word_pool_off + off;
                let s1 = s0 + len;
                if s1 <= *word_pool_end {
                    std::str::from_utf8(&data[s0..s1]).unwrap_or("")
                } else {
                    ""
                }
            }
        }
    }

    #[inline]
    pub fn word_lp(&self, wid: usize) -> f32 {
        match &self.backing {
            LexiconBacking::Owned { log_probs, .. } => log_probs.get(wid).copied().unwrap_or(-25.4),
            LexiconBacking::MmapFlx2 {
                data,
                n_words,
                word_lps_off,
                ..
            } => {
                if wid >= *n_words {
                    return -25.4;
                }
                let loff = word_lps_off + wid * 2;
                let q = u16::from_le_bytes(data[loff..loff + 2].try_into().unwrap());
                decode_word_lp_u16(q)
            }
        }
    }

    /// Child node index for letter `c` (`0..26`) using binary search on sorted children.
    #[inline]
    pub fn step(&self, node_idx: u32, ch_idx: u8) -> Option<u32> {
        match &self.backing {
            LexiconBacking::Owned { nodes, .. } => {
                let node = nodes.get(node_idx as usize)?;
                if node.num_children == 0 {
                    return None;
                }
                let start = node.first_child as usize;
                let end = start.checked_add(node.num_children as usize)?;
                let slice = nodes.get(start..end)?;
                slice
                    .binary_search_by_key(&ch_idx, |n| n.ch)
                    .ok()
                    .map(|offset| (start + offset) as u32)
            }
            LexiconBacking::MmapFlx2 { data, n_nodes, .. } => {
                let idx = node_idx as usize;
                if idx >= *n_nodes {
                    return None;
                }
                let raw = u64::from_le_bytes(data[32 + idx * 8..40 + idx * 8].try_into().unwrap());
                let num_children = ((raw >> 6) & 0x1F) as usize;
                if num_children == 0 {
                    return None;
                }
                let start = ((raw >> 38) & 0x3F_FFFF) as usize;
                let mut lo = 0usize;
                let mut hi = num_children;
                while lo < hi {
                    let mid = lo + ((hi - lo) >> 1);
                    let moff = 32 + (start + mid) * 8;
                    let mch = data[moff] & 0x1F;
                    if mch < ch_idx {
                        lo = mid + 1;
                    } else if mch > ch_idx {
                        hi = mid;
                    } else {
                        return Some((start + mid) as u32);
                    }
                }
                None
            }
        }
    }

    /// Look up an exact lowercase alpha-only string: `(canonical form, log-prob)` with a word id that is
    /// `u32::MAX` for words outside the trie.
    pub fn lookup_alpha(&self, alpha: &str) -> Option<(u32, &str, f32)> {
        self.lookup_trie(alpha).or_else(|| {
            let words = self.everyday_of_len(alpha.len());
            let e = &words[words.binary_search_by(|e| e.alpha.as_str().cmp(alpha)).ok()?];
            Some((u32::MAX, e.word, e.lp))
        })
    }

    fn lookup_trie(&self, alpha: &str) -> Option<(u32, &str, f32)> {
        let mut node = 0u32;
        for ch in alpha.chars() {
            let idx = letter_idx(ch)? as u8;
            node = self.step(node, idx)?;
        }
        let n = self.node(node as usize);
        if (n.flags & FLAG_IS_WORD) != 0 {
            let wid = n.word_id;
            Some((wid, self.word(wid as usize), self.word_lp(wid as usize)))
        } else {
            None
        }
    }

    /// Admissible A* upper bound on the log-prob of the highest-frequency word reachable from `node_idx`.
    #[inline]
    pub fn max_subtree_lp(&self, node_idx: u32) -> f32 {
        match &self.backing {
            LexiconBacking::Owned { nodes, .. } => nodes
                .get(node_idx as usize)
                .map(|n| decode_subtree_lp(n.max_subtree_q))
                .unwrap_or(-25.4),
            LexiconBacking::MmapFlx2 { data, n_nodes, .. } => {
                let idx = node_idx as usize;
                if idx >= *n_nodes {
                    return -25.4;
                }
                let raw = u64::from_le_bytes(data[32 + idx * 8..40 + idx * 8].try_into().unwrap());
                decode_subtree_lp(((raw >> 11) & 0xFF) as u8)
            }
        }
    }

    /// Return extra apostrophe/casing variants for a lowercase alpha key.
    #[inline]
    pub fn variants_for(&self, alpha: &str) -> &[(String, f32)] {
        self.variants
            .get(alpha)
            .map(|v| v.as_slice())
            .unwrap_or(&[])
    }

    /// Lookup optional emoji hint for a committed word.
    #[inline]
    pub fn emoji_hint(&self, word: &str) -> Option<&'static str> {
        let lower = word.to_ascii_lowercase();
        self.emoji_hints.get(&lower).copied()
    }

    /// Serialize to compact zero-parse `FLX2` binary format (8-byte packed nodes, 2-byte log-probs,
    /// contiguous word pool — ~21% smaller APK AND 0-parse `mmap` load in `< 0.15 ms`!).
    pub fn to_bytes(&self) -> Vec<u8> {
        let n_nodes = self.node_count();
        let n_words = self.word_count();
        let n_variants = self.variants.len();
        assert!(n_nodes <= 0x3F_FFFF, "FLX2 supports up to 4,194,303 trie nodes");
        assert!(n_words < FLX2_NONE_WORD_ID as usize, "FLX2 supports up to 524,286 words");

        let mut word_meta: Vec<u32> = Vec::with_capacity(n_words);
        let mut word_lps: Vec<u16> = Vec::with_capacity(n_words);
        let mut word_pool: Vec<u8> = Vec::with_capacity(n_words * 8);
        for wid in 0..n_words {
            let w = self.word(wid);
            // Truncate on a valid UTF-8 char boundary <= 31 bytes so FLX2 pool is always valid UTF-8.
            let mut clamped_len = w.len().min(31);
            while clamped_len > 0 && !w.is_char_boundary(clamped_len) {
                clamped_len -= 1;
            }
            let off = word_pool.len();
            assert!(off <= 0x07FF_FFFF, "FLX2 word pool exceeds 128 MB limit");
            word_meta.push(((off as u32) & 0x07FF_FFFF) | ((clamped_len as u32) << 27));
            word_pool.extend_from_slice(&w.as_bytes()[..clamped_len]);
            word_lps.push(encode_word_lp_u16(self.word_lp(wid)));
        }

        let nodes_bytes = n_nodes * 8;
        let word_meta_off = 32 + nodes_bytes;
        let word_lps_off = word_meta_off + n_words * 4;
        let word_pool_off = word_lps_off + n_words * 2;
        let variants_off = word_pool_off + word_pool.len();

        let mut out = Vec::with_capacity(variants_off + n_variants * 24 + 32);
        out.extend_from_slice(FLX2_MAGIC);
        out.extend_from_slice(&(n_nodes as u32).to_le_bytes());
        out.extend_from_slice(&(n_words as u32).to_le_bytes());
        out.extend_from_slice(&(n_variants as u32).to_le_bytes());
        out.extend_from_slice(&(word_meta_off as u32).to_le_bytes());
        out.extend_from_slice(&(word_lps_off as u32).to_le_bytes());
        out.extend_from_slice(&(word_pool_off as u32).to_le_bytes());
        out.extend_from_slice(&(variants_off as u32).to_le_bytes());

        for i in 0..n_nodes {
            out.extend_from_slice(&pack_flx2_node(self.node(i)).to_le_bytes());
        }
        for m in word_meta {
            out.extend_from_slice(&m.to_le_bytes());
        }
        for q in word_lps {
            out.extend_from_slice(&q.to_le_bytes());
        }
        out.extend_from_slice(&word_pool);

        // Sorted, so that the same words always give the same file.
        let mut variants: Vec<_> = self.variants.iter().collect();
        variants.sort_unstable_by_key(|(k, _)| k.as_str());
        for (k, list) in variants {
            let kb = k.as_bytes();
            out.push(kb.len() as u8);
            out.extend_from_slice(kb);
            out.push(list.len() as u8);
            for (vw, vlp) in list {
                let vb = vw.as_bytes();
                out.push(vb.len() as u8);
                out.extend_from_slice(vb);
                out.extend_from_slice(&vlp.to_le_bytes());
            }
        }
        out
    }

    /// Zero-parse `mmap` loader: keeps `FLX2` directly on the OS VMA (0 heap allocation for nodes,
    /// words, or log-probs!), falling back cleanly to `FLX1` parsing for legacy files.
    pub fn from_mapped(mapped: MappedBytes) -> Result<Self, &'static str> {
        if mapped.len() >= 32 && &mapped[0..4] == FLX2_MAGIC {
            return Self::from_flx2_mapped(Arc::new(mapped));
        }
        Self::from_flx1_bytes(&mapped)
    }

    /// Load from compact binary `FLX2` or legacy `FLX1` buffer.
    pub fn from_bytes(data: &[u8]) -> Result<Self, &'static str> {
        if data.len() >= 32 && &data[0..4] == FLX2_MAGIC {
            return Self::from_flx2_mapped(Arc::new(MappedBytes::Owned(data.to_vec())));
        }
        Self::from_flx1_bytes(data)
    }

    fn from_flx2_mapped(mapped: Arc<MappedBytes>) -> Result<Self, &'static str> {
        let data: &[u8] = &mapped;
        if data.len() < 32 || &data[0..4] != FLX2_MAGIC {
            return Err("invalid FLX2 header");
        }
        let u32_at = |off: usize| -> u32 {
            u32::from_le_bytes(data[off..off + 4].try_into().unwrap())
        };
        let n_nodes = u32_at(4) as usize;
        let n_words = u32_at(8) as usize;
        let n_variants = u32_at(12) as usize;
        let word_meta_off = u32_at(16) as usize;
        let word_lps_off = u32_at(20) as usize;
        let word_pool_off = u32_at(24) as usize;
        let variants_off = u32_at(28) as usize;

        let nodes_end = n_nodes
            .checked_mul(8)
            .and_then(|b| b.checked_add(32))
            .ok_or("FLX2 nodes overflow")?;
        let meta_end = n_words
            .checked_mul(4)
            .and_then(|b| b.checked_add(word_meta_off))
            .ok_or("FLX2 meta overflow")?;
        let lps_end = n_words
            .checked_mul(2)
            .and_then(|b| b.checked_add(word_lps_off))
            .ok_or("FLX2 lps overflow")?;
        if nodes_end > word_meta_off
            || meta_end > word_lps_off
            || lps_end > word_pool_off
            || word_pool_off > variants_off
            || variants_off > data.len()
        {
            return Err("invalid FLX2 section layout");
        }

        // Fast single-pass bounds, letter-index (`ch < 26`), and child-order validation over packed
        // 8-byte trie nodes (zero allocations — guarantees binary search & decoder indexing never panic!).
        for i in 0..n_nodes {
            let off = 32 + i * 8;
            let raw = u64::from_le_bytes(data[off..off + 8].try_into().unwrap());
            let ch5 = (raw & 0x1F) as u8;
            if i > 0 && ch5 >= 26 {
                return Err("invalid FLX2 node letter");
            }
            let is_word = ((raw >> 5) & 1) != 0;
            let num_children = ((raw >> 6) & 0x1F) as usize;
            let wid = ((raw >> 19) & (FLX2_NONE_WORD_ID as u64)) as usize;
            let first_child = ((raw >> 38) & 0x3F_FFFF) as usize;
            if num_children > 0 {
                let end = first_child
                    .checked_add(num_children)
                    .ok_or("invalid FLX2 child range")?;
                if end > n_nodes {
                    return Err("invalid FLX2 child range");
                }
                let mut prev_c = 0u8;
                for ci in 0..num_children {
                    let cch = data[32 + (first_child + ci) * 8] & 0x1F;
                    if cch >= 26 || (ci > 0 && cch <= prev_c) {
                        return Err("invalid or unsorted FLX2 children");
                    }
                    prev_c = cch;
                }
            }
            if is_word && wid >= n_words {
                return Err("invalid FLX2 word_id");
            }
        }

        // Validate word pool UTF-8 + every `(off, len)` span ONCE at load time.
        let pool = &data[word_pool_off..variants_off];
        let pool_str = std::str::from_utf8(pool).map_err(|_| "invalid utf8 in FLX2 pool")?;
        let pool_is_ascii = pool.is_ascii();
        for wid in 0..n_words {
            let moff = word_meta_off + wid * 4;
            let meta = u32::from_le_bytes(data[moff..moff + 4].try_into().unwrap());
            let off = (meta & 0x07FF_FFFF) as usize;
            let len = (meta >> 27) as usize;
            let end = off.checked_add(len).ok_or("FLX2 word span overflow")?;
            if end > pool.len()
                || (!pool_is_ascii && (!pool_str.is_char_boundary(off) || !pool_str.is_char_boundary(end)))
            {
                return Err("invalid FLX2 word span");
            }
        }

        let mut pos = variants_off;
        let read_f32 = |p: &mut usize| -> Result<f32, &'static str> {
            if *p + 4 > data.len() {
                return Err("truncated FLX2 f32");
            }
            let v = f32::from_le_bytes(data[*p..*p + 4].try_into().unwrap());
            *p += 4;
            Ok(v)
        };
        let mut variants = HashMap::with_capacity(n_variants.min(256));
        for _ in 0..n_variants {
            if pos >= data.len() {
                return Err("truncated FLX2 variant key len");
            }
            let klen = data[pos] as usize;
            pos += 1;
            if pos + klen + 1 > data.len() {
                return Err("truncated FLX2 variant key");
            }
            let k = std::str::from_utf8(&data[pos..pos + klen])
                .map_err(|_| "invalid utf8 variant key")?
                .to_string();
            pos += klen;
            let count = data[pos] as usize;
            pos += 1;
            let mut list = Vec::with_capacity(count);
            for _ in 0..count {
                if pos >= data.len() {
                    return Err("truncated FLX2 variant item");
                }
                let vlen = data[pos] as usize;
                pos += 1;
                if pos + vlen > data.len() {
                    return Err("truncated FLX2 variant word");
                }
                let vw = std::str::from_utf8(&data[pos..pos + vlen])
                    .map_err(|_| "invalid utf8 variant word")?
                    .to_string();
                pos += vlen;
                let vlp = read_f32(&mut pos)?;
                if !vlp.is_finite() {
                    return Err("non-finite FLX2 variant log-prob");
                }
                list.push((vw, vlp));
            }
            variants.insert(k, list);
        }

        Ok(Self {
            backing: LexiconBacking::MmapFlx2 {
                data: mapped,
                n_nodes,
                n_words,
                word_meta_off,
                word_lps_off,
                word_pool_off,
                word_pool_end: variants_off,
            },
            variants,
            misspellings: default_misspellings(),
            emoji_hints: default_emoji_hints(),
            everyday: Vec::new(),
        }
        .with_everyday_words())
    }

    /// Legacy `FLX1` deserializer (retained for 100% backward compatibility).
    fn from_flx1_bytes(data: &[u8]) -> Result<Self, &'static str> {
        if data.len() < 16 || &data[0..4] != FLX_MAGIC {
            return Err("invalid FLX1 header");
        }
        let mut pos = 4usize;
        let read_u32 = |p: &mut usize| -> Result<u32, &'static str> {
            if *p + 4 > data.len() {
                return Err("truncated FLX1 u32");
            }
            let v = u32::from_le_bytes(data[*p..*p + 4].try_into().unwrap());
            *p += 4;
            Ok(v)
        };
        let read_f32 = |p: &mut usize| -> Result<f32, &'static str> {
            if *p + 4 > data.len() {
                return Err("truncated FLX1 f32");
            }
            let v = f32::from_le_bytes(data[*p..*p + 4].try_into().unwrap());
            *p += 4;
            Ok(v)
        };

        let n_nodes = read_u32(&mut pos)? as usize;
        let n_words = read_u32(&mut pos)? as usize;
        let n_variants = read_u32(&mut pos)? as usize;
        // Smallest encodings: 12-byte node, 5-byte word, 2-byte variant list. Checked before any
        // `with_capacity`, because a failed allocation aborts the process.
        let min_len = n_nodes as u64 * 12 + n_words as u64 * 5 + n_variants as u64 * 2;
        if min_len > (data.len() - pos) as u64 {
            return Err("truncated FLX1 file");
        }

        let mut has_heuristics = false;
        let mut nodes = Vec::with_capacity(n_nodes);
        for _ in 0..n_nodes {
            if pos + 12 > data.len() {
                return Err("truncated FLX1 node");
            }
            let ch = data[pos];
            let flags = data[pos + 1];
            let num_children = data[pos + 2];
            let max_subtree_q = data[pos + 3];
            if max_subtree_q != 0 {
                has_heuristics = true;
            }
            pos += 4;
            let word_id = read_u32(&mut pos)?;
            let first_child = read_u32(&mut pos)?;
            nodes.push(TrieNode {
                ch,
                flags,
                num_children,
                max_subtree_q,
                word_id,
                first_child,
            });
        }

        let mut words = Vec::with_capacity(n_words);
        let mut log_probs = Vec::with_capacity(n_words);
        for _ in 0..n_words {
            if pos >= data.len() {
                return Err("truncated FLX1 word len");
            }
            let len = data[pos] as usize;
            pos += 1;
            if pos + len > data.len() {
                return Err("truncated FLX1 word");
            }
            let s = std::str::from_utf8(&data[pos..pos + len])
                .map_err(|_| "invalid utf8 in FLX1")?
                .to_string();
            pos += len;
            let lp = read_f32(&mut pos)?;
            if !lp.is_finite() {
                return Err("non-finite FLX1 word log-prob");
            }
            words.push(s);
            log_probs.push(lp);
        }

        let mut variants = HashMap::with_capacity(n_variants);
        for _ in 0..n_variants {
            if pos >= data.len() {
                return Err("truncated FLX1 variant key len");
            }
            let klen = data[pos] as usize;
            pos += 1;
            if pos + klen + 1 > data.len() {
                return Err("truncated FLX1 variant key");
            }
            let k = std::str::from_utf8(&data[pos..pos + klen])
                .map_err(|_| "invalid utf8 variant key")?
                .to_string();
            pos += klen;
            let count = data[pos] as usize;
            pos += 1;
            let mut list = Vec::with_capacity(count);
            for _ in 0..count {
                if pos >= data.len() {
                    return Err("truncated FLX1 variant item");
                }
                let vlen = data[pos] as usize;
                pos += 1;
                if pos + vlen > data.len() {
                    return Err("truncated FLX1 variant word");
                }
                let vw = std::str::from_utf8(&data[pos..pos + vlen])
                    .map_err(|_| "invalid utf8 variant word")?
                    .to_string();
                pos += vlen;
                let vlp = read_f32(&mut pos)?;
                if !vlp.is_finite() {
                    return Err("non-finite FLX1 variant log-prob");
                }
                list.push((vw, vlp));
            }
            variants.insert(k, list);
        }

        // Validate trie indices so malformed binary files can never panic at runtime.
        // The decoder uses child letters as indices into 26-entry tables, and `step` binary-searches them.
        for i in 0..nodes.len() {
            let n = nodes[i];
            if n.num_children > 0 {
                let start = n.first_child as usize;
                let children = start
                    .checked_add(n.num_children as usize)
                    .and_then(|end| nodes.get(start..end))
                    .ok_or("invalid FLX1 child range")?;
                if children.iter().any(|c| c.ch >= 26) || children.windows(2).any(|w| w[0].ch >= w[1].ch) {
                    return Err("invalid or unsorted FLX1 children");
                }
            }
        }
        for n in &mut nodes {
            if n.num_children == 0 {
                n.first_child = 0;
            }
            if (n.flags & FLAG_IS_WORD) != 0 && (n.word_id as usize) >= words.len() {
                return Err("invalid FLX1 word_id");
            }
        }
        // Backfill A* heuristics automatically when loading legacy FLX1 bytes with zeroed _pad.
        if !has_heuristics && !nodes.is_empty() {
            populate_subtree_heuristics(&mut nodes, &log_probs);
        }

        Ok(Self {
            backing: LexiconBacking::Owned {
                nodes,
                words,
                log_probs,
            },
            variants,
            misspellings: default_misspellings(),
            emoji_hints: default_emoji_hints(),
            everyday: Vec::new(),
        }
        .with_everyday_words())
    }

    /// Built-in compact fallback English lexicon so unit tests and emergency fallback
    /// always work even without external binary assets.
    pub fn built_in_minimal() -> Self {
        let core: &[(&str, f64)] = &[
            ("the", 20_000_000.0), ("be", 12_000_000.0), ("to", 15_000_000.0),
            ("of", 13_000_000.0), ("and", 14_000_000.0), ("a", 13_500_000.0),
            ("in", 11_000_000.0), ("that", 9_500_000.0), ("have", 8_000_000.0),
            ("I", 16_000_000.0), ("it", 9_000_000.0), ("for", 8_500_000.0),
            ("not", 7_000_000.0), ("on", 7_500_000.0), ("with", 7_200_000.0),
            ("he", 6_500_000.0), ("as", 5_800_000.0), ("you", 12_500_000.0),
            ("do", 6_800_000.0), ("at", 6_000_000.0), ("this", 7_000_000.0),
            ("but", 6_200_000.0), ("his", 4_500_000.0), ("by", 4_200_000.0),
            ("from", 5_200_000.0), ("they", 5_500_000.0), ("we", 6_000_000.0),
            ("say", 3_800_000.0), ("her", 4_200_000.0), ("she", 5_000_000.0),
            ("or", 5_100_000.0), ("an", 4_400_000.0), ("will", 5_400_000.0),
            ("my", 6_400_000.0), ("one", 5_200_000.0), ("all", 5_500_000.0),
            ("would", 4_800_000.0), ("there", 4_900_000.0), ("their", 4_600_000.0),
            ("what", 6_200_000.0), ("so", 6_300_000.0), ("up", 4_800_000.0),
            ("out", 4_600_000.0), ("if", 5_600_000.0), ("about", 5_200_000.0),
            ("who", 4_000_000.0), ("get", 5_400_000.0), ("which", 3_600_000.0),
            ("go", 5_200_000.0), ("me", 6_400_000.0), ("when", 4_800_000.0),
            ("make", 4_200_000.0), ("can", 6_000_000.0), ("like", 6_200_000.0),
            ("time", 4_500_000.0), ("no", 5_500_000.0), ("just", 5_900_000.0),
            ("him", 3_800_000.0), ("know", 5_600_000.0), ("take", 4_000_000.0),
            ("people", 3_800_000.0), ("into", 3_400_000.0), ("year", 3_000_000.0),
            ("your", 6_500_000.0), ("good", 5_200_000.0), ("some", 4_200_000.0),
            ("could", 4_100_000.0), ("them", 4_100_000.0), ("see", 5_000_000.0),
            ("other", 3_500_000.0), ("than", 3_600_000.0), ("then", 4_200_000.0),
            ("now", 4_900_000.0), ("look", 4_000_000.0), ("only", 4_100_000.0),
            ("come", 4_200_000.0), ("its", 3_600_000.0), ("over", 3_600_000.0),
            ("think", 4_900_000.0), ("also", 3_400_000.0), ("back", 4_300_000.0),
            ("after", 3_400_000.0), ("use", 3_500_000.0), ("two", 3_400_000.0),
            ("how", 4_800_000.0), ("our", 3_900_000.0), ("work", 4_100_000.0),
            ("first", 3_500_000.0), ("well", 4_800_000.0), ("way", 4_200_000.0),
            ("even", 3_800_000.0), ("new", 3_700_000.0), ("want", 5_100_000.0),
            ("because", 4_200_000.0), ("any", 3_800_000.0), ("these", 3_200_000.0),
            ("give", 3_500_000.0), ("day", 4_100_000.0), ("most", 3_300_000.0),
            ("us", 3_800_000.0), ("too", 3_900_000.0), ("is", 11_500_000.0),
            ("are", 7_500_000.0), ("was", 7_800_000.0), ("were", 4_800_000.0),
            ("been", 4_500_000.0), ("has", 4_700_000.0), ("had", 4_800_000.0),
            ("did", 4_600_000.0), ("going", 4_500_000.0), ("really", 4_600_000.0),
            ("right", 4_500_000.0), ("still", 3_800_000.0), ("should", 3_900_000.0),
            ("need", 4_500_000.0), ("feel", 3_500_000.0), ("great", 3_800_000.0),
            ("hello", 3_000_000.0), ("thanks", 3_900_000.0), ("please", 3_500_000.0),
            ("sorry", 3_600_000.0), ("love", 4_400_000.0), ("sure", 3_900_000.0),
            ("actually", 3_200_000.0), ("probably", 3_100_000.0), ("definitely", 2_600_000.0),
            ("separate", 1_400_000.0), ("receive", 1_600_000.0), ("period", 1_800_000.0),
            ("double", 1_700_000.0), ("space", 2_200_000.0), ("keyboard", 1_900_000.0),
            ("swipe", 900_000.0), ("delete", 1_400_000.0), ("word", 2_500_000.0),
            ("together", 2_800_000.0), ("forget", 2_200_000.0), ("anything", 3_200_000.0),
            ("something", 4_100_000.0), ("everything", 3_100_000.0), ("without", 2_800_000.0),
            ("maybe", 3_400_000.0), ("cannot", 1_900_000.0), ("wait", 3_400_000.0),
            ("weight", 1_400_000.0), ("bar", 1_700_000.0), ("car", 2_800_000.0),
            ("meet", 2_600_000.0), ("meat", 1_100_000.0), ("here", 4_600_000.0),
            ("hear", 2_600_000.0), ("write", 2_400_000.0), ("week", 2_700_000.0),
            ("weak", 1_100_000.0), ("fast", 2_500_000.0), ("custom", 1_500_000.0),
            ("personal", 2_000_000.0), ("android", 1_700_000.0), ("phone", 2_900_000.0),
            ("tomorrow", 2_900_000.0), ("tonight", 2_600_000.0), ("today", 3_600_000.0),
            ("house", 2_800_000.0), ("home", 3_800_000.0), ("dinner", 2_200_000.0),
            ("lunch", 2_000_000.0), ("coffee", 2_400_000.0), ("fire", 2_100_000.0),
            ("awesome", 2_700_000.0), ("perfect", 2_600_000.0), ("better", 3_500_000.0),
            ("best", 3_400_000.0), ("never", 3_800_000.0), ("always", 3_700_000.0),
            ("ill", 850_000.0), ("shell", 900_000.0), ("hell", 1_800_000.0),
            ("wed", 450_000.0), ("id", 750_000.0), ("for", 8_500_000.0),
            ("course", 2_500_000.0), ("pretty", 3_100_000.0), ("quick", 2_200_000.0),
            ("check", 2_900_000.0), ("send", 2_600_000.0), ("message", 2_400_000.0),
            ("friend", 2_500_000.0), ("friends", 2_600_000.0), ("later", 2_900_000.0),
            ("soon", 2_700_000.0), ("very", 4_300_000.0), ("much", 4_000_000.0),
            ("many", 3_200_000.0), ("more", 4_800_000.0), ("where", 4_100_000.0),
            ("why", 4_000_000.0), ("world", 3_000_000.0), ("super", 2_300_000.0),
            ("cool", 2_900_000.0), ("nice", 3_100_000.0), ("yeah", 4_200_000.0),
            ("yes", 4_100_000.0), ("okay", 3_600_000.0), ("ok", 4_100_000.0),
            ("lol", 3_200_000.0), ("haha", 3_100_000.0), ("hey", 3_800_000.0),
            ("hi", 3_400_000.0), ("bye", 2_400_000.0), ("night", 3_100_000.0),
            ("morning", 3_000_000.0), ("fuck", 2_400_000.0), ("fucking", 2_300_000.0),
            ("shit", 2_500_000.0), ("damn", 2_100_000.0), ("duck", 1_200_000.0),
            ("ducking", 250_000.0),
        ];
        Self::build_from_entries(core.iter().copied())
    }
}

/// Chat shorthand, internet-era words and contractions that the subtitle corpus behind the lexicon
/// lacks or badly underrates, grouped by log-probability in casual messages. The asset compiler adds
/// them to the trie; `Lexicon` also carries them itself, so older asset files gain them too.
const EVERYDAY_WORDS: &[(f32, &str)] = &[
    (-8.2, "u it'll he'd c'mon"),
    (-9.0, "would've yea how's"),
    (
        -9.6,
        "r ur xd pls thx k tho cuz kinda bc ppl should've could've that'll it'd o'clock today's \
         everyone's someone's haha hahaha hehe",
    ),
    (
        -10.3,
        "y plz ofc fb insta yt gif meme memes thru fav gf bf legit perf convo vid vids omfg wth \
         stfu lmfao rofl imho tbf idc ikr rly tryna imma lemme sorta tmrw ttyl abt hahah hahahaha \
         hahahah heh aww awww hmmm meh covid Spotify TikTok Netflix Instagram Snapchat Reddit \
         Airbnb ChatGPT selfie crypto MacBook AirPods email emails that'd who'd must've there'll \
         ma'am nobody's everything's how'd women's men's yesterday's tomorrow's tonight's",
    ),
    (
        -11.2,
        "n sth smth nxt srsly tysm thnx ily ilysm idgaf istg afaik iirc fwiw ffs fml gtfo nm nbd \
         wbu hbu wyd wdym wdyt wya wym gtg bbl bff bestie besties bruh fam sus vibe vibes vibing \
         cringe cringey yeet yolo fomo tfw mfw oof welp yikes woohoo tmr probs defo obvs obv \
         prolly fave faves favs msgs txt txts dms gn gm sry soz cya hiya heya hii hiii heyy heyyy \
         wassup sup wut wot wat coulda woulda shoulda hafta outta lotta hehehe hahahahaha mhm uhm \
         umm ahh ohh ooh oooh eww phew grats appt apt hrs mins secs wk wks yr yrs uni docs intro \
         sesh gifs selfies lowkey highkey ghosted ghosting catfished simp slay delulu rizz \
         situationship vax vaxxed wfh pto ooo eod nsfw btc nft gpu cpu ssd html css json http \
         https www jpg png xoxo totes adulting hangry DoorDash Venmo zoom FaceTime discord twitch \
         might've who've when's why's what're who'll there'd where'd why'd what'd mustn't \
         something's anyone's children's",
    ),
    (
        -12.3,
        "x urs gud gd wud cud shud wld cld shld bcuz bcoz bcz coz cos cus ima finna gon musta \
         mighta betcha dontcha kk okie okey okies okayy nite tonite goodnite morn mornin deets \
         deffo obvi afk glhf gg ggs wp hf gl smol doggo pupper awks adorbs preggers preggo wifey \
         bougie bae boi gurl grl luv lurve hun hunny brekkie arvo cuppa footy tbd tba tbc rsvp \
         btwn roflmao lolz lolol lmaoo lmaooo omggg yesss nooo sooo byee dw tomo needn't shan't \
         mightn't this'll what'll there're why're how're y'know g'day",
    ),
];

/// `(word, log-prob)` of every entry in `EVERYDAY_WORDS`.
pub fn everyday_words() -> impl Iterator<Item = (&'static str, f32)> {
    EVERYDAY_WORDS
        .iter()
        .flat_map(|&(lp, words)| words.split_whitespace().map(move |w| (w, lp)))
}

/// Dual-channel cognitive/phonetic substitution log-probability bonus.
/// Returns `Some(log_prob)` when `(typed, target)` is a well-known English orthographic/phonetic
/// confusion (like `a↔i` in `definately`), even if the keys are far apart on QWERTY.
#[inline]
pub fn cognitive_sub_log_prob(typed_idx: usize, target_idx: usize) -> Option<f32> {
    if typed_idx == target_idx {
        return Some(0.0);
    }
    let a = (b'a' + typed_idx as u8) as char;
    let b = (b'a' + target_idx as u8) as char;
    let (lo, hi) = if a < b { (a, b) } else { (b, a) };
    match (lo, hi) {
        // Common English unstressed vowel / schwa confusions (definately, seperate, independant).
        ('a', 'e') | ('e', 'i') | ('a', 'i') | ('o', 'u') | ('i', 'y') => Some(-2.85),
        ('e', 'o') | ('a', 'o') | ('e', 'y') => Some(-3.45),
        // Phonetic consonant confusions.
        ('c', 's') | ('c', 'k') | ('s', 'z') | ('f', 'v') | ('g', 'j') => Some(-3.10),
        ('d', 't') | ('b', 'p') | ('m', 'n') => Some(-3.40),
        _ => None,
    }
}

/// Normalize unambiguous stripped-apostrophe English contractions (`dont` -> `don't`, `im` -> `I'm`).
/// Used both in runtime misspelling overrides and when compiling n-gram corpora (`count_2w.txt`).
pub fn normalize_unambiguous_contraction(w: &str) -> &str {
    match w.to_ascii_lowercase().as_str() {
        "im" => "I'm",
        "ive" => "I've",
        "dont" => "don't",
        "cant" => "can't",
        "wont" => "won't",
        "didnt" => "didn't",
        "doesnt" => "doesn't",
        "isnt" => "isn't",
        "arent" => "aren't",
        "wasnt" => "wasn't",
        "werent" => "weren't",
        "havent" => "haven't",
        "hasnt" => "hasn't",
        "hadnt" => "hadn't",
        "couldnt" => "couldn't",
        "wouldnt" => "wouldn't",
        "shouldnt" => "shouldn't",
        "thats" => "that's",
        "whats" => "what's",
        "whos" => "who's",
        "wheres" => "where's",
        "heres" => "here's",
        "theres" => "there's",
        "youre" => "you're",
        "youve" => "you've",
        "youd" => "you'd",
        "youll" => "you'll",
        "theyre" => "they're",
        "theyve" => "they've",
        "theyd" => "they'd",
        "theyll" => "they'll",
        "weve" => "we've",
        "hes" => "he's",
        "shes" => "she's",
        "aint" => "ain't",
        "yall" => "y'all",
        "itll" => "it'll",
        "thatll" => "that'll",
        "therell" => "there'll",
        "wholl" => "who'll",
        "itd" => "it'd",
        "thatd" => "that'd",
        "hed" => "he'd",
        "whod" => "who'd",
        "howd" => "how'd",
        "hows" => "how's",
        "whens" => "when's",
        "whys" => "why's",
        "whatre" => "what're",
        "couldve" => "could've",
        "shouldve" => "should've",
        "wouldve" => "would've",
        "mightve" => "might've",
        "mustve" => "must've",
        "whove" => "who've",
        "mustnt" => "mustn't",
        "neednt" => "needn't",
        "oclock" => "o'clock",
        "cmon" => "c'mon",
        _ => w,
    }
}

fn default_misspellings() -> HashMap<String, String> {
    let pairs: &[(&str, &str)] = &[
        // Unambiguous contractions typed without apostrophe:
        ("im", "I'm"),
        ("ive", "I've"),
        ("dont", "don't"),
        ("cant", "can't"),
        ("wont", "won't"),
        ("didnt", "didn't"),
        ("doesnt", "doesn't"),
        ("isnt", "isn't"),
        ("arent", "aren't"),
        ("wasnt", "wasn't"),
        ("werent", "weren't"),
        ("havent", "haven't"),
        ("hasnt", "hasn't"),
        ("hadnt", "hadn't"),
        ("couldnt", "couldn't"),
        ("wouldnt", "wouldn't"),
        ("shouldnt", "shouldn't"),
        ("thats", "that's"),
        ("whats", "what's"),
        ("whos", "who's"),
        ("wheres", "where's"),
        ("heres", "here's"),
        ("theres", "there's"),
        ("youre", "you're"),
        ("youve", "you've"),
        ("youd", "you'd"),
        ("youll", "you'll"),
        ("theyre", "they're"),
        ("theyve", "they've"),
        ("theyd", "they'd"),
        ("theyll", "they'll"),
        ("weve", "we've"),
        ("hes", "he's"),
        ("shes", "she's"),
        ("aint", "ain't"),
        ("yall", "y'all"),
        // Common cognitive misspellings & transpositions:
        ("definately", "definitely"),
        ("definitly", "definitely"),
        ("definatly", "definitely"),
        ("definetly", "definitely"),
        ("seperate", "separate"),
        ("seperately", "separately"),
        ("recieve", "receive"),
        ("recieved", "received"),
        ("beleive", "believe"),
        ("acheive", "achieve"),
        ("wierd", "weird"),
        ("thier", "their"),
        ("occured", "occurred"),
        ("occuring", "occurring"),
        ("occassion", "occasion"),
        ("tommorrow", "tomorrow"),
        ("tommorow", "tomorrow"),
        ("tomorow", "tomorrow"),
        ("untill", "until"),
        ("accomodate", "accommodate"),
        ("arguement", "argument"),
        ("calender", "calendar"),
        ("colleage", "colleague"),
        ("commitee", "committee"),
        ("concious", "conscious"),
        ("embarass", "embarrass"),
        ("existance", "existence"),
        ("goverment", "government"),
        ("grammer", "grammar"),
        ("happend", "happened"),
        ("independant", "independent"),
        ("knowlege", "knowledge"),
        ("maintenence", "maintenance"),
        ("millenium", "millennium"),
        ("neccessary", "necessary"),
        ("necesary", "necessary"),
        ("noticable", "noticeable"),
        ("persistant", "persistent"),
        ("posession", "possession"),
        ("privelege", "privilege"),
        ("publically", "publicly"),
        ("realy", "really"),
        ("recomend", "recommend"),
        ("refered", "referred"),
        ("relavant", "relevant"),
        ("rythm", "rhythm"),
        ("sucessful", "successful"),
        ("suprise", "surprise"),
        ("truely", "truly"),
        ("vacume", "vacuum"),
        ("bussiness", "business"),
        ("busines", "business"),
        ("foward", "forward"),
        ("freind", "friend"),
        ("gaurd", "guard"),
        ("immediatly", "immediately"),
        ("intresting", "interesting"),
        ("langauge", "language"),
        ("libary", "library"),
        ("lisence", "license"),
        ("mispell", "misspell"),
        ("particulary", "particularly"),
        ("peice", "piece"),
        ("posible", "possible"),
        ("probaly", "probably"),
        ("probly", "probably"),
        ("quesion", "question"),
        ("remeber", "remember"),
        ("restaraunt", "restaurant"),
        ("scedule", "schedule"),
        ("sentance", "sentence"),
        ("similiar", "similar"),
        ("speach", "speech"),
        ("strenght", "strength"),
        ("teh", "the"),
        ("hte", "the"),
        ("adn", "and"),
        ("taht", "that"),
        ("waht", "what"),
        ("wiht", "with"),
        ("jsut", "just"),
        ("frmo", "from"),
        ("togehter", "together"),
        ("usally", "usually"),
        ("wether", "whether"),
        ("writting", "writing"),
        ("alot", "a lot"),
        ("atleast", "at least"),
        ("thankyou", "thank you"),
        ("incase", "in case"),
        ("aswell", "as well"),
        ("abit", "a bit"),
        ("infact", "in fact"),
        ("ofcourse", "of course"),
        ("noone", "no one"),
        ("eachother", "each other"),
        ("eventhough", "even though"),
        ("becuase", "because"),
        ("beacuse", "because"),
        ("diffrent", "different"),
        ("enviroment", "environment"),
        ("finaly", "finally"),
        ("foriegn", "foreign"),
        ("greatful", "grateful"),
        ("gurantee", "guarantee"),
        ("harrass", "harass"),
        ("humourous", "humorous"),
        ("ignorence", "ignorance"),
        ("judgement", "judgment"),
        ("liesure", "leisure"),
        ("manuever", "maneuver"),
        ("medival", "medieval"),
        ("miniscule", "minuscule"),
        ("mischevious", "mischievous"),
        ("naturaly", "naturally"),
        ("origional", "original"),
        ("parrallel", "parallel"),
        ("pasttime", "pastime"),
        ("percieve", "perceive"),
        ("playwrite", "playwright"),
        ("preceed", "precede"),
        ("pronounciation", "pronunciation"),
        ("questionaire", "questionnaire"),
        ("rediculous", "ridiculous"),
        ("sargent", "sergeant"),
        ("seige", "siege"),
        ("supercede", "supersede"),
        ("threshhold", "threshold"),
        ("twelth", "twelfth"),
        ("tyrany", "tyranny"),
        ("unfortunatly", "unfortunately"),
        ("vehical", "vehicle"),
        ("visable", "visible"),
        ("wendesday", "Wednesday"),
    ];
    pairs
        .iter()
        .map(|&(k, v)| (k.to_string(), v.to_string()))
        .collect()
}

fn default_emoji_hints() -> HashMap<String, &'static str> {
    let pairs: &[(&str, &'static str)] = &[
        ("fire", "🔥"), ("lit", "🔥"), ("love", "❤️"), ("heart", "❤️"),
        ("laugh", "😂"), ("lol", "😂"), ("lmao", "😂"), ("haha", "😂"),
        ("cry", "😭"), ("crying", "😭"), ("sad", "😢"), ("happy", "😊"),
        ("smile", "😊"), ("cool", "😎"), ("thanks", "🙏"), ("thank", "🙏"),
        ("please", "🙏"), ("yes", "👍"), ("ok", "👌"), ("okay", "👌"),
        ("rocket", "🚀"), ("launch", "🚀"), ("party", "🎉"), ("congrats", "🎉"),
        ("coffee", "☕"), ("pizza", "🍕"), ("beer", "🍺"), ("wine", "🍷"),
        ("dog", "🐶"), ("cat", "🐱"), ("sun", "☀️"), ("rain", "🌧️"),
        ("star", "⭐"), ("check", "✅"), ("done", "✅"), ("warning", "⚠️"),
        ("clap", "👏"), ("think", "🤔"), ("thinking", "🤔"), ("sleep", "😴"),
        ("tired", "😴"), ("eyes", "👀"), ("wave", "👋"), ("hi", "👋"),
        ("hey", "👋"), ("bye", "👋"), ("money", "💰"), ("music", "🎵"),
        ("phone", "📱"), ("time", "⏰"), ("home", "🏠"), ("car", "🚗"),
        ("plane", "✈️"), ("gym", "💪"), ("strong", "💪"), ("goat", "🐐"),
        ("cake", "🎂"), ("birthday", "🎂"), ("gift", "🎁"), ("poop", "💩"),
        ("skull", "💀"), ("dead", "💀"), ("shrug", "🤷"), ("hug", "🤗"),
        ("wink", "😉"), ("kiss", "😘"), ("angry", "😠"), ("mad", "😤"),
        ("sick", "🤒"), ("ghost", "👻"), ("sparkles", "✨"), ("boom", "💥"),
        ("code", "💻"), ("bug", "🐛"), ("fix", "🔧"), ("fast", "⚡"),
        ("lightning", "⚡"), ("target", "🎯"), ("trophy", "🏆"), ("crown", "👑"),
        ("gem", "💎"), ("lock", "🔒"), ("key", "🔑"), ("pin", "📌"),
        ("mail", "📧"), ("book", "📚"), ("idea", "💡"), ("brain", "🧠"),
    ];
    pairs.iter().map(|&(k, v)| (k.to_string(), v)).collect()
}
