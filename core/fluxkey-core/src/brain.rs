//! 4-Tier Private Living Personalization Brain (`FLB1` portable binary format):
//! 1. Ephemeral session recency cache (decays over minutes/hours)
//! 2. Permanent personal lexicon (Swipe Up learned words + exact casing) & anti-correction memory
//! 3. App-scoped usage priors & zero-UI text expansion snippets
//! 4. Persisted biometric per-key 2D Gaussian touch heatmaps

use std::collections::HashMap;

use crate::spatial::{KeyGaussian, SpatialModel};
use crate::types::{fnv1a_lower, AppCategory, Posture};

pub const FLB_MAGIC: &[u8; 4] = b"FLB1";

#[derive(Debug, Clone)]
pub struct LearnedWord {
    pub canonical: String,
    pub count: u32,
    pub pinned: bool,
}

#[derive(Debug, Clone, Default)]
pub struct TypingStats {
    pub total_words: u64,
    pub total_autocorrects: u64,
    pub total_reverts: u64,
    pub total_chars: u64,
    pub total_typing_ms: u64,
    pub last_commit_ms: u64,
}

impl TypingStats {
    pub fn record_commit(&mut self, word_len: usize, was_autocorrected: bool, now_ms: u64) {
        self.total_words = self.total_words.saturating_add(1);
        if was_autocorrected {
            self.total_autocorrects = self.total_autocorrects.saturating_add(1);
        }
        if self.last_commit_ms > 0 && now_ms > self.last_commit_ms {
            let dt = now_ms - self.last_commit_ms;
            if dt <= 4000 {
                // Only count timed words in `total_chars` so 1–3 word burst messages never inflate WPM!
                self.total_chars = self.total_chars.saturating_add(word_len as u64 + 1);
                self.total_typing_ms = self.total_typing_ms.saturating_add(dt);
            }
        }
        self.last_commit_ms = now_ms;
    }

    pub fn record_revert(&mut self) {
        self.total_reverts = self.total_reverts.saturating_add(1);
    }

    pub fn avg_wpm(&self) -> f32 {
        if self.total_typing_ms < 2000 || self.total_chars == 0 {
            return 0.0;
        }
        let minutes = (self.total_typing_ms as f32) / 60_000.0;
        ((self.total_chars as f32) / 5.0) / minutes.max(0.01)
    }
}

/// Private, local-only personalization brain.
#[derive(Debug, Clone)]
pub struct PersonalBrain {
    /// Tier 1: Ephemeral session recency cache (`lower -> (weight, last_seen_ms)`).
    pub session_cache: HashMap<String, (f32, u64)>,

    /// Tier 2A: Permanent learned words (`alpha_lower -> LearnedWord`).
    pub learned_words: HashMap<String, LearnedWord>,

    /// Tier 2B: Personal bigrams `(h(w_{t-1}), h(w_t)) -> count`.
    pub bigrams: HashMap<(u64, u64), u32>,

    /// Tier 2C: Personal trigrams `(h(w_{t-2}), h(w_{t-1}), h(w_t)) -> count`.
    pub trigrams: HashMap<(u64, u64, u64), u32>,

    /// Tier 2D: Anti-correction suppression table.
    /// Keyed by `(raw_lower, rejected_correction_lower, prev_word_hash)` (0 = global).
    pub anti_corrections: HashMap<(String, String, u64), f32>,

    /// Tier 3A: App-scoped unigram counts (`word_hash -> count`).
    pub app_word_counts: [HashMap<u64, u32>; AppCategory::COUNT],

    /// Tier 3B: Zero-UI personal text expansions (`trigger -> expansion`).
    pub snippets: HashMap<String, String>,

    /// Tier 3C: Personal mistype confusion profile `(typed_idx, intended_idx) -> surviving_count`.
    /// Silently learns your exact recurring finger confusions from accepted autocorrects (`FLB4`).
    pub char_confusions: HashMap<(u8, u8), u16>,

    /// Lifetime local typing analytics (WPM, autocorrect save rate, acceptance rate).
    pub stats: TypingStats,

    pub dirty: bool,
}

impl Default for PersonalBrain {
    fn default() -> Self {
        Self {
            session_cache: HashMap::new(),
            learned_words: HashMap::new(),
            bigrams: HashMap::new(),
            trigrams: HashMap::new(),
            anti_corrections: HashMap::new(),
            app_word_counts: Default::default(),
            snippets: HashMap::new(),
            char_confusions: HashMap::new(),
            stats: TypingStats::default(),
            dirty: false,
        }
    }
}

