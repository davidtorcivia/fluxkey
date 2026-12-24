//! Incremental per-tap spatial + cognitive beam search, automatic word splitting,
//! accidental-space merging, and 3-word continuous Viterbi lattice retroactive correction.

#[cfg(test)]
mod tests;

use std::collections::HashMap;

use crate::brain::{alpha_key, differs_in_first_case_only, has_inner_capital, PersonalBrain};
use crate::lexicon::{cognitive_sub_log_prob, Lexicon, FLAG_IS_WORD};
use crate::lm::HybridLanguageModel;
use crate::model_worker::ModelScores;
use crate::press::{self, Timing};
use crate::spatial::{SpatialModel, EVIDENCE_TEMPERATURE};
use crate::tap_lm::Capitals;
use crate::types::{idx_letter, letter_idx, AppCategory, Candidate, CommitAction, LetterCase, RetroactiveEdit, TapPoint};

// A* heuristic beam pruning keeps top high-frequency long words alive at width 72 (~25% leaner than 96!).
const BEAM_WIDTH: usize = 72;
const MAX_EDITS: u8 = 2;
pub const LATTICE_HISTORY: usize = 12;

// Tuned Bayesian fusion weights (also optimizable via `fluxkey-bench`).
const W_SPATIAL: f32 = 1.00;
const W_LM: f32 = 0.72;
const W_PERSONAL: f32 = 0.90;

/// Lowest prior for a word the user taught: once in about 3000 words, until their use says otherwise.
const TAUGHT_WORD_LP: f32 = -8.0;

/// Lowest prior for typing a word literally that was learned from use alone. It has to give way to a much
/// likelier word close by, because the user may only have overlooked their mistake.
const PICKED_UP_LITERAL_LP: f32 = -12.0;
/// For an unknown word that the user types again after deleting its correction.
const INSISTED_LITERAL_BONUS: f32 = 6.0;

const PENALTY_DELETION: f32 = -3.05;
const PENALTY_INSERTION_CLOSE: f32 = -2.55; // Genuine fat-finger double-tap (<0.55w & <=115ms).
const PENALTY_INSERTION_MED: f32 = -3.45; // Adjacent brush (<0.85w & <=185ms).
const PENALTY_INSERTION_FAR: f32 = -4.45; // Distinct key tap (prevents `theu`->`the`, `meeds`->`need`, `ys`->`a`!).
const PENALTY_TRANSPOSITION: f32 = -1.65;
/// A swap leaves both taps on the centre of a wrong key, a miss leaves one between two keys.
const SWAP_CLEAN_BONUS: f32 = 0.35;
const PENALTY_SPLIT_OMITTED_SPACE: f32 = -3.60;
const PENALTY_SPLIT_BOTTOM_ROW_CLIP: f32 = -2.55;
/// Extra when the pair has never been seen as neighbours.
const PENALTY_SPLIT_UNATTESTED: f32 = -1.0;
/// Extra when one half is only a prefix or suffix (`de motivated`, `governor ship`).
const PENALTY_SPLIT_AFFIX: f32 = -6.0;
/// Extra, on clean taps, when the unsplit string is a lexicon word.
const PENALTY_SPLIT_KNOWN_WORD: f32 = -4.0;
/// Extra for taking a letter for a spacebar clip, per key height that it lies above the row's lower edge.
const PENALTY_CLIP_ABOVE_EDGE: f32 = -4.0;
/// A missed space on top of missed keys is less likely than either alone.
const SPLIT_SLIP_FACTOR: f32 = 1.5;
const RETROACTIVE_MARGIN: f32 = 3.10;
/// How much likelier than two known words as typed the same letters have to be with the space one letter further on.
const SPACE_MARGIN: f32 = 4.0;
/// How likely they have to be if nobody knows one of the words as typed: if the space came together with the letter
/// on its wrong side, and if it did not. The margins are over what would become of the words otherwise.
const UNKNOWN_PAIR_LP: f32 = -26.0;
const UNKNOWN_PAIR_MARGIN: f32 = -3.0;
const SLOW_PAIR_LP: f32 = -13.0;
const SLOW_PAIR_MARGIN: f32 = 5.0;
/// Rarer than this, two capitals and an ending are initials (`IDs`) and not a word (`HIs`).
const INITIALS_LP: f32 = -11.0;
/// For `was ill` and `has its`, which only the next word tells from `was I'll` and `has it's`.
const RETROACTIVE_MARGIN_AFTER_VERB: f32 = 1.3;

// With the scores of the language model, `W_LM * ngram` becomes `W_NGRAM * ngram + W_NEXT * next`. Fitted on
// simulated typing, where the optimum is flat.
const W_NGRAM: f32 = 0.36;
const W_NEXT: f32 = 0.30;
/// The model is asked about a word if the best candidate leads by less than this, and then about those that are
/// no further behind.
const CLOSE: f32 = 2.5;
/// How many candidates it is asked about. What was typed literally is added.
const CHOICES: usize = 4;
/// It is asked to correct the word before by candidates that were at most this far behind.
const CLOSE_BEFORE: f32 = 2.0;
/// What takes the place of `RETROACTIVE_MARGIN` if the model compares.
const MODEL_MARGIN: f32 = 2.0;

/// Prior (log-prob) that a string outside the lexicon was typed on purpose, by its number of letters,
/// given taps that leave no doubt about the keys. Short strings are mostly abbreviations and names,
/// and nearly every one of them is a cheap edit away from some very common word. Fitted on clean taps
/// so that unknown words and misspellings of known ones are misjudged equally often.
const LITERAL_LP: [f32; 11] =
    [-20.5, -6.9, -9.7, -10.4, -13.9, -15.3, -16.6, -17.5, -18.2, -18.6, -18.6];
const LITERAL_LP_LONG: f32 = -19.8;
/// Unknown strings are never trusted less than this.
const LITERAL_LP_FLOOR: f32 = -20.5;
/// How much of the prior one nat of doubt about the keys takes away.
const LITERAL_DOUBT_WEIGHT: f32 = 3.0;
/// Derived forms of rare stems can be this improbable. Many rare stems are misspellings themselves.
const MORPH_LP_FLOOR: f32 = -16.5;
/// Language model corrections for `on it's`, `of we're`, for `was I'll` and `has it's`, and for `your I'd`, `he let's`.
const CLAUSE_AFTER_PREPOSITION: f32 = -2.0;
const I_LL_AFTER_BE: f32 = -5.5;
const IT_S_AFTER_HAVE: f32 = -2.0;
const CLAUSE_INSIDE_PHRASE: f32 = -6.0;

/// One active hypothesis inside the incremental per-tap beam.
#[derive(Debug, Clone)]
struct BeamState {
    node: u32,
    spatial_score: f32,
    /// Cached A* upper bound `spatial_score + W_LM * max_subtree_lp(node)` computed once before pruning.
    f_score: f32,
    edits: u8,
    /// Number of purely cognitive (non-spatial) substitutions consumed on this path.
    /// Capped at 1 so short exact words (`etc`) can never have 2+ distant letters replaced (`its`)!
    cog_subs: u8,
    /// Pending lookahead transposition: `(trie_next_ch, expected_tap2_ch)`.
    /// When user swaps `(a, b)` for target `(b, a)`, tap 1 matched `a` while stepping trie `b`;
    /// tap 2 steps trie `a` (`trie_next_ch`) and scores tap 2 against `b` (`expected_tap2_ch`)!
    pending_transpose: Option<(u8, u8)>,
}

/// Snapshot of a committed word slot inside the sliding 3-word Viterbi lattice.
#[derive(Debug, Clone)]
pub struct LatticeSlot {
    pub committed: String,
    pub raw_literal: String,
    /// The same without automatic capitals.
    pub by_hand: String,
    pub taps: Vec<TapPoint>,
    pub candidates: Vec<Candidate>,
    /// True if user manually chose this word via Swipe-Up or Swipe-Down (locks against retroactive edits).
    pub user_locked: bool,
    /// What stood here before the commit of the next word changed it.
    pub changed_from: Option<String>,
    /// When the space after it came.
    pub ended_ms: u64,
    /// The space before it was moved by one letter when it was committed, which changed the word before too. These
    /// are the two words as they were, and from then on the new ones count as typed: neither goes back alone.
    pub apart: Option<Box<[LatticeSlot; 2]>>,
    /// The keyboard took away a second capital that only came from letting go of Shift too late.
    pub late_shift: bool,
}

impl LatticeSlot {
    /// A word of the surrounding text whose taps are not known.
    pub fn typed_text(word: &str) -> Self {
        Self {
            committed: word.to_string(),
            raw_literal: word.to_string(),
            by_hand: word.to_string(),
            taps: Vec::new(),
            candidates: Vec::new(),
            user_locked: true,
            changed_from: None,
            ended_ms: 0,
            apart: None,
            late_shift: false,
        }
    }

    fn count_as_typed(&mut self) {
        let has_auto_capital = self.by_hand != self.raw_literal;
        self.raw_literal = self.committed.clone();
        self.by_hand = if has_auto_capital { self.committed.to_ascii_lowercase() } else { self.committed.clone() };
        self.late_shift = false;
    }

    /// Whether the keyboard, or the user with its help, turned the typed letters into something else.
    pub(crate) fn is_changed(&self) -> bool {
        !self.taps.is_empty()
            && (!self.committed.eq_ignore_ascii_case(&self.raw_literal)
                || self.late_shift && self.committed != self.raw_literal)
    }

    /// The candidate that was taken, if the next word may still change that.
    fn replaceable(&self) -> Option<&Candidate> {
        if self.user_locked || self.candidates.len() < 2 || self.committed.contains(' ') {
            return None;
        }
        self.candidates.iter().find(|c| c.word.eq_ignore_ascii_case(&self.committed))
    }

    /// What could stand in place of `now`.
    fn others<'a>(&'a self, now: &'a Candidate) -> impl Iterator<Item = &'a Candidate> {
        self.candidates.iter().take(CHOICES).filter(|c| {
            !c.word.eq_ignore_ascii_case(&self.committed)
                && !c.is_split
                && !c.word.contains(' ')
                && c.spatial_score >= now.spatial_score - 2.5
        })
    }
}

/// Whether the language model compares `other` with `now` once the next word is there. It never brings in a
/// word that nobody knows.
fn is_close_before(other: &Candidate, now: &Candidate, lexicon: &Lexicon, brain: &PersonalBrain) -> bool {
    let alpha = alpha_key(&other.word);
    other.score > now.score - CLOSE_BEFORE
        && (lexicon.lookup_alpha(&alpha).is_some()
            || brain.learned_words.contains_key(&alpha)
            || morphological_log_prob(&alpha, lexicon, brain).is_some())
}

/// The casing of a whole word as it was typed.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum WordCase {
    Lower,
    /// Only the first letter is a capital.
    Title,
    Upper,
    /// Capitals inside the word (`iPhone`, `McDonald`, `PDFs`). Nobody types those by accident, so the
    /// word stays exactly as it is.
    Mixed,
}

/// What `WordDecoder::weigh` found.
struct Weighed {
    /// Best first.
    candidates: Vec<Candidate>,
    /// The literal reading in lower case, and its letters alone.
    raw_literal: String,
    raw_alpha: String,
    has_explicit_apos: bool,
    raw_spatial: f32,
    /// 1 if every tap is close to the middle of its key, 0 if they are all over the place.
    tap_cleanliness: f32,
    raw_is_known: bool,
    /// The literal reading is a word itself, not only one without its apostrophe.
    raw_is_word: bool,
    /// The literal reading was only learned from use.
    picked_up: bool,
    /// The literal reading is a regular form of a known word.
    is_derived: bool,
}

impl Weighed {
    /// The candidates the language model has to decide between, by index. None if the first one leads clearly.
    fn close_ones(&self) -> Vec<usize> {
        let [first, second, ..] = &self.candidates[..] else { return Vec::new() };
        if first.score - second.score >= CLOSE {
            return Vec::new();
        }
        let floor = first.score - CLOSE;
        let is_literal = |c: &Candidate| {
            !c.is_split
                && (c.word.eq_ignore_ascii_case(&self.raw_literal)
                    || !self.has_explicit_apos && same_alpha_ignoring_apos(&c.word, &self.raw_alpha))
        };
        let all = self.candidates.iter().enumerate();
        all.filter(|(i, c)| *i < CHOICES && c.score > floor || is_literal(c)).map(|(i, _)| i).collect()
    }
}

/// Core incremental decoder + 3-word Viterbi lattice.
#[derive(Debug, Clone)]
pub struct WordDecoder {
    taps: Vec<TapPoint>,
    /// Per tap: log-probability that the key it hit is the one it aimed for.
    key_certainty: Vec<f32>,
    /// Per tap: the case the letter was typed in.
    letter_cases: Vec<LetterCase>,
    /// How many of the first letters were already in the text when the word was picked up again.
    seeded: usize,
    seeded_letters: Vec<u8>,
    /// Letter-index positions where user explicitly typed `'` mid-word (e.g., `don't` -> `[3]`).
    apostrophe_positions: Vec<usize>,
    beam: Vec<BeamState>,
    /// The beam without the last key, to go on from if it turns out that that one was the extra one.
    before_last: Vec<BeamState>,
    /// Changes whenever the word being typed does.
    pub(crate) revision: u64,
    /// Sliding history of the last 12 committed word slots for merges, retroactive fixes,
    /// and preserving Swipe-Down/Swipe-Up autocorrect options when deleting/going back!
    pub lattice: Vec<LatticeSlot>,
    /// The user took back a correction of the word being typed and typed the same keys again.
    pub(crate) insisted: bool,
    /// The same, but the keyboard had only changed the case of the letters.
    pub(crate) keeps_case: bool,
    /// The word as it was typed, if Shift was let go too late. From then on it counts as typed with one capital.
    late_shift: Option<String>,
    /// The words of the current sentence, up to 32.
    pub sentence_words: Vec<String>,
    /// True immediately after sentence-ending punctuation (`.`, `!`, `?`): suppresses cross-sentence
    /// LM prev1/prev2, merges, and retroactive edits while keeping `lattice` intact for undo/backtrack!
    pub sentence_boundary: bool,
    /// Something other than a space (a comma, a number, an emoji) stands between the last word and the next.
    pub after_symbol: bool,
    /// What the model had to do with the last commit.
    pub consulted: Consulted,
}

