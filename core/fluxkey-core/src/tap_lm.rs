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
//! the model reuses the longest prefix it already holds: a changed context or tap is recomputed
//! exactly as far as needed, and backspace costs nothing.
//!
//! What a call costs is mostly the number of *passes* over the weights and the number of tokens
//! (*steps*) in them. A tap, the end of the taps and all candidate words fit one pass, so to score
//! words after a tap, record the tap with `record_taps` and let `score_detailed` run everything
//! together. `push_tap` followed by `score_detailed` gives the same scores in two passes. While more
//! taps are to come, `ScoreOptions::max_rounds: 1` saves the second round about half of the calls
//! need for other-case variants. Without the taps, `record_context` and `score_next` with no words
//! run what can be known before the word, and words that are one token then cost nothing.
//!
//! Everything that runs the network takes a `stop` closure polled several times per pass and returns
//! `Halt::Stopped` once it fires. Partial results are never returned; finished passes are kept, so
//! asking again resumes the work. `Halt::Failed` means the request itself cannot be answered and
//! must not be retried.

pub use crate::gguf_lm::Halt;
use crate::gguf_lm::{After, Branch, CharMix, GgufTransformerLm, Slot, TapTokens};
use crate::gguf_lm::{TREES, TREE_SLOTS};
use crate::spatial::SpatialModel;
use crate::types::{letter_idx, KeyGeom, TapPoint};

/// Polled several times per pass; returning `true` abandons the call.
pub type Stop<'a> = &'a dyn Fn() -> bool;

/// `CharMix::from_spatial` sharpness that comes closest to the shares the network was trained on.
pub const SHARPNESS: f32 = 1.25;
/// Taps beyond this many are ignored by the model (they still count for `pop_tap`).
pub const MAX_TAPS: usize = 40;
/// Longest word `propose` and `predict_next` can produce, in tokens.
pub const MAX_WORD_TOKENS: usize = 10;

/// Steps `propose` may add to look at what its beam dropped. Only unsure predictions use them.
const EXTRA_STEPS: usize = 12;
/// How many of those are computed in one pass, before it is known that all are needed.
const EXTRA_BATCH: usize = 4;
/// `ScoreOptions::max_steps` beyond this has no effect: the steps a call follows must fit a tree.
const MAX_FOLLOWED: usize = TREE_SLOTS / 2;
/// A letter must hold this share of a tap to be passed to the model.
const MIN_LETTER_SHARE: f32 = 0.05;
/// A case variant this many nats behind is not worth a step. It could add `NEGLIGIBLE_SUM` at most, which is
/// about what rounding the weights to 8 bits changes.
const NEGLIGIBLE: f32 = 3.0;
const NEGLIGIBLE_SUM: f32 = 0.05;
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
    /// How many prefixes to follow at most, up to 128, the most probable ones first. A small limit
    /// leaves words without a usable score: see `WordScore::exact`. The passes may contain further
    /// steps, up to as many again each, that were started before their probability was known.
    pub max_steps: usize,
    /// Return after this many rounds of passes. If the place where the words start is not computed yet,
    /// the first round follows every word as spelled by the caller, and in about half of all calls a
    /// second one refines the scores with other-case variants. So `max_rounds: 1` gives nearly final
    /// scores soonest, and the same call without the limit later runs only what is missing. With 0
    /// nothing is run and the answer is what is known already. The scores then depend on what was asked
    /// before; they do not without the limit.
    pub max_rounds: usize,
}