impl PersonalBrain {
    /// Swipe Up: permanently learn a word with exact user casing and pin it so it is never
    /// overridden by autocorrect. Optionally suppresses a rejected autocorrect pair.
    pub fn learn_word(
        &mut self,
        word: &str,
        rejected_correction: Option<&str>,
        prev_word: Option<&str>,
    ) {
        let trimmed = word.trim();
        if trimmed.is_empty() {
            return;
        }
        let key = alpha_key(trimmed);
        if key.is_empty() {
            return;
        }
        let entry = self
            .learned_words
            .entry(key)
            .or_insert_with(|| LearnedWord {
                canonical: trimmed.to_string(),
                count: 0,
                pinned: true,
            });
        entry.canonical = trimmed.to_string();
        entry.count = entry.count.saturating_add(3);
        entry.pinned = true;

        if let Some(rej) = rejected_correction {
            if !rej.eq_ignore_ascii_case(trimmed) {
                self.record_anti_correction(trimmed, rej, prev_word);
            }
        }
        self.dirty = true;
    }

    /// Forget a previously learned word.
    pub fn forget_word(&mut self, word: &str) -> bool {
        let key = alpha_key(word);
        let removed = self.learned_words.remove(&key).is_some();
        if removed {
            self.dirty = true;
        }
        removed
    }

    /// Remove all anti-correction rules matching `(raw, rejected)` (global and contextual).
    pub fn remove_anti_correction(&mut self, raw: &str, rejected: &str) -> bool {
        let rl = raw.to_ascii_lowercase();
        let jl = rejected.to_ascii_lowercase();
        let before = self.anti_corrections.len();
        self.anti_corrections.retain(|(r, j, _), _| !(r == &rl && j == &jl));
        let changed = self.anti_corrections.len() != before;
        if changed {
            self.dirty = true;
        }
        changed
    }

    /// Record negative feedback so the keyboard never repeats a rejected autocorrect.
    pub fn record_anti_correction(
        &mut self,
        raw_literal: &str,
        rejected_correction: &str,
        prev_word: Option<&str>,
    ) {
        let raw_l = raw_literal.to_ascii_lowercase();
        let rej_l = rejected_correction.to_ascii_lowercase();
        if raw_l.is_empty() || rej_l.is_empty() || raw_l == rej_l {
            return;
        }
        // Global penalty.
        let g = self
            .anti_corrections
            .entry((raw_l.clone(), rej_l.clone(), 0))
            .or_insert(0.0);
        *g = (*g + 4.5).min(14.0);

        // Context-specific stronger penalty.
        if let Some(prev) = prev_word {
            let ph = fnv1a_lower(prev);
            let c = self
                .anti_corrections
                .entry((raw_l, rej_l, ph))
                .or_insert(0.0);
            *c = (*c + 6.0).min(18.0);
        }
        self.dirty = true;
    }

    /// Record a committed word into ephemeral cache, personal n-grams, and app-scoped counts.
    pub fn observe_committed(
        &mut self,
        word: &str,
        prev1: Option<&str>,
        prev2: Option<&str>,
        app: AppCategory,
        now_ms: u64,
    ) {
        let trimmed = word.trim();
        if trimmed.is_empty() {
            return;
        }
        let lower = trimmed.to_ascii_lowercase();
        let wh = fnv1a_lower(&lower);

        // Tier 1: Ephemeral session cache.
        let sess = self.session_cache.entry(lower.clone()).or_insert((0.0, now_ms));
        sess.0 = (sess.0 + 1.0).min(12.0);
        sess.1 = now_ms;

        // Tier 2: Increment learned word count if already known; promote repeated non-dictionary words.
        let ak = alpha_key(trimmed);
        if let Some(lw) = self.learned_words.get_mut(&ak) {
            lw.count = lw.count.saturating_add(1);
        }

        // Bigrams & trigrams.
        if let Some(p1) = prev1 {
            let h1 = fnv1a_lower(p1);
            *self.bigrams.entry((h1, wh)).or_insert(0) += 1;
            if let Some(p2) = prev2 {
                let h2 = fnv1a_lower(p2);
                *self.trigrams.entry((h2, h1, wh)).or_insert(0) += 1;
            }
        }

        // Tier 3: App-scoped counts.
        let app_map = &mut self.app_word_counts[app as usize];
        *app_map.entry(wh).or_insert(0) += 1;

        // Soft cap memory footprint of ephemeral cache.
        if self.session_cache.len() > 2048 {
            self.session_cache
                .retain(|_, (_, ts)| now_ms.saturating_sub(*ts) < 3_600_000);
        }
        self.dirty = true;
    }

