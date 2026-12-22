//! With a tiny model of random weights: when scores arrive and what they belong to, not what they are worth.

use super::*;
use crate::shared::SharedEngine;
use crate::spatial::default_qwerty_layout;
use crate::tests::tiny_tap_model;
use crate::types::{letter_idx, LetterCase, TapPoint};
use crate::FluxKeyEngine;

const SOON: Duration = Duration::from_secs(20);

fn tap(e: &mut FluxKeyEngine, letter: char, at: u64) {
    let g = default_qwerty_layout()[letter_idx(letter).unwrap()];
    // A bit to the right, so that other words come into question.
    e.push_tap(TapPoint::simple(g.x + g.w * 0.3, g.y, at));
}

fn type_word(e: &mut FluxKeyEngine, word: &str) {
    for (i, c) in word.chars().enumerate() {
        tap(e, c, 1000 + 80 * i as u64);
    }
}

fn wait_until(what: &str, f: impl Fn() -> bool) {
    let start = Instant::now();
    while !f() {
        assert!(start.elapsed() < SOON, "{what}");
        std::thread::sleep(Duration::from_millis(1));
    }
}

fn with_model() -> SharedEngine {
    let engine = SharedEngine::new();
    assert!(engine.use_model(tiny_tap_model()).unwrap() > 0);
    assert!(engine.has_model());
    engine
}

fn shared(engine: &SharedEngine) -> Arc<Shared> {
    engine.run(|e| Arc::clone(&e.model.shared)).unwrap()
}

fn wait_for_scores(engine: &SharedEngine) {
    wait_until("scores", || engine.run(|e| e.model.scored().1).unwrap());
}

/// An engine that does the worker's work in place, with "the" typed after "hello in".
fn in_place(opts: Inline) -> FluxKeyEngine {
    let mut e = FluxKeyEngine::new();
    e.use_model_in_place(tiny_tap_model(), opts);
    e.set_context_text("hello in ");
    type_word(&mut e, "the");
    e
}

fn sorted(scores: &ModelScores) -> Vec<(String, ModelScore)> {
    let mut all: Vec<_> = scores.next.keys().map(|w| (w.clone(), scores.get(w))).collect();
    all.sort_by(|a, b| a.0.cmp(&b.0));
    all
}

#[test]
fn all_ways_give_the_same_scores() {
    let e = in_place(Inline::default());
    let words = e.model_job(WORDS).words;
    assert!(words.len() > 1 && words.contains(&"the".to_string()), "{words:?}");
    let want = e.model.take_scores(Capitals::Any).unwrap();
    for w in &words {
        let s = want.get(w);
        assert!(s.next.unwrap().logp.is_finite() && s.taps.unwrap().logp.is_finite(), "{w} {s:?}");
    }

    let mut late = in_place(Inline { when: When::AtCommit, ..Inline::default() });
    late.work_in_place();
    let late = late.model.take_scores(Capitals::Any).unwrap();
    let engine = with_model();
    engine.run(|e| {
        e.set_context_text("hello in ");
        type_word(e, "the");
    });
    wait_for_scores(&engine);
    let threaded = engine.run(|e| e.model.take_scores(Capitals::Any)).unwrap().unwrap();
    for w in &words {
        for other in [&late, &threaded] {
            let (a, b) = (want.get(w), other.get(w));
            let same = |a: Option<WordScore>, b: Option<WordScore>| {
                let (a, b) = (a.unwrap(), b.unwrap());
                a.exact == b.exact && (a.logp - b.logp).abs() < 1e-3
            };
            assert!(same(a.next, b.next) && same(a.taps, b.taps), "{w}: {a:?} {b:?}");
        }
    }
}

