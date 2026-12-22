//! FluxKey Core — Portable, zero-dependency Rust typing intelligence engine.

pub mod brain;
pub mod decoder;
pub mod engine;
pub mod gguf_lm;
pub mod lexicon;
pub mod lm;
pub mod mmap;
pub mod spatial;
pub mod types;

pub use engine::FluxKeyEngine;
pub use types::{AppCategory, Candidate, CommitAction, KeyGaussianDebug, KeyGeom, Posture, TapPoint};

#[cfg(test)]
mod tests {
    use super::*;
    use crate::gguf_lm::GgufTransformerLm;
    use crate::spatial::default_qwerty_layout;
    use crate::types::letter_idx;

    fn tap_word(engine: &mut FluxKeyEngine, word: &str, jitter_x: f32, jitter_y: f32) {
        let layout = default_qwerty_layout();
        for (i, ch) in word.chars().enumerate() {
            if let Some(idx) = letter_idx(ch) {
                let g = layout[idx];
                engine.push_tap(TapPoint::simple(
                    g.x + jitter_x,
                    g.y + jitter_y,
                    (i as u64 + 1) * 70,
                ));
            }
        }
    }

    #[test]
    fn fixes_missing_letter_priod_to_period() {
        let mut engine = FluxKeyEngine::new();
        tap_word(&mut engine, "double", 0.0, 0.0);
        let _ = engine.commit_word(false, false, 500);
        tap_word(&mut engine, "space", 0.0, 0.0);
        let _ = engine.commit_word(false, false, 1000);
        tap_word(&mut engine, "for", 0.0, 0.0);
        let _ = engine.commit_word(false, false, 1500);
        tap_word(&mut engine, "a", 0.0, 0.0);
        let _ = engine.commit_word(false, false, 2000);
        tap_word(&mut engine, "priod", 0.0, 0.0);
        let act = engine.commit_word(false, false, 2500);
        assert_eq!(act.committed, "period", "candidates: {:?}", act.candidates);
    }

    #[test]
    fn fixes_cognitive_misspelling_definately() {
        let mut engine = FluxKeyEngine::new();
        tap_word(&mut engine, "definately", 0.0, 0.0);
        let act = engine.commit_word(false, false, 1000);
        assert_eq!(act.committed, "definitely");
    }

    #[test]
    fn fixes_transposition_teh_and_fat_finger_spatial_miss() {
        let mut engine = FluxKeyEngine::new();
        tap_word(&mut engine, "teh", 0.0, 0.0);
        let act = engine.commit_word(false, false, 1000);
        assert_eq!(act.committed, "the");

        // General non-hardcoded transpositions: `sned`->`send`, `wrod`->`word`, `tiem`->`time`!
        for (typo, expected) in [("sned", "send"), ("wrod", "word"), ("tiem", "time")] {
            engine.reset_sentence();
            tap_word(&mut engine, typo, 0.0, 0.0);
            let a = engine.commit_word(false, false, 1500);
            assert_eq!(a.committed, expected, "transposition {typo} failed: {:?}", a.candidates);
        }

        // Sloppy right-shifted taps near "hello" (shifted right by +0.032)
        engine.reset_sentence();
        tap_word(&mut engine, "hello", 0.032, 0.01);
        let act2 = engine.commit_word(false, false, 2000);
        assert_eq!(act2.committed, "hello");
    }

    #[test]
    fn preserves_all_caps_on_swipe_up_and_supports_symbol_snippets() {
        let mut engine = FluxKeyEngine::new();
        tap_word(&mut engine, "qork", 0.0, 0.0);
        let first = engine.commit_word(false, true, 1000);
        assert_eq!(first.committed, "WORK");
        let rev = engine.revert_and_learn_last().expect("revert all-caps");
        assert_eq!(rev.1, "QORK");

        engine.set_snippet("@@", "david@example.com");
        assert_eq!(
            engine.expand_snippet_trigger("@@").as_deref(),
            Some("david@example.com")
        );
        engine.clear_snippets();
        assert_eq!(engine.expand_snippet_trigger("@@"), None);
    }

    #[test]
    fn autocorrects_common_oov_misspellings_and_never_saves_deleted_partials() {
        let mut engine = FluxKeyEngine::new();
        // OOV misspellings must autocorrect to real dictionary words on Space!
        for (typo, expected) in [("wrld", "world"), ("keybaord", "keyboard"), ("perid", "period")] {
            engine.reset_sentence();
            tap_word(&mut engine, typo, 0.0, 0.0);
            let act = engine.commit_word(false, false, 1000);
            assert_eq!(act.committed, expected, "OOV typo '{typo}' failed: {:?}", act.candidates);
        }

        // Deferred brain learning: deleted/rewritten words must NEVER be saved into session_cache!
        engine.reset_sentence();
        tap_word(&mut engine, "hell", 0.0, 0.0);
        let _ = engine.commit_word(false, false, 2000);
        // User deletes or backspaces into "hell" to rewrite "hello":
        engine.on_word_deleted();
        assert!(
            !engine.brain.session_cache.contains_key("hell"),
            "deleted partial word 'hell' must NOT be saved in PersonalBrain!"
        );

        // Prefix re-attachment: backspacing into "hel|" and typing "lo" produces unified "hello"
        // and syncs preceding context so stale "hell" is NEVER saved as `prev1`!
        engine.seed_prefix("hel", &[], 3000);
        tap_word(&mut engine, "lo", 0.0, 0.0);
        let act = engine.commit_word(false, false, 3200);
        assert_eq!(act.committed, "hello");
        engine.flush_pending_observation();
        assert!(
            !engine.brain.session_cache.contains_key("hell"),
            "aborted prefix 'hell' must not leak into brain"
        );
    }

