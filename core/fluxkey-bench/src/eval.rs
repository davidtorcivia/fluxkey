//! Held-out evaluation: types text the engine has never seen, with simulated thumb noise.
//!
//! The legacy `bench` subcommand replays ten fixed sentences through an engine that is learning
//! them, so it measures memorisation. This one streams each corpus sentence ONCE and reports:
//!   - `top1` / `top3`: the word that ended up in the text (after merges and retroactive edits)
//!   - `broken`: words whose literal keys were already right but autocorrect changed anyway. Learning
//!     also moves the literal reading, so the share of right literals is printed next to it.
//!   - `off` vs `on`: personal learning disabled vs enabled. `on` must never be worse than `off`.
//!     The noise is 0.6 (89% of the words hit right by the taps alone, like someone typing with some care) and
//!     then 1.0 (half of them, blind and fast) unless `--noise` says otherwise.
//!   - `clean`: dead-centre taps, where every change is by definition a false correction
//!   - `fixer`: the simulated user deletes every wrong word and types it again with more care, so
//!     later words see the right context and learning gets the right evidence
//!   - `strict`: like `top1`, but apostrophes count (`its` is not `it's`). The simulated user never types
//!     them, so this is also where a contraction that was not restored shows.
//!   - `capitals`: of the words with the right letters after the first of a sentence, how many lack a capital
//!     that the author typed, and how many got one that the author did not type. The simulated user never
//!     presses Shift. Lines with capitals on most words say nothing about this and are left out.
//!
//! `--personal` replaces the corpus with a built-in user whose names, jargon and favourite rare words
//! recur in fresh sentences. There learning has to pay off, not just do no harm.
//!
//! `--repeat` is a user whose names and jargon, and also misspellings, keep coming back in the same few
//! phrases. See `repeat.rs`.
//!
//! `--warmup NOISE` lets the engine first learn from the other half of the corpus, typed with that much
//! noise: a user who types carefully at a desk and then sloppily on the move.
//!
//! Corpus format: one sentence per line, words of ASCII letters/apostrophes, space separated.
//! Lines containing anything else are skipped (and counted).
//!
//!   fluxkey-bench eval corpus.txt [--lexicon F] [--ngram F] [--gguf F] [--noise 0.6,1.0] [--seeds 3]
//!       [--arms clean,off,on,fixer]
//!       [--rounds 0|1|2] [--late TAPS]    (what the model has done when Space comes: nothing, only what the text
//!                                         alone gives, or all; or all as of so many taps earlier)
//!       [--thumb right|left|hands|all] [--misses N]
//!       [--half 1|2] [--warmup NOISE]
//!       [--min-top1 PCT] [--min-strict PCT] [--max-broken PCT] [--max-learning-loss PCT]
//!   fluxkey-bench eval --repeat [--half 1|2] [--min-new-words PCT] [--max-learning-loss PCT] [--noise ..] ..
//!   fluxkey-bench eval --personal [--min-personal-gain PCT] [--noise ..] [--seeds ..] [--thumb ..]
//!   fluxkey-bench eval --pairs FILE [--misses N] [--noise 0]    (lines of `typed wanted [weight]`: single words
//!       without context, dead-centre taps by default; `typed` equal to `wanted` means it must be left alone, and
//!       `_` in `wanted` is a missed space)

use std::time::Instant;

use fluxkey_core::decoder::Consulted;
use fluxkey_core::gguf_lm::GgufTransformerLm;
use fluxkey_core::model_worker::{Inline, When};
use fluxkey_core::spatial::default_qwerty_layout;
use fluxkey_core::tap_lm::TapDecoder;
use fluxkey_core::types::{letter_idx, TapPoint};
use fluxkey_core::{CommitAction, FluxKeyEngine};

use crate::Rng;

const TAP_MS: u64 = 65;
const WORD_GAP_MS: u64 = 120;

/// What `--arms` can pick from.
const ARMS: [&str; 4] = ["clean", "off", "on", "fixer"];

pub struct Opts {
    lexicon: String,
    ngram: String,
    gguf: Option<String>,
    /// See `Inline`.
    rounds: usize,
    late: usize,
    pub noise: f32,
    pub seeds: u64,
    thumbs: Vec<Thumb>,
    pub misses: usize,
    /// Use only the first or second half of the text (or word lists), to tune on one and confirm on the other.
    pub half: Option<usize>,
    min_personal_gain: Option<f64>,
    min_top1: Option<f64>,
    min_strict: Option<f64>,
    max_broken: Option<f64>,
    pub min_new_words: Option<f64>,
    pub max_learning_loss: Option<f64>,
}

/// Where this simulated user's taps land relative to the key centre, for the left and right half of
/// the keyboard. The engine does not know it; adaptation has to find it.
#[derive(Clone, Copy)]
pub struct Thumb {
    left: (f32, f32),
    right: (f32, f32),
}

const THUMBS: [(&str, Thumb); 3] = [
    ("right", Thumb { left: (0.018, 0.015), right: (0.018, 0.015) }),
    ("left", Thumb { left: (-0.025, 0.040), right: (-0.025, 0.040) }),
    ("hands", Thumb { left: (0.022, 0.030), right: (-0.022, -0.010) }),
];

