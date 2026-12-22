//! Tap decoding on small random-weight models: these check the arithmetic, the KV bookkeeping and
//! the protocol rules, not whether the output is sensible English.

mod common;

use common::{build, pieces, Rng, Spec};
use fluxkey_core::gguf_lm::{CharMix, GgufTransformerLm, Slot};
use fluxkey_core::spatial::{default_qwerty_layout, SpatialModel};
use fluxkey_core::tap_lm::{context_window, Capitals, Halt, ScoreOptions, TapDecoder, TapGeometry, WordScore};
use fluxkey_core::types::{letter_idx, LetterCase, TapPoint};
use fluxkey_core::FluxKeyEngine;
use std::cell::Cell;

const GO: &dyn Fn() -> bool = &|| false;

fn model(spec: &Spec) -> GgufTransformerLm {
    GgufTransformerLm::from_bytes(build(spec).1).unwrap()
}

fn decoder(seed: u64) -> TapDecoder {
    TapDecoder::new(model(&Spec {
        seed,
        ..Spec::default()
    }))
    .unwrap()
}

fn random_mix(rng: &mut Rng) -> CharMix {
    let mut shares = [0.0; 26];
    for _ in 0..1 + rng.below(4) {
        shares[rng.below(26)] = 0.1 + rng.unit();
    }
    CharMix::from_shares(&shares).unwrap()
}

fn type_word(d: &mut TapDecoder, word: &str) {
    for c in word.chars() {
        d.push_tap(CharMix::letter(c).unwrap(), GO).unwrap();
    }
}

const WORDS: [&str; 10] = [
    "the", "hello", "keyboard", "typing", "thing", "in", "don't", "computer", "US", "I",
];

fn exact() -> ScoreOptions {
    ScoreOptions {
        fold_initial_case: false,
        prune_margin: 1e9,
        max_steps: usize::MAX,
        ..Default::default()
    }
}

#[test]
fn capability_follows_the_features() {
    assert!(model(&Spec::default()).supports_tap_decoding());
    for (features, extra) in [
        ("", vec![]),
        ("base_v1 inverted_space", vec![]),
        ("inverted_space xbu_char_autocorrect_v1", vec![]),
        (common::FEATURES, vec![("llama.rope.scaling.type", "yarn")]),
        ("inverted_space xbu_char_autocorrect_v1 char_embed_mixing_v1 experiment_linear_208_209_210", vec![]),
    ] {
        let lm = model(&Spec { features, extra, ..Spec::default() });
        assert!(lm.tap_tokens().is_err(), "{features}");
        assert!(TapDecoder::new(lm).is_err());
    }
}

#[test]
fn tokenizer_problems_disable_tap_decoding() {
    let good = build(&Spec::default()).1;
    let find = |from: usize, what: &[u8]| {
        let at = good[from..].windows(what.len()).position(|w| w == what);
        from + at.unwrap()
    };
    let key = b"keyboardlm.ext_tokenizer_data";
    let kind = find(0, key) + key.len() + 4;
    let blob = kind + 12;
    let piece = find(blob, b"<XC0>");
    let damage: [(usize, &[u8], &str); 5] = [
        (kind, &[7], "ext_tokenizer_data"),
        (piece, b"<XEC>", "duplicate"),
        (piece, &[0xFF], "utf8"),
        (blob, &[0x0B], "wire type"),
        (
            find(0, b"sentencepiece"),
            b"sentencepeace",
            "no SentencePiece",
        ),
    ];
    for (at, bytes, reason) in damage {
        let mut file = good.clone();
        file[at..at + bytes.len()].copy_from_slice(bytes);
        let lm = GgufTransformerLm::from_bytes(file).unwrap();
        assert!(!lm.supports_tap_decoding());
        let error = lm.tap_tokens().unwrap_err();
        assert!(error.contains(reason), "{error}");
        assert_eq!(lm.encode("the hello", false), []);
        assert!(TapDecoder::new(lm).is_err());
    }
}