#[test]
fn scores_of_an_earlier_tap_only_say_what_the_context_says() {
    let fresh = in_place(Inline::default()).model.take_scores(Capitals::Any).unwrap();
    let late = in_place(Inline { late: 1, ..Inline::default() }).model.take_scores(Capitals::Any).unwrap();
    assert!(!late.next.is_empty() && late.taps.is_empty());
    for (w, s) in sorted(&late) {
        if let Some(now) = fresh.get(&w).next {
            assert!((now.logp - s.next.unwrap().logp).abs() < 1e-3, "{w}");
        }
    }

    // Another context makes them all worthless.
    let mut e = in_place(Inline::default());
    e.model.in_place = None;
    e.decoder.sentence_words.clear();
    e.set_context_text("you ");
    assert!(e.model.take_scores(Capitals::Any).is_none());

    let none = in_place(Inline { rounds: 0, ..Inline::default() }).model.take_scores(Capitals::Any);
    assert!(none.is_none_or(|s| s.next.is_empty() && s.taps.is_empty()));
}

/// Typed with these cases after "hello in".
fn typed_as(cases: &[LetterCase], opts: Inline) -> FluxKeyEngine {
    let mut e = FluxKeyEngine::new();
    e.use_model_in_place(tiny_tap_model(), opts);
    e.set_context_text("hello in ");
    for (i, (c, &case)) in "the".chars().zip(cases).enumerate() {
        let g = default_qwerty_layout()[letter_idx(c).unwrap()];
        e.push_letter(TapPoint::simple(g.x + g.w * 0.3, g.y, 1000 + 80 * i as u64), case);
    }
    e
}

#[test]
fn capitals_change_the_scores_unless_all_are() {
    use LetterCase::{Lower, Shift};
    let words = |e: &FluxKeyEngine| e.model_job(WORDS).words;
    let scores = |e: &FluxKeyEngine| e.model.take_scores(e.model_job(WORDS).capitals).unwrap();
    let lower = typed_as(&[Lower; 3], Inline::default());
    let all = words(&lower);
    let lower = scores(&lower);
    // The candidates are in lower case, so this must not ask for capitals.
    let caps_lock = scores(&typed_as(&[Shift; 3], Inline::default()));
    for w in &all {
        assert_eq!(caps_lock.get(w), lower.get(w), "{w}");
        assert!(lower.get(w).next.is_some());
    }

    // Shift counts, and scores without it are not kept. Neither are those that came one tap late.
    let mut e = typed_as(&[Lower], Inline::default());
    let g = default_qwerty_layout()[letter_idx('t').unwrap()];
    let shifted = |e: &mut FluxKeyEngine| e.push_letter(TapPoint::simple(g.x + g.w * 0.3, g.y, 1000), Shift);
    e.pop_tap();
    shifted(&mut e);
    let want = scores(&typed_as(&[Shift], Inline::default()));
    assert!(sorted(&want).iter().any(|(w, s)| lower.get(w).next.is_some_and(|n| s.next != Some(n))));
    let got = scores(&e);
    for w in &words(&e) {
        assert_eq!(got.get(w), want.get(w), "{w}");
    }
    let mut late = typed_as(&[Lower], Inline { late: 1, ..Inline::default() });
    late.pop_tap();
    shifted(&mut late);
    assert!(scores(&late).next.is_empty());
}

/// If the taps do not matter, a tap only costs something when it brings a new candidate.
#[test]
fn without_the_taps_nothing_is_computed_twice() {
    let mut e = in_place(Inline { ask: Ask { taps: false, ..Ask::default() }, ..Inline::default() });
    let steps = |e: &FluxKeyEngine| {
        let d = e.model.in_place.as_ref().unwrap().runner.decoder.as_ref().unwrap();
        (d.model().pass_count(), d.taps().len())
    };
    let before = steps(&e);
    assert_eq!(before.1, 0);
    let known = e.model_job(WORDS).words;
    e.pop_tap();
    tap(&mut e, 'e', 1160);
    e.work_in_place();
    assert_eq!((e.model_job(WORDS).words, e.model.scored()), (known.clone(), (true, true)));
    let again = steps(&e);
    e.work_in_place();
    assert_eq!(steps(&e), again);
    let scores = e.model.take_scores(Capitals::Any).unwrap();
    let full = in_place(Inline::default()).model.take_scores(Capitals::Any).unwrap();
    for w in &known {
        assert_eq!(scores.get(w).taps, None);
        assert!((scores.get(w).next.unwrap().logp - full.get(w).next.unwrap().logp).abs() < 1e-3, "{w}");
    }
}