/// What the language model had to do.
#[derive(Default, Clone)]
pub struct ModelShare {
    /// Words with a question about them, and those where all of it was answered in time.
    pub asked: usize,
    pub ready: usize,
    /// The same for the word before.
    pub before: usize,
    pub before_ready: usize,
}

impl ModelShare {
    pub fn count(&mut self, c: Consulted) {
        self.asked += usize::from(c.words > 0);
        self.ready += usize::from(c.words > 0 && c.settled);
        self.before += usize::from(c.before > 0);
        self.before_ready += usize::from(c.before > 0 && c.before_scored == c.before);
    }

    pub fn print(&self, words: usize, passes: u64) {
        println!(
            "  model: asked about {:.1}% of the words ({:.1}% of that ready), about the word before {:.1}% ({:.1}% ready), {:.2} passes per word",
            pct(self.asked, words),
            pct(self.ready, self.asked),
            pct(self.before, words),
            pct(self.before_ready, self.before),
            passes as f64 / words.max(1) as f64,
        );
    }
}

/// What the simulated user does about a wrong word.
#[derive(Clone, Copy, PartialEq)]
pub enum Fix {
    Nothing,
    /// Delete it and type it again, this share of the time.
    Retype(f32),
    /// Swipe Up when the literal keys were right, Swipe Down when the word is among the
    /// alternatives, otherwise delete and retype.
    Gestures,
}

/// How much smaller the scatter gets when the user types a word again, and how often they try.
const RETYPE_CARE: f32 = 0.6;
const RETYPES: usize = 3;

#[derive(Default, Clone)]
pub struct Tally {
    words: usize,
    top1: usize,
    strict: usize,
    top3: usize,
    raw_right: usize,
    broken: usize,
    fixed: usize,
    in_vocab: usize,
    in_vocab_top1: usize,
    commit_us: Vec<f64>,
    model: ModelShare,
    passes: u64,
    capitals: Capitals,
}

/// Capitals after the first word of a sentence, among words with the right letters.
#[derive(Default, Clone, Copy)]
struct Capitals {
    words: usize,
    wanted: usize,
    missed: usize,
    unwanted: usize,
}

impl Capitals {
    fn count(&mut self, want: &str, got: &str) {
        let shape = |s: &str| s.replace('\'', "");
        let has = |s: &str| s.contains(|c: char| c.is_ascii_uppercase());
        self.words += 1;
        self.wanted += usize::from(has(want));
        self.missed += usize::from(has(want) && shape(want) != shape(got));
        self.unwanted += usize::from(!has(want) && has(got));
    }
}

/// Whether the author of `sentence` used capitals for names and not for every word. `I` says nothing.
fn capitals_mean_something(sentence: &str) -> bool {
    let words = || sentence.split(' ').skip(1).filter(|w| alpha(w).len() > 1 && !w.starts_with("I'"));
    2 * words().filter(|w| w.starts_with(|c: char| c.is_ascii_uppercase())).count() <= words().count()
}

impl Tally {
    fn add(&mut self, o: Tally) {
        self.words += o.words;
        self.top1 += o.top1;
        self.strict += o.strict;
        self.top3 += o.top3;
        self.raw_right += o.raw_right;
        self.broken += o.broken;
        self.fixed += o.fixed;
        self.in_vocab += o.in_vocab;
        self.in_vocab_top1 += o.in_vocab_top1;
        self.commit_us.extend(o.commit_us);
        self.model.asked += o.model.asked;
        self.model.ready += o.model.ready;
        self.model.before += o.model.before;
        self.model.before_ready += o.model.before_ready;
        self.passes += o.passes;
        self.capitals.words += o.capitals.words;
        self.capitals.wanted += o.capitals.wanted;
        self.capitals.missed += o.capitals.missed;
        self.capitals.unwanted += o.capitals.unwanted;
    }
    fn top1_pct(&self) -> f64 {
        pct(self.top1, self.words)
    }
    fn strict_pct(&self) -> f64 {
        pct(self.strict, self.words)
    }
    /// Share of ALL words that were typed right and then broken by autocorrect.
    fn broken_pct(&self) -> f64 {
        pct(self.broken, self.words)
    }
    fn print(&mut self, label: &str) {
        self.commit_us.sort_by(|a, b| a.total_cmp(b));
        let p99 = self
            .commit_us
            .get(self.commit_us.len() * 99 / 100)
            .copied()
            .unwrap_or(0.0);
        println!(
            "{label:<14} words={:<6} top1={:5.2}% strict={:5.2}% top3={:5.2}% | literal right={:5.2}% | typos fixed={:5.1}% ({}/{}) | broken={:4.2}% ({}) | in-vocab top1={:5.2}% (OOV {:.1}%) | commit p99={:.0}us",
            self.words,
            self.top1_pct(),
            self.strict_pct(),
            pct(self.top3, self.words),
            pct(self.raw_right, self.words),
            pct(self.fixed, self.words - self.raw_right),
            self.fixed,
            self.words - self.raw_right,
            self.broken_pct(),
            self.broken,
            pct(self.in_vocab_top1, self.in_vocab),
            100.0 - pct(self.in_vocab, self.words),
            p99,
        );
        let c = &self.capitals;
        println!(
            "  capitals: missed={} of {} ({:4.2}% of words), unwanted={} ({:4.2}%)",
            c.missed,
            c.wanted,
            pct(c.missed, c.words),
            c.unwanted,
            pct(c.unwanted, c.words),
        );
        if self.passes > 0 {
            self.model.print(self.commit_us.len(), self.passes);
        }
    }
}