/// One pass gives what two separate first rounds would, whatever was there before. The other rounds also go
/// together.
#[test]
fn prepare_runs_both_kinds_of_scores_together() {
    let first = ScoreOptions { max_rounds: 1, ..Default::default() };
    let (mut d, mut rng) = (decoder(5), Rng(9));
    for round in 0..40 {
        let context = ["", "hello in", "hello", "I don't"][round % 4];
        d.record_context(context);
        let mixes: Vec<CharMix> = (0..1 + rng.below(6)).map(|_| random_mix(&mut rng)).collect();
        d.record_taps(&mixes);
        let words = &WORDS[rng.below(3)..5 + rng.below(6)];
        let next = &words[..1 + rng.below(words.len())];
        let (passes, steps) = (d.model().pass_count(), d.model().forward_count());
        d.prepare(next, words, &first, GO).unwrap();
        let steps = d.model().forward_count() - steps;
        assert_eq!(d.model().pass_count() - passes, steps.div_ceil(32));
        let passes = d.model().forward_count();
        let got_next = d.score_next(next, &first, GO).unwrap();
        let got_taps = d.score_detailed(words, &first, GO).unwrap();
        assert_eq!(d.model().forward_count(), passes, "nothing was left to do");

        let mut fresh = decoder(5);
        fresh.record_context(context);
        fresh.record_taps(&mixes);
        let all = ScoreOptions::default();
        let close = |a: Vec<_>, b: Vec<_>| {
            a.iter().zip(&b).all(|(a, b): (&WordScore, &WordScore)| (a.logp - b.logp).abs() < 1e-3 || a.logp == b.logp)
        };
        assert_eq!((got_next.len(), got_taps.len()), (next.len(), words.len()));
        let passes = d.model().pass_count();
        d.prepare(next, words, &all, GO).unwrap();
        let together = d.model().pass_count() - passes;
        let (steps, mut single) = (d.model().forward_count(), 0);
        for (next, words) in [(next, &[][..]), (&[][..], words)] {
            let mut alone = decoder(5);
            alone.record_context(context);
            alone.record_taps(&mixes);
            alone.prepare(next, words, &first, GO).unwrap();
            let passes = alone.model().pass_count();
            alone.prepare(next, words, &all, GO).unwrap();
            single = single.max(alone.model().pass_count() - passes);
        }
        assert!(together <= single + 1, "{together} {single}");
        assert!(close(d.score_next(next, &all, GO).unwrap(), fresh.score_next(next, &all, GO).unwrap()));
        assert!(close(d.score_detailed(words, &all, GO).unwrap(), fresh.score_detailed(words, &all, GO).unwrap()));
        assert_eq!(d.model().forward_count(), steps, "nothing was left to do");
    }
}

#[test]
fn a_certain_letter_is_its_token() {
    let mut lm = model(&Spec::default());
    let chars = lm.tap_tokens().unwrap().chars;
    let (mut a, mut b) = (vec![0.0; lm.n_logits()], vec![0.0; lm.n_logits()]);
    let mix = Slot::Mix(CharMix::letter('q').unwrap());
    lm.sync_slots(&[Slot::Token(1), mix], true, GO).unwrap();
    assert!(lm.logits_into(&mut a));
    lm.sync_slots(&[Slot::Token(1), Slot::Token(chars[16])], true, GO)
        .unwrap();
    assert!(lm.logits_into(&mut b));
    assert_eq!(a, b);
}

/// Any sequence of edits must leave exactly the state a new decoder would have.
#[test]
fn edits_equal_a_fresh_computation() {
    let mut rng = Rng(42);
    let contexts = [
        "",
        "the",
        "hello the thing",
        "I don't",
        "hello the",
        "in the computer, typing",
    ];
    let mut d = decoder(3);
    for step in 0..120 {
        match rng.below(8) {
            0 => d
                .set_context(contexts[rng.below(contexts.len())], GO)
                .unwrap(),
            1 | 2 => drop(d.pop_tap()),
            3 if !d.taps().is_empty() => {
                let i = rng.below(d.taps().len());
                d.replace_tap(i, random_mix(&mut rng), GO).unwrap()
            }
            4 => drop(d.propose(2, GO)),
            5 => drop(d.predict_next(2, GO)),
            // Other users of the same model may run in between.
            6 => d.model_mut().sync_slots(&[Slot::Token(1), Slot::Token(7)], true, GO).unwrap(),
            _ => d.push_tap(random_mix(&mut rng), GO).unwrap(),
        }
        if step % 5 != 0 || d.taps().is_empty() {
            continue;
        }
        let mut fresh = decoder(3);
        fresh.set_context(d.context(), GO).unwrap();
        fresh.set_taps(d.taps(), GO).unwrap();
        assert_eq!(
            d.score(&WORDS, GO).unwrap(),
            fresh.score(&WORDS, GO).unwrap()
        );
        assert_eq!(d.propose(3, GO), fresh.propose(3, GO));
        assert_eq!(d.predict_next(3, GO), fresh.predict_next(3, GO));
    }
}

/// `score` against the definition: run the word's tokens one by one and add up log-softmaxes.
#[test]
fn score_equals_step_by_step_sums() {
    let mut d = decoder(5);
    d.set_context("hello the", GO).unwrap();
    type_word(&mut d, "thinh");
    let scores = d.score_detailed(&WORDS, &exact(), GO).unwrap();

    let mut lm = model(&Spec {
        seed: 5,
        ..Spec::default()
    });
    let tok = *lm.tap_tokens().unwrap();
    let mut prefix: Vec<Slot> = lm
        .encode("hello the", true)
        .into_iter()
        .map(Slot::Token)
        .collect();
    prefix.push(Slot::Token(tok.xbu));
    prefix.extend(
        "thinh"
            .chars()
            .map(|c| Slot::Mix(CharMix::letter(c).unwrap())),
    );
    prefix.push(Slot::Token(tok.xbc));
    let symbols: Vec<usize> = pieces()
        .iter()
        .enumerate()
        .filter(|(i, p)| *i != tok.xec && p.0.contains(['<', '.', ',', '?', '!', '>']))
        .map(|(i, _)| i)
        .collect();
    let mut logits = vec![0.0f32; lm.n_logits()];
    let mut multi = 0;
    for (word, got) in WORDS.iter().zip(&scores) {
        let mut slots = prefix.clone();
        let mut sum = 0.0f64;
        let ids = lm.encode(word, false);
        multi += (ids.len() > 1) as usize;
        for id in ids {
            lm.sync_slots(&slots, true, GO).unwrap();
            assert!(lm.logits_into(&mut logits));
            let z: f64 = logits.iter().map(|&l| f64::from(l).exp()).sum();
            let p = |i: usize| f64::from(logits[i]).exp() / z;
            let folded = if id == tok.space {
                symbols.iter().map(|&i| p(i)).sum()
            } else {
                0.0
            };
            sum += (p(id) + folded).ln();
            slots.push(Slot::Token(id));
        }
        assert!(
            got.exact && (f64::from(got.logp) - sum).abs() < 1e-4,
            "{word}: {got:?} {sum}"
        );
    }
    assert!(multi >= 5);
}

