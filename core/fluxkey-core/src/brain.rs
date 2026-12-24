//! 4-Tier Private Living Personalization Brain (`FLB8` portable binary format):
//! 1. Ephemeral session recency cache (decays over minutes/hours)
//! 2. Permanent personal lexicon (Swipe Up learned words + exact casing) & anti-correction memory
//! 3. App-scoped usage priors & zero-UI text expansion snippets
//! 4. Persisted biometric per-key 2D Gaussian touch heatmaps

use std::collections::HashMap;

use crate::spatial::{KeyGaussian, SpatialModel};
use crate::types::{fnv1a_lower, AppCategory, Posture};

/// On-disk format, ending in a CRC-32 of everything before it. Files with another tag are rejected.
pub const FLB_MAGIC: &[u8; 4] = b"FLB8";
/// The format up to version 1.10, which can still be read.
const FLB_1_10: &[u8; 4] = b"FLB7";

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

/// An unknown word that survives this often exactly as typed becomes one of the user's words.
const KEEPS_TO_LEARN: u32 = 2;
/// Unknown words that are remembered; the half not seen for longest goes when it gets more.
const MAX_UNKNOWN_WORDS: usize = 2048;
const MAX_UNKNOWN_LEN: usize = 24;

#[derive(Debug, Clone)]
pub struct LearnedWord {
    pub canonical: String,
    pub count: u32,
    pub pinned: bool,
}

impl LearnedWord {
    /// The user meant exactly these letters: they taught the word, or shifted inside it to type it.
    pub fn is_certain(&self) -> bool {
        self.pinned || has_inner_capital(&self.canonical)
    }
}

/// A string on its way to becoming one of the user's words: one outside the lexicon, or a word that the
/// user writes with other capitals.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct UnknownWord {
    /// How often it survived exactly as typed, and how often a correction of it did.
    pub kept: u32,
    pub replaced: u32,
    /// Its casing away from sentence starts, once seen there, or the capitals the user put inside.
    pub cased: Option<String>,
    /// `TypingStats::total_words` when it was last typed.
    pub last_seen: u64,
    /// For the first letter of a known word: the same when it was first typed with `cased`, and the hash of
    /// the word before it the last time.
    pub since: u64,
    pub after: u64,
}

/// All that the user's words and rejected corrections say about one word, or about two typed as `typed`.
#[derive(Debug, Clone)]
pub struct Taught {
    pub typed: String,
    learned: Option<LearnedWord>,
    unknown: Option<UnknownWord>,
    rejected: Vec<((String, String, u64), f32)>,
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

    /// Unknown words seen lately (`alpha_lower -> UnknownWord`).
    pub unknown_words: HashMap<String, UnknownWord>,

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
            unknown_words: HashMap::new(),
            bigrams: HashMap::new(),
            trigrams: HashMap::new(),
            anti_corrections: HashMap::new(),
            app_word_counts: Default::default(),
            app_totals: [0; AppCategory::COUNT],
            snippets: HashMap::new(),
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

    fn unknown_word(&mut self, key: String) -> &mut UnknownWord {
        if self.unknown_words.len() >= MAX_UNKNOWN_WORDS && !self.unknown_words.contains_key(&key) {
            let mut seen: Vec<u64> = self.unknown_words.values().map(|u| u.last_seen).collect();
            let (_, &mut median, _) = seen.select_nth_unstable(MAX_UNKNOWN_WORDS / 2);
            self.unknown_words.retain(|_, u| u.last_seen > median);
        }
        self.dirty = true;
        let now = self.stats.total_words;
        let entry = self.unknown_words.entry(key).or_default();
        entry.last_seen = now;
        entry
    }

    /// An unknown word survived exactly as typed. The second time, it becomes one of the user's words, or at
    /// once if the user insisted on it. `own_casing` is false if its capitals may have nothing to do with the
    /// word itself, as at a sentence start.
    pub fn observe_unknown_kept(&mut self, word: &str, own_casing: bool, deliberate: bool) {
        let word = word.strip_suffix("'s").unwrap_or(word);
        let key = alpha_key(word);
        if key.len() < 3 || key.len() != word.len() || key.len() > MAX_UNKNOWN_LEN {
            return;
        }
        let entry = self.unknown_word(key.clone());
        entry.kept += if deliberate { KEEPS_TO_LEARN } else { 1 };
        let shouted = !word.contains(|c: char| c.is_ascii_lowercase());
        if own_casing && !shouted {
            // Typing the word both ways says nothing about its first capital.
            entry.cased = match entry.cased.take() {
                Some(earlier) if earlier != word => Some(key.clone()),
                _ => Some(word.to_string()),
            };
        }
        if entry.kept >= KEEPS_TO_LEARN {
            let canonical = entry.cased.take().unwrap_or_else(|| key.clone());
            self.unknown_words.remove(&key);
            self.learned_words.insert(key, LearnedWord { canonical, count: 1, pinned: false });
        }
    }