    /// Compute personal log-probability boost (or anti-correction penalty) for candidate `cand`.
    pub fn score_candidate(
        &self,
        cand: &str,
        raw_literal: &str,
        prev1: Option<&str>,
        prev2: Option<&str>,
        app: AppCategory,
        now_ms: u64,
    ) -> f32 {
        let mut score = 0.0_f32;
        let cand_l = cand.to_ascii_lowercase();
        let raw_l = raw_literal.to_ascii_lowercase();
        let wh = fnv1a_lower(&cand_l);

        // Tier 1: Ephemeral session recency boost (half-life = 30 min).
        if let Some(&(w, ts)) = self.session_cache.get(&cand_l) {
            let age_min = (now_ms.saturating_sub(ts) as f32) / 60_000.0;
            let decay = (-age_min / 30.0).exp();
            score += (1.0 + w).ln() * 0.95 * decay;
        }

        // Tier 2A: Permanent learned word boost.
        let ak = alpha_key(cand);
        let raw_ak = alpha_key(&raw_l);
        if let Some(lw) = self.learned_words.get(&ak) {
            let base = if lw.pinned { 2.8 } else { 1.1 };
            score += base + (1.0 + lw.count as f32).ln() * 0.65;
            if lw.pinned && !raw_ak.is_empty() && ak == raw_ak {
                // Strong protection when user explicitly typed a pinned learned word (incl. apostrophes).
                score += 3.5;
            }
        }

        // Tier 2B/C: Personal bigram & trigram fluency.
        if let Some(p1) = prev1 {
            let h1 = fnv1a_lower(p1);
            if let Some(&cnt) = self.bigrams.get(&(h1, wh)) {
                score += (1.0 + cnt as f32).ln() * 1.15;
            }
            if let Some(p2) = prev2 {
                let h2 = fnv1a_lower(p2);
                if let Some(&cnt) = self.trigrams.get(&(h2, h1, wh)) {
                    score += (1.0 + cnt as f32).ln() * 1.45;
                }
            }
        }

        // Tier 2D: Anti-correction penalty!
        if !raw_l.is_empty() && raw_l != cand_l {
            if let Some(&pen) = self.anti_corrections.get(&(raw_l.clone(), cand_l.clone(), 0)) {
                score -= pen;
            }
            if let Some(p1) = prev1 {
                let h1 = fnv1a_lower(p1);
                if let Some(&pen) = self.anti_corrections.get(&(raw_l, cand_l, h1)) {
                    score -= pen;
                }
            }
        }

        // Tier 3A: App-scoped prior.
        if let Some(&cnt) = self.app_word_counts[app as usize].get(&wh) {
            score += (1.0 + cnt as f32).ln() * 0.45;
        }

        score
    }

    /// Lookup exact learned canonical casing if present.
    pub fn canonical_override(&self, word: &str) -> Option<&str> {
        let ak = alpha_key(word);
        self.learned_words.get(&ak).map(|lw| lw.canonical.as_str())
    }

    /// Check if raw typed trigger matches a personal snippet expansion.
    pub fn expand_snippet(&self, raw: &str) -> Option<&str> {
        self.snippets
            .get(raw)
            .or_else(|| self.snippets.get(&raw.to_ascii_lowercase()))
            .map(|s| s.as_str())
    }

    pub fn set_snippet(&mut self, trigger: &str, expansion: &str) {
        let key = if trigger.chars().all(|c| c.is_ascii_alphabetic()) {
            trigger.to_ascii_lowercase()
        } else {
            trigger.to_string()
        };
        if key.is_empty() {
            return;
        }
        if expansion.is_empty() {
            self.snippets.remove(&key);
        } else {
            self.snippets.insert(key, expansion.to_string());
        }
        self.dirty = true;
    }

    pub fn clear_snippets(&mut self) {
        self.snippets.clear();
        self.dirty = true;
    }

