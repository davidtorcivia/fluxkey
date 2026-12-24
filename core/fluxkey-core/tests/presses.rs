//! Real keys: what is typed is known for certain, and what a slip looks like is a matter of which key and when.

use fluxkey_core::types::letter_idx;
use fluxkey_core::{CommitAction, FluxKeyEngine, LetterCase, TapPoint};

const GAP: u64 = 130;

struct Typist {
    e: FluxKeyEngine,
    now: u64,
}

impl Typist {
    fn new() -> Self {
        let assets = concat!(env!("CARGO_MANIFEST_DIR"), "/../../android/app/src/main/assets");
        let mut e = FluxKeyEngine::new();
        e.load_lexicon_file(format!("{assets}/lexicon.flx")).unwrap();
        e.load_ngram_file(format!("{assets}/ngram.fln")).unwrap();
        Self { e, now: 10_000 }
    }

    /// Capitals are typed with Shift held. Returns the word so far and what it would become.
    fn keys(&mut self, keys: &str) -> (String, String) {
        self.keys_after(&keys.chars().map(|c| (c, GAP)).collect::<Vec<_>>())
    }

    fn keys_after(&mut self, keys: &[(char, u64)]) -> (String, String) {
        let mut out = Default::default();
        for &(c, gap) in keys {
            self.now += gap;
            let is_capital = c.is_ascii_uppercase();
            let case = if is_capital { LetterCase::Shift } else { LetterCase::Lower };
            out = self.e.push_press(c, self.now, case, is_capital);
        }
        out
    }

    fn space(&mut self) -> CommitAction {
        self.space_after(GAP)
    }

    fn space_after(&mut self, gap: u64) -> CommitAction {
        self.now += gap;
        self.e.commit_word(self.now)
    }

    fn enter(&mut self) -> CommitAction {
        self.now += GAP;
        self.e.commit_word_on_enter(self.now)
    }

    fn word(&mut self, keys: &str) -> CommitAction {
        self.keys(keys);
        self.space()
    }

    /// Each word with a space after it. Returns the last one.
    fn text(&mut self, words: &str) -> CommitAction {
        words.split(' ').map(|w| self.word(w)).last().unwrap()
    }

    /// The last finished words.
    fn finished(&self) -> Vec<&str> {
        self.e.decoder.lattice.iter().map(|s| s.committed.as_str()).collect()
    }

    fn fresh(&mut self) -> &mut Self {
        self.e.reset_sentence();
        self.now += 3000;
        self
    }

    /// On glass, in the middle of the keys.
    fn taps(&mut self, keys: &str) {
        for c in keys.chars() {
            self.now += GAP;
            let g = self.e.spatial.layout[letter_idx(c).unwrap()];
            self.e.push_letter(TapPoint::simple(g.x, g.y, self.now), LetterCase::Lower);
        }
    }
}

fn pair(a: &str, b: &str) -> Option<(String, String)> {
    Some((a.to_string(), b.to_string()))
}

#[test]
fn the_word_so_far_is_always_the_keys() {
    let mut t = Typist::new();
    // The glass has learned that this thumb lands far to the left of everything.
    for g in t.e.spatial.gaussians.iter_mut().flatten() {
        g.mean_x -= 0.1;
    }
    for word in ["qwertyuiop", "asdfghjkl", "zxcvbnm", "tge", "Tge"] {
        assert_eq!(t.fresh().keys(word).0, word);
        assert_eq!(t.space().raw_literal, word);
    }
    t.fresh().keys("ab");
    for odd in ['1', '\'', ' ', '\0', '\u{e9}', '\u{1F600}'] {
        assert_eq!(t.e.push_press(odd, t.now, LetterCase::Lower, false).0, "ab", "{odd:?} is no letter");
    }
}