#[test]
fn case_variants_and_word_end_are_added() {
    let mut d = decoder(6);
    type_word(&mut d, "hello");
    let one = |d: &mut TapDecoder, w: &str, o: &ScoreOptions| {
        d.score_detailed(&[w], o, GO).unwrap()[0].logp
    };
    let (lower, upper) = (
        one(&mut d, "hello", &exact()),
        one(&mut d, "Hello", &exact()),
    );
    let folded = one(
        &mut d,
        "hello",
        &ScoreOptions {
            fold_initial_case: true,
            ..exact()
        },
    );
    assert!((folded - (lower.exp() + upper.exp()).ln()).abs() < 1e-5);
    // "US" has a capital after the first letter and is not "us".
    let us = ScoreOptions {
        fold_initial_case: true,
        ..exact()
    };
    assert_eq!(one(&mut d, "US", &us), one(&mut d, "US", &exact()));
    // The end marker can only lower a word's probability.
    let ended = one(
        &mut d,
        "hello",
        &ScoreOptions {
            require_end: true,
            ..exact()
        },
    );
    assert!(ended.is_finite() && ended < lower);
}

#[test]
fn unfinished_scores_are_upper_bounds() {
    let (mut by_margin, mut by_steps) = (0, 0);
    for seed in 1..10 {
        let mut d = decoder(seed);
        type_word(&mut d, "typing");
        for fold_initial_case in [false, true] {
            let all = ScoreOptions {
                fold_initial_case,
                ..exact()
            };
            let full = d.score_detailed(&WORDS, &all, GO).unwrap();
            for (max_steps, prune_margin) in [0, 1, 2, 4, 8, usize::MAX]
                .map(|n| [(n, 1.0), (n, 3.0), (n, 1e9)])
                .concat()
            {
                let opts = ScoreOptions {
                    max_steps,
                    prune_margin,
                    ..all
                };
                let before = d.model().forward_count();
                let cut = d.score_detailed(&WORDS, &opts, GO).unwrap();
                let steps = d.model().forward_count() - before;
                assert!(steps <= max_steps as u64);
                let best = full.iter().map(|s| s.logp).fold(f32::MIN, f32::max);
                for ((c, f), word) in cut.iter().zip(&full).zip(WORDS) {
                    let place = format!("{word}, {opts:?}: {c:?} {f:?}");
                    if c.exact {
                        assert!((c.logp - f.logp).abs() < 2e-3, "{place}");
                        continue;
                    }
                    assert!(c.logp >= f.logp - 1e-4, "{place}");
                    if max_steps == usize::MAX {
                        // Both case variants can be cut off right at the margin.
                        let missing = c.logp.exp() - f.logp.exp();
                        assert!(missing <= 2.0 * (best - prune_margin).exp(), "{place}");
                        by_margin += 1;
                    } else {
                        by_steps += 1;
                    }
                }
            }
        }
    }
    assert!(by_margin > 20 && by_steps > 100, "{by_margin} {by_steps}");
}

/// Words are spelled with the tokens left in the KV cache; one that needs more is cut short.
#[test]
fn words_too_long_for_the_cache_do_not_spoil_the_call() {
    let mut d = decoder(13);
    d.set_context(&"zq".repeat(72), GO).unwrap();
    for _ in 0..40 {
        d.push_tap(CharMix::letter('q').unwrap(), GO).unwrap();
    }
    let long = "zq".repeat(100);
    let s = d
        .score_detailed(&["the", &long, "thing"], &exact(), GO)
        .unwrap();
    assert!(s[0].exact && s[2].exact && !s[1].exact, "{s:?}");
    assert!(s[1].logp.is_finite() && s[1].logp < s[0].logp, "{s:?}");
    let alone = d.score(&["the", "thing"], GO).unwrap();
    assert_eq!(alone, d.score(&["the", "thing", &long], GO).unwrap()[..2]);
}