pub fn pct(a: usize, b: usize) -> f64 {
    100.0 * a as f64 / b.max(1) as f64
}

pub fn alpha(s: &str) -> String {
    s.chars()
        .filter(|c| c.is_ascii_alphabetic())
        .map(|c| c.to_ascii_lowercase())
        .collect()
}

/// Same letters, ignoring case and apostrophes, and not split into two words.
pub fn same_word(want: &str, got: &str) -> bool {
    !got.contains(' ') && alpha(want) == alpha(got)
}

/// Apostrophes included, unless the author left one out that belongs there (`dont`).
fn spelled_right(engine: &FluxKeyEngine, want: &str, got: &str) -> bool {
    want.eq_ignore_ascii_case(got)
        || !want.contains('\'')
            && engine
                .lexicon
                .lookup_alpha(&alpha(want))
                .is_some_and(|(_, known, _)| known.contains('\'') && known.eq_ignore_ascii_case(got))
}

pub fn load_corpus(path: &str) -> (Vec<String>, usize) {
    let text = std::fs::read_to_string(path).unwrap_or_else(|e| panic!("read {path}: {e}"));
    let mut skipped = 0usize;
    let mut out = Vec::new();
    for line in text.lines().map(str::trim) {
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let ok = line.split_whitespace().all(|w| {
            w.starts_with(|c: char| c.is_ascii_alphabetic())
                && w.chars().all(|c| c.is_ascii_alphabetic() || c == '\'')
                && w.len() <= 30
        });
        if ok {
            out.push(line.split_whitespace().collect::<Vec<_>>().join(" "));
        } else {
            skipped += 1;
        }
    }
    (out, skipped)
}

struct Slot<'a> {
    keys: String,
    want: &'a str,
    /// What the text says now, and what it said before the user repaired it.
    now: String,
    got: String,
    raw: String,
    in_top3: bool,
    repaired: bool,
}

pub struct Typist {
    /// Scales Gaussian jitter of 0.28 key widths by 0.26 key heights. 0 means dead-centre taps.
    pub noise: f32,
    pub thumb: Thumb,
    pub seed: u64,
    pub fix: Fix,
    /// Idle time between sentences.
    pub pause_ms: u64,
    /// Print this many misses.
    pub misses: usize,
}

struct Hand<'a> {
    who: &'a Typist,
    rng: Rng,
    clock: u64,
}

impl Hand<'_> {
    fn type_word(&mut self, engine: &mut FluxKeyEngine, keys: &str, care: f32) -> (CommitAction, f64) {
        let noise = self.who.noise * care;
        let layout = default_qwerty_layout();
        for ch in keys.chars() {
            let g = layout[letter_idx(ch).expect("ascii letter")];
            let (off_x, off_y) = match noise > 0.0 {
                true if g.x < 0.5 => self.who.thumb.left,
                true => self.who.thumb.right,
                false => (0.0, 0.0),
            };
            let x = (g.x + off_x + self.rng.normal() * g.w * 0.28 * noise).clamp(0.0, 1.0);
            let y = (g.y + off_y + self.rng.normal() * g.h * 0.26 * noise).clamp(0.0, 1.0);
            self.clock += TAP_MS;
            engine.push_tap(TapPoint::simple(x, y, self.clock));
        }
        let t0 = Instant::now();
        let act = engine.commit_word(self.clock);
        let us = t0.elapsed().as_secs_f64() * 1e6;
        self.clock += WORD_GAP_MS;
        (act, us)
    }
}

/// Bring the slots before the one just typed up to date with what the commit did to them.
fn apply_to_previous(act: &CommitAction, prev: Option<&mut Slot>) {
    let Some(prev) = prev else { return };
    if act.merged_prev_word {
        // Two typed words became one: both are wrong, whatever the merged text says.
        prev.now = String::new();
        prev.in_top3 &= prev.repaired;
    } else if let Some(retro) = &act.retroactive {
        prev.now = retro.new_word.clone();
    }
    if !prev.repaired {
        prev.got = prev.now.clone();
    }
}

