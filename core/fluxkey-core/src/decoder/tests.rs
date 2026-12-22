//! The formula with the language model.

use super::*;

fn candidate(word: &str, touch: f32, ngram: f32) -> Candidate {
    Candidate {
        word: word.into(),
        score: touch + W_LM * ngram,
        spatial_score: touch,
        lm_score: ngram,
        personal_score: 0.0,
        is_split: word.contains(' '),
        is_learned: false,
    }
}

/// `the`, `then` and `they` are close, `tree` is not asked about.
fn four() -> Vec<Candidate> {
    vec![candidate("the", -1.0, -3.0), candidate("then", -1.0, -4.0), candidate("they", -1.5, -4.0), candidate("tree", -3.0, -6.0)]
}

fn blended(mut candidates: Vec<Candidate>, close: &[usize], next: &[(&str, f32, bool)]) -> Vec<Candidate> {
    blend(&mut candidates, close, &ModelScores::with(next, &[]), &Lexicon::built_in_minimal());
    candidates
}

fn score_of(candidates: &[Candidate], word: &str) -> f32 {
    candidates.iter().find(|c| c.word == word).unwrap().score
}

#[test]
fn all_candidates_get_the_same_formula() {
    let got = blended(four(), &[0, 1, 2], &[("the", -9.0, true), ("then", -1.0, true), ("they", -5.0, true)]);
    let want = |touch: f32, ngram: f32, next: f32| touch + 0.36 * ngram + 0.30 * next;
    for (word, score) in [
        ("the", want(-1.0, -3.0, -9.0)),
        ("then", want(-1.0, -4.0, -1.0)),
        ("they", want(-1.5, -4.0, -5.0)),
        // Nobody asked about it.
        ("tree", want(-3.0, -6.0, -6.0)),
    ] {
        assert!((score_of(&got, word) - score).abs() < 1e-5, "{word}: {got:?}");
    }
    assert_eq!(got[0].word, "then");
    assert!(got.windows(2).all(|w| w[0].score >= w[1].score));
    // What it shows as its language score still belongs to the sum.
    assert!(got.iter().all(|c| (c.spatial_score + W_LM * c.lm_score - c.score).abs() < 1e-5));
}

#[test]
fn without_an_answer_nothing_changes() {
    let before: Vec<f32> = four().iter().map(|c| c.score).collect();
    let words = [
        &[][..],
        &[("other", -1.0, true)],
        &[("the", f32::NEG_INFINITY, true), ("then", f32::NAN, true), ("they", f32::INFINITY, false)],
    ];
    for next in words {
        let after: Vec<f32> = blended(four(), &[0, 1, 2], next).iter().map(|c| c.score).collect();
        assert_eq!(before, after, "{next:?}");
    }
    // An answer about a word that was not asked about is not one.
    assert_eq!(before[3], score_of(&blended(four(), &[0, 1, 2], &[("tree", -1.0, true)]), "tree"));
}

#[test]
fn missing_and_unfinished_scores_fall_back_to_the_ngrams() {
    let ngram_only = |ngram: f32| 0.66 * ngram;
    let got = blended(
        four(),
        &[0, 1, 2],
        &[("the", -2.0, true), ("then", -1.0, false), ("they", f32::NEG_INFINITY, true)],
    );
    // `then` is at most as probable as its beginning, and that says nothing here.
    assert!((score_of(&got, "then") - (-1.0 + ngram_only(-4.0))).abs() < 1e-5);
    assert!((score_of(&got, "they") - (-1.5 + ngram_only(-4.0))).abs() < 1e-5);
    // Here it does.
    let got = blended(four(), &[0, 1], &[("the", -2.0, true), ("then", -8.0, false)]);
    assert!((score_of(&got, "then") - (-1.0 - 0.36 * 4.0 - 0.30 * 8.0)).abs() < 1e-5);
    assert!(got.iter().all(|c| c.score.is_finite()));
}

#[test]
fn words_the_model_cannot_know_are_only_lifted() {
    let low = |word: &str, is_learned: bool| {
        let mut c = candidate(word, -1.0, -4.0);
        c.is_learned = is_learned;
        let got = blended(vec![candidate("the", -1.0, -3.0), c.clone()], &[0, 1], &[("the", -3.0, true), (word, -15.0, true)]);
        let lifted = blended(vec![c], &[0], &[(word, -1.0, true)]);
        assert!((score_of(&lifted, word) - (-1.0 - 0.36 * 4.0 - 0.30)).abs() < 1e-5, "{word}");
        score_of(&got, word) - (-1.0 - 0.36 * 4.0)
    };
    assert!((low("then", false) + 0.30 * 15.0).abs() < 1e-5);
    assert!((low("then", true) + 0.30 * 4.0).abs() < 1e-5, "learned");
    assert!((low("skibidi", false) + 0.30 * 4.0).abs() < 1e-5, "not in the lexicon");
    // Two words that were typed as one are judged as such, although no lexicon has both together.
    assert!((low("in the", false) + 0.30 * 15.0).abs() < 1e-5);
}
