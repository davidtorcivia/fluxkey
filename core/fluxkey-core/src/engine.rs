//! Top-level FluxKey engine coordinating spatial physics, lexicon, hybrid LM,
//! 4-tier personal brain, incremental decoding, Swipe-Down cycling, and Swipe-Up learning.

use std::path::Path;

use crate::brain::{alpha_key, has_inner_capital, BrainSnapshot, PersonalBrain, Taught};
use crate::decoder::{picked_up_casing, LatticeSlot, WordDecoder, LATTICE_HISTORY};
use crate::lexicon::Lexicon;
use crate::lm::HybridLanguageModel;
use crate::model_worker::{Inline, Job, ModelLink, When};
use crate::spatial::SpatialModel;
use crate::tap_lm::{Capitals, TapDecoder};
use crate::text_before::TextBefore;
use crate::types::{AppCategory, CommitAction, KeyGaussianDebug, KeyGeom, LetterCase, Posture, TapPoint};

/// From this log-probability on, a word is too common to take its capitals from a single use.
const COMMON_WORD_LP: f32 = -11.0;

/// A known word is written with a capital (`Rose`) after this many uses in a row where the user shifted it.
const CAPITALS_TO_LEARN: u32 = 3;
/// A word as common as `hope` or `will` also has to be missing in lower case, for as many words as would
/// otherwise have had this many of it.
const EVERYDAY_WORD_LP: f32 = -8.6;
const LOWER_USES_MISSED: f32 = 3.0;
/// `march` instead of `March`: how often in a row the user has to insist on it.
const LOWER_TO_LEARN: u32 = 2;

/// Letters and apostrophes, as they are in the text before the cursor.
fn is_word_char(c: char) -> bool {
    c.is_ascii_alphabetic() || c == '\''
}

fn context_words(text: &str) -> Vec<String> {
    text.split_whitespace()
        .map(|w| w.trim_matches(|c| !is_word_char(c)).to_string())
        .filter(|w| !w.is_empty())
        .collect()
}

fn has_lower(word: &str) -> bool {
    word.contains(|c: char| c.is_ascii_lowercase())
}

fn word_count(text: &str) -> usize {
    text.split_whitespace().count()
}

/// Swipe Up takes back about as many changes.
const MAX_LESSONS: usize = 16;

/// What was known about a word `before` the user taught it, and how it stands in the text since then.
struct Lesson {
    id: u64,
    before: Taught,
    word: String,
}

/// Deferred brain observation: only persisted into PersonalBrain once the word survives
/// without being deleted, backspaced, or rewritten (prevents saving partial/typo fragments!).
#[derive(Debug, Clone)]
struct PendingBrainObs {
    word: String,
    raw_literal: String,
    prev1: Option<String>,
    prev2: Option<String>,
    /// A comma, a number or the like stands between `prev1` and the word.
    after_symbol: bool,
    app: AppCategory,
    now_ms: u64,
    /// The user picked or insisted on this word instead of just not touching it.
    deliberate: bool,
    /// The keyboard's own word, if the user swiped down from it.
    swiped_from: Option<String>,
    /// The word was learned before the user came back and swiped, so only the swipe is new.
    counted: bool,
    /// The user shifted inside the word.
    typed_inner_capital: bool,
    /// The user made the first letter, and only that, a capital.
    typed_title_case: bool,
    /// So they did with a word next to it.
    in_title: bool,
    /// The keyboard capitalized letters of it.
    auto_capital: bool,
    /// Taps to adapt the touch model with (empty when they do not line up with `word`), and the
    /// posture they were made in.
    taps: Vec<TapPoint>,
    posture: Posture,
}

/// A word that the user went back to change.
struct TakenBack {
    obs: PendingBrainObs,
    /// The word in front of it, which finds the same place again.
    after: Option<String>,
}

/// `text` with its last word `old` replaced by `new`. `None` if it does not end with that word, or with it and
/// a comma or the like.
fn with_last_word(text: &str, old: &str, new: &str) -> Option<String> {
    let front = text.trim_end_matches(|c: char| !c.is_alphanumeric() && c != '\'').strip_suffix(old)?;
    let whole = !front.ends_with(|c: char| c.is_alphanumeric() || c == '\'');
    whole.then(|| format!("{front}{new}{}", &text[front.len() + old.len()..]))
}

/// The last word before the cursor, as far as its taps are still known.
pub struct LastSlot {
    pub word: String,
    pub raw: String,
    pub was_autocorrected: bool,
    /// What the word before was and is, if the commit of this one changed it.
    pub change_before: Option<(String, String)>,
    pub alts: Vec<String>,
}

/// Identifies a serialized brain by its trailing checksum.
fn snapshot_id(blob: &[u8]) -> Option<u32> {
    blob.last_chunk().map(|c| u32::from_le_bytes(*c))
}

/// Unified FluxKey typing intelligence engine.
pub struct FluxKeyEngine {
    pub spatial: SpatialModel,
    pub lexicon: Lexicon,
    pub lm: HybridLanguageModel,
    pub brain: PersonalBrain,
    pub decoder: WordDecoder,
    pub current_app: AppCategory,

    /// Index into `decoder.lattice.last().candidates` for Swipe-Down in-place cycling.
    cycle_index: usize,
    /// Tracks whether the most recent word can still be cycled or reverted.
    last_commit_active: bool,
    /// Pending word awaiting survival before being recorded into `PersonalBrain`.
    pending_obs: Option<PendingBrainObs>,
    /// The word before that one, if the last commit changed it. It is learned with the first letter of the next
    /// word, or on real keys with the next word: until then the user can take the change back.
    edited_obs: Option<PendingBrainObs>,
    /// The user typed on after that change. Only taking it back outright still speaks against it.
    edited_stands: bool,
    /// Deleted lattice slots (up to 10) so Swipe-Up restore brings back saved autocorrect options too!
    /// The newest word also keeps the observation that deleting it put on hold.
    deleted_slots: Vec<(LatticeSlot, Option<PendingBrainObs>)>,
    /// The newest word if the user went back to change it. What they type in its place says what was
    /// wrong with it.
    taken_back: Option<TakenBack>,
    /// What the user taught, the newest last. Empty once anything else was learned.
    lessons: Vec<Lesson>,
    newest_lesson: u64,
    /// What the language model gets to see. Stays empty in private fields.
    before: TextBefore,
    pub model: ModelLink,
    /// True in password / incognito fields: suppresses all brain, stats & spatial learning!
    incognito: bool,
    /// Checksum of the newest `save_brain_bytes` snapshot not yet reported as safely on disk.
    unconfirmed_save: Option<u32>,
}

/// Non-finite coordinates would be learned into the Gaussians and break that key for good, so such a
/// tap is dropped; anything finite is limited to a generous margin around the letter grid.
fn sanitize_tap(tap: TapPoint) -> Option<TapPoint> {
    if !tap.x.is_finite() || !tap.y.is_finite() {
        return None;
    }
    let finite_or_zero = |v: f32| if v.is_finite() { v } else { 0.0 };
    Some(TapPoint {
        x: tap.x.clamp(-2.0, 3.0),
        y: tap.y.clamp(-2.0, 3.0),
        timestamp_ms: tap.timestamp_ms,
        touch_major: finite_or_zero(tap.touch_major),
        touch_minor: finite_or_zero(tap.touch_minor),
        orientation: finite_or_zero(tap.orientation),
        press: tap.press,
    })
}

impl Default for FluxKeyEngine {
    fn default() -> Self {
        Self::new()
    }
}

impl FluxKeyEngine {
    pub fn new() -> Self {
        Self {
            spatial: SpatialModel::default(),
            lexicon: Lexicon::built_in_minimal(),
            lm: HybridLanguageModel::default(),
            brain: PersonalBrain::default(),
            decoder: WordDecoder::new(),
            current_app: AppCategory::General,
            cycle_index: 0,
            last_commit_active: false,
            pending_obs: None,
            edited_obs: None,
            edited_stands: false,
            deleted_slots: Vec::with_capacity(10),
            taken_back: None,
            lessons: Vec::new(),
            newest_lesson: 0,
            before: TextBefore::default(),
            model: ModelLink::default(),
            incognito: false,
            unconfirmed_save: None,
        }
    }

