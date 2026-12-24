//! FluxKey Core — Portable, zero-dependency Rust typing intelligence engine.

pub mod brain;
pub mod decoder;
pub mod engine;
pub mod gguf_lm;
pub mod lexicon;
pub mod lm;
pub mod mmap;
pub mod model_worker;
pub mod press;
pub mod shared;
pub mod spatial;
pub mod tap_lm;
mod text_before;
pub mod types;

pub use engine::FluxKeyEngine;
pub use types::{AppCategory, Candidate, CommitAction, KeyGaussianDebug, KeyGeom, LetterCase, Posture, TapPoint};

#[cfg(test)]
mod tests {
    use super::*;
    use crate::gguf_lm::{GgufTransformerLm, Slot};
    use crate::spatial::default_qwerty_layout;
    use crate::types::letter_idx;

    fn tap_word(engine: &mut FluxKeyEngine, word: &str, jitter_x: f32, jitter_y: f32) {
        let layout = default_qwerty_layout();
        for (i, ch) in word.chars().enumerate() {
            if let Some(idx) = letter_idx(ch) {
                let g = layout[idx];
                let case = if ch.is_uppercase() { LetterCase::Shift } else { LetterCase::Lower };
                let tap = TapPoint::simple(g.x + jitter_x, g.y + jitter_y, (i as u64 + 1) * 70);
                engine.push_letter(tap, case);
            }
        }
    }

    #[test]
    fn fixes_missing_letter_priod_to_period() {
        let mut engine = FluxKeyEngine::new();
        tap_word(&mut engine, "double", 0.0, 0.0);
        let _ = engine.commit_word(500);
        tap_word(&mut engine, "space", 0.0, 0.0);
        let _ = engine.commit_word(1000);
        tap_word(&mut engine, "for", 0.0, 0.0);
        let _ = engine.commit_word(1500);
        tap_word(&mut engine, "a", 0.0, 0.0);
        let _ = engine.commit_word(2000);
        tap_word(&mut engine, "priod", 0.0, 0.0);
        let act = engine.commit_word(2500);
        assert_eq!(act.committed, "period", "candidates: {:?}", act.candidates);
    }

    #[test]
    fn fixes_cognitive_misspelling_definately() {
        let mut engine = FluxKeyEngine::new();
        tap_word(&mut engine, "definately", 0.0, 0.0);
        let act = engine.commit_word(1000);
        assert_eq!(act.committed, "definitely");
    }

    #[test]
    fn fixes_transposition_teh_and_fat_finger_spatial_miss() {
        let mut engine = FluxKeyEngine::new();
        tap_word(&mut engine, "teh", 0.0, 0.0);
        let act = engine.commit_word(1000);
        assert_eq!(act.committed, "the");

        // General non-hardcoded transpositions: `sned`->`send`, `wrod`->`word`, `tiem`->`time`!
        for (typo, expected) in [("sned", "send"), ("wrod", "word"), ("tiem", "time")] {
            engine.reset_sentence();
            tap_word(&mut engine, typo, 0.0, 0.0);
            let a = engine.commit_word(1500);
            assert_eq!(a.committed, expected, "transposition {typo} failed: {:?}", a.candidates);
        }

        // Sloppy right-shifted taps near "hello" (shifted right by +0.032)
        engine.reset_sentence();
        tap_word(&mut engine, "hello", 0.032, 0.01);
        let act2 = engine.commit_word(2000);
        assert_eq!(act2.committed, "hello");
    }

    #[test]
    fn preserves_all_caps_on_swipe_up_and_supports_symbol_snippets() {
        let mut engine = FluxKeyEngine::new();
        tap_word(&mut engine, "QORK", 0.0, 0.0);
        let first = engine.commit_word(1000);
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
            let act = engine.commit_word(1000);
            assert_eq!(act.committed, expected, "OOV typo '{typo}' failed: {:?}", act.candidates);
        }

        // Deferred brain learning: deleted/rewritten words must NEVER be saved into session_cache!
        engine.reset_sentence();
        tap_word(&mut engine, "hell", 0.0, 0.0);
        let _ = engine.commit_word(2000);
        // User deletes or backspaces into "hell" to rewrite "hello":
        engine.on_word_deleted();
        assert!(
            !engine.brain.session_cache.contains_key("hell"),
            "deleted partial word 'hell' must NOT be saved in PersonalBrain!"
        );