/// Questions to the language model at one commit, and whether they were answered in time.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct Consulted {
    /// How many candidates for the word it had to compare, and whether it was done with that.
    pub words: usize,
    pub settled: bool,
    /// The same for the word before. Those that are not `before_scored` were left to the n-grams.
    pub before: usize,
    pub before_scored: usize,
}

impl Default for WordDecoder {
    fn default() -> Self {
        Self::new()
    }
}

impl WordDecoder {
    pub fn new() -> Self {
        Self {
            taps: Vec::with_capacity(24),
            key_certainty: Vec::with_capacity(24),
            letter_cases: Vec::with_capacity(24),
            seeded: 0,
            seeded_letters: Vec::new(),
            apostrophe_positions: Vec::with_capacity(2),
            beam: vec![BeamState {
                node: 0,
                spatial_score: 0.0,
                f_score: 0.0,
                edits: 0,
                cog_subs: 0,
                pending_transpose: None,
            }],
            before_last: Vec::new(),
            revision: 0,
            lattice: Vec::with_capacity(LATTICE_HISTORY),
            insisted: false,
            keeps_case: false,
            late_shift: None,
            sentence_words: Vec::with_capacity(32),
            sentence_boundary: false,
            after_symbol: false,
            consulted: Consulted::default(),
        }
    }

    pub fn is_empty(&self) -> bool {
        self.taps.is_empty() && self.apostrophe_positions.is_empty()
    }

    pub fn taps(&self) -> &[TapPoint] {
        &self.taps
    }

    pub fn clear_current_word(&mut self) {
        self.revision += u64::from(!self.is_empty());
        self.taps.clear();
        self.key_certainty.clear();
        self.letter_cases.clear();
        self.seeded = 0;
        self.seeded_letters.clear();
        self.apostrophe_positions.clear();
        self.before_last.clear();
        self.beam.clear();
        self.beam.push(BeamState {
            node: 0,
            spatial_score: 0.0,
            f_score: 0.0,
            edits: 0,
            cog_subs: 0,
            pending_transpose: None,
        });
    }

    pub fn reset_sentence(&mut self) {
        self.clear_current_word();
        self.sentence_words.clear();
        self.sentence_boundary = true;
        self.after_symbol = false;
    }

    /// `(previous word, the one before it)` within the current sentence, ignoring its last `skip` words.
    pub fn preceding_words(&self, skip: usize) -> (Option<String>, Option<String>) {
        if self.sentence_boundary {
            return (None, None);
        }
        if self.sentence_words.is_empty() {
            // Only after deleting back across a sentence end.
            let mut slots = self.lattice.iter().rev().skip(skip).map(|s| s.committed.clone());
            return (slots.next(), slots.next());
        }
        let mut words = self.sentence_words.iter().rev().skip(skip).cloned();
        (words.next(), words.next())
    }

    /// Record an explicit mid-word apostrophe (e.g. `don` + `'` + `t` -> `don't`).
    pub fn push_apostrophe(&mut self) {
        let pos = self.taps.len();
        if pos > 0
            && self.apostrophe_positions.len() < 4
            && self.apostrophe_positions.last() != Some(&pos)
        {
            self.apostrophe_positions.push(pos);
            self.revision += 1;
        }
    }

    fn letter_case(&self, i: usize) -> LetterCase {
        self.letter_cases.get(i).copied().unwrap_or_default()
    }

    fn word_case(&self) -> WordCase {
        let upper = |i: &usize| self.letter_case(*i).is_upper();
        let n = self.taps.len();
        match (0..n).filter(upper).count() {
            0 => WordCase::Lower,
            1 if upper(&0) => WordCase::Title,
            count if count == n => WordCase::Upper,
            _ => WordCase::Mixed,
        }
    }

    /// Whether the word has capitals inside that were typed just now, not only found in the text.
    pub(crate) fn has_typed_inner_capital(&self) -> bool {
        self.word_case() == WordCase::Mixed
            && (self.seeded.max(1)..self.taps.len()).any(|i| self.letter_case(i) == LetterCase::Shift)
    }

    /// Whether the user made the first letter, and only that, a capital.
    pub(crate) fn has_typed_title_case(&self) -> bool {
        self.word_case() == WordCase::Title && self.letter_case(0) == LetterCase::Shift
    }

    /// On real keys, Shift always means a capital. In the middle of a sentence that is mostly a name. It says nothing if
    /// the user writes everything in capitals.
    fn is_shifted_on_purpose(&self) -> bool {
        let shouts = |word: &str| word.len() > 1 && !word.contains(|c: char| c.is_ascii_lowercase());
        all_pressed(&self.taps)
            && self.letter_case(0) == LetterCase::Shift
            && !self.sentence_boundary
            && match self.word_case() {
                WordCase::Title => !self.sentence_words.is_empty() && !self.after_symbol,
                WordCase::Upper => self.lattice.last().is_some_and(|s| !shouts(&s.raw_literal)),
                _ => false,
            }
    }

    fn starts_with_auto_capital(&self) -> bool {
        self.letter_case(0) == LetterCase::Auto
    }

    pub(crate) fn has_auto_capital(&self) -> bool {
        (0..self.taps.len()).any(|i| self.letter_case(i) == LetterCase::Auto)
    }

    /// The word as it was typed, without the capitals that the keyboard added.
    pub(crate) fn typed_by_hand(&self, spatial: &SpatialModel) -> String {
        let mut letter = 0;
        let by_hand = |c: char| {
            let auto = c != '\'' && {
                letter += 1;
                self.letter_case(letter - 1) == LetterCase::Auto
            };
            if auto { c.to_ascii_lowercase() } else { c }
        };
        self.raw_literal(spatial).chars().map(by_hand).collect()
    }

    /// What a word with capitals inside is committed as: exactly `typed`, unless only the automatic
    /// capital at a sentence start sets it apart from its known spelling (`IPhone`).
    fn mixed_case_spelling(&self, typed: &str, lexicon: &Lexicon, brain: &PersonalBrain) -> String {
        let alpha = alpha_key(typed);
        let known = brain.canonical_override(typed).or_else(|| lexicon.lookup_alpha(&alpha).map(|found| found.1));
        match known {
            Some(word) if self.starts_with_auto_capital() && differs_in_first_case_only(word, typed) => word.to_string(),
            _ => typed.to_string(),
        }
    }

    /// Nearest-key literal string for the currently typed taps, in the case they were typed in,
    /// preserving explicit apostrophes.
    pub fn raw_literal(&self, spatial: &SpatialModel) -> String {
        let mut out = String::with_capacity(self.taps.len() + self.apostrophe_positions.len());
        let mut apos_idx = 0usize;
        for (i, &t) in self.taps.iter().enumerate() {
            while apos_idx < self.apostrophe_positions.len()
                && self.apostrophe_positions[apos_idx] == i
            {
                out.push('\'');
                apos_idx += 1;
            }
            let ch = spatial.nearest_char(t);
            out.push(if self.letter_case(i).is_upper() { ch.to_ascii_uppercase() } else { ch });
        }
        while apos_idx < self.apostrophe_positions.len()
            && self.apostrophe_positions[apos_idx] == self.taps.len()
        {
            out.push('\'');
            apos_idx += 1;
        }
        out
    }

    /// Capitals the user typed. One that the keyboard added at a sentence start says nothing about the word.
    pub fn typed_capitals(&self) -> Capitals {
        match self.word_case() {
            WordCase::Upper => Capitals::All,
            WordCase::Title if !self.starts_with_auto_capital() => Capitals::First,
            _ => Capitals::Any,
        }
    }

    /// Seed decoder state from an existing prefix right before the cursor (e.g., user backspaced
    /// into `"hello "` -> `"hel|"` or `"don't "` -> `"don'|"` and continues typing as ONE word!).
    pub fn seed_prefix(
        &mut self,
        prefix: &str,
        spatial: &SpatialModel,
        lexicon: &Lexicon,
        now_ms: u64,
    ) {
        self.clear_current_word();
        for (i, ch) in prefix.chars().enumerate() {
            if ch == '\'' {
                self.push_apostrophe();
            } else if let Some(idx) = letter_idx(ch) {
                let g = spatial.layout[idx];
                let (dx, dy) = spatial.drift_for_key(idx);
                self.push_letter(
                    TapPoint::simple(
                        g.x + dx,
                        g.y + dy,
                        now_ms.saturating_sub((prefix.len().saturating_sub(i) as u64) * 50),
                    ),
                    if ch.is_ascii_uppercase() { LetterCase::Shift } else { LetterCase::Lower },
                    spatial,
                    lexicon,
                );
            }
        }
        self.seeded = self.taps.len();
        self.seeded_letters = prefix.chars().filter_map(letter_idx).map(|k| k as u8).collect();
    }

    /// The word goes on with a real key. The letters it was picked up with are certain then: they are in the
    /// text, and nobody touched the glass for them.
    fn take_seed_as_presses(&mut self, now_ms: u64, spatial: &SpatialModel, lexicon: &Lexicon) {
        // Far enough apart that no two of them look like one slip.
        const APART_MS: u64 = 200;
        let n = self.seeded.min(self.seeded_letters.len());
        if self.taps[..n].iter().all(|t| t.press.is_some()) {
            return;
        }
        for (i, tap) in self.taps[..n].iter_mut().enumerate() {
            let at = now_ms.saturating_sub((n - i) as u64 * APART_MS);
            if let Some(press) = TapPoint::press(idx_letter(self.seeded_letters[i] as usize), at, false) {
                *tap = press;
            }
        }
        self.replay_taps(spatial, lexicon);
    }

    /// Pop the last character (apostrophe or tap) mid-word and rebuild incremental beam cleanly.
    pub fn pop_tap(&mut self, spatial: &SpatialModel, lexicon: &Lexicon) {
        if self.apostrophe_positions.last() == Some(&self.taps.len()) {
            self.apostrophe_positions.pop();
            self.revision += 1;
            return;
        }
        if self.taps.pop().is_none() {
            return;
        }
        self.revision += 1;
        let new_len = self.taps.len();
        self.apostrophe_positions.retain(|&p| p <= new_len);
        self.letter_cases.truncate(new_len);
        self.replay_taps(spatial, lexicon);
    }

    /// Rebuild the beam from the taps of the current word.
    fn replay_taps(&mut self, spatial: &SpatialModel, lexicon: &Lexicon) {
        let taps = std::mem::take(&mut self.taps);
        let apostrophes = std::mem::take(&mut self.apostrophe_positions);
        let cases = std::mem::take(&mut self.letter_cases);
        let seeded = self.seeded.min(taps.len());
        let seeded_letters = std::mem::take(&mut self.seeded_letters);
        self.clear_current_word();
        for tap in taps {
            self.push_tap(tap, spatial, lexicon);
        }
        self.apostrophe_positions = apostrophes;
        self.letter_cases = cases;
        self.seeded = seeded;
        self.seeded_letters = seeded_letters;
    }

    /// Rebuild the active mid-word beam against a newly installed `Lexicon` (e.g., when background
    /// off-lock asset loading swaps `Lexicon::built_in_minimal()` for the full 47k trie mid-word!).
    pub fn rebuild_beam(
        &mut self,
        spatial: &SpatialModel,
        lexicon: &Lexicon,
    ) {
        if self.taps.is_empty() {
            self.clear_current_word();
            return;
        }
        self.replay_taps(spatial, lexicon);
    }

    /// Add a letter and the case it was typed in.
    pub fn push_letter(
        &mut self,
        tap: TapPoint,
        case: LetterCase,
        spatial: &SpatialModel,
        lexicon: &Lexicon,
    ) {
        if tap.press.is_some() {
            self.take_seed_as_presses(tap.timestamp_ms, spatial, lexicon);
        }
        self.push_tap(tap, spatial, lexicon);
        // An overlong word does not take any more taps.
        if self.taps.len() > self.letter_cases.len() {
            self.letter_cases.push(case);
        }
    }