#[test]
fn slips_are_put_right() {
    let mut t = Typist::new();
    for (keys, want) in [("tge", "the"), ("becausw", "because"), ("peple", "people"), ("wrold", "world")] {
        assert_eq!(t.fresh().word(keys).committed, want);
    }
    // Two keys that came down together, whichever was first. Nothing else has to be wrong for that.
    for (one, two) in [('r', 't'), ('t', 'r')] {
        t.fresh().keys_after(&[('w', GAP), ('o', GAP), (one, GAP), (two, 20), ('k', GAP)]);
        assert_eq!(t.space().committed, "work");
        assert!(t.e.decoder.lattice.last().unwrap().candidates[0].spatial_score > -1.0, "{one}{two}");
    }
    // A key that bounced.
    t.fresh().keys_after(&[('w', GAP), ('o', GAP), ('o', 20), ('r', GAP), ('k', GAP)]);
    assert_eq!(t.space().committed, "work");
}

#[test]
fn time_tells_a_double_letter_from_a_bounce() {
    let mut t = Typist::new();
    let mut last_o_after = |gap| {
        t.fresh().text("it is");
        t.keys_after(&[('t', GAP), ('o', GAP), ('o', gap)]);
        t.space();
        t.e.decoder.lattice.last().unwrap().candidates.iter().find(|c| c.word == "to").map(|c| c.score)
    };
    let (bounced, slow) = (last_o_after(20).unwrap(), last_o_after(GAP).unwrap_or(f32::MIN));
    assert!(bounced > slow + 2.0, "{bounced} {slow}");
}

#[test]
fn right_words_stay() {
    let mut t = Typist::new();
    for text in ["i will be there in the morning", "we had a good time at the park", "he was not here when you came"] {
        t.fresh();
        for word in text.split(' ') {
            assert!(t.word(word).committed.eq_ignore_ascii_case(word), "{word} in {text}");
        }
        assert!(t.finished().join(" ").to_lowercase().ends_with(text), "{text}");
    }
}

#[test]
fn backspace_takes_one_press_away() {
    let mut t = Typist::new();
    t.keys("thw");
    assert_eq!(t.e.pop_tap().0, "th");
    assert_eq!(t.keys("e"), ("the".to_string(), "the".to_string()));
    // The key before the last is still known to have come along with another one.
    t.fresh().keys_after(&[('w', GAP), ('o', GAP), ('t', GAP), ('r', 20), ('k', GAP), ('k', GAP)]);
    t.e.pop_tap();
    assert_eq!(t.space().committed, "work");
}

#[test]
fn a_word_goes_on_after_it_was_picked_up() {
    let mut t = Typist::new();
    for g in t.e.spatial.gaussians.iter_mut().flatten() {
        g.mean_x -= 0.1;
    }
    t.e.seed_prefix("tomor", "see you", t.now);
    assert_eq!(t.keys("ro").0, "tomorro");
    let act = t.space();
    assert_eq!((act.raw_literal.as_str(), act.committed.as_str()), ("tomorro", "tomorrow"));
}

#[test]
fn glass_and_keys_share_a_word_but_not_what_is_learned_about_touch() {
    let mut t = Typist::new();
    t.taps("tom");
    t.keys("orow");
    assert_eq!(t.space().committed, "tomorrow");
    t.fresh().keys("tom");
    t.taps("orow");
    let act = t.space();
    assert_eq!(act.committed, "tomorrow");
    let before = format!("{:?}", t.e.spatial.gaussians);
    t.word("and");
    t.e.flush_pending_observation();
    assert_eq!(format!("{:?}", t.e.spatial.gaussians), before);
}

#[test]
fn presses_never_change_the_touch_model() {
    let mut t = Typist::new();
    // As it is in use: this thumb has its habits.
    for _ in 0..30 {
        t.fresh().taps("hello");
        t.space();
    }
    t.e.flush_pending_observation();
    let words = "the quick brown fox jumps over the lazy dog and we will see you tomorow at tge park for soem";
    let before = format!("{:?}", t.e.spatial);
    let known = t.e.brain.stats.total_words;
    for _ in 0..50 {
        t.fresh().text(words);
        t.e.revert_and_learn_last();
    }
    t.e.flush_pending_observation();
    assert_eq!(t.e.brain.stats.total_words - known, 1000);
    assert_eq!(format!("{:?}", t.e.spatial), before);
}

#[test]
fn presses_teach_words() {
    let mut t = Typist::new();
    for _ in 0..3 {
        t.fresh().text("we saw zorbix today");
    }
    t.e.flush_pending_observation();
    assert!(t.e.brain.learned_words.contains_key("zorbix"));
    assert_eq!(t.fresh().word("zorbux").committed, "zorbix");
}

