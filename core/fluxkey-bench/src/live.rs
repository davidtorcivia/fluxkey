//! The engine as the app runs it, in real time: one thread types at human speed, the model works on
//! another. Shows what a tap and Space cost the typing thread, how often the scores are there when Space
//! comes, and what the predicted next words are worth.
//!
//!   fluxkey-bench live corpus.txt [--gguf F] [--tap-ms 150] [--limit WORDS] [--busy THREADS]
//!
//! Without `--gguf` it shows the same times for the engine alone. `--busy` keeps cores busy with other work.
//! If it is allowed to, the typing thread has the priority of a visible keyboard on Android.

use std::time::{Duration, Instant};

use fluxkey_core::shared::SharedEngine;
use fluxkey_core::spatial::default_qwerty_layout;
use fluxkey_core::types::{letter_idx, TapPoint};

use crate::eval::{alpha, load_corpus, same_word};
use crate::Rng;

#[derive(Default)]
struct Times(Vec<f64>);

impl Times {
    fn time<R>(&mut self, f: impl FnOnce() -> R) -> R {
        let t = Instant::now();
        let r = f();
        self.0.push(t.elapsed().as_secs_f64() * 1e6);
        r
    }

    fn print(&mut self, what: &str) {
        self.0.sort_by(f64::total_cmp);
        let at = |p: f64| self.0[((self.0.len() as f64 * p) as usize).min(self.0.len() - 1)];
        if !self.0.is_empty() {
            println!(
                "  {what:<10} p50 {:.0} us | p95 {:.0} us | p99 {:.0} us | max {:.0} us",
                at(0.5),
                at(0.95),
                at(0.99),
                at(1.0)
            );
        }
    }
}

pub fn main(args: &[String]) {
    let (mut corpus, mut gguf, mut tap_ms, mut limit, mut busy) = (None, None, 150.0f32, 400usize, 0usize);
    let mut it = args.iter();
    while let Some(a) = it.next() {
        let mut val = || it.next().unwrap_or_else(|| panic!("{a} needs a value")).clone();
        match a.as_str() {
            "--gguf" => gguf = Some(val()),
            "--tap-ms" => tap_ms = val().parse().expect("--tap-ms"),
            "--limit" => limit = val().parse().expect("--limit"),
            "--busy" => busy = val().parse().expect("--busy"),
            _ if a.starts_with("--") => panic!("unknown option {a}"),
            _ => corpus = Some(a.clone()),
        }
    }
    let (sentences, _) = load_corpus(&corpus.expect("usage: fluxkey-bench live <corpus.txt> [--gguf F]"));
    let assets = concat!(env!("CARGO_MANIFEST_DIR"), "/../../android/app/src/main/assets");
    let shared = SharedEngine::new();
    shared.run(|e| {
        e.load_lexicon_file(format!("{assets}/lexicon.flx")).expect("load lexicon");
        e.load_ngram_file(format!("{assets}/ngram.fln")).expect("load ngram");
    });
    if let Some(file) = &gguf {
        shared.load_model(file, false).expect("load gguf");
        shared.set_next_word_wanted(true);
    }

    for _ in 0..busy {
        std::thread::spawn(|| loop {
            std::hint::spin_loop();
        });
    }
    #[cfg(target_os = "linux")]
    {
        extern "C" {
            fn setpriority(which: i32, who: u32, priority: i32) -> i32;
        }
        // SAFETY: a plain system call for this thread, which may be refused.
        unsafe { setpriority(0, 0, -10) };
    }

    let layout = default_qwerty_layout();
    let mut rng = Rng(7);
    let start = Instant::now();
    let now = || start.elapsed().as_millis() as u64;
    let (mut taps, mut commits, mut waits) = (Times::default(), Times::default(), Times::default());
    let (mut words, mut ready, mut complete, mut right) = (0usize, 0usize, 0usize, 0usize);
    let (mut shown, mut shown_right) = (0usize, 0usize);
    'typing: for sentence in &sentences {
        shared.run(|e| e.reset_sentence());
        for (i, want) in sentence.split(' ').enumerate() {
            if words == limit {
                break 'typing;
            }
            words += 1;
            if gguf.is_some() && i > 0 {
                let gap = Duration::from_secs_f32(tap_ms / 1000.0);
                if let Some(word) = waits.time(|| shared.next_word(gap)) {
                    shown += 1;
                    shown_right += usize::from(same_word(want, &word));
                }
            }
            for ch in alpha(want).chars() {
                let pause = tap_ms * (1.0 + 0.3 * rng.normal()).clamp(0.3, 3.0);
                std::thread::sleep(Duration::from_secs_f32(pause / 1000.0));
                let g = layout[letter_idx(ch).expect("a letter")];
                let x = (g.x + rng.normal() * g.w * 0.28).clamp(0.0, 1.0);
                let y = (g.y + rng.normal() * g.h * 0.26).clamp(0.0, 1.0);
                let tap = TapPoint::simple(x, y, now());
                taps.time(|| shared.run(|e| e.push_tap(tap)));
            }
            let pause = tap_ms * (1.0 + 0.3 * rng.normal()).clamp(0.3, 3.0);
            std::thread::sleep(Duration::from_secs_f32(pause / 1000.0));
            let (scored, all) = shared.run(|e| e.model.scored()).expect("no panic");
            ready += usize::from(scored);
            complete += usize::from(all);
            let act = commits.time(|| shared.run(|e| e.commit_word(now()))).expect("no panic");
            right += usize::from(same_word(want, &act.committed));
        }
    }
    println!("{words} words, one tap about every {tap_ms} ms, {right} right at once");
    taps.print("tap");
    commits.print("Space");
    if gguf.is_some() {
        let call = shared.run(|e| e.model.call_ms()).unwrap_or(0.0);
        let pct = |n: usize| 100.0 * n as f64 / words.max(1) as f64;
        println!("  typical scoring call {call:.1} ms");
        println!("  at Space: scores there {:.1}%, final {:.1}%", pct(ready), pct(complete));
        waits.print("next word");
        println!(
            "  next word shown for {:.1}% of the words, right in {:.1}%",
            pct(shown),
            100.0 * shown_right as f64 / shown.max(1) as f64
        );
    }
}
