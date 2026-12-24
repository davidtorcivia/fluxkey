//! Core data types for FluxKey's touch, decoding, semantic, and personalization pipeline.

use crate::press::Press;

/// A single raw touch event normalized to the QWERTY letter grid `[0.0, 1.0] x [0.0, 1.0]`.
#[derive(Debug, Clone, Copy)]
pub struct TapPoint {
    /// Horizontal normalized position within the letter grid (`0.0` = left edge, `1.0` = right edge).
    pub x: f32,
    /// Vertical normalized position within the letter grid (`0.0` = top edge, `1.0` = bottom edge).
    pub y: f32,
    /// Monotonic event timestamp in milliseconds.
    pub timestamp_ms: u64,
    /// Major axis of touch contact ellipse (normalized to keyboard width; `0.0` if unavailable).
    pub touch_major: f32,
    /// Minor axis of touch contact ellipse (normalized to keyboard width; `0.0` if unavailable).
    pub touch_minor: f32,
    /// Orientation angle in radians from `MotionEvent.getOrientation()`.
    pub orientation: f32,
    /// Set if this was a real key and no touch. Then only the time above means anything.
    pub press: Option<Press>,
}

impl TapPoint {
    pub fn simple(x: f32, y: f32, timestamp_ms: u64) -> Self {
        Self {
            x,
            y,
            timestamp_ms,
            touch_major: 0.0,
            touch_minor: 0.0,
            orientation: 0.0,
            press: None,
        }
    }
}

/// Geometry of one letter key in normalized keyboard coordinates.
#[derive(Debug, Clone, Copy)]
pub struct KeyGeom {
    pub ch: char,
    pub x: f32,
    pub y: f32,
    pub w: f32,
    pub h: f32,
}

/// Inferred ergonomic hand posture.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[repr(u8)]
pub enum Posture {
    TwoThumbPortrait = 0,
    OneHandedRight = 1,
    OneHandedLeft = 2,
    Landscape = 3,
}

impl Posture {
    pub const COUNT: usize = 4;

    pub fn from_u8(v: u8) -> Self {
        match v {
            1 => Self::OneHandedRight,
            2 => Self::OneHandedLeft,
            3 => Self::Landscape,
            _ => Self::TwoThumbPortrait,
        }
    }
}

/// Coarse app context category derived from `EditorInfo.packageName`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[repr(u8)]
pub enum AppCategory {
    General = 0,
    Messaging = 1,
    WorkCode = 2,
    Email = 3,
    Browser = 4,
}

impl AppCategory {
    pub const COUNT: usize = 5;

    pub fn from_u8(v: u8) -> Self {
        match v {
            1 => Self::Messaging,
            2 => Self::WorkCode,
            3 => Self::Email,
            4 => Self::Browser,
            _ => Self::General,
        }
    }

    pub fn from_package_name(pkg: &str) -> Self {
        let p = pkg.to_ascii_lowercase();
        if p.contains("whatsapp")
            || p.contains("messaging")
            || p.contains("mms")
            || p.contains("signal")
            || p.contains("telegram")
            || p.contains("discord")
            || p.contains("messenger")
            || p.contains("instagram")
            || p.contains("snapchat")
            || p.contains("viber")
        {
            Self::Messaging
        } else if p.contains("termux")
            || p.contains("slack")
            || p.contains("github")
            || p.contains("jira")
            || p.contains("linear")
            || p.contains("notion")
            || p.contains("obsidian")
            || p.contains("vscode")
            || p.contains("ssh")
        {
            Self::WorkCode
        } else if p.contains("gmail")
            || p.contains("mail")
            || p.contains("outlook")
            || p.contains("protonmail")
            || p.contains("spark")
        {
            Self::Email
        } else if p.contains("chrome")
            || p.contains("firefox")
            || p.contains("brave")
            || p.contains("browser")
            || p.contains("duckduckgo")
            || p.contains("opera")
            || p.contains("edge")
        {
            Self::Browser
        } else {
            Self::General
        }
    }
}

/// One scored candidate word or 2-word split hypothesis.
#[derive(Debug, Clone)]
pub struct Candidate {
    pub word: String,
    pub score: f32,
    pub spatial_score: f32,
    pub lm_score: f32,
    pub personal_score: f32,
    pub is_split: bool,
    pub is_learned: bool,
}

/// A retroactive replacement for an earlier word in the sliding 3-word Viterbi lattice.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RetroactiveEdit {
    /// How many words back from the newly committed word (typically `1`).
    pub words_back: u8,
    pub old_word: String,
    pub new_word: String,
}

/// How the shift key stood when a letter was typed.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum LetterCase {
    #[default]
    Lower,
    /// Capitalized by the keyboard at a sentence start or because of the field, not by the user.
    Auto,
    Shift,
}

impl LetterCase {
    pub fn is_upper(self) -> bool {
        self != LetterCase::Lower
    }
}

/// Full decision emitted when a word is committed (Space / Swipe Right / Punctuation).
#[derive(Debug, Clone)]
pub struct CommitAction {
    pub committed: String,
    pub merged_prev_word: bool,
    pub merged_old_prev: String,
    pub retroactive: Option<RetroactiveEdit>,
    pub candidates: Vec<Candidate>,
    /// The keys that were hit, in the case they were typed in.
    pub raw_literal: String,
    pub was_autocorrected: bool,
    pub emoji_hint: Option<String>,
    pub expanded_snippet: bool,
    /// The space between `retroactive` and this word was typed one letter too early or too late. Both words
    /// belong together: either both are changed in the text or none.
    pub moved_space: bool,
}

/// Diagnostic snapshot of a key's learned 2D Gaussian (for Debug X-Ray Overlay).
#[derive(Debug, Clone, Copy)]
pub struct KeyGaussianDebug {
    pub ch: char,
    pub mean_x: f32,
    pub mean_y: f32,
    pub std_x: f32,
    pub std_y: f32,
    pub samples: u32,
}

/// Fast deterministic 64-bit FNV-1a hash for lowercase ASCII words.
#[inline]
pub fn fnv1a_lower(s: &str) -> u64 {
    let mut h: u64 = 0xcbf29ce484222325;
    for b in s.bytes() {
        let lb = b.to_ascii_lowercase();
        h ^= lb as u64;
        h = h.wrapping_mul(0x100000001b3);
    }
    h
}

/// Map lowercase ASCII `'a'..='z'` to `0..26`.
#[inline]
pub fn letter_idx(ch: char) -> Option<usize> {
    if ch.is_ascii_alphabetic() {
        Some((ch.to_ascii_lowercase() as u8 - b'a') as usize)
    } else {
        None
    }
}

/// Map `0..26` to `'a'..='z'`.
#[inline]
pub fn idx_letter(idx: usize) -> char {
    (b'a' + (idx as u8)) as char
}
