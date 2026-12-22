//! 4-Tier Private Living Personalization Brain (`FLB6` portable binary format):
//! 1. Ephemeral session recency cache (decays over minutes/hours)
//! 2. Permanent personal lexicon (Swipe Up learned words + exact casing) & anti-correction memory
//! 3. App-scoped usage priors & zero-UI text expansion snippets
//! 4. Persisted biometric per-key 2D Gaussian touch heatmaps

use std::collections::HashMap;

use crate::spatial::{KeyGaussian, SpatialModel};
use crate::types::{fnv1a_lower, AppCategory, Posture};

/// Current on-disk format: the `FLB4` payload followed by a CRC-32 of everything before it.
/// `FLB5` has the same layout but stores key spreads on an older scale. `FLB1`..`FLB4` files (no
/// checksum) still load too.
pub const FLB_MAGIC: &[u8; 4] = b"FLB6";

/// Counters are incremented with plain `+= 1`, so values read from disk stay far below `u32::MAX`.
const MAX_STORED_COUNT: u32 = 1 << 30;
/// Highest penalty `record_anti_correction` can build up.
const MAX_ANTI_PENALTY: f32 = 18.0;

/// How firmly we believe that this user types like everybody else, in uses of a word. Below about
/// this many uses (or expected uses that did not happen) the base model stays in charge.
const USAGE_PRIOR: f32 = 1.0;
/// A use in a different kind of app says half as much about this one.
const OTHER_APP_WEIGHT: f32 = 0.5;
/// A use counts this much extra while it is recent, fading with `RECENCY_MINUTES`.
const RECENT_USE_WEIGHT: f32 = 1.0;
const RECENCY_MINUTES: f32 = 30.0;

/// Bonus for typing a taught word (Swipe Up) literally. Nothing is added when the keys only come
/// close: a taught `Jon` must not swallow every sloppy `in` or `son`.
const TAUGHT_LITERAL_BONUS: f32 = 7.2;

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

/// The part of the personal usage model that is the same for every candidate at one text position.
#[derive(Debug, Clone, Copy)]
pub struct UsageContext {
    app: usize,
    now_ms: u64,
    /// Weighted number of words this user has typed.
    total: f32,
    /// `(hash, uses)` of the previous word.
    prev1: Option<(u64, f32)>,
    /// `(hash, uses followed by prev1)` of the word before it.
    prev2: Option<(u64, f32)>,
}

/// Private, local-only personalization brain.
#[derive(Debug, Clone)]
pub struct PersonalBrain {
    /// Tier 1: Ephemeral session recency cache (`lower -> (uses faded until last_seen, last_seen_ms)`).
    pub session_cache: HashMap<String, (f32, u64)>,
    /// All of `session_cache` faded in the same way.
    session_total: (f32, u64),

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
    /// Sums of `app_word_counts`. Not stored: rebuilt from the rows that survived truncation, so that
    /// counts and totals always describe the same words.
    app_totals: [u64; AppCategory::COUNT],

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
            session_total: (0.0, 0),
            learned_words: HashMap::new(),
            bigrams: HashMap::new(),
            trigrams: HashMap::new(),
            anti_corrections: HashMap::new(),
            app_word_counts: Default::default(),
            app_totals: [0; AppCategory::COUNT],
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
        let sess = self.session_cache.entry(lower).or_insert((0.0, now_ms));
        *sess = (faded(*sess, now_ms) + 1.0, now_ms);
        self.session_total = (faded(self.session_total, now_ms) + 1.0, now_ms);

        // Tier 2: Increment learned word count if already known.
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
        self.app_totals[app as usize] += 1;

