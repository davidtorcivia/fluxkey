//! Typing on real keys: simulated slips of two thumbs, which the engine only sees as key codes and times.
//!
//!   fluxkey-bench phys corpus.txt [--also F]... [--half 1|2] [--rate 0.05] [--seeds 4] [--gguf F] [--show N]
//!       [--gates]
//!
//! The first corpus is everyday text. Each `--also` file holds text full of words that the dictionary may lack
//! (names, slang), where only the harm is judged. `--gates` fails if a target is missed.
//!
//! What it reports, at `--rate` slips per press and, for comparison, at the rate of somebody who does not look:
//!   - wrong words before and after correction, and for each kind of slip how many of its words were put right
//!   - broken: right words that were changed all the same
//!   - made worse: slips that became another wrong word instead of staying what was typed
//!   - the space one letter too early or too late, and right pairs of words that were taken for that
//!   - capitals from letting go of Shift too late
//!   - the same text with the capitals inside its sentences typed by hand, which mostly begin names
//!   - right text again, with many of the gaps around Space and between two hands as short as those of slips
//!   - what learning costs somebody who corrects nothing
//!   - the time each press and each Space takes
//!
//! The shares of the slips follow what was measured with thumbs on small real keyboards, where about 60% are a
//! neighbour pressed instead of the key or along with it. How that divides further is an assumption.

use std::collections::BTreeMap;
use std::sync::Mutex;
use std::time::Instant;

use fluxkey_core::gguf_lm::GgufTransformerLm;
use fluxkey_core::model_worker::{Inline, When};
use fluxkey_core::spatial::default_qwerty_layout;
use fluxkey_core::tap_lm::TapDecoder;
use fluxkey_core::types::letter_idx;
use fluxkey_core::{CommitAction, FluxKeyEngine, LetterCase};

use crate::eval::{alpha, load_corpus, pct, same_word};
use crate::Rng;

/// Out of 100 slips. Swaps need two hands, so they are drawn apart from the others.
const SLIPS: [(&str, f32); 5] =
    [("neighbour", 0.30), ("roll", 0.24), ("bounce", 0.07), ("missing", 0.16), ("other letter", 0.04)];
const SWAP: f32 = 0.11;
const NO_SPACE: f32 = 0.05;
const BLIND_RATE: f32 = 0.14;
/// How many of the gaps between two hands, or next to Space, are as short as those of slips in the quick text.
const QUICK_GAPS: f32 = 0.3;

struct Opts {
    corpus: String,
    also: Vec<String>,
    half: Option<usize>,
    rate: f32,
    seeds: u64,
    gguf: Option<String>,
    show: usize,
    capitals: bool,
}

#[derive(Default)]
struct Kind {
    words: usize,
    right: usize,
    made_worse: usize,
}

#[derive(Default)]
struct Tally {
    kinds: BTreeMap<&'static str, Kind>,
    presses: usize,
    slips: usize,
    right_typed: usize,
    broken: usize,
    pairs: usize,
    moved: usize,
    press_us: Vec<f64>,
    space_us: Vec<f64>,
}

impl Tally {
    fn add(&mut self, o: Tally) {
        for (name, k) in o.kinds {
            let sum = self.kinds.entry(name).or_default();
            sum.words += k.words;
            sum.right += k.right;
            sum.made_worse += k.made_worse;
        }
        self.presses += o.presses;
        self.slips += o.slips;
        self.right_typed += o.right_typed;
        self.broken += o.broken;
        self.pairs += o.pairs;
        self.moved += o.moved;
        self.press_us.extend(o.press_us);
        self.space_us.extend(o.space_us);
    }

    fn slipped(&self) -> usize {
        self.kinds.values().map(|k| k.words).sum()
    }

    fn words(&self) -> usize {
        self.right_typed + self.slipped()
    }

    fn wrong_pct(&self) -> f64 {
        let right: usize = self.kinds.values().map(|k| k.right).sum();
        pct(self.broken + self.slipped() - right, self.words())
    }

    fn broken_pct(&self) -> f64 {
        pct(self.broken, self.right_typed)
    }