    /// Advance the A* heuristic spatial + cognitive beam by 1 tap (`< 0.15 ms`).
    fn push_tap(
        &mut self,
        tap: TapPoint,
        spatial: &SpatialModel,
        lexicon: &Lexicon,
    ) {
        // Bound max taps per word to prevent O(N^2) slowdown on key-mashing.
        if self.taps.len() >= 32 {
            return;
        }
        let prev_tap = self.taps.last().copied();
        let timing = tap.press.map(|p| Timing::new(&tap, p, prev_tap.as_ref()));
        self.taps.push(tap);
        self.revision += 1;

        // Precompute co-articulation-aware spatial log-likelihoods for all 26 letters once for this tap.
        let mut key_lp = [0.0_f32; 26];
        let mut ranked_keys: [(usize, f32); 26] = [(0, 0.0); 26];
        for k in 0..26 {
            let lp = spatial.key_log_prob_with_prev(tap, k, prev_tap);
            key_lp[k] = lp;
            ranked_keys[k] = (k, lp);
        }
        ranked_keys.sort_by(|a, b| b.1.total_cmp(&a.1));
        let nearest_k = ranked_keys[0].0;
        // The key scores are flattened; the odds of having hit the wrong key are not.
        let others: f32 = ranked_keys[1..]
            .iter()
            .map(|&(_, lp)| ((lp - ranked_keys[0].1) * EVIDENCE_TEMPERATURE).exp())
            .sum();
        let certainty = if timing.is_some() { 0.0 } else { -others.ln_1p() };
        self.key_certainty.push(certainty);
        let swap_penalty = match timing {
            // Its slow part comes with the next key.
            Some(_) => press::SWAP,
            None => PENALTY_TRANSPOSITION + SWAP_CLEAN_BONUS * (12.0 * certainty).exp(),
        };
        let late_swap = timing.map_or(0.0, |t| t.late_swap);

        // Top 8 spatially plausible keys + cognitive/phonetic confusions of nearest key.
        // Tuple: `(key_idx, log_prob, is_pure_cognitive_sub)`.
        let mut active_keys: Vec<(usize, f32, bool)> = Vec::with_capacity(16);
        for &(k, lp) in ranked_keys.iter().take(8).filter(|r| timing.is_none() || r.1 > press::FAR) {
            active_keys.push((k, lp, false));
        }
        // A missed key and a letter that never came in one go is more than a press can prove.
        let near_keys = if timing.is_some() { 1 } else { 4 };
        for k in 0..26 {
            if let Some(cog_lp) = cognitive_sub_log_prob(nearest_k, k) {
                let is_cog_only = k != nearest_k && cog_lp > key_lp[k] + 1.25;
                if let Some(existing) = active_keys.iter_mut().find(|x| x.0 == k) {
                    if cog_lp > existing.1 {
                        existing.1 = cog_lp;
                        existing.2 = is_cog_only;
                    }
                } else {
                    active_keys.push((k, cog_lp, is_cog_only));
                }
            }
        }

        // Position + velocity-aware insertion penalty: only grant the fat-finger double-tap
        // discount when the tap is BOTH spatially tight and temporally rapid!
        let ins_penalty = if let Some(timing) = timing {
            timing.extra
        } else if let Some(pt) = prev_tap.filter(|t| t.press.is_none()) {
            let dx = (tap.x - pt.x) / 0.10;
            let dy = (tap.y - pt.y) / 0.33;
            let dist = (dx * dx + dy * dy).sqrt();
            let dt = tap.timestamp_ms.saturating_sub(pt.timestamp_ms);
            if dist < 0.55 && dt <= 115 {
                PENALTY_INSERTION_CLOSE
            } else if dist < 0.85 && dt <= 185 {
                PENALTY_INSERTION_MED
            } else {
                PENALTY_INSERTION_FAR
            }
        } else {
            PENALTY_INSERTION_FAR
        };

        let mut next_beam: Vec<BeamState> = Vec::with_capacity(BEAM_WIDTH * 4);

        // The key before came along with this one: go on as if it had not been there.
        if timing.is_some_and(|t| t.is_roll) {
            for st in self.before_last.iter().filter(|st| st.edits < MAX_EDITS && st.pending_transpose.is_none()) {
                if let Some(child) = lexicon.step(st.node, nearest_k as u8) {
                    next_beam.push(BeamState {
                        node: child,
                        spatial_score: st.spatial_score + press::ROLL,
                        edits: st.edits + 1,
                        ..st.clone()
                    });
                }
            }
        }

        for st in &self.beam {
            // Case 0: Complete a pending adjacent transposition!
            // Trie advances via `trie_next_ch` (`a`), while tap 2 is scored against `expected_tap2_ch` (`b`).
            if let Some((trie_next_ch, expected_tap2_ch)) = st.pending_transpose {
                if let Some(child) = lexicon.step(st.node, trie_next_ch) {
                    let lp = key_lp[expected_tap2_ch as usize].max(
                        cognitive_sub_log_prob(nearest_k, expected_tap2_ch as usize)
                            .unwrap_or(-12.0),
                    );
                    next_beam.push(BeamState {
                        node: child,
                        spatial_score: st.spatial_score + lp + late_swap,
                        f_score: 0.0,
                        edits: st.edits,
                        cog_subs: st.cog_subs,
                        pending_transpose: None,
                    });
                }
                continue;
            }

            // Case 1: Normal / spatial-miss / cognitive substitution step.
            for &(k, lp, is_cog_only) in &active_keys {
                if is_cog_only && (st.cog_subs >= 1 || st.edits >= MAX_EDITS) {
                    continue;
                }
                if let Some(child) = lexicon.step(st.node, k as u8) {
                    next_beam.push(BeamState {
                        node: child,
                        spatial_score: st.spatial_score + lp,
                        f_score: 0.0,
                        edits: if is_cog_only { st.edits + 1 } else { st.edits },
                        cog_subs: if is_cog_only { st.cog_subs + 1 } else { st.cog_subs },
                        pending_transpose: None,
                    });
                }
            }

            if st.edits < MAX_EDITS {
                // Case 2: Fat-finger insertion (skip consuming a trie letter).
                next_beam.push(BeamState {
                    node: st.node,
                    spatial_score: st.spatial_score + ins_penalty,
                    f_score: 0.0,
                    edits: st.edits + 1,
                    cog_subs: st.cog_subs,
                    pending_transpose: None,
                });

                // Case 3: Omitted-key deletion (advance 1 trie letter, then match current tap!).
                let node_info = lexicon.node(st.node as usize);
                let c_start = node_info.first_child as usize;
                let c_end = c_start + node_info.num_children as usize;
                for ci in c_start..c_end {
                    let skipped_node = ci as u32;
                    let skipped_ch = lexicon.node(ci).ch as usize;
                    let del_pen = if timing.is_some() {
                        press::MISSING
                    } else if skipped_ch == nearest_k {
                        PENALTY_DELETION * 0.72
                    } else {
                        PENALTY_DELETION
                    };
                    for &(k, lp, is_cog_only) in active_keys.iter().take(near_keys) {
                        if is_cog_only {
                            continue;
                        }
                        if let Some(grandchild) = lexicon.step(skipped_node, k as u8) {
                            next_beam.push(BeamState {
                                node: grandchild,
                                spatial_score: st.spatial_score + del_pen + lp,
                                f_score: 0.0,
                                edits: st.edits + 1,
                                cog_subs: st.cog_subs,
                                pending_transpose: None,
                            });
                        }
                    }

                    // Case 4: Initiate adjacent transposition (`sned`->`send`, `wrod`->`word`, `tiem`->`time`).
                    // User tapped `a` (`nearest_k`) when target expects `b` (`skipped_ch`) then `a`.
                    if lexicon.step(skipped_node, nearest_k as u8).is_some()
                        && skipped_ch != nearest_k
                    {
                        next_beam.push(BeamState {
                            node: skipped_node,
                            spatial_score: st.spatial_score
                                + key_lp[nearest_k]
                                + swap_penalty,
                            f_score: 0.0,
                            edits: st.edits + 1,
                            cog_subs: st.cog_subs,
                            pending_transpose: Some((nearest_k as u8, skipped_ch as u8)),
                        });
                    }
                }
            }
        }

        // Deduplicate by `(node, pending_transpose)` keeping highest spatial score, then compute
        // A* admissible upper bound `f_score = spatial_score + W_LM * max_subtree_lp(node)` ONCE
        // per unique state and O(N) partition to `BEAM_WIDTH`!
        next_beam.sort_unstable_by(|a, b| {
            a.node
                .cmp(&b.node)
                .then_with(|| a.pending_transpose.cmp(&b.pending_transpose))
                .then_with(|| b.spatial_score.total_cmp(&a.spatial_score))
        });
        next_beam.dedup_by(|a, b| a.node == b.node && a.pending_transpose == b.pending_transpose);
        for st in &mut next_beam {
            // Mild A* upper-bound guidance (0.20 weight) favors viable English subtrees without
            // letting shallow 2-edit prefixes (`root`/`a`/`the`/`you`) evict deep exact words!
            st.f_score = st.spatial_score + 0.20 * lexicon.max_subtree_lp(st.node);
        }
        if next_beam.len() > BEAM_WIDTH {
            next_beam.select_nth_unstable_by(BEAM_WIDTH, |a, b| b.f_score.total_cmp(&a.f_score));
            next_beam.truncate(BEAM_WIDTH);
        }
        next_beam.sort_unstable_by(|a, b| b.f_score.total_cmp(&a.f_score));
        self.before_last = std::mem::replace(&mut self.beam, next_beam);
    }

    /// Quick live preview candidate while user is still mid-word (zero mutation).
    pub fn peek_top_word(&self, spatial: &SpatialModel, lexicon: &Lexicon) -> String {
        if self.taps.is_empty() {
            return String::new();
        }
        let raw = self.raw_literal(spatial).to_ascii_lowercase();
        let known = lexicon.everyday_of_len(self.taps.len()).iter().find(|e| e.alpha == raw);
        let (literal, literal_lp) = match known {
            Some(e) => (e.word, e.lp),
            None => (raw.as_str(), self.literal_log_prob()),
        };
        let mut best = Some((literal, W_LM * literal_lp));
        for st in self.beam.iter().take(24) {
            if st.pending_transpose.is_some() {
                continue;
            }
            let n = lexicon.node(st.node as usize);
            if (n.flags & FLAG_IS_WORD) != 0 {
                let wid = n.word_id as usize;
                let s = st.spatial_score + W_LM * lexicon.word_lp(wid);
                if best.map(|b| s > b.1).unwrap_or(true) {
                    best = Some((lexicon.word(wid), s));
                }
            }
        }
        best.map(|b| b.0.to_string()).unwrap_or(raw)
    }

    /// How likely the keys, taken at face value, are a word the lexicon does not know rather than a
    /// slip or a misspelling.
    fn literal_log_prob(&self) -> f32 {
        let clean = LITERAL_LP.get(self.taps.len()).copied().unwrap_or(LITERAL_LP_LONG);
        let certainty: f32 = self.key_certainty.iter().sum();
        (clean + LITERAL_DOUBT_WEIGHT * certainty).max(LITERAL_LP_FLOOR)
    }