#[test]
fn failures_are_not_interruptions() {
    let mut d = decoder(14);
    assert!(matches!(d.propose(3, GO), Err(Halt::Failed(_))));
    let q = CharMix::letter('q').unwrap();
    assert!(matches!(d.replace_tap(0, q, GO), Err(Halt::Failed(_))));
    assert_eq!(d.push_tap(q, &|| true), Err(Halt::Stopped));
    assert_eq!(d.propose(3, &|| true), Err(Halt::Stopped));
    assert!(d.propose(3, GO).is_ok());
    let mut broken = q;
    broken.letters[0] = 99;
    assert!(matches!(d.push_tap(broken, GO), Err(Halt::Failed(_))));
    d.pop_tap();
    assert!(d.propose(3, GO).is_ok());
}

/// The next word after an empty context is predicted from the encoding of a single space, which
/// is a token only if the tokenizer keeps spaces. The tap prompt has no such token.
#[test]
fn empty_context_of_next_word_prediction() {
    for raw_spaces in [false, true] {
        let spec = Spec {
            seed: 15,
            raw_spaces,
            ..Spec::default()
        };
        let mut lm = model(&spec);
        let space = lm.tap_tokens().unwrap().space;
        let blank = if raw_spaces { vec![space] } else { vec![] };
        assert_eq!(lm.encode(" ", false), blank);
        assert_eq!(lm.encode("the hello", false).len(), 2);
        let mut slots = vec![Slot::Token(1)];
        slots.extend(blank.into_iter().map(Slot::Token));
        lm.sync_slots(&slots, true, GO).unwrap();
        let mut logits = vec![0.0; lm.n_logits()];
        assert!(lm.logits_into(&mut logits));
        let z: f32 = logits.iter().map(|l| l.exp()).sum();
        let the = lm.encode("the", false)[0];
        let want = (logits[the].exp() / z).ln();

        let mut d = TapDecoder::new(model(&spec)).unwrap();
        for _ in 0..2 {
            let got = d.score_next(&["the"], &exact(), GO).unwrap()[0].logp;
            assert!((got - want).abs() < 1e-4, "{raw_spaces}: {got} {want}");
            // Neither taps nor a real context keep the extra token.
            let before = d.model().forward_count();
            d.set_taps(&[CharMix::letter('t').unwrap()], GO).unwrap();
            // `<XBU>` was done together with the prediction.
            assert_eq!(d.model().forward_count() - before, 1);
            d.clear_taps();
            d.set_context("the", GO).unwrap();
            let next = d.score_next(&["the"], &exact(), GO).unwrap()[0].logp;
            assert_ne!(next, got);
            d.set_context("", GO).unwrap();
        }
    }
}

#[test]
fn proposals_carry_their_score() {
    let mut checked = 0;
    for seed in 1..12 {
        let mut d = decoder(seed);
        d.set_context("the computer", GO).unwrap();
        type_word(&mut d, "keyboar");
        for next in [false, true] {
            let found = if next {
                d.predict_next(5, GO)
            } else {
                d.propose(5, GO)
            }
            .unwrap();
            assert!(!found.is_empty() && found.windows(2).all(|w| w[0].logp >= w[1].logp));
            for p in found.iter().filter(|p| p.canonical) {
                let words = [p.word.as_str()];
                let s = if next {
                    d.score_next(&words, &exact(), GO)
                } else {
                    d.score_detailed(&words, &exact(), GO)
                };
                assert_eq!(s.unwrap()[0].logp, p.logp, "{p:?}");
                checked += 1;
            }
        }
    }
    assert!(checked > 20, "{checked}");
}

/// Likelier unfinished pieces must not push out words that are a single token.
#[test]
fn proposals_miss_no_single_token_word() {
    let whole: Vec<String> = pieces()
        .into_iter()
        .filter(|p| p.0.chars().count() > 1 && p.0.ends_with('\u{2581}'))
        .map(|p| p.0.trim_end_matches('\u{2581}').to_string())
        .collect();
    let words: Vec<&str> = whole.iter().map(String::as_str).collect();
    for seed in 1..40 {
        let mut d = decoder(seed);
        type_word(&mut d, "in");
        let found = d.propose(5, GO).unwrap();
        for (w, s) in words
            .iter()
            .zip(d.score_detailed(&words, &exact(), GO).unwrap())
        {
            if s.logp > found[4].logp {
                assert!(
                    found.iter().any(|p| p.word == *w),
                    "seed {seed}: {w} {s:?} {found:?}"
                );
            }
        }
    }
}

#[test]
fn protocol_rules_hold() {
    for seed in 1..6 {
        let mut d = decoder(seed);
        type_word(&mut d, "us");
        for caps in [Capitals::Any, Capitals::First, Capitals::All] {
            d.set_capitals(caps);
            for p in d.propose(8, GO).unwrap() {
                let first = p.word.chars().next().unwrap();
                assert!(
                    !p.word.contains(['.', ',', '?', '<', '>']) && !['\'', '-'].contains(&first),
                    "{p:?}"
                );
                assert!(
                    caps != Capitals::First || !first.is_ascii_lowercase(),
                    "{p:?}"
                );
                assert!(
                    caps != Capitals::All || !p.word.contains(|c: char| c.is_ascii_lowercase()),
                    "{p:?}"
                );
            }
        }
        d.set_capitals(Capitals::Any);
        let s = d.score(&["what?", "'t", "the"], GO).unwrap();
        assert!(s[0] == f32::NEG_INFINITY && s[1] == f32::NEG_INFINITY && s[2].is_finite());
        for p in d.complete("Th", 4, GO).unwrap() {
            assert!(p.word.to_ascii_lowercase().starts_with("th"), "{p:?}");
        }
    }
}