    fn made_worse_pct(&self) -> f64 {
        pct(self.kinds.values().map(|k| k.made_worse).sum(), self.words())
    }

    fn fixed_pct(&self, kind: &str) -> f64 {
        self.kinds.get(kind).map_or(0.0, |k| pct(k.right, k.words))
    }

    fn print(&self, what: &str) {
        println!(
            "{what:<16} {} words, {:.1} slips per 100 presses | wrong {:5.2}% -> {:.2}% | broken {:.3}% ({}) | made worse {:.2}%",
            self.words(),
            pct(self.slips, self.presses),
            pct(self.slipped(), self.words()),
            self.wrong_pct(),
            self.broken_pct(),
            self.broken,
            self.made_worse_pct(),
        );
        let fixed: Vec<String> =
            self.kinds.iter().map(|(name, k)| format!("{name} {:.1}%", pct(k.right, k.words))).collect();
        println!("  put right: {}", fixed.join(", "));
    }
}

struct Thumbs {
    rng: Rng,
    clock: u64,
    /// Neighbours of each key.
    near: Vec<Vec<usize>>,
    is_left: [bool; 26],
    quick_gaps: f32,
    /// None after Space.
    last: Option<usize>,
}

/// The keys as they come, with the time since the one before.
struct Typed {
    keys: Vec<(usize, u64)>,
    slips: Vec<&'static str>,
}

impl Thumbs {
    fn new(seed: u64) -> Self {
        let layout = default_qwerty_layout();
        let is_near = |a: usize, b: usize| {
            let (p, q) = (layout[a], layout[b]);
            let (dx, dy) = (((p.x - q.x) / p.w).abs(), ((p.y - q.y) / p.h).abs());
            a != b && (dx < 1.1 && dy < 0.1 || dx < 0.8 && dy < 1.1)
        };
        Self {
            rng: Rng(seed.wrapping_mul(0x9E37_79B9_7F4A_7C15) ^ 77),
            clock: 10_000,
            near: (0..26).map(|a| (0..26).filter(|&b| is_near(a, b)).collect()).collect(),
            is_left: std::array::from_fn(|k| layout[k].x < 0.5),
            quick_gaps: 0.0,
            last: None,
        }
    }

    fn below(&mut self, n: usize) -> usize {
        self.rng.next_u32() as usize % n
    }

    /// Between two keys: 130 ms at the median, which is fast for thumbs.
    fn gap(&mut self) -> u64 {
        30 + (100.0 * (0.35 * self.rng.normal()).exp()) as u64
    }

    /// The same before `key`, or before Space.
    fn gap_before(&mut self, key: Option<usize>) -> u64 {
        let one_hand = self.last.zip(key).is_some_and(|(a, b)| self.is_left[a] == self.is_left[b]);
        self.last = key;
        if self.quick_gaps > 0.0 && !one_hand && self.rng.f32() < self.quick_gaps {
            return 20 + self.below(56) as u64;
        }
        self.gap()
    }