    #[test]
    fn supervised_calibration_next_word_and_flb3_stats_roundtrip() {
        let mut engine = FluxKeyEngine::new();
        let layout = default_qwerty_layout();
        // Simulate right-shifted supervised calibration on "hello".
        let taps: Vec<TapPoint> = "hello"
            .chars()
            .enumerate()
            .map(|(i, c)| {
                let g = layout[letter_idx(c).unwrap()];
                TapPoint::simple(g.x + 0.02, g.y + 0.01, (i as u64 + 1) * 70)
            })
            .collect();
        let updated = engine.calibrate_word("hello", &taps);
        assert_eq!(updated, 5);
        assert!(engine.spatial.calibrated_key_count() >= 4);

        // High-confidence phrase next-word prediction ("on my" -> "way").
        engine.set_context_words(&["on".into(), "my".into()]);
        assert!(engine.prewarm_neural(false).is_none());
        let pred = engine.prewarm_neural(true);
        assert_eq!(pred.as_ref().map(|x| x.0.as_str()), Some("way"));

        // Explicit one-handed posture hint & best_calibrated_posture reporting.
        let mut oh_engine = FluxKeyEngine::new();
        oh_engine.set_one_handed_mode(1);
        let oh_taps: Vec<TapPoint> = "hello"
            .chars()
            .enumerate()
            .map(|(i, c)| {
                let g = layout[letter_idx(c).unwrap()];
                TapPoint::simple(g.x - 0.01, g.y, (i as u64 + 1) * 180)
            })
            .collect();
        oh_engine.calibrate_word("hello", &oh_taps);
        let oh_blob = oh_engine.save_brain_bytes();
        let mut inspector_eng = FluxKeyEngine::new();
        inspector_eng.load_brain_bytes(&oh_blob).expect("load one-handed FLB3");
        let (_, _, _, _, cal_keys, best_posture) = inspector_eng.inspector_snapshot();
        assert!(cal_keys >= 4);
        assert_eq!(best_posture, Posture::OneHandedLeft);

        // FLB3 lifetime stats & anti-correction removal roundtrip.
        engine.brain.stats.record_commit(5, true, 1000);
        engine.brain.stats.record_commit(4, false, 1800);
        engine.brain.record_anti_correction("qork", "work", None);
        let blob = engine.save_brain_bytes();
        let mut engine2 = FluxKeyEngine::new();
        engine2.load_brain_bytes(&blob).expect("load FLB3");
        assert_eq!(engine2.brain.stats.total_words, 2);
        assert_eq!(engine2.brain.stats.total_autocorrects, 1);
        assert_eq!(engine2.brain.stats.total_chars, 5); // only the timed 2nd word (4 + 1) counts toward WPM!
        assert!(engine2.remove_anti_correction("qork", "work"));
        assert!(!engine2.remove_anti_correction("qork", "work"));
    }

    #[test]
    fn splits_missed_space_and_bottom_row_clip() {
        let mut engine = FluxKeyEngine::new();
        tap_word(&mut engine, "inthe", 0.0, 0.0);
        let act = engine.commit_word(false, false, 1000);
        assert_eq!(act.committed, "in the", "candidates: {:?}", act.candidates);

        tap_word(&mut engine, "inbthe", 0.0, 0.0);
        let act2 = engine.commit_word(false, false, 2000);
        assert_eq!(act2.committed, "in the", "candidates: {:?}", act2.candidates);
    }

    #[test]
    fn semantic_context_disambiguates_contractions_and_retroactive_fix() {
        let mut engine = FluxKeyEngine::new();
        // "we'll see" vs "as well"
        tap_word(&mut engine, "as", 0.0, 0.0);
        let _ = engine.commit_word(false, false, 500);
        tap_word(&mut engine, "well", 0.0, 0.0);
        let a1 = engine.commit_word(false, false, 1000);
        assert_eq!(a1.committed, "well");

        // Retroactive 1-word lookahead: "I want too" -> "go" fixes "too" -> "to"!
        engine.reset_sentence();
        tap_word(&mut engine, "i", 0.0, 0.0);
        let _ = engine.commit_word(true, false, 100);
        tap_word(&mut engine, "want", 0.0, 0.0);
        let _ = engine.commit_word(false, false, 400);
        // Tap slightly closer to "too" (between t-o-o) so "too" initially wins with "to" as candidate #2.
        tap_word(&mut engine, "too", 0.0, 0.0);
        let a_too = engine.commit_word(false, false, 700);
        assert!(a_too.committed == "to" || a_too.committed == "too");
        if a_too.committed == "too" {
            tap_word(&mut engine, "go", 0.0, 0.0);
            let a_go = engine.commit_word(false, false, 1000);
            assert_eq!(a_go.committed, "go");
            assert!(
                a_go.retroactive.as_ref().map(|r| r.new_word.as_str()) == Some("to"),
                "expected retroactive too->to fix, got {:?}",
                a_go.retroactive
            );
        }
    }