    /// A word survived whose inner capitals the user typed (`eBay`). It is learned with that casing, at once
    /// unless it is `common` or has been learned with other capitals: `suRe` may be a joke, so there it has
    /// to be typed that way twice in a row. `auto_first` means the first capital says nothing.
    /// Returns false if the capitals are not part of the word itself (`PDF's`).
    pub fn observe_cased(&mut self, word: &str, common: bool, auto_first: bool) -> bool {
        let word = word.strip_suffix("'s").unwrap_or(word);
        let key = alpha_key(word);
        if key.len() > MAX_UNKNOWN_LEN || !has_inner_capital(word) {
            return false;
        }
        let settled = match self.learned_words.get(&key) {
            Some(lw) if lw.canonical == word => {
                self.unknown_words.remove(&key);
                return true;
            }
            Some(lw) if differs_in_first_case_only(&lw.canonical, word) => {
                if auto_first {
                    return true;
                }
                lw.pinned
            }
            Some(lw) => common || lw.is_certain(),
            None => common,
        };
        self.count_casing(key, word, if settled { 1 } else { KEEPS_TO_LEARN });
        true
    }

    /// The user typed a learned word with a capital at the front only. The second time in a row it replaces the
    /// casing it was learned with.
    pub fn observe_title_case(&mut self, word: &str) {
        let key = alpha_key(word);
        if self.learned_words.get(&key).is_some_and(|lw| lw.canonical == word) {
            self.unknown_words.remove(&key);
        } else {
            self.count_casing(key, word, 1);
        }
    }

    fn count_casing(&mut self, key: String, word: &str, uses: u32) {
        let entry = self.unknown_word(key.clone());
        if entry.cased.as_deref() != Some(word) {
            entry.cased = Some(word.to_string());
            entry.kept = 0;
        }
        entry.kept += uses;
        if entry.kept >= KEEPS_TO_LEARN {
            self.unknown_words.remove(&key);
            self.learned_words
                .entry(key)
                .or_insert_with(|| LearnedWord { canonical: String::new(), count: 1, pinned: false })
                .canonical = word.to_string();
        }
    }

    /// The user chose the case of the first letter of a known word against its usual one. Returns how often that
    /// happened in a row, and over how many words they typed. `after` is the word before it, if the same one twice
    /// is to count once: whoever writes `Happy Birthday` need not write `Birthday`.
    pub fn count_first_case(&mut self, word: &str, after: Option<&str>) -> (u32, u64) {
        let now = self.stats.total_words;
        let after = after.map_or(0, fnv1a_lower);
        let entry = self.unknown_word(alpha_key(word));
        if entry.cased.as_deref() != Some(word) {
            *entry = UnknownWord { cased: Some(word.to_string()), last_seen: now, since: now, ..Default::default() };
        }
        if after == 0 || after != entry.after {
            entry.kept += 1;
            entry.after = after;
        }
        (entry.kept, now.saturating_sub(entry.since))
    }

    /// The user wrote a known word in its usual case.
    pub fn forget_first_case(&mut self, key: &str) {
        if self.unknown_words.remove(key).is_some() {
            self.dirty = true;
        }
    }

    /// The user writes `word` like this from now on. If that is how it is `listed` in the lexicon, there is
    /// nothing special about it any more.
    pub fn set_casing(&mut self, key: &str, word: &str, listed: bool) {
        self.unknown_words.remove(key);
        if listed {
            self.learned_words.remove(key);
        } else {
            let lw = LearnedWord { canonical: String::new(), count: 1, pinned: false };
            self.learned_words.entry(key.to_string()).or_insert(lw).canonical = word.to_string();
        }
        self.dirty = true;
    }