    fn slip(&mut self, rate: f32) -> Option<&'static str> {
        let mut u = self.rng.f32() / rate;
        SLIPS.iter().find_map(|&(kind, share)| {
            u -= share;
            (u < 0.0).then_some(kind)
        })
    }

    fn type_letters(&mut self, wanted: &[usize], rate: f32) -> Typed {
        let (mut keys, mut slips) = (Vec::new(), Vec::new());
        let mut i = 0;
        while i < wanted.len() {
            let want = wanted[i];
            let gap = self.gap_before(Some(want));
            i += 1;
            // About half of all pairs are typed by two hands.
            let next = wanted.get(i).copied().filter(|&n| self.is_left[n] != self.is_left[want]);
            if let Some(next) = next.filter(|_| self.rng.f32() < 2.0 * SWAP * rate) {
                keys.push((next, gap));
                keys.push((want, 5 + self.below(60) as u64));
                slips.push("swap");
                i += 1;
                continue;
            }
            let pick = self.below(self.near[want].len());
            let other = self.near[want][pick];
            match self.slip(rate) {
                Some("missing") if wanted.len() < 2 => keys.push((want, gap)),
                None => keys.push((want, gap)),
                Some(kind) => {
                    slips.push(kind);
                    match kind {
                        "neighbour" => keys.push((other, gap)),
                        "roll" => {
                            let (a, b) = if self.rng.f32() < 0.5 { (want, other) } else { (other, want) };
                            keys.push((a, gap));
                            keys.push((b, 4 + self.below(40) as u64));
                        }
                        "bounce" => {
                            keys.push((want, gap));
                            keys.push((want, 8 + self.below(32) as u64));
                        }
                        "missing" => {}
                        _ => keys.push((self.below(26), gap)),
                    }
                }
            }
        }
        Typed { keys, slips }
    }

    fn press(&mut self, e: &mut FluxKeyEngine, keys: &[(usize, u64)], capitals: usize, us: &mut Vec<f64>) {
        for (i, &(key, gap)) in keys.iter().enumerate() {
            self.clock += gap;
            let key = (b'a' + key as u8) as char;
            let case = if i < capitals { LetterCase::Shift } else { LetterCase::Lower };
            let t = Instant::now();
            e.push_press(key, self.clock, case, false);
            us.push(t.elapsed().as_secs_f64() * 1e6);
        }
    }

    fn space(&mut self, e: &mut FluxKeyEngine, gap: u64) -> CommitAction {
        self.clock += gap;
        e.commit_word(self.clock)
    }

    /// A word without slips and the space after it.
    fn word(&mut self, e: &mut FluxKeyEngine, word: &str) -> CommitAction {
        for c in word.chars() {
            self.clock += self.gap();
            e.push_press(c, self.clock, LetterCase::Lower, false);
        }
        let gap = self.gap();
        self.space(e, gap)
    }
}

fn engine(gguf: &Option<String>, learning: bool) -> FluxKeyEngine {
    let assets = concat!(env!("CARGO_MANIFEST_DIR"), "/../../android/app/src/main/assets");
    let mut e = FluxKeyEngine::new();
    e.load_lexicon_file(format!("{assets}/lexicon.flx")).expect("load lexicon");
    e.load_ngram_file(format!("{assets}/ngram.fln")).expect("load ngram");
    if let Some(file) = gguf {
        let lm = GgufTransformerLm::load_file(file).expect("load gguf");
        let opts = Inline { when: When::AtCommit, in_private: true, ..Inline::default() };
        e.use_model_in_place(TapDecoder::new(lm).expect("a model for taps"), opts);
    }
    e.set_incognito(!learning);
    e
}

/// A word as it stands in the text, or two if their space was not typed.
struct Slot {
    want: String,
    typed: String,
    now: String,
    slips: Vec<&'static str>,
}

/// How many of the first letters somebody typed as capitals. `I` gets its own from the keyboard.
fn capitals(word: &str) -> usize {
    let upper = |c: char| c.is_ascii_uppercase();
    if !word.starts_with(upper) || word.split('\'').next() == Some("I") {
        0
    } else if word.len() > 1 && !word.contains(|c: char| c.is_ascii_lowercase()) {
        usize::MAX
    } else {
        1
    }
}

fn is_right(want: &str, got: &str) -> bool {
    match want.contains(' ') {
        true => got.contains(' ') && alpha(want) == alpha(got),
        false => same_word(want, got),
    }
}