    #[test]
    fn swipe_up_learns_and_suppresses_future_bad_autocorrect() {
        let mut engine = FluxKeyEngine::new();
        // Type a brand-new personal slang/name "qork" (adjacent to "work", so it initially autocorrects).
        tap_word(&mut engine, "qork", 0.0, 0.0);
        let first = engine.commit_word(false, false, 1000);
        assert_eq!(first.committed, "work", "expected initial autocorrect qork->work");

        // Swipe Up: revert & learn "qork" forever!
        let rev = engine.revert_and_learn_last().expect("should revert");
        assert_eq!(rev.1, "qork");

        // Type "qork" again — must now commit "qork" with zero friction!
        tap_word(&mut engine, "qork", 0.0, 0.0);
        let second = engine.commit_word(false, false, 2000);
        assert_eq!(second.committed, "qork", "candidates: {:?}", second.candidates);

        // Brain roundtrip serialization preserves learned word & Gaussians.
        let blob = engine.save_brain_bytes();
        let mut engine2 = FluxKeyEngine::new();
        engine2.load_brain_bytes(&blob).expect("brain deserialize");
        tap_word(&mut engine2, "qork", 0.0, 0.0);
        let third = engine2.commit_word(false, false, 3000);
        assert_eq!(third.committed, "qork");
    }

    #[test]
    fn swipe_down_cycles_candidates_in_place() {
        let mut engine = FluxKeyEngine::new();
        tap_word(&mut engine, "teh", 0.0, 0.0);
        let act = engine.commit_word(false, false, 1000);
        assert_eq!(act.committed, "the");
        let swapped = engine.cycle_next_candidate();
        assert!(swapped.is_some());
        let (old_w, new_w) = swapped.unwrap();
        assert_eq!(old_w, "the");
        assert_ne!(new_w, "the");
    }

    #[test]
    fn lexicon_binary_flx1_roundtrip() {
        let lex = lexicon::Lexicon::built_in_minimal();
        let bytes = lex.to_bytes();
        let loaded = lexicon::Lexicon::from_bytes(&bytes).expect("load FLX1");
        assert_eq!(lex.word_count(), loaded.word_count());
        assert_eq!(loaded.lookup_alpha("dont").unwrap().1, "don't");
        assert_eq!(loaded.lookup_alpha("period").unwrap().1, "period");
    }

    #[test]
    fn gguf_v3_minimal_llama_kv_cache_smoke_test() {
        // Construct a tiny valid 1-layer, d=4, vocab=4 F32 GGUF v3 model in memory
        // to prove our pure-Rust GGUF parser + RoPE + GQA + KV-cache forward pass works.
        let mut buf: Vec<u8> = Vec::new();
        buf.extend_from_slice(b"GGUF");
        buf.extend_from_slice(&3u32.to_le_bytes()); // version 3
        let tensor_names = [
            ("token_embd.weight", vec![4u64, 4]),
            ("blk.0.attn_norm.weight", vec![4u64]),
            ("blk.0.attn_q.weight", vec![4u64, 4]),
            ("blk.0.attn_k.weight", vec![4u64, 4]),
            ("blk.0.attn_v.weight", vec![4u64, 4]),
            ("blk.0.attn_output.weight", vec![4u64, 4]),
            ("blk.0.ffn_norm.weight", vec![4u64]),
            ("blk.0.ffn_gate.weight", vec![4u64, 4]),
            ("blk.0.ffn_up.weight", vec![4u64, 4]),
            ("blk.0.ffn_down.weight", vec![4u64, 4]),
            ("output_norm.weight", vec![4u64]),
        ];
        buf.extend_from_slice(&(tensor_names.len() as u64).to_le_bytes());
        buf.extend_from_slice(&7u64.to_le_bytes()); // 7 KV entries

        let push_str = |b: &mut Vec<u8>, s: &str| {
            b.extend_from_slice(&(s.len() as u64).to_le_bytes());
            b.extend_from_slice(s.as_bytes());
        };
        let push_u32_kv = |b: &mut Vec<u8>, k: &str, v: u32| {
            push_str(b, k);
            b.extend_from_slice(&4u32.to_le_bytes());
            b.extend_from_slice(&v.to_le_bytes());
        };

        push_u32_kv(&mut buf, "llama.embedding_length", 4);
        push_u32_kv(&mut buf, "llama.feed_forward_length", 4);
        push_u32_kv(&mut buf, "llama.block_count", 1);
        push_u32_kv(&mut buf, "llama.attention.head_count", 2);
        push_u32_kv(&mut buf, "llama.attention.head_count_kv", 2);
        push_u32_kv(&mut buf, "llama.context_length", 16);

        // tokenizer.ggml.tokens array
        push_str(&mut buf, "tokenizer.ggml.tokens");
        buf.extend_from_slice(&9u32.to_le_bytes()); // array
        buf.extend_from_slice(&8u32.to_le_bytes()); // string elem
        buf.extend_from_slice(&4u64.to_le_bytes());
        for tok in ["<unk>", "<s>", "\u{2581}hello", "\u{2581}world"] {
            push_str(&mut buf, tok);
        }

        // Tensor directory.
        let mut offset = 0u64;
        for (name, dims) in &tensor_names {
            push_str(&mut buf, name);
            buf.extend_from_slice(&(dims.len() as u32).to_le_bytes());
            let mut n = 1u64;
            for &d in dims {
                buf.extend_from_slice(&d.to_le_bytes());
                n *= d;
            }
            buf.extend_from_slice(&0u32.to_le_bytes()); // F32
            buf.extend_from_slice(&offset.to_le_bytes());
            offset += n * 4;
        }
        // Align to 32 bytes.
        while buf.len() % 32 != 0 {
            buf.push(0);
        }
        // Fill tensor weights cleanly (identity-ish positive values).
        let n_floats = (offset / 4) as usize;
        for i in 0..n_floats {
            let v = if i % 5 == 0 { 0.5_f32 } else { 0.05_f32 };
            buf.extend_from_slice(&v.to_le_bytes());
        }

        let mut model = GgufTransformerLm::from_bytes(buf).expect("parse minimal GGUF");
        let scores = model.score_candidates("hello", &["world".into(), "hello".into()]);
        assert_eq!(scores.len(), 2);
        assert!(scores[0].is_finite() && scores[1].is_finite());
    }