    /// If `word` was typed without capitals inside, an earlier use with some was not a habit.
    pub fn observe_plain(&mut self, word: &str) {
        if has_inner_capital(word) {
            return;
        }
        let key = alpha_key(word);
        if self.unknown_words.get(&key).is_some_and(|u| u.cased.as_deref().is_some_and(has_inner_capital)) {
            self.unknown_words.remove(&key);
            self.dirty = true;
        }
    }

    /// The user replaced one of their words by something else. If they rarely do anything else with it, it was
    /// not a word but a slip they had overlooked before. Words taught with Swipe Up stay.
    pub fn doubt_learned(&mut self, word: &str) {
        let key = alpha_key(word);
        if let Some(lw) = self.learned_words.get_mut(&key).filter(|lw| !lw.pinned) {
            lw.count /= 2;
            if lw.count == 0 {
                self.learned_words.remove(&key);
            }
            self.dirty = true;
        }
    }

    /// An unknown word was replaced and the user left it at that. True if that is nothing new.
    pub fn observe_unknown_replaced(&mut self, raw_literal: &str) -> bool {
        let key = alpha_key(raw_literal);
        if key.len() < 3 || key.len() > MAX_UNKNOWN_LEN {
            return false;
        }
        let entry = self.unknown_word(key);
        let seen_before = entry.kept + entry.replaced > 0;
        entry.replaced += 1;
        seen_before
    }

    /// Forget a previously learned word.
    pub fn forget_word(&mut self, word: &str) -> bool {
        let key = alpha_key(word);
        self.unknown_words.remove(&key);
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
        self.anti_corrections.retain(|(r, j, _), _| !(r.eq_ignore_ascii_case(&rl) && j == &jl));
        let changed = self.anti_corrections.len() != before;
        if changed {
            self.dirty = true;
        }
        changed
    }

    pub fn taught(&self, typed: &str) -> Taught {
        let rejected = self.anti_corrections.iter().filter(|(rule, _)| rule.0.eq_ignore_ascii_case(typed));
        Taught {
            typed: typed.to_string(),
            learned: self.learned_words.get(&alpha_key(typed)).cloned(),
            unknown: self.unknown_words.get(&alpha_key(typed)).cloned(),
            rejected: rejected.map(|(rule, &penalty)| (rule.clone(), penalty)).collect(),
        }
    }

    /// Everything about that word is as it was `before`.
    pub fn restore_taught(&mut self, before: Taught) {
        let key = alpha_key(&before.typed);
        match before.unknown {
            Some(word) => self.unknown_words.insert(key.clone(), word),
            None => self.unknown_words.remove(&key),
        };
        match before.learned {
            Some(word) => self.learned_words.insert(key, word),
            None => self.learned_words.remove(&key),
        };
        self.anti_corrections.retain(|rule, _| !rule.0.eq_ignore_ascii_case(&before.typed));
        self.anti_corrections.extend(before.rejected);
        self.dirty = true;
    }

    /// The user wants `typed` with exactly these capitals when they type them. That says nothing about how the word
    /// is written otherwise.
    pub fn keep_capitals(&mut self, typed: &str) {
        let rule = (typed.to_string(), typed.to_ascii_lowercase(), 0);
        self.anti_corrections.insert(rule, 4.5);
        self.dirty = true;
    }