#[test]
fn a_space_in_the_middle_of_a_word_goes_away() {
    let mut t = Typist::new();
    t.word("see");
    t.word("tomo");
    let act = t.word("rrow");
    assert!(act.merged_prev_word);
    assert_eq!(act.committed, "tomorrow");
}

#[test]
fn a_capital_inside_a_sentence_is_mostly_a_name() {
    for (before, typed, want) in [
        ("we saw", "yair", "hair"),
        ("we saw", "Yair", "Yair"),
        ("we saw", "stormblood", "storm blood"),
        ("we saw", "Stormblood", "Stormblood"),
        ("we saw", "STORMBLOOD", "STORMBLOOD"),
        // Names that somebody knows, contractions and clear slips are still put right.
        ("we went to", "Lonfon", "London"),
        ("i think they", "Dont", "Don't"),
        ("we saw", "Peolpe", "People"),
        // Anything can have a capital here.
        ("", "Stormblood", "Storm blood"),
        ("WE SAW", "STORMBLOOD", "STORM BLOOD"),
    ] {
        let mut t = Typist::new();
        if !before.is_empty() {
            t.text(before);
        }
        assert_eq!(t.word(typed).committed, want, "{before} {typed}");
    }
    // Glass knows no more than before.
    let on_glass = |first: LetterCase| {
        let mut t = Typist::new();
        t.text("we saw");
        for (i, c) in "yair".chars().enumerate() {
            t.now += GAP;
            let g = t.e.spatial.layout[letter_idx(c).unwrap()];
            t.e.push_letter(TapPoint::simple(g.x, g.y, t.now), if i == 0 { first } else { LetterCase::Lower });
        }
        t.space();
        t.e.decoder.lattice.last().unwrap().candidates.iter().map(|c| c.score).collect::<Vec<_>>()
    };
    assert_eq!(on_glass(LetterCase::Shift), on_glass(LetterCase::Lower));
}

#[test]
fn a_late_shift_leaves_one_capital() {
    let mut t = Typist::new();
    for (typed, want) in [("THe", "The"), ("LOndon", "London"), ("WHat", "What"), ("HIs", "His"), ("WAs", "Was")] {
        let act = t.fresh().word(typed);
        assert_eq!((act.committed.as_str(), act.raw_literal.as_str()), (want, typed));
        assert!(act.was_autocorrected, "{typed} can be brought back");
    }
    assert_eq!(t.fresh().word("THsi").committed, "This", "a slip in it as well");
    for typed in ["IDs", "PCs", "TVs", "MPs", "DJs", "CDs", "THE", "iPhone", "McDonald", "PhD", "OK"] {
        assert_eq!(t.fresh().word(typed).committed, typed);
    }
    // Nobody knows them with one capital, or they are initials with an ending.
    for typed in ["MSc", "BSc", "DMed", "DMing", "IDed", "OKed", "KOed", "ODed", "IMed", "IDing", "OSs", "KVm", "ZOrbix"] {
        assert_eq!(t.fresh().word(typed).committed, typed);
        t.fresh().text("i got my");
        assert_eq!(t.word(typed).committed, typed);
    }
    // Such capitals are learned at once.
    let mut other = Typist::new();
    other.word("DMed");
    other.e.flush_pending_observation();
    assert_eq!(other.e.brain.learned_words["dmed"].canonical, "DMed");
    for (typed, want) in [("USed", "Used"), ("BEing", "Being"), ("NEed", "Need"), ("OKay", "Okay"), ("THw", "The")] {
        assert_eq!(t.fresh().word(typed).committed, want);
    }
    // Two single taps on Shift are no accident.
    t.fresh();
    for (c, case) in [('t', LetterCase::Shift), ('h', LetterCase::Shift), ('e', LetterCase::Lower)] {
        t.now += GAP;
        t.e.push_press(c, t.now, case, false);
    }
    assert_eq!(t.space().committed, "THe");
}