/// Whatever was changed how quickly: what Space gets is right for the present taps and text.
#[test]
fn scores_always_belong_to_the_present_word() {
    let engine = with_model();
    let s = shared(&engine);
    let mut fresh = tiny_tap_model();
    let mut seed = 0x9E37_79B9_7F4A_7C15u64;
    let mut below = |n: u64| {
        seed ^= seed << 13;
        seed ^= seed >> 7;
        seed ^= seed << 17;
        (seed >> 16) % n
    };
    let (mut next, mut taps) = (0, 0);
    let start = Instant::now();
    for round in 0u64.. {
        if next > 100 && taps > 20 {
            break;
        }
        assert!(start.elapsed() < 3 * SOON, "{next} {taps}");
        s.trouble.store([0, 0, 10, 100][below(4) as usize], Ordering::Relaxed);
        for _ in 0..1 + below(4) {
            let (what, which) = (below(16), below(12) as usize);
            engine.run(|e| match what {
                0..=9 if e.tap_mixes().len() < 6 => {
                    let g = default_qwerty_layout()[letter_idx(b"thekeyinolem"[which] as char).unwrap()];
                    let case = if which % 3 == 0 { LetterCase::Lower } else { LetterCase::Shift };
                    e.push_letter(TapPoint::simple(g.x + g.w * 0.3, g.y, 80 * round), case);
                }
                0..=11 => _ = e.pop_tap(),
                12 => _ = e.commit_word(80 * round),
                13 => e.set_context_text(["", "hello in ", "I "][which % 3]),
                14 => e.note_text_before([",", ".", "4"][which % 3], true),
                _ => e.seed_prefix("hel", "hello in ", 80 * round),
            });
        }
        std::thread::sleep(Duration::from_micros(below(3) * below(1200)));
        let (job, scores) = engine
            .run(|e| (e.model_job(WORDS), e.model.take_scores(e.model_job(WORDS).capitals)))
            .unwrap();
        let Some(scores) = scores.filter(|_| !job.mixes.is_empty()) else { continue };
        fresh.record_window(job.window.clone());
        fresh.record_taps(&job.mixes);
        fresh.set_capitals(job.capitals);
        for w in &job.words {
            let got = scores.get(w);
            let right = |got: Option<WordScore>, want: Vec<WordScore>| {
                got.is_none_or(|g| !g.exact || !want[0].exact || (g.logp - want[0].logp).abs() < 5e-3)
            };
            assert!(right(got.next, fresh.score_next(&[w], &ALL_ROUNDS, &|| false).unwrap()), "{w} {got:?} {job:?}");
            assert!(right(got.taps, fresh.score_detailed(&[w], &ALL_ROUNDS, &|| false).unwrap()), "{w} {got:?} {job:?}");
            next += usize::from(got.next.is_some());
            taps += usize::from(got.taps.is_some());
        }
    }
}

/// Words that were scored after this context are not scored again.
#[test]
fn context_scores_are_kept_while_typing() {
    let mut e = in_place(Inline::default());
    let first: Vec<String> = lock(&e.model.shared.results).scores.next.keys().cloned().collect();
    tap(&mut e, 'n', 2000);
    e.pop_tap();
    let results = lock(&e.model.shared.results);
    assert!(first.iter().all(|w| results.scores.next.contains_key(w)));
    assert_eq!(results.epoch, e.model.shared.epoch.load(Ordering::Relaxed));
}

