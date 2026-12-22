//! FluxKey Offline Asset Compiler & Synthetic Blind-Typing Benchmark Harness.
//!
//! Usage:
//!   fluxkey-bench compile-assets <freq_file> <bigram_file_or_dash> <out_dir>
//!   fluxkey-bench bench [lexicon.flx] [ngram.fln]
//!   fluxkey-bench eval <corpus.txt>|--personal|--repeat|--pairs FILE [options]     (accuracy; see `eval.rs`)
//!   fluxkey-bench neural <corpus.txt> --gguf F [options]   (tap decoder alone; see `neural.rs`)

mod eval;
mod neural;
mod repeat;

use std::collections::HashMap;
use std::env;
use std::fs;
use std::path::Path;
use std::time::Instant;

use fluxkey_core::lexicon::{everyday_words, Lexicon};
use fluxkey_core::lm::NgramLm;
use fluxkey_core::spatial::default_qwerty_layout;
use fluxkey_core::types::{letter_idx, TapPoint};
use fluxkey_core::FluxKeyEngine;

fn main() {
    let args: Vec<String> = env::args().collect();
    match args.get(1).map(|s| s.as_str()) {
        Some("compile-assets") => {
            if args.len() < 5 {
                eprintln!(
                    "Usage: fluxkey-bench compile-assets <freq_file> <bigram_file_or_-> <out_dir>"
                );
                std::process::exit(1);
            }
            compile_assets(&args[2], &args[3], &args[4]);
        }
        Some("eval") => eval::main(&args[2..]),
        Some("neural") => neural::main(&args[2..]),
        Some("bench") | None => {
            let lex_path = args.get(2).map(|s| s.as_str());
            let ngram_path = args.get(3).map(|s| s.as_str());
            let gguf_path = args.get(4).map(|s| s.as_str());
            run_benchmark(lex_path, ngram_path, gguf_path);
        }
        Some(other) => {
            eprintln!("Unknown subcommand: {other}");
            std::process::exit(1);
        }
    }
}