    /// Collects all candidates for the word being typed and scores them: everything that is decided from
    /// the taps, the lexicon, the n-grams and the user's habits. Changes nothing, so it can also be asked
    /// while the user is still typing. There must be taps.
    fn weigh(
        &self,
        spatial: &SpatialModel,
        lexicon: &Lexicon,
        lm: &HybridLanguageModel,
        brain: &PersonalBrain,
        app: AppCategory,
        now_ms: u64,
    ) -> Weighed {
        let taps = &self.taps[..];
        let raw_literal = self.raw_literal(spatial).to_ascii_lowercase();
        let (prev1, prev2) = self.preceding_words(0);
        // A comma or anything else in between starts a new clause, which says little about habits either.
        let (clause_prev1, clause_prev2) =
            if self.after_symbol { (None, None) } else { (prev1.as_deref(), prev2.as_deref()) };
        // 1. Gather single-word candidates from the already-computed incremental beam!
        // Map `word -> (spatial_score, unigram_lp, is_split, is_learned)`.
        let mut pool: HashMap<String, (f32, f32, bool, bool)> = HashMap::with_capacity(48);

        let missing = if taps.last().is_some_and(|t| t.press.is_some()) { press::MISSING } else { PENALTY_DELETION };
        for st in &self.beam {
            if st.pending_transpose.is_some() {
                continue;
            }
            let n = lexicon.node(st.node as usize);
            if (n.flags & FLAG_IS_WORD) != 0 {
                let wid = n.word_id as usize;
                let w = lexicon.word(wid);
                let lp = lexicon.word_lp(wid);
                insert_best(&mut pool, w.to_string(), st.spatial_score, lp, false, false);

                // Expand ambiguous apostrophe variants (`its` -> `it's`, `were` -> `we're`, etc.).
                let alpha: String = w
                    .chars()
                    .filter(|c| c.is_ascii_alphabetic())
                    .map(|c| c.to_ascii_lowercase())
                    .collect();
                for (vw, vlp) in lexicon.variants_for(&alpha) {
                    insert_best(&mut pool, vw.clone(), st.spatial_score, *vlp, false, false);
                }
            }

            // Allow 1 omitted trailing character (`abou` -> `about`, `perio` -> `period`).
            if st.edits < MAX_EDITS && taps.len() >= 3 {
                let c_start = n.first_child as usize;
                let c_end = c_start + n.num_children as usize;
                for ci in c_start..c_end {
                    let cn = lexicon.node(ci);
                    if (cn.flags & FLAG_IS_WORD) != 0 {
                        let wid = cn.word_id as usize;
                        insert_best(
                            &mut pool,
                            lexicon.word(wid).to_string(),
                            st.spatial_score + missing,
                            lexicon.word_lp(wid),
                            false,
                            false,
                        );
                    }
                }
            }
        }

        // 2. Direct cognitive misspelling & unambiguous contraction override (`definately` -> `definitely`, `dont` -> `don't`).
        let raw_alpha: String = raw_literal
            .chars()
            .filter(|c| c.is_ascii_alphabetic())
            .map(|c| c.to_ascii_lowercase())
            .collect();
        let has_explicit_apos = raw_literal.contains('\'');
        if !has_explicit_apos {
            if let Some(corr) = lexicon.misspellings.get(&raw_alpha) {
                let is_split = corr.contains(' ');
                let is_contraction_only = corr
                    .chars()
                    .filter(|c| c.is_ascii_alphabetic())
                    .map(|c| c.to_ascii_lowercase())
                    .eq(raw_alpha.chars());
                let (sp_override, lp_override) = if is_contraction_only {
                    // Use real spatial tap likelihood & real lexicon log-prior so sloppy adjacent
                    // taps (`sit in` -> `sit I'm`, `ice` -> `I've`) never get hijacked!
                    let sp = score_word_spatial(taps, corr, spatial);
                    let lp = lexicon
                        .lookup_alpha(&raw_alpha)
                        .map(|x| x.2)
                        .unwrap_or(-5.5);
                    (sp, lp)
                } else {
                    (-0.65, -4.5)
                };
                insert_best(&mut pool, corr.clone(), sp_override, lp_override, is_split, false);
            }
        }

        // 3. Inject personal learned words (Swipe Up words + close matches to them). Names and jargon are
        //    not in the trie, so the beam cannot find them; their taps are scored here instead.
        for (lk, lw) in &brain.learned_words {
            let dist = quick_edit_dist(&raw_alpha, lk);
            let (sp, lp) = if dist == 0 && lw.is_certain() {
                (0.25, -4.0)
            } else if dist == 0 {
                (score_word_spatial(taps, lk, spatial), PICKED_UP_LITERAL_LP.max(self.literal_log_prob()))
            } else if lk.len() == taps.len() {
                (score_word_spatial(taps, lk, spatial), TAUGHT_WORD_LP)
            } else if dist == 1 && lk.len() >= 3 {
                (-2.1, TAUGHT_WORD_LP)
            } else {
                continue;
            };
            if sp > -3.0 * taps.len() as f32 {
                insert_best(&mut pool, lw.canonical.clone(), sp, lp, false, true);
            }
        }

        // Everyday words that the asset file lacks or underrates.
        for e in lexicon.everyday_of_len(taps.len()) {
            let sp = score_word_spatial(taps, &e.alpha, spatial);
            if sp > -2.5 * taps.len() as f32 {
                insert_best(&mut pool, e.word.to_string(), sp, e.lp, false, false);
            }
        }

        // 4. Always include raw literal as a fallback candidate (for Swipe Down & unknown words).
        // - Explicit valid possessives/contractions (`David's`, `dogs'`, `I'm`, `don't`) are promoted
        //   as known words so explicit apostrophes are NEVER broken or stripped.
        // - Productive English morphology (`autocorrected`, `uninstalled`, `retyping`, `swiped`,
        //   `smoothly`, etc.) promotes valid inflections/derivations of known lexicon/learned stems
        //   so ordinary English words outside the 55k list are NEVER mangled to a shorter root!
        let raw_spatial = score_word_spatial(taps, &raw_literal, spatial);
        let explicit_apos_valid =
            has_explicit_apos && is_valid_possessive_or_contraction(&raw_literal, lexicon, brain);
        if explicit_apos_valid {
            let existing_canon = pool
                .keys()
                .find(|k| k.eq_ignore_ascii_case(&raw_literal))
                .cloned();
            let key_to_insert = existing_canon.unwrap_or_else(|| raw_literal.clone());
            insert_best(&mut pool, key_to_insert, raw_spatial, -4.6, false, false);
        }

        let in_pool_direct = explicit_apos_valid
            || pool.keys().any(|k| k.eq_ignore_ascii_case(&raw_literal));
        let in_pool_contraction = !has_explicit_apos
            && lexicon.lookup_alpha(&raw_alpha).is_some()
            && pool.keys().any(|k| same_alpha_ignoring_apos(k, &raw_alpha));
        let morph_lp = if !in_pool_direct && !in_pool_contraction && !has_explicit_apos {
            morphological_log_prob(&raw_alpha, lexicon, brain)
                .or_else(|| expressive_log_prob(&raw_alpha, lexicon))
        } else {
            None
        };
        if let Some(mlp) = morph_lp {
            insert_best(&mut pool, raw_literal.clone(), raw_spatial, mlp, false, false);
        }

        let is_run_on = in_pool_direct && !has_explicit_apos && is_run_on(&raw_alpha, lexicon, lm);
        // A word learned from use alone may still be a misspelling, so typing it exactly earns no extras.
        let picked_up = brain.learned_words.get(&raw_alpha).is_some_and(|lw| !lw.is_certain())
            && lexicon.lookup_alpha(&raw_alpha).is_none();
        let raw_is_known = (in_pool_direct && !is_run_on) || in_pool_contraction || morph_lp.is_some();
        if !raw_is_known {
            let mut lp = if has_explicit_apos { LITERAL_LP_FLOOR } else { self.literal_log_prob() };
            if self.insisted {
                lp += INSISTED_LITERAL_BONUS;
            }
            insert_best(&mut pool, raw_literal.clone(), raw_spatial, lp, false, false);
        }

        // Spatial-certainty cleanliness in [0.0, 1.0]: 1.0 when every tap landed cleanly near key center,
        // 0.0 when taps were sloppy/near borders. Protects deliberate exact words (`etc`, `autocorrected`)
        // without hurting fat-finger disambiguation (`in the car` vs `bar`)!
        let raw_avg_sp = raw_spatial / (taps.len().max(1) as f32);
        let tap_cleanliness = ((raw_avg_sp + 0.55) / 0.55).clamp(0.0, 1.0);
        let exact_keys = if all_pressed(taps) { press::EXACT } else { 0.0 };

        // 5. Automatic Word Splitting (`inthe` -> `in the`, `inbthe` -> `in the`, `dontknow` -> `don't know`).
        if !has_explicit_apos && taps.len() >= 4 && taps.len() <= 16 {
            let split_cands = generate_split_candidates(
                taps,
                spatial,
                lexicon,
                lm,
                prev2.as_deref(),
                prev1.as_deref(),
            );
            for (split_str, sp_score, lm_unigram_equiv) in split_cands {
                // `login`, `everyday`: one known word, typed as one word.
                let sp_score = if in_pool_direct && !is_run_on {
                    sp_score + PENALTY_SPLIT_KNOWN_WORD * tap_cleanliness
                } else {
                    sp_score
                };
                insert_best(&mut pool, split_str, sp_score, lm_unigram_equiv, true, false);
            }
        }

        let is_shifted = self.is_shifted_on_purpose();

        // 6. Score all pooled candidates with Tier-1 LM + Personal Brain.
        let usage_ctx = brain.usage_context(clause_prev1, clause_prev2, app, now_ms);
        let mut candidates: Vec<Candidate> = pool
            .into_iter()
            .map(|(word, (sp, uni_lp, is_split, is_learned))| {
                let display_word = if !is_split {
                    brain
                        .canonical_override(&word)
                        .map(|s| s.to_string())
                        .unwrap_or(word)
                } else {
                    word
                };

                // `uni_lp` of a split already covers both words in context.
                let (lm_fast, usage) = if is_split {
                    (uni_lp, 0.0)
                } else {
                    let context_bonus =
                        lm.score_fast(prev2.as_deref(), prev1.as_deref(), &display_word, 0.0);
                    // A literally typed taught word enters the pool with a raised prior; usage is
                    // measured against the ordinary one.
                    let base_lp = if is_learned {
                        lexicon
                            .lookup_alpha(&alpha_key(&display_word))
                            .map_or(TAUGHT_WORD_LP, |found| found.2.max(TAUGHT_WORD_LP))
                    } else {
                        uni_lp
                    };
                    let usage =
                        brain.usage_log_ratio(&usage_ctx, &display_word, base_lp, context_bonus);
                    let misplaced = misplaced_clause(clause_prev2, clause_prev1, &display_word);
                    (uni_lp + context_bonus + misplaced, usage)
                };
                // The usage ratio corrects the language model, so it is weighted like the language model.
                let pers = W_LM * usage
                    + W_PERSONAL
                        * brain.explicit_score(&display_word, &raw_literal, prev1.as_deref());

                // Deliberate Tap-Certainty Protection:
                // - Never protects OOV typos (`raw_is_known == false`).
                // - Strongly protects explicit valid apostrophes (`your friend's`, `dogs'`).
                // - For known/morphological words, scales exact-letter protection smoothly with
                //   `tap_cleanliness` (+0.55 sloppy -> +2.40 dead-center), granting the same bonus
                //   to apostrophe pairs (`its` & `it's`, `dont` -> `don't`) so semantic LM stays 100% in charge!
                let exact_bonus = if !raw_is_known || is_split || picked_up {
                    0.0
                } else if explicit_apos_valid {
                    if display_word.eq_ignore_ascii_case(&raw_literal) {
                        4.80
                    } else {
                        0.0
                    }
                } else if display_word.eq_ignore_ascii_case(&raw_literal)
                    || (!has_explicit_apos && same_alpha_ignoring_apos(&display_word, &raw_alpha))
                {
                    0.55 + 1.85 * tap_cleanliness + exact_keys
                } else {
                    0.0
                };

                // `Yair` is no `hair`, but `Dont` is still `don't`.
                let loses_capital = is_shifted
                    && !display_word.contains(|c: char| c.is_ascii_uppercase())
                    && (is_split || !same_alpha_ignoring_apos(&display_word, &raw_alpha));
                let shifted = if loses_capital { press::SHIFTED } else { 0.0 };

                let total = W_SPATIAL * sp + W_LM * lm_fast + pers + exact_bonus + shifted;
                Candidate {
                    word: display_word,
                    score: total,
                    spatial_score: sp,
                    lm_score: lm_fast,
                    personal_score: pers,
                    is_split,
                    is_learned,
                }
            })
            .collect();

        candidates.sort_by(|a, b| b.score.total_cmp(&a.score));
        Weighed {
            candidates,
            raw_literal,
            raw_alpha,
            has_explicit_apos,
            raw_spatial,
            tap_cleanliness,
            raw_is_known,
            raw_is_word: in_pool_direct && !is_run_on || morph_lp.is_some(),
            picked_up,
            is_derived: morph_lp.is_some(),
        }
    }

    /// The words to ask the language model about if the user pressed Space now, and whether its answer can
    /// change this word. If not, there is only the word that would be taken: it still tells something about the
    /// word before. None if nothing can change the word.
    pub fn candidate_words(
        &self,
        spatial: &SpatialModel,
        lexicon: &Lexicon,
        lm: &HybridLanguageModel,
        brain: &PersonalBrain,
        app: AppCategory,
    ) -> (Vec<String>, bool) {
        let Some(last) = self.taps.last().filter(|_| self.word_case() != WordCase::Mixed) else {
            return (Vec::new(), false);
        };
        let weighed = self.weigh(spatial, lexicon, lm, brain, app, last.timestamp_ms);
        let close = weighed.close_ones();
        let asked = if close.is_empty() { &[0][..] } else { &close };
        let words = asked.iter().filter_map(|&i| Some(weighed.candidates.get(i)?.word.clone()));
        (words.collect(), !close.is_empty())
    }

    /// The last word, and the words that the next one could still put in its place, for the language model.
    pub fn other_last_words(&self, lexicon: &Lexicon, brain: &PersonalBrain) -> (String, Vec<String>) {
        let slot = self.lattice.last().filter(|_| !self.sentence_boundary && !self.after_symbol);
        let Some((slot, now)) = slot.and_then(|s| Some((s, s.replaceable()?))) else { return Default::default() };
        let others = slot.others(now).filter(|c| is_close_before(c, now, lexicon, brain));
        (slot.committed.clone(), others.map(|c| c.word.clone()).collect())
    }