        // Prefix re-attachment: backspacing into "hel|" and typing "lo" produces unified "hello"
        // and syncs preceding context so stale "hell" is NEVER saved as `prev1`!
        engine.seed_prefix("hel", "", 3000);
        tap_word(&mut engine, "lo", 0.0, 0.0);
        let act = engine.commit_word(3200);
        assert_eq!(act.committed, "hello");
        engine.flush_pending_observation();
        assert!(
            !engine.brain.session_cache.contains_key("hell"),
            "aborted prefix 'hell' must not leak into brain"
        );
    }

    #[test]
    fn supervised_calibration_and_stats_roundtrip() {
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
        inspector_eng.load_brain_bytes(&oh_blob).expect("load one-handed");
        let (_, _, cal_keys, best_posture) = inspector_eng.inspector_snapshot();
        assert!(cal_keys >= 4);
        assert_eq!(best_posture, Posture::OneHandedLeft);

        // Lifetime stats & anti-correction removal roundtrip.
        engine.brain.stats.record_commit(5, true, 1000);
        engine.brain.stats.record_commit(4, false, 1800);
        engine.brain.record_anti_correction("qork", "work", None);
        let blob = engine.save_brain_bytes();
        let mut engine2 = FluxKeyEngine::new();
        engine2.load_brain_bytes(&blob).unwrap();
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
        let act = engine.commit_word(1000);
        assert_eq!(act.committed, "in the", "candidates: {:?}", act.candidates);

        tap_word(&mut engine, "inbthe", 0.0, 0.0);
        let act2 = engine.commit_word(2000);
        assert_eq!(act2.committed, "in the", "candidates: {:?}", act2.candidates);
    }

    #[test]
    fn semantic_context_disambiguates_contractions_and_retroactive_fix() {
        let mut engine = FluxKeyEngine::new();
        // "we'll see" vs "as well"
        tap_word(&mut engine, "as", 0.0, 0.0);
        let _ = engine.commit_word(500);
        tap_word(&mut engine, "well", 0.0, 0.0);
        let a1 = engine.commit_word(1000);
        assert_eq!(a1.committed, "well");

        // Retroactive 1-word lookahead: "I want too" -> "go" fixes "too" -> "to"!
        engine.reset_sentence();
        tap_word(&mut engine, "I", 0.0, 0.0);
        let _ = engine.commit_word(100);
        tap_word(&mut engine, "want", 0.0, 0.0);
        let _ = engine.commit_word(400);
        // Tap slightly closer to "too" (between t-o-o) so "too" initially wins with "to" as candidate #2.
        tap_word(&mut engine, "too", 0.0, 0.0);
        let a_too = engine.commit_word(700);
        assert!(a_too.committed == "to" || a_too.committed == "too");
        if a_too.committed == "too" {
            tap_word(&mut engine, "go", 0.0, 0.0);
            let a_go = engine.commit_word(1000);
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
        let first = engine.commit_word(1000);
        assert_eq!(first.committed, "work", "expected initial autocorrect qork->work");

        // Swipe Up: revert & learn "qork" forever!
        let rev = engine.revert_and_learn_last().expect("should revert");
        assert_eq!(rev.1, "qork");

        // Type "qork" again — must now commit "qork" with zero friction!
        tap_word(&mut engine, "qork", 0.0, 0.0);
        let second = engine.commit_word(2000);
        assert_eq!(second.committed, "qork", "candidates: {:?}", second.candidates);

        // Brain roundtrip serialization preserves learned word & Gaussians.
        let blob = engine.save_brain_bytes();
        let mut engine2 = FluxKeyEngine::new();
        engine2.load_brain_bytes(&blob).expect("brain deserialize");
        tap_word(&mut engine2, "qork", 0.0, 0.0);
        let third = engine2.commit_word(3000);
        assert_eq!(third.committed, "qork");
    }

    #[test]
    fn swipe_down_cycles_candidates_in_place() {
        let mut engine = FluxKeyEngine::new();
        tap_word(&mut engine, "teh", 0.0, 0.0);
        let act = engine.commit_word(1000);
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

    /// A tiny valid 1-layer, d=4, vocab=4 F32 GGUF v3 model.
    /// Random weights and a few words, but with everything `TapDecoder` needs.
    pub(crate) fn tiny_tap_model() -> crate::tap_lm::TapDecoder {
        let lm = GgufTransformerLm::from_bytes(include_bytes!("../tests/data/tap_tiny_q8.bin").to_vec());
        crate::tap_lm::TapDecoder::new(lm.expect("a good file")).expect("a tap model")
    }

    pub(crate) fn tiny_gguf() -> Vec<u8> {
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
        buf
    }

    #[test]
    fn gguf_v3_minimal_llama_kv_cache_smoke_test() {
        // Proves our pure-Rust GGUF parser + RoPE + GQA + KV-cache forward pass works.
        let mut model = GgufTransformerLm::from_bytes(tiny_gguf()).expect("parse minimal GGUF");
        let mut logits = vec![0.0; model.n_logits()];
        model.sync_slots(&[Slot::Token(1), Slot::Token(2)], true, &|| false).unwrap();
        assert!(model.logits_into(&mut logits) && logits.iter().all(|v| v.is_finite()));
        let whole = logits.clone();
        // The same in two steps.
        model.truncate_slots(0);
        model.sync_slots(&[Slot::Token(1)], false, &|| false).unwrap();
        model.sync_slots(&[Slot::Token(1), Slot::Token(2)], true, &|| false).unwrap();
        assert!(model.logits_into(&mut logits));
        assert_eq!(logits, whole);
    }

    #[test]
    fn apostrophe_words_contractions_and_backtrack_autocorrect_options() {
        let mut engine = FluxKeyEngine::new();
        // 1. Unpunctuated contractions (`dont` -> `don't`, `im` -> `I'm`).
        tap_word(&mut engine, "dont", 0.0, 0.0);
        let a1 = engine.commit_word(1000);
        assert_eq!(a1.committed, "don't", "dont must autocorrect to don't");

        tap_word(&mut engine, "im", 0.0, 0.0);
        let a2 = engine.commit_word(1500);
        assert_eq!(a2.committed, "I'm", "im must autocorrect to I'm");

        // 2. Explicit mid-word apostrophe (`don` + `'` + `t` -> `don't`, `david` + `'` + `s` -> `David's`).
        tap_word(&mut engine, "don", 0.0, 0.0);
        let (r_ap, _) = engine.push_apostrophe();
        assert_eq!(r_ap, "don'");
        tap_word(&mut engine, "t", 0.0, 0.0);
        let a3 = engine.commit_word(2000);
        assert_eq!(a3.committed, "don't");

        tap_word(&mut engine, "David", 0.0, 0.0);
        engine.push_apostrophe();
        tap_word(&mut engine, "s", 0.0, 0.0);
        let a4 = engine.commit_word(2500);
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
        let w1 = engine.commit_word(3000);
        assert_eq!(w1.committed, "the");
        tap_word(&mut engine, "time", 0.0, 0.0);
        let _ = engine.commit_word(3400);
        tap_word(&mut engine, "now", 0.0, 0.0);
        let _ = engine.commit_word(3800);

        // Delete "now" and "time" -> "the" is back on top with its saved candidates!
        engine.on_word_deleted();
        engine.on_word_deleted();
        let peek = engine.peek_last_slot().expect("saved slot for 'the' must remain active");
        assert_eq!(peek.word, "the");
        assert!(!peek.alts.is_empty());
        let swapped = engine.cycle_next_candidate().expect("Swipe Down must still cycle 'the'");
        assert_eq!(swapped.0, "the");
        assert_ne!(swapped.1, "the");

        // Navigating/backspacing via `set_context_words` preserves ALL matched lattice slots even
        // when `clean_tail` has words preceding `old_lattice[0]` (e.g. second sentence)!
        engine.reset_sentence();
        tap_word(&mut engine, "teh", 0.0, 0.0);
        let _ = engine.commit_word(4000);
        tap_word(&mut engine, "car", 0.0, 0.0);
        let _ = engine.commit_word(4400);
        // Deleting a non-matching digit token ("123") must NOT pop "car" from lattice!
        engine.on_word_deleted_matching("123");
        assert_eq!(engine.decoder.lattice.last().map(|s| s.committed.as_str()), Some("car"));
        engine.set_context_words(&["Hello".into(), "world".into(), "the".into()]);
        assert_eq!(engine.peek_last_slot().map(|x| x.word), Some("the".to_string()));

        // Explicit apostrophe protection: `your friend's`, `i'm` -> `I'm` (no duplicate!), `dogs'`.
        engine.reset_sentence();
        tap_word(&mut engine, "i", 0.0, 0.0);
        engine.push_apostrophe();
        tap_word(&mut engine, "m", 0.0, 0.0);
        let im_mid = engine.commit_word(5000);
        assert_eq!(im_mid.committed, "I'm", "explicit i'm mid-sentence must keep canonical I'm");

        tap_word(&mut engine, "your", 0.0, 0.0);
        let _ = engine.commit_word(5200);
        tap_word(&mut engine, "friend", 0.0, 0.0);
        engine.push_apostrophe();
        tap_word(&mut engine, "s", 0.0, 0.0);
        let fr = engine.commit_word(5400);
        assert_eq!(fr.committed, "friend's", "explicit possessive must never lose apostrophe");

        tap_word(&mut engine, "dogs", 0.0, 0.0);
        engine.push_apostrophe();
        let dg = engine.commit_word(5600);
        assert_eq!(dg.committed, "dogs'", "explicit trailing apostrophe must be preserved");

        // `reset_sentence()` after `.` must keep `revert_and_learn_last()` working!
        tap_word(&mut engine, "qork", 0.0, 0.0);
        let qk = engine.commit_word(6000);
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
            let act = engine.commit_word(1000);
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
            let act = engine.commit_word(2000);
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
            let act = engine.commit_word(3000);
            assert_eq!(
                act.committed, expected,
                "typo '{typo}' failed: {:?}",
                act.candidates
            );
        }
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
        let _ = inc_eng.commit_word(100);
        inc_eng.learn_word_explicit("secretpass");
        inc_eng.set_incognito(false);
        assert_eq!(inc_eng.brain.stats.total_words, 0);
        assert!(inc_eng.brain.session_cache.is_empty());
        assert!(inc_eng.brain.learned_words.is_empty());
        assert!(inc_eng.decoder.lattice.is_empty() && inc_eng.decoder.sentence_words.is_empty());
    }

    #[test]
    fn astar_trie_heuristics_bayesian_merge_and_sdot_accuracy() {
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
        let _ = engine.commit_word(100);
        tap_word(&mut engine, "end", 0.0, 0.0);
        let merged = engine.commit_word(300);
        assert!(merged.merged_prev_word && merged.committed == "weekend", "expected merge week+end->weekend, got {:?}", merged);

        // Swipe Up undo on merged compound must record anti-correction and prevent re-merging!
        let rev = engine.revert_and_learn_last().expect("revert merged compound");
        assert_eq!(rev.1, "week end");
        engine.reset_sentence();
        tap_word(&mut engine, "week", 0.0, 0.0);
        let _ = engine.commit_word(400);
        tap_word(&mut engine, "end", 0.0, 0.0);
        let suppressed = engine.commit_word(500);
        assert!(!suppressed.merged_prev_word && suppressed.committed == "end", "anti-corrected merge must NOT repeat!");

        for (w1, w2) in [("is", "land"), ("just", "ice"), ("sea", "son"), ("hand", "some")] {
            engine.reset_sentence();
            tap_word(&mut engine, w1, 0.0, 0.0);
            let _ = engine.commit_word(600);
            tap_word(&mut engine, w2, 0.0, 0.0);
            let nm = engine.commit_word(700);
            assert!(!nm.merged_prev_word && nm.committed == w2, "everyday pair '{w1} {w2}' must NOT merge, got {:?}", nm);
        }

        // Mid-word `set_lexicon` swap must safely rebuild active beam without stale `TrieNode` indices!
        engine.reset_sentence();
        tap_word(&mut engine, "wor", 0.0, 0.0);
        engine.set_lexicon(lexicon::Lexicon::built_in_minimal());
        tap_word(&mut engine, "k", 0.0, 0.0);
        let rebuilt = engine.commit_word(900);
        assert_eq!(rebuilt.committed, "work");

        // 3. ARM64 sdot 4-row blocked Q8_0 matvec numerical verification against exact scalar reference!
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

/// Hostile input, crash recovery and persistence guarantees.
#[cfg(test)]
mod reliability_tests {
    use super::*;
    use crate::brain::crc32;
    use crate::gguf_lm::{GgufTransformerLm, Slot};
    use crate::lexicon::Lexicon;
    use crate::lm::NgramLm;
    use crate::spatial::default_qwerty_layout;
    use crate::model_worker::{Inline, When};
    use crate::tests::{tiny_gguf, tiny_tap_model};

    /// SplitMix64, so every run replays the same cases.
    struct Rng(u64);

    impl Rng {
        fn next(&mut self) -> u64 {
            self.0 = self.0.wrapping_add(0x9E37_79B9_7F4A_7C15);
            let mut z = self.0;
            z = (z ^ (z >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
            z = (z ^ (z >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
            z ^ (z >> 31)
        }
        fn below(&mut self, n: usize) -> usize {
            (self.next() % n as u64) as usize
        }
        fn pick<T: Copy>(&mut self, items: &[T]) -> T {
            items[self.below(items.len())]
        }
        fn unit(&mut self) -> f32 {
            (self.next() >> 40) as f32 / (1u64 << 24) as f32
        }
    }

    /// Flip bits, overwrite 32-bit fields with extreme values, and sometimes truncate.
    fn corrupt(rng: &mut Rng, good: &[u8]) -> Vec<u8> {
        let mut bad = good.to_vec();
        for _ in 0..1 + rng.below(4) {
            let at = rng.below(bad.len());
            if rng.below(3) == 0 {
                let v = rng.pick(&[u32::MAX, 0x7FFF_FFFF, 0x7F80_0000, 0x7FC0_0000, 0x0100_0000, 0]);
                for (b, v) in bad[at..].iter_mut().zip(v.to_le_bytes()) {
                    *b = v;
                }
            } else {
                bad[at] ^= 1 << rng.below(8);
            }
        }
        if rng.below(4) == 0 {
            bad.truncate(rng.below(bad.len()));
        }
        bad
    }

    fn type_word(engine: &mut FluxKeyEngine, word: &str) {
        let layout = default_qwerty_layout();
        for (i, b) in word.bytes().enumerate() {
            let g = layout[(b - b'a') as usize];
            engine.push_tap(TapPoint::simple(g.x + 0.01, g.y, (i as u64 + 1) * 70));
        }
    }

    /// An engine with something in every section of the brain file.
    fn trained_engine() -> FluxKeyEngine {
        let mut e = FluxKeyEngine::new();
        for (i, w) in ["the", "world", "is", "good", "the", "world"].iter().enumerate() {
            type_word(&mut e, w);
            e.commit_word(1000 * (i as u64 + 1));
        }
        e.flush_pending_observation();
        e.learn_word_explicit("McFluxy");
        e.brain.record_anti_correction("qork", "work", Some("the"));
        e.set_snippet("omw", "on my way \u{1F697}");
        e.brain.observe_unknown_kept("Kaia", true, false);
        e.brain.observe_unknown_replaced("kaua");
        e
    }

    /// Everything a brain load may change, in a comparable order-independent form.
    fn state(e: &FluxKeyEngine) -> String {
        fn sorted<T: std::fmt::Debug>(items: impl Iterator<Item = T>) -> Vec<String> {
            let mut v: Vec<String> = items.map(|i| format!("{i:?}")).collect();
            v.sort();
            v
        }
        let b = &e.brain;
        let sections = [
            sorted(b.learned_words.iter()),
            sorted(b.unknown_words.iter()),
            sorted(b.bigrams.iter()),
            sorted(b.trigrams.iter()),
            sorted(b.anti_corrections.iter()),
            sorted(b.app_word_counts.iter().enumerate().flat_map(|(c, m)| m.iter().map(move |kv| (c, kv)))),
            sorted(b.snippets.iter()),
        ];
        let mut stats = b.stats.clone();
        stats.last_commit_ms = 0; // session-only, not stored
        // Stored means are offsets from the key centre, so a reload may differ in the last bit.
        let g: Vec<String> = e.spatial.gaussians.iter().flatten().map(|g| {
            format!("{:.5} {:.5} {:.6} {:.6} {:.6} {}", g.mean_x, g.mean_y, g.var_x, g.var_y, g.cov_xy, g.samples)
        }).collect();
        format!("{sections:?} {stats:?} {g:?}")
    }

    fn assert_spatial_is_finite(e: &FluxKeyEngine) {
        for g in e.spatial.gaussians.iter().flatten() {
            assert!([g.mean_x, g.mean_y, g.var_x, g.var_y, g.cov_xy].iter().all(|v| v.is_finite()), "{g:?}");
        }
    }

    /// Make the checksum fit the contents again.
    fn resign(file: &mut [u8]) {
        let end = file.len() - 4;
        let crc = crc32(&file[..end]);
        file[end..].copy_from_slice(&crc.to_le_bytes());
    }

    #[test]
    fn brain_roundtrips() {
        assert_eq!(crc32(b"123456789"), 0xCBF4_3926); // published CRC-32 check value

        let mut e = trained_engine();
        assert!(!e.brain.trigrams.is_empty() && e.brain.stats.total_words == 6 && e.brain.unknown_words.len() == 2);
        let mut file = e.save_brain_bytes();
        let mut fresh = FluxKeyEngine::new();
        fresh.load_brain_bytes(&file).unwrap();
        assert_eq!(state(&fresh), state(&e));

        file[..4].copy_from_slice(b"FLB6");
        resign(&mut file);
        assert!(fresh.load_brain_bytes(&file).is_err(), "another format");
    }

    /// Written by version 1.10.1: a thumb that lands to the right, `Tadhg`, `kubectl` and `eBay` learned from use,
    /// `Pallav`, `inthe` and `qork` taught, a snippet, and corrections turned down with Swipe Up (`inthe`), by
    /// separating merged words (`week end`) and only by swiping down past them (`goimg`, `thr`).
    #[test]
    fn a_brain_from_before_the_update_keeps_what_was_learned() {
        let file = include_bytes!("../tests/data/brain_flb7.flb");
        let mut e = FluxKeyEngine::new();
        e.load_brain_bytes(file).unwrap();
        let mut words: Vec<(&str, u32, bool)> =
            e.brain.learned_words.values().map(|w| (w.canonical.as_str(), w.count, w.pinned)).collect();
        words.sort();
        let taught = [("Pallav", 3, true), ("Tadhg", 2, false), ("eBay", 2, false), ("inthe", 4, true)];
        assert_eq!(words, [&taught[..], &[("kubectl", 2, false), ("qork", 4, true)]].concat());
        assert_eq!(e.brain.unknown_words.len(), 3);
        assert_eq!(e.expand_snippet_trigger("omw").as_deref(), Some("on my way"));
        assert_eq!((e.brain.stats.total_words, e.brain.stats.total_reverts), (258, 1));
        assert!(!e.brain.bigrams.is_empty() && !e.brain.trigrams.is_empty());

        // The touch calibration, bit for bit where it is stored as it is.
        let stored = |at: usize| f32::from_le_bytes(file[at..at + 4].try_into().unwrap());
        let mut calibrated = 0;
        for (i, g) in e.spatial.gaussians.iter().flatten().enumerate() {
            let at = 4 + i * 24;
            assert_eq!(g.samples, u32::from_le_bytes(file[at + 20..at + 24].try_into().unwrap()));
            if g.samples > 0 {
                calibrated += 1;
                assert!((g.mean_x - e.spatial.layout[i % 26].x - stored(at)).abs() < 1e-6);
                assert_eq!((g.var_x, g.var_y, g.cov_xy), (stored(at + 8), stored(at + 12), stored(at + 16)));
            }
        }
        assert!(calibrated >= 26, "{calibrated}");

        let banned = |raw: &str, word: &str| e.brain.is_anti_corrected(raw, word, None);
        assert!(banned("inthe", "in the") && banned("week end", "weekend"));
        assert!(!banned("goimg", "going") && !banned("thr", "the"), "cannot be told apart from looking around");

        // It is saved in the new format, which loses nothing more.
        let saved = e.save_brain_bytes();
        assert_eq!(&saved[..4], b"FLB8");
        let mut again = FluxKeyEngine::new();
        again.load_brain_bytes(&saved).unwrap();
        assert_eq!(state(&again), state(&e));
        for len in 0..file.len() {
            assert!(again.load_brain_bytes(&file[..len]).is_err(), "accepted {len} bytes");
        }
    }

    #[test]
    fn rejected_brain_files_change_nothing() {
        let file = trained_engine().save_brain_bytes();

        let mut live = FluxKeyEngine::new();
        live.learn_word_explicit("Keepme");
        type_word(&mut live, "hello");
        live.commit_word(500);
        let before = state(&live);

        for len in 0..file.len() {
            assert!(live.load_brain_bytes(&file[..len]).is_err(), "accepted {len} of {} bytes", file.len());
        }
        // Any single flipped bit is caught.
        let mut rng = Rng(1);
        let header_bits = 0..32;
        let random_bits: Vec<usize> = (0..1500).map(|_| rng.below(file.len() * 8)).collect();
        for bit in header_bits.chain(random_bits) {
            let mut bad = file.clone();
            bad[bit / 8] ^= 1 << (bit % 8);
            assert!(live.load_brain_bytes(&bad).is_err(), "accepted flipped bit {bit}");
        }
        assert_eq!(state(&live), before);
    }

    #[test]
    fn corrupt_brain_contents_never_panic_or_leak_into_a_live_engine() {
        let file = trained_engine().save_brain_bytes();
        let mut rng = Rng(2);
        let mut live = FluxKeyEngine::new();
        let mut before = state(&live);
        let (mut accepted, mut rejected) = (0, 0);
        for _ in 0..600 {
            // With a recomputed checksum the damage reaches the section parser.
            let mut bad = corrupt(&mut rng, &file);
            if bad.len() >= 8 {
                bad[..4].copy_from_slice(&file[..4]);
                resign(&mut bad);
            }
            if live.load_brain_bytes(&bad).is_err() {
                rejected += 1;
                continue;
            }
            accepted += 1;
            assert_spatial_is_finite(&live);
            if accepted % 10 == 0 {
                type_word(&mut live, "wrold");
                assert!(!live.commit_word(1000).committed.is_empty());
                live.reset_sentence();
                let saved = live.save_brain_bytes();
                FluxKeyEngine::new().load_brain_bytes(&saved).expect("re-saved brain must load");
            }
            before = state(&live);
        }
        assert_eq!(state(&live), before);
        assert!(accepted > 50 && rejected > 50, "accepted {accepted}, rejected {rejected}");
    }

    #[test]
    fn oversize_strings_do_not_make_the_saved_brain_unreadable() {
        let mut e = trained_engine();
        e.set_snippet("huge", &"x".repeat(70_000));
        let blob = e.save_brain_bytes();
        let mut fresh = FluxKeyEngine::new();
        fresh.load_brain_bytes(&blob).unwrap();
        assert!(fresh.expand_snippet_trigger("huge").is_none());
        assert!(fresh.expand_snippet_trigger("omw").is_some());
        assert!(fresh.brain.learned_words.contains_key("mcfluxy"));
    }

    #[test]
    fn the_inspector_lists_everything() {
        let mut e = FluxKeyEngine::new();
        let name = |i: usize| format!("w{}{}", (b'a' + (i / 26) as u8) as char, (b'a' + (i % 26) as u8) as char);
        for i in 0..300 {
            e.learn_word_explicit(&name(i));
            e.brain.record_anti_correction(&name(i), "work", None);
        }
        let (learned, anti, ..) = e.inspector_snapshot();
        assert_eq!((learned.len(), anti.len()), (300, 300));
    }

    #[test]
    fn brain_stays_unsaved_until_the_write_is_confirmed() {
        let mut e = FluxKeyEngine::new();
        assert!(!e.brain_needs_save());
        e.learn_word_explicit("One");
        let first = e.save_brain_bytes();
        assert!(e.brain_needs_save(), "the write may still fail");
        e.learn_word_explicit("Two");
        let second = e.save_brain_bytes();
        e.confirm_brain_saved(&first);
        assert!(e.brain_needs_save(), "the newer snapshot is not on disk yet");
        e.confirm_brain_saved(&second);
        assert!(!e.brain_needs_save());
        e.learn_word_explicit("Three");
        assert!(e.brain_needs_save());
    }

    #[test]
    fn bad_layouts_and_taps_cannot_break_the_spatial_model() {
        let mut e = FluxKeyEngine::new();
        let key = |x: f32, w: f32| KeyGeom { ch: 'h', x, y: 0.5, w, h: 0.33 };
        e.set_key_layout(&[key(f32::NAN, 0.1), key(0.5, 0.0), key(0.5, -1.0), key(0.5, f32::INFINITY)]);
        for bad in [f32::NAN, f32::INFINITY, f32::NEG_INFINITY] {
            e.push_tap(TapPoint::simple(bad, 0.5, 10));
            assert_eq!(e.calibrate_word("h", &[TapPoint::simple(0.5, bad, 10)]), 0);
        }
        assert!(!e.has_active_word());
        assert_spatial_is_finite(&e);
        type_word(&mut e, "hello");
        assert_eq!(e.commit_word(500).committed, "hello");
    }

    #[test]
    fn random_engine_operations_never_panic() {
        const WORDS: &[&str] = &["the", "teh", "wrold", "dont", "inthe", "qz", "hello", "a", "definately"];
        const TEXT: &[&str] = &["", " ", "don't", "I", "caf\u{e9}", "\u{1F600}", "ALLCAPS", "x'y'z", "in the", "\t"];
        const ODD: &[f32] = &[f32::NAN, f32::INFINITY, f32::MIN, f32::MAX, -0.0, 1e-40];
        const TIMES: &[u64] = &[0, 1, u64::MAX, 1 << 40];
        for seed in 0..12 {
            let mut rng = Rng(seed);
            let mut e = FluxKeyEngine::new();
            if seed % 4 == 0 {
                let when = if seed == 0 { When::EachTap } else { When::AtCommit };
                e.use_model_in_place(tiny_tap_model(), Inline { when, ..Inline::default() });
            }
            let mut now = 1u64;
            for _ in 0..250 {
                now += rng.below(400) as u64;
                let t = if rng.below(20) == 0 { rng.pick(TIMES) } else { now };
                let text = rng.pick(TEXT);
                match rng.below(29) {
                    26 => {
                        let key = rng.pick(&['a', 'e', 't', 'z', 'Q', '1', '\0', '\u{1F600}']);
                        let case = rng.pick(&[LetterCase::Lower, LetterCase::Auto, LetterCase::Shift]);
                        e.push_press(key, t, case, rng.below(3) > 0);
                    }
                    27 => {
                        for c in rng.pick(WORDS).chars() {
                            now += rng.below(150) as u64;
                            e.push_press(c, now, LetterCase::Lower, false);
                        }
                    }
                    28 => match rng.below(2) {
                        0 => drop(e.commit_word_on_enter(t)),
                        _ => drop(e.take_back_previous()),
                    },
                    0..=5 => type_word(&mut e, rng.pick(WORDS)),
                    6..=9 => {
                        e.commit_word(t);
                    }
                    10 => {
                        let (x, y) = (rng.unit() * 1.4 - 0.2, rng.pick(ODD));
                        let mut tap = TapPoint::simple(x, y, t);
                        tap.orientation = rng.pick(ODD);
                        e.push_tap(tap);
                    }
                    11 => {
                        let (x, y) = (rng.unit() * 1.4 - 0.2, rng.unit() * 1.4 - 0.2);
                        let case = rng.pick(&[LetterCase::Lower, LetterCase::Auto, LetterCase::Shift]);
                        e.push_letter(TapPoint::simple(x, y, t), case);
                    }
                    12 => drop(e.pop_tap()),
                    13 => drop(e.push_apostrophe()),
                    14 => drop(e.cycle_next_candidate()),
                    15 => drop(e.revert_and_learn_last()),
                    16 => e.on_word_deleted_matching(text),
                    17 => e.on_word_restored(text),
                    18 => {
                        let before: String = (0..rng.below(40)).map(|_| rng.pick(TEXT)).collect();
                        if rng.below(2) == 0 {
                            e.seed_prefix(text, &before, t);
                        } else {
                            e.on_char_deleted(&format!("{before}{text}"));
                        }
                    }
                    19 => {
                        e.learn_word_explicit(text);
                        e.set_snippet(text, rng.pick(TEXT));
                    }
                    20 => {
                        let mut layout = default_qwerty_layout();
                        let k = rng.below(26);
                        layout[k].w = rng.pick(ODD);
                        layout[k].x += rng.unit() * 0.1;
                        e.set_key_layout(&layout);
                    }
                    21 => {
                        e.set_one_handed_mode(rng.below(4) as u8);
                        e.set_landscape(rng.below(3) == 0);
                    }
                    22 => e.set_incognito(rng.below(2) == 0),
                    23 => {
                        let blob = e.save_brain_bytes();
                        e.load_brain_bytes(&blob).expect("own brain must load");
                    }
                    24 => {
                        e.note_text_before(text, rng.below(2) == 0);
                        e.reset_sentence();
                    }
                    _ => e.recover_after_panic(),
                }
                e.peek_last_slot();
            }
            assert_spatial_is_finite(&e);
            e.recover_after_panic();
            e.set_incognito(false);
            type_word(&mut e, "hello");
            assert!(!e.commit_word(now).committed.is_empty());
        }
    }

    /// The `FLX1` layout, which the current writer no longer produces.
    fn flx1_bytes(lex: &Lexicon) -> Vec<u8> {
        let mut out = b"FLX1".to_vec();
        for n in [lex.node_count(), lex.word_count(), lex.variants.len()] {
            out.extend((n as u32).to_le_bytes());
        }
        for i in 0..lex.node_count() {
            let n = lex.node(i);
            out.extend([n.ch, n.flags, n.num_children, n.max_subtree_q]);
            out.extend(n.word_id.to_le_bytes());
            out.extend(n.first_child.to_le_bytes());
        }
        let put = |out: &mut Vec<u8>, w: &str, lp: f32| {
            out.push(w.len() as u8);
            out.extend(w.as_bytes());
            out.extend(lp.to_le_bytes());
        };
        for w in 0..lex.word_count() {
            put(&mut out, lex.word(w), lex.word_lp(w));
        }
        for (k, list) in &lex.variants {
            out.push(k.len() as u8);
            out.extend(k.as_bytes());
            out.push(list.len() as u8);
            for (w, lp) in list {
                put(&mut out, w, *lp);
            }
        }
        out
    }

    #[test]
    fn corrupt_lexicons_never_panic() {
        let lex = Lexicon::build_from_entries(
            [("the", 900.0), ("then", 200.0), ("world", 90.0), ("word", 80.0), ("it's", 50.0)],
        );
        let mut rng = Rng(3);
        for good in [lex.to_bytes(), flx1_bytes(&lex)] {
            let whole = Lexicon::from_bytes(&good).expect("valid lexicon");
            assert_eq!(whole.lookup_alpha("world").map(|x| x.1), Some("world"));
            for len in (0..good.len()).step_by(7) {
                assert!(Lexicon::from_bytes(&good[..len]).is_err());
            }
            for _ in 0..1500 {
                let Ok(l) = Lexicon::from_bytes(&corrupt(&mut rng, &good)) else {
                    continue;
                };
                if rng.below(8) == 0 {
                    let mut e = FluxKeyEngine::new();
                    e.set_lexicon(l);
                    for w in ["the", "wrold", "its"] {
                        type_word(&mut e, w);
                        e.commit_word(1000);
                    }
                }
            }
            // Counts that would need more memory than exists must fail before allocating.
            for field in [4, 8, 12] {
                let mut bad = good.clone();
                bad[field..field + 4].copy_from_slice(&u32::MAX.to_le_bytes());
                assert!(Lexicon::from_bytes(&bad).is_err());
            }
        }
    }

    #[test]
    fn corrupt_ngram_tables_never_panic() {
        let mut lm = NgramLm::empty();
        lm.insert_bigram("the", "world", 2.0);
        lm.insert_bigram("on", "my", 3.0);
        lm.insert_trigram("on", "my", "way", 4.0);
        let fln3 = lm.to_bytes();
        let older = |magic: &[u8; 4]| {
            let mut out = magic.to_vec();
            out.extend(2u32.to_le_bytes());
            out.extend(1u32.to_le_bytes());
            for (h, v) in [([1u64, 2], 2.0f32), ([3, 4], 3.0)] {
                h.iter().for_each(|h| out.extend(h.to_le_bytes()));
                out.extend(v.to_le_bytes());
            }
            [1u64, 2, 3].iter().for_each(|h| out.extend(h.to_le_bytes()));
            out.extend(4.0f32.to_le_bytes());
            out
        };
        let mut rng = Rng(4);
        for good in [fln3, older(b"FLN2"), older(b"FLN1")] {
            assert!(NgramLm::from_bytes(&good).is_ok());
            for len in 0..good.len() {
                assert!(NgramLm::from_bytes(&good[..len]).is_err());
            }
            for _ in 0..400 {
                if let Ok(l) = NgramLm::from_bytes(&corrupt(&mut rng, &good)) {
                    assert!(l.context_bonus(Some("on"), Some("my"), "way").is_finite());
                }
            }
        }
    }

    #[test]
    fn corrupt_gguf_models_never_panic() {
        let good = tiny_gguf();
        for len in 0..good.len() {
            assert!(GgufTransformerLm::from_bytes(good[..len].to_vec()).is_err());
        }
        let mut rng = Rng(5);
        let mut ran = 0;
        for _ in 0..3000 {
            let Ok(mut m) = GgufTransformerLm::from_bytes(corrupt(&mut rng, &good)) else {
                continue;
            };
            ran += 1;
            let mut logits = vec![0.0; m.n_logits()];
            for ids in [&[0, 1, 2][..], &[0, 2], &[usize::MAX], &[3; 200]] {
                let slots: Vec<Slot> = ids.iter().map(|&t| Slot::Token(t)).collect();
                if m.sync_slots(&slots, true, &|| false).is_ok() {
                    m.logits_into(&mut logits);
                }
            }
        }
        assert!(ran > 100, "only {ran} corrupted models got past the loader");

        // Arrays nested deeper than the stack allows.
        let mut nested = b"GGUF".to_vec();
        nested.extend(3u32.to_le_bytes());
        nested.extend(0u64.to_le_bytes());
        nested.extend(1u64.to_le_bytes());
        nested.extend(1u64.to_le_bytes());
        nested.push(b'k');
        nested.extend(9u32.to_le_bytes());
        for _ in 0..200_000 {
            nested.extend(9u32.to_le_bytes());
            nested.extend(1u64.to_le_bytes());
        }
        assert!(GgufTransformerLm::from_bytes(nested).is_err());
    }
}

/// Personal learning: evidence must sharpen the base model, not count it twice.
#[cfg(test)]
mod learning_tests {
    use super::*;
    use crate::brain::PersonalBrain;
    use crate::spatial::{default_qwerty_layout, SpatialModel};
    use crate::types::letter_idx;

    const APP: AppCategory = AppCategory::Messaging;
    const HOUR: u64 = 3_600_000;

    /// Base log-probabilities of the made-up language below.
    const COMMON: f32 = -3.0; // about 1 word in 20
    const RARE: f32 = -13.0;

    /// Types `n` words, every 20th of them `common`, the rest words that never come back.
    fn type_like_everyone(b: &mut PersonalBrain, common: &str, n: usize) {
        for i in 0..n {
            let filler = format!("filler{i}");
            let word = if i % 20 == 0 { common } else { filler.as_str() };
            b.observe_committed(word, None, None, APP, i as u64 * 1000);
        }
    }

    fn ratio(b: &PersonalBrain, prev1: Option<&str>, app: AppCategory, word: &str, lp: f32) -> f32 {
        b.usage_log_ratio(&b.usage_context(prev1, None, app, 100 * HOUR), word, lp, 0.0)
    }

    #[test]
    fn only_unusual_use_moves_a_word() {
        let mut b = PersonalBrain::default();
        assert_eq!(ratio(&b, Some("a"), APP, "the", COMMON), 0.0, "no evidence, no opinion");

        type_like_everyone(&mut b, "the", 2000);
        let the = ratio(&b, None, APP, "the", COMMON);
        assert!(the.abs() < 0.1, "used as often as everybody uses it, got {the}");
        let unused_rare = ratio(&b, None, APP, "loom", RARE);
        assert!(unused_rare.abs() < 0.02, "its absence means nothing yet, got {unused_rare}");
        let unused_common = ratio(&b, None, APP, "and", COMMON);
        assert!(unused_common < -3.0, "this user avoids it, got {unused_common}");

        for _ in 0..4 {
            b.observe_committed("loom", Some("the"), None, APP, 0);
        }
        let loom = ratio(&b, None, APP, "loom", RARE);
        assert!(loom > 1.4, "four uses of a rare word are telling, got {loom}");
        let after_the = ratio(&b, Some("the"), APP, "loom", RARE);
        assert!(after_the > loom + 1.0, "always follows `the`, got {after_the}");
        let elsewhere = ratio(&b, None, AppCategory::Email, "loom", RARE);
        assert!(0.5 < elsewhere && elsewhere < loom - 0.3, "weaker in other apps, got {elsewhere}");

        // Totals are derived again on load.
        let mut spatial = SpatialModel::default();
        let file = b.serialize(&spatial);
        let mut loaded = PersonalBrain::default();
        loaded.deserialize(&file, &mut spatial).unwrap();
        for (word, lp) in [("the", COMMON), ("loom", RARE), ("and", COMMON)] {
            let (now, then) = (ratio(&loaded, Some("the"), APP, word, lp), ratio(&b, Some("the"), APP, word, lp));
            assert!((now - then).abs() < 0.01, "{word}: {now} after loading, {then} before");
        }
    }

    #[test]
    fn recent_words_count_extra_for_a_while() {
        let mut b = PersonalBrain::default();
        type_like_everyone(&mut b, "the", 200);
        let now = HOUR;
        b.observe_committed("loom", None, None, APP, now);
        let at = |ms: u64| b.usage_log_ratio(&b.usage_context(None, None, APP, ms), "loom", RARE, 0.0);
        assert!(at(now) > at(now + HOUR / 2) && at(now + HOUR / 2) > at(now + 10 * HOUR));
        assert!(at(now + 10 * HOUR) > 0.5, "the lasting count remains");
    }

    fn tap(engine: &mut FluxKeyEngine, keys: &str, dx: f32, start: u64) {
        let layout = default_qwerty_layout();
        for (i, c) in keys.chars().enumerate() {
            let g = layout[letter_idx(c).unwrap()];
            engine.push_tap(TapPoint::simple(g.x + dx, g.y, start + i as u64 * 70));
        }
    }

    #[test]
    fn taught_word_is_kept_literally_but_does_not_swallow_its_neighbours() {
        let mut e = FluxKeyEngine::new();
        e.learn_word_explicit("Qork");
        for i in 1..5 {
            e.reset_sentence();
            tap(&mut e, "work", -0.03, i * 1000); // well towards `q`, still on `w`
            assert_eq!(e.commit_word(i * 1000 + 400).committed, "work");
            tap(&mut e, "qork", 0.0, i * 1000 + 500);
            assert_eq!(e.commit_word(i * 1000 + 900).committed, "Qork");
        }
    }

    #[test]
    fn taught_word_is_found_from_several_sloppy_taps() {
        let mut e = FluxKeyEngine::new();
        e.learn_word_explicit("kubectl");
        // `i` for `u` and `v` for `b`: two edits away, but each tap is close to the right key.
        let layout = default_qwerty_layout();
        for (i, c) in "kubectl".chars().enumerate() {
            let g = layout[letter_idx(c).unwrap()];
            let dx = match c {
                'u' => 0.055,
                'b' => -0.055,
                _ => 0.0,
            };
            e.push_tap(TapPoint::simple(g.x + dx, g.y, 1000 + i as u64 * 70));
        }
        let act = e.commit_word(2000);
        assert_eq!((act.raw_literal.as_str(), act.committed.as_str()), ("kivectl", "kubectl"));
    }

    #[test]
    fn splits_and_sentence_starts_are_learned_in_their_own_context() {
        let has = |e: &FluxKeyEngine, a: &str, b: &str| {
            e.brain.bigrams.contains_key(&(types::fnv1a_lower(a), types::fnv1a_lower(b)))
        };
        let mut e = FluxKeyEngine::new();
        tap(&mut e, "good", 0.0, 100);
        e.commit_word(500);
        e.reset_sentence();
        tap(&mut e, "inthe", 0.0, 1000);
        assert_eq!(e.commit_word(1500).committed, "in the");
        tap(&mut e, "world", 0.0, 2000);
        e.commit_word(2500);
        e.reset_sentence();
        assert!(has(&e, "in", "the") && has(&e, "the", "world"));
        assert!(!has(&e, "good", "in"), "never follows across a sentence end");
        assert_eq!(e.brain.trigrams.len(), 1, "only `in the world`");
    }

    /// The touch model must learn from what the user kept, not from what autocorrect guessed.
    #[test]
    fn touch_model_learns_from_surviving_words_only() {
        let samples = |e: &FluxKeyEngine, c: char| {
            e.spatial.gaussians[Posture::TwoThumbPortrait as usize][letter_idx(c).unwrap()].samples
        };
        let mut e = FluxKeyEngine::new();
        tap(&mut e, "qork", 0.0, 100);
        assert_eq!(e.commit_word(500).committed, "work");
        e.on_word_deleted();
        e.flush_pending_observation();
        assert_eq!((samples(&e, 'w'), samples(&e, 'o')), (0, 0), "deleted");

        tap(&mut e, "qork", 0.0, 1000);
        e.commit_word(1500);
        e.revert_and_learn_last().unwrap();
        e.flush_pending_observation();
        assert_eq!((samples(&e, 'w'), samples(&e, 'q')), (0, 1), "reverted to the literal keys");

        tap(&mut e, "good", 0.0, 2000);
        e.commit_word(2500);
        e.on_word_deleted();
        e.on_word_restored("good");
        e.flush_pending_observation();
        assert_eq!(samples(&e, 'g'), 1, "restored");
        assert!(e.brain.session_cache.contains_key("good"));
    }

    /// Somebody who types precisely at a desk must not be held to that while walking.
    #[test]
    fn keys_widen_quickly_when_typing_gets_sloppy() {
        let mut sp = SpatialModel::default();
        let layout = default_qwerty_layout();
        let word = "typing";
        let type_scattered = |sp: &mut SpatialModel, reach: f32, words: usize| {
            for n in 0..words {
                let taps: Vec<TapPoint> = word.chars().enumerate().map(|(i, c)| {
                    let g = layout[letter_idx(c).unwrap()];
                    let sign = |bit: usize| if ((n + i) >> bit) & 1 == 0 { reach } else { -reach };
                    TapPoint::simple(g.x + sign(0) * g.w, g.y + sign(1) * g.h, 0)
                }).collect();
                sp.adapt_accepted_word(&taps, word);
            }
        };
        let miss = |sp: &SpatialModel| {
            let (g, k) = (layout[letter_idx('p').unwrap()], letter_idx('p').unwrap());
            sp.key_log_prob(TapPoint::simple(g.x - 0.6 * g.w, g.y, 0), k)
        };
        type_scattered(&mut sp, 0.12, 200);
        let careful = miss(&sp);
        type_scattered(&mut sp, 0.4, 5);
        let sloppy = miss(&sp);
        assert!(sloppy > 0.5 * careful, "{careful} then {sloppy}");
        type_scattered(&mut sp, 0.12, 200);
        assert!((miss(&sp) - careful).abs() < 0.2 * careful.abs(), "careful again");
    }

    /// Learning a perfectly ordinary thumb must leave the balance between spatial evidence and the
    /// fixed edit penalties alone. Only an unusually precise or sloppy one may shift it.
    #[test]
    fn learning_an_ordinary_thumb_keeps_the_evidence_scale() {
        let layout = default_qwerty_layout();
        let (f, g) = (letter_idx('f').unwrap(), letter_idx('g').unwrap());
        // `g` tapped at `reach` standard deviations around its centre, `f`'s evidence for a tap on `g`.
        let learned = |reach: f32| {
            let mut sp = SpatialModel::default();
            let base = layout[g];
            for i in 0..400 {
                let sign = |bit: u32| if (i >> bit) & 1 == 0 { reach } else { -reach };
                let (dx, dy) = (sign(0) * 0.2875 * base.w, sign(1) * 0.3125 * base.h);
                sp.gaussians[0][g].update_online(base.x + dx, base.y + dy, base);
            }
            let on = |k: usize| TapPoint::simple(layout[k].x, layout[k].y, 0);
            (sp.key_log_prob(on(g), g), sp.key_log_prob(on(f), g))
        };
        let fresh = SpatialModel::default();
        let miss = fresh.key_log_prob(TapPoint::simple(layout[f].x, layout[f].y, 0), g);
        let ordinary = learned(1.0);
        assert!(ordinary.0.abs() < 0.05 && (ordinary.1 - miss).abs() < 0.15 * miss.abs(), "{ordinary:?} vs {miss}");
        let precise = learned(0.6);
        assert!(precise.0 > 0.1 && precise.1 < miss - 0.5, "{precise:?} vs {miss}");
        let sloppy = learned(1.4);
        assert!(sloppy.0 < -0.1 && sloppy.1 > miss, "{sloppy:?} vs {miss}");
    }
}

/// Which typed strings are left alone and which are corrected, against the shipped lexicon.
#[cfg(test)]
mod literal_tests {
    use super::*;
    use crate::brain::alpha_key;
    use crate::spatial::default_qwerty_layout;
    use crate::types::letter_idx;

    fn shipped_engine() -> FluxKeyEngine {
        let assets = concat!(env!("CARGO_MANIFEST_DIR"), "/../../android/app/src/main/assets");
        let read = |name: &str| std::fs::read(format!("{assets}/{name}")).unwrap();
        let mut e = FluxKeyEngine::new();
        e.set_lexicon(crate::lexicon::Lexicon::from_bytes(&read("lexicon.flx")).unwrap());
        e.lm.ngram = crate::lm::NgramLm::from_bytes(&read("ngram.fln")).unwrap();
        e
    }

    /// Taps each letter, off its centre by `(dx, dy)` key sizes. Returns the preview.
    fn tap_word(e: &mut FluxKeyEngine, keys: &str, dx: f32, dy: f32) -> String {
        let layout = default_qwerty_layout();
        let mut preview = String::new();
        for (i, k) in keys.chars().filter_map(letter_idx).enumerate() {
            let g = layout[k];
            let at = (i as u64 + 1) * 160;
            preview = e.push_tap(TapPoint::simple(g.x + dx * g.w, g.y + dy * g.h, at)).1;
        }
        preview
    }

    /// What each string becomes when typed after `context`, all taps off by `(dx, dy)` key sizes.
    fn typed(e: &mut FluxKeyEngine, context: &[&str], keys: &str, dx: f32, dy: f32) -> String {
        let context: Vec<String> = context.iter().map(|w| w.to_string()).collect();
        e.set_context_words(&context);
        tap_word(e, keys, dx, dy);
        let committed = e.commit_word(5_000).committed;
        e.brain = Default::default();
        committed
    }

    #[track_caller]
    fn assert_typed(cases: &[(&str, &str)]) {
        let mut e = shipped_engine();
        let wrong: Vec<String> = cases
            .iter()
            .filter_map(|&(keys, want)| {
                let got = typed(&mut e, &[], keys, 0.0, 0.0);
                (got != want).then(|| format!("{keys} -> {got}, not {want}"))
            })
            .collect();
        assert!(wrong.is_empty(), "{wrong:#?}");
    }

    #[test]
    fn clean_unknown_words_survive() {
        let kept = [
            "demotivated", "terraforming", "thx", "ppl", "plz", "ofc", "rly", "srsly", "idk", "ttyl",
            "nxt", "tmrw", "colour", "organisation", "login",
        ];
        assert_typed(&kept.map(|w| (w, w)));
    }

    #[test]
    fn clean_typos_are_still_fixed() {
        assert_typed(&[
            ("teh", "the"),
            ("recieve", "receive"),
            ("definately", "definitely"),
            ("wnats", "wants"),
            ("jsut", "just"),
            ("freind", "friend"),
            ("tomorow", "tomorrow"),
            ("becuase", "because"),
            ("thnaks", "thanks"),
            ("beleive", "believe"),
        ]);
    }

    /// The same unknown string is trusted less when the taps leave the keys in doubt.
    #[test]
    fn doubtful_taps_make_a_literal_give_way() {
        let mut e = shipped_engine();
        assert_eq!(typed(&mut e, &[], "frens", 0.0, 0.0), "frens");
        assert_eq!(typed(&mut e, &[], "frens", 0.45, 0.0), "friend");
    }

    #[test]
    fn names_get_their_capitals() {
        let names = [
            "Monday", "Fridays", "October", "Christmas", "London", "China", "Japan", "Australian", "Dutch",
            "Sarah", "John", "Mike", "Emma", "Haddad", "O'Brien", "McDonald", "Google", "YouTube", "Netflix",
            "PayPal", "ChatGPT", "Fitbit", "iPhone", "iOS", "NASA", "FBI", "TV", "UK", "USA",
        ];
        let keys = names.map(|w| w.replace('\'', "").to_ascii_lowercase());
        let cases: Vec<_> = keys.iter().map(String::as_str).zip(names).collect();
        assert_typed(&cases);
    }

    /// Words that are a name as well, or only a name in some other list.
    #[test]
    fn everyday_words_get_no_capital() {
        let kept = [
            "will", "mark", "may", "march", "polish", "turkey", "nerf", "apple", "rose", "grace", "hope", "bill",
            "sun", "sat", "mar", "slack", "rust", "swift", "academy", "buffalo", "annex", "congress",
            "outlook", "treasury", "atm", "rn", "ur", "ty", "imo", "ok", "al", "pr", "covid",
        ];
        assert_typed(&kept.map(|w| (w, w)));
    }

    #[test]
    fn rarer_words_are_known() {
        let kept = [
            "backflip", "fandom", "countertops", "skillset", "chatbot", "podcaster", "roleplaying",
            "cybersecurity", "melatonin", "barista",
        ];
        assert_typed(&kept.map(|w| (w, w)));
        let e = shipped_engine();
        let known: Vec<_> = kept.iter().filter(|w| e.lexicon.lookup_alpha(w).is_none()).collect();
        assert!(known.is_empty(), "not in the lexicon: {known:?}");
    }

    /// The subtitles contain these often enough to look like words.
    #[test]
    fn misspellings_from_the_word_lists_are_corrected() {
        assert_typed(&[
            ("adress", "address"),
            ("embarassing", "embarrassing"),
            ("wich", "which"),
            ("untill", "until"),
            ("alot", "a lot"),
        ]);
    }

    #[test]
    fn swipe_up_takes_a_capital_back_for_good() {
        for (word, cased) in [("monday", "Monday"), ("mike", "Mike"), ("youtube", "YouTube"), ("tv", "TV")] {
            let mut e = shipped_engine();
            e.set_context_words(&["the".to_string()]);
            type_cased(&mut e, word, LetterCase::Lower);
            assert_eq!(e.commit_word(5_000).committed, cased);
            assert_eq!(e.revert_and_learn_last().unwrap().1, word);
            assert_eq!(use_cased(&mut e, word).committed, word);

            let saved = e.save_brain_bytes();
            let mut e = shipped_engine();
            e.load_brain_bytes(&saved).unwrap();
            assert_eq!(use_cased(&mut e, word).committed, word, "after a restart");
        }
    }

    /// Its first capital is the keyboard's, so Swipe Up says only that the letters are right.
    #[test]
    fn swipe_up_at_a_sentence_start_teaches_no_capital() {
        for (word, later) in [("Were", "were"), ("Its", "its"), ("Goimg", "goimg"), ("Tadhg", "tadhg"), ("Monday", "Monday")] {
            for in_the_middle in [false, true] {
                let mut e = shipped_engine();
                type_cased(&mut e, word, LetterCase::Auto);
                if in_the_middle {
                    e.learn_word_explicit(word);
                    e.clear_current_word();
                } else {
                    e.commit_word(5_000);
                    assert_eq!(e.revert_and_learn_last().unwrap().1, word);
                }
                assert_eq!(use_cased(&mut e, &later.to_ascii_lowercase()).committed, later, "{in_the_middle}");
            }
        }
        let mut e = shipped_engine();
        e.set_context_words(&["ask".to_string()]);
        type_cased(&mut e, "Tadhg", LetterCase::Shift);
        e.commit_word(5_000);
        e.revert_and_learn_last();
        assert_eq!(use_cased(&mut e, "tadhg").committed, "Tadhg");
    }

    /// 1.10 had to learn many names from use, and wrote them as they were typed.
    #[test]
    fn listed_capitals_win_over_what_1_10_picked_up() {
        let mut old = FluxKeyEngine::new();
        for word in ["gta", "Javascript", "kubectl", "etsy"] {
            old.learn_word_explicit(word);
        }
        for (key, word) in old.brain.learned_words.iter_mut() {
            word.pinned = key == "etsy";
        }
        let bytes = old.save_brain_bytes();
        for (from_1_10, want) in [(true, ["GTA", "JavaScript"]), (false, ["gta", "Javascript"])] {
            let mut snapshot = crate::brain::BrainSnapshot::parse(&bytes).unwrap();
            snapshot.from_1_10 = from_1_10;
            let mut e = shipped_engine();
            e.install_brain(snapshot);
            for (keys, want) in ["gta", "javascript", "kubectl", "etsy"].iter().zip(want.iter().chain(&["kubectl", "etsy"])) {
                assert_eq!(use_cased(&mut e, keys).committed, *want, "{from_1_10}");
            }
        }
    }

    /// `toni ght`: the capital of the name Toni is not one of the user's.
    #[test]
    fn a_merged_word_takes_no_capital_from_the_lexicon() {
        let mut e = shipped_engine();
        for (first, rest, want) in [("toni", "ght", "tonight"), ("howe", "ver", "however"), ("stu", "dent", "student")] {
            e.reset_sentence();
            e.set_context_words(&["the".to_string()]);
            type_cased(&mut e, first, LetterCase::Lower);
            e.commit_word(5_000);
            type_cased(&mut e, rest, LetterCase::Lower);
            let act = e.commit_word(6_000);
            assert!(act.merged_prev_word, "{first} {rest}");
            assert_eq!(act.committed, want);
            e.brain = Default::default();
        }
    }

    #[test]
    fn a_capital_says_nothing_about_ordinary_words() {
        let mut e = shipped_engine();
        for word in ["Hello", "The", "Yesterday's", "We're", "A"] {
            assert!(e.is_usually_lower_case(word), "{word}");
        }
        for word in ["Monday", "Mike's", "London", "I'm", "TV", "Tadhg", ""] {
            assert!(!e.is_usually_lower_case(word), "{word}");
        }
        e.learn_word_explicit("Rose");
        e.learn_word_explicit("monday");
        assert!(!e.is_usually_lower_case("Rose") && e.is_usually_lower_case("Monday"), "the user's own words come first");
    }

    #[test]
    fn typed_capitals_are_never_taken_away() {
        let mut e = shipped_engine();
        for word in ["MONDAY", "LONDON", "Will", "Mark", "Turkey", "NERF", "Nerf", "LoNdon", "McDonald"] {
            type_cased(&mut e, word, LetterCase::Shift);
            assert_eq!(e.commit_word(5_000).committed, word);
            e.brain = Default::default();
        }
    }

    #[test]
    fn the_same_words_give_the_same_file() {
        let words = ["its", "it's", "were", "we're", "well", "we'll", "ill", "I'll", "shell", "she'll", "wed", "we'd"];
        let file = || crate::lexicon::Lexicon::build_from_entries(words.map(|w| (w, 100.0))).to_bytes();
        let first = file();
        assert!((0..8).all(|_| file() == first));
    }

    #[test]
    fn drawn_out_words_survive() {
        let kept = ["sooo", "mannn", "yesss", "nooooo", "heyyy", "pleaseee", "hahahaha", "hmmmmm"];
        assert_typed(&kept.map(|w| (w, w)));
    }

    #[test]
    fn contractions_need_no_apostrophe() {
        assert_typed(&[
            ("thatll", "that'll"),
            ("itll", "it'll"),
            ("therell", "there'll"),
            ("whod", "who'd"),
            ("hows", "how's"),
            ("whens", "when's"),
            ("whys", "why's"),
            ("whatre", "what're"),
            ("shouldve", "should've"),
            ("couldve", "could've"),
            ("wouldve", "would've"),
            ("mustve", "must've"),
            ("mightve", "might've"),
            ("yall", "y'all"),
            // Words in their own right.
            ("shed", "shed"),
            ("well", "well"),
        ]);
    }

    /// `u`, `r` and `y` are chat words next to `I` and `t`. A tap near the shared edge is the common one.
    #[test]
    fn single_letter_chat_words_do_not_catch_sloppy_taps() {
        assert_typed(&[("u", "u"), ("r", "r"), ("i", "I"), ("a", "a")]);
        let mut e = shipped_engine();
        for dx in [-0.4, -0.2, 0.2, 0.4] {
            assert_eq!(typed(&mut e, &["maybe"], "i", dx, 0.0), "I", "{dx}");
            assert_eq!(typed(&mut e, &["such"], "a", dx, 0.0), "a", "{dx}");
        }
    }

    #[test]
    fn splits_do_not_beat_plausible_words() {
        assert_typed(&[
            ("demotivated", "demotivated"),
            ("login", "login"),
            ("overall", "overall"),
            ("inthe", "in the"),
            ("doyou", "do you"),
            ("wantto", "want to"),
        ]);
    }

    #[test]
    fn contractions_do_not_interrupt_a_phrase() {
        let mut e = shipped_engine();
        for (before, keys, want) in [
            ("your", "id", "id"),
            ("the", "shell", "shell"),
            ("i", "wed", "wed"),
            ("has", "its", "its"),
            ("was", "ill", "ill"),
            ("he", "lets", "lets"),
            ("her", "id", "I'd"),
            ("because", "its", "it's"),
            ("then", "ill", "I'll"),
            ("was", "im", "I'm"),
        ] {
            assert_eq!(typed(&mut e, &[before], keys, 0.0, 0.0), want, "{before}");
        }
    }

    /// Types a sentence without its apostrophes. A comma ends a word and is typed itself.
    fn type_sentence(e: &mut FluxKeyEngine, text: &str) -> String {
        e.reset_sentence();
        let mut out: Vec<String> = Vec::new();
        for (i, word) in text.split(' ').enumerate() {
            tap_word(e, word, 0.0, 0.0);
            let act = e.commit_word(5_000 * (i as u64 + 1));
            if let Some(retro) = act.retroactive {
                *out.last_mut().unwrap() = retro.new_word;
            }
            out.push(act.committed);
            if word.ends_with(',') {
                e.note_text_before(",", true);
                out.last_mut().unwrap().push(',');
            }
        }
        out.join(" ")
    }

    #[test]
    fn a_clause_can_start_after_a_verb() {
        let mut e = shipped_engine();
        e.set_incognito(true);
        for text in [
            "if he was I'd know",
            "I don't know what it was I'd have to ask",
            "if that is what they have I'll take it",
            "as busy as I've been I'll be there",
            "no matter how late you were I'd wait",
            "that is all they had I'll look elsewhere",
            "if I were you I'd go",
            "I wish it was it's not though",
            "as good as it has been I'd rather leave",
            "if you have I'll be happy",
            "yes we were it's fine",
            "yes she was it's sad",
            "if they had we'd know",
            "if that is what you have it's not enough",
            // Only the comma tells these from the ones below.
            "whatever it was, I'll deal with it",
            "I told you I was, I'll prove it",
            "I said I have, it's in the car",
            "if that is your plan, I'll help",
            // The plain word fits after the verb.
            "she was ill last week",
            "he has been ill for months",
            "being ill is no fun",
            "the dog has its own bed",
            "the city had its first snow",
            "she has been well looked after",
        ] {
            assert_eq!(type_sentence(&mut e, text).to_lowercase(), text.to_lowercase());
        }
    }

    /// Someone who has just written a few of them is not stuck with contractions.
    #[test]
    fn recent_contractions_do_not_change_the_phrase_after_a_verb() {
        let mut e = shipped_engine();
        for text in [
            "if you have I'll be happy",
            "whatever it was, I'll deal with it",
            "yes we were, it's fine",
            "yes we have, it's fine",
            "she was ill last week",
            "the dog has its own bed",
        ] {
            assert_eq!(type_sentence(&mut e, text).to_lowercase(), text.to_lowercase());
        }
    }

    #[test]
    fn the_text_before_the_cursor_tells_whether_a_clause_starts() {
        let mut e = shipped_engine();
        for (before, want) in [
            ("he was ", "ill"),
            ("he was, ", "I'll"),
            ("he was (", "I'll"),
            ("he was 12 ", "I'll"),
            ("he was\n", "I'll"),
            ("he was \u{1F600} ", "I'll"),
        ] {
            e.set_context_text(before);
            tap_word(&mut e, "ill", 0.0, 0.0);
            assert_eq!(e.commit_word(5_000).committed, want, "{before:?}");
        }
    }

    /// Types `text` with shift for its capitals, the first letter with `first`. Returns what is on the screen.
    fn type_cased(e: &mut FluxKeyEngine, text: &str, first: LetterCase) -> String {
        let layout = default_qwerty_layout();
        let mut shown = String::new();
        for (i, c) in text.chars().enumerate() {
            let Some(k) = letter_idx(c) else {
                shown = e.push_apostrophe().0;
                continue;
            };
            let case = match i {
                0 => first,
                _ if c.is_uppercase() => LetterCase::Shift,
                _ => LetterCase::Lower,
            };
            shown = e.push_letter(TapPoint::simple(layout[k].x, layout[k].y, (i as u64 + 1) * 160), case).0;
        }
        shown
    }

    /// Types `text` as the last word of a sentence with shift for its capitals.
    fn use_cased(e: &mut FluxKeyEngine, text: &str) -> CommitAction {
        e.reset_sentence();
        e.set_context_words(&["see".to_string(), "the".to_string()]);
        let first = if text.starts_with(char::is_uppercase) { LetterCase::Shift } else { LetterCase::Lower };
        assert_eq!(type_cased(e, text, first), text);
        let act = e.commit_word(5_000);
        e.reset_sentence();
        act
    }

    /// Types `text`, whose first capital comes from the keyboard, as the first word of a sentence.
    fn use_at_start(e: &mut FluxKeyEngine, text: &str) -> String {
        e.reset_sentence();
        assert_eq!(type_cased(e, text, LetterCase::Auto), text);
        let committed = e.commit_word(5_000).committed;
        e.reset_sentence();
        committed
    }

    const BRANDS: &[&str] = &[
        "iPhone", "McDonald", "PDFs", "eBay", "macOS", "iPad", "YouTube", "LinkedIn", "JavaScript", "kWh", "pH", "LaTeX",
        "O'Brien", "PayPal", "IDs", "mRNA",
    ];

    #[test]
    fn a_word_with_inner_capitals_is_kept_and_learned() {
        for &word in BRANDS {
            let mut e = shipped_engine();
            let act = use_cased(&mut e, word);
            assert_eq!((act.committed.as_str(), act.was_autocorrected), (word, false));
            let mut e2 = shipped_engine();
            e2.load_brain_bytes(&e.save_brain_bytes()).unwrap();
            let lower: String = word.to_lowercase().replace('\'', "");
            assert_eq!(use_cased(&mut e2, &lower).committed, word);
            let title = format!("{}{}", lower[..1].to_uppercase(), &lower[1..]);
            assert_eq!(use_at_start(&mut e2, &title), word);
            assert_eq!(use_cased(&mut e2, &lower.to_uppercase()).committed.replace('\'', ""), lower.to_uppercase());
        }
        // Also when the letters look like a typo of something else.
        for word in ["teH", "wrLd", "inThe", "dOnt", "hEllo", "WoRk", "TEh", "jUst"] {
            assert_eq!(use_cased(&mut shipped_engine(), word).committed, word);
        }
    }

    #[test]
    fn capitals_that_are_not_inside_the_word_do_not_stop_corrections() {
        let mut e = shipped_engine();
        for (typed, want) in [("Teh", "The"), ("TEH", "THE"), ("WROLD", "WORLD"), ("DONT", "DON'T"), ("Iphone", "iPhone"), ("I", "I")] {
            assert_eq!(use_cased(&mut e, typed).committed, want);
        }
        for (typed, want) in [("Teh", "The"), ("Dont", "Don't"), ("Github", "GitHub"), ("Macos", "macOS")] {
            assert_eq!(use_at_start(&mut e, typed), want);
        }
        assert!(e.brain.learned_words.is_empty(), "{:?}", e.brain.learned_words);
    }

    /// Typing `iPhone` at a sentence start gives `IPhone` unless one turns shift off first.
    #[test]
    fn automatic_capital_in_front_of_inner_capitals() {
        let mut e = shipped_engine();
        assert_eq!(use_at_start(&mut e, "IPhone"), "iPhone");
        assert_eq!(use_at_start(&mut e, "McDonald"), "McDonald");
        assert_eq!(use_at_start(&mut e, "EInk"), "EInk", "not known yet");
        assert_eq!(use_cased(&mut e, "eInk").committed, "eInk");
        assert_eq!(use_at_start(&mut e, "EInk"), "eInk");
        assert_eq!(use_cased(&mut e, "eink").committed, "eInk");
        assert_eq!(use_cased(&mut e, "EInk").committed, "EInk", "on purpose");
    }

    #[test]
    fn a_joke_does_not_change_an_ordinary_word() {
        let mut e = shipped_engine();
        use_cased(&mut e, "sUrE");
        assert_eq!(use_cased(&mut e, "sure").committed, "sure");
        use_cased(&mut e, "sUrE");
        assert_eq!(use_cased(&mut e, "sure").committed, "sure");
        // Twice in a row is a habit, and Swipe Up ends it.
        use_cased(&mut e, "sUrE");
        use_cased(&mut e, "sUrE");
        e.set_context_words(&["not".to_string()]);
        type_cased(&mut e, "sure", LetterCase::Lower);
        assert_eq!(e.commit_word(5_000).committed, "sUrE");
        assert_eq!(e.revert_and_learn_last().unwrap().1, "sure");
        assert_eq!(use_cased(&mut e, "sure").committed, "sure");
        // A listed misspelling stays one.
        use_cased(&mut e, "tEh");
        assert_eq!(use_cased(&mut e, "teh").committed, "the");
    }

    #[test]
    fn case_follows_backspace_reentry_and_apostrophes() {
        let mut e = shipped_engine();
        type_cased(&mut e, "iPh", LetterCase::Lower);
        assert_eq!(e.pop_tap().0, "iP");
        assert_eq!(e.pop_tap().0, "i");
        assert_eq!(type_cased(&mut e, "phone", LetterCase::Lower), "iphone");
        e.clear_current_word();

        type_cased(&mut e, "O'Br", LetterCase::Shift);
        assert_eq!(e.pop_tap().0, "O'B");
        assert_eq!(e.pop_tap().0, "O'");
        assert_eq!(e.pop_tap().0, "O");
        e.push_apostrophe();
        assert_eq!(type_cased(&mut e, "Brien", LetterCase::Shift), "O'Brien");
        assert_eq!(e.commit_word(5_000).committed, "O'Brien");

        // `PDF ` is in the text; the user goes back and adds an s.
        e.seed_prefix("PDF", "two ", 6_000);
        assert_eq!(type_cased(&mut e, "s", LetterCase::Lower), "PDFs");
        assert_eq!(e.commit_word(7_000).committed, "PDFs");
        e.reset_sentence();
        assert!(e.brain.learned_words.get("pdfs").is_none(), "no shift was used, so once is not enough");

        // A new lexicon that arrives mid-word keeps the case.
        type_cased(&mut e, "McDon", LetterCase::Shift);
        e.set_lexicon(crate::lexicon::Lexicon::built_in_minimal());
        assert_eq!(type_cased(&mut e, "ald", LetterCase::Lower), "McDonald");
    }

    #[test]
    fn swipes_and_later_words_leave_inner_capitals_alone() {
        // Swipe Down still offers the correction, and Swipe Up goes back and teaches.
        let mut e = shipped_engine();
        e.set_context_words(&["see".to_string(), "the".to_string()]);
        type_cased(&mut e, "wOrlf", LetterCase::Lower);
        let act = e.commit_word(5_000);
        assert_eq!(act.committed, "wOrlf");
        assert!(act.candidates.iter().any(|c| c.word == "world"), "{:?}", act.candidates);
        let (old, next) = e.cycle_next_candidate().unwrap();
        assert_eq!(old, "wOrlf");
        assert_eq!(next, act.candidates[1].word);
        assert_eq!(e.revert_and_learn_last().unwrap().1, "wOrlf");
        assert_eq!(use_cased(&mut e, "worlf").committed, "wOrlf");

        // An autocorrected word goes back to the case it was typed in.
        for (typed, corrected) in [("Qork", "Work"), ("QORK", "WORK")] {
            let mut e = shipped_engine();
            type_cased(&mut e, typed, LetterCase::Shift);
            assert_eq!(e.commit_word(5_000).committed, corrected);
            assert_eq!(e.revert_and_learn_last().unwrap().1, typed);
        }

        // Deleted, brought back, and never touched by a retroactive edit or a merge.
        let mut e = shipped_engine();
        use_cased(&mut e, "McDonald");
        e.set_context_words(&[]);
        for word in ["i", "want", "tOo"] {
            type_cased(&mut e, word, LetterCase::Lower);
            e.commit_word(5_000);
        }
        e.on_word_deleted_matching("tOo");
        e.on_word_restored("tOo");
        type_cased(&mut e, "go", LetterCase::Lower);
        assert!(e.commit_word(6_000).retroactive.is_none());
        e.reset_sentence();
        for word in ["key", "bOard"] {
            type_cased(&mut e, word, LetterCase::Lower);
            assert_eq!(e.commit_word(7_000).committed, word);
        }
    }

    #[test]
    fn private_fields_keep_the_case_but_learn_nothing() {
        let mut e = shipped_engine();
        e.set_incognito(true);
        for _ in 0..3 {
            assert_eq!(use_cased(&mut e, "noteBook").committed, "noteBook");
        }
        e.set_incognito(false);
        assert!(e.brain.learned_words.is_empty() && e.brain.unknown_words.is_empty());
        assert_eq!(use_cased(&mut e, "notebook").committed, "notebook");
    }

    /// Types `keys` as the last word of a sentence.
    fn use_word(e: &mut FluxKeyEngine, before: &[&str], keys: &str) -> String {
        e.reset_sentence();
        e.set_context_words(&before.iter().map(|w| w.to_string()).collect::<Vec<_>>());
        tap_word(e, keys, 0.0, 0.0);
        let committed = e.commit_word(5_000).committed;
        e.reset_sentence();
        committed
    }

    #[test]
    fn unknown_words_become_the_users_own_on_the_second_use() {
        let mut e = shipped_engine();
        let learned = |e: &FluxKeyEngine, w: &str| e.brain.learned_words.get(w).map(|lw| (lw.canonical.clone(), lw.pinned));

        assert_eq!(use_word(&mut e, &["say", "hi", "to"], "kubectl"), "kubectl");
        assert_eq!(learned(&e, "kubectl"), None, "once may be a slip");
        let file = e.save_brain_bytes();
        e.load_brain_bytes(&file).unwrap();
        use_word(&mut e, &["say", "hi", "to"], "kubectl");
        assert_eq!(learned(&e, "kubectl"), Some(("kubectl".into(), false)));

        // Now it is found from sloppy taps too, but forgetting it starts over.
        e.set_context_words(&["ask".to_string()]);
        tap_word(&mut e, "kubectl", 0.45, 0.0);
        assert_eq!(e.commit_word(9_000).committed, "kubectl");
        e.reset_sentence();
        assert!(e.forget_word_explicit("kubectl"));
        use_word(&mut e, &["ask"], "kubectl");
        assert_eq!(learned(&e, "kubectl"), None);

        // Deleted words and private words never get there.
        for _ in 0..4 {
            tap_word(&mut e, "qzzzkx", 0.0, 0.0);
            e.commit_word(5_000);
            e.on_word_deleted();
        }
        e.set_incognito(true);
        let before = (e.brain.learned_words.len(), e.brain.unknown_words.clone());
        for _ in 0..4 {
            use_word(&mut e, &["ask"], "xqvzk");
        }
        e.set_incognito(false);
        assert_eq!((e.brain.learned_words.len(), e.brain.unknown_words.clone()), before);
        assert_eq!(learned(&e, "qzzzkx"), None);
    }

    #[test]
    fn a_learned_words_capital_does_not_come_from_the_sentence_start() {
        let mut e = shipped_engine();
        let mut keep = |before: &[&str], word: &str, cap: bool| {
            e.reset_sentence();
            e.set_context_words(&before.iter().map(|w| w.to_string()).collect::<Vec<_>>());
            let first = if cap { LetterCase::Shift } else { LetterCase::Lower };
            type_cased(&mut e, word, first);
            e.commit_word(5_000);
            e.reset_sentence();
            e.brain.learned_words.get(word).map(|lw| lw.canonical.clone())
        };
        keep(&[], "kubectl", true);
        assert_eq!(keep(&[], "kubectl", true).as_deref(), Some("kubectl"));
        keep(&["with"], "oisin", true);
        assert_eq!(keep(&[], "oisin", true).as_deref(), Some("Oisin"));
    }

    fn casing(e: &FluxKeyEngine, key: &str) -> Option<String> {
        e.brain.learned_words.get(key).map(|lw| lw.canonical.clone())
    }

    #[test]
    fn capitals_the_keyboard_added_are_not_learned() {
        let mut e = shipped_engine();
        // `Ok. ` in front, or a field that capitalizes every word.
        for _ in 0..2 {
            e.reset_sentence();
            e.set_context_text("Ok. ");
            type_cased(&mut e, "Grafana", LetterCase::Auto);
            assert_eq!(e.commit_word(5_000).committed, "Grafana");
            e.reset_sentence();
        }
        assert_eq!(casing(&e, "grafana").as_deref(), Some("grafana"));
        assert_eq!(use_cased(&mut e, "grafana").committed, "grafana");
        // A field of capitals, where the user turned shift off for the last letters.
        for keys in ["TADHG", "KUBectl"] {
            for _ in 0..2 {
                e.set_context_text("MEET ");
                for (i, c) in keys.chars().enumerate() {
                    let case = if c.is_uppercase() { LetterCase::Auto } else { LetterCase::Lower };
                    let at = default_qwerty_layout()[letter_idx(c).unwrap()];
                    e.push_letter(TapPoint::simple(at.x, at.y, i as u64 * 160), case);
                }
                assert_eq!(e.commit_word(5_000).committed, keys);
                e.reset_sentence();
            }
            assert_eq!(casing(&e, &keys.to_lowercase()), Some(keys.to_lowercase()));
        }
    }

    #[test]
    fn a_word_in_capitals_does_not_say_how_it_is_written() {
        let mut e = shipped_engine();
        for _ in 0..2 {
            assert_eq!(use_cased(&mut e, "TADHG").committed, "TADHG");
        }
        assert_eq!(casing(&e, "tadhg").as_deref(), Some("tadhg"));
        assert_eq!(use_cased(&mut e, "Tadhg").committed, "Tadhg");
        assert_eq!(use_cased(&mut e, "Tadhg").committed, "Tadhg");
        assert_eq!(use_cased(&mut e, "tadhg").committed, "Tadhg", "learned from the later uses");
        assert_eq!(use_cased(&mut e, "TADHG").committed, "TADHG");
        assert_eq!(use_cased(&mut e, "tadhg").committed, "Tadhg");
    }

    #[test]
    fn a_wrongly_learned_casing_heals() {
        // Caps lock was turned off too late.
        let mut e = shipped_engine();
        use_cased(&mut e, "KUBErnetes");
        assert_eq!(use_cased(&mut e, "kubernetes").committed, "KUBErnetes");
        assert_eq!(use_cased(&mut e, "Kubernetes").committed, "Kubernetes");
        assert_eq!(use_cased(&mut e, "kubernetes").committed, "KUBErnetes", "once may be a slip as well");
        assert_eq!(use_cased(&mut e, "Kubernetes").committed, "Kubernetes");
        assert_eq!(use_cased(&mut e, "kubernetes").committed, "Kubernetes");

        // Deleting the word and typing it again rejects the casing at once, also after an automatic capital.
        for (first, shown) in [(LetterCase::Lower, "sure"), (LetterCase::Auto, "Sure")] {
            let mut e = shipped_engine();
            use_cased(&mut e, "suRe");
            use_cased(&mut e, "suRe");
            for (backspace, want) in [(false, "suRe"), (true, shown)] {
                e.set_context_text("");
                type_cased(&mut e, shown, first);
                assert_eq!(e.commit_word(5_000).committed, want);
                if backspace {
                    break;
                }
                e.on_word_deleted_matching("suRe");
            }
            e.reset_sentence();
            assert_eq!(use_cased(&mut e, "sure").committed, "sure");
        }

        // A common word does not become a name on the way.
        let mut e = shipped_engine();
        use_cased(&mut e, "suRe");
        use_cased(&mut e, "suRe");
        assert_eq!(use_cased(&mut e, "Sure").committed, "Sure");
        assert_eq!(use_cased(&mut e, "sure").committed, "sure");

        // What the user taught, and what the lexicon knows, is no guess.
        let mut e = shipped_engine();
        e.learn_word_explicit("kubeCTL");
        for word in ["Kubectl", "Kubectl", "Kubectl"] {
            assert_eq!(use_cased(&mut e, word).committed, "kubeCTL");
        }
        for word in ["iPhone", "Iphone", "Iphone", "Iphone"] {
            assert_eq!(use_cased(&mut e, word).committed, "iPhone");
        }
    }

    /// The shipped lexicon with some of its words written differently.
    fn engine_listing(words: &[&str]) -> FluxKeyEngine {
        let mut e = shipped_engine();
        let all: Vec<(String, f32)> = (0..e.lexicon.word_count())
            .map(|i| {
                let word = e.lexicon.word(i);
                let listed = words.iter().find(|w| w.eq_ignore_ascii_case(word)).copied();
                (listed.unwrap_or(word).to_string(), e.lexicon.word_lp(i).exp() * 1e9)
            })
            .collect();
        e.set_lexicon(crate::lexicon::Lexicon::build_from_entries(all.iter().map(|(w, f)| (w.as_str(), *f as f64))));
        e
    }

    /// Types a sentence, with shift for its capitals. Returns what is on the screen.
    fn write(e: &mut FluxKeyEngine, text: &str) -> String {
        e.reset_sentence();
        let words = text.split(' ').map(|word| {
            let first = if word.starts_with(char::is_uppercase) { LetterCase::Shift } else { LetterCase::Lower };
            type_cased(e, word, first);
            e.commit_word(5_000).committed
        });
        let out = words.collect::<Vec<_>>().join(" ");
        e.reset_sentence();
        out
    }

    #[test]
    fn a_capital_that_the_user_keeps_typing_is_learned_for_a_known_word() {
        let mut e = engine_listing(&["rose", "bristol", "sarah"]);
        for (n, text) in ["ask Rose about it", "met Bristol people", "with Rose today", "hi Sarah", "in Bristol now"].iter().enumerate() {
            assert_eq!(write(&mut e, text), *text);
            assert!(e.brain.learned_words.is_empty(), "{n}");
        }
        assert_eq!(write(&mut e, "ask rose"), "ask rose", "back in lower case");
        for text in ["ask Rose about it", "with Rose today", "to Bristol then"] {
            write(&mut e, text);
        }
        assert_eq!((casing(&e, "rose"), casing(&e, "bristol").as_deref()), (None, Some("Bristol")));
        let mut e2 = engine_listing(&["rose", "bristol", "sarah"]);
        e2.load_brain_bytes(&e.save_brain_bytes()).unwrap();
        assert_eq!(write(&mut e2, "is Rose's car here"), "is Rose's car here", "the run goes on after a restart");
        assert_eq!(write(&mut e2, "for rose and bristol"), "for Rose and Bristol");
        assert_eq!(casing(&e2, "sarah"), None);
        // It is an ordinary word in all other ways.
        assert!(!e2.brain.learned_words["rose"].pinned);
        assert!(e2.forget_word_explicit("Rose"));
        assert_eq!(write(&mut e2, "for rose"), "for rose");
    }

    #[test]
    fn capitals_that_say_nothing_about_a_known_word_are_not_learned() {
        let mut e = engine_listing(&["birthday", "rose", "bill", "frank"]);
        for _ in 0..4 {
            // Sentence starts, by the keyboard and by hand.
            use_at_start(&mut e, "Rose");
            write(&mut e, "Rose is here");
            // Capitals throughout, titles, and always the same phrase.
            write(&mut e, "a ROSE for me");
            write(&mut e, "the ROSE is red");
            write(&mut e, "see The Bill Of Rights");
            write(&mut e, "read Frank Talk now");
            write(&mut e, "Happy Birthday to you");
        }
        // After a comma, a quote or the like.
        for before in ["so, ", "say \"", "no: ", "1. "] {
            e.reset_sentence();
            e.set_context_text(before);
            type_cased(&mut e, "Rose", LetterCase::Shift);
            e.commit_word(5_000);
        }
        e.reset_sentence();
        assert!(e.brain.learned_words.is_empty(), "{:?}", e.brain.learned_words);
        assert_eq!(write(&mut e, "a rose and bill and frank"), "a rose and bill and frank");
        // `I` is no title.
        for text in ["so I Rose", "do Rose I", "but I'm Rose"] {
            write(&mut e, text);
        }
        assert_eq!(casing(&e, "rose").as_deref(), Some("Rose"));
    }

    #[test]
    fn an_everyday_word_needs_more_than_a_talk_about_somebody_of_that_name() {
        let mut e = engine_listing(&["will"]);
        let talk = ["ask Will", "with Will today", "is Will here", "and Will too", "hi Will", "to Will then"];
        for text in talk {
            write(&mut e, text);
        }
        assert_eq!(casing(&e, "will"), None);
        assert_eq!(write(&mut e, "it will be fine"), "it will be fine");
        // Somebody who would have written it by now if they ever did.
        write(&mut e, talk[0]);
        for _ in 0..350 {
            write(&mut e, "all good at home");
        }
        for text in talk {
            write(&mut e, text);
        }
        assert_eq!(casing(&e, "will").as_deref(), Some("Will"));
    }

    /// Types `text`, swipes its last word away and types that again. Returns what the word is then.
    fn insist_on_lower_case(e: &mut FluxKeyEngine, text: &str) -> String {
        e.reset_sentence();
        let (before, last) = text.rsplit_once(' ').unwrap();
        e.set_context_text(&format!("{before} "));
        tap_word(e, last, 0.0, 0.0);
        let first = e.commit_word(5_000).committed;
        assert!(first.starts_with(char::is_uppercase), "{first}");
        e.on_word_deleted_matching(&first);
        tap_word(e, last, 0.0, 0.0);
        let second = e.commit_word(6_000).committed;
        e.reset_sentence();
        second
    }

    #[test]
    fn listed_initials_can_be_taken_back() {
        let mut e = engine_listing(&["ATM"]);
        for _ in 0..2 {
            assert_eq!(write(&mut e, "the atm"), "the ATM");
            assert_eq!(insist_on_lower_case(&mut e, "busy atm"), "atm");
        }
        assert_eq!(insist_on_lower_case(&mut e, "busy atm"), "atm");
        assert_eq!(write(&mut e, "busy atm"), "busy atm");
    }

    #[test]
    fn a_listed_capital_goes_if_the_user_keeps_taking_it_back() {
        let listing = ["March", "English", "Monday"];
        let mut e = engine_listing(&listing);
        assert_eq!(write(&mut e, "in march or on monday"), "in March or on Monday");
        // The same keys again are kept as they are, and the second time they are learned.
        assert_eq!(insist_on_lower_case(&mut e, "they march"), "march");
        assert_eq!(write(&mut e, "in march"), "in March", "that may have been the other word");
        assert_eq!(insist_on_lower_case(&mut e, "they march"), "march");
        assert_eq!(casing(&e, "march"), None, "the capital was fine in between");
        let mut e2 = engine_listing(&listing);
        e2.load_brain_bytes(&e.save_brain_bytes()).unwrap();
        assert_eq!(insist_on_lower_case(&mut e2, "we march"), "march");
        assert_eq!(write(&mut e2, "they march on monday"), "they march on Monday");
        assert_eq!(write(&mut e2, "it is English and march"), "it is English and march");
        // Shift still makes a capital, and brings the usual one back if it is always there.
        for text in ["in March", "since March", "by March"] {
            assert_eq!(write(&mut e2, text), text);
        }
        assert_eq!(write(&mut e2, "in march"), "in March");
        assert_eq!(casing(&e2, "march"), None);

        // Swipe Up settles it at once.
        e2.set_context_text("my ");
        tap_word(&mut e2, "english", 0.0, 0.0);
        assert_eq!(e2.commit_word(5_000).committed, "English");
        assert_eq!(e2.revert_and_learn_last().unwrap().1, "english");
        assert_eq!(write(&mut e2, "speak english"), "speak english");
        for text in ["in English", "speak English", "my English", "good English"] {
            write(&mut e2, text);
        }
        assert_eq!(write(&mut e2, "speak english"), "speak english", "what is taught stays");
    }

    #[test]
    fn a_learned_capital_goes_when_the_user_takes_it_back() {
        let mut e = engine_listing(&["rose"]);
        for text in ["ask Rose about it", "with Rose today", "hi Rose"] {
            write(&mut e, text);
        }
        assert_eq!(write(&mut e, "a rose"), "a Rose");
        assert_eq!(insist_on_lower_case(&mut e, "a rose"), "rose");
        assert_eq!(write(&mut e, "a rose"), "a rose");
        assert_eq!(casing(&e, "rose"), None);
    }

    /// An engine that has learned `Tadhg` from three uses.
    fn knows_tadhg() -> FluxKeyEngine {
        let mut e = shipped_engine();
        for _ in 0..3 {
            use_cased(&mut e, "Tadhg");
        }
        assert_eq!(uses(&e, "tadhg"), 3);
        e
    }

    fn uses(e: &FluxKeyEngine, key: &str) -> u32 {
        e.brain.learned_words.get(key).map_or(0, |lw| lw.count)
    }

    #[test]
    fn a_name_that_stays_in_the_text_is_not_doubted() {
        let start = |e: &mut FluxKeyEngine| {
            e.reset_sentence();
            e.set_context_text("");
            tap_word(e, "tadhg", 0.0, 0.0);
            assert_eq!(e.commit_word(5_000).committed, "Tadhg");
        };
        let go_on = |e: &mut FluxKeyEngine, words: &[&str]| {
            for word in words {
                tap_word(e, word, 0.0, 0.0);
                e.commit_word(6_000);
            }
            e.reset_sentence();
        };
        // The space is replaced by a comma.
        let mut e = knows_tadhg();
        for n in 1..=3 {
            start(&mut e);
            e.on_char_deleted("Tadhg");
            e.note_text_before(",", true);
            go_on(&mut e, &["are", "you", "there"]);
            assert_eq!(uses(&e, "tadhg"), 3 + n, "it counts as a use");
        }
        // A number after it is deleted, with a swipe or with backspace.
        for n in 1..=3 {
            start(&mut e);
            if n == 1 {
                e.on_char_deleted("Tadhg 1");
                e.on_char_deleted("Tadhg ");
            } else {
                e.on_word_deleted_matching("12");
            }
            go_on(&mut e, &["called", "me"]);
            assert_eq!(uses(&e, "tadhg"), 6 + n);
        }
        // The cursor goes to another line, or to a new field.
        for before in ["Tadhg \nsee you soon ", ""] {
            start(&mut e);
            e.discard_pending_observation();
            e.set_context_text(before);
            go_on(&mut e, &["maybe", "later"]);
            assert_eq!(uses(&e, "tadhg"), 9);
        }
        start(&mut e);
        e.on_word_deleted_matching("Tadhg");
        e.reset_sentence();
        go_on(&mut e, &["maybe", "later"]);
        assert_eq!(uses(&e, "tadhg"), 9);
        // The sentence is started over, which says nothing about the name.
        e.set_context_text("");
        for word in ["ask", "tadhg"] {
            tap_word(&mut e, word, 0.0, 0.0);
            e.commit_word(5_000);
        }
        e.on_word_deleted_matching("Tadhg");
        e.on_word_deleted_matching("ask");
        go_on(&mut e, &["maybe", "later"]);
        assert_eq!(uses(&e, "tadhg"), 9);
        // The name gets an ending.
        start(&mut e);
        e.seed_prefix("Tadhg", "", 6_000);
        e.push_apostrophe();
        tap_word(&mut e, "s", 0.0, 0.0);
        assert_eq!(e.commit_word(7_000).committed, "Tadhg's");
        e.reset_sentence();
        assert_eq!(uses(&e, "tadhg"), 9);
    }

    #[test]
    fn a_name_that_is_replaced_is_doubted() {
        for before in ["", "Ok. ", "ask "] {
            let mut e = knows_tadhg();
            for backspace in [true, false] {
                e.reset_sentence();
                e.set_context_text(before);
                tap_word(&mut e, "tadhg", 0.0, 0.0);
                assert_eq!(e.commit_word(5_000).committed, "Tadhg");
                if backspace {
                    for left in ["Tadhg", "Tadh", "Ta", ""] {
                        e.on_char_deleted(&format!("{before}{left}"));
                    }
                } else {
                    e.on_word_deleted_matching("Tadhg");
                }
                tap_word(&mut e, "maybe", 0.0, 0.0);
                e.commit_word(6_000);
                e.reset_sentence();
            }
            assert_eq!(uses(&e, "tadhg"), 0, "{before:?}");
        }
    }

    #[test]
    fn a_split_that_is_deleted_and_typed_again_is_insisted_on() {
        for backspace in [true, false] {
            let mut e = shipped_engine();
            e.set_context_text("look ");
            tap_word(&mut e, "inthe", 0.0, 0.0);
            assert_eq!(e.commit_word(5_000).committed, "in the");
            if backspace {
                for left in ["look in the", "look in th", "look in ", "look i", "look "] {
                    e.on_char_deleted(left);
                }
            } else {
                e.on_word_deleted_matching("the");
                e.on_word_deleted_matching("in");
            }
            tap_word(&mut e, "inthe", 0.0, 0.0);
            e.commit_word(6_000);
            assert!(e.brain.is_anti_corrected("inthe", "in the", None), "{backspace}");
        }
    }

    /// `natalka` always gets replaced by `Natalia`, so only the user can tell that it is a word.
    #[test]
    fn deleting_a_correction_and_typing_the_same_again_settles_it() {
        let mut e = shipped_engine();
        let context = ["i", "talked", "to"];
        assert_eq!(use_word(&mut e, &context, "natalka"), "Natalia");
        let uses = |e: &FluxKeyEngine| e.brain.session_cache.get("natalia").map_or(0.0, |u| u.0).round();
        assert_eq!(uses(&e), 1.0);
        assert_eq!(use_word(&mut e, &context, "natalka"), "Natalia");
        assert_eq!(uses(&e), 1.0, "an unnoticed correction does not reinforce itself");

        e.set_context_text("i talked to ");
        tap_word(&mut e, "natalka", 0.0, 0.0);
        assert_eq!(e.commit_word(5_000).committed, "Natalia");
        // Backspacing over the word instead of swiping it away.
        for left in ["i talked to Natalia", "i talked to Natali", "i talked to N", "i talked to "] {
            e.on_char_deleted(left);
        }
        tap_word(&mut e, "natalka", 0.0, 0.0);
        assert_eq!(e.commit_word(7_000).committed, "natalka");
        e.reset_sentence();
        assert_eq!(use_word(&mut e, &context, "natalka"), "natalka", "learned");
        assert_eq!(use_word(&mut e, &context, "natalia"), "Natalia", "still a word");
    }

    /// Slips that the keyboard corrects, and that stay corrected for whoever only looks at the alternatives.
    const SLIPS: &[(&str, &str)] =
        &[("thr", "the"), ("goimg", "going"), ("abput", "about"), ("knpw", "know"), ("thimgs", "things"), ("peiple", "people")];

    /// Types `keys` after `before` and swipes down until `stop` says so. Returns the words swiped to.
    fn swipe(e: &mut FluxKeyEngine, before: &str, keys: &str, mut stop: impl FnMut(&str) -> bool) -> Vec<String> {
        e.reset_sentence();
        e.set_context_text(before);
        tap_word(e, keys, 0.0, 0.0);
        e.commit_word(5_000);
        let mut seen = Vec::new();
        while !seen.last().is_some_and(|w: &String| stop(w)) {
            assert!(seen.len() < 40, "{keys}: {seen:?}");
            seen.push(e.cycle_next_candidate().unwrap().1);
        }
        seen
    }

    fn reloaded(e: &mut FluxKeyEngine) -> FluxKeyEngine {
        let mut e2 = shipped_engine();
        e2.load_brain_bytes(&e.save_brain_bytes()).unwrap();
        e2
    }

    #[test]
    fn looking_at_the_alternatives_does_not_end_a_correction() {
        for &(keys, right) in SLIPS {
            // All the way round, and to some other word.
            for round in [true, false] {
                let mut e = shipped_engine();
                let stop = |w: &str| if round { w == right } else { w != right && w != keys };
                let seen = swipe(&mut e, "with ", keys, stop);
                assert!(!round || seen.iter().any(|w| w == keys), "{keys} is offered on the way: {seen:?}");
                assert!(e.brain.anti_corrections.is_empty(), "nothing is settled yet");
                e.reset_sentence();
                assert!(e.brain.anti_corrections.is_empty(), "{:?}", e.brain.anti_corrections);
                let mut e = reloaded(&mut e);
                if round {
                    assert_eq!(use_word(&mut e, &["with"], keys), right);
                }
                assert_ne!(use_word(&mut e, &["so"], keys), keys);
            }
        }
    }

    #[test]
    fn only_going_back_to_the_keys_ends_a_correction_and_picking_the_word_brings_it_back() {
        for &(keys, right) in SLIPS {
            let mut e = shipped_engine();
            swipe(&mut e, "with ", keys, |w| w == keys);
            e.reset_sentence();
            assert!(e.brain.is_anti_corrected(keys, right, None));
            let mut e = reloaded(&mut e);
            assert_eq!(use_word(&mut e, &["with"], keys), keys);
            swipe(&mut e, "with ", keys, |w| w == right);
            e.reset_sentence();
            assert!(!e.brain.is_anti_corrected(keys, right, Some("with")), "{keys}");
        }
    }

    #[test]
    fn a_swipe_is_settled_once_whatever_comes_after_it() {
        let banned = |e: &FluxKeyEngine| e.brain.anti_corrections.get(&("goimg".into(), "going".into(), 0)).copied();
        let once = Some(4.5);
        let to_keys = |e: &mut FluxKeyEngine| swipe(e, "with ", "goimg", |w| w == "goimg");

        // The next word, or the cursor goes elsewhere.
        let mut e = shipped_engine();
        to_keys(&mut e);
        tap_word(&mut e, "home", 0.0, 0.0);
        assert_eq!(banned(&e), None);
        e.commit_word(6_000);
        e.reset_sentence();
        assert_eq!(banned(&e), once);
        let mut e = shipped_engine();
        to_keys(&mut e);
        e.discard_pending_observation();
        e.reset_sentence();
        assert_eq!(banned(&e), once);

        // Several times round.
        let mut e = shipped_engine();
        let mut seen = 0;
        swipe(&mut e, "with ", "goimg", |w| {
            seen += usize::from(w == "goimg");
            seen == 3
        });
        e.reset_sentence();
        assert_eq!(banned(&e), once);

        // The word was deleted, so it was not what the user wanted after all. The same keys again are.
        let mut e = shipped_engine();
        to_keys(&mut e);
        e.on_word_deleted_matching("goimg");
        assert_eq!(use_word(&mut e, &["with"], "goimg"), "going");
        let mut e = shipped_engine();
        to_keys(&mut e);
        e.on_word_deleted_matching("goimg");
        tap_word(&mut e, "goimg", 0.0, 0.0);
        assert_eq!(e.commit_word(7_000).committed, "goimg");
        // Another alternative that was deleted for the keys.
        let mut e = shipped_engine();
        let other = swipe(&mut e, "with ", "goimg", |w| w != "going" && w != "goimg").pop().unwrap();
        e.on_word_deleted_matching(&other);
        tap_word(&mut e, "goimg", 0.0, 0.0);
        assert_eq!(e.commit_word(7_000).committed, "goimg");
        assert!(e.brain.is_anti_corrected("goimg", &other, None) && banned(&e) == once);

        // Back at a word that was learned long ago.
        let mut e = shipped_engine();
        e.set_context_text("");
        for word in ["goimg", "home"] {
            tap_word(&mut e, word, 0.0, 0.0);
            e.commit_word(5_000);
        }
        e.on_word_deleted_matching("home");
        let uses = |e: &FluxKeyEngine| e.brain.session_cache.get("going").map_or(0.0, |u| u.0).round();
        assert_eq!(uses(&e), 1.0);
        while e.cycle_next_candidate().unwrap().1 != "going" {}
        e.reset_sentence();
        assert_eq!((uses(&e), banned(&e)), (1.0, None));
    }

    #[test]
    fn swipe_up_after_swipe_down_turns_down_the_keyboards_word() {
        let mut e = shipped_engine();
        let other = swipe(&mut e, "with ", "goimg", |w| w != "going" && w != "goimg").pop().unwrap();
        assert_eq!(e.revert_and_learn_last().unwrap(), (other.clone(), "goimg".into(), true));
        assert!(e.brain.is_anti_corrected("goimg", "going", None));
        e.reset_sentence();
        assert!(!e.brain.is_anti_corrected("goimg", &other, None));
        assert_eq!(e.brain.learned_words["goimg"].pinned, true);
    }

    #[test]
    fn swiping_all_the_way_round_does_not_doubt_the_users_own_word() {
        let mut e = knows_tadhg();
        swipe(&mut e, "ask ", "tadhg", |w| w == "Tadhg");
        e.reset_sentence();
        assert_eq!(uses(&e, "tadhg"), 4);
        swipe(&mut e, "ask ", "tadhg", |w| w != "Tadhg");
        e.reset_sentence();
        assert_eq!(uses(&e, "tadhg"), 2);
    }

    #[test]
    fn changing_the_word_changes_what_is_learned() {
        let pick = |keys: &str, want: &str| {
            let mut e = shipped_engine();
            e.set_context_words(&["the".to_string()]);
            tap_word(&mut e, keys, 0.0, 0.0);
            e.commit_word(5_000);
            for _ in 0..8 {
                if e.cycle_next_candidate().is_some_and(|(_, now)| now.eq_ignore_ascii_case(want)) {
                    e.reset_sentence();
                    return e;
                }
            }
            panic!("{keys}: {want} is not offered");
        };
        // An unknown literal swiped down to a real word, and the other way round.
        assert!(pick("regex", "reyes").brain.session_cache.contains_key("reyes"));
        let brain = pick("jsut", "jsut").brain;
        assert!(!brain.session_cache.contains_key("jsut") && brain.learned_words.is_empty(), "a known misspelling");
    }

    #[test]
    fn deleting_half_of_a_split_leaves_the_other_half_as_context() {
        let mut e = shipped_engine();
        e.set_context_words(&["look".to_string()]);
        tap_word(&mut e, "inthe", 0.0, 0.0);
        assert_eq!(e.commit_word(5_000).committed, "in the");
        e.on_word_deleted_matching("the");
        assert_eq!(e.decoder.preceding_words(0), (Some("in".to_string()), Some("look".to_string())));
        e.on_word_deleted_matching("in");
        assert_eq!(e.decoder.preceding_words(0).0.as_deref(), Some("look"));
    }

    #[test]
    fn possessive_its_follows_a_preposition() {
        let mut e = shipped_engine();
        for preposition in ["on", "of", "into", "under", "through", "around"] {
            assert_eq!(typed(&mut e, &[preposition], "its", 0.0, 0.0), "its", "{preposition}");
        }
        assert_eq!(typed(&mut e, &["i", "think"], "its", 0.0, 0.0), "it's");
    }

    #[test]
    fn everyday_words_are_well_formed() {
        let mut seen = std::collections::HashSet::new();
        let lexicon = crate::lexicon::Lexicon::built_in_minimal();
        for (word, lp) in crate::lexicon::everyday_words() {
            assert!(seen.insert(word), "{word} is listed twice");
            assert!((-13.0..-5.0).contains(&lp), "{word} {lp}");
            assert!(lexicon.lookup_alpha(&alpha_key(word)).is_some(), "{word}");
        }
    }

    /// The word shown while typing is the one that space commits.
    #[test]
    fn preview_agrees_with_commit_on_clean_words() {
        let mut e = shipped_engine();
        for word in ["thx", "demotivated", "hello", "teh", "sooo"] {
            let shown = tap_word(&mut e, word, 0.0, 0.0);
            assert_eq!(e.commit_word(5_000).committed, shown, "{word}");
            e.reset_sentence();
        }
    }
}