#[test]
fn steps_are_spent_once() {
    let mut d = decoder(8);
    let steps = |d: &TapDecoder| d.model().forward_count();
    d.set_context("hello the", GO).unwrap();
    let start = steps(&d);
    d.warm_up(GO).unwrap();
    assert_eq!(steps(&d) - start, 0); // `set_context` ran <XBU>
    type_word(&mut d, "key");
    assert_eq!(steps(&d) - start, 3);
    d.finish(GO).unwrap();
    d.finish(GO).unwrap();
    assert_eq!(steps(&d) - start, 4);
    // Whole-word tokens need no further steps.
    d.score_detailed(&["the", "hello", "in", "you"], &exact(), GO)
        .unwrap();
    assert_eq!(steps(&d) - start, 4);
    // Scoring and searching leave the taps in place: one step for the next tap, none to delete it.
    d.propose(3, GO).unwrap();
    let before = steps(&d);
    d.push_tap(CharMix::letter('b').unwrap(), GO).unwrap();
    d.pop_tap();
    d.warm_up(GO).unwrap();
    assert_eq!(steps(&d) - before, 1);
    // The next word only adds its own tokens to the context.
    d.clear_taps();
    let (before, passes) = (steps(&d), d.model().pass_count());
    d.set_context("hello the key", GO).unwrap();
    let added = d.model().encode("key", false).len() as u64;
    assert_eq!(steps(&d) - before, added + 1);
    assert_eq!(d.model().pass_count() - passes, 1);
}

#[test]
fn stop_loses_nothing() {
    let mut d = decoder(9);
    let mut reference = decoder(9);
    reference.set_context("hello", GO).unwrap();
    type_word(&mut reference, "typimg");
    let want = (
        reference.score(&WORDS, GO).unwrap(),
        reference.propose(3, GO).unwrap(),
    );
    let budget = |n: usize| {
        let left = Cell::new(n);
        move || left.replace(left.get().saturating_sub(1)) == 0
    };
    assert_eq!(d.set_context("hello", &budget(0)), Err(Halt::Stopped));
    for c in "typimg".chars() {
        // Recorded although no step ran.
        let tap = CharMix::letter(c).unwrap();
        assert_eq!(d.push_tap(tap, &|| true), Err(Halt::Stopped));
    }
    let mut refusals = 0;
    let scores = loop {
        match d.score(&WORDS, &budget(4)) {
            Ok(s) => break s,
            Err(h) => {
                assert_eq!(h, Halt::Stopped);
                refusals += 1;
            }
        }
        if refusals > 20 {
            break d.score(&WORDS, GO).unwrap();
        }
    };
    assert!(refusals > 0);
    assert_eq!(d.propose(3, &budget(1)), Err(Halt::Stopped));
    assert_eq!((scores, d.propose(3, GO).unwrap()), want);
}

#[test]
fn long_input_stays_within_the_cache() {
    let mut d = decoder(10);
    let noise: String = "xqz ".repeat(400);
    for text in [noise.as_str(), &"zq".repeat(70)] {
        d.set_context(text, GO).unwrap();
        for i in 0..60 {
            d.push_tap(CharMix::letter((b'a' + i % 26) as char).unwrap(), GO)
                .unwrap();
        }
        assert!(!d.propose(3, GO).unwrap().is_empty());
        d.clear_taps();
    }
}

#[test]
fn damaged_files_are_errors() {
    let (start, good) = build(&Spec::default());
    for cut in (0..start).step_by(3).chain([start, good.len() - 1]) {
        assert!(
            GgufTransformerLm::from_bytes(good[..cut].to_vec()).is_err(),
            "cut at {cut}"
        );
    }
    let mut rng = Rng(11);
    let mut loaded = 0;
    for _ in 0..4000 {
        let mut bad = good.clone();
        for _ in 0..1 + rng.below(3) {
            // Mostly the metadata; all-ones bytes make huge lengths.
            let at = rng.below(start);
            bad[at] = if rng.below(3) == 0 {
                0xFF
            } else {
                rng.next() as u8
            };
        }
        let Ok(mut lm) = GgufTransformerLm::from_bytes(bad) else {
            continue;
        };
        loaded += 1;
        let slots: Vec<Slot> = lm.encode("the key hello in the", true).into_iter().map(Slot::Token).collect();
        let _ = lm.sync_slots(&slots, true, GO);
        if let Ok(mut d) = TapDecoder::new(lm) {
            let _ = d.set_context("hello the", GO);
            let _ = d.push_tap(CharMix::letter('t').unwrap(), GO);
            let _ = d.propose(2, GO);
        }
    }
    assert!(loaded > 100, "{loaded}");
}