#[test]
fn a_second_capital_that_the_user_brings_back_stays() {
    let mut t = Typist::new();
    t.word("THe");
    assert_eq!(t.e.revert_and_learn_last(), Some(("The".into(), "THe".into(), false)));
    assert_eq!(t.fresh().word("THe").committed, "THe");
    assert_eq!(t.fresh().word("the").committed, "the", "the word itself is written as before");
    assert_eq!(t.fresh().word("WHat").committed, "What");
    t.fresh().word("XYlo");
    assert!(t.e.revert_and_learn_last().is_some());
    assert_eq!(t.fresh().word("XYlo").committed, "XYlo");
}

#[test]
fn enter_changes_no_word_that_exists() {
    let mut t = Typist::new();
    // With Space, this is where a second look at the word before changes it.
    let mut last = |enter: bool, words: &str| {
        t.fresh();
        let (before, last) = words.rsplit_once(' ').unwrap();
        t.text(before);
        t.keys(last);
        let act = if enter { t.enter() } else { t.space() };
        (act.committed, act.retroactive.is_some() || act.merged_prev_word || act.moved_space)
    };
    for words in ["th ecat", "see tomo rrow", "i will be their soon"] {
        assert!(!last(true, words).1, "{words}");
    }
    assert!(last(false, "th ecat").1);
    assert_eq!(last(true, "i like teh").0, "the");
    assert_eq!(last(true, "i dont").0, "don't");
    // Whatever stands before it.
    for word in ["form", "were", "hell", "fro", "ill"] {
        for before in ["i got it", "we", "how are"] {
            assert_eq!(last(true, &format!("{before} {word}")).0, word, "after {before}");
        }
    }
}

#[test]
fn a_space_that_is_off_by_one_letter_moves() {
    let mut t = Typist::new();
    // How long after the last letter the space came, and the next letter after that.
    for (typed, now, gaps) in [
        ("th ecat", ["the", "cat"], (GAP, 30)),
        ("thec at", ["the", "cat"], (30, GAP)),
        ("i nLondon", ["in", "London"], (GAP, 30)),
        ("wantt o", ["want", "to"], (30, GAP)),
        ("pineapplep izza", ["pineapple", "pizza"], (30, GAP)),
        // Slowly, if there is no doubt.
        ("th ecat", ["the", "cat"], (GAP, GAP)),
        ("yo ucan", ["you", "can"], (GAP, GAP)),
    ] {
        t.fresh();
        let (first, second) = typed.split_once(' ').unwrap();
        t.keys(first);
        let before = t.space_after(gaps.0).committed;
        t.keys_after(&second.chars().enumerate().map(|(i, c)| (c, if i == 0 { gaps.1 } else { GAP })).collect::<Vec<_>>());
        let act = t.space();
        let finished = t.finished().join(" ").to_lowercase();
        assert!(finished.ends_with(&now.join(" ").to_lowercase()), "{typed} {finished}");
        assert_eq!((act.committed.as_str(), act.raw_literal.as_str()), (now[1], second));
        assert!(act.was_autocorrected);
        // If the word before had lost its extra letter already, only this one changes.
        assert_eq!(act.moved_space, !before.eq_ignore_ascii_case(now[0]), "{typed}");
        if let Some(edit) = act.retroactive {
            assert_eq!((edit.words_back, edit.old_word), (1, before));
            assert_eq!(edit.new_word.to_lowercase(), now[0]);
        }
    }
}

#[test]
fn between_words_that_exist_only_time_moves_a_space() {
    let mut t = Typist::new();
    // `see it on` with the space before the t. Both `i` and `ton` exist.
    let mut type_with = |gap: u64| {
        t.fresh().text("you can see i");
        t.keys_after(&[('t', gap), ('o', GAP), ('n', GAP)]);
        t.space().moved_space
    };
    assert!(type_with(30));
    assert!(!type_with(GAP));
    // Right text stays, however fast.
    for text in ["when u here he can do it so as u can", "are you at home or at work now", "as i am on a train"] {
        t.fresh();
        for word in text.split(' ') {
            t.keys_after(&word.chars().map(|c| (c, 40)).collect::<Vec<_>>());
            assert!(!t.space_after(40).moved_space, "{word}");
        }
    }
}