impl Default for ScoreOptions {
    fn default() -> Self {
        Self {
            fold_initial_case: true,
            require_end: false,
            prune_margin: 12.0,
            max_steps: 64,
            max_rounds: usize::MAX,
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
    /// little: it can lie above the best word, so do not rank by it. After `max_rounds` only an
    /// other-case variant can be open, unless the call needed more than `max_steps`.
    pub exact: bool,
}

/// Nothing was computed: any probability is possible.
const UNKNOWN: WordScore = WordScore { logp: 0.0, exact: false };

#[derive(Debug, Clone, PartialEq)]
pub struct Proposal {
    pub word: String,
    /// Log-probability of the token sequence that produced the word, equal to its exact-case
    /// `score` when `canonical`.
    pub logp: f32,
    /// True if the model spelled the word with the tokens the tokenizer would use.
    pub canonical: bool,
}

/// The tree of the texts that differ from the context in their end.
const OTHERS: usize = 2;

/// Where words start: after the tokens of `chain`, which follow the first `prefix` slots of the trunk. In
/// `tree` they are nodes, the first of them its root.
struct Start {
    tree: usize,
    prefix: usize,
    chain: Vec<usize>,
}

/// What precedes the word being scored. The value is the tree its tokens go to.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Mode {
    /// Context only.
    Next = 0,
    /// Context and taps.
    Taps = 1,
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
    tok: TapTokens,
    dash: Option<usize>,
    caps: Capitals,
}

impl Rules {
    /// Also marks the symbols in the model, whose probabilities count as the end of a word.
    fn new(lm: &mut GgufTransformerLm, tok: TapTokens) -> Self {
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
        lm.mark_tokens(symbols);
        Self {
            class,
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

    /// Log-probability of a token whose raw logit is `logit`, assuming it is allowed. `sums` are the
    /// node's `node_sums`, `xec` the logit of `<XEC>`.
    #[inline]
    fn logp(&self, tok: usize, logit: f32, sums: (f32, f32), xec: f32, mode: Mode) -> f32 {
        let (all, symbols) = sums;
        if tok != self.tok.space {
            return logit - all;
        }
        // "word," and "word?" are the word ending, so symbols count as the space. Outside the tap
        // section `<XEC>` is just another symbol.
        let ends = log_add(logit, symbols);
        let ends = if mode == Mode::Next { log_add(ends, xec) } else { ends };
        ends - all
    }
}

/// One node of the beam search tree.
struct Hyp {
    parent: Option<usize>,
    tok: usize,
    logp: f32,
    depth: usize,
    /// Index in the model's tree once its step has run.
    node: Option<usize>,
}

/// Logits over the vocabulary after some tree nodes.
#[derive(Default)]
struct Full {
    nodes: Vec<usize>,
    logits: Vec<f32>,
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
    blank: Vec<usize>,
    taps: Vec<CharMix>,
    /// Scratch for the slot sequence handed to the model.
    want: Vec<Slot>,
    /// Trunk slots before the tree of `OTHERS`, if it has nodes.
    others_after: usize,
    full: Full,
}

impl TapDecoder {
    /// Fails if the model was not trained for tap decoding.
    pub fn new(mut lm: GgufTransformerLm) -> Result<Self, String> {
        let tok = *lm.tap_tokens()?;
        let ctx = vec![Slot::Token(lm.bos_token())];
        Ok(Self {
            rules: Rules::new(&mut lm, tok),
            blank: lm.encode(" ", false),
            lm,
            window: String::new(),
            ctx,
            taps: Vec::new(),
            want: Vec::new(),
            others_after: 0,
            full: Full::default(),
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
    /// cache up to date, the `<XBU>` step before the first tap included. See `context_window` for how
    /// much of the text is used.
    pub fn set_context(&mut self, text: &str, stop: Stop) -> Result<(), Halt> {
        self.record_context(text);
        self.warm_up(stop)
    }

    /// Set the text before the word being typed without running the network. The next call that
    /// needs it computes it, together with whatever else is missing.
    pub fn record_context(&mut self, text: &str) {
        self.record_window(context_window(text, &self.window));
    }

    /// `record_context` for a caller that uses `context_window` itself.
    pub fn record_window(&mut self, window: String) {
        if window != self.window {
            self.ctx = self.slots(&window);
            self.window = window;
            (0..TREES).for_each(|t| self.lm.clear_tree(t));
        }
    }

    /// `<s>` and the tokens of `window`.
    fn slots(&self, window: &str) -> Vec<Slot> {
        // Leave room for `<XBU>`, the taps, `<XBC>` and a word with its end marker.
        let room = self.lm.max_slots().saturating_sub(MAX_TAPS + MAX_WORD_TOKENS + 4);
        let ids = self.lm.encode(window, false);
        let ids = &ids[ids.len().saturating_sub(room)..];
        std::iter::once(self.ctx[0]).chain(ids.iter().map(|&t| Slot::Token(t))).collect()
    }

    /// Bring the KV cache up to date with context and taps. Before the first tap this runs the
    /// `<XBU>` step early.
    pub fn warm_up(&mut self, stop: Stop) -> Result<(), Halt> {
        self.run_steps(Mode::Taps, &[], stop)
    }

    /// Bring the trunk up to date as far as `mode` needs it and add `steps` to the trees. All in one pass
    /// if it fits.
    fn run_steps(&mut self, mode: Mode, steps: &[Branch], stop: Stop) -> Result<(), Halt> {
        self.want.clear();
        self.want.extend_from_slice(&self.ctx);
        if mode == Mode::Taps {
            self.want.push(Slot::Token(self.rules.tok.xbu));
            self.want.extend(self.taps.iter().take(MAX_TAPS).map(|&m| Slot::Mix(m)));
        }
        self.lm.extend(&self.want, steps, stop)
    }

    /// Append a tap and run its step. The tap is recorded even if `stop` fires. If words are to be
    /// scored right away, `record_taps` saves a pass.
    pub fn push_tap(&mut self, mix: CharMix, stop: Stop) -> Result<(), Halt> {
        self.taps.push(mix);
        self.lm.clear_tree(Mode::Taps as usize);
        self.warm_up(stop)
    }

    /// Remove the last tap. Runs no steps.
    pub fn pop_tap(&mut self) -> Option<CharMix> {
        let last = self.taps.pop()?;
        self.lm.clear_tree(Mode::Taps as usize);
        Some(last)
    }

    /// Change one tap; the following ones are recomputed.
    pub fn replace_tap(&mut self, index: usize, mix: CharMix, stop: Stop) -> Result<(), Halt> {
        *self
            .taps
            .get_mut(index)
            .ok_or(Halt::Failed("no such tap"))? = mix;
        self.lm.clear_tree(Mode::Taps as usize);
        self.warm_up(stop)
    }

    /// Replace the whole tap sequence, recomputing from the first difference. This alone covers
    /// typing, backspace and edits when the caller works from snapshots.
    pub fn set_taps(&mut self, taps: &[CharMix], stop: Stop) -> Result<(), Halt> {
        self.record_taps(taps);
        self.warm_up(stop)
    }

    /// Replace the whole tap sequence without running the network. The next call that needs the taps
    /// computes them, together with whatever else is missing.
    pub fn record_taps(&mut self, taps: &[CharMix]) {
        if self.taps != taps {
            self.taps.clear();
            self.taps.extend_from_slice(taps);
            self.lm.clear_tree(Mode::Taps as usize);
        }
    }

    pub fn clear_taps(&mut self) {
        self.taps.clear();
        self.lm.clear_tree(Mode::Taps as usize);
    }

    /// Close the tap section (one step) and compute the distribution of the first word token.
    /// Cached until context or taps change. Fails without taps.
    pub fn finish(&mut self, stop: Stop) -> Result<(), Halt> {
        self.run(Mode::Taps, &[], stop)?;
        self.lm.finish_nodes(&[(Mode::Taps as usize, 0)], None, stop)
    }

    /// Where words start after the context, or after the taps.
    fn start(&self, mode: Mode) -> Start {
        let ctx = self.ctx.len();
        let (chain, prefix) = match (mode, self.ctx.last()) {
            (Mode::Taps, _) => (vec![self.rules.tok.xbc], ctx + 1 + self.taps.len().min(MAX_TAPS)),
            (Mode::Next, _) if self.window.is_empty() && !self.blank.is_empty() => {
                (self.blank.clone(), ctx)
            }
            // The last context token once more, this time for its output.
            (Mode::Next, Some(&Slot::Token(last))) => (vec![last], ctx - 1),
            (Mode::Next, _) => unreachable!("the context starts with <s>"),
        };
        Start { tree: mode as usize, prefix, chain }
    }

    /// Where words start after each of `windows`. They leave the trunk where the first of them does. `None`
    /// for windows that have too little in common with the context for all of them to fit the tree.
    fn other_starts(&mut self, windows: &[&str]) -> Vec<Option<Start>> {
        let texts: Vec<Vec<Slot>> = windows.iter().map(|w| self.slots(w)).collect();
        let shared = |text: &Vec<Slot>| text.iter().zip(&self.ctx).take_while(|(a, b)| a == b).count();
        let after = texts.iter().map(shared).min().unwrap_or(1) - 1;
        if self.lm.tree_len(OTHERS) == 0 || after < self.others_after {
            self.lm.clear_tree(OTHERS);
            self.others_after = after;
        }
        let prefix = self.others_after;
        let mut room = TREE_SLOTS - MAX_FOLLOWED - windows.len();
        let starts = texts.iter().map(|text| {
            let tokens = text[prefix..].iter();
            let chain: Vec<usize> = tokens.filter_map(|s| if let Slot::Token(t) = s { Some(*t) } else { None }).collect();
            room = room.checked_sub(chain.len())?;
            Some(Start { tree: OTHERS, prefix, chain })
        });
        starts.collect()
    }

    /// The node where words start, once it is computed.
    fn start_node(&self, start: &Start) -> Option<usize> {
        let mut node = None;
        for &token in &start.chain {
            node = Some(self.lm.find_node(start.tree, node, token)?);
        }
        node
    }

    /// Bring the KV cache up to date and add the root of `mode`, if it is missing, and `branches`,
    /// given as (parent node, token). All in one pass if it fits.
    fn run(&mut self, mode: Mode, branches: &[(usize, usize)], stop: Stop) -> Result<(), Halt> {
        if mode == Mode::Taps && self.taps.is_empty() {
            return Err(Halt::Failed("no taps"));
        }
        let tree = mode as usize;
        let mut add = Vec::with_capacity(branches.len() + 1);
        if self.lm.tree_len(tree) == 0 {
            self.plan(&self.start(mode), std::iter::empty(), 0, &mut add);
        }
        add.extend(branches.iter().map(|&(parent, token)| Branch { tree, after: After::Node(parent), token }));
        self.run_steps(mode, &add, stop)
    }

    /// Add to `add` what is missing of `start` and of `seqs` after it, at most `most` steps of the latter.
    fn plan<'a>(
        &self,
        start: &Start,
        seqs: impl Iterator<Item = &'a [usize]>,
        most: usize,
        add: &mut Vec<Branch>,
    ) {
        let tree = start.tree;
        let len = self.lm.tree_len(tree);
        let mut step = |parent: Option<usize>, token: usize, may_add: bool| {
            let after = parent.map_or(After::Trunk(start.prefix), After::Node);
            let branch = Branch { tree, after, token };
            let planned = |add: &[Branch]| add.iter().filter(|b| b.tree == tree).position(|&b| b == branch);
            let known = self.lm.find_node(tree, parent, token).or_else(|| planned(add).map(|i| len + i));
            if known.is_none() && may_add {
                add.push(branch);
                return (planned(add).map(|i| len + i), true);
            }
            (known, false)
        };
        let mut root = None;
        for &token in &start.chain {
            root = step(root, token, true).0;
        }
        // Words that go beyond the KV cache are cut short.
        let room = self.lm.max_slots().saturating_sub(start.prefix + start.chain.len());
        let mut added = 0;
        for ids in seqs {
            let mut node = root;
            for &token in ids[..ids.len() - 1].iter().take(room) {
                let (next, new) = step(node, token, added < most);
                if next.is_none() {
                    return;
                }
                added += usize::from(new);
                node = next;
            }
        }
    }

    /// Collect the nodes that `seqs` pass after `start` and that have no sums yet.
    fn open_nodes(&self, start: &Start, seqs: &[(Vec<usize>, usize)], open: &mut Vec<(usize, usize)>) {
        let Some(root) = self.start_node(start) else { return };
        let mut add = |node: usize| {
            if self.lm.node_sums(start.tree, node).is_none() && !open.contains(&(start.tree, node)) {
                open.push((start.tree, node));
            }
        };
        add(root);
        for (ids, _) in seqs {
            let mut node = root;
            for &token in &ids[..ids.len() - 1] {
                let Some(next) = self.lm.find_node(start.tree, Some(node), token) else { break };
                add(next);
                node = next;
            }
        }
    }

    /// The tokens of `word`; none if the protocol cannot produce it.
    fn spell(&self, word: &str, mode: Mode, opts: &ScoreOptions) -> Vec<usize> {
        let mut ids = self.lm.encode(word, false);
        if !self.rules.spells(&ids, mode) {
            return Vec::new();
        }
        if opts.require_end && mode == Mode::Taps {
            ids.push(self.rules.tok.xec);
        }
        ids
    }

    /// `ln P(word | context, taps)` for each word with the default options. Words that are not
    /// `exact` get their upper bound; use `score_detailed` to tell them apart.
    pub fn score(&mut self, words: &[&str], stop: Stop) -> Result<Vec<f32>, Halt> {
        let scores = self.score_detailed(words, &ScoreOptions::default(), stop)?;
        Ok(scores.iter().map(|s| s.logp).collect())
    }

    /// Score words against the taps. Each word is spelled the way the tokenizer spells it, and words
    /// sharing leading tokens share their steps: a word that is a single token costs nothing beyond
    /// `finish`, others one step per distinct proper prefix. Steps already done for these taps are
    /// not repeated, so asking again with a few other words is cheap.
    pub fn score_detailed(
        &mut self,
        words: &[&str],
        opts: &ScoreOptions,
        stop: Stop,
    ) -> Result<Vec<WordScore>, Halt> {
        self.score_in(Mode::Taps, words, opts, stop)
    }

    /// Like `score_detailed`, but given the context alone. Does not depend on the taps and leaves them
    /// in place.
    pub fn score_next(
        &mut self,
        words: &[&str],
        opts: &ScoreOptions,
        stop: Stop,
    ) -> Result<Vec<WordScore>, Halt> {
        self.score_in(Mode::Next, words, opts, stop)
    }

    /// `score_next`, and then the same after each of `others`, windows like the one of `record_window`. They
    /// share the passes, and what they have in common with the context is not computed again. Meant for a few
    /// windows that differ from it only in the last word. Also returns whether these scores are final, that is
    /// whether `max_rounds` cut nothing short.
    pub fn score_next_after(
        &mut self,
        others: &[&str],
        words: &[&str],
        opts: &ScoreOptions,
        stop: Stop,
    ) -> Result<(Vec<Vec<WordScore>>, bool), Halt> {
        let others = self.other_starts(others);
        let starts: Vec<&Start> = others.iter().flatten().collect();
        let here = self.start(Mode::Next);
        let starts = [&[&here][..], &starts[..]].concat();
        let (scores, are_final) = self.score_from(Mode::Next, &starts, words, opts, stop)?;
        let mut scores = scores.into_iter();
        let here = scores.next();
        let unknown = vec![UNKNOWN; words.len()];
        let others = others.iter().map(|o| o.as_ref().and_then(|_| scores.next()).unwrap_or(unknown.clone()));
        Ok((here.into_iter().chain(others).collect(), are_final))
    }

    /// The tokens of all words and of their other-case variants, each with the index of its word, sorted so
    /// that every trie node is a contiguous range. And those of the words as given.
    #[allow(clippy::type_complexity)]
    fn sequences(&self, words: &[&str], mode: Mode, opts: &ScoreOptions) -> (Vec<(Vec<usize>, usize)>, Vec<Vec<usize>>) {
        let mut seqs: Vec<(Vec<usize>, usize)> = Vec::with_capacity(words.len() * 2);
        let mut given: Vec<Vec<usize>> = Vec::with_capacity(words.len());
        for (i, word) in words.iter().enumerate() {
            let other = opts
                .fold_initial_case
                .then(|| toggled_initial(word))
                .flatten();
            for (n, w) in std::iter::once(*word).chain(other.as_deref()).enumerate() {
                let ids = self.spell(w, mode, opts);
                if ids.is_empty() {
                    continue;
                }
                if n == 0 {
                    given.push(ids.clone());
                }
                seqs.push((ids, i));
            }
        }
        seqs.sort();
        seqs.dedup();
        (seqs, given)
    }

    /// Score as far as the tree goes, and collect the sequences that need more steps.
    fn follow<'a>(
        &mut self,
        mode: Mode,
        start: &Start,
        seqs: &'a [(Vec<usize>, usize)],
        words: usize,
        opts: &ScoreOptions,
    ) -> Option<ScoreRun<'a>> {
        let root = self.start_node(start)?;
        let mut run = ScoreRun {
            seqs,
            mode,
            tree: start.tree,
            margin: opts.prune_margin,
            steps_left: opts.max_steps,
            best: f32::NEG_INFINITY,
            done: vec![f32::NEG_INFINITY; words],
            bound: vec![f32::NEG_INFINITY; words],
            missing: Vec::new(),
        };
        self.score_range(&mut run, 0..seqs.len(), 0, root, 0.0, PLACE_ROOT);
        Some(run)
    }

    fn score_in(
        &mut self,
        mode: Mode,
        words: &[&str],
        opts: &ScoreOptions,
        stop: Stop,
    ) -> Result<Vec<WordScore>, Halt> {
        if mode == Mode::Taps && self.taps.is_empty() {
            return Err(Halt::Failed("no taps"));
        }
        let start = self.start(mode);
        let (mut scores, _) = self.score_from(mode, &[&start], words, opts, stop)?;
        Ok(scores.pop().expect("one start"))
    }

    /// Score `words` after each of `starts`. Also returns whether no step was left out for `max_rounds`.
    fn score_from(
        &mut self,
        mode: Mode,
        starts: &[&Start],
        words: &[&str],
        opts: &ScoreOptions,
        stop: Stop,
    ) -> Result<(Vec<Vec<WordScore>>, bool), Halt> {
        let (seqs, given) = self.sequences(words, mode, opts);
        // What is followed has to fit a tree even if nothing is shared.
        let in_others = starts.iter().filter(|s| s.tree == OTHERS).count();
        let max_steps = opts.max_steps.min(MAX_FOLLOWED / in_others.max(1));
        let opts = &ScoreOptions { max_steps, ..*opts };
        let mut most = max_steps;
        let (mut rounds, mut cleared) = (0, false);
        let (runs, all_run) = loop {
            let mut open = Vec::new();
            starts.iter().for_each(|s| self.open_nodes(s, &seqs, &mut open));
            if !open.is_empty() && opts.max_rounds == 0 {
                break (starts.iter().map(|_| None).collect(), false);
            }
            self.lm.finish_nodes(&open, None, stop)?;
            let runs: Vec<_> = starts.iter().map(|s| self.follow(mode, s, &seqs, words.len(), opts)).collect();
            let mut steps = Vec::new();
            for (start, run) in starts.iter().zip(&runs) {
                match run {
                    Some(run) => {
                        let missing = run.missing.iter().flat_map(|r| &seqs[r.clone()]);
                        self.plan(start, missing.map(|s| &s.0[..]), most, &mut steps);
                    }
                    // All words as given go into the first pass. Other-case variants are left out: on recorded
                    // typing they cost 4 to 5 extra steps for every second pass they saved. The result does not
                    // depend on such guesses, nor on earlier questions: `score_range` looks only at the nodes it
                    // would have asked for, and the loop ends when it has all of them.
                    None => self.plan(start, given.iter().map(|ids| &ids[..]), most, &mut steps),
                }
            }
            if steps.is_empty() || rounds >= opts.max_rounds {
                break (runs, steps.is_empty());
            }
            let added = |tree: usize| steps.iter().filter(|b| b.tree == tree).count();
            if let Some(full) = (0..TREES).find(|&t| self.lm.tree_len(t) + added(t) > TREE_SLOTS) {
                // Full of earlier questions, or, the second time, of guesses for this one. From then
                // on run only the one step known to be needed. Those fit.
                most = if cleared { 1 } else { max_steps };
                cleared = true;
                self.lm.clear_tree(full);
                continue;
            }
            self.run_steps(mode, &steps, stop)?;
            rounds += 1;
        };
        let scores = |run: Option<ScoreRun>| {
            let Some(run) = run else { return vec![UNKNOWN; words.len()] };
            let scores = run.done.iter().zip(&run.bound).map(|(&done, &bound)| {
                let logp = log_add(done, bound);
                // An unfinished case variant does not matter if it cannot add anything visible.
                WordScore {
                    logp,
                    exact: logp - done < NEGLIGIBLE_SUM || logp == f32::NEG_INFINITY,
                }
            });
            scores.collect()
        };
        Ok((runs.into_iter().map(scores).collect(), all_run))
    }

    /// Score `seqs[range]`, which all start with the `depth` tokens that lead to `node`.
    fn score_range(
        &mut self,
        run: &mut ScoreRun,
        range: std::ops::Range<usize>,
        depth: usize,
        node: usize,
        logp: f32,
        at: Place,
    ) {
        let tree = run.tree;
        let seqs = run.seqs;
        let mut groups: Vec<std::ops::Range<usize>> = Vec::new();
        let mut lo = range.start;
        while lo < range.end {
            let tok = seqs[lo].0[depth];
            let len = seqs[lo..range.end].iter().take_while(|s| s.0[depth] == tok).count();
            groups.push(lo..lo + len);
            lo += len;
        }
        let mut tokens: Vec<usize> = groups.iter().map(|g| seqs[g.start].0[depth]).collect();
        tokens.push(self.rules.tok.xec);
        let logits = self.lm.node_logits(tree, node, &tokens);
        let sums = self.lm.node_sums(tree, node).unwrap_or_default();

        // Children that still need a step: (log-probability so far, range of longer sequences).
        let mut open: Vec<(f32, std::ops::Range<usize>)> = Vec::new();
        for ((group, &tok), &logit) in groups.into_iter().zip(&tokens).zip(&logits) {
            let child = if self.rules.allowed(tok, at, run.mode) {
                logp + self.rules.logp(tok, logit, sums, logits[tokens.len() - 1], run.mode)
            } else {
                f32::NEG_INFINITY
            };
            let mut i = group.start;
            while i < group.end && seqs[i].0.len() == depth + 1 {
                let w = seqs[i].1;
                run.done[w] = log_add(run.done[w], child);
                run.best = run.best.max(run.done[w]);
                i += 1;
            }
            if i < group.end && child > f32::NEG_INFINITY {
                open.push((child, i..group.end));
            }
        }
        open.sort_by(|a, b| b.0.total_cmp(&a.0));
        for (child, range) in open {
            if seqs[range.clone()]
                .iter()
                .all(|&(_, w)| run.done[w] > child + NEGLIGIBLE)
            {
                // Only other-case variants of words already scored without them.
                continue;
            }
            let hopeless = child < run.best - run.margin;
            if !hopeless && run.steps_left > 0 {
                run.steps_left -= 1;
                let tok = seqs[range.start].0[depth];
                if let Some(next) = self.lm.find_node(tree, Some(node), tok) {
                    self.score_range(run, range, depth + 1, next, child, self.rules.after(tok));
                    continue;
                }
                run.missing.push(range.clone());
            }
            for &(_, w) in &seqs[range] {
                run.bound[w] = log_add(run.bound[w], child);
            }
        }
    }

    /// The `k` most probable words for the taps, most probable first.
    pub fn propose(&mut self, k: usize, stop: Stop) -> Result<Vec<Proposal>, Halt> {
        self.beam(Mode::Taps, k, "", stop)
    }

    /// The `k` most probable next words after the context.
    pub fn predict_next(&mut self, k: usize, stop: Stop) -> Result<Vec<Proposal>, Halt> {
        self.beam(Mode::Next, k, "", stop)
    }

    /// The most probable next words starting with `prefix` (ASCII case ignored). The protocol has no
    /// completion mode; this filters next-word prediction and takes the prefix literally, so it is
    /// for text whose letters are certain.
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
        // At most so many nodes are needed. Longer lists come from what the search passes anyway.
        let width = k.clamp(3, 20);
        let tree = mode as usize;
        if self.lm.tree_len(tree) + width * MAX_WORD_TOKENS + EXTRA_STEPS + EXTRA_BATCH > TREE_SLOTS {
            self.lm.clear_tree(tree);
        }
        let mut full = std::mem::take(&mut self.full);
        let found = self.beam_from(mode, k, width, prefix, &mut full, stop);
        self.full = full;
        found
    }

    fn beam_from(
        &mut self,
        mode: Mode,
        k: usize,
        width: usize,
        prefix: &str,
        full: &mut Full,
        stop: Stop,
    ) -> Result<Vec<Proposal>, Halt> {
        let mut hyps: Vec<Hyp> = Vec::new();
        let mut next: Vec<Hyp> = Vec::new();
        let mut found: Vec<Proposal> = Vec::new();
        let root = self.start(mode).chain.len() - 1;
        self.run(mode, &[], stop)?;
        full.nodes.clear();
        full.nodes.push(root);
        full.logits.clear();
        self.lm.finish_nodes(&[(mode as usize, root)], Some(&mut full.logits), stop)?;
        self.extend(full, mode, None, &hyps, width, prefix, &mut next);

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
            if found.len() >= k {
                let worst = found[k - 1].logp;
                hyps.retain(|h| h.node.is_some() || h.logp > worst);
            }
            if hyps.len() == first_new {
                break;
            }
            full.nodes.clear();
            full.logits.clear();
            let (old, new) = hyps.split_at_mut(first_new);
            self.expand(mode, root, old, new, full, stop)?;
            for i in first_new..hyps.len() {
                self.extend(full, mode, Some(i), &hyps, width, prefix, &mut next);
            }
        }

        // The beam can drop the start of a word that would beat the last one found. Try those too,
        // most probable first. A confident model leaves none.
        for step in 0..EXTRA_STEPS {
            spare.sort_by(|a, b| b.logp.total_cmp(&a.logp));
            if found.len() >= k {
                let worst = found[k - 1].logp;
                spare.retain(|h| h.logp > worst);
            }
            let Some(best) = spare.first() else {
                break;
            };
            if best.node.is_none() {
                // The next few are probably needed as well.
                let batch = EXTRA_BATCH.min(EXTRA_STEPS - step).min(spare.len());
                self.expand(mode, root, &hyps, &mut spare[..batch], full, stop)?;
            }
            hyps.push(spare.remove(0));
            self.extend(full, mode, Some(hyps.len() - 1), &hyps, width, prefix, &mut next);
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

    /// Run the steps of `new`, whose parents are in `hyps`, in one pass and add the logits after them
    /// to `full`. Those among `new` that have a node already are there.
    fn expand(
        &mut self,
        mode: Mode,
        root: usize,
        hyps: &[Hyp],
        new: &mut [Hyp],
        full: &mut Full,
        stop: Stop,
    ) -> Result<(), Halt> {
        let tree = mode as usize;
        let first = self.lm.tree_len(tree);
        let (mut add, mut nodes) = (Vec::new(), Vec::new());
        for h in new.iter_mut().filter(|h| h.node.is_none()) {
            let parent = h.parent.map_or(Some(root), |p| hyps[p].node);
            let parent = parent.expect("parents are expanded first");
            let node = self.lm.find_node(tree, Some(parent), h.tok).unwrap_or_else(|| {
                add.push((parent, h.tok));
                first + add.len() - 1
            });
            h.node = Some(node);
            nodes.push(node);
        }
        self.run(mode, &add, stop)?;
        let in_tree: Vec<_> = nodes.iter().map(|&n| (tree, n)).collect();
        self.lm.finish_nodes(&in_tree, Some(&mut full.logits), stop)?;
        full.nodes.extend(nodes);
        Ok(())
    }

    /// Append the most probable continuations of hypothesis `parent`, or of the root, to `out`. Their
    /// logits must be in `full`.
    #[allow(clippy::too_many_arguments)]
    fn extend(
        &self,
        full: &Full,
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
        let node = parent.and_then(|p| hyps[p].node);
        let entry = node.map_or(Some(0), |n| full.nodes.iter().position(|&m| m == n));
        let entry = entry.expect("expanded before");
        let size = self.lm.n_logits();
        let logits = &full.logits[entry * size..(entry + 1) * size];
        let Some(sums) = self.lm.node_sums(mode as usize, full.nodes[entry]) else {
            return;
        };
        let xec = logits[self.rules.tok.xec];
        for (tok, &logit) in logits.iter().enumerate() {
            let lp = self.rules.logp(tok, logit, sums, xec, mode);
            let ends = tok == self.rules.tok.xec || self.rules.ends_word(tok);
            let list = &mut top[usize::from(ends)];
            if (list.len() == n && lp <= list[n - 1].0) || !self.rules.allowed(tok, at, mode) {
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
            node: None,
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

struct ScoreRun<'a> {
    /// Token sequences to score with the index of the word each belongs to, sorted.
    seqs: &'a [(Vec<usize>, usize)],
    mode: Mode,
    tree: usize,
    margin: f32,
    steps_left: usize,
    best: f32,
    /// Per word: log-sum of its completed sequences.
    done: Vec<f32>,
    /// Per word: log-sum of the prefix probabilities of its abandoned sequences.
    bound: Vec<f32>,
    /// Sequences whose next step has not been computed.
    missing: Vec<std::ops::Range<usize>>,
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