/// Type every sentence once. A word `keys>want` is typed as `keys`, which is not how `want` is spelled.
/// `on_word(token, hit)` sees each word as it was committed or retroactively changed, before the
/// simulated user repairs anything.
pub fn run<'a>(
    engine: &mut FluxKeyEngine,
    sentences: impl IntoIterator<Item = &'a String>,
    who: &Typist,
    mut on_word: impl FnMut(&str, bool),
) -> Tally {
    let mut hand = Hand { who, rng: Rng(who.seed.wrapping_mul(0x9E37_79B9_7F4A_7C15) ^ 0x5EED_F10C), clock: 10_000 };
    let mut tally = Tally::default();
    let passes = engine.model.passes();
    let mut shown = 0usize;

    for sentence in sentences {
        engine.reset_sentence();
        hand.clock += who.pause_ms;
        let mut slots: Vec<Slot> = Vec::new();
        for token in sentence.split(' ') {
            let (keys, want) = token.split_once('>').unwrap_or((token, token));
            let keys = alpha(keys);
            let (act, us) = hand.type_word(engine, &keys, 1.0);
            tally.commit_us.push(us);
            tally.model.count(engine.decoder.consulted);
            apply_to_previous(&act, slots.last_mut());
            slots.push(Slot {
                in_top3: !act.merged_prev_word
                    && act.candidates.iter().take(3).any(|c| same_word(want, &c.word)),
                got: act.committed.clone(),
                now: act.committed.clone(),
                raw: act.raw_literal.clone(),
                keys,
                want,
                repaired: false,
            });
            if act.merged_prev_word {
                slots.last_mut().unwrap().got = format!("<merged {}>", act.committed);
            }
            repair(engine, &mut hand, &mut slots, &act);
        }
        let judge_capitals = capitals_mean_something(sentence);
        for (at, s) in slots.into_iter().enumerate() {
            let hit = same_word(s.want, &s.got);
            if hit && judge_capitals && at > 0 && !matches!(alpha(s.want).as_str(), "i" | "im" | "ive" | "ill" | "id") {
                tally.capitals.count(s.want, &s.got);
            }
            let raw_hit = same_word(s.want, &s.raw);
            let known = engine.lexicon.lookup_alpha(&alpha(s.want)).is_some();
            on_word(s.want, hit);
            tally.words += 1;
            tally.top1 += hit as usize;
            let strict = spelled_right(engine, s.want, &s.got);
            tally.strict += strict as usize;
            tally.top3 += (hit || s.in_top3) as usize;
            tally.raw_right += raw_hit as usize;
            tally.broken += (raw_hit && !hit) as usize;
            tally.fixed += (!raw_hit && hit) as usize;
            tally.in_vocab += known as usize;
            tally.in_vocab_top1 += (known && hit) as usize;
            if !strict && shown < who.misses {
                shown += 1;
                println!(
                    "  {} -> {}  (keys {}{})  | {sentence}",
                    s.want,
                    s.got,
                    s.raw,
                    if known { "" } else { ", OOV" }
                );
            }
        }
    }
    tally.passes = engine.model.passes() - passes;
    tally
}

/// Make the last words say what the user wants, the way the app lets them: with a gesture, or by deleting
/// back to the first wrong word and typing on from there. Someone who misspells a word does not see that
/// their own spelling was left alone.
fn repair(engine: &mut FluxKeyEngine, hand: &mut Hand, slots: &mut [Slot], act: &CommitAction) {
    let share = match hand.who.fix {
        Fix::Nothing => return,
        Fix::Retype(share) => share,
        Fix::Gestures => 1.0,
    };
    let wrong = |s: &Slot| !same_word(s.want, &s.now) && !same_word(&s.keys, &s.now);
    let recent = slots.len().saturating_sub(2);
    for attempt in 0..RETYPES {
        let Some(first) = slots[recent..].iter().position(wrong).map(|i| i + recent) else { return };
        if attempt == 0 {
            if share < 1.0 && hand.rng.f32() >= share {
                return;
            }
            let last = slots.last_mut().unwrap();
            if hand.who.fix == Fix::Gestures && !act.merged_prev_word && wrong(last) {
                if let Some(now) = swipe_right_word(engine, last.want, act) {
                    last.now = now;
                    last.repaired = true;
                    continue;
                }
            }
        }
        // Swipe Left deletes one word of the text at a time; a merged pair is a single one.
        let text: Vec<String> = slots[first..].iter().map(|s| s.now.clone()).collect();
        for word in text.iter().flat_map(|t| t.split(' ')).rev().filter(|w| !w.is_empty()) {
            engine.on_word_deleted_matching(word);
        }
        for i in first..slots.len() {
            slots[i].repaired = true;
            let keys = slots[i].keys.clone();
            let (act, _) = hand.type_word(engine, &keys, RETYPE_CARE);
            let (before, this) = slots.split_at_mut(i);
            apply_to_previous(&act, before.last_mut());
            this[0].now = act.committed;
        }
    }
}

/// Swipe Up or Swipe Down until the text is right; `None` if neither gets there.
fn swipe_right_word(engine: &mut FluxKeyEngine, want: &str, act: &CommitAction) -> Option<String> {
    if same_word(want, &act.raw_literal) {
        if let Some((_, now, _)) = engine.revert_and_learn_last() {
            return Some(now);
        }
    }
    if act.candidates.iter().any(|c| same_word(want, &c.word)) {
        for _ in 0..act.candidates.len() {
            let (_, now) = engine.cycle_next_candidate()?;
            if same_word(want, &now) {
                return Some(now);
            }
        }
    }
    None
}

/// Names and jargon this user types that are not in the shipped lexicon, and lexicon words that are
/// rare in general but everyday for them. Most of the latter have a much commoner close neighbour.
const PERSONAL_NEW: &[&str] = &[
    "saoirse", "tadhg", "nkechi", "ioana", "kubectl", "grafana", "zwift", "kombucha",
];
const PERSONAL_RARE: &[&str] = &[
    "loom", "kiln", "glaze", "yarn", "tarn", "brisket", "ferret", "belay", "mulch",
];

