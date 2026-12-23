//! The real model on real sound. `FLUXKEY_VOICE_MODEL` names a directory with the two model files, unpacked, and with
//! any number of clips: `x.wav`, 16 kHz mono, and what is said in it in `x.txt`. Without it, `cargo test` lists these
//! tests as ignored; with it, run them with `cargo test --release -p fluxkey-voice -- --include-ignored`.

use std::fs;
use std::path::PathBuf;

use fluxkey_voice::Voice;

const CHUNK: usize = 1600;

fn dir() -> PathBuf {
    std::env::var("FLUXKEY_VOICE_MODEL").expect("FLUXKEY_VOICE_MODEL is not set").into()
}

fn files() -> (Vec<u8>, Vec<u8>) {
    (fs::read(dir().join("en-ru-uk.tzf")).unwrap(), fs::read(dir().join("silero_vad.onnx")).unwrap())
}

fn voice() -> Voice {
    let (asr, vad) = files();
    Voice::open(&asr, &vad).unwrap()
}

/// Every clip with its text.
fn clips() -> Vec<(Vec<i16>, String)> {
    let mut paths: Vec<PathBuf> = fs::read_dir(dir()).unwrap().map(|e| e.unwrap().path()).collect();
    paths.sort();
    let clips: Vec<_> = paths
        .iter()
        .filter(|p| p.extension().is_some_and(|e| e == "wav"))
        .map(|p| {
            let bytes = fs::read(p).unwrap();
            let start = bytes.windows(4).position(|w| w == b"data").unwrap() + 8;
            let sound = bytes[start..].chunks_exact(2).map(|b| i16::from_le_bytes([b[0], b[1]])).collect();
            (sound, fs::read_to_string(p.with_extension("txt")).unwrap())
        })
        .collect();
    assert!(!clips.is_empty(), "no clips");
    clips
}

/// Returns the live texts and the final one.
fn dictate(voice: &mut Voice, sound: &[i16]) -> (Vec<String>, String) {
    let live = sound.chunks(CHUNK).map(|c| voice.push(c)).collect();
    (live, voice.finish())
}

fn words(text: &str) -> Vec<String> {
    let letters = |w: &str| w.chars().filter(|c| c.is_alphanumeric()).collect::<String>().to_lowercase();
    text.split_whitespace().map(letters).filter(|w| !w.is_empty()).collect()
}

/// How many words have to be added, removed or changed to make `a` of `b`.
fn distance(a: &[String], b: &[String]) -> usize {
    let mut row: Vec<usize> = (0..=b.len()).collect();
    for (i, x) in a.iter().enumerate() {
        let mut before = i;
        row[0] = i + 1;
        for (j, y) in b.iter().enumerate() {
            let change = before + usize::from(x != y);
            before = row[j + 1];
            row[j + 1] = change.min(before + 1).min(row[j] + 1);
        }
    }
    row[b.len()]
}

#[track_caller]
fn assert_says(text: &str, expected: &str) {
    let (text, expected) = (words(text), words(expected));
    let wrong = distance(&text, &expected);
    assert!(wrong * 5 <= expected.len(), "{wrong} of {} words are wrong: {text:?}", expected.len());
}

#[test]
fn files_that_are_no_model_are_refused() {
    for bad in [&b""[..], b"TZF7", &[0; 5000], &[0xFF; 5000]] {
        assert!(Voice::open(bad, bad).is_err());
    }
}

#[test]
#[ignore = "needs FLUXKEY_VOICE_MODEL"]
fn a_damaged_model_is_refused() {
    let (asr, vad) = files();
    assert!(Voice::open(&vad, &asr).is_err(), "the wrong way round");
    assert!(Voice::open(&asr, b"").is_err());
    for part in [10, 2, 1] {
        assert!(Voice::open(&asr[..asr.len() - asr.len() / part], &vad).is_err());
        assert!(Voice::open(&asr, &vad[..vad.len() - vad.len() / part]).is_err());
    }
}