    /// Commit the current word using full Bayesian fusion, word-splitting, accidental-space merging,
    /// and 3-word Viterbi retroactive lookahead correction!
    ///
    /// Enter (`is_enter`) may send the text, so it never changes a word that exists as typed, nor the word before.
    #[allow(clippy::too_many_arguments)]
    pub fn commit_word(
        &mut self,
        spatial: &SpatialModel,
        lexicon: &Lexicon,
        lm: &HybridLanguageModel,
        brain: &PersonalBrain,
        app: AppCategory,
        now_ms: u64,
        is_enter: bool,
        scores: Option<&ModelScores>,
    ) -> CommitAction {
        let taps = self.taps.clone();
        let mut typed = self.raw_literal(spatial);
        let late_shift = self.late_shift.take();
        let mut is_late_shift = late_shift.is_some();
        let by_hand = late_shift.clone().unwrap_or_else(|| self.typed_by_hand(spatial));
        let as_typed = late_shift.unwrap_or_else(|| typed.clone());
        let raw_literal = typed.to_ascii_lowercase();
        let mut word_case = self.word_case();
        let keeps_case = std::mem::take(&mut self.keeps_case);

        if taps.is_empty() {
            return CommitAction {
                committed: String::new(),
                merged_prev_word: false,
                merged_old_prev: String::new(),
                retroactive: None,
                candidates: Vec::new(),
                raw_literal: typed,
                was_autocorrected: false,
                emoji_hint: None,
                expanded_snippet: false,
                moved_space: false,
            };
        }

        // 0. Check zero-UI personal snippet expansions first.
        if let Some(exp) = brain.expand_snippet(&raw_literal).map(|s| s.to_string()) {
            self.clear_current_word();
            return CommitAction {
                committed: exp.clone(),
                merged_prev_word: false,
                merged_old_prev: String::new(),
                retroactive: None,
                candidates: vec![Candidate {
                    word: exp,
                    score: 100.0,
                    spatial_score: 0.0,
                    lm_score: 0.0,
                    personal_score: 100.0,
                    is_split: false,
                    is_learned: true,
                }],
                raw_literal: as_typed,
                was_autocorrected: true,
                emoji_hint: None,
                expanded_snippet: true,
                moved_space: false,
            };
        }

        let (prev1, prev2) = self.preceding_words(0);
        let mut weighed = self.weigh(spatial, lexicon, lm, brain, app, now_ms);
        self.insisted = false;

        // 7. The language model has its say, if its scores are there in time.
        self.consulted = Consulted::default();
        if let Some(scores) = scores.filter(|_| word_case != WordCase::Mixed) {
            let close = weighed.close_ones();
            self.consulted.words = close.len();
            self.consulted.settled = scores.settles(close.iter().map(|&i| weighed.candidates[i].word.as_str()));
            blend(&mut weighed.candidates, &close, scores, lexicon);
        }

        let Weighed {
            mut candidates,
            raw_literal: _,
            raw_alpha,
            has_explicit_apos,
            raw_spatial,
            tap_cleanliness,
            raw_is_known,
            raw_is_word,
            picked_up,
            is_derived,
        } = weighed;
        if is_enter && raw_is_word {
            if let Some(typed) = candidates.iter().position(|c| c.word.eq_ignore_ascii_case(&raw_literal)) {
                candidates[..=typed].rotate_right(1);
            }
        }
        // A correction that was turned down stays within reach of Swipe Down.
        let turned_down = |c: &&Candidate| brain.is_anti_corrected(&raw_literal, &c.word, prev1.as_deref());
        let turned_down = candidates.iter().skip(6).find(turned_down).cloned();
        candidates.truncate(6);
        candidates.extend(turned_down);

        // 7b. Entropy-Gated Abstention ("First, Do No Harm"):
        // If `raw_literal` is a valid known English word tapped cleanly AND the top
        // candidate wants to replace it with a DIFFERENT-letter word (not just apostrophe/casing
        // restoration like `dont`->`don't` or `its`->`it's`) with high posterior uncertainty or thin
        // margin, abstain and preserve the user's exact word (keeping the alt at #2 for Swipe Down)!
        // Derived forms do not get this: `adressed` is a regular form of a misspelling.
        if raw_is_known && !picked_up && !is_derived && tap_cleanliness >= 0.45 && candidates.len() >= 2 {
            let top_changes_letters = !candidates[0].word.eq_ignore_ascii_case(&raw_literal)
                && !same_alpha_ignoring_apos(&candidates[0].word, &raw_alpha);
            if top_changes_letters {
                if let Some(raw_pos) = candidates.iter().position(|c| {
                    c.word.eq_ignore_ascii_case(&raw_literal)
                        || (!has_explicit_apos && same_alpha_ignoring_apos(&c.word, &raw_alpha))
                }) {
                    let margin = candidates[0].score - candidates[raw_pos].score;
                    let max_s = candidates[0].score;
                    let mut sum_p = 0.0_f32;
                    let mut probs = [0.0_f32; 4];
                    let k_ent = candidates.len().min(4);
                    for i in 0..k_ent {
                        let e = (candidates[i].score - max_s).exp();
                        probs[i] = e;
                        sum_p += e;
                    }
                    let inv_sum = 1.0 / sum_p.max(1e-9);
                    let mut entropy = 0.0_f32;
                    for i in 0..k_ent {
                        let p = probs[i] * inv_sum;
                        if p > 1e-6 {
                            entropy -= p * p.ln();
                        }
                    }
                    // Never collapse a cleanly-typed valid 2+ letter word (`us`, `in`, `on`, `it`)
                    // into a 1-letter word (`a` / `I`) via personal-ngram snowballing!
                    let collapses_to_single_letter =
                        raw_alpha.len() >= 2 && candidates[0].word.len() == 1;
                    if collapses_to_single_letter
                        || margin < 1.55
                        || (entropy > 0.85 && margin < 2.25)
                    {
                        let preserved = candidates.remove(raw_pos);
                        candidates.insert(0, preserved);
                    }
                }
            }
        }

        // 8. Pick winning candidate & apply smart casing.
        let mut winner = candidates
            .first()
            .map(|c| c.word.clone())
            .unwrap_or_else(|| raw_literal.clone());
        // `MSc`: nobody knows the word with one capital either.
        if is_late_shift && !raw_is_known && winner.eq_ignore_ascii_case(&raw_literal) {
            is_late_shift = false;
            self.letter_cases[1] = LetterCase::Shift;
            word_case = WordCase::Mixed;
            typed = as_typed.clone();
        }
        // As the model knows it.
        let plain_winner = if word_case == WordCase::Mixed { String::new() } else { winner.clone() };
        let force_upper = word_case == WordCase::Upper;
        let capitalize = self.letter_case(0).is_upper();
        winner = apply_casing(&winner, capitalize, force_upper);
        // Shift overrules a casing that was only picked up from use.
        let shifted = self.has_typed_title_case() && picked_up_casing(&raw_alpha, lexicon, brain).is_some();
        let shift_wins = (keeps_case || shifted) && winner.eq_ignore_ascii_case(&typed);
        if shift_wins {
            winner = typed.clone();
        }

        for c in &mut candidates {
            c.word = apply_casing(&c.word, capitalize, force_upper);
            if shift_wins && c.word.eq_ignore_ascii_case(&typed) {
                c.word = typed.clone();
            }
        }
        if word_case == WordCase::Mixed {
            winner = self.mixed_case_spelling(&typed, lexicon, brain);
            // The corrections it would have got otherwise stay within reach of Swipe Down.
            let score = candidates.first().map_or(0.0, |c| c.score);
            for word in [&typed, &winner] {
                candidates.insert(0, Candidate {
                    word: word.clone(),
                    score,
                    spatial_score: raw_spatial,
                    lm_score: 0.0,
                    personal_score: 0.0,
                    is_split: false,
                    is_learned: false,
                });
            }
        }
        // Deduplicate candidates after casing (prevents duplicate `["I'm", "I'm"]` at sentence start).
        let mut seen_cands: Vec<String> = Vec::with_capacity(candidates.len());
        candidates.retain(|c| {
            if seen_cands.iter().any(|w| w == &c.word) {
                false
            } else {
                seen_cands.push(c.word.clone());
                true
            }
        });

        // 8b. The space of real keys, one letter too early or too late (`th ecat`, `thec at`).
        let mut retroactive = None;
        let mut moved_space = false;
        let mut was_before = None;
        let reads_now = candidates.first().map_or(0.0, |c| c.spatial_score);
        let moved = (!is_enter).then(|| self.space_elsewhere(&typed, &winner, reads_now, lexicon, lm, brain)).flatten();
        let has_moved = moved.is_some();
        if let (Some((first, second)), Some(slot)) = (moved, self.lattice.last()) {
            moved_space = first != slot.committed;
            let candidate = |word: &str| Candidate {
                word: word.to_string(),
                score: 0.0,
                spatial_score: 0.0,
                lm_score: 0.0,
                personal_score: 0.0,
                is_split: false,
                is_learned: false,
            };
            candidates = vec![candidate(&second)];
            if moved_space {
                was_before = Some(slot.clone());
                retroactive =
                    Some(RetroactiveEdit { words_back: 1, old_word: slot.committed.clone(), new_word: first });
            } else {
                // The word before had already lost the extra letter, so this one can go back alone.
                candidates.push(candidate(&typed));
            }
            winner = second;
        }

        // 9. General Bayesian Accidental-Space Merge (`for`+`get`->`forget`, `key`+`board`->`keyboard`,
        //    `back`+`space`->`backspace`, `auto`+`correct`->`autocorrect`, `week`+`end`->`weekend`, etc.).
        let mut merged_prev_word = false;
        let mut merged_old_prev = String::new();
        let mut unmerged_pair_literal = String::new();
        if !self.sentence_boundary && word_case != WordCase::Mixed && !is_enter && !has_moved {
            if let Some(prev_slot) = self.lattice.last() {
                if !prev_slot.user_locked
                    && !prev_slot.committed.contains(' ')
                    && !winner.contains(' ')
                    && !prev_slot.committed.contains('\'')
                    && !winner.contains('\'')
                    && prev_slot.committed.len() + winner.len() <= 16
                {
                    let p_low = prev_slot.committed.to_ascii_lowercase();
                    let w_low = winner.to_ascii_lowercase();
                    let combined_lower = format!("{p_low}{w_low}");
                    if let Some((_, merged_canon, merged_uni_lp)) =
                        lexicon.lookup_alpha(&combined_lower)
                    {
                        if !merged_canon.contains('\'') {
                            let prev_prev = if self.lattice.len() >= 2 {
                                Some(self.lattice[self.lattice.len() - 2].committed.as_str())
                            } else {
                                None
                            };
                            let pair_lower = format!("{p_low} {w_low}");
                            let pair_anti_suppressed = brain.is_anti_corrected(
                                &pair_lower,
                                &combined_lower,
                                prev_prev,
                            );
                            let pair_seen_in_brain = brain.bigrams.contains_key(&(
                                crate::types::fnv1a_lower(&p_low),
                                crate::types::fnv1a_lower(&w_low),
                            ));
                            if !pair_anti_suppressed && !pair_seen_in_brain {
                                let merged_lm =
                                    lm.score_fast(None, prev_prev, merged_canon, merged_uni_lp);
                                let prev_uni_lp = lexicon
                                    .lookup_alpha(&p_low)
                                    .map(|x| x.2)
                                    .unwrap_or(-8.5);
                                let cur_uni_lp = lexicon
                                    .lookup_alpha(&w_low)
                                    .map(|x| x.2)
                                    .unwrap_or(-8.5);
                                let prev_prev_to_prev_bonus = lm.ngram.context_bonus(
                                    None,
                                    prev_prev,
                                    &prev_slot.committed,
                                );
                                let bi_bonus = lm.ngram.context_bonus(
                                    None,
                                    Some(&prev_slot.committed),
                                    &winner,
                                );
                                let separate_lm = lm.score_fast(
                                    prev_prev,
                                    Some(&prev_slot.committed),
                                    &winner,
                                    cur_uni_lp,
                                );
                                // Symmetric context comparison: both sides include `prev_prev` transition!
                                let separate_joint =
                                    prev_uni_lp + cur_uni_lp + prev_prev_to_prev_bonus + bi_bonus;
                                let both_common = prev_uni_lp > -10.2 && cur_uni_lp > -10.2;
                                let min_ratio = if both_common { 7.2 } else { 5.8 };

                                let classic_hit = is_classic_merge_compound(merged_canon)
                                    && bi_bonus <= 1.5
                                    && merged_lm > separate_lm - 2.0;
                                let bayesian_hit = p_low.len() >= 3
                                    && (w_low.len() >= 4 || (p_low.len() >= 4 && w_low == "end"))
                                    && bi_bonus == 0.0
                                    && merged_uni_lp > -10.8
                                    && !is_merge_stopword(&p_low)
                                    && !is_separable_phrasal_pair(&p_low, &w_low)
                                    && merged_uni_lp > prev_uni_lp + cur_uni_lp + min_ratio
                                    && merged_lm > separate_joint + min_ratio;

                                if classic_hit || bayesian_hit {
                                    merged_prev_word = true;
                                    merged_old_prev = prev_slot.committed.clone();
                                    unmerged_pair_literal =
                                        format!("{} {}", prev_slot.committed, winner);
                                    // As typed: the word can owe its capital to the lexicon (`Toni`).
                                    let prev_was_cap = prev_slot.raw_literal.starts_with(char::is_uppercase);
                                    winner =
                                        apply_casing(merged_canon, prev_was_cap, force_upper);
                                    candidates = vec![
                                        Candidate {
                                            word: winner.clone(),
                                            score: merged_lm,
                                            spatial_score: 0.0,
                                            lm_score: merged_lm,
                                            personal_score: 0.0,
                                            is_split: false,
                                            is_learned: false,
                                        },
                                        Candidate {
                                            word: unmerged_pair_literal.clone(),
                                            score: separate_lm,
                                            spatial_score: 0.0,
                                            lm_score: separate_lm,
                                            personal_score: 0.0,
                                            is_split: true,
                                            is_learned: false,
                                        },
                                    ];
                                }
                            }
                        }
                    }
                }
            }
        }

        // 10. 3-Word Sliding Viterbi Lattice: Retroactive 1-Word Lookahead Correction!
        // The app only changes a word that has nothing but a space after it.
        if !merged_prev_word && !self.sentence_boundary && !self.after_symbol && !is_enter && !has_moved {
            let slot = self.lattice.last();
            if let Some((slot, now)) = slot.and_then(|s| Some((s, s.replaceable()?))) {
                let prev2_ref = prev2.as_deref();
                let cur_prev_word = slot.committed.clone();
                let cur_joint = now.score
                    + W_LM * lm.score_fast(prev2_ref, Some(&cur_prev_word), &winner, 0.0);

                let mut best_alt: Option<(&Candidate, f32)> = None;
                for alt in slot.others(now) {
                    let close = scores.is_some() && is_close_before(alt, now, lexicon, brain);
                    let gain = scores.filter(|_| close).and_then(|s| s.gain_after(&alt.word, &plain_winner));
                    self.consulted.before += usize::from(close);
                    self.consulted.before_scored += usize::from(gain.is_some());
                    // Without the model, or if it is not ready, the n-grams tell.
                    let (alt_joint, margin) = if let Some(gain) = gain {
                        (cur_joint + (alt.score - now.score) + W_LM * gain, MODEL_MARGIN)
                    } else {
                        let twins = [&alt.word, &cur_prev_word];
                        let only_next_word_tells = same_alpha_ignoring_apos(&alt.word, &alpha_key(&cur_prev_word))
                            && twins.iter().any(|w| clause_after_verb(prev2_ref, w).is_some());
                        let margin =
                            if only_next_word_tells { RETROACTIVE_MARGIN_AFTER_VERB } else { RETROACTIVE_MARGIN };
                        (alt.score + W_LM * lm.score_fast(prev2_ref, Some(&alt.word), &winner, 0.0), margin)
                    };
                    if alt_joint > cur_joint + margin && best_alt.is_none_or(|best| alt_joint > best.1) {
                        best_alt = Some((alt, alt_joint));
                    }
                }

                if let Some((new_prev, _)) = best_alt {
                    let new_word = new_prev.word.clone();
                    retroactive = Some(RetroactiveEdit { words_back: 1, old_word: cur_prev_word, new_word });
                }
            }
        }
        if let Some(slot) = self.lattice.last_mut() {
            slot.changed_from = retroactive.as_ref().map(|edit| edit.old_word.clone());
            if let Some(edit) = &retroactive {
                slot.committed = edit.new_word.clone();
            }
            if moved_space {
                slot.count_as_typed();
                slot.user_locked = true;
            }
        }

        let late_shift = is_late_shift && winner != as_typed;
        let was_autocorrected = !winner.eq_ignore_ascii_case(&raw_literal) || merged_prev_word || late_shift;
        let emoji_hint = lexicon.emoji_hint(&winner).map(|s| s.to_string());
        let slot_raw = if merged_prev_word {
            unmerged_pair_literal
        } else {
            as_typed.clone()
        };

        if merged_prev_word {
            self.lattice.pop();
            self.sentence_words.pop();
            // The word that had changed this one is gone.
            if let Some(slot) = self.lattice.last_mut() {
                slot.changed_from = None;
            }
        } else if let Some(ref retro) = retroactive {
            // `there I s` for `there is`: what is replaced can be two words.
            let rest = self.sentence_words.len().saturating_sub(retro.old_word.split(' ').count());
            self.sentence_words.truncate(rest);
            self.sentence_words.push(retro.new_word.clone());
        }
        let mut slot = LatticeSlot {
            committed: winner.clone(),
            raw_literal: slot_raw,
            by_hand,
            taps,
            candidates: candidates.clone(),
            user_locked: word_case == WordCase::Mixed,
            changed_from: None,
            ended_ms: now_ms,
            apart: None,
            late_shift,
        };
        if let Some(before) = was_before {
            let typed = LatticeSlot { committed: slot.raw_literal.clone(), candidates: Vec::new(), ..slot.clone() };
            slot.apart = Some(Box::new([before, typed]));
            slot.count_as_typed();
        }
        self.lattice.push(slot);
        if self.lattice.len() > LATTICE_HISTORY {
            self.lattice.remove(0);
        }
        for w in winner.split_whitespace() {
            self.sentence_words.push(w.to_string());
        }
        if self.sentence_words.len() > 32 {
            let excess = self.sentence_words.len() - 24;
            self.sentence_words.drain(0..excess);
        }

        self.sentence_boundary = false;
        self.after_symbol = false;
        self.clear_current_word();

        CommitAction {
            committed: winner,
            merged_prev_word,
            merged_old_prev,
            retroactive,
            candidates,
            raw_literal: as_typed,
            was_autocorrected,
            emoji_hint,
            expanded_snippet: false,
            moved_space,
        }
    }

