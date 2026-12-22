//! Compares the engine with recorded reference results: SentencePiece for the tokenizer, llama.cpp
//! for logits and word probabilities, an exhaustive search for the best words. The model is a tiny
//! one trained on synthetic sentences to undo tap noise. The expected context windows come from a
//! separate script that implements FUTO Keyboard's rules with the differences listed at
//! `context_window`.
//!
//! The references use the weights expanded to f32. The engine is held to them closely on an
//! expanded copy of the file. On the Q8_0 file itself it also rounds activations to 8 bits, like
//! llama.cpp does, which moves logits by a few tenths.

use fluxkey_core::gguf_lm::{f16_to_f32, CharMix, GgufTransformerLm, Slot};
use fluxkey_core::tap_lm::{context_window, Capitals, ScoreOptions, TapDecoder, TapGeometry};
use fluxkey_core::types::{letter_idx, KeyGeom};

const MODEL: &[u8] = include_bytes!("data/tap_tiny_q8.bin");
const CASES: &str = include_str!("data/tap_tiny.txt");
const SHARES: &str = include_str!("data/tap_shares.txt");
const GO: &dyn Fn() -> bool = &|| false;

fn mix(shares: &str) -> CharMix {
    let mut m = CharMix::default();
    for (i, s) in shares.split(',').enumerate() {
        let (letter, weight) = s.split_once(':').unwrap();
        m.letters[i] = letter_idx(letter.chars().next().unwrap()).unwrap() as u8;
        m.weights[i] = weight.parse().unwrap();
    }
    m
}

fn numbers<T: std::str::FromStr>(s: &str) -> Vec<T> {
    s.split_whitespace().map(|n| n.parse().ok().unwrap()).collect()
}

fn unescape(s: &str) -> String {
    s.replace("\\n", "\n").replace("\\t", "\t").replace("\\\\", "\\")
}

/// The same GGUF with every Q8_0 tensor stored as f32.
fn expand_to_f32(file: &[u8]) -> Vec<u8> {
    struct Reader<'a>(&'a [u8], usize);
    impl Reader<'_> {
        fn num(&mut self, bytes: usize) -> usize {
            let mut le = [0u8; 8];
            le[..bytes].copy_from_slice(&self.0[self.1..self.1 + bytes]);
            self.1 += bytes;
            u64::from_le_bytes(le) as usize
        }
        fn skip_value(&mut self, kind: usize) {
            self.1 += match kind {
                0 | 1 | 7 => 1,
                2 | 3 => 2,
                4..=6 => 4,
                8 => self.num(8),
                9 => {
                    let (kind, len) = (self.num(4), self.num(8));
                    (0..len).for_each(|_| self.skip_value(kind));
                    0
                }
                _ => 8,
            };
        }
    }
    let mut r = Reader(file, 8);
    let (tensors, pairs) = (r.num(8), r.num(8));
    for _ in 0..pairs {
        r.1 += r.num(8);
        let kind = r.num(4);
        r.skip_value(kind);
    }
    let mut out = file[..r.1].to_vec();
    let mut infos = Vec::new();
    for _ in 0..tensors {
        let start = r.1;
        r.1 += r.num(8);
        let elements: usize = (0..r.num(4)).map(|_| r.num(8)).product();
        infos.push((&file[start..r.1], elements, r.num(4), r.num(8)));
    }
    let base = r.1.next_multiple_of(32);
    let mut data = Vec::new();
    for (head, elements, kind, offset) in infos {
        out.extend(head);
        out.extend(0u32.to_le_bytes());
        out.extend((data.len() as u64).to_le_bytes());
        let old = &file[base + offset..];
        match kind {
            0 => data.extend(&old[..elements * 4]),
            8 => {
                for block in old[..elements / 32 * 34].chunks_exact(34) {
                    let scale = f16_to_f32(u16::from_le_bytes([block[0], block[1]]));
                    data.extend(
                        block[2..].iter().flat_map(|&b| (f32::from(b as i8) * scale).to_le_bytes()),
                    );
                }
            }
            _ => panic!("tensor type {kind}"),
        }
        data.resize(data.len().next_multiple_of(32), 0);
    }
    out.resize(out.len().next_multiple_of(32), 0);
    out.extend(data);
    out
}

/// Allowed differences.
struct Tolerance {
    logit: f32,
    word: f32,
    best: f32,
}

