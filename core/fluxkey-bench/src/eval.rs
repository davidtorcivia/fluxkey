//! Held-out evaluation: types text the engine has never seen, with simulated thumb noise.
//!
//! The legacy `bench` subcommand replays ten fixed sentences through an engine that is learning
//! them, so it measures memorisation. This one streams each corpus sentence ONCE and reports:
//!   - `top1` / `top3`: the word that ended up in the text (after merges and retroactive edits)
//!   - `broken`: words whose literal keys were already right but autocorrect changed anyway. Learning
//!     also moves the literal reading, so the share of right literals is printed next to it.
//!   - `off` vs `on`: personal learning disabled vs enabled. `on` must never be worse than `off`.
//!   - `clean`: dead-centre taps, where every change is by definition a false correction
//!   - `fixer`: the simulated user deletes every wrong word and puts the right one in its place, so
//!     later words see the right context and learning gets the right evidence
//!
//! `--personal` replaces the corpus with a built-in user whose names, jargon and favourite rare words
//! recur in fresh sentences. There learning has to pay off, not just do no harm.
//!
//! Corpus format: one sentence per line, words of ASCII letters/apostrophes, space separated.
//! Lines containing anything else are skipped (and counted).
//!
//!   fluxkey-bench eval corpus.txt [--lexicon F] [--ngram F] [--gguf F] [--noise 1.0] [--seeds 3]
//!       [--thumb right|left|hands|all] [--misses N]
//!       [--min-top1 PCT] [--max-broken PCT] [--max-learning-loss PCT]
//!   fluxkey-bench eval --personal [--min-personal-gain PCT] [--noise ..] [--seeds ..] [--thumb ..]
//!   fluxkey-bench eval --pairs FILE [--misses N] [--noise 0]    (lines of `typed wanted [weight]`: single words
//!       without context, dead-centre taps by default; `typed` equal to `wanted` means it must be left alone, and
//!       `_` in `wanted` is a missed space)

use std::time::Instant;

use fluxkey_core::spatial::default_qwerty_layout;
use fluxkey_core::types::{letter_idx, TapPoint};
use fluxkey_core::{CommitAction, FluxKeyEngine};

use crate::Rng;

const TAP_MS: u64 = 65;
const WORD_GAP_MS: u64 = 120;