    #[test]
    fn apostrophe_words_contractions_and_backtrack_autocorrect_options() {
        let mut engine = FluxKeyEngine::new();
        // 1. Unpunctuated contractions (`dont` -> `don't`, `im` -> `I'm`).
        tap_word(&mut engine, "dont", 0.0, 0.0);
        let a1 = engine.commit_word(false, false, 1000);
        assert_eq!(a1.committed, "don't", "dont must autocorrect to don't");

        tap_word(&mut engine, "im", 0.0, 0.0);
        let a2 = engine.commit_word(false, false, 1500);
        assert_eq!(a2.committed, "I'm", "im must autocorrect to I'm");

        // 2. Explicit mid-word apostrophe (`don` + `'` + `t` -> `don't`, `david` + `'` + `s` -> `David's`).
        tap_word(&mut engine, "don", 0.0, 0.0);
        let (r_ap, _) = engine.push_apostrophe();
        assert_eq!(r_ap, "don'");
        tap_word(&mut engine, "t", 0.0, 0.0);
        let a3 = engine.commit_word(false, false, 2000);
        assert_eq!(a3.committed, "don't");

        tap_word(&mut engine, "david", 0.0, 0.0);
        engine.push_apostrophe();
        tap_word(&mut engine, "s", 0.0, 0.0);
        let a4 = engine.commit_word(true, false, 2500);
        assert_eq!(a4.committed, "David's");

        // Backspace over apostrophe pops only the apostrophe, keeping prefix intact.
        tap_word(&mut engine, "don", 0.0, 0.0);
        engine.push_apostrophe();
        let (after_pop, _) = engine.pop_tap();
        assert_eq!(after_pop, "don");
        engine.clear_current_word();

        // 3. Keep typing ahead, then delete / go back -> saved autocorrect options stay intact!
        engine.reset_sentence();
        tap_word(&mut engine, "teh", 0.0, 0.0);
        let w1 = engine.commit_word(false, false, 3000);
        assert_eq!(w1.committed, "the");
        tap_word(&mut engine, "time", 0.0, 0.0);
        let _ = engine.commit_word(false, false, 3400);
        tap_word(&mut engine, "now", 0.0, 0.0);
        let _ = engine.commit_word(false, false, 3800);

        // Delete "now" and "time" -> "the" is back on top with its saved candidates!
        engine.on_word_deleted();
        engine.on_word_deleted();
        let peek = engine.peek_last_slot().expect("saved slot for 'the' must remain active");
        assert_eq!(peek.0, "the");
        assert!(!peek.3.is_empty());
        let swapped = engine.cycle_next_candidate().expect("Swipe Down must still cycle 'the'");
        assert_eq!(swapped.0, "the");
        assert_ne!(swapped.1, "the");

        // Navigating/backspacing via `set_context_words` preserves ALL matched lattice slots even
        // when `clean_tail` has words preceding `old_lattice[0]` (e.g. second sentence)!
        engine.reset_sentence();
        tap_word(&mut engine, "teh", 0.0, 0.0);
        let _ = engine.commit_word(false, false, 4000);
        tap_word(&mut engine, "car", 0.0, 0.0);
        let _ = engine.commit_word(false, false, 4400);
        // Deleting a non-matching digit token ("123") must NOT pop "car" from lattice!
        engine.on_word_deleted_matching("123");
        assert_eq!(engine.decoder.lattice.last().map(|s| s.committed.as_str()), Some("car"));
        engine.set_context_words(&["Hello".into(), "world".into(), "the".into()]);
        assert_eq!(engine.peek_last_slot().map(|x| x.0), Some("the".to_string()));

        // Explicit apostrophe protection: `your friend's`, `i'm` -> `I'm` (no duplicate!), `dogs'`.
        engine.reset_sentence();
        tap_word(&mut engine, "i", 0.0, 0.0);
        engine.push_apostrophe();
        tap_word(&mut engine, "m", 0.0, 0.0);
        let im_mid = engine.commit_word(false, false, 5000);
        assert_eq!(im_mid.committed, "I'm", "explicit i'm mid-sentence must keep canonical I'm");

        tap_word(&mut engine, "your", 0.0, 0.0);
        let _ = engine.commit_word(false, false, 5200);
        tap_word(&mut engine, "friend", 0.0, 0.0);
        engine.push_apostrophe();
        tap_word(&mut engine, "s", 0.0, 0.0);
        let fr = engine.commit_word(false, false, 5400);
        assert_eq!(fr.committed, "friend's", "explicit possessive must never lose apostrophe");

        tap_word(&mut engine, "dogs", 0.0, 0.0);
        engine.push_apostrophe();
        let dg = engine.commit_word(false, false, 5600);
        assert_eq!(dg.committed, "dogs'", "explicit trailing apostrophe must be preserved");

        // `reset_sentence()` after `.` must keep `revert_and_learn_last()` working!
        tap_word(&mut engine, "qork", 0.0, 0.0);
        let qk = engine.commit_word(false, false, 6000);
        assert_eq!(qk.committed, "work");
        engine.reset_sentence();
        let rev = engine.revert_and_learn_last().expect("Swipe Up after period must revert & learn");
        assert_eq!(rev.1, "qork");
    }