fn type_text(o: &Opts, text: &[String], rate: f32, quick_gaps: f32, seed: u64, learning: bool) -> Tally {
    let mut e = engine(&o.gguf, learning);
    let mut thumbs = Thumbs { quick_gaps, ..Thumbs::new(seed) };
    let mut tally = Tally::default();
    let mut shown = 0;
    for line in text {
        e.reset_sentence();
        thumbs.clock += 2000;
        let mut slots: Vec<Slot> = Vec::new();
        let mut words = line.split(' ').peekable();
        while let Some(word) = words.next() {
            let mut want = word.to_string();
            let mut slips = Vec::new();
            // Every fifth press is a space.
            if words.peek().is_some() && thumbs.rng.f32() < rate * NO_SPACE * 4.0 {
                want = format!("{want} {}", words.next().unwrap());
                slips.push("no space");
            }
            let letters: Vec<usize> = alpha(&want).chars().filter_map(letter_idx).collect();
            let typed = thumbs.type_letters(&letters, rate);
            tally.presses += letters.len();
            tally.slips += typed.slips.len();
            slips.extend(typed.slips);
            if typed.keys.is_empty() {
                continue;
            }
            let capitals = if o.capitals && !slots.is_empty() { capitals(&want) } else { 0 };
            thumbs.press(&mut e, &typed.keys, capitals, &mut tally.press_us);
            let gap = thumbs.gap_before(None);
            let t = Instant::now();
            let act = thumbs.space(&mut e, gap);
            tally.space_us.push(t.elapsed().as_secs_f64() * 1e6);
            tally.pairs += usize::from(!slots.is_empty());
            tally.moved += usize::from(act.moved_space);
            let mut now = act.committed.clone();
            if let Some(prev) = slots.last_mut() {
                if act.merged_prev_word {
                    // Two words became one: both are wrong, whatever it says.
                    prev.now.clear();
                    now.clear();
                } else if let Some(change) = &act.retroactive {
                    prev.now = change.new_word.clone();
                }
            }
            slots.push(Slot { want, typed: act.raw_literal, now, slips });
        }
        for s in slots {
            let right = is_right(&s.want, &s.now);
            if is_right(&s.want, &s.typed) {
                tally.right_typed += 1;
                tally.broken += usize::from(!right);
            } else {
                let kind = if let [one] = s.slips[..] { one } else { "several" };
                let k = tally.kinds.entry(kind).or_default();
                k.words += 1;
                k.right += usize::from(right);
                k.made_worse += usize::from(!right && !s.typed.eq_ignore_ascii_case(&s.now));
            }
            if !right && seed == 1 && shown < o.show {
                shown += 1;
                println!("  {} typed {} became {}  {}", s.want, s.typed, s.now, s.slips.join(", "));
            }
        }
    }
    tally
}

/// The same text with every seed, spread over the cores.
fn with_seeds<R: Send>(seeds: u64, run: impl Fn(u64) -> R + Sync) -> Vec<R> {
    let next = Mutex::new(1..=seeds);
    let done = Mutex::new(Vec::new());
    std::thread::scope(|s| {
        for _ in 0..std::thread::available_parallelism().map_or(1, |n| n.get()) {
            s.spawn(|| loop {
                let Some(seed) = next.lock().unwrap().next() else { break };
                let r = run(seed);
                done.lock().unwrap().push((seed, r));
            });
        }
    });
    let mut done = done.into_inner().unwrap();
    done.sort_by_key(|d| d.0);
    done.into_iter().map(|d| d.1).collect()
}

fn typed_by_all(o: &Opts, text: &[String], rate: f32, learning: bool) -> Tally {
    let mut sum = Tally::default();
    with_seeds(o.seeds, |seed| type_text(o, text, rate, 0.0, seed, learning)).into_iter().for_each(|t| sum.add(t));
    sum
}

/// `(pairs with the space off by one, of them put right, pairs typed right, of them changed)`
fn misplaced_spaces(o: &Opts, text: &[String], seed: u64) -> [usize; 4] {
    let mut e = engine(&o.gguf, false);
    let mut thumbs = Thumbs::new(seed);
    let mut n = [0; 4];
    for line in text {
        let words: Vec<String> = line.split(' ').map(alpha).collect();
        if words.len() < 2 {
            continue;
        }
        // Once as it should be, once with one space on the wrong side of a letter.
        e.reset_sentence();
        for w in &words {
            let act = thumbs.word(&mut e, w);
            n[3] += usize::from(act.moved_space);
        }
        n[2] += words.len() - 1;

        let at = 1 + thumbs.below(words.len() - 1);
        let is_early = thumbs.below(2) == 0;
        let (first, second) = (&words[at - 1], &words[at]);
        if if is_early { first } else { second }.len() < 2 {
            continue;
        }
        e.reset_sentence();
        for w in &words[..at - 1] {
            thumbs.word(&mut e, w);
        }
        // The two hands come in the wrong order, as in any other swap.
        let (kept, jumped) = if is_early { first.split_at(first.len() - 1) } else { second.split_at(1) };
        let (head, tail) = if is_early {
            (kept.to_string(), format!("{jumped}{second}"))
        } else {
            (format!("{first}{kept}"), jumped.to_string())
        };
        let close = 5 + thumbs.below(80) as u64;
        for c in head.chars() {
            thumbs.clock += thumbs.gap();
            e.push_press(c, thumbs.clock, LetterCase::Lower, false);
        }
        let gap = if is_early { thumbs.gap() } else { close };
        let before = thumbs.space(&mut e, gap);
        for (i, c) in tail.chars().enumerate() {
            thumbs.clock += if i == 0 && is_early { close } else { thumbs.gap() };
            e.push_press(c, thumbs.clock, LetterCase::Lower, false);
        }
        let gap = thumbs.gap();
        let act = thumbs.space(&mut e, gap);
        let now = act.retroactive.map_or(before.committed, |r| r.new_word);
        n[0] += 1;
        n[1] += usize::from(!act.merged_prev_word && same_word(first, &now) && same_word(second, &act.committed));
    }
    n
}

