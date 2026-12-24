//! What a press of a real key says about the letter that was meant.
//!
//! Which key it was is certain, so the word as typed is always the keys. Slips show in the time between two
//! presses: thumbs roll over a neighbour, a switch bounces, two hands come in the wrong order. Nothing here is
//! learned, and nothing here depends on how the user touches glass or on where the keys on the screen are.
//!
//! The costs are on the decoder's scale. They were fitted on simulated slips (`fluxkey-bench phys`).

use crate::types::{letter_idx, TapPoint};

/// The thumb came down on the key next to the one it aimed for.
const NEIGHBOUR: f32 = -2.4;
pub(crate) const FAR: f32 = -9.0;
/// One thumb pressed two neighbours at once. Either can be the extra one.
pub(crate) const ROLL: f32 = -0.3;
const ROLL_MS: u64 = 50;
/// The same key came twice, faster than a thumb can do that.
const BOUNCE: f32 = -0.6;
const BOUNCE_MS: u64 = 45;
/// Any other letter too many.
const EXTRA: f32 = -5.0;
/// A letter that never came.
pub(crate) const MISSING: f32 = -2.4;
/// Two letters in the wrong order, and what is added if there was time to notice. A letter and Space are the same.
pub(crate) const SWAP: f32 = -1.0;
const SLOW_SWAP: f32 = -3.0;
pub(crate) const SWAP_MS: u64 = 75;
/// For a known word on top of what exact taps get: the keys leave no doubt about it.
pub(crate) const EXACT: f32 = 0.8;

/// For a word without a capital if the user shifted in the middle of a sentence.
pub(crate) const SHIFTED: f32 = -2.0;

/// Letters that one can hit instead of Space.
const ABOVE_SPACE: &[u8] = b"xcvbnm";

const ROWS: [&[u8]; 3] = [b"qwertyuiop", b"asdfghjkl", b"zxcvbnm"];

/// The neighbours of each letter as bits.
const NEIGHBOURS: [u32; 26] = neighbours();

const fn neighbours() -> [u32; 26] {
    // Row and place of each letter, in half keys: every row starts half a key further right.
    let mut at = [(0usize, 0usize); 26];
    let mut row = 0;
    while row < ROWS.len() {
        let mut i = 0;
        while i < ROWS[row].len() {
            at[(ROWS[row][i] - b'a') as usize] = (row, 2 * i + row);
            i += 1;
        }
        row += 1;
    }
    let mut out = [0; 26];
    let mut a = 0;
    while a < 26 {
        let mut b = 0;
        while b < 26 {
            let (rows, halves) = (at[a].0.abs_diff(at[b].0), at[a].1.abs_diff(at[b].1));
            if rows == 0 && halves == 2 || rows == 1 && halves == 1 {
                out[a] |= 1 << b;
            }
            b += 1;
        }
        a += 1;
    }
    out
}

/// One press. The time is in [`TapPoint`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Press {
    /// Index of the letter.
    pub key: u8,
    /// Shift was down, not only tapped before.
    pub shift_held: bool,
}

impl TapPoint {
    /// `None` if `key` is not a letter.
    pub fn press(key: char, down_ms: u64, shift_held: bool) -> Option<Self> {
        let press = Press { key: letter_idx(key)? as u8, shift_held };
        // No finger touched the glass, so there is no place. Nobody may read it.
        Some(Self { press: Some(press), ..Self::simple(0.5, 0.5, down_ms) })
    }
}

pub(crate) fn are_neighbours(a: u8, b: u8) -> bool {
    NEIGHBOURS[a as usize] >> b & 1 == 1
}

/// The cost of having meant `letter` when `pressed` came.
#[inline]
pub(crate) fn cost(pressed: u8, letter: usize) -> f32 {
    if pressed as usize == letter {
        0.0
    } else if are_neighbours(pressed, letter as u8) {
        NEIGHBOUR
    } else {
        FAR
    }
}

pub(crate) fn is_above_space(pressed: u8) -> bool {
    ABOVE_SPACE.contains(&(pressed + b'a'))
}

/// What the time since the key before says about a press.
#[derive(Debug, Clone, Copy)]
pub(crate) struct Timing {
    /// The cost of this press being one too many.
    pub extra: f32,
    /// It came together with a neighbour, so that one may be the extra one as well.
    pub is_roll: bool,
    /// Added if this press and the one before it are swapped.
    pub late_swap: f32,
}

impl Timing {
    pub fn new(tap: &TapPoint, press: Press, before: Option<&TapPoint>) -> Self {
        let Some((prev, gap)) = before.and_then(|t| Some((t.press?, tap.timestamp_ms.saturating_sub(t.timestamp_ms))))
        else {
            return Self { extra: EXTRA, is_roll: false, late_swap: SLOW_SWAP };
        };
        let is_roll = gap < ROLL_MS && are_neighbours(press.key, prev.key);
        let bounced = gap < BOUNCE_MS && press.key == prev.key;
        Self {
            extra: if is_roll { ROLL } else if bounced { BOUNCE } else { EXTRA },
            is_roll,
            late_swap: if gap > SWAP_MS { SLOW_SWAP } else { 0.0 },
        }
    }

    /// One thumb pressed two keys, or a switch bounced.
    pub fn is_slip(&self) -> bool {
        self.extra > EXTRA
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn neighbours_are_those_around_a_key() {
        let around = |c: u8| (b'a'..=b'z').filter(|&o| are_neighbours(c - b'a', o - b'a')).map(char::from).collect::<String>();
        assert_eq!(around(b'g'), "bfhtvy");
        assert_eq!(around(b'q'), "aw");
        assert_eq!(around(b'p'), "lo");
        assert_eq!(around(b'm'), "jkn");
        for (a, b) in (0..26).flat_map(|a| (0..26).map(move |b| (a, b))) {
            assert_eq!(are_neighbours(a, b), are_neighbours(b, a));
            assert!(!are_neighbours(a, a));
        }
    }

    #[test]
    fn the_time_tells_a_slip_from_a_letter() {
        let press = |key: char, ms: u64| TapPoint::press(key, ms, false).unwrap();
        let timing = |a: char, b: char, gap: u64| {
            let (first, second) = (press(a, 1000), press(b, 1000 + gap));
            Timing::new(&second, second.press.unwrap(), Some(&first))
        };
        assert!(timing('t', 'r', 20).is_roll && !timing('t', 'r', 60).is_roll && !timing('t', 'p', 20).is_roll);
        assert_eq!(timing('t', 't', 20).extra, BOUNCE);
        assert_eq!(timing('t', 't', 60).extra, EXTRA);
        assert_eq!((timing('e', 'h', 40).late_swap, timing('e', 'h', 120).late_swap), (0.0, SLOW_SWAP));
        assert!(TapPoint::press('\'', 0, false).is_none());
    }
}