    /// Check whether `(raw_literal -> candidate)` was previously rejected by the user (Swipe Up / Swipe Down).
    pub fn is_anti_corrected(
        &self,
        raw_literal: &str,
        candidate: &str,
        prev_word: Option<&str>,
    ) -> bool {
        if self.anti_corrections.is_empty() {
            return false;
        }
        let raw_l = raw_literal.to_ascii_lowercase();
        let cand_l = candidate.to_ascii_lowercase();
        if self.anti_corrections.contains_key(&(raw_l.clone(), cand_l.clone(), 0)) {
            return true;
        }
        if let Some(p1) = prev_word {
            let h1 = fnv1a_lower(p1);
            if self.anti_corrections.contains_key(&(raw_l, cand_l, h1)) {
                return true;
            }
        }
        false
    }

    /// Learn a user's personal character-substitution tendencies from a surviving accepted autocorrect
    /// (e.g., if user repeatedly types `m` for `n`, FluxKey personalizes its edit penalties).
    /// Explicitly excludes adjacent transpositions (`teh`->`the`, `wrod`->`word`) so timing swaps
    /// never pollute key-substitution probabilities!
    pub fn observe_accepted_correction(&mut self, raw_literal: &str, accepted_word: &str) {
        if raw_literal.is_empty() || accepted_word.is_empty() || accepted_word.contains(' ') {
            return;
        }
        let raw_a = alpha_key(raw_literal);
        let acc_a = alpha_key(accepted_word);
        if raw_a.len() < 3 || raw_a.len() != acc_a.len() || raw_a == acc_a {
            return;
        }
        let rb = raw_a.as_bytes();
        let ab = acc_a.as_bytes();
        let mut diffs: [(u8, u8); 2] = [(0, 0); 2];
        let mut diff_pos: [usize; 2] = [0; 2];
        let mut n_diff = 0usize;
        for i in 0..rb.len() {
            if rb[i] != ab[i] {
                if n_diff >= 2 {
                    return; // Too dissimilar to attribute to clean per-letter confusion.
                }
                let t = rb[i].wrapping_sub(b'a');
                let g = ab[i].wrapping_sub(b'a');
                if t < 26 && g < 26 {
                    diffs[n_diff] = (t, g);
                    diff_pos[n_diff] = i;
                    n_diff += 1;
                }
            }
        }
        // Adjacent transposition (`teh`->`the`, `sned`->`send`, `recieve`->`receive`): skip!
        if n_diff == 2
            && diff_pos[1] == diff_pos[0] + 1
            && diffs[0].0 == diffs[1].1
            && diffs[0].1 == diffs[1].0
        {
            return;
        }
        for &(t, g) in &diffs[..n_diff] {
            let e = self.char_confusions.entry((t, g)).or_insert(0);
            *e = e.saturating_add(1).min(500);
            self.dirty = true;
        }
    }

    /// Personalized substitution log-prob bonus when the user has repeatedly made `(typed -> target)`.
    #[inline]
    pub fn personal_sub_log_prob(&self, typed_idx: usize, target_idx: usize) -> Option<f32> {
        if typed_idx == target_idx || self.char_confusions.is_empty() {
            return None;
        }
        let cnt = *self.char_confusions.get(&(typed_idx as u8, target_idx as u8))?;
        if cnt < 3 {
            return None;
        }
        // Smoothly relaxes from -3.15 (at 3 obs) up to -1.70 (frequent personal habit).
        Some((-3.45 + (cnt as f32).ln() * 0.42).clamp(-3.15, -1.70))
    }

