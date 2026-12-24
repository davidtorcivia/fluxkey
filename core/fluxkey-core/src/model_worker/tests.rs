//! With a tiny model of random weights: when scores arrive and what they belong to, not what they are worth.

use super::*;
use crate::shared::SharedEngine;
use crate::spatial::default_qwerty_layout;
use crate::tests::tiny_tap_model;
use crate::types::{letter_idx, CommitAction, LetterCase, TapPoint};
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

/// An engine that does the worker's work in place, with "thing" typed after "hello in", which could be a few
/// other words.
fn in_place(opts: Inline) -> FluxKeyEngine {
    let mut e = FluxKeyEngine::new();
    e.use_model_in_place(tiny_tap_model(), opts);
    e.set_context_text("hello in ");
    type_word(&mut e, "thing");
    e
}

fn sorted(scores: &ModelScores) -> Vec<(String, WordScore)> {
    let mut all: Vec<_> = scores.next.iter().map(|(w, s)| (w.clone(), *s)).collect();
    all.sort_by(|a, b| a.0.cmp(&b.0));
    all
}

#[test]
fn all_ways_give_the_same_scores() {
    let e = in_place(Inline::default());
    let Job { words, open, .. } = e.model_job();
    assert!(open && words.len() > 1 && words.contains(&"thing".to_string()), "{words:?}");
    let want = e.model.take_scores(Capitals::Any).unwrap();
    assert!(words.iter().all(|w| want.next(w).unwrap().logp.is_finite()));

    let mut late = in_place(Inline { when: When::AtCommit, ..Inline::default() });
    late.work_in_place();
    let late = late.model.take_scores(Capitals::Any).unwrap();
    let engine = with_model();
    engine.run(|e| {
        e.set_context_text("hello in ");
        type_word(e, "thing");
    });
    wait_for_scores(&engine);
    let threaded = engine.run(|e| e.model.take_scores(Capitals::Any)).unwrap().unwrap();
    for w in &words {
        for other in [&late, &threaded] {
            let (a, b) = (want.next(w).unwrap(), other.next(w).unwrap());
            assert!(a.exact == b.exact && (a.logp - b.logp).abs() < 1e-3, "{w}: {a:?} {b:?}");
        }
    }
}

#[test]
fn scores_of_an_earlier_tap_hold_for_the_same_text() {
    let fresh = in_place(Inline::default()).model.take_scores(Capitals::Any).unwrap();
    let late = in_place(Inline { late: 1, ..Inline::default() }).model.take_scores(Capitals::Any).unwrap();
    assert!(!late.next.is_empty());
    for (w, s) in sorted(&late) {
        if let Some(now) = fresh.next(&w) {
            // One that is not exact is a bound.
            assert!(now.logp <= s.logp + 0.06 && (!s.exact || now.logp >= s.logp - 0.06), "{w}: {s:?} {now:?}");
        }
    }

    // Another context makes them all worthless.
    let mut e = in_place(Inline::default());
    e.model.in_place = None;
    e.decoder.sentence_words.clear();
    e.set_context_text("you ");
    assert!(e.model.take_scores(Capitals::Any).unwrap().next.is_empty());

    let none = in_place(Inline { rounds: 0, ..Inline::default() }).model.take_scores(Capitals::Any);
    assert!(none.unwrap().next.is_empty());
}

/// Before the first letter the text is read, and that alone gives a bound for every word.
#[test]
fn the_text_alone_says_something() {
    let known = in_place(Inline { rounds: 1, ..Inline::default() });
    let passes = |e: &FluxKeyEngine| e.model.passes();
    let after_text = passes(&known);
    let full = in_place(Inline::default());
    let words = full.model_job().words;
    assert!(passes(&full) > after_text, "some word has several tokens");
    let (known, full) = (known.model.take_scores(Capitals::Any).unwrap(), full.model.take_scores(Capitals::Any).unwrap());
    assert!(!known.settles(words.iter().map(String::as_str)) && full.settles(words.iter().map(String::as_str)));
    for w in &words {
        let (known, full) = (known.next(w).unwrap(), full.next(w).unwrap());
        assert!(known.logp >= full.logp - 1e-3, "{w}: {known:?} {full:?}");
        assert!(!known.exact || (known.logp - full.logp).abs() < 1e-3, "{w}: {known:?} {full:?}");
    }
}