fn check(file: Vec<u8>, tol: &Tolerance) {
    let mut d = TapDecoder::new(GgufTransformerLm::from_bytes(file).unwrap()).unwrap();
    let options = ScoreOptions {
        fold_initial_case: false,
        prune_margin: 1e9,
        max_steps: usize::MAX,
        ..Default::default()
    };
    let (xbu, xbc) = d.model().tap_tokens().map(|t| (t.xbu, t.xbc)).unwrap();
    let mut taps: Vec<CharMix> = Vec::new();
    let mut logits = vec![0.0; d.model().n_logits()];
    let mut place = String::new();
    let (mut n_logits, mut n_words, mut n_best) = (0, 0, 0);
    for line in CASES.lines().filter(|l| !l.starts_with('#')) {
        let f: Vec<&str> = line.split('\t').collect();
        match f[0] {
            "text" => {
                let ids: Vec<usize> = numbers(f[2]);
                assert_eq!(d.model().encode(&unescape(f[1]), false), ids, "{line}");
            }
            "case" => {
                place = line.to_string();
                d.clear_taps();
                // Start from an empty window: the reference does not depend on the case before.
                d.set_context("", GO).unwrap();
                d.set_context(&unescape(f[3]), GO).unwrap();
                assert_eq!(d.context(), unescape(f[4]), "{place}");
                d.set_capitals(match f[2] {
                    "first" => Capitals::First,
                    "all" => Capitals::All,
                    _ => Capitals::Any,
                });
            }
            "taps" => taps = f[1].split_whitespace().map(mix).collect(),
            "at" => {
                let mut slots: Vec<Slot> = numbers(f[2]).into_iter().map(Slot::Token).collect();
                if f[1] == "xbc" {
                    slots.push(Slot::Token(xbu));
                    slots.extend(taps.iter().map(|&m| Slot::Mix(m)));
                    slots.push(Slot::Token(xbc));
                }
                d.model_mut().sync_slots(&slots, true, GO).unwrap();
                assert!(d.model_mut().logits_into(&mut logits));
                let max = logits.iter().copied().fold(f32::MIN, f32::max);
                let sum = max + logits.iter().map(|l| (l - max).exp()).sum::<f32>().ln();
                let want: f32 = f[3].parse().unwrap();
                assert!((sum - want).abs() < tol.logit, "{place}: {sum} {want}");
                for t in f[4].split(' ') {
                    let (id, want) = t.split_once(':').unwrap();
                    let (got, want) =
                        (logits[id.parse::<usize>().unwrap()], want.parse::<f32>().unwrap());
                    assert!((got - want).abs() < tol.logit, "{place}: {got} {want}");
                    n_logits += 1;
                }
            }
            "all" => {
                for (got, want) in logits.iter().zip(numbers::<f32>(f[1])) {
                    assert!((got - want).abs() < tol.logit, "{place}: {got} {want}");
                    n_logits += 1;
                }
            }
            "word" => {
                let score = if taps.is_empty() {
                    d.score_next(&[f[1]], &options, GO)
                } else {
                    d.set_taps(&taps, GO).unwrap();
                    d.score_detailed(&[f[1]], &options, GO)
                };
                let got = score.unwrap()[0].logp;
                match f[2] {
                    "-" => assert_eq!(got, f32::NEG_INFINITY, "{place}: {}", f[1]),
                    want => {
                        let want: f32 = want.parse().unwrap();
                        assert!((got - want).abs() < tol.word, "{place}: {} {got} {want}", f[1]);
                    }
                }
                n_words += 1;
            }
            "best" => {
                let found = if taps.is_empty() {
                    d.predict_next(3, GO)
                } else {
                    d.propose(3, GO)
                }
                .unwrap();
                let best: Vec<(&str, f32)> = f[1..]
                    .iter()
                    .map(|b| b.rsplit_once(' ').map(|(w, p)| (w, p.parse().unwrap())).unwrap())
                    .collect();
                // Any word within the tolerance of the best one may come first.
                assert!(
                    best.iter()
                        .any(|b| b.0 == found[0].word && best[0].1 - b.1 <= tol.best),
                    "{place}: {found:?} {best:?}"
                );
                for (p, b) in found.iter().filter_map(|p| Some((p, best.iter().find(|b| b.0 == p.word)?))) {
                    assert!((p.logp - b.1).abs() < tol.word, "{place}: {p:?} {b:?}");
                    n_best += 1;
                }
            }
            "window" => {}
            other => panic!("unknown record {other}"),
        }
    }
    assert!(n_logits > 1000 && n_words > 200 && n_best > 100, "{n_logits} {n_words} {n_best}");
}