    #[test]
    fn protects_morphological_inflections_and_deliberate_short_words() {
        // Test with a custom lexicon containing `autocorrect` (NOT `autocorrected`) and low-freq `etc`!
        let mut entries: Vec<(&str, f64)> = vec![
            ("the", 20_000_000.0),
            ("it", 9_000_000.0),
            ("its", 3_600_000.0),
            ("is", 11_500_000.0),
            ("and", 14_000_000.0),
            ("fixed", 500_000.0),
            ("autocorrect", 24_000.0),
            ("swipe", 40_000.0),
            ("install", 60_000.0),
            ("type", 120_000.0),
            ("running", 800_000.0),
            ("run", 700_000.0),
            ("stop", 900_000.0),
            ("stopped", 700_000.0),
            ("etc", 3_644.0), // Exact low OpenSubtitles count that previously got mangled into "its"!
        ];
        let lex = lexicon::Lexicon::build_from_entries(entries.drain(..));
        let mut engine = FluxKeyEngine::new();
        engine.lexicon = lex;

        // 1. Morphological inflections NOT in lexicon must stay intact (never stripped to stem!).
        for word in ["autocorrected", "autocorrecting", "swiped", "swiping", "uninstalled", "retyping"] {
            engine.reset_sentence();
            tap_word(&mut engine, word, 0.0, 0.0);
            let act = engine.commit_word(false, false, 1000);
            assert_eq!(
                act.committed, word,
                "morphological word '{word}' was falsely altered: {:?}",
                act.candidates
            );
        }

        // 2. Deliberate low-frequency short word `etc` must NEVER be mangled to `its` or `it's`!
        for ctx in [vec![], vec!["and".to_string()], vec!["fixed".to_string(), "it".to_string()]] {
            engine.reset_sentence();
            engine.set_context_words(&ctx);
            tap_word(&mut engine, "etc", 0.0, 0.0);
            let act = engine.commit_word(false, false, 2000);
            assert_eq!(
                act.committed, "etc",
                "short word 'etc' in ctx {:?} was falsely altered: {:?}",
                ctx, act.candidates
            );
        }

        // 3. CVC spelling typos (`runing`, `stoped`, `cuting`, `siting`) & function-word/contraction
        //    typos (`thes`, `donts`) must NEVER be falsely protected by morphology!
        for word in ["thes", "donts", "cants", "cuting", "siting", "haved", "runing", "stoped"] {
            assert!(
                decoder::morphological_log_prob(word, &engine.lexicon, &engine.brain).is_none(),
                "typo '{word}' must NOT match morphological_log_prob"
            );
        }
        for (typo, expected) in [("runing", "running"), ("stoped", "stopped"), ("thes", "the"), ("donts", "don't")] {
            engine.reset_sentence();
            tap_word(&mut engine, typo, 0.0, 0.0);
            let act = engine.commit_word(false, false, 3000);
            assert_eq!(
                act.committed, expected,
                "typo '{typo}' failed: {:?}",
                act.candidates
            );
        }

        // 4. Detached neural prewarm handle works off the main engine lock!
        engine.set_context_words(&["on".into(), "my".into()]);
        let (ctx, neural_arc) = engine.prewarm_snapshot();
        let pred = lm::HybridLanguageModel::prewarm_and_predict_detached(&neural_arc, &ctx, true);
        assert_eq!(pred.as_ref().map(|x| x.0.as_str()), Some("way"));
    }