    /// Serialize entire personal brain + relative biometric spatial heatmaps + lifetime stats + personal confusions (`FLB4`).
    pub fn serialize(&self, spatial: &SpatialModel) -> Vec<u8> {
        let mut out = Vec::with_capacity(4096);
        out.extend_from_slice(b"FLB4");

        // 1. Spatial Gaussians stored as offsets relative to physical key center so switching
        //    between 4-row and 3-row layouts preserves thumb bias cleanly!
        for p in 0..Posture::COUNT {
            for k in 0..26 {
                let g = spatial.gaussians[p][k];
                let base = spatial.layout[k];
                let off_x = g.mean_x - base.x;
                let off_y = g.mean_y - base.y;
                out.extend_from_slice(&off_x.to_le_bytes());
                out.extend_from_slice(&off_y.to_le_bytes());
                out.extend_from_slice(&g.var_x.to_le_bytes());
                out.extend_from_slice(&g.var_y.to_le_bytes());
                out.extend_from_slice(&g.cov_xy.to_le_bytes());
                out.extend_from_slice(&g.samples.to_le_bytes());
            }
        }

        // 2. Learned words.
        out.extend_from_slice(&(self.learned_words.len() as u32).to_le_bytes());
        for (k, lw) in &self.learned_words {
            write_str(&mut out, k);
            write_str(&mut out, &lw.canonical);
            out.extend_from_slice(&lw.count.to_le_bytes());
            out.push(if lw.pinned { 1 } else { 0 });
        }

        // 3. Top-25k Bigrams sorted by frequency.
        let mut bi_vec: Vec<((u64, u64), u32)> = self.bigrams.iter().map(|(&k, &v)| (k, v)).collect();
        bi_vec.sort_by(|a, b| b.1.cmp(&a.1));
        bi_vec.truncate(25_000);
        out.extend_from_slice(&(bi_vec.len() as u32).to_le_bytes());
        for ((h1, h2), cnt) in bi_vec {
            out.extend_from_slice(&h1.to_le_bytes());
            out.extend_from_slice(&h2.to_le_bytes());
            out.extend_from_slice(&cnt.to_le_bytes());
        }

        // 4. Top-25k Trigrams sorted by frequency.
        let mut tri_vec: Vec<((u64, u64, u64), u32)> =
            self.trigrams.iter().map(|(&k, &v)| (k, v)).collect();
        tri_vec.sort_by(|a, b| b.1.cmp(&a.1));
        tri_vec.truncate(25_000);
        out.extend_from_slice(&(tri_vec.len() as u32).to_le_bytes());
        for ((h1, h2, h3), cnt) in tri_vec {
            out.extend_from_slice(&h1.to_le_bytes());
            out.extend_from_slice(&h2.to_le_bytes());
            out.extend_from_slice(&h3.to_le_bytes());
            out.extend_from_slice(&cnt.to_le_bytes());
        }

        // 5. Anti-corrections.
        out.extend_from_slice(&(self.anti_corrections.len() as u32).to_le_bytes());
        for ((raw, rej, ph), &pen) in &self.anti_corrections {
            write_str(&mut out, raw);
            write_str(&mut out, rej);
            out.extend_from_slice(&ph.to_le_bytes());
            out.extend_from_slice(&pen.to_le_bytes());
        }

        // 6. Top-10k App-scoped unigrams per category.
        for cat in 0..AppCategory::COUNT {
            let mut app_vec: Vec<(u64, u32)> = self.app_word_counts[cat]
                .iter()
                .map(|(&k, &v)| (k, v))
                .collect();
            app_vec.sort_by(|a, b| b.1.cmp(&a.1));
            app_vec.truncate(10_000);
            out.extend_from_slice(&(app_vec.len() as u32).to_le_bytes());
            for (wh, cnt) in app_vec {
                out.extend_from_slice(&wh.to_le_bytes());
                out.extend_from_slice(&cnt.to_le_bytes());
            }
        }

        // 7. Snippets.
        out.extend_from_slice(&(self.snippets.len() as u32).to_le_bytes());
        for (trig, exp) in &self.snippets {
            write_str(&mut out, trig);
            write_str(&mut out, exp);
        }

        // 8. Lifetime typing stats (FLB3+).
        out.extend_from_slice(&self.stats.total_words.to_le_bytes());
        out.extend_from_slice(&self.stats.total_autocorrects.to_le_bytes());
        out.extend_from_slice(&self.stats.total_reverts.to_le_bytes());
        out.extend_from_slice(&self.stats.total_chars.to_le_bytes());
        out.extend_from_slice(&self.stats.total_typing_ms.to_le_bytes());

        // 9. Personal mistype confusion matrix (FLB4, top 256 pairs).
        let mut conf_vec: Vec<((u8, u8), u16)> =
            self.char_confusions.iter().map(|(&k, &v)| (k, v)).collect();
        conf_vec.sort_by(|a, b| b.1.cmp(&a.1));
        conf_vec.truncate(256);
        out.extend_from_slice(&(conf_vec.len() as u16).to_le_bytes());
        for ((t, g), cnt) in conf_vec {
            out.push(t);
            out.push(g);
            out.extend_from_slice(&cnt.to_le_bytes());
        }

        out
    }