/// Words with a second capital from holding Shift for too long, and words that are written like that.
fn late_shift(o: &Opts, text: &[String]) -> (usize, usize, Vec<String>) {
    let mut e = engine(&o.gguf, false);
    let mut thumbs = Thumbs::new(1);
    let mut write = |word: &str| {
        e.reset_sentence();
        for c in word.chars() {
            thumbs.clock += thumbs.gap();
            let case = if c.is_ascii_uppercase() { LetterCase::Shift } else { LetterCase::Lower };
            e.push_press(c, thumbs.clock, case, case == LetterCase::Shift);
        }
        let gap = thumbs.gap();
        thumbs.space(&mut e, gap).committed
    };
    let (mut words, mut right) = (0, 0);
    for word in text.iter().filter_map(|l| l.split(' ').next()).filter(|w| w.len() > 2 && !w.contains('\'')).take(1000) {
        let want = format!("{}{}", word[..1].to_ascii_uppercase(), word[1..].to_ascii_lowercase());
        let want = write(&want);
        let typed = format!("{}{}", word[..2].to_ascii_uppercase(), word[2..].to_ascii_lowercase());
        words += 1;
        right += usize::from(write(&typed) == want);
    }
    let kept = ["IDs", "PCs", "TVs", "CDs", "DVDs", "MPs", "DJs", "iPhone", "McDonald", "PhD", "USB"];
    (words, right, kept.iter().filter(|w| write(w) != **w).map(|w| w.to_string()).collect())
}

fn times(us: &mut [f64]) -> String {
    us.sort_by(f64::total_cmp);
    let at = |p: f64| us.get((us.len() as f64 * p) as usize).copied().unwrap_or(0.0);
    format!("p50 {:.0} us, p95 {:.0} us, p99 {:.0} us", at(0.5), at(0.95), at(0.99))
}

/// Compares with the targets.
#[derive(Default)]
struct Gates {
    missed: usize,
}

impl Gates {
    fn check(&mut self, what: &str, value: f64, limit: f64, at_least: bool) {
        let ok = if at_least { value >= limit } else { value <= limit };
        self.missed += usize::from(!ok);
        let sign = if at_least { "at least" } else { "at most" };
        println!("  {} {what:<44} {value:8.3}   {sign} {limit}", if ok { "ok    " } else { "MISSED" });
    }
}

