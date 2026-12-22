//! Held-out evaluation of the neural tap decoder on its own, with the taps `eval` would simulate.
//!
//!   fluxkey-bench neural corpus.txt --gguf F [--noise 1.0] [--seeds 3] [--limit WORDS]
//!       [--threads N] [--mix keys|spatial] [--sharpness 1.25] [--aspect 0.45]
//!       [--gaps split|trailing] [--misses N] [--lexicon F] [--ngram F]
//!
//! Every word is decoded after the correct preceding words, so one mistake does not cause others
//! and the numbers below are comparable with each other (but not with `eval`, whose context is
//! what the engine committed):
//!   - `neural`: the network proposes words freely; no lexicon, no n-grams, no touch model
//!   - `classic`: the existing decoder without a network, on the same taps
//!   - `rescored`: the classic decoder's candidates ordered by the network alone
//!   - `fused`: classic score + weight * network log-probability, for several weights
//!   - `next word`: predicted before the first tap
//!
//! `--gaps` chooses where the gap between keys is when a tap is turned into letter shares: around
//! the visible key, or at the right and bottom of the cell as in FUTO Keyboard. The taps are the
//! same either way.
//!
//! Letters are compared ignoring case and apostrophes.

use std::sync::atomic::{AtomicUsize, Ordering};
use std::time::Instant;

use fluxkey_core::gguf_lm::{CharMix, GgufTransformerLm};
use fluxkey_core::spatial::{default_qwerty_layout, SpatialModel};
use fluxkey_core::tap_lm::{Halt, ScoreOptions, TapDecoder, TapGeometry, SHARPNESS};
use fluxkey_core::types::{letter_idx, TapPoint};
use fluxkey_core::FluxKeyEngine;

use crate::eval::load_corpus;
use crate::Rng;

const WEIGHTS: [f32; 7] = [0.1, 0.2, 0.35, 0.5, 0.75, 1.0, 1.5];

struct Opts {
    gguf: String,
    lexicon: String,
    ngram: String,
    noise: f32,
    seeds: u64,
    limit: usize,
    threads: usize,
    spatial: bool,
    sharpness: f32,
    aspect: f32,
    trailing_gaps: bool,
    misses: usize,
}

#[derive(Default, Clone, Copy)]
struct Hits {
    top1: usize,
    top3: usize,
}

impl Hits {
    fn add_ranked<'a>(&mut self, want: &str, ranked: impl IntoIterator<Item = &'a str>) {
        let at = ranked.into_iter().take(3).position(|w| same_word(want, w));
        self.top1 += (at == Some(0)) as usize;
        self.top3 += at.is_some() as usize;
    }
}

#[derive(Default, Clone)]
struct Tally {
    words: usize,
    literal: usize,
    neural: Hits,
    classic: Hits,
    rescored: Hits,
    fused: [Hits; WEIGHTS.len()],
    next: Hits,
    /// The right word is among the classic candidates, or among those and the top 3 proposals.
    listed: usize,
    listed_or_proposed: usize,
    /// Milliseconds and transformer steps: context, taps, propose, score, next word.
    ms: [f64; 5],
    steps: [u64; 5],
}

impl Tally {
    fn add(&mut self, o: &Tally) {
        let sum = |a: &mut Hits, b: Hits| {
            a.top1 += b.top1;
            a.top3 += b.top3;
        };
        self.words += o.words;
        self.literal += o.literal;
        sum(&mut self.neural, o.neural);
        sum(&mut self.classic, o.classic);
        sum(&mut self.rescored, o.rescored);
        sum(&mut self.next, o.next);
        self.fused
            .iter_mut()
            .zip(o.fused)
            .for_each(|(a, b)| sum(a, b));
        self.listed += o.listed;
        self.listed_or_proposed += o.listed_or_proposed;
        self.ms.iter_mut().zip(o.ms).for_each(|(a, b)| *a += b);
        self.steps
            .iter_mut()
            .zip(o.steps)
            .for_each(|(a, b)| *a += b);
    }
}

fn letters(s: &str) -> impl Iterator<Item = char> + '_ {
    s.chars()
        .filter(char::is_ascii_alphabetic)
        .map(|c| c.to_ascii_lowercase())
}

fn same_word(want: &str, got: &str) -> bool {
    !got.contains(' ') && letters(want).eq(letters(got))
}

/// Run `f` and book its time and transformer steps under `part`.
fn timed<R>(
    t: &mut Tally,
    part: usize,
    d: &mut TapDecoder,
    f: impl FnOnce(&mut TapDecoder) -> Result<R, Halt>,
) -> R {
    let (start, steps) = (Instant::now(), d.model().forward_count());
    let result = f(d).expect("tap decoder");
    t.ms[part] += start.elapsed().as_secs_f64() * 1e3;
    t.steps[part] += d.model().forward_count() - steps;
    result
}