#[test]
fn a_moved_space_goes_back_and_stays_there() {
    let mut t = Typist::new();
    let first = t.word("th").committed;
    assert!(t.word("ecat").moved_space);
    let then = format!("{first} ecat");
    assert_eq!(t.e.revert_and_learn_last(), Some(("the cat".into(), then.clone(), false)));
    assert_eq!(t.finished().join(" "), then);
    t.fresh().word("th");
    assert!(!t.word("ecat").moved_space);

    // Also when the next word has begun, and when the text could not be changed.
    let mut t = Typist::new();
    t.text("yo ucan");
    t.keys("sle");
    let (now, _) = t.e.take_back_previous().unwrap();
    assert_eq!(now, "you can");
    assert_eq!(t.keys("ep").0, "sleep");
    let mut t = Typist::new();
    let old = { t.word("th"); t.word("ecat").retroactive.unwrap().old_word };
    t.e.revert_retroactive_in_lattice(&old, false);
    assert_eq!(t.finished(), [old.as_str(), "ecat"]);
    t.fresh().word("th");
    assert!(t.word("ecat").moved_space, "nobody turned it down");
}

#[test]
fn a_moved_space_goes_back_as_a_whole() {
    let is_fragment = |t: &Typist| {
        ["yo", "ucan"].iter().any(|w| t.e.brain.learned_words.contains_key(*w) || t.e.brain.unknown_words.contains_key(*w))
    };
    // One more word may follow, finished or not, and a comma after it.
    for (word, open) in [("sleep", ""), ("sleep", "no"), ("slepe", "")] {
        let mut t = Typist::new();
        t.text("yo ucan");
        t.word(word);
        t.keys(open);
        if word == "slepe" {
            assert_eq!(t.e.take_back_previous(), pair("sleep", "slepe"));
        }
        assert_eq!(t.e.take_back_previous(), pair(&format!("you can {word}"), &format!("yo ucan {word}")));
        assert_eq!(t.finished(), ["yo", "ucan", word]);
        assert_eq!(t.e.decoder.sentence_words, ["yo", "ucan", word]);
        assert_eq!(t.e.take_back_previous(), None);
        assert_eq!(t.keys("w").0, format!("{open}w"));
        t.space();
        t.e.flush_pending_observation();
        assert!(!is_fragment(&t));
        t.fresh().text("yo");
        assert!(!t.word("ucan").moved_space, "it was turned down");
    }
    // At once.
    let mut t = Typist::new();
    t.text("yo ucan");
    t.keys("sle");
    assert_eq!(t.e.take_back_previous(), pair("you can", "yo ucan"));
    t.word("ep");
    t.e.flush_pending_observation();
    assert!(!is_fragment(&t));
    assert_eq!(t.e.brain.session_cache.keys().collect::<Vec<_>>(), ["sleep"]);

    let mut t = Typist::new();
    t.text("yo ucan sleep now");
    assert_eq!(t.e.take_back_previous(), None, "too long ago");

    // One of the two words is gone, or is another one now.
    let mut t = Typist::new();
    t.text("yo ucan");
    t.e.on_word_deleted_matching("can");
    assert_eq!(t.e.take_back_previous(), None);
    t.e.revert_and_learn_last();
    assert_eq!(t.finished(), ["you"]);
    let mut t = Typist::new();
    t.text("yo ucan");
    t.e.set_context_text("we can ");
    assert_eq!(t.e.take_back_previous(), None);
    let mut t = Typist::new();
    t.text("th eback");
    assert_eq!(t.finished(), ["the", "back"]);
    assert!(t.word("space").merged_prev_word);
    assert_eq!(t.e.take_back_previous(), pair("backspace", "back space"));
    assert_eq!(t.e.take_back_previous(), None);
}

#[test]
fn the_newest_change_is_taken_back_while_the_next_word_is_open() {
    let mut t = Typist::new();
    t.text("a quikc");
    t.keys("bro");
    assert_eq!(t.e.take_back_previous(), pair("quick", "quikc"));
    assert_eq!(t.finished(), ["a", "quikc"]);
    assert_eq!(t.e.take_back_previous(), None);
    assert_eq!(t.keys("wn").0, "brown", "the open word is as it was");
    assert_eq!(t.space().committed, "brown");
    assert_eq!(t.fresh().word("quikc").committed, "quikc", "it is learned");
}