#[test]
fn tap_shares_match_numerical_integration() {
    let layout = default_qwerty_layout();
    let (aspect, gap_x, gap_y) = (0.45f32, 0.1f32, 0.15f32);
    let geometry = TapGeometry::new(&layout, aspect, gap_x, gap_y);
    let mut rng = Rng(12);
    let mut blended = 0;
    for _ in 0..200 {
        let (x, y) = (rng.unit(), rng.unit());
        // Count grid points of the disc on each key, in units of key widths.
        let mut shares = [0.0f32; 26];
        let (n, r) = (400, 0.292f32);
        let mut total = 0.0;
        for i in 0..n {
            for j in 0..n {
                let (u, v) = (
                    (2 * i + 1 - n) as f32 / n as f32,
                    (2 * j + 1 - n) as f32 / n as f32,
                );
                if u * u + v * v > 1.0 {
                    continue;
                }
                total += 1.0;
                let (px, py) = (x + u * r * 0.1, y + v * r * 0.1 / aspect);
                for k in &layout {
                    if (px - k.x).abs() < k.w * (1.0 - gap_x) / 2.0
                        && (py - k.y).abs() < k.h * (1.0 - gap_y) / 2.0
                    {
                        shares[letter_idx(k.ch).unwrap()] += 1.0;
                    }
                }
            }
        }
        let shares = shares.map(|s| s / total);
        // Shares right at the 5% threshold may fall on either side.
        if shares.iter().any(|s| (s - 0.05).abs() < 0.003) {
            continue;
        }
        let Some(want) = CharMix::from_shares(&shares) else {
            continue;
        };
        let got = geometry.mix(x, y);
        let weight = |m: &CharMix, l: u8| {
            m.letters
                .iter()
                .zip(m.weights)
                .filter(|e| *e.0 == l && e.1 > 0.0)
                .map(|e| e.1)
                .sum::<f32>()
        };
        for l in 0..26 {
            assert!(
                (weight(&got, l) - weight(&want, l)).abs() < 0.01,
                "{x} {y}: {got:?} {want:?}"
            );
        }
        blended += (want.weights[1] > 0.0) as usize;
    }
    assert!(blended > 40, "{blended}");

    for k in &layout {
        assert_eq!(geometry.mix(k.x, k.y), CharMix::letter(k.ch).unwrap());
    }
    // Far outside every key: the nearest letter.
    assert_eq!(geometry.mix(0.0, 1.0), CharMix::letter('z').unwrap());
}

/// The two gap conventions are the same rectangles, moved by half a gap.
#[test]
fn trailing_gaps_shift_the_keys() {
    let layout = default_qwerty_layout();
    let (aspect, gap_x, gap_y) = (0.45, 0.1, 0.15);
    let split = TapGeometry::new(&layout, aspect, gap_x, gap_y);
    let trailing = TapGeometry::with_trailing_gaps(&layout, aspect, gap_x, gap_y);
    let half = (gap_x * layout[0].w / 2.0, gap_y * layout[0].h / 2.0);
    let mut rng = Rng(16);
    let mut moved = 0;
    for _ in 0..500 {
        let (x, y) = (rng.unit(), rng.unit());
        let (a, b) = (split.mix(x + half.0, y + half.1), trailing.mix(x, y));
        assert_eq!(a.letters[0], b.letters[0], "{x} {y}");
        assert!((a.weights[0] - b.weights[0]).abs() < 1e-3, "{a:?} {b:?}");
        moved += (split.mix(x, y) != b) as usize;
    }
    assert!(moved > 100, "{moved}");
    // On the border between G and H a trailing gap is all on the side of G, so H gets more.
    let g = layout[letter_idx('g').unwrap()];
    let border = trailing.mix(g.x + g.w / 2.0, g.y);
    assert_eq!(usize::from(border.letters[0]), letter_idx('h').unwrap());
    assert!(border.weights[0] > 0.6, "{border:?}");
}

#[test]
fn spatial_model_mix() {
    let model = SpatialModel::default();
    let key = model.layout[letter_idx('g').unwrap()];
    // Shares of F and G for a tap some key widths left of the centre of G.
    let shares = |left: f32, sharpness: f32| {
        let tap = TapPoint::simple(key.x - left * key.w, key.y, 0);
        let mix = CharMix::from_spatial(&model, tap, sharpness).unwrap();
        assert!((mix.weights.iter().sum::<f32>() - 1.0).abs() < 1e-6);
        ['f', 'g'].map(|c| {
            let of = mix.letters.iter().zip(mix.weights);
            let hits = of.filter(|e| usize::from(*e.0) == letter_idx(c).unwrap());
            hits.map(|e| e.1).sum::<f32>()
        })
    };
    assert!(shares(0.0, 1.25)[1] > 0.95);
    let (soft, sharp) = (shares(0.3, 0.5), shares(0.3, 2.0));
    assert!(soft[0] > 0.1 && soft[1] > soft[0], "{soft:?}");
    assert!(sharp[1] > soft[1] + 0.1 && sharp[0] < soft[0], "{sharp:?}");
    let [f, g] = shares(0.5, 1.25);
    assert!((f - g).abs() < 0.05 && f + g > 0.8, "{f} {g}");
}