/// The model has limits. Going beyond them must not look like a failure, which would unload it. In place, a
/// failure is a panic.
#[test]
fn long_words_and_texts_are_no_failure() {
    let mut e = FluxKeyEngine::new();
    e.use_model_in_place(tiny_tap_model(), Inline { when: When::AtCommit, ..Inline::default() });
    e.model.shared.set_next_word_wanted(true);
    for text in ["x".repeat(600), "hello in ".repeat(60), "\u{1F600} caf\u{e9} ".repeat(50), "\n\n".into()] {
        for letters in ["computer".repeat(10), "q".repeat(45)] {
            e.set_context_text(&text);
            e.work_in_place();
            type_word(&mut e, &letters);
            e.work_in_place();
            assert_eq!(e.model.scored(), (true, true));
            e.clear_current_word();
        }
    }
}

fn waiting(typical: Duration) -> FluxKeyEngine {
    let e = in_place(Inline { rounds: 0, ..Inline::default() });
    let s = &e.model.shared;
    s.call_us.store(typical.as_micros() as u32, Ordering::Relaxed);
    let (epoch, context) = (s.epoch.load(Ordering::Relaxed), s.context.load(Ordering::Relaxed));
    s.update(|r| *r = Results { epoch, context, since: Some(Instant::now()), ..Results::default() });
    e
}

#[test]
fn space_waits_only_for_what_is_about_to_come() {
    let timed = |e: &FluxKeyEngine| {
        let start = Instant::now();
        let scores = e.model.take_scores(Capitals::Any);
        (start.elapsed(), scores.map_or(0, |s| s.next.len()))
    };
    // The best of some attempts, because the machine may be busy.
    let quickest = |typical| (0..20).map(|_| timed(&waiting(typical)).0).min().unwrap();
    let in_time = Duration::from_millis(3);
    let waited = quickest(in_time);
    assert!(waited >= SPACE_WAIT && waited < 4 * SPACE_WAIT, "{waited:?}");
    assert!(quickest(Duration::from_millis(40)) < SPACE_WAIT, "it cannot be ready");

    // Work on an earlier word is not waited for.
    let mut e = waiting(in_time);
    e.model.in_place = None;
    let quick = (0..20).map(|i| {
        tap(&mut e, 'n', 3000 + i);
        timed(&e).0
    });
    assert!(quick.min().unwrap() < SPACE_WAIT);

    // Scores that come in the meantime end the wait.
    let arrived = (0..50).any(|_| {
        let e = waiting(in_time);
        let shared = Arc::clone(&e.model.shared);
        let worker = std::thread::spawn(move || {
            std::thread::sleep(Duration::from_millis(1));
            shared.update(|r| {
                r.since = None;
                r.scores.next.insert("the".into(), WordScore { logp: -1.0, exact: true });
            });
        });
        let (took, scores) = timed(&e);
        worker.join().unwrap();
        took < SPACE_WAIT && scores == 1
    });
    assert!(arrived);
}

#[test]
fn the_model_never_sees_private_fields() {
    let mut e = FluxKeyEngine::new();
    e.use_model_in_place(tiny_tap_model(), Inline::default());
    let nothing = |e: &FluxKeyEngine| {
        let job = e.model_job(WORDS);
        assert!(job.window.is_empty() && job.mixes.is_empty() && job.words.is_empty(), "{job:?}");
        let r = lock(&e.model.shared.results);
        assert!(r.scores.next.is_empty() && r.scores.taps.is_empty());
    };
    e.set_context_text("hello in ");
    type_word(&mut e, "the");
    assert!(!e.model_job(WORDS).words.is_empty());
    e.set_incognito(true);
    nothing(&e);
    let epoch = e.model.shared.epoch.load(Ordering::Relaxed);
    e.set_context_text("my secret ");
    type_word(&mut e, "hello");
    e.note_text_before("7", true);
    nothing(&e);
    e.commit_word(5000);
    e.on_word_restored("secret");
    type_word(&mut e, "hel");
    e.seed_prefix("hel", "my secret ", 6000);
    e.recover_after_panic();
    e.set_context_text("my secret ");
    type_word(&mut e, "hel");
    nothing(&e);
    // Not even that something was typed.
    assert_eq!(epoch, e.model.shared.epoch.load(Ordering::Relaxed));
    e.set_incognito(false);
    nothing(&e);
    type_word(&mut e, "the");
    assert_eq!(e.model_job(WORDS).window, "");
}

