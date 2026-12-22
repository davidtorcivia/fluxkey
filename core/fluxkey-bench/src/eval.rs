//! Held-out evaluation: types text the engine has never seen, with simulated thumb noise.
//!
//! The legacy `bench` subcommand replays ten fixed sentences through an engine that is learning
//! them, so it measures memorisation. This one streams each corpus sentence ONCE and reports:
//!   - `top1` / `top3`: the word that ended up in the text (after merges and retroactive edits)
//!   - `broken`: words whose literal keys were already right but autocorrect changed anyway
//!   - `off` vs `on`: personal learning disabled vs enabled. `on` must never be worse than `off`.
//!   - `clean`: dead-centre taps, where every change is by definition a false correction
//!
//! Corpus format: one sentence per line, words of ASCII letters/apostrophes, space separated.
//! Lines containing anything else are skipped (and counted).
//!
//!   fluxkey-bench eval corpus.txt [--lexicon F] [--ngram F] [--gguf F] [--noise 1.0] [--seeds 3]
//!       [--misses N] [--min-top1 PCT] [--max-broken PCT] [--max-learning-loss PCT]

use std::time::Instant;

use fluxkey_core::spatial::default_qwerty_layout;
use fluxkey_core::types::{letter_idx, TapPoint};
use fluxkey_core::FluxKeyEngine;

use crate::Rng;

const TAP_MS: u64 = 65;
const WORD_GAP_MS: u64 = 120;

struct Opts {
    lexicon: String,
    ngram: String,
    gguf: Option<String>,
    noise: f32,
    seeds: u64,
    misses: usize,
    min_top1: Option<f64>,
    max_broken: Option<f64>,
    max_learning_loss: Option<f64>,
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
            "{label:<14} words={:<6} top1={:5.2}% top3={:5.2}% | typos fixed={:5.1}% ({}/{}) | broken={:4.2}% ({}) | in-vocab top1={:5.2}% (OOV {:.1}%) | commit p99={:.0}us",
            self.words,
            self.top1_pct(),
            pct(self.top3, self.words),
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

/// Type every sentence once. `noise` scales 0.28-key-width / 0.26-key-height Gaussian jitter plus a
/// constant grip offset; `noise == 0` means dead-centre taps.
pub fn run(
    engine: &mut FluxKeyEngine,
    sentences: &[String],
    noise: f32,
    seed: u64,
    misses: usize,
) -> Tally {
    let layout = default_qwerty_layout();
    let mut rng = Rng(seed.wrapping_mul(0x9E37_79B9_7F4A_7C15) ^ 0x5EED_F10C);
    let (off_x, off_y) = if noise > 0.0 { (0.018, 0.015) } else { (0.0, 0.0) };
    let mut tally = Tally::default();
    let mut clock = 10_000u64;
    let mut shown = 0usize;

    for sentence in sentences {
        engine.reset_sentence();
        let mut slots: Vec<Slot> = Vec::new();
        for word in sentence.split(' ') {
            for ch in alpha(word).chars() {
                let g = layout[letter_idx(ch).expect("ascii letter")];
                let x = (g.x + off_x + rng.normal() * g.w * 0.28 * noise).clamp(0.0, 1.0);
                let y = (g.y + off_y + rng.normal() * g.h * 0.26 * noise).clamp(0.0, 1.0);
                clock += TAP_MS;
                engine.push_tap(TapPoint::simple(x, y, clock));
            }
            let t0 = Instant::now();
            let act = engine.commit_word(false, false, clock);
            tally.commit_us.push(t0.elapsed().as_secs_f64() * 1e6);
            engine.prewarm_neural(false);
            clock += WORD_GAP_MS;

            if act.merged_prev_word {
                // Two typed words became one: both are wrong, whatever the merged text says.
                if let Some(prev) = slots.last_mut() {
                    prev.got = format!("<merged {}>", act.committed);
                    prev.in_top3 = false;
                }
            } else if let (Some(retro), Some(prev)) = (&act.retroactive, slots.last_mut()) {
                prev.got = retro.new_word.clone();
            }
            slots.push(Slot {
                want: word.to_string(),
                in_top3: !act.merged_prev_word
                    && act.candidates.iter().take(3).any(|c| same_word(word, &c.word)),
                got: if act.merged_prev_word {
                    format!("<merged {}>", act.committed)
                } else {
                    act.committed
                },
                raw: act.raw_literal,
            });
        }
        for s in slots {
            let hit = same_word(&s.want, &s.got);
            let raw_hit = same_word(&s.want, &s.raw);
            let known = engine.lexicon.lookup_alpha(&alpha(&s.want)).is_some();
            tally.words += 1;
            tally.top1 += hit as usize;
            tally.top3 += (hit || s.in_top3) as usize;
            tally.raw_right += raw_hit as usize;
            tally.broken += (raw_hit && !hit) as usize;
            tally.fixed += (!raw_hit && hit) as usize;
            tally.in_vocab += known as usize;
            tally.in_vocab_top1 += (known && hit) as usize;
            if !hit && shown < misses {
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
        misses: 0,
        min_top1: None,
        max_broken: None,
        max_learning_loss: None,
    };
    let mut corpus = None;
    let mut it = args.iter();
    while let Some(a) = it.next() {
        let mut val = || it.next().unwrap_or_else(|| panic!("{a} needs a value")).clone();
        match a.as_str() {
            "--lexicon" => o.lexicon = val(),
            "--ngram" => o.ngram = val(),
            "--gguf" => o.gguf = Some(val()),
            "--noise" => o.noise = val().parse().expect("--noise"),
            "--seeds" => o.seeds = val().parse().expect("--seeds"),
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
    let corpus = corpus.expect("usage: fluxkey-bench eval <corpus.txt> [options]");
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
    let (mut clean, mut off, mut on) = std::thread::scope(|s| {
        let clean = s.spawn(move || run(&mut engine(o, false), sentences, 0.0, 1, 0));
        let arm = |learning: bool| {
            (1..=o.seeds)
                .map(|seed| {
                    s.spawn(move || {
                        let show = if learning && seed == 1 { o.misses } else { 0 };
                        run(&mut engine(o, learning), sentences, o.noise, seed, show)
                    })
                })
                .collect::<Vec<_>>()
        };
        let (off, on) = (arm(false), arm(true));
        let sum = |hs: Vec<std::thread::ScopedJoinHandle<Tally>>| {
            let mut t = Tally::default();
            for h in hs {
                t.add(h.join().expect("eval thread"));
            }
            t
        };
        (clean.join().expect("clean"), sum(off), sum(on))
    });
    clean.print("clean taps");
    off.print("learning off");
    on.print("learning on");

    let mut failed = false;
    let mut gate = |name: &str, value: f64, ok: bool, limit: f64| {
        println!("{} {name}: {value:.2} (limit {limit:.2})", if ok { "PASS" } else { "FAIL" });
        failed |= !ok;
    };
    if let Some(m) = o.min_top1 {
        gate("top1 with learning on", on.top1_pct(), on.top1_pct() >= m, m);
    }
    if let Some(m) = o.max_broken {
        gate("false corrections on clean taps", clean.broken_pct(), clean.broken_pct() <= m, m);
    }
    if let Some(m) = o.max_learning_loss {
        let loss = off.top1_pct() - on.top1_pct();
        gate("accuracy lost by learning", loss, loss <= m, m);
    }
    if failed {
        std::process::exit(1);
    }
}