#[test]
fn one_more_finished_word_may_be_in_between() {
    let mut t = Typist::new();
    t.text("a quikc brown");
    t.keys("fo");
    assert_eq!(t.e.take_back_previous(), pair("quick brown", "quikc brown"));
    assert_eq!(t.finished(), ["a", "quikc", "brown"]);
    let mut t = Typist::new();
    t.text("a quikc brown fox");
    t.keys("ju");
    assert_eq!(t.e.take_back_previous(), None, "too long ago");
    // The last word first, then the one before it.
    let mut t = Typist::new();
    t.text("a quikc brpwn");
    assert_eq!(t.e.take_back_previous(), pair("brown", "brpwn"));
    assert_eq!(t.e.take_back_previous(), pair("quick brpwn", "quikc brpwn"));
    assert_eq!(t.e.take_back_previous(), None);
}

/// Types until the next word changes the one before.
fn with_second_look(t: &mut Typist) -> (String, String, String) {
    for (before, first, second) in [
        ("i want to", "god", "home"),
        ("i will", "bee", "there"),
        ("are you", "gong", "home"),
        ("he was", "gong", "to"),
        ("i", "wad", "there"),
        ("we", "wre", "going"),
        ("i think", "thw", "same"),
        ("this is", "nit", "good"),
        ("this is", "bot", "good"),
        ("i do", "nit", "know"),
        ("i do", "nog", "know"),
        ("i am", "nit", "sure"),
        ("one", "if", "the"),
        ("some", "if", "the"),
        ("most", "if", "the"),
        ("out", "if", "the"),
        ("the end", "if", "the"),
        ("look", "st", "the"),
        ("part", "og", "the"),
    ] {
        t.fresh().text(before);
        t.word(first);
        let act = t.word(second);
        if let Some(r) = act.retroactive.filter(|_| !act.moved_space) {
            return (r.old_word, r.new_word, act.committed);
        }
    }
    panic!("no second look in any of them");
}

#[test]
fn a_second_look_is_taken_back_before_the_correction_itself() {
    let mut t = Typist::new();
    let (old, new, last) = with_second_look(&mut t);
    let uses = |t: &Typist| t.e.brain.session_cache.get(&new).map(|c| format!("{c:?}"));
    let before = uses(&t);
    t.keys("a");
    assert_eq!(t.e.take_back_previous(), pair(&format!("{new} {last}"), &format!("{old} {last}")));
    assert!(t.finished().ends_with(&[old.as_str(), last.as_str()]));
    assert_eq!(t.keys("n").0, "an");
    t.space();
    t.e.flush_pending_observation();
    assert_eq!(uses(&t), before, "what was taken back is not learned");
}

#[test]
fn a_private_field_forgets_what_was_taken_back() {
    let mut t = Typist::new();
    t.e.set_incognito(true);
    t.text("a quikc");
    assert_eq!(t.e.take_back_previous(), pair("quick", "quikc"));
    t.e.reset_sentence();
    t.e.set_incognito(false);
    assert_eq!(t.fresh().word("quikc").committed, "quick");
}

/// The user's words and rejected corrections, all of them.
fn taught(t: &Typist) -> (Vec<String>, Vec<String>) {
    let sorted = |mut all: Vec<String>| {
        all.sort();
        all
    };
    let brain = &t.e.brain;
    (
        sorted(brain.learned_words.iter().map(|w| format!("{w:?}")).collect()),
        sorted(brain.anti_corrections.iter().map(|a| format!("{a:?}")).collect()),
    )
}