#[test]
fn the_text_before_the_word_follows_the_engine() {
    let mut e = FluxKeyEngine::new();
    e.use_model_in_place(tiny_tap_model(), Inline { when: When::AtCommit, ..Inline::default() });
    e.set_context_text("Hello there. I ");
    let window = |e: &FluxKeyEngine| e.model.window().trim_end().to_string();
    let word = |e: &mut FluxKeyEngine, w: &str| {
        for (i, c) in w.chars().enumerate() {
            let g = default_qwerty_layout()[letter_idx(c).unwrap()];
            e.push_tap(TapPoint::simple(g.x, g.y, 1000 + 80 * i as u64));
        }
        e.commit_word(9000)
    };
    let act = word(&mut e, "wrld");
    assert_eq!(window(&e), format!("Hello there. I {}", act.committed));
    let (_, other) = e.cycle_next_candidate().unwrap();
    assert_eq!(window(&e), format!("Hello there. I {other}"));
    let (_, raw, _) = e.revert_and_learn_last().unwrap();
    assert_eq!(window(&e), format!("Hello there. I {raw}"));
    e.on_word_deleted_matching(&raw);
    assert_eq!(window(&e), "Hello there. I");
    e.on_word_restored(&raw);
    e.note_text_before(",", true);
    assert_eq!(window(&e), format!("Hello there. I {raw},"));
    e.on_char_deleted("Hello there. I ");
    assert_eq!(window(&e), "Hello there. I");
    e.seed_prefix("I", "Hello there. ", 9500);
    assert_eq!((window(&e).as_str(), e.model_job(WORDS).mixes.len()), ("Hello there.", 1));
    e.clear_current_word();
    e.reset_sentence();
    assert_eq!(window(&e), "Hello there.");
    word(&mut e, "the");
    e.reset_sentence();
    assert_eq!(window(&e), "", "a new line");
}

#[test]
fn a_panic_unloads_the_model_and_a_new_one_can_be_loaded() {
    let engine = with_model();
    let s = shared(&engine);
    for _ in 0..3 {
        engine.run(|e| type_word(e, "the"));
        wait_for_scores(&engine);
        s.trouble.store(-1, Ordering::Relaxed);
        engine.run(|e| tap(e, 'n', 5000));
        wait_until("unloaded", || !engine.has_model());
        s.trouble.store(0, Ordering::Relaxed);
        assert!(engine.run(|e| e.model.take_scores(Capitals::Any)).unwrap().is_none());
        assert_eq!(engine.run(|e| e.commit_word(6000).committed.is_empty()), Some(false));
        assert_eq!(engine.panics(), 0, "the engine had no part in it");
        assert!(engine.use_model(tiny_tap_model()).is_some());
        assert!(engine.has_model());
    }
    engine.run(|e| type_word(e, "the"));
    wait_for_scores(&engine);
}

/// Each layer takes 200 ms here.
#[test]
fn unloading_and_closing_do_not_wait_for_a_pass() {
    let engine = with_model();
    let s = shared(&engine);
    let quick = |f: &mut dyn FnMut()| {
        let start = Instant::now();
        f();
        assert!(start.elapsed() < Duration::from_millis(100), "{:?}", start.elapsed());
    };
    s.trouble.store(200_000, Ordering::Relaxed);
    engine.run(|e| type_word(e, "the"));
    wait_until("busy", || lock(&s.results).since.is_some());
    quick(&mut || engine.unload_model());
    quick(&mut || drop(engine.run(|e| e.commit_word(6000))));
    assert!(!engine.has_model());
    wait_until("taken", || lock(&s.incoming).is_none());

    engine.use_model(tiny_tap_model());
    engine.run(|e| type_word(e, "the"));
    wait_until("busy", || lock(&s.results).since.is_some());
    let mut engine = Some(engine);
    quick(&mut || drop(engine.take()));
    // Only this test still knows about it when the thread is gone.
    wait_until("the thread ends", || Arc::strong_count(&s) == 1);
}