    /// Two capitals at the front, with Shift held for both, and nothing but small letters after them.
    pub(crate) fn has_late_shift(&self) -> bool {
        let held = |t: &TapPoint| t.press.is_some_and(|p| p.shift_held);
        let wanted = |i: usize| if i < 2 { LetterCase::Shift } else { LetterCase::Lower };
        let n = self.taps.len();
        n >= 3 && self.taps[..2].iter().all(held) && (0..n).all(|i| self.letter_case(i) == wanted(i))
    }

    /// `THe`, `LOndon`: on real keys Shift is easily let go one letter too late. Takes the second capital away
    /// unless the word is known like that or may be initials with an ending (`IDs`, `OKed`). If it turns out that
    /// nobody knows the word, it gets the capital back.
    pub(crate) fn settle_late_shift(&mut self, spatial: &SpatialModel, lexicon: &Lexicon, brain: &PersonalBrain) {
        self.late_shift = None;
        if self.keeps_case || !self.has_late_shift() {
            return;
        }
        let typed = self.raw_literal(spatial);
        let alpha = alpha_key(&typed);
        let listed = lexicon.lookup_alpha(&alpha);
        let is_known_so = brain.canonical_override(&alpha).into_iter().chain(listed.map(|f| f.1)).any(|w| w == typed);
        let may_be_initials = matches!(&alpha[2..], "s" | "ed" | "ing") && {
            let everyday = listed.is_some_and(|(_, word, lp)| lp > INITIALS_LP && !has_inner_capital(word));
            !everyday || !alpha.bytes().any(is_ascii_vowel)
        };
        if !is_known_so && !may_be_initials && !brain.keeps_capitals(&typed) {
            self.letter_cases[1] = LetterCase::Lower;
            self.late_shift = Some(typed);
        }
    }

    /// The last two words with the space between them one letter further left or right, if that is what the user
    /// meant. `typed` would become `winner`, which has cost `reads_now` as a reading of the keys.
    fn space_elsewhere(
        &self,
        typed: &str,
        winner: &str,
        reads_now: f32,
        lexicon: &Lexicon,
        lm: &HybridLanguageModel,
        brain: &PersonalBrain,
    ) -> Option<(String, String)> {
        let slot = self.lattice.last()?;
        let before = &slot.raw_literal;
        if self.sentence_boundary
            || self.after_symbol
            || slot.user_locked
            || slot.apart.is_some()
            || !all_pressed(&slot.taps)
            || !all_pressed(&self.taps)
            || [before, typed].iter().any(|w| w.is_empty() || !w.bytes().all(|b| b.is_ascii_alphabetic()))
        {
            return None;
        }
        let (prev2, _) = self.preceding_words(slot.committed.split(' ').count());
        let known = |word: &str| {
            let alpha = word.to_ascii_lowercase();
            match (brain.learned_words.get(&alpha), lexicon.lookup_alpha(&alpha)) {
                (Some(lw), listed) => Some((lw.canonical.clone(), listed.map_or(TAUGHT_WORD_LP, |f| f.2))),
                (None, listed) => listed.map(|f| (f.1.to_string(), f.2)),
            }
        };
        let in_context = |first: &(String, f32), second: &(String, f32)| {
            lm.score_fast(None, prev2.as_deref(), &first.0, first.1)
                + lm.score_fast(prev2.as_deref(), Some(&first.0), &second.0, second.1)
        };
        let as_typed = known(before).zip(known(typed)).map(|(a, b)| in_context(&a, &b));
        // What the two words would be without this. Their slips count as well.
        let slips = slot.candidates.iter().find(|c| c.word == slot.committed).map_or(0.0, |c| c.spatial_score);
        let as_corrected = known(&slot.committed)
            .zip(known(winner))
            .map(|(a, b)| in_context(&a, &b) + (slips + reads_now) / W_LM);
        // `u` and `k` are words to many people, but not what a moved space should leave behind.
        let odd_letter = |w: &str| w.len() == 1 && !matches!(w, "a" | "i" | "A" | "I");
        let (whole, at) = (format!("{before}{typed}"), before.len());
        let first_key = self.taps.first()?.timestamp_ms;
        let last_key = slot.taps.last()?.timestamp_ms;
        let mut best: Option<(f32, String, String)> = None;
        for (at, jumped_ms) in [(at + 1, first_key), (at - 1, last_key)] {
            if at == 0 || at == whole.len() {
                continue;
            }
            let (a, b) = whole.split_at(at);
            if [a, b].into_iter().any(odd_letter) {
                continue;
            }
            let (Some(first), Some(second)) = (known(a), known(b)) else { continue };
            // Real keys come in the order they were pressed, so a capital inside a word is no accident.
            if [a, b].into_iter().any(has_inner_capital) {
                continue;
            }
            let came_together = slot.ended_ms.abs_diff(jumped_ms) <= press::SWAP_MS;
            if !came_together && (as_typed.is_some() || odd_letter(before) || odd_letter(typed)) {
                continue;
            }
            // The letter came along with another one, so it is just one too many.
            let ends = if at > before.len() { self.taps.first_chunk() } else { slot.taps.last_chunk() };
            if ends.is_some_and(|[one, two]: &[TapPoint; 2]| {
                two.press.is_some_and(|p| Timing::new(two, p, Some(one)).is_slip())
            }) {
                continue;
            }
            let score = in_context(&first, &second);
            let (least, lead) = match (as_typed, came_together) {
                (Some(as_typed), _) => (as_typed + SPACE_MARGIN, UNKNOWN_PAIR_MARGIN),
                (None, true) => (UNKNOWN_PAIR_LP, UNKNOWN_PAIR_MARGIN),
                (None, false) => (SLOW_PAIR_LP, SLOW_PAIR_MARGIN),
            };
            if score < least
                || as_corrected.is_some_and(|now| score < now + lead)
                || brain.is_anti_corrected(&format!("{before} {typed}"), &format!("{a} {b}"), prev2.as_deref())
                || brain.is_anti_corrected(typed, b, Some(a))
            {
                continue;
            }
            if best.as_ref().is_none_or(|b| score > b.0) {
                let shaped = |word: &str, typed: &str| {
                    let shouted = typed.len() > 1 && !typed.contains(|c: char| c.is_ascii_lowercase());
                    apply_casing(word, typed.starts_with(|c: char| c.is_ascii_uppercase()), shouted)
                };
                best = Some((score, shaped(&first.0, a), shaped(&second.0, b)));
            }
        }
        best.map(|(_, first, second)| (first, second))
    }
}

fn all_pressed(taps: &[TapPoint]) -> bool {
    !taps.is_empty() && taps.iter().all(|t| t.press.is_some())
}

/// Where the language model takes part in the decision. If it says something about one of the `close` ones, all
/// `candidates` get the same new formula and are sorted again.
///
/// Whatever it does not know keeps its n-gram score as `next`. If it did not get to the end of a word, that word
/// is no more probable than its beginning. A word that it cannot know, because the user taught it or because the
/// lexicon does not have it, is only ever lifted.
fn blend(candidates: &mut [Candidate], close: &[usize], scores: &ModelScores, lexicon: &Lexicon) {
    let answers: Vec<_> = close.iter().filter_map(|&i| Some((i, scores.next(&candidates[i].word)?))).collect();
    if answers.is_empty() {
        return;
    }
    for (i, c) in candidates.iter_mut().enumerate() {
        let ngram = c.lm_score;
        let next = match answers.iter().find(|a| a.0 == i) {
            Some((_, s)) if s.exact => s.logp,
            Some((_, bound)) => bound.logp.min(ngram),
            None => ngram,
        };
        let familiar = c.is_split || !c.is_learned && lexicon.lookup_alpha(&alpha_key(&c.word)).is_some();
        let next = if familiar { next } else { next.max(ngram) };
        let lm = W_NGRAM * ngram + W_NEXT * next;
        c.score += lm - W_LM * ngram;
        c.lm_score = lm / W_LM;
    }
    candidates.sort_by(|a, b| b.score.total_cmp(&a.score));
}

/// Generate high-probability 2-word split candidates for missed spaces (`inthe` -> `in the`,
/// `havea` -> `have a`) and bottom-row accidental space clips (`inbthe` -> `in the`).
fn generate_split_candidates(
    taps: &[TapPoint],
    spatial: &SpatialModel,
    lexicon: &Lexicon,
    lm: &HybridLanguageModel,
    prev2: Option<&str>,
    prev1: Option<&str>,
) -> Vec<(String, f32, f32)> {
    let mut results = Vec::new();
    let n = taps.len();

    // Precompute top-4 spatial keys per tap once instead of re-evaluating 26 Gaussians per split!
    let mut top_keys_per_tap: Vec<[(usize, f32); 4]> = Vec::with_capacity(n);
    for &tap in taps {
        let mut keys: [(usize, f32); 26] = [(0, 0.0); 26];
        for k in 0..26 {
            keys[k] = (k, spatial.key_log_prob(tap, k));
        }
        keys.sort_by(|a, b| b.1.total_cmp(&a.1));
        top_keys_per_tap.push([keys[0], keys[1], keys[2], keys[3]]);
    }

    let unattested = |w1: &str, w2: &str| {
        if lm.ngram.context_bonus(None, Some(w1), w2) > 0.0 {
            0.0
        } else if splits_off_affix(w1, w2) {
            PENALTY_SPLIT_UNATTESTED + PENALTY_SPLIT_AFFIX
        } else {
            PENALTY_SPLIT_UNATTESTED
        }
    };
    let row = spatial.layout[1];
    let clip_penalty = |t: TapPoint| {
        if t.press.is_some() {
            return PENALTY_SPLIT_BOTTOM_ROW_CLIP;
        }
        let above = 0.5 - (t.y - spatial.drift_for_key(1).1 - row.y) / row.h;
        PENALTY_SPLIT_BOTTOM_ROW_CLIP + PENALTY_CLIP_ABOVE_EDGE * above.clamp(0.0, 1.0)
    };

    for split_i in 1..n {
        // Mode A: Pure omitted space between `taps[..split_i]` and `taps[split_i..]`.
        // Allow 1-char right half only when it's 'a' or 'I' (`havea` -> `have a`).
        if split_i >= 1 && n - split_i >= 1 {
            if let (Some((w1, s1, lp1)), Some((w2, s2, lp2))) = (
                fast_best_subword(&top_keys_per_tap[..split_i], lexicon),
                fast_best_subword(&top_keys_per_tap[split_i..], lexicon),
            ) {
                // `u` and `r` are words too, but not evidence of a missed space.
                if [&w1, &w2].iter().any(|w| w.len() == 1 && !matches!(w.as_str(), "a" | "I")) {
                    continue;
                }
                let lm_pair = lm.score_fast(prev2, prev1, &w1, lp1)
                    + lm.score_fast(prev1, Some(&w1), &w2, lp2);
                results.push((
                    format!("{w1} {w2}"),
                    SPLIT_SLIP_FACTOR * (s1 + s2) + PENALTY_SPLIT_OMITTED_SPACE + unattested(&w1, &w2),
                    lm_pair * 0.65,
                ));
            }
        }

        // Mode B: Bottom-row accidental clip (`v`, `b`, `n`, `m`, `c`) instead of spacebar!
        if split_i >= 2 && split_i + 2 <= n && spatial.is_near_spacebar(taps[split_i]) {
            if let (Some((w1, s1, lp1)), Some((w2, s2, lp2))) = (
                fast_best_subword(&top_keys_per_tap[..split_i], lexicon),
                fast_best_subword(&top_keys_per_tap[split_i + 1..], lexicon),
            ) {
                let lm_pair = lm.score_fast(prev2, prev1, &w1, lp1)
                    + lm.score_fast(prev1, Some(&w1), &w2, lp2);
                results.push((
                    format!("{w1} {w2}"),
                    SPLIT_SLIP_FACTOR * (s1 + s2) + clip_penalty(taps[split_i]) + unattested(&w1, &w2),
                    lm_pair * 0.68,
                ));
            }
        }
    }

    results.sort_by(|a, b| (b.1 + W_LM * b.2).total_cmp(&(a.1 + W_LM * a.2)));
    results.truncate(3);
    results
}