fn run(
    d: &mut TapDecoder,
    engine: &mut FluxKeyEngine,
    geometry: &TapGeometry,
    sentence: &str,
    seed: u64,
    shown: &AtomicUsize,
    o: &Opts,
) -> Tally {
    let go = &|| false;
    let layout = default_qwerty_layout();
    let touch = SpatialModel::default();
    let mut rng = Rng(seed);
    let (off_x, off_y) = if o.noise > 0.0 {
        (0.018, 0.015)
    } else {
        (0.0, 0.0)
    };
    let mut t = Tally::default();
    let mut clock = 10_000;
    let words: Vec<&str> = sentence.split(' ').collect();
    engine.reset_sentence();
    for (i, want) in words.iter().enumerate() {
        t.words += 1;
        let context = words[..i].join(" ");
        d.clear_taps();
        timed(&mut t, 0, d, |d| d.set_context(&context, go));
        let next = timed(&mut t, 4, d, |d| d.predict_next(3, go));
        t.next
            .add_ranked(want, next.iter().map(|p| p.word.as_str()));

        let mut taps = Vec::new();
        let mut mixes = Vec::new();
        for ch in letters(want) {
            let g = layout[letter_idx(ch).expect("ascii letter")];
            let x = (g.x + off_x + rng.normal() * g.w * 0.28 * o.noise).clamp(0.0, 1.0);
            let y = (g.y + off_y + rng.normal() * g.h * 0.26 * o.noise).clamp(0.0, 1.0);
            clock += 65;
            let tap = TapPoint::simple(x, y, clock);
            taps.push(tap);
            let soft = o
                .spatial
                .then(|| CharMix::from_spatial(&touch, tap, o.sharpness))
                .flatten();
            mixes.push(soft.unwrap_or_else(|| geometry.mix(x, y)));
        }
        let literal: String = mixes
            .iter()
            .map(|m| (b'a' + m.letters[0]) as char)
            .collect();
        t.literal += same_word(want, &literal) as usize;
        for m in &mixes {
            timed(&mut t, 1, d, |d| d.push_tap(*m, go));
        }
        let found = timed(&mut t, 2, d, |d| d.propose(3, go));
        t.neural
            .add_ranked(want, found.iter().map(|p| p.word.as_str()));
        let top = found.first().map_or("", |p| p.word.as_str());
        if !same_word(want, top) && shown.fetch_add(1, Ordering::Relaxed) < o.misses {
            println!("  {want} -> {top}  (keys {literal})  after \"{context}\"");
        }

        let before: Vec<String> = words[..i].iter().map(|w| w.to_string()).collect();
        engine.set_context_words(&before);
        for tap in &taps {
            engine.push_tap(*tap);
        }
        let candidates = engine.commit_word(clock).candidates;
        clock += 120;
        let list: Vec<&str> = candidates.iter().map(|c| c.word.as_str()).collect();
        let options = ScoreOptions::default();
        let scores = timed(&mut t, 3, d, |d| d.score_detailed(&list, &options, go));

        let ranked = |key: &dyn Fn(usize) -> f32| {
            let mut order: Vec<usize> = (0..list.len()).collect();
            order.sort_by(|&a, &b| key(b).total_cmp(&key(a)));
            order.into_iter().map(|i| list[i]).collect::<Vec<_>>()
        };
        t.classic.add_ranked(want, ranked(&|i| candidates[i].score));
        t.rescored.add_ranked(want, ranked(&|i| scores[i].logp));
        for (hits, weight) in t.fused.iter_mut().zip(WEIGHTS) {
            // Words the network cannot spell must not be ruled out.
            let key = |i: usize| candidates[i].score + weight * scores[i].logp.max(-30.0);
            hits.add_ranked(want, ranked(&key));
        }
        let listed = list.iter().any(|w| same_word(want, w));
        let proposed = found.iter().any(|p| same_word(want, &p.word));
        t.listed += listed as usize;
        t.listed_or_proposed += (listed || proposed) as usize;
    }
    t
}