#[test]
fn an_idle_worker_ends_with_the_engine() {
    let engine = with_model();
    let s = shared(&engine);
    engine.unload_model();
    engine.unload_model();
    drop(engine);
    wait_until("the thread ends", || Arc::strong_count(&s) == 1);
}

#[test]
fn next_word_answers_once_it_is_clear() {
    let at_once = |engine: &SharedEngine| {
        let start = Instant::now();
        assert_eq!(engine.next_word(SOON), None);
        assert!(start.elapsed() < SOON / 2);
    };
    let engine = SharedEngine::new();
    engine.set_next_word_wanted(true);
    at_once(&engine);
    let engine = with_model();
    at_once(&engine);
    engine.set_next_word_wanted(true);
    let mut model = tiny_tap_model();
    let mut answers = [0, 0];
    for context in ["hello in ", "the ", "I ", "you ", "hello, ", "the key ", "in the ", "typing "] {
        model.set_context(context, &|| false).unwrap();
        let best = model.predict_next(1, &|| false).unwrap().pop();
        let sure = best.filter(|b| b.logp >= NEXT_WORD_LP && b.word.len() > 1).map(|b| b.word);
        answers[usize::from(sure.is_some())] += 1;
        engine.run(|e| e.set_context_text(context));
        assert_eq!(engine.next_word(SOON), sure, "{context}");
    }
    assert!(answers[0] > 0 && answers[1] > 0, "{answers:?}");

    let s = shared(&engine);
    let known = |word: &str| {
        let context = s.context.load(Ordering::Relaxed);
        s.update(|r| *r = Results { context, next_word: Some(Some(word.into())), ..Results::default() });
    };
    known("the");
    assert_eq!(engine.next_word(Duration::ZERO).as_deref(), Some("the"));

    // Too slow, too late, or somebody types on.
    s.trouble.store(100_000, Ordering::Relaxed);
    engine.run(|e| e.set_context_text("you "));
    let start = Instant::now();
    assert_eq!(engine.next_word(Duration::from_millis(30)), None);
    assert!(start.elapsed() >= Duration::from_millis(30));
    s.trouble.store(20_000, Ordering::Relaxed);
    let changes: [&(dyn Fn() + Sync); 4] = [
        &|| {
            engine.set_next_word_wanted(false);
            std::thread::sleep(Duration::from_millis(5));
            engine.set_next_word_wanted(true);
        },
        &|| assert!(engine.run(|e| e.set_context_text("the ")).is_some()),
        &|| assert!(engine.run(|e| tap(e, 't', 7000)).is_some()),
        &|| engine.unload_model(),
    ];
    for change in changes {
        std::thread::scope(|scope| {
            scope.spawn(|| at_once(&engine));
            std::thread::sleep(Duration::from_millis(5));
            change();
        });
    }
}

#[test]
fn slow_devices_are_asked_less() {
    let now = Instant::now();
    let at = |ms: u64| {
        let mut p = Pace::default();
        for _ in 0..CALLS {
            p.finished(Duration::from_millis(ms));
        }
        p
    };
    assert_eq!(Pace::default().effort(now), Effort::Full);
    assert_eq!(at(5).effort(now), Effort::Full);
    assert_eq!(at(40).effort(now), Effort::Few);
    assert_eq!(at(100).effort(now), Effort::InPauses);
    let mut slow = at(400);
    assert_eq!(slow.effort(now), Effort::None);
    assert_eq!(slow.effort(now + TRY_AGAIN / 2), Effort::None);
    assert_eq!(slow.effort(now + TRY_AGAIN), Effort::Full, "it may be faster by now");

    // One slow call does not count, and neither does an unfinished one that says nothing new.
    let mut p = at(5);
    p.finished(Duration::from_secs(2));
    p.stopped(Duration::from_millis(1));
    assert_eq!((p.typical(), p.recent.len()), (Some(Duration::from_millis(5)), CALLS));
    // No call ever finishes, but it is clear that they take long.
    let mut p = Pace::default();
    for _ in 0..CALLS {
        p.stopped(Duration::from_millis(80));
    }
    assert_eq!(p.effort(now), Effort::InPauses);
}