#[test]
fn what_the_user_taught_last_can_be_taken_back() {
    fn up(t: &mut Typist) {
        t.e.revert_and_learn_last().unwrap();
    }
    fn up_later(t: &mut Typist) {
        t.e.take_back_previous().unwrap();
    }
    let nothing = |_: &mut Typist| {};
    // What is typed, what the user does then, and the word that this is about.
    type Do = fn(&mut Typist);
    let ways: [(Do, Do, &str); 12] = [
        (|t| drop(t.word("quikc")), up, "quikc"),
        (|t| drop(t.word("mczorb")), up, "mczorb"),
        (|t| drop(t.word("THe")), up, "THe"),
        (|t| drop((t.text("a quikc brown"), t.keys("fo"))), up_later, "quikc"),
        (|t| drop((t.text("yo ucan"), t.keys("fo"))), up_later, "yo ucan"),
        (|t| drop(t.text("yo ucan sleep")), up_later, "yo ucan"),
        (|t| drop(with_second_look(t)), up_later, ""),
        (nothing, |t| t.e.learn_word_explicit("McZorb"), "mczorb"),
        (nothing, |t| t.e.learn_late("Quikc", "", false), "quikc"),
        (nothing, |t| t.e.learn_late("THe", "", true), "THe"),
        (nothing, |t| t.e.learn_late("quikc", "quick", true), "quikc"),
        (nothing, |t| t.e.reject_late("yo ucan", "you can"), "yo ucan"),
    ];
    for (i, (typed, teach, word)) in ways.into_iter().enumerate() {
        for taught_before in [false, true] {
            let mut t = Typist::new();
            t.e.learn_word_explicit("McZorb");
            typed(&mut t);
            if taught_before && !word.is_empty() {
                t.e.brain.learn_word(word, Some("quack"), Some("a"));
                t.e.brain.learned_words.values_mut().for_each(|w| w.pinned = false);
                t.e.brain.keep_capitals(&word.to_uppercase());
            }
            let before = taught(&t);
            teach(&mut t);
            assert_ne!(taught(&t), before, "{i}");
            let lesson = t.e.newest_lesson();
            t.e.take_back_learning(lesson);
            assert_eq!(taught(&t), before, "{i}");
            // The way it was typed is not in the text any more, so nothing of it is learned later.
            t.e.flush_pending_observation();
            assert!(taught(&t).0.len() == before.0.len() && taught(&t).1 == before.1, "{i}");
            assert!(t.e.brain.unknown_words.get(word).is_none_or(|u| u.kept == 0), "{i}");
            t.e.take_back_learning(lesson);
            assert!(taught(&t).0.len() == before.0.len() && taught(&t).1 == before.1, "only once: {i}");
        }
    }
}

#[test]
fn a_second_look_that_stands_again_does_not_count_for_the_word_before_it() {
    let mut t = Typist::new();
    let (old, _, _) = with_second_look(&mut t);
    let uses = |t: &Typist| t.e.brain.session_cache.get(&old).map(|c| format!("{c:?}"));
    let before = uses(&t);
    t.e.take_back_previous().unwrap();
    t.e.take_back_learning(t.e.newest_lesson());
    t.e.flush_pending_observation();
    assert_eq!(uses(&t), before);
}

#[test]
fn only_the_newest_learning_is_taken_back() {
    let mut t = Typist::new();
    t.e.learn_word_explicit("zorbix");
    let first = t.e.newest_lesson();
    t.e.learn_word_explicit("mczorb");
    let second = t.e.newest_lesson();
    t.e.take_back_learning(first);
    assert_eq!(taught(&t).0.len(), 2);
    t.e.take_back_learning(second);
    t.e.take_back_learning(second);
    assert_eq!(taught(&t).0.len(), 1);
    t.e.take_back_learning(0);
    assert!(t.e.brain.learned_words.contains_key("zorbix"));

    // Something else was learned since: a word that stayed, one that was forgotten, one in a file.
    type Do = fn(&mut Typist);
    t.word("quikc");
    t.e.revert_and_learn_last();
    let others: [Do; 4] = [
        |t| drop((t.word("hello"), t.word("there"))),
        |t| assert!(t.e.forget_word_explicit("zorbix")),
        |t| assert!(t.e.remove_anti_correction("quikc", "quick")),
        |t| {
            let saved = t.e.save_brain_bytes();
            t.e.load_brain_bytes(&saved).unwrap();
        },
    ];
    for other in others {
        t.e.learn_word_explicit("mczorb");
        let count = t.e.brain.learned_words["mczorb"].count;
        let lesson = t.e.newest_lesson();
        other(&mut t);
        assert_eq!(t.e.newest_lesson(), 0);
        t.e.take_back_learning(lesson);
        assert_eq!(t.e.brain.learned_words["mczorb"].count, count);
    }

    let mut t = Typist::new();
    t.e.learn_word_explicit("quikc");
    let lesson = t.e.newest_lesson();
    t.e.set_incognito(true);
    t.e.learn_late("zylka", "", true);
    assert_eq!(t.e.newest_lesson(), 0);
    t.e.take_back_learning(lesson);
    t.e.set_incognito(false);
    t.e.take_back_learning(lesson);
    assert!(t.e.brain.learned_words.contains_key("quikc"));
    assert!(!t.e.brain.learned_words.contains_key("zylka"));
}