pub fn main(args: &[String]) {
    let assets = concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../android/app/src/main/assets"
    );
    let mut o = Opts {
        gguf: String::new(),
        lexicon: format!("{assets}/lexicon.flx"),
        ngram: format!("{assets}/ngram.fln"),
        noise: 1.0,
        seeds: 3,
        limit: usize::MAX,
        threads: std::thread::available_parallelism().map_or(1, |n| n.get()),
        spatial: false,
        sharpness: SHARPNESS,
        aspect: 0.45,
        trailing_gaps: false,
        misses: 0,
    };
    let mut corpus = None;
    let mut it = args.iter();
    while let Some(a) = it.next() {
        let mut val = || {
            it.next()
                .unwrap_or_else(|| panic!("{a} needs a value"))
                .clone()
        };
        match a.as_str() {
            "--gguf" => o.gguf = val(),
            "--lexicon" => o.lexicon = val(),
            "--ngram" => o.ngram = val(),
            "--noise" => o.noise = val().parse().expect("--noise"),
            "--seeds" => o.seeds = val().parse().expect("--seeds"),
            "--limit" => o.limit = val().parse().expect("--limit"),
            "--threads" => o.threads = val().parse::<usize>().expect("--threads").max(1),
            "--mix" => o.spatial = val() == "spatial",
            "--sharpness" => o.sharpness = val().parse().expect("--sharpness"),
            "--aspect" => o.aspect = val().parse().expect("--aspect"),
            "--gaps" => {
                o.trailing_gaps = match val().as_str() {
                    "split" => false,
                    "trailing" => true,
                    other => panic!("--gaps is split or trailing, not {other}"),
                }
            }
            "--misses" => o.misses = val().parse().expect("--misses"),
            _ if a.starts_with("--") => panic!("unknown option {a}"),
            _ => corpus = Some(a.clone()),
        }
    }
    let usage = "usage: fluxkey-bench neural <corpus.txt> --gguf <model.gguf> [options]";
    let corpus = corpus.expect(usage);
    assert!(!o.gguf.is_empty(), "{usage}");
    let (mut sentences, skipped) = load_corpus(&corpus);
    let mut words = 0;
    sentences.retain(|s| {
        let keep = words < o.limit;
        words += if keep { s.split(' ').count() } else { 0 };
        keep
    });
    println!(
        "{} sentences, {words} words ({skipped} lines skipped), noise x{}, {} seeds, {} threads",
        sentences.len(),
        o.noise,
        o.seeds,
        o.threads
    );

    let o = &o;
    let jobs: Vec<(u64, &String)> = (1..=o.seeds)
        .flat_map(|seed| sentences.iter().map(move |s| (seed, s)))
        .collect();
    let (next_job, shown) = (AtomicUsize::new(0), AtomicUsize::new(0));
    let started = Instant::now();
    let total = std::thread::scope(|s| {
        let workers: Vec<_> = (0..o.threads)
            .map(|_| {
                s.spawn(|| {
                    let lm = GgufTransformerLm::load_file(&o.gguf).expect("load gguf");
                    let mut d = TapDecoder::new(lm).expect("tap decoding");
                    let mut engine = FluxKeyEngine::new();
                    engine.load_lexicon_file(&o.lexicon).expect("load lexicon");
                    engine.load_ngram_file(&o.ngram).expect("load ngram");
                    engine.set_incognito(true);
                    let measured_on = if o.trailing_gaps {
                        TapGeometry::with_trailing_gaps
                    } else {
                        TapGeometry::new
                    };
                    let geometry = measured_on(&default_qwerty_layout(), o.aspect, 0.1, 0.15);
                    let mut t = Tally::default();
                    loop {
                        let i = next_job.fetch_add(1, Ordering::Relaxed);
                        let Some((seed, sentence)) = jobs.get(i) else {
                            return t;
                        };
                        // Noise depends on the job only, never on the number of threads.
                        let seed = (*seed << 32 | i as u64).wrapping_mul(0x9E37_79B9_7F4A_7C15);
                        t.add(&run(
                            &mut d,
                            &mut engine,
                            &geometry,
                            sentence,
                            seed | 1,
                            &shown,
                            o,
                        ));
                    }
                })
            })
            .collect();
        let mut total = Tally::default();
        for w in workers {
            total.add(&w.join().expect("neural thread"));
        }
        total
    });

    let n = total.words.max(1) as f64;
    let pct = |v: usize| 100.0 * v as f64 / n;
    let line = |label: &str, h: Hits| {
        println!(
            "{label:<14} top1={:5.2}%  top3={:5.2}%",
            pct(h.top1),
            pct(h.top3)
        );
    };
    println!("literal keys   top1={:5.2}%", pct(total.literal));
    line("neural", total.neural);
    line("classic", total.classic);
    line("rescored", total.rescored);
    for (h, w) in total.fused.into_iter().zip(WEIGHTS) {
        line(&format!("fused x{w}"), h);
    }
    line("next word", total.next);
    println!(
        "right word listed by classic {:.2}%, by classic or neural {:.2}%",
        pct(total.listed),
        pct(total.listed_or_proposed)
    );
    print!("per word:");
    for (i, part) in ["context", "taps", "propose", "score", "next word"]
        .iter()
        .enumerate()
    {
        print!(
            "  {part} {:.2} ms / {:.1} steps",
            total.ms[i] / n,
            total.steps[i] as f64 / n
        );
    }
    let (ms, steps): (f64, u64) = (total.ms.iter().sum(), total.steps.iter().sum());
    println!(
        "\n{:.2} ms per word, {:.3} ms per step, {:.0} s elapsed",
        ms / n,
        ms / steps.max(1) as f64,
        started.elapsed().as_secs_f64()
    );
}