    #[test]
    fn spatial_covariance_coarticulation_outlier_gate_and_fln2_roundtrip() {
        let mut engine = FluxKeyEngine::new();
        let p = Posture::TwoThumbPortrait as usize;
        // Anatomical thumb-arc covariance priors: left keys (`q`) negative cov_xy, right keys (`p`) positive.
        let g_q = engine.spatial.gaussians[p][letter_idx('q').unwrap()];
        let g_p = engine.spatial.gaussians[p][letter_idx('p').unwrap()];
        assert!(g_q.cov_xy < 0.0, "left-hand key 'q' should have negative thumb-arc cov_xy");
        assert!(g_p.cov_xy > 0.0, "right-hand key 'p' should have positive thumb-arc cov_xy");

        // Mahalanobis outlier gate: calibrate 'e' with 8 clean taps, then feed an extreme bump —
        // verify the outlier is rejected and mean_x does not drift wildly!
        let e_idx = letter_idx('e').unwrap();
        let base_e = engine.spatial.layout[e_idx];
        for _ in 0..8 {
            engine.spatial.gaussians[p][e_idx].update_online(base_e.x, base_e.y, base_e);
        }
        let samples_before = engine.spatial.gaussians[p][e_idx].samples;
        engine.spatial.gaussians[p][e_idx].update_online(
            base_e.x + base_e.w * 1.15,
            base_e.y + base_e.h * 0.95,
            base_e,
        );
        assert_eq!(
            engine.spatial.gaussians[p][e_idx].samples, samples_before,
            "Mahalanobis outlier gate must reject extreme single-tap bump"
        );

        // Sequential co-articulation: a rapid tap slightly undershooting 'r' toward previous 'e'
        // scores higher with `prev_tap` than without!
        let r_idx = letter_idx('r').unwrap();
        let base_r = engine.spatial.layout[r_idx];
        let prev_e = TapPoint::simple(base_e.x, base_e.y, 100);
        let undershot_r = TapPoint::simple(base_r.x - base_r.w * 0.14, base_r.y, 160);
        let lp_plain = engine.spatial.key_log_prob(undershot_r, r_idx);
        let lp_coart = engine.spatial.key_log_prob_with_prev(undershot_r, r_idx, Some(prev_e));
        assert!(
            lp_coart > lp_plain,
            "co-articulation should reward rapid undershoot toward prev key ({lp_coart} vs {lp_plain})"
        );

        // FLN3 compact zero-parse binary format roundtrip + staged-insert preservation on MmapFln3!
        let mut ng = lm::NgramLm::built_in_conversational();
        ng.insert_bigram("fluxkey", "rocks", 3.9);
        let fln3 = ng.to_bytes();
        assert_eq!(&fln3[0..4], b"FLN3");
        let mut loaded = lm::NgramLm::from_bytes(&fln3).expect("load FLN3");
        assert!(loaded.context_bonus(None, Some("want"), "to") > 3.0);
        assert!((loaded.context_bonus(None, Some("fluxkey"), "rocks") - 3.9).abs() < 2e-3);
        loaded.insert_bigram("staged", "survives", 3.4);
        loaded.insert_trigram("one", "more", "test", 2.8);
        let fln3_rt = loaded.to_bytes();
        let reloaded = lm::NgramLm::from_bytes(&fln3_rt).expect("reload FLN3 with staged");
        assert!((reloaded.context_bonus(None, Some("staged"), "survives") - 3.4).abs() < 2e-3);
        assert!((reloaded.context_bonus(Some("one"), Some("more"), "test") - 2.8).abs() < 1e-4);

        // Decoupled left-thumb / right-thumb Kalmans track opposing horizontal drifts independently!
        let mut sp = spatial::SpatialModel::default();
        sp.posture.current = Posture::TwoThumbPortrait;
        let q_idx = letter_idx('q').unwrap();
        let p_idx = letter_idx('p').unwrap();
        let gq = sp.layout[q_idx];
        let gp = sp.layout[p_idx];
        for step in 0..6u64 {
            // Left thumb drifts right (+0.024), right thumb drifts left (-0.024)!
            let taps = [
                TapPoint::simple(gq.x + 0.024, gq.y, 1000 + step * 300),
                TapPoint::simple(gp.x - 0.024, gp.y, 1060 + step * 300),
            ];
            sp.adapt_accepted_word(&taps, "qp");
        }
        assert!(
            sp.drift_left.dx > 0.008 && sp.drift_right.dx < -0.008,
            "decoupled 2-thumb Kalmans must track opposing drifts: L={:+.4}, R={:+.4}",
            sp.drift_left.dx,
            sp.drift_right.dx
        );

        // IEEE-754 f32 <-> f16 roundtrip accuracy INCLUDING subnormals (`2^-15`, `2^-16`, `2^-20`, `2^-24`)!
        for &v in &[
            0.0_f32, -0.0, 1.0, -3.5, 0.125, 0.0005, 42.25, -120.5,
            2.0_f32.powi(-15), -2.0_f32.powi(-16), 2.0_f32.powi(-20), 2.0_f32.powi(-24),
        ] {
            let h = gguf_lm::f32_to_f16(v);
            let rt = gguf_lm::f16_to_f32(h);
            assert!(
                (rt - v).abs() <= v.abs() * 0.002 + 2.0_f32.powi(-24),
                "f16 roundtrip failed for {v}: h=0x{h:04x}, got {rt}"
            );
        }

        // Engine-level incognito lockout prevents ALL learning (commits, explicit learn, exit-lattice leak)!
        let mut inc_eng = FluxKeyEngine::new();
        inc_eng.set_incognito(true);
        tap_word(&mut inc_eng, "zork", 0.0, 0.0);
        let _ = inc_eng.commit_word(false, false, 100);
        inc_eng.learn_word_explicit("secretpass");
        inc_eng.set_incognito(false);
        assert_eq!(inc_eng.brain.stats.total_words, 0);
        assert!(inc_eng.brain.session_cache.is_empty());
        assert!(inc_eng.brain.char_confusions.is_empty());
        assert!(inc_eng.brain.learned_words.is_empty());
        assert!(inc_eng.decoder.lattice.is_empty() && inc_eng.decoder.sentence_words.is_empty());
    }