const PERSONAL_SENTENCES: &[&str] = &[
    "is Saoirse coming to the pottery class tonight",
    "the kiln is still too hot to open",
    "I left my yarn at your place again",
    "can you ask Tadhg to feed the ferret",
    "we need more mulch for the back garden",
    "Nkechi says the glaze came out too dark",
    "grafana is showing a spike since this morning",
    "want to walk up to the tarn on Sunday",
    "I smoked a brisket for eight hours",
    "who is going to belay me on Friday",
    "the loom arrived but one part is missing",
    "Ioana is on call this week",
    "just run kubectl and check the pods",
    "I did an hour on zwift before breakfast",
    "this batch of kombucha tastes like vinegar",
    "Saoirse wants to borrow the big loom",
    "don't open the kiln before I get there",
    "Tadhg fell asleep on the bus",
    "the ferret stole my sock again",
    "can you grab some yarn on the way home",
    "I think Nkechi already booked the table",
    "that blue glaze is my favourite",
    "the mulch keeps the soil wet in summer",
    "Ioana broke the build with her last change",
    "the tarn was frozen when we got there",
    "how long did you cook the brisket",
    "my legs are dead after that zwift race",
    "put the grafana link in the ticket",
    "I need to learn how to belay properly",
    "kubectl is not working on my new laptop",
    "do you want some kombucha with lunch",
    "we moved the loom next to the window",
    "Saoirse sent me the photos from the wedding",
    "she fired up the kiln at six this morning",
    "Tadhg has the keys to the van",
    "I ran out of yarn halfway through the sleeve",
    "our ferret needs to see the vet",
    "the second coat of glaze is always harder",
    "Nkechi is bringing her sister along",
    "six bags of mulch should be enough",
    "ask Ioana if she has seen this error",
    "we had lunch by the tarn and it was lovely",
    "leftover brisket makes a great sandwich",
    "he forgot to belay and got shouted at",
    "nobody looks at grafana at the weekend",
    "what version of kubectl are you on",
    "zwift crashed right at the end of my ride",
    "the kombucha exploded in the fridge",
    "the new loom is so much quieter",
    "Saoirse and Tadhg are getting a puppy",
    "is there space in the kiln for two bowls",
    "this yarn is too thick for a scarf",
    "the ferret hates the hoover",
    "Nkechi got the job in Leeds",
    "the glaze cracked on both cups",
    "we should put mulch around the roses",
    "Ioana will explain it better than me",
    "we swam in the tarn even though it was cold",
    "save me a slice of that brisket",
    "I can belay you after work",
    "the grafana alert went off at three",
    "you have to restart kubectl after that",
    "zwift with me tomorrow evening",
    "she makes her own kombucha at home",
    "there is a thread stuck in the loom",
    "Saoirse can't make it on Thursday",
    "the kiln needs a new door",
    "Tadhg said he would call you back",
    "she is dyeing the yarn with onions",
    "let the ferret out for a bit",
    "Nkechi told me the whole story",
    "I want a green glaze on this one",
    "the delivery guy dropped the mulch on the drive",
    "did Ioana reply to your message",
    "the path to the tarn is really muddy",
    "we need a bigger pan for the brisket",
    "she taught him to belay last summer",
    "send me a screenshot of grafana",
    "I always forget the kubectl flags",
    "my zwift subscription ran out",
    "the shop has ginger kombucha now",
    "I spent all day at the loom",
    "Saoirse is stuck in traffic",
    "something broke inside the kiln last night",
    "Tadhg loves that terrible film",
    "I found some really soft yarn in town",
    "you can hear the ferret at night",
    "is Nkechi still in the office",
    "mix the glaze with a bit more water",
    "the cat keeps digging up the mulch",
    "Ioana has a talk on Monday",
    "there was nobody else at the tarn",
    "the brisket was dry this time",
    "you belay and I'll climb first",
    "grafana says the memory is fine",
    "paste the kubectl output here please",
    "he is faster than me on zwift",
    "that kombucha gave me a headache",
    "my loom takes up half the room",
    "I'm meeting Saoirse at the station",
    "turn the kiln off when you leave",
    "Tadhg is allergic to nuts",
    "the yarn was on sale so I bought ten",
    "the ferret is hiding under the sofa",
    "Nkechi will bring the drinks",
    "that glaze looks almost purple",
    "spread the mulch before it rains",
];

/// How the personal words fared, split by how often they had been typed before.
#[derive(Default, Clone)]
struct Exposure {
    buckets: [(usize, usize); 3],
}