#[test]
#[ignore = "needs FLUXKEY_VOICE_MODEL"]
fn speech_becomes_text_while_it_is_spoken() {
    let mut voice = voice();
    // One after the other with the same engine, twice.
    for _ in 0..2 {
        for (sound, expected) in clips() {
            let (live, text) = dictate(&mut voice, &sound);
            println!("{text}");
            assert_says(&text, &expected);
            assert!(!text.contains("  ") && text.trim() == text, "{text:?}");
            // Nothing that was said gets lost on the way to the end.
            let last = live.last().unwrap();
            assert!(words(&text).len() + 2 >= words(last).len(), "{last:?} became {text:?}");
            if sound.len() > 5 * 16_000 {
                assert!(live.iter().take(40).any(|t| !t.is_empty()), "nothing to see in the first four seconds");
            }
        }
    }
}

#[test]
#[ignore = "needs FLUXKEY_VOICE_MODEL"]
fn silence_and_noise_are_not_words() {
    let mut voice = voice();
    let mut random = 1u32;
    let mut noise = |loud: i32| {
        random = random.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
        ((random >> 16) as i32 % (2 * loud + 1) - loud) as i16
    };
    let mut rooms = vec![Vec::new(), vec![0; 100], vec![0; 16_000 * 8]];
    for loud in [3, 100, 3000] {
        rooms.push((0..16_000 * 8).map(|_| noise(loud)).collect());
    }
    for room in rooms {
        let (live, text) = dictate(&mut voice, &room);
        assert_eq!(text, "");
        assert!(live.iter().all(|t| t.is_empty()));
    }
    assert_eq!(voice.finish(), "", "there is no dictation");
}

#[test]
#[ignore = "needs FLUXKEY_VOICE_MODEL"]
fn what_was_cancelled_does_not_come_back() {
    let mut voice = voice();
    voice.cancel();
    let clips = clips();
    let (sound, expected) = &clips[0];
    for part in [1, 2, 3] {
        for c in sound[..sound.len() * part / 4].chunks(CHUNK) {
            voice.push(c);
        }
        voice.cancel();
    }
    assert_eq!(voice.finish(), "");
    assert_says(&dictate(&mut voice, sound).1, expected);
}

/// The resident memory of this process, in MB.
fn memory() -> usize {
    status("RssAnon")
}

fn status(name: &str) -> usize {
    let status = fs::read_to_string("/proc/self/status").unwrap();
    let line = status.lines().find(|l| l.starts_with(name)).unwrap();
    line.split_whitespace().nth(1).unwrap().parse::<usize>().unwrap() / 1024
}

#[test]
#[ignore = "needs FLUXKEY_VOICE_MODEL"]
fn many_dictations_and_a_long_one_do_not_add_up() {
    let clips = clips();
    let (sound, _) = clips.iter().min_by_key(|c| c.0.len()).unwrap();
    let mut voice = voice();
    let first = dictate(&mut voice, sound).1;
    let before = memory();
    for _ in 0..30 {
        assert_eq!(words(&dictate(&mut voice, sound).1), words(&first));
    }
    let after = memory();
    assert!(after < before + 10, "{before} MB became {after} MB");

    // Five minutes, with a breath between the clips.
    let (mut long, mut expected) = (Vec::new(), String::new());
    while long.len() < 5 * 60 * 16_000 {
        for (sound, text) in &clips {
            long.extend_from_slice(sound);
            long.extend(vec![0i16; 8_000]);
            expected = expected + " " + text;
        }
    }
    let (_, text) = dictate(&mut voice, &long);
    assert_says(&text, &expected);
    let after = memory();
    println!("{before} MB, after five minutes {after} MB");
    assert!(after < before + 30, "{before} MB became {after} MB");

    // A crowd in which nobody can be made out, so the model is never sure of anything.
    let crowd: Vec<i16> = (0..150 * 16_000)
        .map(|i| {
            let voice = |n: usize| {
                let sound = &clips[n % clips.len()].0;
                sound[(i + n * 9_876) % sound.len()] as i32
            };
            ((0..16).map(voice).sum::<i32>() / 4).clamp(-32768, 32767) as i16
        })
        .collect();
    // Starts the peak anew.
    fs::write("/proc/self/clear_refs", "5").unwrap();
    let before = status("VmHWM");
    dictate(&mut voice, &crowd);
    let peak = status("VmHWM");
    println!("{before} MB, in a crowd up to {peak} MB");
    assert!(peak < before + 100, "{before} MB became {peak} MB");
}