    /// Restore brain + biometric spatial heatmaps from `FLB1`, `FLB2`, `FLB3`, or `FLB4` bytes.
    pub fn deserialize(&mut self, data: &[u8], spatial: &mut SpatialModel) -> Result<(), &'static str> {
        if data.len() < 4
            || (&data[0..4] != FLB_MAGIC
                && &data[0..4] != b"FLB2"
                && &data[0..4] != b"FLB3"
                && &data[0..4] != b"FLB4")
        {
            return Err("invalid FLB header");
        }
        let is_relative = &data[0..4] == b"FLB2" || &data[0..4] == b"FLB3" || &data[0..4] == b"FLB4";
        let has_stats = &data[0..4] == b"FLB3" || &data[0..4] == b"FLB4";
        let has_confusions = &data[0..4] == b"FLB4";
        let mut pos = 4usize;

        // 1. Spatial Gaussians (clamp variance against canonical QWERTY geometry so loading while
        //    in transient split-tablet mode never crushes portrait/landscape variances!).
        let canonical_layout = crate::spatial::default_qwerty_layout();
        for p in 0..Posture::COUNT {
            for k in 0..26 {
                let raw_x = read_f32(data, &mut pos)?;
                let raw_y = read_f32(data, &mut pos)?;
                let var_x = read_f32(data, &mut pos)?;
                let var_y = read_f32(data, &mut pos)?;
                let cov_xy = read_f32(data, &mut pos)?;
                let samples = read_u32(data, &mut pos)?;
                if samples > 0
                    && raw_x.is_finite()
                    && raw_y.is_finite()
                    && var_x.is_finite()
                    && var_y.is_finite()
                    && cov_xy.is_finite()
                {
                    let base = spatial.layout[k];
                    let ref_geom = canonical_layout[k];
                    let mx = if is_relative { base.x + raw_x } else { raw_x }
                        .clamp(base.x - base.w * 0.42, base.x + base.w * 0.42);
                    let my = if is_relative { base.y + raw_y } else { raw_y }
                        .clamp(base.y - base.h * 0.38, base.y + base.h * 0.38);
                    let vx = var_x.clamp((ref_geom.w * 0.28).powi(2), (ref_geom.w * 0.72).powi(2));
                    let vy = var_y.clamp((ref_geom.h * 0.30).powi(2), (ref_geom.h * 0.75).powi(2));
                    let max_cov = 0.55 * (vx * vy).sqrt();
                    spatial.gaussians[p][k] = KeyGaussian {
                        mean_x: mx,
                        mean_y: my,
                        var_x: vx,
                        var_y: vy,
                        cov_xy: cov_xy.clamp(-max_cov, max_cov),
                        samples,
                    };
                } else {
                    spatial.reset_gaussian(p, k);
                }
            }
        }
        spatial.reset_drifts();

        // 2. Learned words.
        self.learned_words.clear();
        let n_learned = read_u32(data, &mut pos)? as usize;
        for _ in 0..n_learned {
            let k = read_str(data, &mut pos)?;
            let canonical = read_str(data, &mut pos)?;
            let count = read_u32(data, &mut pos)?;
            if pos >= data.len() {
                return Err("truncated FLB1 pinned");
            }
            let pinned = data[pos] != 0;
            pos += 1;
            self.learned_words.insert(
                k,
                LearnedWord {
                    canonical,
                    count,
                    pinned,
                },
            );
        }

        // 3. Bigrams.
        self.bigrams.clear();
        let n_bi = read_u32(data, &mut pos)? as usize;
        for _ in 0..n_bi {
            let h1 = read_u64(data, &mut pos)?;
            let h2 = read_u64(data, &mut pos)?;
            let cnt = read_u32(data, &mut pos)?;
            self.bigrams.insert((h1, h2), cnt);
        }

        // 4. Trigrams.
        self.trigrams.clear();
        let n_tri = read_u32(data, &mut pos)? as usize;
        for _ in 0..n_tri {
            let h1 = read_u64(data, &mut pos)?;
            let h2 = read_u64(data, &mut pos)?;
            let h3 = read_u64(data, &mut pos)?;
            let cnt = read_u32(data, &mut pos)?;
            self.trigrams.insert((h1, h2, h3), cnt);
        }