impl Exposure {
    const LABELS: [&'static str; 3] = ["first use", "2nd-3rd use", "4th use on"];

    fn add(&mut self, earlier_uses: usize, hit: bool) {
        let b = &mut self.buckets[match earlier_uses {
            0 => 0,
            1 | 2 => 1,
            _ => 2,
        }];
        b.0 += hit as usize;
        b.1 += 1;
    }
    fn merge(&mut self, o: &Exposure) {
        for (a, b) in self.buckets.iter_mut().zip(&o.buckets) {
            a.0 += b.0;
            a.1 += b.1;
        }
    }
    fn settled_pct(&self) -> f64 {
        pct(self.buckets[2].0, self.buckets[2].1)
    }
    fn print(&self, label: &str) {
        let cols: Vec<String> = Self::LABELS
            .iter()
            .zip(&self.buckets)
            .map(|(l, &(hit, n))| format!("{l}={:5.1}% ({hit}/{n})", pct(hit, n)))
            .collect();
        println!("  {label:<12} {}", cols.join("  "));
    }
}

/// One simulated life with the keyboard. Halfway through, the brain is saved and loaded into a new
/// engine, so whatever helps afterwards has survived the file.
fn run_personal(o: &Opts, learning: bool, seed: u64) -> (Tally, [Exposure; 2]) {
    let sentences: Vec<String> = PERSONAL_SENTENCES.iter().map(|s| s.to_string()).collect();
    let mut uses: std::collections::HashMap<String, usize> = Default::default();
    let mut exposure = [Exposure::default(), Exposure::default()];
    let mut tally = Tally::default();
    let mut e = engine(o, learning);
    for (half, part) in sentences.chunks(sentences.len().div_ceil(2)).enumerate() {
        if half > 0 {
            e.flush_pending_observation();
            let brain = e.save_brain_bytes();
            e = engine(o, learning);
            e.load_brain_bytes(&brain).expect("own brain loads");
        }
        let who = Typist {
            // Twenty minutes apart: the gain has to come from lasting memory, not from repetition.
            pause_ms: 20 * 60_000,
            fix: Fix::Gestures,
            ..o.typist(seed + 1000 * half as u64)
        };
        tally.add(run(&mut e, part, &who, |want, hit| {
            let w = alpha(want);
            let kind = if PERSONAL_NEW.contains(&w.as_str()) {
                0
            } else if PERSONAL_RARE.contains(&w.as_str()) {
                1
            } else {
                return;
            };
            let n = uses.entry(w).or_insert(0);
            exposure[kind].add(*n, hit);
            *n += 1;
        }));
    }
    (tally, exposure)
}

impl Opts {
    /// The items `--half` selects.
    pub fn pick<'a, T>(&self, items: &'a [T]) -> &'a [T] {
        let (first, second) = items.split_at(items.len() / 2);
        match self.half {
            Some(1) => first,
            Some(_) => second,
            None => items,
        }
    }

    pub fn typist(&self, seed: u64) -> Typist {
        Typist {
            noise: self.noise,
            thumb: self.thumbs[seed as usize % self.thumbs.len()],
            seed,
            fix: Fix::Nothing,
            pause_ms: 0,
            misses: 0,
        }
    }
}

pub fn engine(o: &Opts, learning: bool) -> FluxKeyEngine {
    let mut e = FluxKeyEngine::new();
    e.load_lexicon_file(&o.lexicon).expect("load lexicon");
    e.load_ngram_file(&o.ngram).expect("load ngram");
    if let Some(g) = &o.gguf {
        let lm = GgufTransformerLm::load_file(g).expect("load gguf");
        let opts = Inline { when: When::AtCommit, in_private: true, ..Inline::default() };
        let opts = Inline { rounds: o.rounds, late: o.late, ..opts };
        let opts = if o.late > 0 { Inline { when: When::EachTap, ..opts } } else { opts };
        e.use_model_in_place(TapDecoder::new(lm).expect("a model for taps"), opts);
    }
    e.set_incognito(!learning);
    e
}