#[test]
fn context_windows_match_the_reference() {
    let mut n = 0;
    for line in CASES.lines().filter(|l| l.starts_with("window\t")) {
        let f: Vec<String> = line.split('\t').map(unescape).collect();
        assert_eq!(context_window(&f[2], &f[1]), f[3], "{line}");
        n += 1;
    }
    assert!(n > 50, "{n}");
}

#[test]
fn f32_results_match_the_reference() {
    let tol = Tolerance { logit: 0.05, word: 0.03, best: 0.005 };
    check(expand_to_f32(MODEL), &tol);
}

#[test]
fn q8_results_stay_near_the_reference() {
    let tol = Tolerance { logit: 0.6, word: 1.0, best: 0.2 };
    check(MODEL.to_vec(), &tol);
}

/// The model is only useful if it turns wrong keys into the word that was meant.
#[test]
fn noisy_taps_become_the_intended_word() {
    let mut d = TapDecoder::new(GgufTransformerLm::from_bytes(MODEL.to_vec()).unwrap()).unwrap();
    d.set_context("I'll see you on", GO).unwrap();
    // The keys hit are "n i m d s u", with the intended one second or third.
    let taps = ["n:0.6,m:0.4", "i:0.55,o:0.45", "m:0.6,n:0.4", "d:1", "s:0.7,a:0.3", "u:0.6,y:0.4"];
    d.set_taps(&taps.map(mix), GO).unwrap();
    let found = d.propose(3, GO).unwrap();
    assert_eq!(found[0].word, "Monday", "{found:?}");
}

#[test]
fn tap_shares_match_the_reference() {
    let mut layout: Vec<KeyGeom> = Vec::new();
    let (mut width, mut height, mut left) = (0.0f32, 0.0f32, 0.0f32);
    let mut geometry = None;
    let mut checked = 0;
    for line in SHARES.lines().filter(|l| !l.starts_with('#')) {
        let f: Vec<&str> = line.split(' ').collect();
        if f[0] == "layout" {
            let mut keys: Vec<(char, Vec<f32>)> = f[1..]
                .iter()
                .map(|k| k.split_once(':').unwrap())
                .map(|(c, r)| (c.chars().next().unwrap(), numbers(&r.replace(',', " "))))
                .collect();
            keys.sort_by_key(|k| k.0);
            let edge = |i: usize| keys.iter().map(move |k| k.1[i]);
            left = edge(0).fold(f32::MAX, f32::min);
            width = edge(2).fold(0.0, f32::max) - left;
            height = edge(3).fold(0.0, f32::max);
            layout = keys
                .iter()
                .map(|(ch, r)| KeyGeom {
                    ch: *ch,
                    x: ((r[0] + r[2]) / 2.0 - left) / width,
                    y: (r[1] + r[3]) / 2.0 / height,
                    w: (r[2] - r[0]) / width,
                    h: (r[3] - r[1]) / height,
                })
                .collect();
            let keys: &[KeyGeom; 26] = layout.as_slice().try_into().unwrap();
            geometry = Some(TapGeometry::new(keys, height / width, 0.0, 0.0));
            continue;
        }
        let (x, y): (f32, f32) = (f[1].parse().unwrap(), f[2].parse().unwrap());
        let (x, y) = ((x - left) / width, y / height);
        if !layout.iter().any(|k| (x - k.x).abs() < k.w / 2.0 && (y - k.y).abs() < k.h / 2.0) {
            // Off every key the reference falls back to a letter by another rule.
            continue;
        }
        let (got, want) = (geometry.as_ref().unwrap().mix(x, y), mix(f[3]));
        // By letter: the order in which equal shares are listed means nothing.
        let share = |m: &CharMix, letter: u8| -> f32 {
            (0..4).filter(|&i| m.letters[i] == letter).map(|i| m.weights[i]).sum()
        };
        for letter in 0..26 {
            let (g, w) = (share(&got, letter), share(&want, letter));
            assert!((g - w).abs() < 1e-4, "{line}: letter {letter}: {got:?}");
        }
        checked += 1;
    }
    assert!(checked > 30, "{checked}");
}