        // 5. Anti-corrections.
        self.anti_corrections.clear();
        let n_anti = read_u32(data, &mut pos)? as usize;
        for _ in 0..n_anti {
            let raw = read_str(data, &mut pos)?;
            let rej = read_str(data, &mut pos)?;
            let ph = read_u64(data, &mut pos)?;
            let pen = read_f32(data, &mut pos)?;
            self.anti_corrections.insert((raw, rej, ph), pen);
        }

        // 6. App-scoped unigrams.
        for cat in 0..AppCategory::COUNT {
            self.app_word_counts[cat].clear();
            let n = read_u32(data, &mut pos)? as usize;
            for _ in 0..n {
                let wh = read_u64(data, &mut pos)?;
                let cnt = read_u32(data, &mut pos)?;
                self.app_word_counts[cat].insert(wh, cnt);
            }
        }

        // 7. Snippets.
        self.snippets.clear();
        let n_snip = read_u32(data, &mut pos)? as usize;
        for _ in 0..n_snip {
            let trig = read_str(data, &mut pos)?;
            let exp = read_str(data, &mut pos)?;
            self.snippets.insert(trig, exp);
        }

        // 8. Lifetime typing stats (FLB3). Reset when loading older FLB1/FLB2 over a live engine.
        if has_stats && pos + 40 <= data.len() {
            self.stats.total_words = read_u64(data, &mut pos)?;
            self.stats.total_autocorrects = read_u64(data, &mut pos)?;
            self.stats.total_reverts = read_u64(data, &mut pos)?;
            self.stats.total_chars = read_u64(data, &mut pos)?;
            self.stats.total_typing_ms = read_u64(data, &mut pos)?;
            self.stats.last_commit_ms = 0;
        } else {
            self.stats = TypingStats::default();
        }

        // 9. Personal mistype confusion profile (FLB4).
        self.char_confusions.clear();
        if has_confusions && pos + 2 <= data.len() {
            let n_conf = u16::from_le_bytes(data[pos..pos + 2].try_into().unwrap()) as usize;
            pos += 2;
            for _ in 0..n_conf {
                if pos + 4 > data.len() {
                    break;
                }
                let t = data[pos];
                let g = data[pos + 1];
                let cnt = u16::from_le_bytes(data[pos + 2..pos + 4].try_into().unwrap());
                pos += 4;
                if t < 26 && g < 26 && t != g && cnt > 0 {
                    self.char_confusions.insert((t, g), cnt);
                }
            }
        }

        self.dirty = false;
        Ok(())
    }
}

#[inline]
pub fn alpha_key(s: &str) -> String {
    s.chars()
        .filter(|c| c.is_ascii_alphabetic())
        .map(|c| c.to_ascii_lowercase())
        .collect()
}

fn write_str(out: &mut Vec<u8>, s: &str) {
    let b = s.as_bytes();
    out.extend_from_slice(&(b.len() as u16).to_le_bytes());
    out.extend_from_slice(b);
}

fn read_str(data: &[u8], pos: &mut usize) -> Result<String, &'static str> {
    if *pos + 2 > data.len() {
        return Err("truncated FLB1 str len");
    }
    let len = u16::from_le_bytes(data[*pos..*pos + 2].try_into().unwrap()) as usize;
    *pos += 2;
    if *pos + len > data.len() {
        return Err("truncated FLB1 str");
    }
    let s = std::str::from_utf8(&data[*pos..*pos + len])
        .map_err(|_| "invalid utf8 in FLB1")?
        .to_string();
    *pos += len;
    Ok(s)
}

fn read_u32(data: &[u8], pos: &mut usize) -> Result<u32, &'static str> {
    if *pos + 4 > data.len() {
        return Err("truncated FLB1 u32");
    }
    let v = u32::from_le_bytes(data[*pos..*pos + 4].try_into().unwrap());
    *pos += 4;
    Ok(v)
}

fn read_u64(data: &[u8], pos: &mut usize) -> Result<u64, &'static str> {
    if *pos + 8 > data.len() {
        return Err("truncated FLB1 u64");
    }
    let v = u64::from_le_bytes(data[*pos..*pos + 8].try_into().unwrap());
    *pos += 8;
    Ok(v)
}

fn read_f32(data: &[u8], pos: &mut usize) -> Result<f32, &'static str> {
    if *pos + 4 > data.len() {
        return Err("truncated FLB1 f32");
    }
    let v = f32::from_le_bytes(data[*pos..*pos + 4].try_into().unwrap());
    *pos += 4;
    Ok(v)
}