#[test]
fn a_worker_that_cannot_keep_up_goes_idle() {
    let engine = with_model();
    let s = shared(&engine);
    engine.set_next_word_wanted(true);
    s.trouble.store(200_000, Ordering::Relaxed);
    for _ in 0..FIRST_CALLS {
        engine.run(|e| type_word(e, "the"));
        wait_for_scores(&engine);
        engine.run(|e| e.commit_word(4000));
    }
    assert!(engine.run(|e| e.model.call_ms()).unwrap() > 150.0);
    // Without a call it answers at once.
    engine.run(|e| e.set_context_text("hello in "));
    let start = Instant::now();
    assert_eq!(engine.next_word(SOON), None);
    engine.run(|e| type_word(e, "the"));
    std::thread::sleep(Duration::from_millis(5));
    assert_eq!(engine.run(|e| e.model.scored().0), Some(false));
    assert!(start.elapsed() < Duration::from_millis(400), "{:?}", start.elapsed());
}

/// Typing, changes of the field, loading, unloading and predictions at the same time.
#[test]
fn everything_at_once() {
    let engine = with_model();
    let s = shared(&engine);
    engine.set_next_word_wanted(true);
    let stop = AtomicBool::new(false);
    let mut commits = 0;
    std::thread::scope(|scope| {
        scope.spawn(|| {
            for i in 0.. {
                if stop.load(Ordering::Relaxed) {
                    break;
                }
                match i % 5 {
                    0 => engine.unload_model(),
                    1 => s.trouble.store([0, 20, 300, -1][i / 5 % 4], Ordering::Relaxed),
                    2 => s.trouble.store(0, Ordering::Relaxed),
                    _ => drop(engine.use_model(tiny_tap_model())),
                }
                std::thread::sleep(Duration::from_millis(7));
            }
        });
        scope.spawn(|| {
            while !stop.load(Ordering::Relaxed) {
                let start = Instant::now();
                engine.next_word(Duration::from_millis(20));
                assert!(start.elapsed() < SOON);
                std::thread::yield_now();
            }
        });
        let words = ["the", "hello", "thing", "in", "computer", "typing"];
        let start = Instant::now();
        for i in 0usize.. {
            if start.elapsed() > Duration::from_secs(2) && commits > 100 {
                break;
            }
            let word = words[i * 7 % words.len()];
            match i % 11 {
                3 => _ = engine.run(|e| e.set_context_text(["", "hello the ", "I "][i % 3])),
                5 => _ = engine.run(|e| e.set_incognito(i % 2 == 0)),
                7 => _ = engine.run(|e| e.reset_sentence()),
                9 => _ = engine.run(|_| if i % 4 == 0 { panic!("a bug in the engine") }),
                _ => {}
            }
            for (k, c) in word.chars().enumerate() {
                engine.run(|e| tap(e, c, 1000 * i as u64 + 80 * k as u64));
                if i % 3 == 0 {
                    std::thread::sleep(Duration::from_micros(500));
                }
            }
            if i % 4 == 1 {
                engine.run(|e| e.pop_tap());
            }
            let act = engine.run(|e| e.commit_word(1000 * i as u64 + 900)).unwrap();
            assert!(!act.committed.is_empty());
            commits += 1;
        }
        stop.store(true, Ordering::Relaxed);
    });
    s.trouble.store(0, Ordering::Relaxed);
    engine.run(|e| e.set_incognito(false));
    assert!(engine.use_model(tiny_tap_model()).is_some());
    engine.run(|e| type_word(e, "the"));
    wait_for_scores(&engine);
}