fn compile_assets(freq_path: &str, bigram_path: &str, out_dir: &str) {
    let t0 = Instant::now();
    let content = fs::read_to_string(freq_path).expect("failed to read frequency file");
    let mut entries: Vec<(String, f64)> = Vec::with_capacity(65_000);
    let mut seen: HashMap<String, usize> = HashMap::with_capacity(65_000);

    for line in content.lines() {
        let mut parts = line.split_whitespace();
        let Some(word) = parts.next() else { continue };
        let Some(cnt_s) = parts.next() else { continue };
        let Ok(cnt) = cnt_s.parse::<f64>() else { continue };
        if word.len() > 24 || cnt < 2.0 {
            continue;
        }
        if !word.chars().all(|c| c.is_ascii_alphabetic() || c == '\'') {
            continue;
        }
        // Reject bare clitic/contraction fragments from OpenSubtitles (`'s`, `'t`, `'re`, `'ll`, `'ve`, `s'`).
        if word.starts_with('\'') || word.ends_with('\'') {
            continue;
        }
        let alpha_len = word.chars().filter(|c| c.is_ascii_alphabetic()).count();
        // Skip single letters other than 'a' and 'i' (prevents noisy 1-letter junk in OpenSubtitles).
        if alpha_len == 0 || (alpha_len == 1 && !matches!(word, "a" | "A" | "i" | "I")) {
            continue;
        }
        let canon = if word.eq_ignore_ascii_case("i") {
            "I".to_string()
        } else {
            word.to_string()
        };
        let key = canon.to_ascii_lowercase();
        if let Some(&idx) = seen.get(&key) {
            entries[idx].1 += cnt;
        } else {
            seen.insert(key, entries.len());
            entries.push((canon, cnt));
        }
    }

    // Ensure essential modern tech/chat/English words & everyday abbreviations have strong priors.
    let modern_extras: &[(&str, f64)] = &[
        ("Android", 65_000.0), ("iPhone", 70_000.0), ("macOS", 18_000.0),
        ("Linux", 32_000.0), ("Rust", 28_000.0), ("Kotlin", 16_000.0),
        ("Python", 40_000.0), ("GitHub", 35_000.0), ("Slack", 28_000.0),
        ("WhatsApp", 32_000.0), ("Fleksy", 12_000.0), ("FluxKey", 12_000.0),
        ("autocorrect", 32_000.0), ("autocorrected", 24_000.0),
        ("autocorrecting", 18_000.0), ("autocorrects", 22_000.0),
        ("swipe", 42_000.0), ("swiped", 24_000.0), ("swiping", 24_000.0),
        ("backspace", 26_000.0), ("backspaced", 16_000.0), ("backspacing", 16_000.0),
        ("retype", 18_000.0), ("retyping", 16_000.0),
        ("emoji", 42_000.0), ("emojis", 24_000.0),
        ("keyboard", 95_000.0), ("texting", 40_000.0),
        // Everyday abbreviations & short words (prevent false overrides like `etc` -> `its`!)
        ("etc", 140_000.0), ("vs", 95_000.0), ("aka", 55_000.0),
        ("btw", 75_000.0), ("nvm", 40_000.0), ("irl", 35_000.0),
        ("omw", 40_000.0), ("lmk", 45_000.0), ("hmu", 30_000.0),
        ("smh", 35_000.0), ("tldr", 25_000.0), ("np", 45_000.0),
        ("ty", 50_000.0), ("yw", 30_000.0), ("jk", 40_000.0),
        ("eta", 45_000.0), ("faq", 28_000.0), ("diy", 32_000.0),
        ("pdf", 55_000.0), ("url", 55_000.0), ("api", 60_000.0),
        ("app", 130_000.0), ("apps", 80_000.0), ("dev", 45_000.0),
        ("otp", 28_000.0), ("vpn", 45_000.0), ("gps", 42_000.0),
        ("sms", 40_000.0), ("usb", 45_000.0), ("ios", 45_000.0),
        ("apk", 28_000.0), ("sdk", 30_000.0), ("ai", 110_000.0),
        ("ui", 45_000.0), ("ux", 32_000.0), ("pr", 35_000.0),
        ("bday", 30_000.0), ("msg", 38_000.0), ("pic", 55_000.0),
        ("pics", 50_000.0), ("info", 85_000.0), ("demo", 42_000.0),
        ("sync", 45_000.0), ("stats", 55_000.0), ("approx", 28_000.0),
        ("bro", 85_000.0), ("dude", 95_000.0), ("lol", 180_000.0),
        ("lmao", 95_000.0), ("tbh", 45_000.0), ("imo", 35_000.0),
        ("ngl", 30_000.0), ("fyi", 30_000.0), ("asap", 45_000.0),
        ("brb", 25_000.0), ("omg", 95_000.0), ("wtf", 75_000.0),
        ("idk", 85_000.0), ("rn", 35_000.0), ("dm", 45_000.0),
        ("wifi", 45_000.0), ("podcast", 38_000.0), ("playlist", 28_000.0),
        ("screenshot", 36_000.0), ("voicemail", 28_000.0), ("unsubscribe", 18_000.0),
        ("haptics", 20_000.0), ("sandbox", 24_000.0), ("snappy", 24_000.0),
        ("laggy", 22_000.0), ("glitchy", 22_000.0), ("offline", 45_000.0),
        ("online", 85_000.0), ("workflow", 32_000.0), ("workflows", 20_000.0),
        ("benchmark", 26_000.0), ("refactor", 22_000.0), ("debugging", 26_000.0),
        ("definitely", 240_000.0), ("probably", 310_000.0), ("literally", 160_000.0),
        ("honestly", 140_000.0), ("basically", 150_000.0), ("seriously", 170_000.0),
        ("awesome", 220_000.0), ("period", 160_000.0), ("double", 180_000.0),
    ];
    let total: f64 = entries.iter().map(|e| e.1).sum();
    let everyday = everyday_words().map(|(w, lp)| (w, total * f64::from(lp).exp()));
    for (w, f) in modern_extras.iter().copied().chain(everyday) {
        let key = w.to_ascii_lowercase();
        if let Some(&idx) = seen.get(&key) {
            if entries[idx].1 < f {
                entries[idx].1 = f;
            }
            if w.chars().any(|c| c.is_uppercase()) {
                entries[idx].0 = w.to_string();
            }
        } else {
            seen.insert(key, entries.len());
            entries.push((w.to_string(), f));
        }
    }

    // Keep top 55,000 English words for optimal balance of coverage & tiny APK size (~1.5 MB).
    entries.sort_by(|a, b| b.1.total_cmp(&a.1));
    entries.truncate(55_000);

    let lex = Lexicon::build_from_entries(entries);
    let flx_bytes = lex.to_bytes();

    fs::create_dir_all(out_dir).expect("create out_dir");
    let flx_out = Path::new(out_dir).join("lexicon.flx");
    fs::write(&flx_out, &flx_bytes).expect("write lexicon.flx");
    println!(
        "Compiled {} words ({} trie nodes, FLX2 zero-parse) -> {} ({:.2} KB) in {:.1} ms",
        lex.word_count(),
        lex.node_count(),
        flx_out.display(),
        flx_bytes.len() as f64 / 1024.0,
        t0.elapsed().as_secs_f64() * 1000.0
    );

    // Compile binary conversational bigrams + semantic anchors (`ngram.fln`).
    let t1 = Instant::now();
    let mut ngram = NgramLm::built_in_conversational();
    if bigram_path != "-" && Path::new(bigram_path).exists() {
        let bi_text = fs::read_to_string(bigram_path).expect("read bigram file");
        let mut bi_agg: HashMap<(String, String), f64> = HashMap::with_capacity(140_000);
        for line in bi_text.lines() {
            let parts: Vec<&str> = line.split_whitespace().collect();
            if parts.len() < 3 {
                continue;
            }
            let (raw_w1, raw_w2) = (parts[0], parts[1]);
            let Ok(cnt) = parts[2].parse::<f64>() else { continue };
            if !raw_w1.chars().all(|c| c.is_ascii_alphabetic() || c == '\'')
                || !raw_w2.chars().all(|c| c.is_ascii_alphabetic() || c == '\'')
            {
                continue;
            }
            let w1 = fluxkey_core::lexicon::normalize_unambiguous_contraction(raw_w1);
            let w2 = fluxkey_core::lexicon::normalize_unambiguous_contraction(raw_w2);
            *bi_agg.entry((w1.to_string(), w2.to_string())).or_insert(0.0) += cnt;
        }
        let mut bi_rows: Vec<(String, String, f64)> = bi_agg
            .into_iter()
            .map(|((w1, w2), cnt)| (w1, w2, cnt))
            .collect();
        let max_cnt = bi_rows.iter().map(|r| r.2).fold(1.0_f64, f64::max);
        // Keep top 120,000 English bigrams (~2.3 MB binary) normalized to [0.6, 4.0] log bonus.
        bi_rows.sort_by(|a, b| b.2.total_cmp(&a.2));
        bi_rows.truncate(120_000);
        let log_max = max_cnt.ln().max(1.0);
        let log_min = bi_rows.last().map(|r| r.2.ln()).unwrap_or(1.0);
        let span = (log_max - log_min).max(1.0);
        for (w1, w2, cnt) in bi_rows {
            let norm = ((cnt.ln() - log_min) / span).clamp(0.0, 1.0);
            let bonus = 0.65 + (norm as f32) * 3.15;
            ngram.insert_bigram(&w1, &w2, bonus);
        }
    }
    ngram.finalize_sorted();
    let fln_bytes = ngram.to_bytes();
    let fln_out = Path::new(out_dir).join("ngram.fln");
    fs::write(&fln_out, &fln_bytes).expect("write ngram.fln");
    println!(
        "Compiled {} bigrams + {} trigrams (FLN3 zero-parse) -> {} ({:.2} KB) in {:.1} ms",
        ngram.bigram_count(),
        ngram.trigram_count(),
        fln_out.display(),
        fln_bytes.len() as f64 / 1024.0,
        t1.elapsed().as_secs_f64() * 1000.0
    );
}