#[test]
fn context_window_rules() {
    assert_eq!(
        context_window("first line\n  second line ", ""),
        "second line"
    );
    assert_eq!(context_window("One. Two three", ""), "One. Two three");
    let long =
        "This sentence is finished. And this one goes on for quite a while, as it does, until now";
    assert_eq!(
        context_window(long, ""),
        "And this one goes on for quite a while, as it does, until now"
    );
    let clauses = "we started with one clause that is rather long, then a second one that is long too, and a third";
    assert_eq!(
        context_window(clauses, ""),
        "then a second one that is long too, and a third"
    );
    let run_on = "a b c d e f g h i j k l m n o p q r s";
    assert_eq!(context_window(run_on, ""), "o p q r s");
    // The window keeps its start while the text grows.
    assert_eq!(
        context_window("x y z and this one goes on", "and this one goes"),
        "and this one goes on"
    );
    // A short previous window says nothing about position.
    assert_eq!(
        context_window("the cat and the dog", "the"),
        "the cat and the dog"
    );
    assert_eq!(context_window(&"z".repeat(200), ""), "");
}

/// Both decoders have to read the same word: letters found in the text are certain, taps are not, and
/// apostrophes are left to the network.
#[test]
fn engine_hands_over_the_word_being_typed() {
    let mut engine = FluxKeyEngine::new();
    let layout = default_qwerty_layout();
    let tap = |c: char, right: f32, ms: u64| {
        let key = layout[letter_idx(c).unwrap()];
        TapPoint::simple(key.x + right * key.w, key.y, ms)
    };
    let letters = |e: &FluxKeyEngine| -> String {
        e.tap_mixes().iter().map(|m| (b'a' + m.letters[0]) as char).collect()
    };
    engine.seed_prefix("don'", "I ", 1000);
    engine.push_tap(tap('t', 0.4, 5000));
    let mixes = engine.tap_mixes();
    assert_eq!(letters(&engine), "dont");
    assert!(mixes[..3].iter().all(|m| m.weights == [1.0, 0.0, 0.0, 0.0]), "{mixes:?}");
    assert!(mixes[3].weights[1] > 0.05, "{mixes:?}");
    assert_eq!(engine.typed_capitals(), Capitals::Any);
    engine.pop_tap();
    engine.pop_tap(); // the apostrophe
    assert_eq!(letters(&engine), "don");
    engine.commit_word(6000);
    assert!(engine.tap_mixes().is_empty());

    use LetterCase::{Auto, Lower, Shift};
    for (cases, want) in [
        ([Lower, Lower], Capitals::Any),
        ([Auto, Lower], Capitals::Any),
        ([Shift, Lower], Capitals::First),
        ([Shift, Shift], Capitals::All),
        ([Lower, Shift], Capitals::Any),
    ] {
        engine.clear_current_word();
        for (c, case) in ['i', 't'].into_iter().zip(cases) {
            engine.push_letter(tap(c, 0.0, 7000), case);
        }
        assert_eq!(engine.typed_capitals(), want, "{cases:?}");
    }
}

/// Recording context and taps and letting `score` run everything at once gives the same bits as
/// running every step on its own, and takes one pass.
#[test]
fn one_pass_equals_single_steps() {
    let mut rng = Rng(11);
    let (mut together, mut single) = (decoder(4), decoder(4));
    let mut taps = Vec::new();
    for round in 0..12 {
        if round % 6 == 0 {
            taps.clear();
        }
        taps.push(random_mix(&mut rng));
        let context = ["say hello to", "in the end"][round / 6];
        together.record_context(context);
        together.record_taps(&taps);
        let before = together.model().pass_count();
        let a = together.score_detailed(&WORDS, &exact(), GO).unwrap();
        assert_eq!(together.model().pass_count() - before, 1);
        assert_eq!(together.score_detailed(&WORDS, &exact(), GO).unwrap(), a);
        assert_eq!(together.model().pass_count() - before, 1);

        single.set_context(context, GO).unwrap();
        single.set_taps(&taps, GO).unwrap();
        single.finish(GO).unwrap();
        for (word, a) in WORDS.iter().zip(&a) {
            let b = single.score_detailed(&[word], &exact(), GO).unwrap();
            assert_eq!(b[0], *a, "{word}");
        }
    }
}

/// The same decoder asked for the first time.
fn fresh(seed: u64, context: &str, taps: &[CharMix]) -> TapDecoder {
    let mut d = decoder(seed);
    d.record_context(context);
    d.record_taps(taps);
    d
}

/// Letters only, so that most words are several tokens long.
fn random_word(rng: &mut Rng) -> String {
    (0..2 + rng.below(4)).map(|_| char::from(b'a' + rng.below(26) as u8)).collect()
}