pub fn main(args: &[String]) {
    let assets = concat!(env!("CARGO_MANIFEST_DIR"), "/../../android/app/src/main/assets");
    let mut o = Opts {
        lexicon: format!("{assets}/lexicon.flx"),
        ngram: format!("{assets}/ngram.fln"),
        gguf: None,
        rounds: 2,
        late: 0,
        noise: 1.0,
        seeds: 3,
        thumbs: vec![THUMBS[0].1],
        misses: 0,
        half: None,
        min_personal_gain: None,
        min_top1: None,
        min_strict: None,
        min_new_words: None,
        max_broken: None,
        max_learning_loss: None,
    };
    let mut corpus = None;
    let mut personal = false;
    let mut repeat = false;
    let mut warmup = None;
    let mut pairs = None;
    let mut pairs_noise = 0.0;
    let mut noises = vec![0.6, 1.0];
    let mut arms = ARMS.join(",");
    let mut it = args.iter();
    while let Some(a) = it.next() {
        let mut val = || it.next().unwrap_or_else(|| panic!("{a} needs a value")).clone();
        match a.as_str() {
            "--lexicon" => o.lexicon = val(),
            "--ngram" => o.ngram = val(),
            "--gguf" => o.gguf = Some(val()),
            "--rounds" => o.rounds = val().parse().expect("--rounds"),
            "--late" => o.late = val().parse().expect("--late"),
            "--noise" => {
                noises = val().split(',').map(|n| n.parse().expect("--noise")).collect();
                o.noise = noises[0];
                pairs_noise = o.noise;
            }
            "--arms" => arms = val(),
            "--seeds" => o.seeds = val().parse().expect("--seeds"),
            "--thumb" => {
                let name = val();
                o.thumbs = THUMBS
                    .iter()
                    .filter(|t| name == "all" || t.0 == name)
                    .map(|t| t.1)
                    .collect();
                assert!(!o.thumbs.is_empty(), "unknown thumb {name}");
            }
            "--personal" => personal = true,
            "--repeat" => repeat = true,
            "--warmup" => warmup = Some(val().parse().expect("--warmup")),
            "--half" => o.half = Some(val().parse().expect("--half")),
            "--pairs" => pairs = Some(val()),
            "--min-personal-gain" => {
                o.min_personal_gain = Some(val().parse().expect("--min-personal-gain"))
            }
            "--misses" => o.misses = val().parse().expect("--misses"),
            "--min-top1" => o.min_top1 = Some(val().parse().expect("--min-top1")),
            "--min-strict" => o.min_strict = Some(val().parse().expect("--min-strict")),
            "--min-new-words" => o.min_new_words = Some(val().parse().expect("--min-new-words")),
            "--max-broken" => o.max_broken = Some(val().parse().expect("--max-broken")),
            "--max-learning-loss" => {
                o.max_learning_loss = Some(val().parse().expect("--max-learning-loss"))
            }
            _ if a.starts_with("--") => panic!("unknown option {a}"),
            _ => corpus = Some(a.clone()),
        }
    }
    if personal {
        return personal_main(&o);
    }
    if repeat {
        return crate::repeat::main(&o);
    }
    if let Some(file) = pairs {
        o.noise = pairs_noise;
        return pairs_main(&o, &file);
    }
    let corpus = corpus.expect("usage: fluxkey-bench eval <corpus.txt>|--personal|--repeat [options]");
    let (all, skipped) = load_corpus(&corpus);
    let (sentences, others) = match (o.half, warmup) {
        (Some(1), _) => (o.pick(&all), &all[all.len() / 2..]),
        (Some(_), _) => (o.pick(&all), &all[..all.len() / 2]),
        (None, Some(_)) => (&all[all.len() / 2..], &all[..all.len() / 2]),
        (None, None) => (&all[..], &[][..]),
    };
    let arms: Vec<&str> = arms.split(',').collect();
    assert!(arms.iter().all(|a| ARMS.contains(a)), "--arms takes {}", ARMS.join(","));
    let gated = [o.min_top1, o.min_strict, o.max_broken, o.max_learning_loss].iter().any(Option::is_some);
    assert!(!gated || ARMS.iter().all(|a| arms.contains(a)), "the limits need all arms");
    let wants = |arm: &str| arms.contains(&arm);
    let mut gates = Gates::default();
    for (i, noise) in noises.into_iter().enumerate() {
        o.noise = noise;
        println!(
            "{}{} sentences ({skipped} lines skipped), noise x{noise}, {} seeds{}",
            if i > 0 { "\n" } else { "" },
            sentences.len(),
            o.seeds,
            warmup.map_or(String::new(), |n: f32| format!(", after {} sentences at noise x{n}", others.len()))
        );
        // Clean taps are the same at every noise.
        let clean = i == 0 && wants("clean");
        score(&o, sentences, others, warmup, [clean, wants("off"), wants("on"), wants("fixer")], &mut gates);
    }
    gates.finish();
}

/// Type `sentences` once per arm (clean taps, learning off, learning on, a user who fixes mistakes), after the
/// warm-up text, if any.
fn score(
    o: &Opts,
    sentences: &[String],
    others: &[String],
    warmup: Option<f32>,
    [clean, off_arm, on_arm, fixer]: [bool; 4],
    gates: &mut Gates,
) {
    // Each arm/seed owns its engine, so they can run in parallel.
    // Type the warm-up text, if any, then the scored one.
    let life = |learning: bool, who: Typist| {
        let mut e = engine(o, learning);
        if let Some(noise) = warmup {
            run(&mut e, others, &Typist { noise, seed: who.seed + 1000, misses: 0, ..who }, |_, _| {});
        }
        run(&mut e, sentences, &who, |_, _| {})
    };
    let life = &life;
    let [mut clean_off, mut clean_on, mut off, mut on, mut fix_off, mut fix_on] =
        std::thread::scope(|s| {
            let clean = |learning: bool| {
                if !clean {
                    return vec![];
                }
                let who = Typist { noise: 0.0, ..o.typist(1) };
                vec![s.spawn(move || life(learning, who))]
            };
            let arm = |learning: bool, fix: Fix| {
                let asked = match fix {
                    Fix::Nothing if learning => on_arm,
                    Fix::Nothing => off_arm,
                    _ => fixer,
                };
                (1..=if asked { o.seeds } else { 0 })
                    .map(|seed| {
                        let show = learning && seed == 1 && fix == Fix::Nothing;
                        let who = Typist {
                            fix,
                            misses: if show { o.misses } else { 0 },
                            ..o.typist(seed)
                        };
                        s.spawn(move || life(learning, who))
                    })
                    .collect::<Vec<_>>()
            };
            let arms = [
                clean(false),
                clean(true),
                arm(false, Fix::Nothing),
                arm(true, Fix::Nothing),
                arm(false, Fix::Retype(1.0)),
                arm(true, Fix::Retype(1.0)),
            ];
            arms.map(|handles| {
                let mut t = Tally::default();
                for h in handles {
                    t.add(h.join().expect("eval thread"));
                }
                t
            })
        });
    for (label, tally) in [
        ("clean, off", &mut clean_off),
        ("clean, on", &mut clean_on),
        ("learning off", &mut off),
        ("learning on", &mut on),
        ("fixer, off", &mut fix_off),
        ("fixer, on", &mut fix_on),
    ] {
        if tally.words > 0 {
            tally.print(label);
        }
    }

    if let Some(m) = o.min_top1 {
        gates.check("top1 with learning on", on.top1_pct(), on.top1_pct() >= m, m);
    }
    if let Some(m) = o.min_strict.filter(|_| clean) {
        for (name, t) in [("off", &clean_off), ("on", &clean_on)] {
            let name = format!("clean taps with apostrophes, learning {name}");
            gates.check(&name, t.strict_pct(), t.strict_pct() >= m, m);
        }
    }
    if let Some(m) = o.max_broken.filter(|_| clean) {
        for (name, t) in [("off", &clean_off), ("on", &clean_on)] {
            let name = format!("false corrections on clean taps, learning {name}");
            gates.check(&name, t.broken_pct(), t.broken_pct() <= m, m);
        }
    }
    if let Some(m) = o.max_learning_loss {
        for (name, off, on) in [("", &off, &on), (" (fixer)", &fix_off, &fix_on)] {
            let loss = off.top1_pct() - on.top1_pct();
            gates.check(&format!("accuracy lost by learning{name}"), loss, loss <= m, m);
        }
    }
}

