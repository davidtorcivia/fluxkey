//! The text in front of the word being typed, for the language model.
//!
//! The engine otherwise works with words. The model also wants the punctuation and the line, so the text
//! is kept up to date here from what the engine commits and what the app reports. Nothing gets in that was
//! neither typed with this keyboard nor given to `set`: other reports may contain text a password manager
//! filled in, so they can only shorten what is known.

/// Enough for `context_window`, with room to delete words.
const MOST_CHARS: usize = 256;
/// The app reads at least this much of the text, unless there is no more.
const SURELY_READ: usize = 64;

#[derive(Debug, Clone, Default)]
pub struct TextBefore(String);

impl TextBefore {
    pub fn as_str(&self) -> &str {
        &self.0
    }

    pub fn set(&mut self, text: &str) {
        self.0.clear();
        self.append(text);
    }

    fn append(&mut self, text: &str) {
        self.0.push_str(text);
        if let Some((cut, _)) = self.0.char_indices().rev().nth(MOST_CHARS) {
            // Not in the middle of a word.
            let cut = self.0[cut..].find(char::is_whitespace).map_or(self.0.len(), |i| cut + i);
            self.0.drain(..cut);
        }
    }

    /// A word was committed, with a space after it.
    pub fn add_word(&mut self, word: &str) {
        let last = self.0.chars().next_back();
        if last.is_some_and(|c| c.is_alphanumeric() || ".,!?;:)]}%\u{2026}".contains(c)) {
            self.0.push(' ');
        }
        self.append(&format!("{word} "));
    }

    /// `text` stands right before the cursor: either something new without letters, such as a comma or an
    /// emoji, or the end of what is known.
    pub fn note(&mut self, text: &str) {
        if text.is_empty() {
            self.0.clear();
        } else if text.contains(char::is_alphabetic) {
            self.shorten_to(text);
        } else if !self.0.trim_end_matches(' ').ends_with(text.trim_end_matches(' ')) {
            let joins = text.starts_with(|c| ".,!?;:)]}%\u{2026}".contains(c));
            let after_digit = self.0.ends_with(|c: char| c.is_ascii_digit());
            if joins {
                self.0.truncate(self.0.trim_end_matches(' ').len());
            }
            self.append(text);
            if joins && !after_digit {
                self.0.push(' ');
            }
        }
    }

    /// Something was deleted and `text` is left before the cursor.
    pub fn shorten_to(&mut self, text: &str) {
        let left = text.trim_end();
        let may_be_cut = left.chars().count() >= SURELY_READ;
        let agrees = |known: &str| {
            let known = known.trim_end();
            left.strip_suffix(known).is_some_and(|front| !known.is_empty() && !front.ends_with(char::is_alphanumeric))
                || may_be_cut && known.ends_with(left)
        };
        let ends = self.0.char_indices().map(|(i, c)| i + c.len_utf8()).rev();
        let end = ends.into_iter().find(|&end| agrees(&self.0[..end])).unwrap_or(0);
        self.0.truncate(end);
    }

    /// Replace the last `old`, not counting the last `skip` words.
    pub fn replace_last(&mut self, old: &str, new: &str, skip: usize) {
        let mut end = self.0.trim_end().len();
        for _ in 0..skip {
            end = self.0[..end].trim_end().rfind(char::is_whitespace).unwrap_or(0);
        }
        let lower = self.0[..end].to_ascii_lowercase();
        if let Some(at) = lower.rfind(&old.to_ascii_lowercase()).filter(|_| !old.is_empty()) {
            self.0.replace_range(at..at + old.len(), new);
        }
    }

    /// The user deleted `word`, or whatever word is last if it is empty.
    pub fn remove_word(&mut self, word: &str) {
        let text = self.0.trim_end();
        let word = word.trim();
        let end = if word.is_empty() {
            text.rfind(char::is_whitespace).map_or(0, |i| i + 1)
        } else {
            let start = text.len().saturating_sub(word.len());
            match text.get(start..) {
                Some(last) if last.eq_ignore_ascii_case(word) => start,
                _ => return,
            }
        };
        self.0.truncate(end);
    }

    /// The sentence is over. Unless a mark says how, a new line or a new text begins.
    pub fn end_sentence(&mut self) {
        if !self.0.trim_end_matches(' ').ends_with(['.', '!', '?']) {
            self.0.clear();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn text(s: &str) -> TextBefore {
        TextBefore(s.into())
    }

    #[test]
    fn follows_typing() {
        let mut t = TextBefore::default();
        t.set("Hello there. How");
        t.add_word("are");
        t.add_word("you");
        t.note("?");
        t.end_sentence();
        t.add_word("Good");
        t.note(",");
        t.add_word("I");
        t.add_word("think");
        assert_eq!(t.as_str(), "Hello there. How are you? Good, I think ");
        t.note("(");
        t.add_word("so");
        t.note(")");
        t.note("5");
        t.note(":");
        t.note("3");
        assert_eq!(t.as_str(), "Hello there. How are you? Good, I think (so) 5:3");
        t.note("\n");
        t.end_sentence();
        assert_eq!(t.as_str(), "");
    }

    #[test]
    fn follows_corrections() {
        let mut t = text("see you in their house ");
        t.replace_last("their", "there", 1);
        t.replace_last("house", "horse", 0);
        assert_eq!(t.as_str(), "see you in there horse ");
        t.remove_word("horse");
        t.note("see you in there ");
        assert_eq!(t.as_str(), "see you in there ");
        t.remove_word("");
        assert_eq!(t.as_str(), "see you in ");
        t.remove_word("else");
        assert_eq!(t.as_str(), "see you in ");
        t.replace_last("", "x", 0);
        t.replace_last("caf\u{e9}", "x", 5);
        assert_eq!(t.as_str(), "see you in ");
    }

    /// Text that was neither typed nor passed to `set` could be a password.
    #[test]
    fn reports_never_add_letters() {
        for report in ["hunter2 secret", "say hunter2", "x"] {
            for known in ["", "say hello "] {
                let mut t = text(known);
                t.shorten_to(report);
                assert_eq!(t.as_str(), "", "{report}");
                let mut t = text(known);
                t.note(report);
                assert_eq!(t.as_str(), "");
            }
        }
        for (known, left, want) in [
            ("say hello, ", "say hello", "say hello"),
            ("say hello ", "say hel", "say hel"),
            ("cat cat ", "cat ", "cat "),
            ("say hello ", "I say hello", "say hello "),
            ("say hello ", "", ""),
            ("aaa", "aa", "aa"),
        ] {
            let mut t = text(known);
            t.shorten_to(left);
            assert_eq!(t.as_str(), want, "{known:?} {left:?}");
        }
    }

    #[test]
    fn stays_short() {
        let mut t = TextBefore::default();
        for i in 0..200 {
            t.add_word(&format!("word{i}"));
        }
        assert!(t.as_str().chars().count() <= MOST_CHARS + 1 && t.as_str().ends_with(" word198 word199 "));
        t.set(&"x".repeat(1000));
        assert_eq!(t.as_str(), "");
        // What the app reads may begin inside a word.
        let known = "one two three ".repeat(10);
        let mut t = text(&known);
        t.shorten_to(&known[5..known.len() - 6]);
        assert_eq!(t.as_str(), &known[..known.len() - 6]);
    }
}