    /// Return to a consistent idle state after a panic unwound out of another method.
    ///
    /// The word being typed, lattice and pending observation may be half updated, so they are dropped.
    /// Everything learned or loaded (brain, lexicon, LM, spatial model) and all modes, notably
    /// incognito, are kept.
    pub fn recover_after_panic(&mut self) {
        let revision = self.decoder.revision + 1;
        self.decoder = WordDecoder::new();
        self.decoder.revision = revision;
        self.cycle_index = 0;
        self.last_commit_active = false;
        self.pending_obs = None;
        self.edited_obs = None;
        self.deleted_slots.clear();
        self.taken_back = None;
        self.lessons.clear();
        self.before.set("");
        self.post(false);
        // Learning may have been interrupted before it flagged the change.
        self.brain.dirty = true;
        for p in 0..Posture::COUNT {
            for k in 0..26 {
                let g = self.spatial.gaussians[p][k];
                if ![g.mean_x, g.mean_y, g.var_x, g.var_y, g.cov_xy]
                    .iter()
                    .all(|v| v.is_finite())
                {
                    self.spatial.reset_gaussian(p, k);
                }
            }
        }
    }

    pub fn load_lexicon_bytes(&mut self, bytes: &[u8]) -> Result<usize, &'static str> {
        let lex = Lexicon::from_bytes(bytes)?;
        Ok(self.set_lexicon(lex))
    }

    /// Install an already-parsed lexicon safely, rebuilding any in-progress mid-word beam against
    /// the new trie so cold-start off-lock asset loading can NEVER leave stale `TrieNode` indices!
    pub fn set_lexicon(&mut self, lex: Lexicon) -> usize {
        let count = lex.word_count();
        self.lexicon = lex;
        self.decoder
            .rebuild_beam(&self.spatial, &self.lexicon);
        self.post(false);
        count
    }

    pub fn load_lexicon_file<P: AsRef<Path>>(&mut self, path: P) -> Result<usize, String> {
        let mapped = crate::mmap::MappedBytes::map_file(path)?;
        let lex = Lexicon::from_mapped(mapped).map_err(|e| e.to_string())?;
        Ok(self.set_lexicon(lex))
    }

    pub fn load_ngram_bytes(&mut self, bytes: &[u8]) -> Result<(), &'static str> {
        self.lm.load_ngram_bytes(bytes)
    }

    pub fn load_ngram_file<P: AsRef<Path>>(&mut self, path: P) -> Result<(), String> {
        let mapped = crate::mmap::MappedBytes::map_file(path)?;
        self.lm.ngram = crate::lm::NgramLm::from_mapped(mapped).map_err(|e| e.to_string())?;
        Ok(())
    }

    /// Run the model inside the engine's calls, for tests and the evaluation. The app uses
    /// [`crate::shared::SharedEngine`].
    pub fn use_model_in_place(&mut self, decoder: TapDecoder, opts: Inline) {
        self.model.run_in_place(decoder, opts);
        self.post(false);
    }

    /// Whether the model may see what is typed.
    fn is_shown(&self) -> bool {
        !self.incognito || self.model.in_place().is_some_and(|m| m.in_private)
    }

    /// Call this after every change of the word being typed or of the text before it.
    fn post(&mut self, opened: bool) {
        let shown = self.is_shown();
        if !shown {
            self.before.set("");
        }
        let revision = if shown { self.decoder.revision } else { 0 };
        if !self.model.note(revision, self.before.as_str(), opened) {
            return;
        }
        if self.model.in_place().is_some_and(|m| m.when == When::EachTap) {
            self.work_in_place();
        }
    }

    pub(crate) fn work_in_place(&mut self) {
        if self.model.in_place().is_some() {
            let job = self.model_job();
            self.model.work_in_place(job);
        }
    }

    /// The present state for the model.
    pub fn model_job(&self) -> Job {
        let mut job = self.model.job();
        if !self.is_shown() {
            return job;
        }
        let (last, others) = self.decoder.other_last_words(&self.lexicon, &self.brain);
        let with = |other: String| {
            let window = with_last_word(&job.window, &last, &other)?;
            Some((other, window))
        };
        job.others = others.into_iter().filter_map(with).collect();
        job.typing = !self.decoder.taps().is_empty();
        if job.typing {
            (job.words, job.open) = self.decoder.candidate_words(
                &self.spatial,
                &self.lexicon,
                &self.lm,
                &self.brain,
                self.current_app,
            );
            job.capitals = self.model_capitals();
        }
        job
    }

    /// The candidates are in lower case and get their capitals later. Asked for capitals only, the model
    /// would rule all of them out.
    fn model_capitals(&self) -> Capitals {
        match self.typed_capitals() {
            Capitals::All => Capitals::Any,
            capitals => capitals,
        }
    }

    /// Load a brain file. On `Err` the live brain and spatial model are unchanged.
    pub fn load_brain_bytes(&mut self, bytes: &[u8]) -> Result<(), &'static str> {
        self.install_brain(BrainSnapshot::parse(bytes)?);
        Ok(())
    }

    /// Swap in a brain that was already parsed (off the engine lock).
    pub fn install_brain(&mut self, snapshot: BrainSnapshot) {
        let from_1_10 = snapshot.from_1_10;
        self.brain.install(snapshot, &mut self.spatial);
        self.lessons.clear();
        if from_1_10 {
            // Learned from use because that lexicon lacked them. This one knows how they are written.
            let listed = |key: &str, word: &str| {
                self.lexicon.lookup_alpha(key).is_some_and(|f| f.1 != word && f.1.eq_ignore_ascii_case(word))
            };
            self.brain.learned_words.retain(|key, lw| {
                lw.pinned || has_inner_capital(&lw.canonical) || !listed(key, &lw.canonical)
            });
        }
        self.unconfirmed_save = None;
    }

    /// Serialize the brain. The bytes are only a snapshot in memory: `brain_needs_save` keeps
    /// reporting true until `confirm_brain_saved` says this snapshot reached the disk.
    pub fn save_brain_bytes(&mut self) -> Vec<u8> {
        let bytes = self.brain.serialize(&self.spatial);
        if self.brain_needs_save() {
            self.unconfirmed_save = snapshot_id(&bytes);
            self.brain.dirty = false;
        }
        bytes
    }

    /// Report that `saved` (the exact output of `save_brain_bytes`) was durably written. Confirming an
    /// older snapshot than the newest one does nothing, so overlapping saves cannot hide a failed write.
    pub fn confirm_brain_saved(&mut self, saved: &[u8]) {
        if self.unconfirmed_save.is_some() && self.unconfirmed_save == snapshot_id(saved) {
            self.unconfirmed_save = None;
        }
    }

    /// True while the brain holds learning that is not known to be on disk.
    pub fn brain_needs_save(&self) -> bool {
        self.brain.dirty || self.unconfirmed_save.is_some()
    }

    /// Keys with a non-finite or empty rectangle (e.g. sent before the view was measured) are ignored.
    pub fn set_key_layout(&mut self, layout: &[KeyGeom]) {
        let usable: Vec<KeyGeom> = layout
            .iter()
            .copied()
            .filter(|g| {
                [g.x, g.y, g.w, g.h].iter().all(|v| v.is_finite() && v.abs() <= 100.0)
                    && g.w > 0.0
                    && g.h > 0.0
            })
            .collect();
        self.spatial.update_layout(&usable);
    }

    pub fn set_landscape(&mut self, landscape: bool) {
        let prev = self.spatial.posture.current;
        self.spatial.posture.set_landscape(landscape);
        if self.spatial.posture.current != prev {
            self.spatial.reset_drifts();
        }
    }

    pub fn set_one_handed_mode(&mut self, mode: u8) {
        let prev = self.spatial.posture.current;
        self.spatial.posture.set_one_handed_mode(mode);
        if self.spatial.posture.current != prev {
            self.spatial.reset_drifts();
        }
    }

    /// Lock out ALL personal learning (`session_cache`, n-grams, stats, spatial)
    /// when inside password or `IME_FLAG_NO_PERSONALIZED_LEARNING` incognito fields!
    pub fn set_incognito(&mut self, incognito: bool) {
        if incognito != self.incognito {
            self.lessons.clear();
        }
        if incognito && !self.incognito {
            // Set the flag before learning the last public word: if that panicked, the private field
            // must not be left with learning still enabled.
            self.incognito = true;
            self.post(false);
            self.learn_edited_word();
            self.learn_pending_observation();
        } else if !incognito && self.incognito {
            // Wipe transient incognito history so nothing typed privately can leak as `prev1`/`prev2`
            // into the next normal field's personal bigrams/trigrams!
            self.pending_obs = None;
            self.edited_obs = None;
            self.taken_back = None;
            self.decoder.clear_current_word();
            self.decoder.lattice.clear();
            self.decoder.sentence_words.clear();
            self.deleted_slots.clear();
            self.before.set("");
            self.last_commit_active = false;
        }
        self.incognito = incognito;
        self.post(false);
    }

    pub fn set_app_package(&mut self, package_name: &str) {
        self.current_app = AppCategory::from_package_name(package_name);
    }

    /// The text before the cursor, which the user wrote and which is not private.
    pub fn set_context_text(&mut self, text: &str) {
        self.set_words(&context_words(text));
        self.note_symbol_before(text);
        self.before.set(text);
        self.post(true);
    }

    /// Tell the engine what stands right before the next word if it did not commit that itself. `typed` is
    /// false if `text` was only read from the field, where it may be private.
    pub fn note_text_before(&mut self, text: &str, typed: bool) {
        // Another space does not change what stands there.
        if !typed || !text.trim().is_empty() {
            self.note_symbol_before(text);
        }
        if typed {
            self.before.add_symbol(text);
        } else {
            self.before.shorten_to(text);
        }
        self.post(false);
    }

    fn note_symbol_before(&mut self, text: &str) {
        let last = text.trim_end_matches(|c: char| c.is_whitespace() && c != '\n').chars().next_back();
        self.decoder.after_symbol = last.is_some_and(|c| !c.is_alphabetic() && c != '\'');
    }

    /// [`Self::set_context_text`] for text without punctuation.
    pub fn set_context_words(&mut self, words: &[String]) {
        self.set_words(words);
        self.before.set(&words.join(" "));
        self.post(true);
    }

    /// Seed sliding context from surrounding text read from `InputConnection`.
    /// Preserves existing `LatticeSlot`s (with their full saved candidate lists!) whenever
    /// the surrounding text still matches our recent typed words, so backspacing or moving the
    /// cursor back to an earlier word keeps Swipe-Down / Swipe-Up autocorrect options intact!
    fn set_words(&mut self, words: &[String]) {
        self.decoder.sentence_words.clear();
        let sent_start = words.len().saturating_sub(24);
        for w in &words[sent_start..] {
            if !w.is_empty() {
                self.decoder.sentence_words.push(w.clone());
            }
        }

        let clean_tail: Vec<String> = words
            .iter()
            .filter(|w| !w.is_empty())
            .rev()
            .take(LATTICE_HISTORY)
            .cloned()
            .collect::<Vec<_>>()
            .into_iter()
            .rev()
            .collect();

        // Try to align `clean_tail` against existing `lattice` slots over ALL `(old_i, tail_i)`
        // start pairs so saved candidates survive multi-sentence backspaces and long paragraphs!
        let old_lattice = std::mem::take(&mut self.decoder.lattice);
        let mut new_lattice: Vec<LatticeSlot> = Vec::with_capacity(clean_tail.len());

        // (first slot, slots, first word, words)
        let mut best_align: Option<(usize, usize, usize, usize)> = None;
        for old_i in 0..old_lattice.len() {
            for tail_i in 0..clean_tail.len() {
                let (mut slots, mut m) = (0usize, 0usize);
                for slot in &old_lattice[old_i..] {
                    // A split (`inthe` -> `in the`) is one slot, but two words in the text.
                    let (mut words, mut text) = (slot.committed.split_whitespace(), clean_tail[tail_i + m..].iter());
                    if !words.all(|w| text.next().is_some_and(|t| t.eq_ignore_ascii_case(w))) {
                        break;
                    }
                    slots += 1;
                    m += word_count(&slot.committed);
                }
                if m > 0 {
                    let is_better = match best_align {
                        None => true,
                        Some((_, _, bt, bm)) => {
                            let end_cur = tail_i + m;
                            let end_best = bt + bm;
                            // Prefer matches covering the tail end (active cursor word), then longest match.
                            let cur_hits_end = end_cur == clean_tail.len();
                            let best_hits_end = end_best == clean_tail.len();
                            (cur_hits_end && !best_hits_end)
                                || (cur_hits_end == best_hits_end
                                    && (m > bm || (m == bm && end_cur > end_best)))
                        }
                    };
                    if is_better {
                        best_align = Some((old_i, slots, tail_i, m));
                    }
                }
            }
        }

        if let Some((old_start, slots, tail_start, matched_len)) = best_align {
            for w in &clean_tail[..tail_start] {
                new_lattice.push(LatticeSlot::typed_text(w));
            }
            for slot in old_lattice.into_iter().skip(old_start).take(slots) {
                new_lattice.push(slot);
            }
            for w in &clean_tail[tail_start + matched_len..] {
                new_lattice.push(LatticeSlot::typed_text(w));
            }
        } else {
            for w in &clean_tail {
                new_lattice.push(LatticeSlot::typed_text(w));
            }
        }

        self.decoder.sentence_boundary = false;
        self.decoder.after_symbol = false;
        self.decoder.lattice = new_lattice;
        self.reactivate_last_slot();
    }

    fn reactivate_last_slot(&mut self) {
        if let Some(slot) = self.decoder.lattice.last() {
            if slot.candidates.len() >= 2 {
                self.last_commit_active = true;
                self.cycle_index = slot
                    .candidates
                    .iter()
                    .position(|c| c.word == slot.committed)
                    .unwrap_or(0);
                return;
            }
        }
        self.last_commit_active = false;
        self.cycle_index = 0;
    }

    /// Inspect the active top lattice slot so Android can re-enable Swipe-Down / Swipe-Up
    /// autocorrect options after deleting or navigating back to an earlier word!
    pub fn peek_last_slot(&self) -> Option<LastSlot> {
        if !self.last_commit_active {
            return None;
        }
        let slot = self.decoder.lattice.last()?;
        if slot.candidates.len() < 2 {
            return None;
        }
        let was_auto = slot.is_changed();
        let alts: Vec<String> = slot
            .candidates
            .iter()
            .filter(|c| c.word != slot.committed)
            .take(3)
            .map(|c| c.word.clone())
            .collect();
        let before = self.decoder.lattice.iter().rev().nth(1);
        let change_before = before.and_then(|s| Some((s.changed_from.clone()?, s.committed.clone())));
        Some(LastSlot {
            word: slot.committed.clone(),
            raw: slot.raw_literal.clone(),
            was_autocorrected: was_auto,
            change_before,
            alts,
        })
    }

    /// Supervised 1-Minute Calibration mini-game: feed known expected word + exact tap coords
    /// directly into the posture-aware 2D Gaussian model!
    pub fn calibrate_word(&mut self, expected_word: &str, taps: &[TapPoint]) -> usize {
        // All or none: skipping one bad tap would pair the remaining taps with the wrong letters.
        let Some(taps) = taps
            .iter()
            .map(|&t| sanitize_tap(t))
            .collect::<Option<Vec<TapPoint>>>()
        else {
            return 0;
        };
        for &tap in &taps {
            self.spatial.posture.observe_tap(tap);
        }
        let n = self.spatial.adapt_supervised_calibration(&taps, expected_word);
        if n > 0 {
            self.brain.dirty = true;
        }
        n
    }

    pub fn remove_anti_correction(&mut self, raw: &str, rejected: &str) -> bool {
        self.lessons.clear();
        self.brain.remove_anti_correction(raw, rejected)
    }

    pub fn inspector_snapshot(
        &self,
    ) -> (
        Vec<(String, u32, bool)>,
        Vec<(String, String, f32)>,
        usize,
        crate::types::Posture,
    ) {
        let mut learned: Vec<(String, u32, bool)> = self
            .brain
            .learned_words
            .values()
            .map(|lw| (lw.canonical.clone(), lw.count, lw.pinned))
            .collect();
        learned.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(&b.0)));

        let mut anti_map: std::collections::HashMap<(String, String), f32> =
            std::collections::HashMap::new();
        for ((raw, rej, _), &pen) in &self.brain.anti_corrections {
            let e = anti_map.entry((raw.clone(), rej.clone())).or_insert(0.0);
            if pen > *e {
                *e = pen;
            }
        }
        let mut anti: Vec<(String, String, f32)> = anti_map
            .into_iter()
            .map(|((r, j), p)| (r, j, p))
            .collect();
        anti.sort_by(|a, b| b.2.total_cmp(&a.2));

        let (cal_keys, best_posture) = self.spatial.best_calibrated_posture();
        (learned, anti, cal_keys, best_posture)
    }

    /// [`Self::push_letter`] without shift.
    pub fn push_tap(&mut self, tap: TapPoint) -> (String, String) {
        self.push_letter(tap, LetterCase::Lower)
    }

    /// Push one normalized letter tap and return `(raw_literal, live_top_preview)`. The literal is the word
    /// in the case it was typed in, which is what has to be on the screen.
    pub fn push_letter(&mut self, tap: TapPoint, case: LetterCase) -> (String, String) {
        self.last_commit_active = false;
        if let Some(tap) = sanitize_tap(tap) {
            if tap.press.is_none() {
                self.learn_edited_word();
                if self.decoder.is_empty() {
                    self.spatial.predict_drifts(tap.timestamp_ms);
                }
                self.spatial.posture.observe_tap(tap);
            } else {
                self.edited_stands = true;
            }
            self.decoder
                .push_letter(tap, case, &self.spatial, &self.lexicon);
            self.post(false);
        }
        let raw = self.decoder.raw_literal(&self.spatial);
        let preview = self.decoder.peek_top_word(&self.spatial, &self.lexicon);
        (raw, preview)
    }

    /// A real key was pressed at `down_ms`. What is returned is what [`Self::push_letter`] returns, and the literal
    /// is always the keys. Anything but a letter changes nothing.
    pub fn push_press(&mut self, key: char, down_ms: u64, case: LetterCase, shift_held: bool) -> (String, String) {
        if let Some(tap) = TapPoint::press(key, down_ms, shift_held) {
            return self.push_letter(tap, case);
        }
        (self.decoder.raw_literal(&self.spatial), self.decoder.peek_top_word(&self.spatial, &self.lexicon))
    }

    /// Push an explicit mid-word apostrophe (`don` + `'` + `t` -> `don't`) without breaking composing!
    pub fn push_apostrophe(&mut self) -> (String, String) {
        self.last_commit_active = false;
        if !self.edited_stands {
            self.learn_edited_word();
        }
        self.decoder.push_apostrophe();
        self.post(false);
        let raw = self.decoder.raw_literal(&self.spatial);
        let preview = self.decoder.peek_top_word(&self.spatial, &self.lexicon);
        (raw, preview)
    }

    /// Single-character backspace inside current composing word.
    pub fn pop_tap(&mut self) -> (String, String) {
        self.decoder
            .pop_tap(&self.spatial, &self.lexicon);
        if self.decoder.is_empty() {
            self.reactivate_last_slot();
        }
        self.post(false);
        let raw = self.decoder.raw_literal(&self.spatial);
        let preview = self.decoder.peek_top_word(&self.spatial, &self.lexicon);
        (raw, preview)
    }

    pub fn typed_capitals(&self) -> Capitals {
        self.decoder.typed_capitals()
    }

    pub fn has_active_word(&self) -> bool {
        !self.decoder.is_empty()
    }

    /// Seed the active composing decoder from a prefix before the cursor (e.g. backspacing into a
    /// word to fix it), cancel the pending observation of that word, and sync
    /// lattice/sentence context to `preceding_text` so stale words never cause phantom merges!
    pub fn seed_prefix(&mut self, prefix: &str, preceding_text: &str, now_ms: u64) {
        self.hold_if_changed(&format!("{preceding_text}{prefix}"), true);
        self.hold_edited_if_gone(preceding_text);
        self.set_words(&context_words(preceding_text));
        self.note_symbol_before(preceding_text);
        self.before.shorten_to(preceding_text);
        self.decoder
            .seed_prefix(prefix, &self.spatial, &self.lexicon, now_ms);
        self.post(false);
    }

    /// The user deleted a character before the cursor and `text` is left. If only a space or a digit after
    /// the last word is gone, that word still stands.
    pub fn on_char_deleted(&mut self, text: &str) {
        self.hold_if_changed(text, false);
        self.hold_edited_if_gone(text);
        self.set_words(&context_words(text));
        self.note_symbol_before(text);
        self.before.shorten_to(text);
        self.post(false);
    }

    /// Puts the last word on hold if `text` no longer ends with it, or if it is being continued.
    fn hold_if_changed(&mut self, text: &str, reopened: bool) {
        let Some(obs) = &self.pending_obs else { return };
        let ends_with_word = |text: &str, word: &str| {
            text.len().checked_sub(word.len()).is_some_and(|at| {
                text.is_char_boundary(at)
                    && text[at..].eq_ignore_ascii_case(word)
                    && !text[..at].ends_with(char::is_alphabetic)
            })
        };
        let whole = ends_with_word(text.trim_end_matches(|c| !is_word_char(c)), &obs.word);
        if whole && !reopened {
            return;
        }
        // What is left of the word, or of the second half of a split.
        let before = text.trim_end_matches(is_word_char);
        let rest = text[before.len()..].to_ascii_lowercase();
        let last_part = obs.word.rsplit(' ').next().unwrap_or_default().to_ascii_lowercase();
        let remains = !rest.is_empty() && last_part.starts_with(&rest);
        if !remains && (reopened || last_part.len() > 1) {
            return; // This is some other text after it.
        }
        let earlier_parts = obs.word.split(' ').count() - 1;
        let after = context_words(if remains { before } else { text }).into_iter().rev().nth(earlier_parts);
        self.taken_back = self.pending_obs.take().map(|obs| TakenBack { obs, after });
    }

    /// Something is deleted right after the last commit changed the word before. Without a model that is rare,
    /// and the word counts as accepted unless the change itself is taken back.
    fn note_deletion(&mut self) {
        if self.edited_stands || !self.model.is_loaded() {
            self.learn_edited_word();
        }
    }

    /// The same for a word that the last commit changed, once it is no longer near the end of `text`.
    fn hold_edited_if_gone(&mut self, text: &str) {
        self.note_deletion();
        let words = context_words(text);
        let near = 1 + self.decoder.lattice.last().map_or(1, |s| word_count(&s.committed));
        let is_there = |obs: &mut PendingBrainObs| words.iter().rev().take(near).any(|w| w.eq_ignore_ascii_case(&obs.word));
        if let Some(obs) = self.edited_obs.take_if(|obs| !is_there(obs)) {
            // Without what is left of it.
            let is_rest = |w: &&String| obs.word.to_ascii_lowercase().starts_with(&w.to_ascii_lowercase());
            let rest = !text.ends_with(' ') && words.last().as_ref().is_some_and(is_rest);
            let after = words.into_iter().rev().nth(rest.into());
            self.taken_back = Some(TakenBack { obs, after });
        }
    }

    /// Forget about the last word and the one that it changed: neither did they survive, nor did the user reject
    /// them. For when the cursor moves elsewhere. What the user swiped to is a choice all the same.
    pub fn discard_pending_observation(&mut self) {
        if self.edited_stands && !self.incognito {
            self.learn_edited_word();
        }
        self.edited_obs = None;
        if let Some(obs) = self.pending_obs.take().filter(|_| !self.incognito) {
            self.learn_swipe(&obs);
        }
        self.taken_back = None;
    }

    /// Flush surviving pending observation into `PersonalBrain` (called on clean sentence boundary).
    pub fn flush_pending_observation(&mut self) {
        self.learn_edited_word();
        self.taken_back = None;
        if self.incognito {
            self.pending_obs = None;
            return;
        }
        self.learn_pending_observation();
    }

    fn learn_edited_word(&mut self) {
        let obs = self.edited_obs.take();
        self.learn(obs);
    }

    fn learn_pending_observation(&mut self) {
        let obs = self.pending_obs.take();
        self.learn(obs);
    }

    fn learn(&mut self, obs: Option<PendingBrainObs>) {
        if let Some(obs) = obs {
            self.learn_swipe(&obs);
            if obs.counted {
                return;
            }
            // The word that was taught belongs to its lesson.
            if !self.lessons.iter().any(|lesson| lesson.word.eq_ignore_ascii_case(&obs.word)) {
                self.lessons.clear();
            }
            let corrected = !obs.raw_literal.eq_ignore_ascii_case(&obs.word);
            let unknown_literal = !self.is_learnable(&obs.raw_literal)
                && !self.lexicon.misspellings.contains_key(&alpha_key(&obs.raw_literal));
            let casing_learned = !corrected && obs.typed_inner_capital && self.learn_casing(&obs);
            if !corrected && obs.typed_title_case && obs.prev1.is_some() {
                self.learn_title_case(&obs.word);
            }
            self.brain.observe_plain(&obs.word);
            self.learn_first_case(&obs);
            if !corrected && unknown_literal && !casing_learned {
                let own_casing = !obs.auto_capital && (obs.prev1.is_some() || has_inner_capital(&obs.word));
                self.brain.observe_unknown_kept(&obs.word, own_casing, obs.deliberate);
            }
            // Someone who leaves a correction alone may just not have noticed it. Counting it again each time
            // the same unknown word gets replaced would drown out that word.
            let doubtful = corrected
                && unknown_literal
                && !obs.deliberate
                && self.brain.observe_unknown_replaced(&obs.raw_literal);
            // The touch model waits for the word to survive too: adapting at commit time taught it
            // autocorrect mistakes that the user was about to undo.
            if !obs.taps.is_empty() && obs.posture == self.spatial.posture.current {
                self.spatial.adapt_accepted_word(&obs.taps, &obs.word);
                self.brain.dirty = true;
            }
            if !doubtful && self.is_learnable(&obs.word) {
                // A split (`inthe` -> `in the`) is two words, each with its own context.
                let (mut prev1, mut prev2) =
                    if obs.after_symbol { (None, None) } else { (obs.prev1.as_deref(), obs.prev2.as_deref()) };
                for word in obs.word.split_whitespace() {
                    self.brain.observe_committed(word, prev1, prev2, obs.app, obs.now_ms);
                    (prev1, prev2) = (Some(word), prev1);
                }
            }
        }
    }

    /// The user swiped down and left it at `obs.word`. Only going back to the keys means that they should not be
    /// corrected like that. Any other word may be right for them next time.
    fn learn_swipe(&mut self, obs: &PendingBrainObs) {
        let Some(from) = &obs.swiped_from else { return };
        self.lessons.clear();
        if obs.word.eq_ignore_ascii_case(&obs.raw_literal) {
            self.brain.record_anti_correction(&obs.raw_literal, from, obs.prev1.as_deref());
        } else {
            self.brain.remove_anti_correction(&obs.raw_literal, &obs.word);
        }
        if *from != obs.word {
            self.brain.doubt_learned(from);
        }
    }

    /// Returns true if the word is taken care of.
    fn learn_casing(&mut self, obs: &PendingBrainObs) -> bool {
        let alpha = alpha_key(&obs.word);
        if self.lexicon.misspellings.contains_key(&alpha) {
            return false;
        }
        let common = self.common_spelling(&alpha).is_some();
        self.brain.observe_cased(&obs.word, common, obs.auto_capital)
    }

    fn common_spelling(&self, alpha: &str) -> Option<String> {
        self.lexicon.lookup_alpha(alpha).filter(|found| found.2 > COMMON_WORD_LP).map(|found| found.1.to_string())
    }

    /// The user typed a word with nothing but a first capital that was learned with another casing.
    fn learn_title_case(&mut self, word: &str) {
        let word = word.strip_suffix("'s").unwrap_or(word);
        let alpha = alpha_key(word);
        let Some(learned) = picked_up_casing(&alpha, &self.lexicon, &self.brain) else { return };
        if !has_inner_capital(learned) && self.lexicon.lookup_alpha(&alpha).is_some() {
            return; // See `learn_first_case`.
        }
        // `Sure` instead of the learned `suRe` does not make `sure` a name.
        match self.common_spelling(&alpha) {
            Some(usual) => self.brain.set_casing(&alpha, &usual, true),
            None => self.brain.observe_title_case(word),
        }
    }

    /// Whether the user writes a word that everybody knows with a first capital (`Rose`), or without the usual
    /// one (`march`).
    fn learn_first_case(&mut self, obs: &PendingBrainObs) {
        let word = obs.word.strip_suffix("'s").unwrap_or(&obs.word);
        let key = alpha_key(word);
        if obs.auto_capital || key.len() < 2 || key.len() != word.len() {
            return;
        }
        let Some((_, listed, lp)) = self.lexicon.lookup_alpha(&key) else { return };
        let listed = listed.to_string();
        let learned = self.brain.learned_words.get(&key);
        if !has_lower(&listed) && listed.len() == key.len() && learned.is_none() {
            // `atm` instead of `ATM`.
            if word == listed {
                self.brain.forget_first_case(&key);
            } else if word == key && self.brain.count_first_case(word, None).0 >= LOWER_TO_LEARN {
                self.brain.set_casing(&key, word, false);
            }
            return;
        }
        // An automatic capital says nothing, nor does a word in capitals.
        if word[1..] != key[1..] {
            return;
        }
        let usual = learned.map_or(&listed, |lw| &lw.canonical);
        let front_only = |w: &str| w.len() == key.len() && w[1..] == key[1..];
        if learned.is_some_and(|lw| lw.pinned) || !front_only(&listed) || !front_only(usual) {
            return;
        }
        if usual == word {
            self.brain.forget_first_case(&key);
            return;
        }
        let enough = if word == key {
            self.brain.count_first_case(word, None).0 >= LOWER_TO_LEARN
        } else {
            // At the start of a clause or in a title, any word can have a capital.
            let Some(before) = obs.prev1.as_deref().filter(|_| !obs.after_symbol && !obs.in_title) else { return };
            if !obs.typed_title_case {
                return;
            }
            let (uses, words) = self.brain.count_first_case(word, Some(before));
            uses >= CAPITALS_TO_LEARN && (lp < EVERYDAY_WORD_LP || words as f32 * lp.exp() >= LOWER_USES_MISSED)
        };
        if enough {
            self.brain.set_casing(&key, word, word == listed);
        }
    }

    pub fn clear_current_word(&mut self) {
        self.decoder.clear_current_word();
        self.reactivate_last_slot();
        self.post(false);
    }

    pub fn reset_sentence(&mut self) {
        self.flush_pending_observation();
        self.decoder.reset_sentence();
        self.before.end_sentence();
        self.post(false);
    }

    /// Only real words enter the personal counts: known, taught, or regularly derived from those.
    fn is_learnable(&self, word: &str) -> bool {
        let alpha = alpha_key(word);
        self.brain.learned_words.contains_key(&alpha)
            || (alpha.len() >= 2 || matches!(alpha.as_str(), "a" | "i"))
            && (word.contains(' ')
                || self.lexicon.lookup_alpha(&alpha).is_some()
                || crate::decoder::morphological_log_prob(&alpha, &self.lexicon, &self.brain).is_some())
    }

    /// The word about to be committed may replace one that the user just took back. Returns true if they
    /// typed the same keys again, which means they want exactly those.
    fn note_retyped_word(&mut self) -> bool {
        let Some(TakenBack { obs: old, after }) = self.taken_back.take() else { return false };
        if self.incognito || self.decoder.is_empty() {
            return false;
        }
        let raw = self.decoder.raw_literal(&self.spatial);
        if after != self.decoder.preceding_words(0).0 {
            return false;
        }
        if old.word.eq_ignore_ascii_case(&raw) {
            self.learn_swipe(&old);
            self.reject_casing(&old, &raw);
            return false;
        }
        // `Tadhg's` in place of `Tadhg` is still that word.
        if raw.strip_suffix("'s").is_some_and(|stem| old.word.eq_ignore_ascii_case(stem)) {
            return false;
        }
        self.lessons.clear();
        self.brain.doubt_learned(&old.word);
        let same_keys = raw.eq_ignore_ascii_case(&old.raw_literal);
        if same_keys {
            for rejected in old.swiped_from.iter().chain([&old.word]) {
                self.brain.record_anti_correction(&raw, rejected, old.prev1.as_deref());
            }
        }
        same_keys
    }

    /// The user typed the letters of a word again after the keyboard had changed their case. They stay as typed,
    /// and a casing that was only picked up from use is dropped.
    fn reject_casing(&mut self, old: &PendingBrainObs, raw: &str) {
        let wanted = self.decoder.typed_by_hand(&self.spatial);
        let shouted = wanted.len() > 1 && !wanted.contains(|c: char| c.is_ascii_lowercase());
        let recased = old.raw_literal != old.word && old.raw_literal.eq_ignore_ascii_case(&old.word);
        if !recased || old.word == raw || shouted {
            return;
        }
        let alpha = alpha_key(&wanted);
        if picked_up_casing(&alpha, &self.lexicon, &self.brain).is_some() {
            self.lessons.clear();
            let casing = self.common_spelling(&alpha).unwrap_or(wanted);
            let listed = self.lexicon.lookup_alpha(&alpha).is_some_and(|found| found.1 == casing);
            self.brain.set_casing(&alpha, &casing, listed);
        }
        self.decoder.keeps_case = true;
    }

    /// Commit current word via Space / Swipe Right / Punctuation.
    pub fn commit_word(&mut self, now_ms: u64) -> CommitAction {
        self.commit(now_ms, false)
    }

    /// Enter may send the text: a word that exists as typed stays, and so does the one before.
    pub fn commit_word_on_enter(&mut self, now_ms: u64) -> CommitAction {
        self.commit(now_ms, true)
    }

    fn commit(&mut self, now_ms: u64, is_enter: bool) -> CommitAction {
        self.learn_edited_word();
        let insisted = self.note_retyped_word();
        self.decoder.insisted = insisted;
        let has_inner_capital = self.decoder.has_typed_inner_capital();
        self.decoder.settle_late_shift(&self.spatial, &self.lexicon, &self.brain);
        let has_title_case = self.decoder.has_typed_title_case();
        let auto_capital = self.decoder.has_auto_capital();
        let after_symbol = self.decoder.after_symbol;
        if self.model.in_place().is_some_and(|m| m.when == When::AtCommit) {
            self.work_in_place();
        }
        let asked = !self.decoder.is_empty() && self.is_shown();
        let scores = if asked { self.model.take_scores(self.model_capitals()) } else { None };
        let action = self.decoder.commit_word(
            &self.spatial,
            &self.lexicon,
            &self.lm,
            &self.brain,
            self.current_app,
            now_ms,
            is_enter,
            scores.as_ref(),
        );
        if !action.committed.is_empty() {
            if action.merged_prev_word {
                self.before.replace_last(&action.merged_old_prev, &action.committed, 0);
            } else {
                if let Some(retro) = &action.retroactive {
                    self.before.replace_last(&retro.old_word, &retro.new_word, 0);
                }
                self.before.add_word(&action.committed);
            }
        }
        self.post(false);

        // If this commit merged or retroactively updated the previous word, update/discard pending_obs
        // BEFORE flushing so PersonalBrain never records an obsolete or partial previous word!
        if action.merged_prev_word {
            self.pending_obs = None;
        }
        let typed_inner_capital = has_inner_capital && !self.decoder.lattice.last().is_some_and(|s| s.late_shift);
        let typed_title_case = has_title_case && !typed_inner_capital;
        // `Happy Birthday Everyone`: such capitals belong to the title. The first word of a sentence has one
        // anyway, and `I` always.
        let is_i = |word: &str| word.split('\'').next() == Some("I");
        let in_title = typed_title_case
            && !after_symbol
            && !is_i(&action.committed)
            && self.pending_obs.as_ref().is_some_and(|p| p.typed_title_case && p.prev1.is_some() && !is_i(&p.word));
        if let Some(p) = self.pending_obs.as_mut().filter(|_| typed_title_case && !after_symbol) {
            p.in_title |= !is_i(&action.committed);
        }
        let edited = self.pending_obs.take_if(|_| action.retroactive.is_some());
        self.flush_pending_observation();

        let own_words = word_count(&action.committed);
        let (prev1, prev2) = self.decoder.preceding_words(own_words);
        if let Some(retro) = &action.retroactive {
            self.edited_obs = edited.map(|obs| {
                // The keys were right, only the space was not.
                let raw_literal = if action.moved_space { retro.new_word.clone() } else { obs.raw_literal };
                PendingBrainObs { word: retro.new_word.clone(), raw_literal, ..obs }
            });
            self.edited_stands = false;
        }

        // Queue this committed word as pending — it will ONLY enter PersonalBrain if it survives
        // without being deleted or rewritten, AND is a real dictionary/learned word (never in incognito!).
        if !self.incognito && !action.committed.is_empty() && !action.expanded_snippet {
            self.pending_obs = Some(PendingBrainObs {
                word: action.committed.clone(),
                raw_literal: if action.moved_space { action.committed.clone() } else { action.raw_literal.clone() },
                prev1,
                prev2,
                after_symbol: after_symbol && !action.merged_prev_word,
                app: self.current_app,
                now_ms,
                typed_inner_capital: typed_inner_capital && !action.moved_space,
                typed_title_case,
                in_title,
                auto_capital,
                swiped_from: None,
                counted: false,
                deliberate: insisted && action.committed.eq_ignore_ascii_case(&action.raw_literal),
                taps: if action.merged_prev_word || action.moved_space || action.committed.contains(' ') {
                    Vec::new()
                } else {
                    self.decoder.lattice.last().map_or(Vec::new(), |s| s.taps.clone())
                },
                posture: self.spatial.posture.current,
            });
        }

        self.cycle_index = 0;
        self.deleted_slots.clear();
        self.last_commit_active = !action.committed.is_empty() && !action.expanded_snippet;
        if !self.incognito && !action.committed.is_empty() {
            self.brain
                .stats
                .record_commit(action.committed.len(), action.was_autocorrected, now_ms);
            // Stats change on every commit, even before the word itself is learned.
            self.brain.dirty = true;
        }
        action
    }

    /// **Swipe Down**: Cycle to the next autocorrect candidate in-place!
    /// Returns `Some((old_word, new_word))`. On the way round nothing is learned: that waits for the word the
    /// user stops at.
    pub fn cycle_next_candidate(&mut self) -> Option<(String, String)> {
        if !self.last_commit_active {
            return None;
        }
        let slot = self.decoder.lattice.last_mut()?;
        if slot.candidates.len() < 2 {
            return None;
        }

        let old_word = slot.committed.clone();
        self.cycle_index = (self.cycle_index + 1) % slot.candidates.len();
        let new_word = slot.candidates[self.cycle_index].word.clone();
        if new_word == old_word {
            self.cycle_index = (self.cycle_index + 1) % slot.candidates.len();
        }
        let chosen = slot.candidates[self.cycle_index].word.clone();
        slot.committed = chosen.clone();
        slot.user_locked = true;
        slot.changed_from = None;
        let raw_literal = slot.raw_literal.clone();
        if !self.incognito && self.pending_obs.is_none() {
            let (prev1, prev2) = self.decoder.preceding_words(word_count(&old_word));
            self.pending_obs = Some(PendingBrainObs {
                word: old_word.clone(),
                raw_literal,
                prev1,
                prev2,
                after_symbol: false,
                app: self.current_app,
                now_ms: 0,
                deliberate: true,
                swiped_from: None,
                counted: true,
                typed_inner_capital: false,
                typed_title_case: false,
                in_title: false,
                auto_capital: false,
                taps: Vec::new(),
                posture: self.spatial.posture.current,
            });
        }
        // Keep pending_obs and sentence_words in sync so the rejected autocorrect is NEVER flushed!
        if let Some(ref mut p) = self.pending_obs {
            p.swiped_from.get_or_insert_with(|| old_word.clone());
            p.word = chosen.clone();
            p.deliberate = true;
        }
        self.replace_in_sentence(&old_word, &chosen, 0);
        self.post(false);
        Some((old_word, chosen))
    }

    /// **Swipe Up**: Revert the last autocorrect back to your literal typed word AND permanently
    /// learn it into your personal brain + penalize the rejected autocorrect forever!
    ///
    /// If the last commit moved the space before the word, both words go back: `the cat` to `th ecat`.
    pub fn revert_and_learn_last(&mut self) -> Option<(String, String, bool)> {
        if !self.last_commit_active {
            return None;
        }
        if self.decoder.lattice.last()?.apart.is_some() {
            return self.put_space_back(0, true).map(|(now, then)| (now, then, false));
        }
        self.learn_edited_word();
        self.revert_to_keys(0)
    }

    /// Takes back the newest thing that was done to a word, as long as at most one more word was finished after
    /// it. The word being typed stays as it is, and it need not be there. In this order: what the last commit did
    /// to the word before, to the last word, and what was done earlier to the word before.
    ///
    /// Returns what stands in the text now and what has to stand there, both up to the end of the last finished
    /// word: `quikc brown fo` that became `quick brown fo` gives `quick brown` and `quikc brown`. A word that is
    /// the same in both is only there to find the place. There may be a comma or the like between the two.
    /// A moved space is one change of two words, so there it can be three: `you can sleep` and `yo ucan sleep`.
    ///
    /// It is learned like [`Self::revert_and_learn_last`].
    pub fn take_back_previous(&mut self) -> Option<(String, String)> {
        let slots = &self.decoder.lattice;
        let last = slots.last()?;
        if last.apart.is_some() {
            return self.put_space_back(0, true);
        }
        let last_word = last.committed.clone();
        let change_before = slots.iter().nth_back(1).and_then(|s| Some((s.committed.clone(), s.changed_from.clone()?)));
        if let Some((now, then)) = change_before {
            self.revert_retroactive_in_lattice(&then, true);
            return Some((format!("{now} {last_word}"), format!("{then} {last_word}")));
        }
        if last.is_changed() {
            return self.revert_to_keys(0).map(|(now, then, _)| (now, then));
        }
        let before = slots.iter().nth_back(1)?;
        if before.apart.is_some() {
            return self.put_space_back(1, true);
        }
        if before.is_changed() {
            let (now, then, _) = self.revert_to_keys(1)?;
            return Some((format!("{now} {last_word}"), format!("{then} {last_word}")));
        }
        None
    }

    /// The last word, or the one before it (`back` is 1), becomes what the keys say, which is learned.
    fn revert_to_keys(&mut self, back: usize) -> Option<(String, String, bool)> {
        let at = self.decoder.lattice.len().checked_sub(1 + back)?;
        let prev_word = at.checked_sub(1).map(|i| self.decoder.lattice[i].committed.clone());
        let skip = self.decoder.lattice[at + 1..].iter().map(|s| word_count(&s.committed)).sum();
        let slot = &self.decoder.lattice[at];
        if slot.raw_literal.is_empty() {
            return None;
        }

        let old_word = slot.committed.clone();
        let raw_cased = slot.raw_literal.clone();
        let by_hand = slot.by_hand.clone();
        let is_case_only = slot.late_shift && self.lexicon.lookup_alpha(&alpha_key(&raw_cased)).is_some();
        if !self.incognito && !old_word.eq_ignore_ascii_case(&raw_cased) {
            self.brain.stats.record_revert();
        }
        // After Swipe Down that is the word the keyboard had put there, not the one the user got to.
        let swiped_from = self.pending_obs.as_mut().filter(|_| back == 0).and_then(|p| p.swiped_from.take());
        let rejected = swiped_from.as_deref().unwrap_or(&old_word);
        let rejected = Some(rejected).filter(|r| !r.eq_ignore_ascii_case(&raw_cased));

        // Don't learn unmerged 2-word pairs (`"for get"`) as a single learned word; only penalize merge.
        let word = self.without_auto_capital(&raw_cased, &by_hand);
        self.teach(&raw_cased, &raw_cased, |brain| {
            if is_case_only {
                brain.keep_capitals(&raw_cased);
            } else if !raw_cased.contains(' ') {
                brain.learn_word(&word, rejected, prev_word.as_deref());
                return;
            }
            if let Some(rej) = rejected {
                brain.record_anti_correction(&raw_cased, rej, prev_word.as_deref());
            }
        });
        let slot = &mut self.decoder.lattice[at];
        slot.committed = raw_cased.clone();
        slot.user_locked = true;
        slot.changed_from = None;
        // Update pending_obs & sentence_words so the rejected autocorrect is NEVER flushed to PersonalBrain!
        if let Some(ref mut p) = self.pending_obs {
            if back == 0 {
                p.word = raw_cased.clone();
                p.deliberate = true;
            } else {
                p.prev1 = Some(raw_cased.clone());
            }
        }
        self.replace_in_sentence(&old_word, &raw_cased, skip);
        self.post(false);

        let learned_new = !self.incognito && !raw_cased.contains(' ') && !is_case_only;
        Some((old_word, raw_cased, learned_new))
    }

    /// The commit of the last word, or of the one before it (`back` is 1), moved the space in front of that word by a
    /// letter. It goes back, and it stays there if the same keys come again (`by_user`).
    fn put_space_back(&mut self, back: usize, by_user: bool) -> Option<(String, String)> {
        let at = self.decoder.lattice.len().checked_sub(2 + back)?;
        let [first, second, later @ ..] = &mut self.decoder.lattice[at..] else { return None };
        // Not if the word before has become another one since.
        first.changed_from.as_ref()?;
        let words = |slots: &[LatticeSlot]| slots.iter().map(|s| s.committed.clone()).collect::<Vec<_>>().join(" ");
        let rest = words(later);
        let new = format!("{} {}", first.committed, second.committed);
        [*first, *second] = *second.apart.take()?;
        for slot in [&mut *first, &mut *second] {
            slot.user_locked = true;
            slot.changed_from = None;
        }
        let old = format!("{} {}", first.committed, second.committed);
        let keys = format!("{} {}", first.raw_literal, second.raw_literal);
        if back == 0 {
            // What is left is no word to learn.
            self.pending_obs = None;
            self.edited_obs = None;
            self.last_commit_active = false;
        } else if let Some(p) = &mut self.pending_obs {
            (p.prev1, p.prev2) = (Some(second.committed.clone()), Some(first.committed.clone()));
        }
        let skip = word_count(&rest);
        self.replace_in_sentence(&new, &old, skip);
        self.post(false);
        if by_user && !self.incognito {
            let before = self.decoder.preceding_words(skip + word_count(&old)).0;
            self.teach(&keys, &old, |brain| brain.record_anti_correction(&keys, &new, before.as_deref()));
            self.brain.stats.record_revert();
        }
        let with_rest = |words: String| if rest.is_empty() { words } else { format!("{words} {rest}") };
        Some((with_rest(new), with_rest(old)))
    }

    /// The user taught something about `typed`, by their own hand, and now `word` stands there. Never in private fields.
    fn teach(&mut self, typed: &str, word: &str, change: impl FnOnce(&mut PersonalBrain)) {
        if !self.incognito {
            if self.lessons.len() == MAX_LESSONS {
                self.lessons.remove(0);
            }
            self.newest_lesson += 1;
            self.lessons.push(Lesson { id: self.newest_lesson, before: self.brain.taught(typed), word: word.to_string() });
            change(&mut self.brain);
        }
    }

    /// The number of what the user taught last, which is what all calls that say so learn by the user's own hand.
    /// The numbers grow. 0 if there is nothing, or if anything else was learned since.
    pub fn newest_lesson(&self) -> u64 {
        self.lessons.last().map_or(0, |lesson| lesson.id)
    }

    /// The user takes back the [`Self::newest_lesson`]: their words, spellings and rejected corrections are exactly
    /// as they were before. Nothing happens if `id` is another one.
    pub fn take_back_learning(&mut self, id: u64) {
        let Some(Lesson { before, word, .. }) = self.lessons.pop_if(|lesson| lesson.id == id) else { return };
        // It does not stand there any more either.
        let is_gone = |obs: &mut PendingBrainObs| obs.word.eq_ignore_ascii_case(&word);
        self.pending_obs.take_if(is_gone);
        self.edited_obs.take_if(is_gone);
        self.brain.restore_taught(before);
    }

    /// How to learn `typed`. A capital that the keyboard added says nothing, so there the known casing counts.
    fn without_auto_capital(&self, typed: &str, by_hand: &str) -> String {
        if typed == by_hand {
            return typed.to_string();
        }
        let known = self.brain.canonical_override(typed).or_else(|| self.lexicon.lookup_alpha(&alpha_key(typed)).map(|f| f.1));
        known.filter(|word| word.eq_ignore_ascii_case(typed)).unwrap_or(by_hand).to_string()
    }

    /// `old` in front of the last `skip` words is now `new`. Either can be two words.
    fn replace_in_sentence(&mut self, old: &str, new: &str, skip: usize) {
        self.before.replace_last(old, new, skip);
        let words = &mut self.decoder.sentence_words;
        // It is empty once the sentence is over.
        if let Some(start) = words.len().checked_sub(skip + word_count(old)) {
            words.splice(start..start + word_count(old), new.split_whitespace().map(str::to_string));
        }
    }

    /// The word that the last commit changed is `restored_prev_word` again: the user took the change back
    /// (`by_user`), or it could not be made in the text. The word is not changed again, and it is learned as it
    /// is now. If that change was a moved space, the last word goes back as well, to what was typed.
    pub fn revert_retroactive_in_lattice(&mut self, restored_prev_word: &str, by_user: bool) {
        if self.decoder.lattice.last().is_some_and(|s| s.apart.is_some()) {
            self.put_space_back(0, by_user);
            return;
        }
        let [.., slot, last] = &mut self.decoder.lattice[..] else { return };
        let undone = std::mem::replace(&mut slot.committed, restored_prev_word.to_string());
        slot.user_locked = true;
        slot.changed_from = None;
        let raw = slot.raw_literal.clone();
        let skip = word_count(&last.committed);
        self.replace_in_sentence(&undone, restored_prev_word, skip);
        self.post(false);
        if let Some(p) = &mut self.pending_obs {
            p.prev1 = Some(restored_prev_word.to_string());
        }
        if let Some(p) = &mut self.edited_obs {
            p.word = restored_prev_word.to_string();
        }
        if by_user {
            let before = self.decoder.preceding_words(skip + 1).0;
            self.teach(&raw, restored_prev_word, |brain| brain.record_anti_correction(&raw, &undone, before.as_deref()));
        }
    }

    /// Check if arbitrary trigger (including symbols like `@@`) matches a personal snippet.
    pub fn expand_snippet_trigger(&self, trigger: &str) -> Option<String> {
        self.brain.expand_snippet(trigger).map(|s| s.to_string())
    }

    pub fn clear_snippets(&mut self) {
        self.brain.clear_snippets();
    }

    /// Learn an arbitrary word directly (e.g., Swipe Up on a word or from Settings).
    /// Blocked while `incognito == true` so private fields never persist words!
    pub fn learn_word_explicit(&mut self, word: &str) {
        let is_typed = !self.decoder.is_empty() && self.decoder.raw_literal(&self.spatial) == word;
        if is_typed && self.decoder.has_late_shift() && self.lexicon.lookup_alpha(&alpha_key(word)).is_some() {
            self.teach(word, word, |brain| brain.keep_capitals(word));
            return;
        }
        let by_hand = if is_typed { self.decoder.typed_by_hand(&self.spatial) } else { word.to_string() };
        self.learn_as_typed(word, &by_hand, None);
    }

    fn learn_as_typed(&mut self, typed: &str, by_hand: &str, rejected: Option<&str>) {
        let word = self.without_auto_capital(typed, by_hand);
        self.teach(typed, typed, |brain| brain.learn_word(&word, rejected, None));
    }

    /// The user wants `word` as it stands in the text and not `rejected`, which can be empty, but the engine no longer
    /// has it at hand. Without `is_by_hand` the keyboard made its first letter a capital, or all of them.
    pub fn learn_late(&mut self, word: &str, rejected: &str, is_by_hand: bool) {
        let is_upper = |c: &u8| c.is_ascii_uppercase();
        let two_capitals = word.as_bytes().split_at_checked(2).is_some_and(|(front, rest)| {
            front.iter().all(is_upper) && !rest.is_empty() && !rest.iter().any(is_upper)
        });
        if is_by_hand && two_capitals && self.lexicon.lookup_alpha(&alpha_key(word)).is_some_and(|f| f.1 != word) {
            // `THe` says nothing about `the`.
            self.teach(word, word, |brain| brain.keep_capitals(word));
            return;
        }
        let first = word.chars().next().map_or(0, char::len_utf8);
        let auto = if is_by_hand { 0 } else if has_lower(word) { first } else { word.len() };
        self.learn_as_typed(word, &format!("{}{}", word[..auto].to_ascii_lowercase(), &word[auto..]), Some(rejected));
    }

    /// `typed`, which can be two words, was not to become `rejected`. For when the engine no longer has it at hand.
    pub fn reject_late(&mut self, typed: &str, rejected: &str) {
        self.teach(typed, typed, |brain| brain.record_anti_correction(typed, rejected, None));
    }

    pub fn forget_word_explicit(&mut self, word: &str) -> bool {
        self.lessons.clear();
        self.brain.forget_word(word)
    }

    /// Whether `word` has a capital only because it begins a sentence. False if it is unknown: it can be a name.
    pub fn is_usually_lower_case(&self, word: &str) -> bool {
        let key = alpha_key(word.strip_suffix("'s").unwrap_or(word));
        let own = self.brain.learned_words.get(&key).map(|lw| lw.canonical.as_str());
        own.or_else(|| self.lexicon.lookup_alpha(&key).map(|found| found.1))
            .is_some_and(|usual| usual.starts_with(|c: char| c.is_lowercase()))
    }

    pub fn set_snippet(&mut self, trigger: &str, expansion: &str) {
        self.brain.set_snippet(trigger, expansion);
    }

    /// Notify lattice that the user just Swipe-Left deleted `deleted_word` (empty = pop unconditionally).
    /// Only pops `lattice.last()` if it actually matches the deleted word so deleting digits (`123`)
    /// or clipboard pastes never pops an unrelated earlier word out of the saved candidate lattice!
    pub fn on_word_deleted_matching(&mut self, deleted_word: &str) {
        self.note_deletion();
        self.decoder.sentence_boundary = false;
        let clean = deleted_word.trim_matches(|c: char| !c.is_ascii_alphabetic() && c != '\'');
        let matches_top = if deleted_word.is_empty() {
            true
        } else {
            !clean.is_empty()
                && self
                    .decoder
                    .lattice
                    .last()
                    .is_some_and(|s| s.committed.eq_ignore_ascii_case(clean))
        };
        if matches_top {
            let popped = self.decoder.lattice.pop();
            self.decoder.sentence_words.pop();
            if let Some(popped) = popped {
                let is_popped = |p: &mut PendingBrainObs| p.word.eq_ignore_ascii_case(&popped.committed);
                let on_hold = self.pending_obs.take_if(is_popped).or_else(|| self.edited_obs.take_if(is_popped));
                if let Some(obs) = on_hold.clone() {
                    self.taken_back = Some(TakenBack { obs, after: self.decoder.preceding_words(0).0 });
                }
                if self.deleted_slots.len() >= 10 {
                    self.deleted_slots.remove(0);
                }
                self.deleted_slots.push((popped, on_hold));
            }
        } else if let Some(slot) = self.decoder.lattice.last_mut() {
            // One half of a split (`in the`) is gone, the other is now an ordinary word before the cursor.
            let halves = slot.committed.split_once(' ').map(|(a, b)| (a.to_string(), b.to_string()));
            if let Some((first, _)) = halves.filter(|(_, last)| last.eq_ignore_ascii_case(clean)) {
                *slot = LatticeSlot::typed_text(&first);
                self.decoder.sentence_words.pop();
                let after = self.decoder.preceding_words(1).0;
                self.taken_back = self.pending_obs.take().map(|obs| TakenBack { obs, after });
            } else if !clean.is_empty() {
                self.pending_obs = None;
            }
        }
        self.before.remove_word(deleted_word);
        self.post(false);
        self.reactivate_last_slot();
    }

    pub fn on_word_deleted(&mut self) {
        self.on_word_deleted_matching("");
    }

    /// Notify lattice that a deleted word was restored (Swipe-Up undo delete), preserving its
    /// original saved autocorrect candidate list when available! It is learned if it survives.
    pub fn on_word_restored(&mut self, word: &str) {
        self.taken_back = None;
        let restored_slot = if self
            .deleted_slots
            .last()
            .is_some_and(|(s, _)| s.committed.eq_ignore_ascii_case(word))
        {
            let (slot, on_hold) = self.deleted_slots.pop().unwrap();
            self.pending_obs = on_hold;
            slot
        } else {
            let on_hold = self.deleted_slots.last_mut().and_then(|(_, obs)| obs.take());
            if let Some(obs) = on_hold {
                self.pending_obs = Some(PendingBrainObs {
                    word: word.to_string(),
                    raw_literal: word.to_string(),
                    typed_inner_capital: false,
                    typed_title_case: false,
                    swiped_from: None,
                    ..obs
                });
            }
            LatticeSlot::typed_text(word)
        };
        self.decoder.lattice.push(restored_slot);
        if self.decoder.lattice.len() > LATTICE_HISTORY {
            self.decoder.lattice.remove(0);
        }
        self.decoder.sentence_words.push(word.to_string());
        self.before.add_word(word);
        self.post(false);
        self.reactivate_last_slot();
    }

    pub fn debug_gaussians(&self) -> Vec<KeyGaussianDebug> {
        self.spatial.debug_gaussians()
    }

    pub fn stats_summary(&self) -> (usize, usize, usize, bool, u8) {
        (
            self.lexicon.word_count(),
            self.brain.learned_words.len(),
            self.brain.anti_corrections.len(),
            self.model.is_loaded(),
            self.spatial.posture.current as u8,
        )
    }
}