/// Fast mini-beam (`width = 16`, 0 deletions) using precomputed top-4 keys per tap.
fn fast_best_subword(
    top_keys: &[[(usize, f32); 4]],
    lexicon: &Lexicon,
) -> Option<(String, f32, f32)> {
    let mut beam: Vec<(u32, f32)> = vec![(0, 0.0)];
    for keys in top_keys {
        let mut next: Vec<(u32, f32)> = Vec::with_capacity(64);
        for &(node, sc) in &beam {
            for &(k, lp) in keys {
                if let Some(child) = lexicon.step(node, k as u8) {
                    next.push((child, sc + lp));
                }
            }
        }
        next.sort_by(|a, b| b.1.total_cmp(&a.1));
        next.truncate(16);
        if next.is_empty() {
            return None;
        }
        beam = next;
    }

    let mut best: Option<(String, f32, f32, f32)> = None;
    for &(node, sp) in &beam {
        let n = lexicon.node(node as usize);
        if (n.flags & FLAG_IS_WORD) != 0 {
            let wid = n.word_id as usize;
            let lp = lexicon.word_lp(wid);
            let comb = sp + W_LM * lp;
            if best.as_ref().map(|b| comb > b.3).unwrap_or(true) {
                best = Some((lexicon.word(wid).to_string(), sp, lp, comb));
            }
        }
    }
    best.map(|(w, sp, lp, _)| (w, sp, lp))
}

fn score_word_spatial(taps: &[TapPoint], word: &str, spatial: &SpatialModel) -> f32 {
    let letters: Vec<usize> = word.chars().filter_map(letter_idx).collect();
    if letters.len() != taps.len() {
        return -6.0;
    }
    let mut sum = 0.0_f32;
    let mut prev: Option<TapPoint> = None;
    for (&t, &k) in taps.iter().zip(letters.iter()) {
        sum += spatial.key_log_prob_with_prev(t, k, prev);
        prev = Some(t);
    }
    sum
}

fn insert_best(
    pool: &mut HashMap<String, (f32, f32, bool, bool)>,
    word: String,
    spatial: f32,
    uni_lp: f32,
    is_split: bool,
    is_learned: bool,
) {
    match pool.get_mut(&word) {
        Some(existing) => {
            if spatial > existing.0 {
                existing.0 = spatial;
            }
            if uni_lp > existing.1 {
                existing.1 = uni_lp;
            }
            existing.3 |= is_learned;
        }
        None => {
            pool.insert(word, (spatial, uni_lp, is_split, is_learned));
        }
    }
}

/// The casing of a word learned from use alone, if it is not simply the one in the lexicon. It may be a slip.
pub(crate) fn picked_up_casing<'a>(alpha: &str, lexicon: &Lexicon, brain: &'a PersonalBrain) -> Option<&'a str> {
    let word = brain.learned_words.get(alpha).filter(|lw| !lw.pinned)?;
    let listed = lexicon.lookup_alpha(alpha).is_some_and(|found| found.1 == word.canonical);
    (!listed).then_some(word.canonical.as_str())
}

/// `iphone` at a sentence start becomes `iPhone`, not `IPhone`.
fn apply_casing(word: &str, capitalize_first: bool, all_upper: bool) -> String {
    if all_upper {
        return word.to_ascii_uppercase();
    }
    if !capitalize_first || word.split(' ').next().is_some_and(has_inner_capital) {
        return word.to_string();
    }
    let mut chars = word.chars();
    match chars.next() {
        Some(first) => {
            let mut out = String::with_capacity(word.len());
            out.push(first.to_ascii_uppercase());
            out.push_str(chars.as_str());
            out
        }
        None => String::new(),
    }
}

fn same_alpha_ignoring_apos(word: &str, raw_alpha_lower: &str) -> bool {
    let mut it = word
        .bytes()
        .filter(|b| b.is_ascii_alphabetic())
        .map(|b| b.to_ascii_lowercase());
    for rb in raw_alpha_lower.bytes() {
        match it.next() {
            Some(wb) if wb == rb => {}
            _ => return false,
        }
    }
    it.next().is_none()
}

/// Prior of `sooo`, `yesss`, `aaaa`, `hahaahah` and the like, which people type on purpose. A letter
/// that is double anyway has to be repeated once more than others (`alll` is a key that bounced).
fn expressive_log_prob(alpha: &str, lexicon: &Lexicon) -> Option<f32> {
    let b = alpha.as_bytes();
    let drawn_out = b.windows(3).any(|w| w[0] == w[1] && w[1] == w[2]);
    if !drawn_out {
        let made_of = |a: u8, z: u8| b.iter().all(|&c| c == a || c == z) && b.contains(&a) && b.contains(&z);
        let laugh = b.len() >= 4 && [b'a', b'e', b'i'].iter().any(|&v| made_of(b'h', v));
        return laugh.then_some(-10.5);
    }
    if b.iter().all(|&c| c == b[0]) {
        return Some(-11.0);
    }
    let as_bounce = |i: usize| format!("{}{}", &alpha[..i], &alpha[i + 1..]);
    if let Some(i) = (0..b.len() - 2).find(|&i| b[i] == b[i + 1] && b[i] == b[i + 2]) {
        let run = b[i..].iter().take_while(|&&c| c == b[i]).count();
        let doubled = lexicon.lookup_alpha(&as_bounce(i)).map(|found| found.2);
        let single = lexicon.lookup_alpha(&format!("{}{}", &alpha[..i], &alpha[i + 2..])).map(|found| found.2);
        if run == 3 && doubled > single {
            return None;
        }
    }
    // Every way to bring the drawn-out letters back to one or two; words have few of them.
    let mut bases = vec![String::with_capacity(b.len())];
    let mut i = 0;
    while i < b.len() {
        let run = b[i..].iter().take_while(|&&c| c == b[i]).count();
        let c = b[i] as char;
        if run >= 4 && bases.len() < 8 {
            let doubled: Vec<String> = bases.iter().map(|s| format!("{s}{c}{c}")).collect();
            bases.iter_mut().for_each(|s| s.push(c));
            bases.extend(doubled);
        } else {
            let keep = if run >= 3 { 1 } else { run };
            bases.iter_mut().for_each(|s| s.extend(std::iter::repeat_n(c, keep)));
        }
        i += run;
    }
    bases
        .iter()
        .filter_map(|s| lexicon.lookup_alpha(s))
        .map(|(_, _, lp)| (lp - 3.0).clamp(-14.0, -8.5))
        .max_by(f32::total_cmp)
}

/// The subtitles behind the lexicon contain missed spaces, so `inthe` and `doyou` are in it. They are
/// recognised by being no more frequent than now and then forgetting the space of that pair explains.
/// Real compounds (`login`, `overall`) are much more frequent than that.
fn is_run_on(alpha: &str, lexicon: &Lexicon, lm: &HybridLanguageModel) -> bool {
    const MISSED_SPACE_LP: f32 = -5.5;
    let Some((_, _, word_lp)) = lexicon.lookup_alpha(alpha) else {
        return false;
    };
    (1..alpha.len()).any(|i| {
        let (Some((_, w1, lp1)), Some((_, w2, lp2))) =
            (lexicon.lookup_alpha(&alpha[..i]), lexicon.lookup_alpha(&alpha[i..]))
        else {
            return false;
        };
        let bonus = lm.ngram.context_bonus(None, Some(w1), w2);
        bonus > 0.0 && word_lp < lp1 + lp2 + bonus + MISSED_SPACE_LP
    })
}

/// True if one half of a split is a common prefix or suffix, so that the two halves are more likely
/// one unlisted word (`de motivated`, `governor ship`) than two.
fn splits_off_affix(w1: &str, w2: &str) -> bool {
    matches!(
        w1,
        "de" | "re" | "un" | "co" | "ex" | "mc" | "bi" | "non" | "pre" | "pro" | "mis" | "dis" | "sub" | "tri"
            | "anti" | "auto" | "semi" | "mini" | "mega" | "ultra" | "multi" | "inter" | "trans" | "hyper"
    ) || matches!(
        w2,
        "al" | "an" | "ed" | "en" | "er" | "es" | "ic" | "ly" | "ie" | "ism" | "ist" | "ion" | "ing" | "ish"
            | "ize" | "age" | "ship" | "able" | "less" | "ness" | "ment" | "hood" | "ally" | "ation"
    )
}

/// `he was ill` and `the dog has its bed` are more common than `if he was I'll go` and `if you have it's fine`.
fn clause_after_verb(prev1: Option<&str>, cand: &str) -> Option<f32> {
    let prev1 = prev1?.to_ascii_lowercase();
    match prev1.as_str() {
        "was" | "were" | "be" | "been" | "being" if cand.eq_ignore_ascii_case("i'll") => Some(I_LL_AFTER_BE),
        "has" | "have" | "had" | "having" if cand.eq_ignore_ascii_case("it's") => Some(IT_S_AFTER_HAVE),
        _ => None,
    }
}

/// `it's`, `we'll`, `I'm` start a clause, so they do not follow a preposition (`on its`, `of its`)
/// unless that belongs to the verb before it (`come on it's late`), and even less a word that is still
/// waiting for its noun or verb (`your id`, `the shell`, `I wed`).
fn misplaced_clause(prev2: Option<&str>, prev1: Option<&str>, cand: &str) -> f32 {
    let is = |w: Option<&str>, list: &[&str]| w.is_some_and(|w| list.iter().any(|l| w.eq_ignore_ascii_case(l)));
    let subject = cand.split_once('\'').map(|(p, _)| p);
    if !is(subject, &["i", "you", "he", "she", "it", "we", "they", "let"]) {
        return 0.0;
    }
    // Only for those that are a different word without the apostrophe. Not after `her` or `you`: `tell her
    // I'd call`.
    let twins = ["it's", "i'd", "i'll", "he'll", "she'll", "we'll", "we're", "we'd", "she'd", "let's"];
    let unfinished = [
        "the", "a", "an", "my", "your", "his", "our", "their", "every", "each", "i", "he", "she", "we", "they",
        "very",
    ];
    if is(Some(cand), &twins) && is(prev1, &unfinished) {
        return CLAUSE_INSIDE_PHRASE;
    }
    if let Some(penalty) = clause_after_verb(prev1, cand) {
        return penalty;
    }
    let after_preposition = is(
        prev1,
        &[
            "of", "on", "in", "at", "by", "with", "from", "into", "onto", "to", "under", "through",
            "against", "between", "without", "within", "behind", "around", "across",
        ],
    ) && !is(prev2, &["come", "hold", "hang", "go", "going", "carry", "keep", "move", "log", "back"]);
    if after_preposition {
        CLAUSE_AFTER_PREPOSITION
    } else {
        0.0
    }
}

fn is_ascii_vowel(b: u8) -> bool {
    matches!(b, b'a' | b'e' | b'i' | b'o' | b'u')
}

/// True for short consonant-vowel-consonant stems (`run`, `stop`, `tap`, `get`, `sit`) that
/// double their final consonant in English (`running`, `stopped`) rather than taking raw `-ing`/`-ed`.
fn is_short_cvc(stem: &str) -> bool {
    let b = stem.as_bytes();
    let n = b.len();
    if n < 3 || n > 4 {
        return false;
    }
    let last = b[n - 1];
    let prev = b[n - 2];
    let prev2 = b[n - 3];
    !is_ascii_vowel(last)
        && !matches!(last, b'w' | b'x' | b'y')
        && is_ascii_vowel(prev)
        && !is_ascii_vowel(prev2)
}

fn is_blocked_morph_stem(stem: &str) -> bool {
    matches!(
        stem,
        // Closed-class function words & pronouns that should never take regular inflection suffixes.
        "the" | "and" | "you" | "for" | "not" | "but" | "him" | "her" | "our" | "who"
            | "why" | "how" | "now" | "was" | "are" | "has" | "had" | "did" | "all"
            | "any" | "too" | "very" | "just" | "also" | "with" | "from" | "into"
            | "that" | "this" | "they" | "them" | "were" | "been" | "have" | "will"
            | "what" | "when" | "where" | "which" | "there" | "their" | "would"
            | "could" | "should" | "because" | "thee" | "its" | "his" | "she"
            // High-frequency irregular verbs & CVC-typo traps (`haved`, `maked`, `cuting`, `siting`, `runing`).
            | "make" | "take" | "come" | "give" | "write" | "cute" | "site" | "rune"
    )
}