/// Typed with these cases after "hello in".
fn typed_as(cases: &[LetterCase], opts: Inline) -> FluxKeyEngine {
    let mut e = FluxKeyEngine::new();
    e.use_model_in_place(tiny_tap_model(), opts);
    e.set_context_text("hello in ");
    for (i, (c, &case)) in "thing".chars().zip(cases).enumerate() {
        let g = default_qwerty_layout()[letter_idx(c).unwrap()];
        e.push_letter(TapPoint::simple(g.x + g.w * 0.3, g.y, 1000 + 80 * i as u64), case);
    }
    e
}

#[test]
fn capitals_change_the_scores_unless_all_are() {
    use LetterCase::{Lower, Shift};
    let words = |e: &FluxKeyEngine| e.model_job().words;
    let scores = |e: &FluxKeyEngine| e.model.take_scores(e.model_job().capitals).unwrap();
    let lower = typed_as(&[Lower; 5], Inline::default());
    let all = words(&lower);
    let lower = scores(&lower);
    // The candidates are in lower case, so this must not ask for capitals.
    let caps_lock = scores(&typed_as(&[Shift; 5], Inline::default()));
    for w in &all {
        assert_eq!(caps_lock.next(w), lower.next(w), "{w}");
        assert!(lower.next(w).is_some());
    }

    // Shift counts, and scores without it are not kept. Neither are those that came one tap late.
    let mut e = typed_as(&[Lower; 5], Inline::default());
    let g = default_qwerty_layout()[letter_idx('t').unwrap()];
    let shifted = |e: &mut FluxKeyEngine| {
        e.clear_current_word();
        e.push_letter(TapPoint::simple(g.x + g.w * 0.3, g.y, 1000), Shift);
        type_word(e, "hing");
    };
    shifted(&mut e);
    let want = scores(&typed_as(&[Shift, Lower, Lower, Lower, Lower], Inline::default()));
    assert!(sorted(&want).iter().any(|(w, s)| lower.next(w).is_some_and(|n| *s != n)));
    let got = scores(&e);
    for w in &words(&e) {
        assert_eq!(got.next(w), want.next(w), "{w}");
    }
    let mut late = typed_as(&[Lower; 5], Inline { late: 5, ..Inline::default() });
    shifted(&mut late);
    assert!(scores(&late).next.is_empty());
}

/// A tap only costs something when it brings a new candidate.
#[test]
fn nothing_is_computed_twice() {
    let mut e = in_place(Inline::default());
    let known = e.model_job().words;
    let before = e.model.passes();
    e.pop_tap();
    tap(&mut e, 'g', 1320);
    assert_eq!((e.model_job().words, e.model.scored()), (known.clone(), (true, true)));
    e.work_in_place();
    let again = e.model.passes();
    assert!(again - before <= 1, "only for what `thin` brought");
    e.work_in_place();
    assert_eq!(e.model.passes(), again);
}