struct Opts {
    lexicon: String,
    ngram: String,
    gguf: Option<String>,
    noise: f32,
    seeds: u64,
    thumbs: Vec<Thumb>,
    misses: usize,
    min_personal_gain: Option<f64>,
    min_top1: Option<f64>,
    max_broken: Option<f64>,
    max_learning_loss: Option<f64>,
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

/// What the simulated user does about a wrong word.
#[derive(Clone, Copy, PartialEq)]
pub enum Fix {
    Nothing,
    /// Delete it and put the right word there.
    Replace,
    /// Swipe Up when the literal keys were right, Swipe Down when the word is among the
    /// alternatives, otherwise delete and replace.
    Gestures,
}

#[derive(Default, Clone)]
pub struct Tally {
    words: usize,
    top1: usize,
    top3: usize,
    raw_right: usize,
    broken: usize,
    fixed: usize,
    in_vocab: usize,
    in_vocab_top1: usize,
    commit_us: Vec<f64>,
}

impl Tally {
    fn add(&mut self, o: Tally) {
        self.words += o.words;
        self.top1 += o.top1;
        self.top3 += o.top3;
        self.raw_right += o.raw_right;
        self.broken += o.broken;
        self.fixed += o.fixed;
        self.in_vocab += o.in_vocab;
        self.in_vocab_top1 += o.in_vocab_top1;
        self.commit_us.extend(o.commit_us);
    }
    fn top1_pct(&self) -> f64 {
        pct(self.top1, self.words)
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
            "{label:<14} words={:<6} top1={:5.2}% top3={:5.2}% | literal right={:5.2}% | typos fixed={:5.1}% ({}/{}) | broken={:4.2}% ({}) | in-vocab top1={:5.2}% (OOV {:.1}%) | commit p99={:.0}us",
            self.words,
            self.top1_pct(),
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
    }
}

fn pct(a: usize, b: usize) -> f64 {
    100.0 * a as f64 / b.max(1) as f64
}

fn alpha(s: &str) -> String {
    s.chars()
        .filter(|c| c.is_ascii_alphabetic())
        .map(|c| c.to_ascii_lowercase())
        .collect()
}

/// Same letters, ignoring case and apostrophes, and not split into two words.
fn same_word(want: &str, got: &str) -> bool {
    !got.contains(' ') && alpha(want) == alpha(got)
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

struct Slot {
    want: String,
    got: String,
    raw: String,
    in_top3: bool,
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

/// Type every sentence once. `on_word(want, hit)` sees each word as it was committed or
/// retroactively changed, before the simulated user repairs anything.
pub fn run(
    engine: &mut FluxKeyEngine,
    sentences: &[String],
    who: &Typist,
    mut on_word: impl FnMut(&str, bool),
) -> Tally {
    let layout = default_qwerty_layout();
    let mut rng = Rng(who.seed.wrapping_mul(0x9E37_79B9_7F4A_7C15) ^ 0x5EED_F10C);
    let mut tally = Tally::default();
    let mut clock = 10_000u64;
    let mut shown = 0usize;

    for sentence in sentences {
        engine.reset_sentence();
        clock += who.pause_ms;
        let mut slots: Vec<Slot> = Vec::new();
        for word in sentence.split(' ') {
            for ch in alpha(word).chars() {
                let g = layout[letter_idx(ch).expect("ascii letter")];
                let (off_x, off_y) = match who.noise > 0.0 {
                    true if g.x < 0.5 => who.thumb.left,
                    true => who.thumb.right,
                    false => (0.0, 0.0),
                };
                let x = (g.x + off_x + rng.normal() * g.w * 0.28 * who.noise).clamp(0.0, 1.0);
                let y = (g.y + off_y + rng.normal() * g.h * 0.26 * who.noise).clamp(0.0, 1.0);
                clock += TAP_MS;
                engine.push_tap(TapPoint::simple(x, y, clock));
            }
            let t0 = Instant::now();
            let act = engine.commit_word(false, false, clock);
            tally.commit_us.push(t0.elapsed().as_secs_f64() * 1e6);
            engine.prewarm_neural(false);
            clock += WORD_GAP_MS;

            let mut prev_changed = false;
            if act.merged_prev_word {
                // Two typed words became one: both are wrong, whatever the merged text says.
                if let Some(prev) = slots.last_mut() {
                    prev.got = format!("<merged {}>", act.committed);
                    prev.in_top3 = false;
                }
            } else if let (Some(retro), Some(prev)) = (&act.retroactive, slots.last_mut()) {
                prev.got = retro.new_word.clone();
                prev_changed = true;
            }
            slots.push(Slot {
                want: word.to_string(),
                in_top3: !act.merged_prev_word
                    && act.candidates.iter().take(3).any(|c| same_word(word, &c.word)),
                got: if act.merged_prev_word {
                    format!("<merged {}>", act.committed)
                } else {
                    act.committed.clone()
                },
                raw: act.raw_literal.clone(),
            });
            if who.fix != Fix::Nothing {
                let n = slots.len();
                let prev_broken = prev_changed && !same_word(&slots[n - 2].want, &slots[n - 2].got);
                if act.merged_prev_word || prev_broken {
                    if !act.merged_prev_word {
                        engine.on_word_deleted();
                    }
                    engine.on_word_deleted();
                    engine.on_word_restored(&slots[n - 2].want);
                    engine.on_word_restored(word);
                } else if !same_word(word, &act.committed) {
                    repair(engine, word, &act, who.fix);
                }
            }
        }
        for s in slots {
            let hit = same_word(&s.want, &s.got);
            let raw_hit = same_word(&s.want, &s.raw);
            let known = engine.lexicon.lookup_alpha(&alpha(&s.want)).is_some();
            on_word(&s.want, hit);
            tally.words += 1;
            tally.top1 += hit as usize;
            tally.top3 += (hit || s.in_top3) as usize;
            tally.raw_right += raw_hit as usize;
            tally.broken += (raw_hit && !hit) as usize;
            tally.fixed += (!raw_hit && hit) as usize;
            tally.in_vocab += known as usize;
            tally.in_vocab_top1 += (known && hit) as usize;
            if !hit && shown < who.misses {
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
    tally
}

/// The last committed word is wrong: the user makes it `want`.
fn repair(engine: &mut FluxKeyEngine, want: &str, act: &CommitAction, fix: Fix) {
    if fix == Fix::Gestures {
        if same_word(want, &act.raw_literal) && engine.revert_and_learn_last().is_some() {
            return;
        }
        if act.candidates.iter().any(|c| same_word(want, &c.word)) {
            for _ in 0..act.candidates.len() {
                match engine.cycle_next_candidate() {
                    Some((_, now)) if same_word(want, &now) => return,
                    Some(_) => {}
                    None => break,
                }
            }
        }
    }
    engine.on_word_deleted();
    engine.on_word_restored(want);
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
    fn typist(&self, seed: u64) -> Typist {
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

fn engine(o: &Opts, learning: bool) -> FluxKeyEngine {
    let mut e = FluxKeyEngine::new();
    e.load_lexicon_file(&o.lexicon).expect("load lexicon");
    e.load_ngram_file(&o.ngram).expect("load ngram");
    if let Some(g) = &o.gguf {
        e.load_gguf_file(g).expect("load gguf");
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
        noise: 1.0,
        seeds: 3,
        thumbs: vec![THUMBS[0].1],
        misses: 0,
        min_personal_gain: None,
        min_top1: None,
        max_broken: None,
        max_learning_loss: None,
    };
    let mut corpus = None;
    let mut personal = false;
    let mut pairs = None;
    let mut pairs_noise = 0.0;
    let mut it = args.iter();
    while let Some(a) = it.next() {
        let mut val = || it.next().unwrap_or_else(|| panic!("{a} needs a value")).clone();
        match a.as_str() {
            "--lexicon" => o.lexicon = val(),
            "--ngram" => o.ngram = val(),
            "--gguf" => o.gguf = Some(val()),
            "--noise" => {
                o.noise = val().parse().expect("--noise");
                pairs_noise = o.noise;
            }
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
            "--pairs" => pairs = Some(val()),
            "--min-personal-gain" => {
                o.min_personal_gain = Some(val().parse().expect("--min-personal-gain"))
            }
            "--misses" => o.misses = val().parse().expect("--misses"),
            "--min-top1" => o.min_top1 = Some(val().parse().expect("--min-top1")),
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
    if let Some(file) = pairs {
        o.noise = pairs_noise;
        return pairs_main(&o, &file);
    }
    let corpus = corpus.expect("usage: fluxkey-bench eval <corpus.txt>|--personal [options]");
    let (sentences, skipped) = load_corpus(&corpus);
    println!(
        "{} sentences ({skipped} lines skipped), noise x{}, {} seeds",
        sentences.len(),
        o.noise,
        o.seeds
    );

    // Each arm/seed owns its engine, so they can run in parallel.
    let o = &o;
    let sentences = &sentences;
    let [mut clean_off, mut clean_on, mut off, mut on, mut fix_off, mut fix_on] =
        std::thread::scope(|s| {
            let clean = |learning: bool| {
                let who = Typist { noise: 0.0, ..o.typist(1) };
                vec![s.spawn(move || run(&mut engine(o, learning), sentences, &who, |_, _| {}))]
            };
            let arm = |learning: bool, fix: Fix| {
                (1..=o.seeds)
                    .map(|seed| {
                        let show = learning && seed == 1 && fix == Fix::Nothing;
                        let who = Typist {
                            fix,
                            misses: if show { o.misses } else { 0 },
                            ..o.typist(seed)
                        };
                        s.spawn(move || run(&mut engine(o, learning), sentences, &who, |_, _| {}))
                    })
                    .collect::<Vec<_>>()
            };
            let arms = [
                clean(false),
                clean(true),
                arm(false, Fix::Nothing),
                arm(true, Fix::Nothing),
                arm(false, Fix::Replace),
                arm(true, Fix::Replace),
            ];
            arms.map(|handles| {
                let mut t = Tally::default();
                for h in handles {
                    t.add(h.join().expect("eval thread"));
                }
                t
            })
        });
    clean_off.print("clean, off");
    clean_on.print("clean, on");
    off.print("learning off");
    on.print("learning on");
    fix_off.print("fixer, off");
    fix_on.print("fixer, on");

    let mut gates = Gates::default();
    if let Some(m) = o.min_top1 {
        gates.check("top1 with learning on", on.top1_pct(), on.top1_pct() >= m, m);
    }
    if let Some(m) = o.max_broken {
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
    gates.finish();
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
        let act = e.commit_word(false, false, 1_000 * n as u64 + 900);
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
struct Gates {
    failed: bool,
}

impl Gates {
    fn check(&mut self, name: &str, value: f64, ok: bool, limit: f64) {
        println!("{} {name}: {value:.2} (limit {limit:.2})", if ok { "PASS" } else { "FAIL" });
        self.failed |= !ok;
    }
    fn finish(self) {
        if self.failed {
            std::process::exit(1);
        }
    }
}