fn pairs_main(o: &Opts, file: &str) {
    let text = std::fs::read_to_string(file).unwrap_or_else(|e| panic!("read {file}: {e}"));
    let mut e = engine(o, false);
    let layout = default_qwerty_layout();
    let mut rng = Rng(0x5EED_F10C);
    let (mut n, mut hits, mut total, mut weight_hit, mut shown) = (0, 0, 0.0, 0.0, 0);
    for line in text.lines().filter(|l| !l.starts_with('#')) {
        let mut cols = line.split_whitespace();
        let (Some(typed), Some(want)) = (cols.next(), cols.next()) else { continue };
        let weight: f64 = cols.next().map_or(1.0, |w| w.parse().expect("weight"));
        e.reset_sentence();
        for (i, k) in typed.chars().filter_map(letter_idx).enumerate() {
            let at = 1_000 * n as u64 + TAP_MS * i as u64;
            let g = layout[k];
            let x = g.x + rng.normal() * g.w * 0.28 * o.noise;
            let y = g.y + rng.normal() * g.h * 0.26 * o.noise;
            e.push_tap(TapPoint::simple(x.clamp(0.0, 1.0), y.clamp(0.0, 1.0), at));
        }
        let act = e.commit_word(1_000 * n as u64 + 900);
        let hit = match want.split_once('_') {
            Some((a, b)) => act.committed.split_once(' ').is_some_and(|(x, y)| same_word(a, x) && same_word(b, y)),
            None => same_word(want, &act.committed),
        };
        n += 1;
        total += weight;
        if hit {
            hits += 1;
            weight_hit += weight;
        } else if shown < o.misses {
            shown += 1;
            println!("  {typed} -> {} (wanted {want})", act.committed);
        }
    }
    println!(
        "{file}: {:.2}% right ({hits}/{n}), {:.2}% by weight",
        pct(hits, n),
        100.0 * weight_hit / f64::max(total, 1e-12)
    );
}

fn personal_main(o: &Opts) {
    println!(
        "personal user: {} sentences, {} new + {} rare words, noise x{}, {} seeds",
        PERSONAL_SENTENCES.len(),
        PERSONAL_NEW.len(),
        PERSONAL_RARE.len(),
        o.noise,
        o.seeds
    );
    let mut settled = [0.0; 2];
    for (i, learning) in [false, true].into_iter().enumerate() {
        let mut tally = Tally::default();
        let mut exposure = [Exposure::default(), Exposure::default()];
        std::thread::scope(|s| {
            let handles: Vec<_> = (1..=o.seeds)
                .map(|seed| s.spawn(move || run_personal(o, learning, seed)))
                .collect();
            for h in handles {
                let (t, e) = h.join().expect("eval thread");
                tally.add(t);
                exposure[0].merge(&e[0]);
                exposure[1].merge(&e[1]);
            }
        });
        tally.print(if learning { "learning on" } else { "learning off" });
        exposure[0].print("new words");
        exposure[1].print("rare words");
        let mut all = exposure[0].clone();
        all.merge(&exposure[1]);
        settled[i] = all.settled_pct();
    }
    let gain = settled[1] - settled[0];
    println!("gain on personal words from the 4th use on: {gain:+.1} pts");
    let mut gates = Gates::default();
    if let Some(m) = o.min_personal_gain {
        gates.check("gain on personal words", gain, gain >= m, m);
    }
    gates.finish();
}

#[derive(Default)]
pub struct Gates {
    failed: bool,
}

impl Gates {
    pub fn check(&mut self, name: &str, value: f64, ok: bool, limit: f64) {
        println!("{} {name}: {value:.2} (limit {limit:.2})", if ok { "PASS" } else { "FAIL" });
        self.failed |= !ok;
    }
    pub fn finish(self) {
        if self.failed {
            std::process::exit(1);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn capitals_are_counted() {
        let mut c = Capitals::default();
        for (want, got) in
            [("Monday", "monday"), ("Monday", "Monday"), ("mark", "Mark"), ("mark", "mark"), ("O'Brien", "OBrien")]
        {
            c.count(want, got);
        }
        assert_eq!((c.words, c.wanted, c.missed, c.unwanted), (5, 3, 1, 1));
    }

    #[test]
    fn titles_do_not_count() {
        assert!(capitals_mean_something("See you in London on Monday then"));
        assert!(!capitals_mean_something("The Lord of The Rings Return Of The King"));
    }
}