/// Without a doubt about this word or the one before, the model has nothing to do.
#[test]
fn sure_words_cost_nothing() {
    let mut e = in_place(Inline::default());
    e.clear_current_word();
    let passes = e.model.passes();
    for (i, c) in "computer".chars().enumerate() {
        let g = default_qwerty_layout()[letter_idx(c).unwrap()];
        e.push_tap(TapPoint::simple(g.x, g.y, 3000 + 200 * i as u64));
        let job = e.model_job();
        if !job.open {
            assert!(job.words.len() == 1 && job.others.is_empty(), "{job:?}");
        }
    }
    assert!(!e.model_job().open);
    let after = e.model.passes();
    e.work_in_place();
    assert_eq!(e.model.passes(), after);
    assert!(after - passes < 8, "{}", after - passes);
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
    let (mut next, mut after) = (0, 0);
    let start = Instant::now();
    for round in 0u64.. {
        if next > 100 && after > 10 {
            break;
        }
        assert!(start.elapsed() < 3 * SOON, "{next} {after}");
        s.trouble.store([0, 0, 10, 100][below(4) as usize], Ordering::Relaxed);
        for _ in 0..1 + below(4) {
            let (what, which) = (below(16), below(12) as usize);
            engine.run(|e| match what {
                0..=9 if e.decoder.taps().len() < 6 => {
                    let g = default_qwerty_layout()[letter_idx(b"thekeyinolem"[which] as char).unwrap()];
                    let case = if which % 3 == 0 { LetterCase::Lower } else { LetterCase::Shift };
                    e.push_letter(TapPoint::simple(g.x + g.w * 0.3, g.y, 80 * round), case);
                }
                0..=11 => _ = e.pop_tap(),
                12 => _ = e.commit_word(80 * round),
                // Now the word before is open too. That takes the right context, and a user whose words and way to
                // hit the keys are not known yet.
                13 if which % 2 == 0 => {
                    e.clear_current_word();
                    e.brain = Default::default();
                    e.spatial = Default::default();
                    e.set_context_text(["hello ", "need the "][which / 2 % 2]);
                    type_off(e, "if", 0.45);
                    e.commit_word(80 * round);
                    type_off(e, "the", 0.0);
                }
                13 => e.set_context_text(["", "hello in ", "I "][which % 3]),
                14 => e.note_text_before([",", ".", "4"][which % 3], true),
                _ => e.seed_prefix("hel", "hello in ", 80 * round),
            });
        }
        std::thread::sleep(Duration::from_micros([0, 100, 2_000, 20_000][below(4) as usize]));
        let (job, scores) = engine
            .run(|e| (e.model_job(), e.model.take_scores(e.model_job().capitals)))
            .unwrap();
        let Some(scores) = scores.filter(|_| job.typing) else { continue };
        fresh.set_capitals(job.capitals);
        let mut score = |window: &str, w: &str| {
            fresh.record_window(window.into());
            fresh.score_next(&[w], &ALL, &|| false).unwrap()[0]
        };
        // Which case variants are left out as negligible may differ.
        let close = |got: f32, want: f32| (got - want).abs() < 0.06;
        for w in &job.words {
            let want = score(&job.window, w);
            if let Some(got) = scores.next(w) {
                assert!(!got.exact || !want.exact || close(got.logp, want.logp), "{w} {got:?} {want:?} {job:?}");
                next += 1;
            }
            for (other, window) in &job.others {
                if let Some(got) = scores.gain_after(other, w) {
                    let there = score(window, w);
                    assert!(close(got, there.logp - want.logp), "{other} {w} {got:?} {there:?} {want:?} {job:?}");
                    after += 1;
                }
            }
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
            assert!(e.model.scored().1);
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
        let job = e.model_job();
        assert!(job.window.is_empty() && !job.typing && job.words.is_empty() && job.others.is_empty(), "{job:?}");
        let r = lock(&e.model.shared.results);
        assert!(r.scores.next.is_empty() && r.scores.after.is_empty());
    };
    e.set_context_text("hello in ");
    type_word(&mut e, "the");
    assert!(!e.model_job().words.is_empty());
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
    assert_eq!(e.model_job().window, "");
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
    assert_eq!((window(&e).as_str(), e.model_job().typing), ("Hello there.", true));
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
        engine.run(|e| {
            e.commit_word(4000);
            type_word(e, "thing");
        });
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
    std::thread::sleep(Duration::from_millis(20));
    quick(&mut || engine.unload_model());
    quick(&mut || drop(engine.run(|e| e.commit_word(6000))));
    assert!(!engine.has_model());
    wait_until("taken", || lock(&s.incoming).is_none());

    engine.use_model(tiny_tap_model());
    engine.run(|e| type_word(e, "the"));
    std::thread::sleep(Duration::from_millis(20));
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
fn slow_devices_are_not_asked() {
    let now = Instant::now();
    let at = |ms: u64| {
        let mut p = Pace::default();
        for _ in 0..CALLS {
            p.finished(Duration::from_millis(ms));
        }
        p
    };
    assert!(!Pace::default().is_too_slow(now));
    assert!(!at(5).is_too_slow(now) && !at(100).is_too_slow(now));
    let mut slow = at(400);
    assert!(slow.is_too_slow(now) && slow.is_too_slow(now + TRY_AGAIN / 2));
    assert!(!slow.is_too_slow(now + TRY_AGAIN), "it may be faster by now");
    // If it is not, it gets longer pauses, up to a limit.
    let (mut now, mut pauses) = (now, Vec::new());
    for _ in 0..6 {
        (0..FIRST_CALLS).for_each(|_| slow.finished(Duration::from_millis(400)));
        let start = now;
        while slow.is_too_slow(now) {
            now += Duration::from_secs(1);
        }
        pauses.push((now - start).as_secs());
    }
    assert_eq!(pauses, [10, 20, 40, 60, 60, 60]);
    (0..FIRST_CALLS).for_each(|_| slow.finished(Duration::from_millis(5)));
    assert!(!slow.is_too_slow(now));
    assert_eq!(slow.pause, TRY_AGAIN);

    // One slow call does not count, and neither does an unfinished one that says nothing new.
    let mut p = at(5);
    p.finished(Duration::from_secs(2));
    p.stopped(Duration::from_millis(1));
    assert_eq!((p.typical(), p.recent.len()), (Some(Duration::from_millis(5)), CALLS));
    // No call ever finishes, but it is clear that they take long.
    let mut p = Pace::default();
    for _ in 0..CALLS {
        p.stopped(Duration::from_millis(200));
    }
    assert!(p.is_too_slow(now));
}

#[test]
fn a_worker_that_cannot_keep_up_goes_idle() {
    let engine = with_model();
    let s = shared(&engine);
    engine.set_next_word_wanted(true);
    s.trouble.store(200_000, Ordering::Relaxed);
    let is_slow = || engine.run(|e| e.model.call_ms()).unwrap() > 150.0;
    for _ in 0..=FIRST_CALLS {
        engine.run(|e| type_word(e, "thing"));
        wait_until("a call", || engine.run(|e| e.model.scored().1).unwrap() || is_slow());
        engine.run(|e| e.commit_word(4000));
    }
    assert!(is_slow());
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

/// Type `word`, whose first letter is off the middle of its key by this share of its width, and commit it with
/// the model's `next` and `after`: see `ModelScores::with`.
fn commit_with(
    e: &mut FluxKeyEngine,
    word: &str,
    off: f32,
    next: &[(&str, f32, bool)],
    after: &[(&str, &str, f32, bool)],
) -> CommitAction {
    type_off(e, word, off);
    let context = e.model.shared.context.load(Ordering::Relaxed);
    let scores = ModelScores::with(next, after);
    e.model.shared.loaded.store(true, Ordering::Relaxed);
    e.model.shared.update(|r| *r = Results { context, scores, ..Results::default() });
    e.commit_word(9000)
}

fn type_off(e: &mut FluxKeyEngine, word: &str, off: f32) {
    for (i, c) in word.chars().enumerate() {
        let g = default_qwerty_layout()[letter_idx(c).unwrap()];
        let off = if i == 0 { off } else { 0.0 };
        e.push_tap(TapPoint::simple(g.x + g.w * off, g.y, 1000 + 80 * i as u64));
    }
}

const THE: &[(&str, f32, bool)] = &[("the", -8.0, true)];

/// `if`, which could be `of`, and then `the` with the model's word for `of the`.
fn if_the(after: &[(&str, &str, f32, bool)]) -> (FluxKeyEngine, CommitAction) {
    let mut e = FluxKeyEngine::new();
    assert_eq!(commit_with(&mut e, "if", 0.45, &[], &[]).committed, "if");
    assert_eq!(e.decoder.other_last_words(&e.lexicon, &e.brain), ("if".into(), vec!["of".into()]));
    let act = commit_with(&mut e, "the", 0.0, THE, after);
    assert_eq!(act.committed, "the");
    (e, act)
}

const OF_THE: &[(&str, &str, f32, bool)] = &[("of", "the", -1.0, true)];

fn change(act: &CommitAction) -> Option<(&str, &str)> {
    act.retroactive.as_ref().map(|r| (r.old_word.as_str(), r.new_word.as_str()))
}

#[test]
fn the_next_word_can_change_the_one_before() {
    let (e, act) = if_the(OF_THE);
    assert_eq!(change(&act), Some(("if", "of")));
    assert_eq!((e.decoder.consulted.before, e.decoder.consulted.before_scored), (1, 1));
    assert_eq!(e.model.window().trim_end(), "of the");
    // Not enough, and not certain or not there: then the n-grams see no reason either.
    for after in [&[("of", "the", -6.0, true)][..], &[("of", "the", -1.0, false)], &[("of", "the", f32::NAN, true)], &[]] {
        assert_eq!(change(&if_the(after).1), None, "{after:?}");
    }
    assert_eq!(if_the(&[]).0.decoder.consulted.before_scored, 0);
}

/// Both take the same margin, whatever stands between them.
#[test]
fn the_model_tells_its_from_it_s() {
    let its_the = |gain: f32| {
        let mut e = FluxKeyEngine::new();
        assert_eq!(commit_with(&mut e, "its", 0.0, &[], &[]).committed, "it's");
        let act = commit_with(&mut e, "the", 0.0, THE, &[("its", "the", -8.0 + gain, true)]);
        change(&act).is_some_and(|c| c == ("it's", "its"))
    };
    // They are 0.37 apart, and the margin is 2.0.
    assert!(!its_the(2.5) && !its_the(3.1) && its_the(3.5));
}

#[test]
fn a_change_of_the_word_before_can_be_undone() {
    let (mut e, _) = if_the(OF_THE);
    let commits = |e: &FluxKeyEngine, w: &str| e.brain.session_cache.contains_key(w);
    assert!(!commits(&e, "of") && !commits(&e, "if"), "nothing is certain yet");
    e.revert_retroactive_in_lattice("if", true);
    assert_eq!(e.model.window().trim_end(), "if the");
    type_off(&mut e, "thing", 0.0);
    assert!(commits(&e, "if") && !commits(&e, "of"));
    let other = e.commit_word(10_000).committed;
    // Back to the restored word: it stays, whatever the model says.
    e.on_word_deleted_matching(&other);
    e.on_word_deleted_matching("the");
    assert_eq!(e.model_job().others.len(), 0);
    assert_eq!(change(&commit_with(&mut e, "the", 0.0, THE, OF_THE)), None);

    // Left alone, it counts as what it was changed to.
    let (mut e, _) = if_the(OF_THE);
    type_off(&mut e, "thing", 0.0);
    assert!(commits(&e, "of") && !commits(&e, "if"));
}

#[test]
fn a_change_can_be_undone_as_long_as_both_words_are_last() {
    let changed = |e: &FluxKeyEngine| e.peek_last_slot().and_then(|s| s.change_before);
    let of = Some(("if".to_string(), "of".to_string()));
    // With another choice for the last word, and once more words have come and gone.
    let (mut e, _) = if_the(OF_THE);
    assert_eq!(changed(&e), of);
    e.cycle_next_candidate().unwrap();
    assert_eq!(changed(&e), of);
    e.revert_retroactive_in_lattice("if", true);
    assert_eq!(changed(&e), None);
    type_off(&mut e, "thing", 0.0);
    assert!(e.brain.session_cache.contains_key("if") && !e.brain.session_cache.contains_key("of"));

    let (mut e, _) = if_the(OF_THE);
    let other = commit_with(&mut e, "thing", 0.0, &[], &[]).committed;
    assert_eq!(changed(&e), None);
    e.on_word_deleted_matching(&other);
    assert_eq!(changed(&e), of);
    e.on_word_deleted_matching("the");
    assert_eq!(e.peek_last_slot().map(|s| (s.word, s.change_before)), Some(("of".into(), None)));
    e.cycle_next_candidate().unwrap();
    commit_with(&mut e, "the", 0.0, THE, &[]);
    assert_eq!(changed(&e), None);
}

/// `needthe` is one commit, but two words in the text.
#[test]
fn a_change_before_a_split_word_can_be_undone() {
    let typed = |before: &str| {
        let mut e = FluxKeyEngine::new();
        e.set_context_text(before);
        assert_eq!(commit_with(&mut e, "if", 0.45, &[], &[]).committed, "if");
        let act = commit_with(&mut e, "needthe", 0.0, &[("need the", -8.0, true)], &[("of", "need the", -1.0, true)]);
        assert_eq!((act.committed.as_str(), change(&act)), ("need the", Some(("if", "of"))));
        e
    };
    let state = |e: &FluxKeyEngine| (e.decoder.sentence_words.join(" "), e.model.window().trim_end().to_string());
    let both = |text: &str| (text.to_string(), text.to_string());

    // Nor does it matter whether the text is read again in between.
    for reread in [false, true] {
        let mut e = typed("what ");
        assert_eq!(state(&e), both("what of need the"));
        e.revert_retroactive_in_lattice("if", true);
        assert_eq!(state(&e), both("what if need the"));
        if reread {
            e.set_context_text("what if need the ");
        }
        assert_eq!(e.revert_and_learn_last(), Some(("need the".into(), "needthe".into(), true)));
        assert_eq!(state(&e), both("what if needthe"));
        type_off(&mut e, "thing", 0.0);
        assert!(e.brain.session_cache.contains_key("if") && !e.brain.session_cache.contains_key("of"));
    }

    // It is still there when the space after the two words is deleted.
    let mut e = typed("what ");
    e.on_char_deleted("what of need the");
    assert_eq!(e.peek_last_slot().map(|s| s.word), Some("need the".into()));
    e.revert_retroactive_in_lattice("if", true);
    type_off(&mut e, "thing", 0.0);
    assert!(e.brain.session_cache.contains_key("if"));

    // Once the sentence is over, the model still sees it.
    let mut e = typed("what ");
    e.note_text_before(".", true);
    e.reset_sentence();
    e.revert_retroactive_in_lattice("if", true);
    assert_eq!(e.model.window().trim_end(), "what if need the.");
}

#[test]
fn a_change_that_was_undone_does_not_come_back() {
    let rejected = |e: &FluxKeyEngine| e.brain.is_anti_corrected("if", "of", None);
    let (mut e, _) = if_the(OF_THE);
    e.revert_retroactive_in_lattice("if", true);
    assert!(rejected(&e));
    e.set_context_text("");
    commit_with(&mut e, "if", 0.45, &[], &[]);
    assert_eq!(change(&commit_with(&mut e, "the", 0.0, THE, OF_THE)), None);

    // The app refused it, which says nothing about what the user wants.
    let (mut e, _) = if_the(OF_THE);
    e.revert_retroactive_in_lattice("if", false);
    assert!(!rejected(&e));
    // Private fields leave no trace.
    let (mut e, _) = if_the(OF_THE);
    e.set_incognito(true);
    e.revert_retroactive_in_lattice("if", true);
    assert!(!rejected(&e));
}

/// The user may be on the way to repair it.
#[test]
fn a_change_is_not_learned_if_the_cursor_moves_away() {
    let (mut e, _) = if_the(OF_THE);
    e.discard_pending_observation();
    e.set_context_text("");
    type_off(&mut e, "thing", 0.0);
    assert!(!e.brain.session_cache.contains_key("of") && !e.brain.session_cache.contains_key("if"));
}

/// The app would not find the word there.
#[test]
fn nothing_changes_across_a_comma() {
    let mut e = FluxKeyEngine::new();
    commit_with(&mut e, "if", 0.45, &[], &[]);
    e.note_text_before(",", true);
    assert!(e.model_job().others.is_empty());
    assert_eq!(change(&commit_with(&mut e, "the", 0.0, THE, OF_THE)), None);
}

#[test]
fn a_change_keeps_the_capitals() {
    for (upper, first, want) in [(true, "IF", "OF"), (false, "If", "Of")] {
        let mut e = FluxKeyEngine::new();
        let shift = |i: usize| if upper || i == 0 { LetterCase::Shift } else { LetterCase::Lower };
        for (i, c) in "if".chars().enumerate() {
            let g = default_qwerty_layout()[letter_idx(c).unwrap()];
            let off = if i == 0 { 0.45 } else { 0.0 };
            e.push_letter(TapPoint::simple(g.x + g.w * off, g.y, 1000 + 80 * i as u64), shift(i));
        }
        assert_eq!(e.commit_word(2000).committed, first);
        let other = e.decoder.other_last_words(&e.lexicon, &e.brain).1.remove(0);
        let after = [(other.as_str(), "the", -1.0, true)];
        assert_eq!(change(&commit_with(&mut e, "the", 0.0, THE, &after)), Some((first, want)));
    }
}

#[test]
fn a_word_typed_again_after_a_change_is_not_changed_again() {
    let by_word = |e: &mut FluxKeyEngine| {
        e.on_word_deleted_matching("the");
        e.on_word_deleted_matching("of");
    };
    let by_letter = |e: &mut FluxKeyEngine| {
        for (prefix, before) in [("th", "of "), ("t", "of "), ("", "of "), ("of", ""), ("o", ""), ("", "")] {
            e.clear_current_word();
            if prefix.is_empty() {
                e.on_char_deleted(before);
            } else {
                e.seed_prefix(prefix, before, 9500);
            }
        }
    };
    let by_letter_alone = |e: &mut FluxKeyEngine| ["of th", "of ", "of", "o", ""].iter().for_each(|t| e.on_char_deleted(t));
    for (i, delete) in [&by_word as &dyn Fn(&mut FluxKeyEngine), &by_letter, &by_letter_alone].iter().enumerate() {
        let (mut e, _) = if_the(OF_THE);
        delete(&mut e);
        assert_eq!(commit_with(&mut e, "if", 0.45, &[], &[]).committed, "if");
        assert_eq!(change(&commit_with(&mut e, "the", 0.0, THE, OF_THE)), None, "{i}");
        assert!(!e.brain.session_cache.contains_key("of"));
    }
}

/// While the next word is typed, the worker compares both without being asked at Space.
#[test]
fn the_word_before_is_compared_while_typing() {
    let mut e = FluxKeyEngine::new();
    e.use_model_in_place(tiny_tap_model(), Inline::default());
    e.set_context_text("hello in ");
    type_off(&mut e, "if", 0.45);
    e.commit_word(2000);
    let job = e.model_job();
    assert_eq!((job.typing, job.others.len()), (false, 1), "{job:?}");
    let (other, window) = &job.others[0];
    assert_eq!((job.window.trim_end(), window.trim_end()), ("hello in if", format!("hello in {other}").as_str()));
    type_off(&mut e, "the", 0.0);
    let scores = e.model.take_scores(Capitals::Any).unwrap();
    assert!(scores.next("the").is_some_and(|s| s.exact) && scores.gain_after(other, "the").is_some());
    let mut fresh = tiny_tap_model();
    let mut after = |window: &str| {
        fresh.record_window(window.into());
        fresh.score_next(&["the"], &ALL, &|| false).unwrap()[0].logp
    };
    let gain = after(window) - after(&job.window);
    assert!((scores.gain_after(other, "the").unwrap() - gain).abs() < 0.06);
}
