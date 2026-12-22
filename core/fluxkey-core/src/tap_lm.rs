//! Neural tap decoder: asks a keyboard language model which word a sequence of imprecise taps meant.
//!
//! Models trained for this (`GgufTransformerLm::supports_tap_decoding`) read
//!
//! ```text
//! <s> context-tokens <XBU> tap tap tap <XBC>
//! ```
//!
//! and continue with the tokens of the intended word. Each tap is one input embedding: the average
//! of the `<CHAR_x>` embeddings of the letters it could have hit, weighted by `CharMix`. Spaces are
//! stored at the end of tokens, so a word is complete at the first token ending in U+2581. Without
//! the tap section the same network continues the context, which gives next-word prediction.
//!
//! The model's KV cache is the only expensive state. `TapDecoder` keeps the wanted slot sequence and
//! the model reuses the longest prefix it already holds, so typing a letter costs one transformer
//! step, backspace costs none, and a changed context is recomputed exactly as far as needed.
//!
//! Everything that runs the network takes a `stop` closure polled before each step (a step is the
//! unit of latency) and returns `Halt::Stopped` once it fires. Partial results are never returned;
//! finished KV slots are kept, so asking again resumes the work. `Halt::Failed` means the request
//! itself cannot be answered and must not be retried.

pub use crate::gguf_lm::Halt;
use crate::gguf_lm::{CharMix, GgufTransformerLm, Slot, TapTokens};
use crate::spatial::SpatialModel;
use crate::types::{letter_idx, KeyGeom, TapPoint};

/// Polled before every transformer step; returning `true` abandons the call.
pub type Stop<'a> = &'a dyn Fn() -> bool;

/// `CharMix::from_spatial` sharpness that comes closest to the shares the network was trained on.
pub const SHARPNESS: f32 = 1.25;
/// Taps beyond this many are ignored by the model (they still count for `pop_tap`).
pub const MAX_TAPS: usize = 40;
/// Longest word `propose` and `predict_next` can produce, in tokens.
pub const MAX_WORD_TOKENS: usize = 10;

/// Steps `propose` may add to look at what its beam dropped. Only unsure predictions use them.
const EXTRA_STEPS: usize = 12;
/// A letter must hold this share of a tap to be passed to the model.
const MIN_LETTER_SHARE: f32 = 0.05;
/// A case variant this many nats behind (under 0.1%) is not worth a step.
const NEGLIGIBLE: f32 = 7.0;
const BAD_STEP: Halt = Halt::Failed("the network rejected a token");
/// Radius of the disc a tap covers, in key widths.
const TAP_RADIUS: f64 = 0.292;

/// Capitals the user asked for (shift or caps lock); restricts which tokens may be produced.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum Capitals {
    /// Typed in lower case: the model chooses the case.
    #[default]
    Any,
    /// The first letter is a capital: the first token must not start with a lower-case letter.
    First,
    /// Two or more letters, all capitals: no lower-case letters anywhere.
    All,
}

#[derive(Debug, Clone, Copy)]
pub struct ScoreOptions {
    /// Add the probability of the same word with its first letter in the other case ("hello" also
    /// counts "Hello"). Words with capitals after the first letter are always scored as written.
    pub fold_initial_case: bool,
    /// Multiply in the probability that the model ends its output after the word. Needed to compare
    /// phrases ("in the") with single words ("in") fairly; costs one more step per word.
    pub require_end: bool,
    /// Give up on words whose prefix is already this many nats behind the best complete word.
    pub prune_margin: f32,
    /// Upper bound on transformer steps for the call, spent on the most probable prefixes first. A
    /// small limit leaves words without a usable score: see `WordScore::exact`.
    pub max_steps: usize,
}