/// Neither earlier questions nor interruptions show in an answer, whatever the limits.
#[test]
fn answers_do_not_depend_on_the_past() {
    for seed in 0..6 {
        let mut rng = Rng(100 + seed);
        let taps: Vec<CharMix> = (0..3).map(|_| random_mix(&mut rng)).collect();
        let mut d = fresh(seed, "hello the", &taps);
        for call in 0..60 {
            let mut words: Vec<String> = (0..1 + rng.below(20)).map(|_| random_word(&mut rng)).collect();
            if call % 10 == 9 {
                words.push("abcdefghijklmnopqrstuvwxyz".repeat(1 + rng.below(8)));
            }
            let words: Vec<&str> = words.iter().map(String::as_str).collect();
            let opts = ScoreOptions {
                prune_margin: [12.0, 1e9][rng.below(2)],
                max_steps: [3, 8, 64, usize::MAX][rng.below(4)],
                ..Default::default()
            };
            let left = Cell::new(rng.below(40));
            let stop = || left.replace(left.get().saturating_sub(1)) == 0;
            let first = d.score_detailed(&words, &opts, &stop);
            let got = first.or_else(|_| d.score_detailed(&words, &opts, GO)).unwrap();
            assert_eq!(d.score_detailed(&words, &opts, GO).unwrap(), got);
            let want = fresh(seed, "hello the", &taps).score_detailed(&words, &opts, GO).unwrap();
            assert_eq!(got, want, "seed {seed} call {call} {opts:?} {words:?}");
        }
    }
}

/// More prefixes than a tree holds: the call ends, and following 128 of them is what it does.
#[test]
fn a_call_can_outgrow_the_tree() {
    let mut rng = Rng(5);
    let words: Vec<String> = (0..400).map(|_| random_word(&mut rng)).collect();
    let words: Vec<&str> = words.iter().map(String::as_str).collect();
    let taps = [random_mix(&mut rng)];
    let mut d = fresh(2, "in the", &taps);
    let got = d.score_detailed(&words, &exact(), GO).unwrap();
    assert!(got.iter().any(|s| s.exact) && got.iter().any(|s| !s.exact));
    assert_eq!(d.score_detailed(&words, &exact(), GO).unwrap(), got);
    // Which 128 are followed is not a matter of the order of the words.
    let mut back: Vec<&str> = words.clone();
    back.reverse();
    let mut again = fresh(2, "in the", &taps).score_detailed(&back, &exact(), GO).unwrap();
    again.reverse();
    assert_eq!(again, got);
}

/// One round is one pass, scores every word as spelled, and the full call then adds the rest.
#[test]
fn the_first_round_comes_early() {
    let mut rng = Rng(8);
    let mut refined = 0;
    for seed in 0..8 {
        let taps = [random_mix(&mut rng), random_mix(&mut rng)];
        let mut d = fresh(seed, "say", &taps);
        let once = ScoreOptions { max_rounds: 1, prune_margin: 1e9, ..Default::default() };
        let full = ScoreOptions { max_rounds: usize::MAX, ..once };
        let early = d.score_detailed(&WORDS, &once, GO).unwrap();
        assert_eq!(d.model().pass_count(), 1);
        let late = d.score_detailed(&WORDS, &full, GO).unwrap();
        assert_eq!(late, fresh(seed, "say", &taps).score_detailed(&WORDS, &full, GO).unwrap());
        let spelled = d.score_detailed(&WORDS, &exact(), GO).unwrap();
        for ((e, l), s) in early.iter().zip(&late).zip(&spelled) {
            assert!(l.exact && e.logp >= l.logp - 1e-4 && e.logp >= s.logp - 1e-4, "{e:?} {l:?} {s:?}");
            assert!(!e.exact || (e.logp - l.logp).abs() < 2e-3, "{e:?} {l:?}");
            refined += usize::from(!e.exact);
        }
    }
    assert!(refined > 0);
}

#[test]
fn a_panic_in_stop_does_no_lasting_harm() {
    let taps = [CharMix::letter('t').unwrap()];
    let want = fresh(3, "hello", &taps).score(&WORDS, GO).unwrap();
    for polls in 0..4 {
        let mut d = fresh(3, "hello", &taps);
        let left = Cell::new(polls);
        let stop = || {
            assert!(left.get() > 0, "expected in this test");
            left.set(left.get() - 1);
            false
        };
        let call = std::panic::AssertUnwindSafe(|| d.score(&WORDS, &stop));
        assert!(std::panic::catch_unwind(call).is_err());
        assert_eq!(d.score(&WORDS, GO).unwrap(), want);
    }
}

/// `pack_file` changes how the weights are stored and nothing else.
#[test]
fn packed_files_give_the_same_scores() {
    let path = std::env::temp_dir().join(format!("fluxkey_pack_{}.gguf", std::process::id()));
    let file = build(&Spec::default()).1;
    std::fs::write(&path, &file).unwrap();
    let scores = || {
        let mut d = TapDecoder::new(GgufTransformerLm::load_file(&path).unwrap()).unwrap();
        type_word(&mut d, "thi");
        (d.score(&WORDS, GO).unwrap(), d.predict_next(3, GO).unwrap())
    };
    let want = scores();
    assert_eq!(GgufTransformerLm::pack_file(&path), Ok(true));
    let packed = std::fs::read(&path).unwrap();
    assert!(packed.len() == file.len() && packed != file);
    assert_eq!(scores(), want);
    assert_eq!(GgufTransformerLm::pack_file(&path), Ok(false));
    assert!(std::fs::read(&path).unwrap() == packed);
    std::fs::remove_file(&path).unwrap();
    assert!(GgufTransformerLm::pack_file(&path).is_err());
}