#[test]
fn lessons_are_taken_back_one_after_the_other() {
    let mut t = Typist::new();
    t.text("a quikc wrold");
    let nothing = taught(&t);
    t.e.revert_and_learn_last().unwrap();
    let (first, one) = (t.e.newest_lesson(), taught(&t));
    t.e.take_back_previous().unwrap();
    let second = t.e.newest_lesson();
    assert!(second > first && taught(&t) != one);
    t.e.take_back_learning(second);
    assert_eq!(taught(&t), one);
    // The word belongs to its lesson, also once it is finished for good.
    t.e.flush_pending_observation();
    assert_eq!(t.e.newest_lesson(), first);
    t.e.take_back_learning(first);
    assert_eq!(taught(&t), nothing);
    assert!(!t.e.brain.unknown_words.contains_key("wrold"));
    assert_eq!(t.fresh().word("wrold").committed, "world");

    // The first words are kept once there are many.
    let mut t = Typist::new();
    for i in 0..40 {
        t.e.learn_word_explicit(&"zy".repeat(i + 1));
    }
    for _ in 0..40 {
        t.e.take_back_learning(t.e.newest_lesson());
    }
    let left = taught(&t).0.len();
    assert!((1..40).contains(&left), "{left}");
}

#[test]
fn a_correction_that_is_gone_is_rejected_like_one_that_is_there() {
    let mut t = Typist::new();
    t.word("quikc");
    t.e.revert_and_learn_last().unwrap();
    let mut late = Typist::new();
    late.e.learn_late("quikc", "quick", true);
    assert_eq!(taught(&t), taught(&late));
    let mut late = Typist::new();
    late.e.reject_late("yo ucan", "you can");
    assert_eq!(taught(&late).0, Vec::<String>::new());
    late.text("yo ucan");
    assert_eq!(late.finished().join(" "), "yo ucan");
}

#[test]
fn a_word_that_is_gone_is_learned_like_one_that_is_there() {
    // How it stands in the text, whether the user made the capitals, and how it is learned.
    for (word, is_by_hand, want) in [
        ("London", false, "London"),
        ("London", true, "London"),
        ("Zylka", false, "zylka"),
        ("Zylka", true, "Zylka"),
        ("zylka", true, "zylka"),
        ("McZorb", true, "McZorb"),
        ("NASA", false, "NASA"),
        ("ZYLKA", false, "zylka"),
        ("Hello", false, "hello"),
        ("", false, ""),
        ("\u{c9}t\u{e9}", false, "\u{c9}t\u{e9}"),
    ] {
        let mut t = Typist::new();
        t.e.learn_late(word, "", is_by_hand);
        let learned: Vec<&str> = t.e.brain.learned_words.values().map(|w| w.canonical.as_str()).collect();
        assert_eq!(learned.join(" "), want, "{word}");
        assert!(t.e.brain.learned_words.values().all(|w| w.pinned));
    }
    // As the engine does it while it still has the word.
    for word in ["London", "Zylka"] {
        let mut t = Typist::new();
        for (i, c) in word.chars().enumerate() {
            let case = if i == 0 { LetterCase::Auto } else { LetterCase::Lower };
            t.now += GAP;
            t.e.push_press(c, t.now, case, false);
        }
        t.e.learn_word_explicit(word);
        let mut late = Typist::new();
        late.e.learn_late(word, "", false);
        assert_eq!(taught(&t), taught(&late));
    }
    let mut t = Typist::new();
    t.e.learn_late("THe", "", true);
    assert_eq!(t.word("THe").committed, "THe");
    assert_eq!(t.word("the").committed, "the");
}