    pub fn keeps_capitals(&self, typed: &str) -> bool {
        !self.anti_corrections.is_empty()
            && self.anti_corrections.contains_key(&(typed.to_string(), typed.to_ascii_lowercase(), 0))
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
            if ak == alpha_key(raw_literal) && self.learned_words.get(&ak).is_some_and(LearnedWord::is_certain) {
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

    /// Serialize entire personal brain + relative biometric spatial heatmaps + lifetime stats.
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

        // Unknown words. Their length is limited, so they always fit.
        out.extend_from_slice(&(self.unknown_words.len() as u32).to_le_bytes());
        for (k, u) in &self.unknown_words {
            write_str(&mut out, k);
            write_str(&mut out, u.cased.as_deref().unwrap_or(""));
            out.extend_from_slice(&u.kept.to_le_bytes());
            out.extend_from_slice(&u.replaced.to_le_bytes());
            out.extend_from_slice(&u.last_seen.to_le_bytes());
            out.extend_from_slice(&u.since.to_le_bytes());
            out.extend_from_slice(&u.after.to_le_bytes());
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

        // 8. Lifetime typing stats.
        out.extend_from_slice(&self.stats.total_words.to_le_bytes());
        out.extend_from_slice(&self.stats.total_autocorrects.to_le_bytes());
        out.extend_from_slice(&self.stats.total_reverts.to_le_bytes());
        out.extend_from_slice(&self.stats.total_chars.to_le_bytes());
        out.extend_from_slice(&self.stats.total_typing_ms.to_le_bytes());

        let crc = crc32(&out);
        out.extend_from_slice(&crc.to_le_bytes());
        out
    }

    /// Restore brain + biometric spatial heatmaps from `serialize` output.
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
                let (mx, my) = (base.x + g.mean_x, base.y + g.mean_y);
                let ((min_vx, max_vx), (min_vy, max_vy)) = KeyGaussian::variance_limits(ref_geom);
                let vx = g.var_x.clamp(min_vx, max_vx);
                let vy = g.var_y.clamp(min_vy, max_vy);
                let max_cov = 0.55 * (vx * vy).sqrt();
                // `max().min()` instead of `clamp()`: the live layout is caller-supplied, and `clamp`
                // panics on an inverted range.
                spatial.gaussians[p][k] = KeyGaussian {
                    mean_x: mx.max(base.x - base.w * 0.42).min(base.x + base.w * 0.42),
                    mean_y: my.max(base.y - base.h * 0.38).min(base.y + base.h * 0.38),
                    var_x: vx,
                    var_y: vy,
                    cov_xy: g.cov_xy.clamp(-max_cov, max_cov),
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
    /// Means relative to the key centre; `None` for uncalibrated keys.
    gaussians: [[Option<KeyGaussian>; 26]; Posture::COUNT],
    pub(crate) from_1_10: bool,
}

impl BrainSnapshot {
    pub fn parse(data: &[u8]) -> Result<Self, &'static str> {
        let Some((body, stored)) = data.split_last_chunk::<4>() else { return Err("invalid FLB header") };
        let from_1_10 = body.starts_with(FLB_1_10);
        if !from_1_10 && !body.starts_with(FLB_MAGIC) {
            return Err("invalid FLB header");
        }
        if crc32(body) != u32::from_le_bytes(*stored) {
            return Err("FLB checksum mismatch");
        }
        let mut r = Reader {
            data: &body[FLB_MAGIC.len()..],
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
            // One non-finite key falls back to its default instead of rejecting an otherwise good file.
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

        for _ in 0..r.count(if from_1_10 { 20 } else { 36 })? {
            let (key, cased) = (r.str()?, r.str()?);
            let word = UnknownWord {
                kept: r.u32()?.min(MAX_STORED_COUNT),
                replaced: r.u32()?.min(MAX_STORED_COUNT),
                cased: Some(cased).filter(|c| !c.is_empty()),
                last_seen: r.u64()?,
                since: if from_1_10 { 0 } else { r.u64()? },
                after: if from_1_10 { 0 } else { r.u64()? },
            };
            brain.unknown_words.insert(key, word);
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

        if from_1_10 {
            // Every step of Swipe Down banned a correction then, also on the way back to it. Those that came
            // about like that look like all others, except where the keys are a word of the user, or two words
            // that had been merged: there, the user went back to exactly what they had typed.
            brain.anti_corrections.retain(|(raw, _, _), _| {
                raw.contains(' ') || brain.learned_words.contains_key(&alpha_key(raw))
            });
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

        // 8. Lifetime typing stats.
        brain.stats = TypingStats {
            total_words: r.u64()?,
            total_autocorrects: r.u64()?,
            total_reverts: r.u64()?,
            total_chars: r.u64()?,
            total_typing_ms: r.u64()?,
            last_commit_ms: 0,
        };

        if from_1_10 {
            // Pairs of keys that corrections had swapped. The touch model does that better.
            for _ in 0..r.u16()? {
                r.take(4)?;
            }
        }

        if !r.data.is_empty() {
            return Err("trailing bytes in FLB file");
        }
        Ok(Self {
            brain,
            gaussians,
            from_1_10,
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

/// `iPhone`, `McDonald`, `PDFs`, but not `Hello` or `NASA`.
pub fn has_inner_capital(word: &str) -> bool {
    word.chars().skip(1).any(|c| c.is_ascii_uppercase()) && word.chars().any(|c| c.is_ascii_lowercase())
}

pub fn differs_in_first_case_only(a: &str, b: &str) -> bool {
    a != b && a.eq_ignore_ascii_case(b) && a.get(1..) == b.get(1..)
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