impl Default for ScoreOptions {
    fn default() -> Self {
        Self {
            fold_initial_case: true,
            require_end: false,
            prune_margin: 12.0,
            max_steps: 64,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct WordScore {
    /// Natural log of `P(word | context, taps)`; `-inf` for words the protocol cannot produce.
    pub logp: f32,
    /// False if the word was not followed to its end. `logp` is then the probability of the part
    /// that was, which is an upper bound. If `prune_margin` ended it, the unknown part is at least
    /// that far below the best word. If `max_steps` ran out or the KV cache is full, the bound says
    /// little: it can lie above the best word, so do not rank by it.
    pub exact: bool,
}

#[derive(Debug, Clone, PartialEq)]
pub struct Proposal {
    pub word: String,
    /// Log-probability of the token sequence that produced the word, equal to its exact-case
    /// `score` when `canonical`.
    pub logp: f32,
    /// True if the model spelled the word with the tokens the tokenizer would use.
    pub canonical: bool,
}

/// What precedes the word being scored.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Mode {
    /// Context and taps.
    Taps,
    /// Context only.
    Next,
}

/// Where in a word the next token goes.
#[derive(Clone, Copy)]
struct Place {
    word_start: bool,
    prev: Option<usize>,
}

const PLACE_ROOT: Place = Place {
    word_start: true,
    prev: None,
};

/// Log-softmax over the whole vocabulary.
#[derive(Default)]
struct Dist {
    lp: Vec<f32>,
    /// Probability of all tokens containing a symbol, `<XEC>` excluded.
    symbol_mass: f32,
}

// Token classes.
const SYMBOL: u8 = 1; // contains a symbol: its probability counts as "the word ends here"
const BANNED: u8 = 2; // never produced
const ENDS_WORD: u8 = 4; // ends in U+2581
const NOT_FIRST: u8 = 8; // cannot start a word
const LOWER_FIRST: u8 = 16;
const HAS_LOWER: u8 = 32;

const SP: char = '\u{2581}';

/// ASCII punctuation except the apostrophe and the hyphen, which are part of words, and the ASCII
/// tab and line breaks.
fn is_symbol(c: char) -> bool {
    (c.is_ascii_punctuation() && !matches!(c, '\'' | '-')) || matches!(c, '\t'..='\r')
}

/// Which tokens may follow, and with what probability.
struct Rules {
    class: Vec<u8>,
    symbols: Vec<usize>,
    tok: TapTokens,
    dash: Option<usize>,
    caps: Capitals,
}

impl Rules {
    fn new(lm: &GgufTransformerLm, tok: TapTokens) -> Self {
        let mut class = vec![BANNED; lm.n_logits()];
        let mut symbols = Vec::new();
        for (id, (c, p)) in class.iter_mut().zip(lm.pieces()).enumerate() {
            let first = p.chars().next();
            let bits = [
                (p.contains(is_symbol), SYMBOL),
                (p == "-\u{2581}" || p.is_empty(), BANNED),
                (p.ends_with(SP), ENDS_WORD),
                (
                    matches!(first, Some('\'' | '-')) || p.chars().all(|c| c == SP),
                    NOT_FIRST,
                ),
                (first.is_some_and(|c| c.is_ascii_lowercase()), LOWER_FIRST),
                (p.chars().any(|c| c.is_ascii_lowercase()), HAS_LOWER),
            ];
            *c = bits.iter().filter(|b| b.0).fold(0, |acc, b| acc | b.1);
            if *c & SYMBOL != 0 && id != tok.xec {
                symbols.push(id);
            }
        }
        Self {
            class,
            symbols,
            dash: lm.pieces().iter().position(|p| p == "-"),
            tok,
            caps: Capitals::Any,
        }
    }

    fn ends_word(&self, tok: usize) -> bool {
        self.class[tok] & ENDS_WORD != 0
    }

    fn after(&self, tok: usize) -> Place {
        Place {
            word_start: self.ends_word(tok),
            prev: Some(tok),
        }
    }

    /// Fill `dist` from the logits after the model's last slot.
    fn load(&self, lm: &mut GgufTransformerLm, dist: &mut Dist) -> Result<(), Halt> {
        dist.lp.resize(lm.n_logits(), 0.0);
        if !lm.logits_into(&mut dist.lp) {
            return Err(Halt::Failed("no logits after the last slot"));
        }
        let max = dist.lp.iter().copied().fold(f32::NEG_INFINITY, f32::max);
        let sum: f64 = dist.lp.iter().map(|&l| f64::from((l - max).exp())).sum();
        if !(sum.is_finite() && sum > 0.0) {
            return Err(Halt::Failed("logits are not finite"));
        }
        let norm = max + sum.ln() as f32;
        dist.lp.iter_mut().for_each(|l| *l -= norm);
        dist.symbol_mass = self.symbols.iter().map(|&i| dist.lp[i].exp()).sum();
        Ok(())
    }

    /// May the protocol produce `tok` at `at`?
    #[inline]
    fn allowed(&self, tok: usize, at: Place, mode: Mode) -> bool {
        let Some(&class) = self.class.get(tok) else {
            return false;
        };
        if tok == self.tok.xec {
            // Ends the output, so it needs a word before it.
            return mode == Mode::Taps && at.prev.is_some();
        }
        let blocked = class & (SYMBOL | BANNED) != 0
            || (at.word_start && class & NOT_FIRST != 0)
            || (at.prev == Some(tok) && self.dash == Some(tok))
            || match self.caps {
                Capitals::Any => false,
                Capitals::First => at.prev.is_none() && class & LOWER_FIRST != 0,
                Capitals::All => class & HAS_LOWER != 0,
            };
        !blocked
    }

    fn spells(&self, ids: &[usize], mode: Mode) -> bool {
        let mut at = PLACE_ROOT;
        !ids.is_empty()
            && ids.iter().all(|&tok| {
                let ok = self.allowed(tok, at, mode);
                if ok {
                    at = self.after(tok);
                }
                ok
            })
    }

    /// Log-probability of `tok` at `at`, or `-inf` if it is not allowed there.
    #[inline]
    fn logp(&self, dist: &Dist, tok: usize, at: Place, mode: Mode) -> f32 {
        if !self.allowed(tok, at, mode) {
            return f32::NEG_INFINITY;
        }
        if tok == self.tok.space {
            // "word," and "word?" are the word ending, so symbols count as the space. Outside the
            // tap section `<XEC>` is just another symbol.
            let xec = if mode == Mode::Next {
                dist.lp[self.tok.xec].exp()
            } else {
                0.0
            };
            return (dist.lp[tok].exp() + dist.symbol_mass + xec).ln();
        }
        dist.lp[tok]
    }
}

/// One node of the beam search tree.
struct Hyp {
    parent: Option<usize>,
    tok: usize,
    logp: f32,
    depth: usize,
}

/// A tap-decoding session. Owns its model: the KV cache is private to one user at a time. Load the
/// same file twice for two users; the weights are shared through the page cache.
pub struct TapDecoder {
    lm: GgufTransformerLm,
    rules: Rules,
    window: String,
    /// `<s>` and the context tokens.
    ctx: Vec<Slot>,
    /// What next-word prediction adds to an empty context: the text " ", which is a token of its own
    /// or nothing, depending on the tokenizer. The tap protocol leaves an empty context out.
    blank: Vec<Slot>,
    taps: Vec<CharMix>,
    /// Scratch for the slot sequence handed to the model.
    want: Vec<Slot>,
    /// Distributions of the first word token, after the taps and after the bare context.
    tap_root: Dist,
    tap_root_ok: bool,
    next_root: Dist,
    next_root_ok: bool,
    /// Distributions along the current path while scoring, one per depth.
    path: Vec<Dist>,
    /// Saved KV rows of beam hypotheses.
    rows: Vec<u16>,
}

impl TapDecoder {
    /// Fails if the model was not trained for tap decoding.
    pub fn new(lm: GgufTransformerLm) -> Result<Self, String> {
        let tok = *lm.tap_tokens()?;
        let ctx = vec![Slot::Token(lm.bos_token())];
        Ok(Self {
            rules: Rules::new(&lm, tok),
            blank: lm.encode(" ", false).into_iter().map(Slot::Token).collect(),
            lm,
            window: String::new(),
            ctx,
            taps: Vec::new(),
            want: Vec::new(),
            tap_root: Dist::default(),
            tap_root_ok: false,
            next_root: Dist::default(),
            next_root_ok: false,
            path: Vec::new(),
            rows: Vec::new(),
        })
    }

    pub fn model(&self) -> &GgufTransformerLm {
        &self.lm
    }

    /// The model, for uses other than tap decoding. Whatever they leave in the KV cache is detected
    /// and recomputed by the next call here.
    pub fn model_mut(&mut self) -> &mut GgufTransformerLm {
        &mut self.lm
    }

    /// The part of the text before the cursor the model currently sees.
    pub fn context(&self) -> &str {
        &self.window
    }

    pub fn taps(&self) -> &[CharMix] {
        &self.taps
    }

    /// Restrict capitals for all following calls. Costs no transformer step.
    pub fn set_capitals(&mut self, caps: Capitals) {
        self.rules.caps = caps;
    }

    /// Set the text before the word being typed (without the partial word itself) and bring the KV
    /// cache up to date. See `context_window` for how much of it is used.
    pub fn set_context(&mut self, text: &str, stop: Stop) -> Result<(), Halt> {
        let window = context_window(text, &self.window);
        if window != self.window {
            // Leave room for `<XBU>`, the taps, `<XBC>` and a word with its end marker.
            let room = self
                .lm
                .max_slots()
                .saturating_sub(MAX_TAPS + MAX_WORD_TOKENS + 4);
            let ids = self.lm.encode(&window, false);
            self.ctx.truncate(1);
            self.ctx.extend(
                ids[ids.len().saturating_sub(room)..]
                    .iter()
                    .map(|&t| Slot::Token(t)),
            );
            self.window = window;
            self.tap_root_ok = false;
            self.next_root_ok = false;
        }
        if self.taps.is_empty() {
            self.lm.sync_slots(&self.ctx, false, stop)
        } else {
            self.warm_up(stop)
        }
    }

    /// Bring the KV cache up to date with context and taps. Before the first tap this runs the
    /// `<XBU>` step early.
    pub fn warm_up(&mut self, stop: Stop) -> Result<(), Halt> {
        self.build_want(false);
        self.lm.sync_slots(&self.want, false, stop)
    }

    fn build_want(&mut self, finished: bool) {
        self.want.clear();
        self.want.extend_from_slice(&self.ctx);
        self.want.push(Slot::Token(self.rules.tok.xbu));
        self.want
            .extend(self.taps.iter().take(MAX_TAPS).map(|&m| Slot::Mix(m)));
        if finished {
            self.want.push(Slot::Token(self.rules.tok.xbc));
        }
    }

    /// Append a tap and run its step. The tap is recorded even if `stop` fires.
    pub fn push_tap(&mut self, mix: CharMix, stop: Stop) -> Result<(), Halt> {
        self.taps.push(mix);
        self.tap_root_ok = false;
        self.warm_up(stop)
    }

    /// Remove the last tap. Runs no steps.
    pub fn pop_tap(&mut self) -> Option<CharMix> {
        let last = self.taps.pop()?;
        self.tap_root_ok = false;
        Some(last)
    }

    /// Change one tap; the following ones are recomputed.
    pub fn replace_tap(&mut self, index: usize, mix: CharMix, stop: Stop) -> Result<(), Halt> {
        *self
            .taps
            .get_mut(index)
            .ok_or(Halt::Failed("no such tap"))? = mix;
        self.tap_root_ok = false;
        self.warm_up(stop)
    }

    /// Replace the whole tap sequence, recomputing from the first difference. This alone covers
    /// typing, backspace and edits when the caller works from snapshots.
    pub fn set_taps(&mut self, taps: &[CharMix], stop: Stop) -> Result<(), Halt> {
        if self.taps != taps {
            self.taps.clear();
            self.taps.extend_from_slice(taps);
            self.tap_root_ok = false;
        }
        self.warm_up(stop)
    }

    pub fn clear_taps(&mut self) {
        self.taps.clear();
        self.tap_root_ok = false;
    }

    /// Close the tap section (one step) and compute the distribution of the first word token.
    /// Cached until context or taps change. Fails without taps.
    pub fn finish(&mut self, stop: Stop) -> Result<(), Halt> {
        if self.taps.is_empty() {
            return Err(Halt::Failed("no taps"));
        }
        if !self.tap_root_ok {
            self.build_want(true);
            self.lm.sync_slots(&self.want, true, stop)?;
            self.rules.load(&mut self.lm, &mut self.tap_root)?;
            self.tap_root_ok = true;
        }
        Ok(())
    }

    /// Make the root distribution of `mode` valid and the KV cache hold exactly its prefix.
    /// Returns the prefix length.
    fn enter(&mut self, mode: Mode, stop: Stop) -> Result<usize, Halt> {
        match mode {
            Mode::Taps => {
                self.finish(stop)?;
                self.build_want(true);
                self.lm.sync_slots(&self.want, false, stop)?;
                Ok(self.want.len())
            }
            Mode::Next => {
                self.want.clear();
                self.want.extend_from_slice(&self.ctx);
                if self.window.is_empty() {
                    self.want.extend_from_slice(&self.blank);
                }
                self.lm.sync_slots(&self.want, !self.next_root_ok, stop)?;
                if !self.next_root_ok {
                    self.rules.load(&mut self.lm, &mut self.next_root)?;
                    self.next_root_ok = true;
                }
                Ok(self.want.len())
            }
        }
    }

    /// `ln P(word | context, taps)` for each word with the default options. Words that are not
    /// `exact` get their upper bound; use `score_detailed` to tell them apart.
    pub fn score(&mut self, words: &[&str], stop: Stop) -> Result<Vec<f32>, Halt> {
        let scores = self.score_detailed(words, &ScoreOptions::default(), stop)?;
        Ok(scores.iter().map(|s| s.logp).collect())
    }

    /// Score words against the taps. Each word is spelled the way the tokenizer spells it, and words
    /// sharing leading tokens share their steps: a word that is a single token costs nothing beyond
    /// `finish`, others one step per distinct proper prefix.
    pub fn score_detailed(
        &mut self,
        words: &[&str],
        opts: &ScoreOptions,
        stop: Stop,
    ) -> Result<Vec<WordScore>, Halt> {
        self.score_in(Mode::Taps, words, opts, stop)
    }

    /// Like `score_detailed`, but given the context alone. Discards the KV slots of current taps.
    pub fn score_next(
        &mut self,
        words: &[&str],
        opts: &ScoreOptions,
        stop: Stop,
    ) -> Result<Vec<WordScore>, Halt> {
        self.score_in(Mode::Next, words, opts, stop)
    }

    fn score_in(
        &mut self,
        mode: Mode,
        words: &[&str],
        opts: &ScoreOptions,
        stop: Stop,
    ) -> Result<Vec<WordScore>, Halt> {
        let mut seqs: Vec<(Vec<usize>, usize)> = Vec::with_capacity(words.len() * 2);
        for (i, word) in words.iter().enumerate() {
            let other = opts
                .fold_initial_case
                .then(|| toggled_initial(word))
                .flatten();
            for w in std::iter::once(*word).chain(other.as_deref()) {
                let mut ids = self.lm.encode(w, false);
                if !self.rules.spells(&ids, mode) {
                    continue;
                }
                if opts.require_end && mode == Mode::Taps {
                    ids.push(self.rules.tok.xec);
                }
                seqs.push((ids, i));
            }
        }
        // Sorted, every trie node is a contiguous range.
        seqs.sort();
        seqs.dedup();

        let base = self.enter(mode, stop)?;
        let mut run = ScoreRun {
            seqs,
            mode,
            base,
            margin: opts.prune_margin,
            steps_left: opts.max_steps,
            best: f32::NEG_INFINITY,
            done: vec![f32::NEG_INFINITY; words.len()],
            bound: vec![f32::NEG_INFINITY; words.len()],
        };
        let mut path = std::mem::take(&mut self.path);
        let all = 0..run.seqs.len();
        let result = self.score_range(&mut run, &mut path, all, 0, 0.0, PLACE_ROOT, stop);
        self.path = path;
        self.lm.truncate_slots(base);
        result?;

        let scores = run.done.iter().zip(&run.bound).map(|(&done, &bound)| {
            let logp = log_add(done, bound);
            // An unfinished case variant does not matter if it cannot add anything visible.
            WordScore {
                logp,
                exact: logp - done < 1e-3 || logp == f32::NEG_INFINITY,
            }
        });
        Ok(scores.collect())
    }

    /// Score `seqs[range]`, which all start with the `depth` tokens now following the prefix.
    #[allow(clippy::too_many_arguments)]
    fn score_range(
        &mut self,
        run: &mut ScoreRun,
        path: &mut Vec<Dist>,
        range: std::ops::Range<usize>,
        depth: usize,
        logp: f32,
        at: Place,
        stop: Stop,
    ) -> Result<(), Halt> {
        // Children that still need a step: (log-probability so far, range of longer sequences).
        let mut open: Vec<(f32, std::ops::Range<usize>)> = Vec::new();
        let mut lo = range.start;
        while lo < range.end {
            let tok = run.seqs[lo].0[depth];
            let len = run.seqs[lo..range.end]
                .iter()
                .take_while(|s| s.0[depth] == tok)
                .count();
            let dist = match (depth, run.mode) {
                (0, Mode::Taps) => &self.tap_root,
                (0, Mode::Next) => &self.next_root,
                _ => &path[depth - 1],
            };
            let child = logp + self.rules.logp(dist, tok, at, run.mode);
            let mut i = lo;
            while i < lo + len && run.seqs[i].0.len() == depth + 1 {
                let w = run.seqs[i].1;
                run.done[w] = log_add(run.done[w], child);
                run.best = run.best.max(run.done[w]);
                i += 1;
            }
            if i < lo + len && child > f32::NEG_INFINITY {
                open.push((child, i..lo + len));
            }
            lo += len;
        }
        open.sort_by(|a, b| b.0.total_cmp(&a.0));
        for (child, range) in open {
            if run.seqs[range.clone()]
                .iter()
                .all(|&(_, w)| run.done[w] > child + NEGLIGIBLE)
            {
                // Only other-case variants of words already scored without them.
                continue;
            }
            let full = run.base + depth >= self.lm.max_slots();
            if child < run.best - run.margin || run.steps_left == 0 || full {
                for &(_, w) in &run.seqs[range] {
                    run.bound[w] = log_add(run.bound[w], child);
                }
                continue;
            }
            if stop() {
                return Err(Halt::Stopped);
            }
            run.steps_left -= 1;
            let tok = run.seqs[range.start].0[depth];
            self.lm.truncate_slots(run.base + depth);
            self.lm.push_slot(Slot::Token(tok)).ok_or(BAD_STEP)?;
            if path.len() <= depth {
                path.push(Dist::default());
            }
            self.rules.load(&mut self.lm, &mut path[depth])?;
            self.score_range(
                run,
                path,
                range,
                depth + 1,
                child,
                self.rules.after(tok),
                stop,
            )?;
        }
        Ok(())
    }

    /// The `k` most probable words for the taps, most probable first.
    pub fn propose(&mut self, k: usize, stop: Stop) -> Result<Vec<Proposal>, Halt> {
        self.beam(Mode::Taps, k, "", stop)
    }

    /// The `k` most probable next words after the context. Discards the KV slots of current taps.
    pub fn predict_next(&mut self, k: usize, stop: Stop) -> Result<Vec<Proposal>, Halt> {
        self.beam(Mode::Next, k, "", stop)
    }

    /// The most probable next words starting with `prefix` (ASCII case ignored). The protocol has no
    /// completion mode; this filters next-word prediction and takes the prefix literally, so it is
    /// for text whose letters are certain. Discards the KV slots of current taps.
    pub fn complete(&mut self, prefix: &str, k: usize, stop: Stop) -> Result<Vec<Proposal>, Halt> {
        self.beam(Mode::Next, k, prefix, stop)
    }

    fn beam(
        &mut self,
        mode: Mode,
        k: usize,
        prefix: &str,
        stop: Stop,
    ) -> Result<Vec<Proposal>, Halt> {
        if k == 0 {
            return Ok(Vec::new());
        }
        let base = self.enter(mode, stop)?;
        let mut path = std::mem::take(&mut self.path);
        if path.is_empty() {
            path.push(Dist::default());
        }
        let mut rows = std::mem::take(&mut self.rows);
        rows.clear();
        let found = self.beam_from(base, mode, k, prefix, &mut path[0], &mut rows, stop);
        self.path = path;
        self.rows = rows;
        self.lm.truncate_slots(base);
        found
    }

    #[allow(clippy::too_many_arguments)]
    fn beam_from(
        &mut self,
        base: usize,
        mode: Mode,
        k: usize,
        prefix: &str,
        dist: &mut Dist,
        rows: &mut Vec<u16>,
        stop: Stop,
    ) -> Result<Vec<Proposal>, Halt> {
        let width = k.max(3);
        let row_len = self.lm.slot_row_len();
        // Expanded hypotheses come first and own `rows[i * row_len..]`.
        let mut hyps: Vec<Hyp> = Vec::new();
        let mut next: Vec<Hyp> = Vec::new();
        let mut found: Vec<Proposal> = Vec::new();
        let root = match mode {
            Mode::Taps => &self.tap_root,
            Mode::Next => &self.next_root,
        };
        self.extend(root, mode, None, &hyps, width, prefix, &mut next);

        // Hypotheses beyond the beam width.
        let mut spare: Vec<Hyp> = Vec::new();
        loop {
            next.sort_by(|a, b| b.logp.total_cmp(&a.logp));
            let first_new = hyps.len();
            for h in next.drain(..) {
                if found.len() >= k && h.logp <= found[k - 1].logp {
                    // Extending a hypothesis only lowers its probability.
                    break;
                }
                if h.tok == self.rules.tok.xec || self.rules.ends_word(h.tok) {
                    self.add_found(&mut found, &hyps, &h);
                } else if h.depth < MAX_WORD_TOKENS {
                    let list = if hyps.len() - first_new < width {
                        &mut hyps
                    } else {
                        &mut spare
                    };
                    list.push(h);
                }
            }
            for i in first_new..hyps.len() {
                if found.len() >= k && hyps[i].logp <= found[k - 1].logp {
                    // Still give it a row so that indices and rows stay aligned.
                    rows.resize((i + 1) * row_len, 0);
                    continue;
                }
                self.expand(base, &hyps, i, rows, dist, stop)?;
                self.extend(dist, mode, Some(i), &hyps, width, prefix, &mut next);
            }
            if next.is_empty() {
                break;
            }
        }

        // The beam can drop the start of a word that would beat the last one found. Try those too,
        // most probable first. A confident model leaves none.
        for _ in 0..EXTRA_STEPS {
            let best = (0..spare.len()).max_by(|&a, &b| spare[a].logp.total_cmp(&spare[b].logp));
            let Some(h) = best.map(|i| spare.swap_remove(i)) else {
                break;
            };
            if found.len() >= k && h.logp <= found[k - 1].logp {
                break;
            }
            let i = hyps.len();
            hyps.push(h);
            self.expand(base, &hyps, i, rows, dist, stop)?;
            self.extend(dist, mode, Some(i), &hyps, width, prefix, &mut next);
            for h in next.drain(..) {
                if h.tok == self.rules.tok.xec || self.rules.ends_word(h.tok) {
                    self.add_found(&mut found, &hyps, &h);
                } else if h.depth < MAX_WORD_TOKENS {
                    spare.push(h);
                }
            }
        }
        found.truncate(k);
        Ok(found)
    }

    /// Run the step of hypothesis `i`, the first without a row in `rows`, and load what may follow it.
    fn expand(
        &mut self,
        base: usize,
        hyps: &[Hyp],
        i: usize,
        rows: &mut Vec<u16>,
        dist: &mut Dist,
        stop: Stop,
    ) -> Result<(), Halt> {
        if stop() {
            return Err(Halt::Stopped);
        }
        let row_len = self.lm.slot_row_len();
        self.lm.truncate_slots(base);
        for a in ancestors(hyps, i).into_iter().filter(|&a| a != i) {
            let row = &rows[a * row_len..(a + 1) * row_len];
            self.lm
                .restore_slot(Slot::Token(hyps[a].tok), row)
                .ok_or(BAD_STEP)?;
        }
        self.lm
            .push_slot(Slot::Token(hyps[i].tok))
            .ok_or(BAD_STEP)?;
        self.lm.save_slot(base + hyps[i].depth - 1, rows);
        self.rules.load(&mut self.lm, dist)
    }

    /// Append the most probable continuations of hypothesis `parent` to `out`.
    #[allow(clippy::too_many_arguments)]
    fn extend(
        &self,
        dist: &Dist,
        mode: Mode,
        parent: Option<usize>,
        hyps: &[Hyp],
        width: usize,
        prefix: &str,
        out: &mut Vec<Hyp>,
    ) {
        let (base_lp, depth, at) = match parent {
            Some(p) => (hyps[p].logp, hyps[p].depth, self.rules.after(hyps[p].tok)),
            None => (0.0, 0, PLACE_ROOT),
        };
        let typed: usize = match parent {
            Some(p) if !prefix.is_empty() => {
                let path = ancestors(hyps, p);
                path.iter()
                    .map(|&a| self.lm.pieces()[hyps[a].tok].len())
                    .sum()
            }
            _ => 0,
        };
        let rest = prefix.as_bytes().get(typed..).unwrap_or_default();
        // The best endings and the best open pieces compete separately: a finished word must not be
        // crowded out by likelier pieces that lead nowhere.
        let n = (2 * width).max(16);
        let mut top: [Vec<(f32, usize)>; 2] =
            [Vec::with_capacity(n + 1), Vec::with_capacity(n + 1)];
        for tok in 0..self.rules.class.len() {
            let lp = self.rules.logp(dist, tok, at, mode);
            let ends = tok == self.rules.tok.xec || self.rules.ends_word(tok);
            let list = &mut top[usize::from(ends)];
            if lp == f32::NEG_INFINITY || (list.len() == n && lp <= list[n - 1].0) {
                continue;
            }
            if !rest.is_empty() && !agrees(&self.lm.pieces()[tok], rest) {
                continue;
            }
            let i = list.partition_point(|t| t.0 >= lp);
            list.insert(i, (lp, tok));
            list.truncate(n);
        }
        out.extend(top.into_iter().flatten().map(|(lp, tok)| Hyp {
            parent,
            tok,
            logp: base_lp + lp,
            depth: depth + 1,
        }));
    }

    /// Record a completed word, keeping one entry per spelling and `found` sorted.
    fn add_found(&self, found: &mut Vec<Proposal>, hyps: &[Hyp], last: &Hyp) {
        let mut ids: Vec<usize> = match last.parent {
            Some(p) => ancestors(hyps, p).iter().map(|&a| hyps[a].tok).collect(),
            None => Vec::new(),
        };
        if last.tok != self.rules.tok.xec {
            ids.push(last.tok);
        }
        let text: String = ids.iter().map(|&t| self.lm.pieces()[t].as_str()).collect();
        let word = text.replace(SP, " ").trim().to_string();
        if word.is_empty() {
            return;
        }
        let canonical = self.lm.encode(&word, false) == ids;
        if let Some(i) = found.iter().position(|p| p.word == word) {
            // Found again with different tokens or ending: the likelier one counts.
            if found[i].logp >= last.logp {
                return;
            }
            found.remove(i);
        }
        let i = found.partition_point(|p| p.logp >= last.logp);
        found.insert(
            i,
            Proposal {
                word,
                logp: last.logp,
                canonical,
            },
        );
    }
}

struct ScoreRun {
    /// Token sequences to score with the index of the word each belongs to, sorted.
    seqs: Vec<(Vec<usize>, usize)>,
    mode: Mode,
    base: usize,
    margin: f32,
    steps_left: usize,
    best: f32,
    /// Per word: log-sum of its completed sequences.
    done: Vec<f32>,
    /// Per word: log-sum of the prefix probabilities of its abandoned sequences.
    bound: Vec<f32>,
}

/// Indices from the first token's hypothesis to `i`.
fn ancestors(hyps: &[Hyp], i: usize) -> Vec<usize> {
    let mut path: Vec<usize> = std::iter::successors(Some(i), |&a| hyps[a].parent).collect();
    path.reverse();
    path
}

/// Can a word whose remaining typed letters are `rest` continue with `piece`?
fn agrees(piece: &str, rest: &[u8]) -> bool {
    let body = piece.trim_end_matches(SP);
    let n = body.len().min(rest.len());
    body.as_bytes()[..n].eq_ignore_ascii_case(&rest[..n])
        && (body.len() >= rest.len() || body.len() == piece.len())
}

fn log_add(a: f32, b: f32) -> f32 {
    let (hi, lo) = if a >= b { (a, b) } else { (b, a) };
    if lo == f32::NEG_INFINITY {
        hi
    } else {
        hi + (lo - hi).exp().ln_1p()
    }
}

/// `word` with its first letter in the other case, if every other letter is lower case.
fn toggled_initial(word: &str) -> Option<String> {
    let mut chars = word.chars();
    let first = chars.next().filter(char::is_ascii_alphabetic)?;
    let rest = chars.as_str();
    if rest.chars().any(|c| c.is_ascii_uppercase()) {
        return None;
    }
    let first = if first.is_ascii_uppercase() {
        first.to_ascii_lowercase()
    } else {
        first.to_ascii_uppercase()
    };
    Some(format!("{first}{rest}"))
}

// How much context the model's own keyboard app gives it (FUTO Keyboard, LanguageModel.kt). Lengths
// are in UTF-16 units, as there.
const LONG_CHARS: usize = 70;
const LONG_SPACES: usize = 16;
const LAST_WORDS: usize = 5;
const MAX_CHARS: usize = 144;
/// The previous window is recognised by its first characters, if it is not too short for that.
const ANCHOR_CHARS: usize = 24;
const TOO_SHORT: usize = 12;

/// The part of the text before the cursor the model is shown.
///
/// Only the current line counts. If it has more than 70 characters or 16 spaces, the window is the
/// first of these that has not: the text after the last `.`, `?` or `!`; that text without its first
/// clause, its first two clauses, and so on (clauses end in a comma). If none is short enough it is
/// the last five words, or nothing if even those exceed 144 characters.
///
/// The text is taken to begin where the `previous` window began, if that can be found, so that the
/// window grows in place while text is appended and the KV cache stays valid.
///
/// Intended differences from FUTO Keyboard, which searches for the longest beginning of the previous
/// window, however short:
///   - a previous window of up to 12 characters is ignored. A single letter matches almost anywhere:
///     FUTO's rule turns "no" + " no" into the window "no".
///   - otherwise its first 24 characters have to occur as they are. After an edit inside them the
///     window starts over with the whole line.
///   - text that still begins with those characters keeps its beginning, even if they occur again.
///   - a carriage return ends a line too.
pub fn context_window(text: &str, previous: &str) -> String {
    let line = text.rsplit(['\n', '\r']).next().unwrap_or("").trim();
    let line = &line[window_start(line, previous)..];
    let sentence = line
        .rfind(['.', '?', '!'])
        .map_or(line, |i| line[i + 1..].trim());
    let clauses = sentence
        .match_indices(',')
        .map(|(i, _)| sentence[i + 1..].trim());

    let length = |s: &str| s.encode_utf16().count();
    let is_short = |s: &&str| length(s) <= LONG_CHARS && s.matches(' ').count() <= LONG_SPACES;
    let mut choices = [line, sentence].into_iter().chain(clauses);
    let window = choices.find(is_short).unwrap_or_else(|| {
        let clause = sentence.rsplit(',').next().unwrap_or("").trim();
        let cut = clause.rmatch_indices(' ').nth(LAST_WORDS - 1);
        cut.map_or(clause, |(i, _)| clause[i..].trim())
    });
    if length(window) > MAX_CHARS {
        // Five "words" this long are not language.
        return String::new();
    }
    window.to_string()
}

/// Where the previous window begins in `line`; 0 if it is not there.
fn window_start(line: &str, previous: &str) -> usize {
    if previous.chars().count() <= TOO_SHORT {
        return 0;
    }
    let anchor: String = previous.chars().take(ANCHOR_CHARS).collect();
    if line.starts_with(&anchor) {
        return 0;
    }
    line.rfind(&anchor).unwrap_or(0)
}

impl CharMix {
    /// Keep the four largest shares of at least 5% and rescale them to sum to 1. `None` if no
    /// letter has that much.
    pub fn from_shares(shares: &[f32; 26]) -> Option<Self> {
        let mut order: [usize; 26] = std::array::from_fn(|i| i);
        order.sort_by(|&a, &b| shares[b].total_cmp(&shares[a]));
        let mut mix = Self::default();
        let mut sum = 0.0;
        for (slot, &l) in order[..4].iter().enumerate() {
            if shares[l].is_finite() && shares[l] >= MIN_LETTER_SHARE {
                mix.letters[slot] = l as u8;
                mix.weights[slot] = shares[l];
                sum += shares[l];
            }
        }
        if sum <= 0.0 {
            return None;
        }
        mix.weights.iter_mut().for_each(|w| *w /= sum);
        Some(mix)
    }

    /// A letter known for certain (typed without coordinates, or restored from text).
    pub fn letter(ch: char) -> Option<Self> {
        let mut mix = Self::default();
        mix.letters[0] = letter_idx(ch)? as u8;
        mix.weights[0] = 1.0;
        Some(mix)
    }

    /// Letter probabilities from the user's own touch model instead of the key rectangles. What the
    /// touch model learned about where this user's thumbs land is taken out of the tap this way. The
    /// first letter is always `SpatialModel::nearest_char`.
    ///
    /// `sharpness` scales the log-likelihoods; at 1 the shares are the posterior under the touch
    /// model. The network was trained on shares like `TapGeometry`'s. With the untrained touch model
    /// at spreads of 0.29 x 0.31 key sizes, 1.25 comes closest to them: simulated taps differ in 4%
    /// of their weight on average (5% at sharpness 1). The best value grows with the square of the
    /// spreads, so measure it again if their defaults change.
    pub fn from_spatial(model: &SpatialModel, tap: TapPoint, sharpness: f32) -> Option<Self> {
        let ll: [f32; 26] =
            std::array::from_fn(|k| sharpness * model.key_log_likelihood(tap, k));
        let max = ll.iter().copied().fold(f32::NEG_INFINITY, f32::max);
        let sum: f32 = ll.iter().map(|l| (l - max).exp()).sum();
        Self::from_shares(&ll.map(|l| (l - max).exp() / sum))
    }
}

/// Letter key rectangles in units of one key width, for turning coordinates into `CharMix`.
#[derive(Debug, Clone)]
pub struct TapGeometry {
    /// `[left, top, right, bottom]` per letter.
    keys: [[f64; 4]; 26],
    /// Key widths per unit of normalised x and y.
    scale: (f64, f64),
}

impl TapGeometry {
    /// `layout` holds normalised key centres and sizes. `aspect` is the letter grid's height divided
    /// by its width in pixels; normalised coordinates do not carry it and a disc needs it.
    /// `gap_x`/`gap_y` are the parts of a key's width and height that are gap to its neighbour. The
    /// shares are measured on the visible keys, which sit in the middle of their cells.
    pub fn new(layout: &[KeyGeom; 26], aspect: f32, gap_x: f32, gap_y: f32) -> Self {
        Self::with_gaps(layout, aspect, gap_x, gap_y, 0.5)
    }

    /// Like `new`, but the shares are measured on rectangles that begin at the left and top edges of
    /// their cells and leave the whole gap at the right and bottom. FUTO Keyboard measures taps this
    /// way (although it draws the keys centred), with rectangles one pixel wider than the key, so
    /// its `gap_x` is one pixel less than the visible gap. Which of the two fits a model depends on
    /// the data it was trained on and has to be measured.
    pub fn with_trailing_gaps(layout: &[KeyGeom; 26], aspect: f32, gap_x: f32, gap_y: f32) -> Self {
        Self::with_gaps(layout, aspect, gap_x, gap_y, 0.0)
    }

    /// `lead` is the part of each gap that lies before the key.
    fn with_gaps(layout: &[KeyGeom; 26], aspect: f32, gap_x: f32, gap_y: f32, lead: f32) -> Self {
        let mut widths = layout.map(|k| k.w);
        widths.sort_by(f32::total_cmp);
        let key_w = f64::from(widths[13]).max(1e-3);
        let scale = (1.0 / key_w, f64::from(aspect) / key_w);
        let keys = layout.map(|k| {
            let shift = f64::from(lead) - 0.5;
            let cx = f64::from(k.x) * scale.0 + shift * f64::from(k.w * gap_x) * scale.0;
            let cy = f64::from(k.y) * scale.1 + shift * f64::from(k.h * gap_y) * scale.1;
            let hw = f64::from(k.w * (1.0 - gap_x)) * scale.0 / 2.0;
            let hh = f64::from(k.h * (1.0 - gap_y)) * scale.1 / 2.0;
            [cx - hw, cy - hh, cx + hw, cy + hh]
        });
        Self { keys, scale }
    }

    /// Letters hit by a disc of radius 0.292 key widths around the tap, weighted by covered area.
    /// A disc that touches no letter goes to the nearest one.
    pub fn mix(&self, x: f32, y: f32) -> CharMix {
        let (cx, cy) = (f64::from(x) * self.scale.0, f64::from(y) * self.scale.1);
        let disc = std::f64::consts::PI * TAP_RADIUS * TAP_RADIUS;
        let shares = self.keys.map(|[l, t, r, b]| {
            (disc_overlap(l - cx, t - cy, r - cx, b - cy, TAP_RADIUS) / disc) as f32
        });
        CharMix::from_shares(&shares).unwrap_or_else(|| {
            let dist2 = |k: &[f64; 4]| {
                let dx = (k[0] - cx).max(cx - k[2]).max(0.0);
                let dy = (k[1] - cy).max(cy - k[3]).max(0.0);
                dx * dx + dy * dy
            };
            let near =
                (0..26).min_by(|&a, &b| dist2(&self.keys[a]).total_cmp(&dist2(&self.keys[b])));
            let mut mix = CharMix::default();
            mix.letters[0] = near.unwrap_or(0) as u8;
            mix.weights[0] = 1.0;
            mix
        })
    }
}

/// Area shared by the disc of radius `r` around the origin and a rectangle.
fn disc_overlap(left: f64, top: f64, right: f64, bottom: f64, r: f64) -> f64 {
    // `quadrant(a, b)`: area of the disc where x >= a and y >= b. The rectangle follows by
    // inclusion-exclusion over its corners.
    let half_chord = |x: f64| (r * r - x * x).max(0.0).sqrt();
    let under_arc = |x: f64| 0.5 * (x * half_chord(x) + r * r * (x / r).clamp(-1.0, 1.0).asin());
    let beyond = |x: f64| {
        let x = x.clamp(-r, r);
        2.0 * (under_arc(r) - under_arc(x))
    };
    let quadrant = |a: f64, b: f64| {
        let corner = |a: f64, b: f64| {
            // a, b >= 0
            let end = half_chord(b);
            if b >= r || a >= end {
                0.0
            } else {
                under_arc(end) - under_arc(a) - b * (end - a)
            }
        };
        match (a >= 0.0, b >= 0.0) {
            (true, true) => corner(a, b),
            (false, true) => beyond(b) - corner(-a, b),
            (true, false) => beyond(a) - corner(a, -b),
            (false, false) => beyond(a) + beyond(b) - std::f64::consts::PI * r * r + corner(-a, -b),
        }
    };
    let area = quadrant(left, top) - quadrant(right, top) - quadrant(left, bottom)
        + quadrant(right, bottom);
    area.max(0.0)
}