    #[test]
    fn astar_trie_heuristics_personal_confusions_bayesian_merge_and_sdot_accuracy() {
        // 1. A* subtree heuristics packed into FLX2 zero-parse 8-byte trie nodes!
        let lex = lexicon::Lexicon::built_in_minimal();
        assert!(lex.max_subtree_lp(0) > -5.0, "root subtree lp should equal max word prior");
        let bytes = lex.to_bytes();
        assert_eq!(&bytes[0..4], b"FLX2");
        let loaded = lexicon::Lexicon::from_bytes(&bytes).expect("FLX2 roundtrip");
        assert!((lex.max_subtree_lp(0) - loaded.max_subtree_lp(0)).abs() < 0.11);

        // 2. General Bayesian space-merge (`week` + `end` -> `weekend`) respects anti-corrections
        //    and never falsely merges 2-letter traps (`is` + `land`) or everyday phrases (`just` + `ice`, `sea` + `son`)!
        let mut entries = vec![
            ("the", 20_000_000.0),
            ("is", 11_500_000.0),
            ("land", 500_000.0),
            ("island", 400_000.0),
            ("week", 900_000.0),
            ("end", 900_000.0),
            ("weekend", 1_600_000.0),
            ("just", 8_000_000.0),
            ("ice", 300_000.0),
            ("justice", 800_000.0),
            ("sea", 300_000.0),
            ("son", 400_000.0),
            ("season", 700_000.0),
            ("hand", 700_000.0),
            ("some", 4_000_000.0),
            ("handsome", 600_000.0),
            ("work", 1_500_000.0),
        ];
        let mut engine = FluxKeyEngine::new();
        engine.set_lexicon(lexicon::Lexicon::build_from_entries(entries.drain(..)));

        tap_word(&mut engine, "week", 0.0, 0.0);
        let _ = engine.commit_word(false, false, 100);
        tap_word(&mut engine, "end", 0.0, 0.0);
        let merged = engine.commit_word(false, false, 300);
        assert!(merged.merged_prev_word && merged.committed == "weekend", "expected merge week+end->weekend, got {:?}", merged);

        // Swipe Up undo on merged compound must record anti-correction and prevent re-merging!
        let rev = engine.revert_and_learn_last().expect("revert merged compound");
        assert_eq!(rev.1, "week end");
        engine.reset_sentence();
        tap_word(&mut engine, "week", 0.0, 0.0);
        let _ = engine.commit_word(false, false, 400);
        tap_word(&mut engine, "end", 0.0, 0.0);
        let suppressed = engine.commit_word(false, false, 500);
        assert!(!suppressed.merged_prev_word && suppressed.committed == "end", "anti-corrected merge must NOT repeat!");

        for (w1, w2) in [("is", "land"), ("just", "ice"), ("sea", "son"), ("hand", "some")] {
            engine.reset_sentence();
            tap_word(&mut engine, w1, 0.0, 0.0);
            let _ = engine.commit_word(false, false, 600);
            tap_word(&mut engine, w2, 0.0, 0.0);
            let nm = engine.commit_word(false, false, 700);
            assert!(!nm.merged_prev_word && nm.committed == w2, "everyday pair '{w1} {w2}' must NOT merge, got {:?}", nm);
        }

        // Mid-word `set_lexicon` swap must safely rebuild active beam without stale `TrieNode` indices!
        engine.reset_sentence();
        tap_word(&mut engine, "wor", 0.0, 0.0);
        engine.set_lexicon(lexicon::Lexicon::built_in_minimal());
        tap_word(&mut engine, "k", 0.0, 0.0);
        let rebuilt = engine.commit_word(false, false, 900);
        assert_eq!(rebuilt.committed, "work");

        // 3. Personal mistype confusion profile learns clean substitutions, ignores transpositions, & roundtrips in FLB4!
        for _ in 0..4 {
            engine.brain.observe_accepted_correction("zork", "work");
            engine.brain.observe_accepted_correction("teh", "the");
        }
        let z_idx = letter_idx('z').unwrap();
        let w_idx = letter_idx('w').unwrap();
        let e_idx = letter_idx('e').unwrap();
        let h_idx = letter_idx('h').unwrap();
        assert!(
            engine.brain.personal_sub_log_prob(z_idx, w_idx).is_some(),
            "personal confusion (z->w) must activate after >= 3 accepted corrections"
        );
        assert!(
            engine.brain.personal_sub_log_prob(e_idx, h_idx).is_none()
                && engine.brain.personal_sub_log_prob(h_idx, e_idx).is_none(),
            "adjacent transpositions (teh->the) must NOT pollute char_confusions!"
        );
        let blob = engine.save_brain_bytes();
        assert_eq!(&blob[0..4], b"FLB4");
        let mut engine2 = FluxKeyEngine::new();
        engine2.load_brain_bytes(&blob).expect("load FLB4");
        assert!(engine2.brain.personal_sub_log_prob(z_idx, w_idx).is_some());

        // 4. ARM64 sdot 4-row blocked Q8_0 matvec numerical verification against exact scalar reference!
        #[cfg(target_arch = "aarch64")]
        if std::arch::is_aarch64_feature_detected!("dotprod") {
            let cols = 64usize;
            let rows = 5usize;
            let row_bytes = (cols / 32) * 34;
            let mut mat = vec![0u8; rows * row_bytes];
            for r in 0..rows {
                for b in 0..(cols / 32) {
                    let off = r * row_bytes + b * 34;
                    // f16 0.25 = 0x3400
                    mat[off] = 0x00;
                    mat[off + 1] = 0x34;
                    for i in 0..32 {
                        mat[off + 2 + i] = (((r * 17 + b * 7 + i * 5) % 120) as i8 - 60) as u8;
                    }
                }
            }
            let x: Vec<f32> = (0..cols).map(|i| ((i as f32) - 31.5) * 0.05).collect();
            let mut xq = vec![0i8; cols];
            let mut xs = vec![0.0_f32; cols / 32];
            let mut out_sdot = vec![0.0_f32; rows];
            gguf_lm::quantize_x_q8_0(&x, &mut xq, &mut xs);
            unsafe {
                gguf_lm::matvec_q8_0_sdot_4x(&mat, row_bytes, cols / 32, &xq, &xs, &mut out_sdot);
            }
            for r in 0..rows {
                let mut ref_sum = 0.0_f32;
                let mut l1_mag = 0.0_f32;
                for b in 0..(cols / 32) {
                    let off = r * row_bytes + b * 34;
                    let d = gguf_lm::f16_to_f32(u16::from_le_bytes([mat[off], mat[off + 1]]));
                    let mut bs = 0.0_f32;
                    for i in 0..32 {
                        let w = mat[off + 2 + i] as i8 as f32;
                        bs += w * x[b * 32 + i];
                        l1_mag += (d * w * x[b * 32 + i]).abs();
                    }
                    ref_sum += d * bs;
                }
                let mut qref_sum = 0.0_f32;
                for b in 0..(cols / 32) {
                    let off = r * row_bytes + b * 34;
                    let d = gguf_lm::f16_to_f32(u16::from_le_bytes([mat[off], mat[off + 1]]));
                    let mut isum = 0i32;
                    for i in 0..32 {
                        isum += (mat[off + 2 + i] as i8 as i32) * (xq[b * 32 + i] as i32);
                    }
                    qref_sum += (d * xs[b]) * (isum as f32);
                }
                assert!(
                    (out_sdot[r] - qref_sum).abs() < 1e-3,
                    "sdot hardware mismatch row {r}: got {}, qref {}",
                    out_sdot[r],
                    qref_sum
                );
                let l1_err = (out_sdot[r] - ref_sum).abs() / l1_mag.max(1.0);
                assert!(
                    l1_err < 0.01,
                    "sdot Q8_0 quantization error too large row {r}: got {}, ref {} (l1_err={l1_err:.5})",
                    out_sdot[r],
                    ref_sum
                );
            }
        }

        // 5. Zero-copy POSIX mmap with non-page-aligned offset survives FD close & rejects EOF overflow!
        #[cfg(all(unix, target_pointer_width = "64"))]
        {
            use std::os::unix::io::AsRawFd;
            let tmp_path = std::env::temp_dir().join("fluxkey_mmap_test.bin");
            let payload: Vec<u8> = (0..20_000usize).map(|i| ((i * 31 + 7) & 0xFF) as u8).collect();
            std::fs::write(&tmp_path, &payload).expect("write mmap test file");
            let mapped = {
                let f = std::fs::File::open(&tmp_path).expect("open mmap test file");
                assert!(
                    crate::mmap::MappedBytes::map_fd_range(f.as_raw_fd(), 17, 25_000).is_err(),
                    "map_fd_range past EOF must return Err instead of risking SIGBUS!"
                );
                crate::mmap::MappedBytes::map_fd_range(f.as_raw_fd(), 17, 17_000)
                    .expect("map_fd_range non-page-aligned")
            };
            // `f` is dropped/closed here; VMA must remain valid and exact.
            assert_eq!(&mapped[..], &payload[17..17_017]);
            drop(mapped);
            let _ = std::fs::remove_file(&tmp_path);
        }
    }
}