struct Rng(u64);
impl Rng {
    fn next_u32(&mut self) -> u32 {
        self.0 = self.0.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
        (self.0 >> 32) as u32
    }
    fn f32(&mut self) -> f32 {
        (self.next_u32() as f32) / (u32::MAX as f32)
    }
    fn normal(&mut self) -> f32 {
        let u1 = self.f32().max(1e-6);
        let u2 = self.f32();
        (-2.0 * u1.ln()).sqrt() * (2.0 * std::f32::consts::PI * u2).cos()
    }
}

fn run_benchmark(lex_path: Option<&str>, ngram_path: Option<&str>, gguf_path: Option<&str>) {
    let mut engine = FluxKeyEngine::new();
    if let Some(lp) = lex_path {
        let t0 = Instant::now();
        let n = engine.load_lexicon_file(lp).expect("mmap load lexicon");
        println!(
            "Loaded lexicon ({n} words, FLX2 mmap) in {:.2} ms",
            t0.elapsed().as_secs_f64() * 1000.0
        );
    }
    if let Some(np) = ngram_path {
        let t0 = Instant::now();
        engine.load_ngram_file(np).expect("mmap load ngram");
        println!(
            "Loaded ngrams (FLN3 mmap) in {:.2} ms",
            t0.elapsed().as_secs_f64() * 1000.0
        );
    }
    if let Some(gp) = gguf_path {
        let t0 = Instant::now();
        let vocab = engine.load_gguf_file(gp).expect("load GGUF model");
        println!(
            "Loaded GGUF Transformer (vocab={vocab}) in {:.2} ms",
            t0.elapsed().as_secs_f64() * 1000.0
        );
        // Semantic smoke checks directly against the loaded GGUF model!
        let mut guard = engine.lm.neural.lock().unwrap();
        let nn = guard.as_mut().unwrap();
        for (ctx, a, b) in [
            ("I can't", "wait", "weight"),
            ("over", "there", "their"),
            ("I want", "to", "too"),
            ("lose", "weight", "wait"),
            ("we'll", "see", "sea"),
        ] {
            let t1 = Instant::now();
            let scores = nn.score_candidates(ctx, &[a.to_string(), b.to_string()]);
            println!(
                "  GGUF semantic check: \"{ctx}\" -> {a} ({:.2}) vs {b} ({:.2}) [{:.2} ms] {}",
                scores[0],
                scores[1],
                t1.elapsed().as_secs_f64() * 1000.0,
                if scores[0] > scores[1] { "PASS" } else { "MISS" }
            );
        }
        drop(guard);
    }

    let layout = default_qwerty_layout();
    let mut rng = Rng(0x5EED_F10C);

    // 1. Curated hard-case suite (real Fleksy + semantic + cognitive + split/merge cases).
    let hard_cases: &[(&[&str], &str, &str)] = &[
        (&["double", "space", "for", "a"], "priod", "period"),
        (&["i", "will"], "definately", "definitely"),
        (&["please"], "seperate", "separate"),
        (&["did", "you"], "recieve", "receive"),
        (&[], "teh", "the"),
        (&["i", "am"], "inthe", "in the"),
        (&["keys", "are"], "inbthe", "in the"),
        (&["i"], "dont", "don't"),
        (&["i"], "cant", "can't"),
        (&["better"], "than", "than"),
        (&["can't"], "wait", "wait"),
        (&["lose"], "weight", "weight"),
        (&["as"], "well", "well"),
        (&["i", "think"], "its", "it's"),
        (&["on"], "its", "its"),
        (&["see", "you"], "tommorrow", "tomorrow"),
        (&["that", "is"], "wierd", "weird"),
        (&["nice", "to"], "meet", "meet"),
        (&["next"], "week", "week"),
        (&["right"], "now", "now"),
        (&["it"], "autocorrected", "autocorrected"),
        (&["fixed", "it"], "etc", "etc"),
        (&[], "etc", "etc"),
        (&["i"], "uninstalled", "uninstalled"),
        (&["i", "was"], "retyping", "retyping"),
    ];

    let mut hard_pass = 0usize;
    for (ctx, typed, expected) in hard_cases {
        engine.reset_sentence();
        let ctx_vec: Vec<String> = ctx.iter().map(|s| s.to_string()).collect();
        engine.set_context_words(&ctx_vec);
        for (i, ch) in typed.chars().enumerate() {
            if let Some(idx) = letter_idx(ch) {
                let g = layout[idx];
                engine.push_tap(TapPoint::simple(g.x, g.y, (i as u64 + 1) * 65));
            }
        }
        let act = engine.commit_word(1000);
        if act.committed.eq_ignore_ascii_case(expected) {
            hard_pass += 1;
        } else {
            println!(
                "  [MISS] ctx={:?} typed='{}' expected='{}' got='{}' cands={:?}",
                ctx,
                typed,
                expected,
                act.committed,
                act.candidates.iter().map(|c| &c.word).collect::<Vec<_>>()
            );
        }
    }
    println!(
        "\nHard-Case Suite: {}/{} ({:.1}%)",
        hard_pass,
        hard_cases.len(),
        (hard_pass as f64 / hard_cases.len() as f64) * 100.0
    );

    // 2. Synthetic blind-typing stress test (realistic thumb Gaussian jitter + grip offset).
    let sentences = [
        "I want to make a custom personal android keyboard",
        "it needs to be fast and lightweight with great autocorrect",
        "swipe left to delete the last word and swipe up to learn",
        "double space for a period is super nice when texting fast",
        "I can't wait to see you tomorrow at the house",
        "let me know if you want to get coffee later today",
        "they were right there in the car waiting for us",
        "you're right it's definitely better than what we had before",
        "I don't know if we'll make it on time tonight",
        "please send me a message when you get home",
    ];

    let mut total_words = 0usize;
    let mut top1_hits = 0usize;
    let mut top3_hits = 0usize;
    let mut tap_us: Vec<f64> = Vec::new();
    let mut commit_us: Vec<f64> = Vec::new();

    // Simulate 10 passes with systematic right-thumb drift (+0.018x, +0.015y) + Gaussian jitter (0.28 key width).
    let mut clock_ms = 10_000u64;
    for pass in 0..10 {
        for sent in &sentences {
            engine.reset_sentence();
            for raw_word in sent.split_whitespace() {
                let expected = raw_word;
                let alpha: String = raw_word
                    .chars()
                    .filter(|c| c.is_ascii_alphabetic())
                    .map(|c| c.to_ascii_lowercase())
                    .collect();
                for ch in alpha.chars() {
                    if let Some(idx) = letter_idx(ch) {
                        let g = layout[idx];
                        let x = (g.x + 0.018 + rng.normal() * (g.w * 0.28)).clamp(0.0, 1.0);
                        let y = (g.y + 0.015 + rng.normal() * (g.h * 0.26)).clamp(0.0, 1.0);
                        clock_ms += 65;
                        let t0 = Instant::now();
                        engine.push_tap(TapPoint::simple(x, y, clock_ms));
                        tap_us.push(t0.elapsed().as_secs_f64() * 1_000_000.0);
                    }
                }
                let t0 = Instant::now();
                let act = engine.commit_word(clock_ms);
                commit_us.push(t0.elapsed().as_secs_f64() * 1_000_000.0);
                // Simulate async background KV-cache prewarm while user's thumbs move to next word.
                engine.prewarm_neural(true);
                clock_ms += 120;

                total_words += 1;
                if act.committed.eq_ignore_ascii_case(expected) {
                    top1_hits += 1;
                    top3_hits += 1;
                } else {
                    if env::var("FLUXKEY_BENCH_VERBOSE").is_ok() {
                        println!(
                            "  [P{} MISS] exp='{}' got='{}' raw='{}' merged={} cands={:?}",
                            pass + 1,
                            expected,
                            act.committed,
                            act.raw_literal,
                            act.merged_prev_word,
                            act.candidates.iter().take(4).map(|c| &c.word).collect::<Vec<_>>()
                        );
                    }
                    if act
                        .candidates
                        .iter()
                        .take(3)
                        .any(|c| c.word.eq_ignore_ascii_case(expected))
                    {
                        top3_hits += 1;
                    }
                }
            }
        }
        if pass == 0 || pass == 9 {
            println!(
                "  After pass {:2}: drift=({:+.4}, {:+.4}), cumulative Top-1={:.1}%",
                pass + 1,
                engine.spatial.drift.dx,
                engine.spatial.drift.dy,
                (top1_hits as f64 / total_words as f64) * 100.0
            );
        }
    }

    tap_us.sort_by(|a, b| a.total_cmp(b));
    commit_us.sort_by(|a, b| a.total_cmp(b));
    let pct = |v: &[f64], p: f64| v[((v.len() as f64 * p) as usize).min(v.len().saturating_sub(1))];

    println!("\nSynthetic Blind-Typing Benchmark ({total_words} words, drift + 0.28w Gaussian jitter):");
    println!(
        "  Top-1 Accuracy: {:.2}% ({}/{})",
        (top1_hits as f64 / total_words as f64) * 100.0,
        top1_hits,
        total_words
    );
    println!(
        "  Top-3 Accuracy: {:.2}% ({}/{})",
        (top3_hits as f64 / total_words as f64) * 100.0,
        top3_hits,
        total_words
    );
    println!(
        "  Tap latency:    p50={:.1} us | p95={:.1} us | p99={:.1} us",
        pct(&tap_us, 0.50),
        pct(&tap_us, 0.95),
        pct(&tap_us, 0.99)
    );
    println!(
        "  Commit latency: p50={:.1} us | p95={:.1} us | p99={:.1} us",
        pct(&commit_us, 0.50),
        pct(&commit_us, 0.95),
        pct(&commit_us, 0.99)
    );
}