pub fn main(args: &[String]) {
    let mut o = Opts {
        corpus: String::new(),
        also: Vec::new(),
        half: None,
        rate: 0.05,
        seeds: 4,
        gguf: None,
        show: 0,
        capitals: false,
    };
    let mut must_pass = false;
    let mut it = args.iter();
    while let Some(a) = it.next() {
        let mut val = || it.next().unwrap_or_else(|| panic!("{a} needs a value")).clone();
        match a.as_str() {
            "--also" => o.also.push(val()),
            "--half" => o.half = Some(val().parse().expect("--half")),
            "--rate" => o.rate = val().parse().expect("--rate"),
            "--seeds" => o.seeds = val().parse().expect("--seeds"),
            "--gguf" => o.gguf = Some(val()),
            "--show" => o.show = val().parse().expect("--show"),
            "--gates" => must_pass = true,
            _ if a.starts_with("--") => panic!("unknown option {a}"),
            _ => o.corpus = a.clone(),
        }
    }
    assert!(!o.corpus.is_empty(), "usage: fluxkey-bench phys <corpus.txt> [options]");
    let all = load_corpus(&o.corpus).0;
    let text = match o.half {
        Some(1) => &all[..all.len() / 2],
        Some(2) => &all[all.len() / 2..],
        _ => &all[..],
    };
    let mut gates = Gates::default();

    let mut usual = typed_by_all(&o, text, o.rate, false);
    usual.print("everyday text");
    let quiet = Opts { also: Vec::new(), corpus: String::new(), gguf: o.gguf.clone(), show: 0, ..o };
    let shifting = Opts { also: Vec::new(), corpus: String::new(), gguf: o.gguf.clone(), show: 0, capitals: true, ..o };
    typed_by_all(&quiet, text, BLIND_RATE, false).print("without looking");
    let learning = typed_by_all(&quiet, text, o.rate, true);
    learning.print("with learning");
    let capitals = typed_by_all(&shifting, text, o.rate, false);
    capitals.print("with capitals");
    let mut others: Vec<(String, Tally)> = Vec::new();
    for file in &o.also {
        let text = load_corpus(file).0;
        let name = file.rsplit('/').next().unwrap_or(file);
        others.push((name.to_string(), typed_by_all(&o, &text, o.rate, false)));
        others.push((format!("{name} with capitals"), typed_by_all(&shifting, &text, o.rate, false)));
    }
    for (name, tally) in &others {
        tally.print(name);
    }

    let mut quick = Tally::default();
    with_seeds(o.seeds, |seed| type_text(&o, text, 0.0, QUICK_GAPS, seed, false)).into_iter().for_each(|t| quick.add(t));
    quick.print("quick, no slips");

    let mut spaces = [0; 4];
    for n in with_seeds(o.seeds, |seed| misplaced_spaces(&o, text, seed)) {
        (0..4).for_each(|i| spaces[i] += n[i]);
    }
    let (shifted, unshifted, lost) = late_shift(&o, text);
    println!("space off by one: {} pairs; right pairs: {}", spaces[0], spaces[2]);
    println!("press: {}", times(&mut usual.press_us));
    println!("space: {}", times(&mut usual.space_us));
    println!("targets");
    gates.check("right words broken, %", usual.broken_pct(), 0.05, false);
    gates.check("wrong words left, %", usual.wrong_pct(), 4.5, false);
    gates.check("slips made into another wrong word, %", usual.made_worse_pct(), 0.7, false);
    for (kind, least) in [("roll", 94.0), ("bounce", 92.0), ("swap", 90.0), ("neighbour", 80.0), ("missing", 42.0)] {
        gates.check(&format!("{kind} put right, %"), usual.fixed_pct(kind), least, true);
    }
    for (name, tally) in &others {
        gates.check(&format!("right words broken in {name}, %"), tally.broken_pct(), 0.2, false);
    }
    gates.check("space off by one put right, %", pct(spaces[1], spaces[0]), 90.0, true);
    gates.check("right pairs taken for that, %", pct(spaces[3], spaces[2]), 0.05, false);
    gates.check("right words broken with capitals, %", capitals.broken_pct(), 0.05, false);
    gates.check("wrong words left with capitals, %", capitals.wrong_pct(), 4.5, false);
    gates.check("right words broken in quick text, %", quick.broken_pct(), 0.05, false);
    gates.check("right pairs taken for that in quick text, %", pct(quick.moved, quick.pairs), 0.05, false);
    gates.check("THe put right, %", pct(unshifted, shifted), 99.0, true);
    gates.check(&format!("IDs and the like changed {lost:?}"), lost.len() as f64, 0.0, false);
    gates.check("wrong words more through learning, points", learning.wrong_pct() - usual.wrong_pct(), 0.2, false);
    if must_pass && gates.missed > 0 {
        std::process::exit(1);
    }
}