        // Soft cap memory footprint of ephemeral cache.
        if self.session_cache.len() > 2048 {
            self.session_cache
                .retain(|_, (_, ts)| now_ms.saturating_sub(*ts) < 3_600_000);
        }
        self.dirty = true;
    }

    pub fn usage_context(
        &self,
        prev1: Option<&str>,
        prev2: Option<&str>,
        app: AppCategory,
        now_ms: u64,
    ) -> UsageContext {
        let app = app as usize;
        let mut total = RECENT_USE_WEIGHT * faded(self.session_total, now_ms);
        for (i, &t) in self.app_totals.iter().enumerate() {
            total += app_weight(i, app) * t as f32;
        }
        let h1 = prev1.map(fnv1a_lower);
        let h2 = prev2.map(fnv1a_lower);
        UsageContext {
            app,
            now_ms,
            total,
            prev1: h1.map(|h1| {
                let uses: u32 = self.app_word_counts.iter().filter_map(|m| m.get(&h1)).sum();
                (h1, uses as f32)
            }),
            prev2: h1.zip(h2).map(|(h1, h2)| {
                (h2, self.bigrams.get(&(h2, h1)).copied().unwrap_or(0) as f32)
            }),
        }
    }

    /// `ln(P_user(word) / P_base(word))`: how much more or less likely this user is to type `word` here
    /// than the base model believes. `base_lp` is the base unigram log-probability, `context_bonus`
    /// what the base model adds to it for the preceding words.
    ///
    /// A word somebody types a lot only because everybody does scores about 0; adding a bonus for the
    /// raw count instead would count the base prior twice and let common words beat the right ones.
    /// The first step compares overall uses, the next two what follows the previous one and two words,
    /// each taking the previous step's prediction as its base.
    pub fn usage_log_ratio(
        &self,
        ctx: &UsageContext,
        word: &str,
        base_lp: f32,
        context_bonus: f32,
    ) -> f32 {
        let wh = fnv1a_lower(word);
        let mut uses = 0.0;
        for (i, counts) in self.app_word_counts.iter().enumerate() {
            if let Some(&c) = counts.get(&wh) {
                uses += app_weight(i, ctx.app) * c as f32;
            }
        }
        if let Some(&recent) = self.session_cache.get(&word.to_ascii_lowercase()) {
            uses += RECENT_USE_WEIGHT * faded(recent, ctx.now_ms);
        }
        let mut ratio = rate_log_ratio(uses, ctx.total * base_lp.exp());

        if let Some((h1, prev1_uses)) = ctx.prev1 {
            let expected_share = |ratio: f32| (base_lp + context_bonus + ratio).exp().min(1.0);
            // The n-gram tables lose their rarest rows when saved, the unigram counts hardly any, so
            // `max` keeps "followed by" from exceeding "seen at all".
            let pair = self.bigrams.get(&(h1, wh)).copied().unwrap_or(0) as f32;
            ratio += rate_log_ratio(pair, prev1_uses.max(pair) * expected_share(ratio));
            if let Some((h2, prev_pair_uses)) = ctx.prev2 {
                let triple = self.trigrams.get(&(h2, h1, wh)).copied().unwrap_or(0) as f32;
                ratio += rate_log_ratio(triple, prev_pair_uses.max(triple) * expected_share(ratio));
            }
        }
        ratio
    }

    /// What the user told the keyboard outright: protection for words taught with Swipe Up, minus a
    /// penalty for corrections they have rejected before.
    pub fn explicit_score(&self, cand: &str, raw_literal: &str, prev1: Option<&str>) -> f32 {
        let mut score = 0.0_f32;
        if !self.learned_words.is_empty() {
            let ak = alpha_key(cand);
            if ak == alpha_key(raw_literal) && self.learned_words.get(&ak).is_some_and(|lw| lw.pinned) {
                score += TAUGHT_LITERAL_BONUS;
            }
        }
        if !self.anti_corrections.is_empty() && !raw_literal.is_empty() {
            let raw_l = raw_literal.to_ascii_lowercase();
            let cand_l = cand.to_ascii_lowercase();
            if raw_l != cand_l {
                let mut key = (raw_l, cand_l, 0);
                score -= self.anti_corrections.get(&key).copied().unwrap_or(0.0);
                if let Some(p1) = prev1 {
                    key.2 = fnv1a_lower(p1);
                    score -= self.anti_corrections.get(&key).copied().unwrap_or(0.0);
                }
            }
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

    /// Serialize entire personal brain + relative biometric spatial heatmaps + lifetime stats + personal confusions (`FLB6`).
    pub fn serialize(&self, spatial: &SpatialModel) -> Vec<u8> {
        let mut out = Vec::with_capacity(4096);
        out.extend_from_slice(FLB_MAGIC);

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
        // String lengths are stored as u16. An oversize entry is left out, because writing it with a
        // wrapped length would make the whole file unreadable.
        let learned: Vec<(&String, &LearnedWord)> = self
            .learned_words
            .iter()
            .filter(|(k, lw)| fits_u16(k) && fits_u16(&lw.canonical))
            .collect();
        out.extend_from_slice(&(learned.len() as u32).to_le_bytes());
        for (k, lw) in learned {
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
        let anti: Vec<(&(String, String, u64), &f32)> = self
            .anti_corrections
            .iter()
            .filter(|((raw, rej, _), _)| fits_u16(raw) && fits_u16(rej))
            .collect();
        out.extend_from_slice(&(anti.len() as u32).to_le_bytes());
        for ((raw, rej, ph), pen) in anti {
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
        let snippets: Vec<(&String, &String)> = self
            .snippets
            .iter()
            .filter(|(trig, exp)| fits_u16(trig) && fits_u16(exp))
            .collect();
        out.extend_from_slice(&(snippets.len() as u32).to_le_bytes());
        for (trig, exp) in snippets {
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

        let crc = crc32(&out);
        out.extend_from_slice(&crc.to_le_bytes());
        out
    }

    /// Restore brain + biometric spatial heatmaps from `FLB1`..`FLB6` bytes.
    /// All-or-nothing: on `Err` neither `self` nor `spatial` has been touched.
    pub fn deserialize(&mut self, data: &[u8], spatial: &mut SpatialModel) -> Result<(), &'static str> {
        let snapshot = BrainSnapshot::parse(data)?;
        self.install(snapshot, spatial);
        Ok(())
    }

    /// Replace everything persisted with `snapshot`. The session cache is not part of the file and stays.
    pub fn install(&mut self, snapshot: BrainSnapshot, spatial: &mut SpatialModel) {
        // Clamp variance against canonical QWERTY geometry so loading while in transient
        // split-tablet mode never crushes portrait/landscape variances!
        let canonical_layout = crate::spatial::default_qwerty_layout();
        for p in 0..Posture::COUNT {
            for k in 0..26 {
                let Some(g) = snapshot.gaussians[p][k] else {
                    spatial.reset_gaussian(p, k);
                    continue;
                };
                let base = spatial.layout[k];
                let ref_geom = canonical_layout[k];
                let (mx, my) = if snapshot.version >= 2 {
                    (base.x + g.mean_x, base.y + g.mean_y)
                } else {
                    (g.mean_x, g.mean_y)
                };
                // Before `FLB6` the spread was a blend of measured scatter and a prior about 1.6 times
                // too wide, so it is relearned; the means are fine.
                let (var_x, var_y, cov_xy) = if snapshot.version >= 6 {
                    (g.var_x, g.var_y, g.cov_xy)
                } else {
                    spatial.reset_gaussian(p, k);
                    let fresh = spatial.gaussians[p][k];
                    (fresh.var_x, fresh.var_y, fresh.cov_xy)
                };
                let ((min_vx, max_vx), (min_vy, max_vy)) = KeyGaussian::variance_limits(ref_geom);
                let vx = var_x.clamp(min_vx, max_vx);
                let vy = var_y.clamp(min_vy, max_vy);
                let max_cov = 0.55 * (vx * vy).sqrt();
                // `max().min()` instead of `clamp()`: the live layout is caller-supplied, and `clamp`
                // panics on an inverted range.
                spatial.gaussians[p][k] = KeyGaussian {
                    mean_x: mx.max(base.x - base.w * 0.42).min(base.x + base.w * 0.42),
                    mean_y: my.max(base.y - base.h * 0.38).min(base.y + base.h * 0.38),
                    var_x: vx,
                    var_y: vy,
                    cov_xy: cov_xy.clamp(-max_cov, max_cov),
                    samples: g.samples,
                };
            }
        }
        spatial.reset_drifts();

        let session_cache = std::mem::take(&mut self.session_cache);
        *self = PersonalBrain {
            session_cache,
            session_total: self.session_total,
            ..snapshot.brain
        };
    }
}

/// Posterior mean of a word's usage rate relative to the base model, as a logarithm: a Gamma-Poisson
/// model with mean 1 and `USAGE_PRIOR` as its weight. Zero evidence gives exactly 0, and never having
/// used a word that was hardly expected yet costs nothing.
#[inline]
fn rate_log_ratio(uses: f32, expected: f32) -> f32 {
    ((uses + USAGE_PRIOR) / (expected + USAGE_PRIOR)).ln()
}

#[inline]
fn app_weight(app: usize, current: usize) -> f32 {
    if app == current {
        1.0
    } else {
        OTHER_APP_WEIGHT
    }
}

fn faded((weight, at_ms): (f32, u64), now_ms: u64) -> f32 {
    let age_min = now_ms.saturating_sub(at_ms) as f32 / 60_000.0;
    weight * (-age_min / RECENCY_MINUTES).exp()
}

/// A completely parsed and validated brain file that has not been applied to a live engine yet.
/// Parsing needs no engine state, so it can run without holding the engine lock.
#[derive(Debug, Clone)]
pub struct BrainSnapshot {
    brain: PersonalBrain,
    /// Means as stored; `None` for uncalibrated keys.
    gaussians: [[Option<KeyGaussian>; 26]; Posture::COUNT],
    /// `FLB2`+ store means relative to the key centre, `FLB1` stored absolute coordinates.
    /// `FLB6` stores the measured spread of the taps, older files something wider.
    version: u8,
}

impl BrainSnapshot {
    pub fn parse(data: &[u8]) -> Result<Self, &'static str> {
        let version = match data.get(..4) {
            Some(b"FLB1") => 1u8,
            Some(b"FLB2") => 2,
            Some(b"FLB3") => 3,
            Some(b"FLB4") => 4,
            Some(b"FLB5") => 5,
            Some(b"FLB6") => 6,
            _ => return Err("invalid FLB header"),
        };
        let body_end = if version >= 5 {
            let end = data.len() - 4;
            let stored = u32::from_le_bytes(data[end..].try_into().unwrap());
            if end < 4 || crc32(&data[..end]) != stored {
                return Err("FLB checksum mismatch");
            }
            end
        } else {
            data.len()
        };
        let mut r = Reader {
            data: &data[4..body_end],
        };
        let mut brain = PersonalBrain::default();

        // 1. Spatial Gaussians.
        let mut gaussians = [[None; 26]; Posture::COUNT];
        for slot in gaussians.iter_mut().flatten() {
            let g = KeyGaussian {
                mean_x: r.f32()?,
                mean_y: r.f32()?,
                var_x: r.f32()?,
                var_y: r.f32()?,
                cov_xy: r.f32()?,
                samples: r.u32()?,
            };
            // Older builds could learn a NaN from a bad touch event, so one non-finite key falls back
            // to its default instead of rejecting an otherwise good file.
            if g.samples > 0
                && [g.mean_x, g.mean_y, g.var_x, g.var_y, g.cov_xy]
                    .iter()
                    .all(|v| v.is_finite())
            {
                *slot = Some(g);
            }
        }

        // 2. Learned words.
        for _ in 0..r.count(9)? {
            let _stored_key = r.str()?;
            let canonical = r.str()?;
            let count = r.u32()?.min(MAX_STORED_COUNT);
            let pinned = r.u8()? != 0;
            // The key is derived data: recompute it so lookups work whatever the file says.
            let key = alpha_key(&canonical);
            if !key.is_empty() {
                brain.learned_words.insert(
                    key,
                    LearnedWord {
                        canonical,
                        count,
                        pinned,
                    },
                );
            }
        }

        // 3. Bigrams.
        for _ in 0..r.count(20)? {
            let key = (r.u64()?, r.u64()?);
            brain.bigrams.insert(key, r.u32()?.min(MAX_STORED_COUNT));
        }

        // 4. Trigrams.
        for _ in 0..r.count(28)? {
            let key = (r.u64()?, r.u64()?, r.u64()?);
            brain.trigrams.insert(key, r.u32()?.min(MAX_STORED_COUNT));
        }

        // 5. Anti-corrections.
        for _ in 0..r.count(16)? {
            let key = (r.str()?, r.str()?, r.u64()?);
            let pen = r.f32()?;
            if !pen.is_finite() {
                return Err("non-finite FLB penalty");
            }
            brain
                .anti_corrections
                .insert(key, pen.clamp(0.0, MAX_ANTI_PENALTY));
        }

        // 6. App-scoped unigrams.
        for app_map in &mut brain.app_word_counts {
            for _ in 0..r.count(12)? {
                let wh = r.u64()?;
                app_map.insert(wh, r.u32()?.min(MAX_STORED_COUNT));
            }
        }
        for (total, app_map) in brain.app_totals.iter_mut().zip(&brain.app_word_counts) {
            *total = app_map.values().map(|&c| c as u64).sum();
        }

        // 7. Snippets.
        for _ in 0..r.count(4)? {
            let trig = r.str()?;
            brain.snippets.insert(trig, r.str()?);
        }

        // 8. Lifetime typing stats (FLB3+). Older files leave them at zero.
        if version >= 3 {
            brain.stats = TypingStats {
                total_words: r.u64()?,
                total_autocorrects: r.u64()?,
                total_reverts: r.u64()?,
                total_chars: r.u64()?,
                total_typing_ms: r.u64()?,
                last_commit_ms: 0,
            };
        }

        // 9. Personal mistype confusion profile (FLB4+).
        if version >= 4 {
            for _ in 0..r.u16()? {
                let (t, g) = (r.u8()?, r.u8()?);
                let cnt = r.u16()?;
                if t < 26 && g < 26 && t != g && cnt > 0 {
                    brain.char_confusions.insert((t, g), cnt);
                }
            }
        }

        // Left-over bytes mean a corrupt count, or a damaged version digit (`FLB5` and `FLB1` differ
        // by a single bit) that would silently skip the checksum.
        if !r.data.is_empty() {
            return Err("trailing bytes in FLB file");
        }
        Ok(Self {
            brain,
            gaussians,
            version,
        })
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

fn fits_u16(s: &str) -> bool {
    s.len() <= u16::MAX as usize
}

/// Consuming little-endian reader; every read is bounds-checked against the remaining bytes.
struct Reader<'a> {
    data: &'a [u8],
}

impl<'a> Reader<'a> {
    fn take(&mut self, n: usize) -> Result<&'a [u8], &'static str> {
        if n > self.data.len() {
            return Err("truncated FLB file");
        }
        let (head, rest) = self.data.split_at(n);
        self.data = rest;
        Ok(head)
    }

    fn u8(&mut self) -> Result<u8, &'static str> {
        Ok(self.take(1)?[0])
    }

    fn u16(&mut self) -> Result<u16, &'static str> {
        Ok(u16::from_le_bytes(self.take(2)?.try_into().unwrap()))
    }

    fn u32(&mut self) -> Result<u32, &'static str> {
        Ok(u32::from_le_bytes(self.take(4)?.try_into().unwrap()))
    }

    fn u64(&mut self) -> Result<u64, &'static str> {
        Ok(u64::from_le_bytes(self.take(8)?.try_into().unwrap()))
    }

    fn f32(&mut self) -> Result<f32, &'static str> {
        Ok(f32::from_bits(self.u32()?))
    }

    fn str(&mut self) -> Result<String, &'static str> {
        let len = self.u16()? as usize;
        std::str::from_utf8(self.take(len)?)
            .map(str::to_string)
            .map_err(|_| "invalid utf8 in FLB file")
    }

    /// Section entry count, rejected up front when the remaining bytes cannot hold that many entries.
    fn count(&mut self, min_entry_bytes: usize) -> Result<usize, &'static str> {
        let n = self.u32()? as usize;
        if n > self.data.len() / min_entry_bytes {
            return Err("FLB section count exceeds file size");
        }
        Ok(n)
    }
}

const CRC32_TABLE: [u32; 256] = {
    let mut table = [0u32; 256];
    let mut i = 0;
    while i < 256 {
        let mut c = i as u32;
        let mut bit = 0;
        while bit < 8 {
            c = if c & 1 != 0 { (c >> 1) ^ 0xEDB8_8320 } else { c >> 1 };
            bit += 1;
        }
        table[i] = c;
        i += 1;
    }
    table
};

/// Standard CRC-32 (IEEE 802.3, same as zlib / `java.util.zip.CRC32`).
pub fn crc32(data: &[u8]) -> u32 {
    !data.iter().fold(!0u32, |c, &b| {
        (c >> 8) ^ CRC32_TABLE[((c ^ b as u32) & 0xFF) as usize]
    })
}