fn lookup_stem_lp(stem: &str, lexicon: &Lexicon, brain: &PersonalBrain, min_len: usize) -> Option<f32> {
    if stem.len() < min_len || is_blocked_morph_stem(stem) {
        return None;
    }
    if let Some((_, canon, lp)) = lexicon.lookup_alpha(stem) {
        // Never treat apostrophe contractions (`don't`, `can't`, `didn't`) as morphological stems!
        if canon.contains('\'') {
            return None;
        }
        return Some(lp);
    }
    if brain.learned_words.contains_key(stem) {
        return Some(-6.5);
    }
    None
}

fn lookup_suffix_stem_lp(w: &str, lexicon: &Lexicon, brain: &PersonalBrain) -> Option<f32> {
    // -ied / -ies / -ier / -iest / -ily / -iness -> stem + 'y'
    for suf in ["iness", "iest", "ied", "ies", "ier", "ily"] {
        if let Some(base) = w.strip_suffix(suf) {
            if base.len() >= 2 && !is_ascii_vowel(base.as_bytes()[base.len() - 1]) {
                let with_y = format!("{base}y");
                if let Some(lp) = lookup_stem_lp(&with_y, lexicon, brain, 3) {
                    return Some(lp);
                }
            }
        }
    }

    // -ed (direct stem, stem + 'e', or doubled final consonant)
    if let Some(base) = w.strip_suffix("ed") {
        if base.len() >= 3 {
            let short_cvc = is_short_cvc(base);
            if !short_cvc {
                if let Some(lp) = lookup_stem_lp(base, lexicon, brain, 3) {
                    return Some(lp);
                }
            }
            if !short_cvc || lexicon.lookup_alpha(base).is_none() {
                let with_e = format!("{base}e");
                if let Some(lp) = lookup_stem_lp(&with_e, lexicon, brain, 4) {
                    if lp > -15.0 {
                        return Some(lp);
                    }
                }
            }
            let bb = base.as_bytes();
            if bb.len() >= 4 && bb[bb.len() - 1] == bb[bb.len() - 2] && !is_ascii_vowel(bb[bb.len() - 1]) {
                if let Some(lp) = lookup_stem_lp(&base[..bb.len() - 1], lexicon, brain, 3) {
                    return Some(lp);
                }
            }
        }
    }

    // -ing (direct non-silent-e stem, stem + 'e', or doubled final consonant)
    if let Some(base) = w.strip_suffix("ing") {
        if base.len() >= 3 {
            let short_cvc = is_short_cvc(base);
            let ends_silent_e = base.ends_with('e')
                && !(base.ends_with("ee") || base.ends_with("ye") || base.ends_with("oe"));
            if !ends_silent_e && !short_cvc {
                if let Some(lp) = lookup_stem_lp(base, lexicon, brain, 3) {
                    return Some(lp);
                }
            }
            if !short_cvc || lexicon.lookup_alpha(base).is_none() {
                let with_e = format!("{base}e");
                if let Some(lp) = lookup_stem_lp(&with_e, lexicon, brain, 4) {
                    if lp > -15.0 {
                        return Some(lp);
                    }
                }
            }
            let bb = base.as_bytes();
            if bb.len() >= 4 && bb[bb.len() - 1] == bb[bb.len() - 2] && !is_ascii_vowel(bb[bb.len() - 1]) {
                if let Some(lp) = lookup_stem_lp(&base[..bb.len() - 1], lexicon, brain, 3) {
                    return Some(lp);
                }
            }
        }
    }

    // -es (after s/x/z/ch/sh/o) and -s (regular plural / 3rd-person singular, min_len=4 to avoid junk like `thes`/`fors`)
    if let Some(base) = w.strip_suffix("es") {
        if base.ends_with('s')
            || base.ends_with('x')
            || base.ends_with('z')
            || base.ends_with("ch")
            || base.ends_with("sh")
            || base.ends_with('o')
        {
            if let Some(lp) = lookup_stem_lp(base, lexicon, brain, 3) {
                return Some(lp);
            }
        }
    }
    if let Some(base) = w.strip_suffix('s') {
        if !base.ends_with('s') {
            if let Some(lp) = lookup_stem_lp(base, lexicon, brain, 4) {
                return Some(lp);
            }
        }
    }

    // -er / -est
    for suf in ["est", "er"] {
        if let Some(base) = w.strip_suffix(suf) {
            if base.len() >= 3 {
                let short_cvc = is_short_cvc(base);
                if !short_cvc {
                    if let Some(lp) = lookup_stem_lp(base, lexicon, brain, 3) {
                        return Some(lp);
                    }
                }
                if !short_cvc || lexicon.lookup_alpha(base).is_none() {
                    let with_e = format!("{base}e");
                    if let Some(lp) = lookup_stem_lp(&with_e, lexicon, brain, 4) {
                        if lp > -15.0 {
                            return Some(lp);
                        }
                    }
                }
                let bb = base.as_bytes();
                if bb.len() >= 4 && bb[bb.len() - 1] == bb[bb.len() - 2] && !is_ascii_vowel(bb[bb.len() - 1]) {
                    if let Some(lp) = lookup_stem_lp(&base[..bb.len() - 1], lexicon, brain, 3) {
                        return Some(lp);
                    }
                }
            }
        }
    }

    // Productive derivational suffixes (`-ly`, `-ness`, `-ment`, `-less`, `-ful`, `-able`, `-ible`, `-ish`, `-ize`, `-ized`, `-izing`)
    for suf in [
        "izing", "ising", "ized", "ised", "ness", "ment", "less", "able", "ible", "ful", "ish",
        "ize", "ise", "ly",
    ] {
        if let Some(base) = w.strip_suffix(suf) {
            if let Some(lp) = lookup_stem_lp(base, lexicon, brain, 4) {
                return Some(lp);
            }
            if matches!(suf, "able" | "ible" | "ize" | "ise" | "ized" | "ised" | "izing" | "ising") {
                let with_e = format!("{base}e");
                if let Some(lp) = lookup_stem_lp(&with_e, lexicon, brain, 4) {
                    return Some(lp);
                }
            }
        }
    }

    None
}

/// Zero-byte productive English morphology recognizer: expands a 47k lexicon to ~250k+ words
/// (`autocorrected`, `uninstalled`, `retyping`, `swiped`, `smoothly`, etc.) while rejecting
/// contractions (`donts`), function-word typos (`thes`, `fors`), irregulars (`haved`), and CVC typos (`runing`, `cuting`).
pub fn morphological_log_prob(word: &str, lexicon: &Lexicon, brain: &PersonalBrain) -> Option<f32> {
    if word.len() < 4 || !word.bytes().all(|b| b.is_ascii_alphabetic()) {
        return None;
    }
    let lower = word.to_ascii_lowercase();
    if lexicon.misspellings.contains_key(&lower) {
        return None;
    }
    if let Some(stem_lp) = lookup_suffix_stem_lp(&lower, lexicon, brain) {
        return Some((stem_lp - 2.2).clamp(MORPH_LP_FLOOR, -9.5));
    }

    // The lexicon is American; `organisation`, `colourful`, `analysed` are not mistakes.
    for (british, american) in [("is", "iz"), ("our", "or"), ("ys", "yz")] {
        for (at, _) in lower.match_indices(british) {
            let end = at + british.len();
            let known_spot = match british {
                "our" => true,
                _ => ["e", "i", "a"].iter().any(|v| lower[end..].starts_with(v)),
            };
            if at >= 3 && known_spot {
                let us = format!("{}{american}{}", &lower[..at], &lower[end..]);
                if let Some((_, _, lp)) = lexicon.lookup_alpha(&us) {
                    return Some((lp - 1.0).clamp(-14.0, -9.0));
                }
            }
        }
    }

    const PREFIXES: &[&str] = &[
        "super", "under", "inter", "micro", "macro", "multi", "auto", "anti", "semi", "over",
        "pre", "non", "mis", "dis", "sub", "out", "un", "re",
    ];
    for &pfx in PREFIXES {
        if let Some(rest) = lower.strip_prefix(pfx) {
            if rest.len() < 4 {
                continue;
            }
            if let Some(lp) = lookup_stem_lp(rest, lexicon, brain, 4) {
                return Some((lp - 2.3).clamp(MORPH_LP_FLOOR, -9.5));
            }
            if let Some(lp) = lookup_suffix_stem_lp(rest, lexicon, brain) {
                return Some((lp - 2.5).clamp(MORPH_LP_FLOOR, -9.8));
            }
        }
    }
    None
}

fn is_valid_possessive_or_contraction(raw: &str, lexicon: &Lexicon, brain: &PersonalBrain) -> bool {
    let Some(pos) = raw.find('\'') else {
        return false;
    };
    if pos == 0 {
        return false;
    }
    let stem = &raw[..pos];
    let suffix = &raw[pos + 1..];
    if suffix.contains('\'') {
        return false;
    }
    let stem_l = stem.to_ascii_lowercase();
    // Trailing apostrophe: plural possessives (`dogs'`, `parents'`, `Chris'`) or closing single quotes (`'hello'`).
    if suffix.is_empty() {
        return stem_l.len() >= 2
            && (stem_l.ends_with('s')
                || lexicon.lookup_alpha(&stem_l).is_some()
                || brain.learned_words.contains_key(&stem_l));
    }
    let suf_l = suffix.to_ascii_lowercase();
    let valid_suffix = matches!(suf_l.as_str(), "s" | "t" | "m" | "d" | "ll" | "ve" | "re");
    if !valid_suffix {
        return false;
    }
    if suf_l == "s" && stem_l.len() >= 2 {
        return true; // Any possessive (`David's`, `FluxKey's`, `keyboard's`, `friend's`).
    }
    let alpha_full: String = raw
        .chars()
        .filter(|c| c.is_ascii_alphabetic())
        .map(|c| c.to_ascii_lowercase())
        .collect();
    lexicon.lookup_alpha(&stem_l).is_some()
        || lexicon.lookup_alpha(&alpha_full).is_some()
        || brain.learned_words.contains_key(&stem_l)
}

fn is_classic_merge_compound(word: &str) -> bool {
    matches!(
        word.to_ascii_lowercase().as_str(),
        "together" | "forget" | "anything" | "something" | "everything" | "nothing"
            | "without" | "because" | "cannot" | "someone" | "anyone" | "everyone"
            | "nobody" | "somebody" | "anybody" | "everybody" | "myself" | "yourself"
            | "himself" | "herself" | "itself" | "ourselves" | "themselves" | "whenever"
            | "wherever" | "whatever" | "whoever" | "however" | "otherwise" | "therefore"
            | "meanwhile" | "tonight" | "today" | "tomorrow" | "weekend" | "birthday"
            | "keyboard" | "backspace" | "autocorrect" | "understand" | "already"
            | "always" | "almost" | "sometimes" | "somewhere" | "anywhere" | "everywhere"
            | "nowhere" | "outside" | "inside" | "instead" | "within" | "software"
            | "hardware" | "password" | "airport" | "homework" | "notebook" | "website"
            | "download" | "upload" | "screenshot" | "voicemail" | "playlist" | "smartphone"
            | "headphones" | "football" | "newspaper" | "rainbow" | "sunshine"
    )
}

fn is_merge_stopword(w1: &str) -> bool {
    matches!(
        w1,
        "the" | "and" | "for" | "not" | "but" | "you" | "are" | "was" | "has" | "had"
            | "can" | "may" | "his" | "her" | "our" | "all" | "one" | "two" | "new"
            | "old" | "big" | "get" | "got" | "let" | "put" | "set" | "run" | "see"
            | "saw" | "say" | "out" | "off" | "own" | "use" | "try" | "too" | "how"
            | "who" | "why" | "now" | "its" | "she" | "him" | "did" | "that" | "this"
            | "with" | "from" | "have" | "will" | "were" | "they" | "them" | "just"
            | "per" | "hand" | "break" | "bar" | "man" | "pack" | "fat" | "rat" | "hat"
            | "heat" | "star" | "sea" | "leg" | "forgot" | "guns"
    )
}

fn is_separable_phrasal_pair(w1: &str, w2: &str) -> bool {
    matches!(
        (w1, w2),
        ("every", "day") | ("every", "one") | ("some", "time") | ("any", "more")
            | ("any", "way") | ("work", "out") | ("check", "out") | ("break", "down")
            | ("turn", "over") | ("take", "over") | ("hand", "out") | ("stand", "by")
            | ("make", "up") | ("pick", "up") | ("wake", "up") | ("back", "up")
            | ("set", "up") | ("log", "in") | ("sign", "in") | ("far", "away")
            | ("run", "away") | ("all", "right")
    )
}

/// Fast bounded edit distance (`0`, `1`, or `>= 2`) for matching personal learned words.
fn quick_edit_dist(a: &str, b: &str) -> usize {
    if a == b {
        return 0;
    }
    let ab = a.as_bytes();
    let bb = b.as_bytes();
    let la = ab.len();
    let lb = bb.len();
    if la.abs_diff(lb) > 1 {
        return 2;
    }
    if la == lb {
        let mut diffs = 0usize;
        for i in 0..la {
            if !ab[i].eq_ignore_ascii_case(&bb[i]) {
                diffs += 1;
                if diffs > 1 {
                    return 2;
                }
            }
        }
        diffs
    } else {
        let (shorter, longer) = if la < lb { (ab, bb) } else { (bb, ab) };
        let mut i = 0usize;
        let mut j = 0usize;
        let mut skipped = false;
        while i < shorter.len() && j < longer.len() {
            if shorter[i].eq_ignore_ascii_case(&longer[j]) {
                i += 1;
                j += 1;
            } else if !skipped {
                skipped = true;
                j += 1;
            } else {
                return 2;
            }
        }
        1
    }
}
