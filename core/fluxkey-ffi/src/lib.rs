//! Ultra-lean, crash-safe JNI bridge (`dev.fluxkey.ime.NativeEngine`) using `jni-sys`.
//! Uses UTF-16 `NewString` / `GetStringChars` so 4-byte Unicode emojis never trip ART Modified-UTF-8 checks.

#![allow(non_snake_case)]

mod voice;

use std::ffi::c_void;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::slice;
use std::sync::{Mutex, Once};
use std::time::Duration;

use jni_sys::{
    jboolean, jchar, jbyteArray, jclass, jfloat, jfloatArray, jint, jlong, jlongArray, jsize, jstring,
    JNIEnv, JNI_FALSE, JNI_TRUE,
};

use fluxkey_core::shared::SharedEngine;
use fluxkey_core::{CommitAction, FluxKeyEngine, KeyGeom, LetterCase, TapPoint};

/// How many panics there were in this process, on any thread, and where the last one was. Each of them is
/// caught, so without this nobody would hear of them.
static PANICS: Mutex<(u32, String)> = Mutex::new((0, String::new()));

/// The message is left out on purpose: it can quote the text that was being worked on.
fn count_panics() {
    static ONCE: Once = Once::new();
    ONCE.call_once(|| {
        let before = std::panic::take_hook();
        std::panic::set_hook(Box::new(move |info| {
            let mut panics = PANICS.lock().unwrap_or_else(|e| e.into_inner());
            panics.0 += 1;
            if let Some(at) = info.location() {
                // Only the end of the path: the rest is about the machine it was built on.
                let parts: Vec<&str> = at.file().split(['/', '\\']).collect();
                panics.1 = format!("{}:{}", parts[parts.len().saturating_sub(4)..].join("/"), at.line());
            }
            drop(panics);
            before(info);
        }));
    });
}

/// Commit the current word and return the wire record. If the engine panics, the letters the user
/// typed are committed unchanged rather than lost.
fn commit_word(engine: &SharedEngine, now_ms: u64, is_enter: bool) -> String {
    let mut literal = String::new();
    engine
        .run(|eng| {
            literal = eng.decoder.raw_literal(&eng.spatial);
            commit_wire(&if is_enter { eng.commit_word_on_enter(now_ms) } else { eng.commit_word(now_ms) })
        })
        .unwrap_or_else(|| literal_commit_wire(&literal))
}

unsafe fn from_jstring(env: *mut JNIEnv, js: jstring) -> String {
    if js.is_null() {
        return String::new();
    }
    let fns = &**env;
    let len = (fns.v1_1.GetStringLength)(env, js) as usize;
    if len == 0 {
        return String::new();
    }
    let ptr = (fns.v1_1.GetStringChars)(env, js, std::ptr::null_mut());
    if ptr.is_null() {
        return String::new();
    }
    let slice_u16 = slice::from_raw_parts(ptr, len);
    let out = String::from_utf16_lossy(slice_u16);
    (fns.v1_1.ReleaseStringChars)(env, js, ptr);
    out
}

unsafe fn to_jstring(env: *mut JNIEnv, s: &str) -> jstring {
    let fns = &**env;
    let utf16: Vec<u16> = s.encode_utf16().collect();
    (fns.v1_1.NewString)(env, utf16.as_ptr(), utf16.len() as jsize)
}

unsafe fn from_jbytearray(env: *mut JNIEnv, arr: jbyteArray) -> Vec<u8> {
    if arr.is_null() {
        return Vec::new();
    }
    let fns = &**env;
    let len = (fns.v1_1.GetArrayLength)(env, arr) as usize;
    if len == 0 {
        return Vec::new();
    }
    let mut buf = vec![0i8; len];
    (fns.v1_1.GetByteArrayRegion)(env, arr, 0, len as jsize, buf.as_mut_ptr());
    buf.into_iter().map(|b| b as u8).collect()
}

unsafe fn to_jbytearray(env: *mut JNIEnv, data: &[u8]) -> jbyteArray {
    let fns = &**env;
    let arr = (fns.v1_1.NewByteArray)(env, data.len() as jsize);
    if !arr.is_null() && !data.is_empty() {
        (fns.v1_1.SetByteArrayRegion)(
            env,
            arr,
            0,
            data.len() as jsize,
            data.as_ptr() as *const i8,
        );
    }
    arr
}

fn with_engine<R, F>(handle: jlong, default: R, f: F) -> R
where
    F: FnOnce(&mut FluxKeyEngine) -> R,
{
    shared(handle).and_then(|h| h.run(f)).unwrap_or(default)
}

fn shared<'a>(handle: jlong) -> Option<&'a SharedEngine> {
    // SAFETY: a non-zero handle comes from `nativeCreate`, and Kotlin serialises `nativeDestroy`
    // against all other calls.
    unsafe { (handle as *const SharedEngine).as_ref() }
}

fn safe_f32(v: f32) -> f32 {
    if v.is_finite() { v } else { 0.0 }
}

fn escape_json(s: &str) -> String {
    let mut out = String::with_capacity(s.len() + 4);
    for ch in s.chars() {
        match ch {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if (c as u32) < 0x20 => out.push_str(&format!("\\u{:04x}", c as u32)),
            c => out.push(c),
        }
    }
    out
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeCreate(
    _env: *mut JNIEnv,
    _cls: jclass,
) -> jlong {
    count_panics();
    Box::into_raw(Box::new(SharedEngine::new())) as *mut c_void as jlong
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeDestroy(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) {
    if handle != 0 {
        let _ = catch_unwind(AssertUnwindSafe(|| {
            drop(Box::from_raw(handle as *mut SharedEngine));
        }));
    }
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeLoadLexicon(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    data: jbyteArray,
) -> jint {
    let bytes = from_jbytearray(env, data);
    // Parse OFF the engine mutex so cold-start load never blocks UI taps!
    let parsed = match catch_unwind(AssertUnwindSafe(|| {
        fluxkey_core::lexicon::Lexicon::from_bytes(&bytes)
    })) {
        Ok(Ok(lex)) => lex,
        _ => return -1,
    };
    with_engine(handle, -1, |eng| eng.set_lexicon(parsed) as jint)
}

/// Zero-copy `mmap` load of `lexicon.flx` directly from an uncompressed Android `AssetFileDescriptor`
/// (0 JVM ByteArray, 0 JNI copy, parsed OFF the engine mutex!).
#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeLoadLexiconFd(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    fd: jint,
    offset: jlong,
    length: jlong,
) -> jint {
    let (Ok(off_u64), Ok(len_usize)) = (u64::try_from(offset), usize::try_from(length)) else {
        return -1;
    };
    if fd < 0 || len_usize == 0 {
        return -1;
    }
    let parsed = match catch_unwind(AssertUnwindSafe(|| {
        let mapped = fluxkey_core::mmap::MappedBytes::map_fd_range(fd, off_u64, len_usize).ok()?;
        fluxkey_core::lexicon::Lexicon::from_mapped(mapped).ok()
    })) {
        Ok(Some(lex)) => lex,
        _ => return -1,
    };
    with_engine(handle, -1, |eng| eng.set_lexicon(parsed) as jint)
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeLoadNgram(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    data: jbyteArray,
) -> jboolean {
    let bytes = from_jbytearray(env, data);
    let parsed = match catch_unwind(AssertUnwindSafe(|| {
        fluxkey_core::lm::NgramLm::from_bytes(&bytes)
    })) {
        Ok(Ok(ng)) => ng,
        _ => return JNI_FALSE,
    };
    let ok = with_engine(handle, false, |eng| {
        eng.lm.ngram = parsed;
        true
    });
    if ok { JNI_TRUE } else { JNI_FALSE }
}

/// Zero-copy zero-parse `mmap` load of `FLN3` `ngram.fln` directly from an uncompressed Android `AssetFileDescriptor`.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeLoadNgramFd(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    fd: jint,
    offset: jlong,
    length: jlong,
) -> jboolean {
    let (Ok(off_u64), Ok(len_usize)) = (u64::try_from(offset), usize::try_from(length)) else {
        return JNI_FALSE;
    };
    if fd < 0 || len_usize == 0 {
        return JNI_FALSE;
    }
    let parsed = match catch_unwind(AssertUnwindSafe(|| {
        let mapped = fluxkey_core::mmap::MappedBytes::map_fd_range(fd, off_u64, len_usize).ok()?;
        fluxkey_core::lm::NgramLm::from_mapped(mapped).ok()
    })) {
        Ok(Some(ng)) => ng,
        _ => return JNI_FALSE,
    };
    let ok = with_engine(handle, false, |eng| {
        eng.lm.ngram = parsed;
        true
    });
    if ok { JNI_TRUE } else { JNI_FALSE }
}

/// Lock out ALL personal learning, stats, and spatial adaptation while inside password/incognito fields.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeSetIncognito(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    incognito: jboolean,
) {
    with_engine(handle, (), |eng| eng.set_incognito(incognito));
}

/// Load the language model and hand it to the background worker. For a background thread: the first time, the
/// file is rewritten, if it `may_pack`. Returns a positive number, or -1 if the file cannot be used.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeLoadGgufFile(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    path: jstring,
    may_pack: jboolean,
) -> jint {
    let path = from_jstring(env, path);
    let size = shared(handle).and_then(|h| h.load_model(&path, may_pack != JNI_FALSE));
    size.and_then(|n| jint::try_from(n).ok()).filter(|&n| n > 0).unwrap_or(-1)
}

/// Does not wait: the worker drops the model as soon as it sees this.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeUnloadGguf(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) {
    if let Some(h) = shared(handle) {
        h.unload_model();
    }
}

/// Whether the next word should be predicted after each word.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeSetNextWordWanted(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    wanted: jboolean,
) {
    if let Some(h) = shared(handle) {
        h.set_next_word_wanted(wanted != JNI_FALSE);
    }
}

/// The word that probably comes next, or "". For a background thread: waits up to `timeout_ms`, without
/// getting in the way of typing.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeNextWord(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    timeout_ms: jint,
) -> jstring {
    let timeout = Duration::from_millis(timeout_ms.max(0) as u64);
    let word = shared(handle).and_then(|h| h.next_word(timeout));
    to_jstring(env, &word.unwrap_or_default())
}

/// Returns true only if the whole file was valid and is now live. On false the engine is unchanged.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeLoadBrain(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    data: jbyteArray,
) -> jboolean {
    let bytes = from_jbytearray(env, data);
    let ok = shared(handle).is_some_and(|h| h.load_brain(&bytes));
    if ok { JNI_TRUE } else { JNI_FALSE }
}

/// Snapshot the brain for writing to disk. Empty means it failed and nothing must be written.
/// Until `nativeConfirmBrainSaved` is called with these bytes, `nativeBrainNeedsSave` stays true.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeSaveBrain(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) -> jbyteArray {
    let bytes = with_engine(handle, Vec::new(), |eng| eng.save_brain_bytes());
    to_jbytearray(env, &bytes)
}

/// Call after the exact bytes from `nativeSaveBrain` have been durably written (tmp + fsync + rename).
#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeConfirmBrainSaved(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    saved: jbyteArray,
) {
    let bytes = from_jbytearray(env, saved);
    with_engine(handle, (), |eng| eng.confirm_brain_saved(&bytes));
}

/// True while the engine holds learning that is not known to be on disk.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeBrainNeedsSave(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) -> jboolean {
    if with_engine(handle, false, |eng| eng.brain_needs_save()) { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeSetLayout(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    chars_str: jstring,
    rects: jfloatArray,
) {
    let chars_s = from_jstring(env, chars_str);
    let fns = &**env;
    let flen = if rects.is_null() {
        0
    } else {
        (fns.v1_1.GetArrayLength)(env, rects) as usize
    };
    let mut floats = vec![0.0_f32; flen];
    if flen > 0 {
        (fns.v1_1.GetFloatArrayRegion)(env, rects, 0, flen as jsize, floats.as_mut_ptr());
    }

    let mut geoms = Vec::with_capacity(26);
    for (i, ch) in chars_s.chars().enumerate() {
        let base = i * 4;
        if base + 3 < floats.len() {
            geoms.push(KeyGeom {
                ch,
                x: floats[base],
                y: floats[base + 1],
                w: floats[base + 2],
                h: floats[base + 3],
            });
        }
    }
    with_engine(handle, (), |eng| eng.set_key_layout(&geoms));
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeSetLandscape(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    landscape: jboolean,
) {
    with_engine(handle, (), |eng| eng.set_landscape(landscape != JNI_FALSE));
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeSetOneHandedMode(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    mode: jint,
) {
    with_engine(handle, (), |eng| {
        eng.set_one_handed_mode(mode.clamp(0, 2) as u8)
    });
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeSetAppPackage(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    pkg: jstring,
) {
    let s = from_jstring(env, pkg);
    with_engine(handle, (), |eng| eng.set_app_package(&s));
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeSetContextText(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    text: jstring,
) {
    let s = from_jstring(env, text);
    with_engine(handle, (), |eng| eng.set_context_text(&s));
}

/// The user deleted a character before the cursor; `text` is what stands there now.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeOnCharDeleted(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    text: jstring,
) {
    let s = from_jstring(env, text);
    with_engine(handle, (), |eng| eng.on_char_deleted(&s));
}

/// `text` now stands right before the cursor without having been committed as a word. Either it was `typed`, or
/// it was read from the field and may be private.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeNoteTextBefore(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    text: jstring,
    typed: jboolean,
) {
    let s = from_jstring(env, text);
    with_engine(handle, (), |eng| eng.note_text_before(&s, typed != JNI_FALSE));
}

/// The ordinal of Kotlin's `LetterCase`.
fn letter_case_of(ordinal: jint) -> LetterCase {
    match ordinal {
        1 => LetterCase::Auto,
        2 => LetterCase::Shift,
        _ => LetterCase::Lower,
    }
}

/// Push a single tap (`letter_case` is the ordinal of Kotlin's `LetterCase`) and return `"raw\tpreview"` (zero JSON parsing overhead on every tap!).
#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativePushTap(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    x: jfloat,
    y: jfloat,
    timestamp_ms: jlong,
    touch_major: jfloat,
    touch_minor: jfloat,
    orientation: jfloat,
    letter_case: jint,
) -> jstring {
    let tap = TapPoint {
        x,
        y,
        timestamp_ms: timestamp_ms.max(0) as u64,
        touch_major,
        touch_minor,
        orientation,
        press: None,
    };
    let case = letter_case_of(letter_case);
    let res = with_engine(handle, String::new(), |eng| {
        let (raw, preview) = eng.push_letter(tap, case);
        format!("{raw}\t{preview}")
    });
    to_jstring(env, &res)
}

/// A real key was pressed. Returns `"raw\tpreview"` like `nativePushTap`.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativePushPress(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    key: jchar,
    down_ms: jlong,
    letter_case: jint,
    shift_held: jboolean,
) -> jstring {
    let key = char::from_u32(key.into()).unwrap_or('\0');
    let res = with_engine(handle, String::new(), |eng| {
        let (raw, preview) =
            eng.push_press(key, down_ms.max(0) as u64, letter_case_of(letter_case), shift_held != JNI_FALSE);
        format!("{raw}\t{preview}")
    });
    to_jstring(env, &res)
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativePopTap(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) -> jstring {
    let res = with_engine(handle, String::new(), |eng| {
        let (raw, preview) = eng.pop_tap();
        format!("{raw}\t{preview}")
    });
    to_jstring(env, &res)
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativePushApostrophe(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) -> jstring {
    let res = with_engine(handle, String::new(), |eng| {
        let (raw, preview) = eng.push_apostrophe();
        format!("{raw}\t{preview}")
    });
    to_jstring(env, &res)
}

/// Sanitize strings for the flat `\x1F` / `\x1E` zero-JSON JNI wire format.
fn push_wire_field(out: &mut String, s: &str) {
    for ch in s.chars() {
        if ch != '\u{001E}' && ch != '\u{001F}' {
            out.push(ch);
        }
    }
}

/// Inspect active top lattice slot using zero-JSON flat `\x1F` wire format:
/// `word\x1Fraw\x1Fautocorrected(1/0)\x1FretroOld\x1FretroNew\x1Falt1\x1Falt2...`
#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativePeekLastSlotJson(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) -> jstring {
    let wire = with_engine(handle, String::new(), |eng| {
        let Some(slot) = eng.peek_last_slot() else {
            return String::new();
        };
        let mut s = String::with_capacity(96);
        push_wire_field(&mut s, &slot.word);
        s.push('\u{001F}');
        push_wire_field(&mut s, &slot.raw);
        s.push('\u{001F}');
        s.push(if slot.was_autocorrected { '1' } else { '0' });
        let (old, new) = slot.change_before.unwrap_or_default();
        for field in [old, new].iter().chain(&slot.alts) {
            s.push('\u{001F}');
            push_wire_field(&mut s, field);
        }
        s
    });
    to_jstring(env, &wire)
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeClearWord(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) {
    with_engine(handle, (), |eng| eng.clear_current_word());
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeResetSentence(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) {
    with_engine(handle, (), |eng| eng.reset_sentence());
}

fn commit_wire(act: &CommitAction) -> String {
    let flags = (if act.was_autocorrected { 1u8 } else { 0 })
        | (if act.merged_prev_word { 2u8 } else { 0 })
        | (if act.expanded_snippet { 4u8 } else { 0 })
        | (if act.moved_space { 8u8 } else { 0 });
    let mut s = String::with_capacity(160);
    push_wire_field(&mut s, &act.committed);
    s.push('\u{001F}');
    push_wire_field(&mut s, &act.raw_literal);
    s.push('\u{001F}');
    s.push((b'0' + flags) as char);
    s.push('\u{001F}');
    push_wire_field(&mut s, &act.merged_old_prev);
    s.push('\u{001F}');
    if let Some(ref em) = act.emoji_hint {
        push_wire_field(&mut s, em);
    }
    s.push('\u{001F}');
    if let Some(ref retro) = act.retroactive {
        push_wire_field(&mut s, &retro.old_word);
        s.push('\u{001F}');
        push_wire_field(&mut s, &retro.new_word);
    } else {
        s.push('\u{001F}');
    }
    for c in &act.candidates {
        s.push('\u{001E}');
        push_wire_field(&mut s, &c.word);
        use std::fmt::Write;
        let _ = write!(
            &mut s,
            "\u{001F}{:.2}\u{001F}{:.2}\u{001F}{:.2}\u{001F}{:.2}",
            safe_f32(c.score),
            safe_f32(c.spatial_score),
            safe_f32(c.lm_score),
            safe_f32(c.personal_score)
        );
    }
    s
}

/// Same record for a word committed exactly as typed, with no candidates.
fn literal_commit_wire(literal: &str) -> String {
    if literal.is_empty() {
        return String::new();
    }
    format!("{literal}\u{1F}{literal}\u{1F}0\u{1F}\u{1F}\u{1F}\u{1F}")
}

/// Commit word using zero-JSON flat `\x1F` (unit) / `\x1E` (record) wire format so Kotlin
/// parses Spacebar commits with ~0 heap churn (no JSONObject/JSONArray allocations!).
/// Record 0: `committed\x1Fraw\x1Fflags\x1FmergedOld\x1Femoji\x1FretroOld\x1FretroNew`
/// Records 1..N: `word\x1Fscore\x1Fspatial\x1Flm\x1Fpersonal`
#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeCommitWord(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    now_ms: jlong,
    is_enter: jboolean,
) -> jstring {
    let is_enter = is_enter != JNI_FALSE;
    let wire = shared(handle).map_or(String::new(), |h| commit_word(h, now_ms.max(0) as u64, is_enter));
    to_jstring(env, &wire)
}

/// Swipe Down: cycle next autocorrect candidate in-place. Returns `"old\tnew"` or `""`.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeCycleNext(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) -> jstring {
    let res = with_engine(handle, String::new(), |eng| {
        match eng.cycle_next_candidate() {
            Some((old_w, new_w)) => format!("{old_w}\t{new_w}"),
            None => String::new(),
        }
    });
    to_jstring(env, &res)
}

/// Takes back the newest change of a finished word while the next one is being typed. Returns `"now\tthen"` or `""`,
/// see `FluxKeyEngine::take_back_previous`.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeTakeBackPrevious(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) -> jstring {
    let res = with_engine(handle, String::new(), |eng| {
        eng.take_back_previous().map_or(String::new(), |(now, then)| format!("{now}\t{then}"))
    });
    to_jstring(env, &res)
}

/// Swipe Up: revert autocorrect to literal typed word and permanently learn it.
/// Returns `"old\tlearned"` or `""`.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeRevertAndLearn(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) -> jstring {
    let res = with_engine(handle, String::new(), |eng| {
        match eng.revert_and_learn_last() {
            Some((old_w, learned, _)) => format!("{old_w}\t{learned}"),
            None => String::new(),
        }
    });
    to_jstring(env, &res)
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeLearnWord(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    word: jstring,
) {
    let w = from_jstring(env, word);
    with_engine(handle, (), |eng| eng.learn_word_explicit(&w));
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeLearnLate(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    word: jstring,
    rejected: jstring,
    is_by_hand: jboolean,
) {
    let w = from_jstring(env, word);
    let r = from_jstring(env, rejected);
    let is_by_hand = is_by_hand != JNI_FALSE;
    with_engine(handle, (), |eng| eng.learn_late(&w, &r, is_by_hand));
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeRejectLate(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    typed: jstring,
    rejected: jstring,
) {
    let t = from_jstring(env, typed);
    let r = from_jstring(env, rejected);
    with_engine(handle, (), |eng| eng.reject_late(&t, &r));
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeNewestLesson(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) -> jlong {
    with_engine(handle, 0, |eng| eng.newest_lesson() as jlong)
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeTakeBackLearning(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    id: jlong,
) {
    with_engine(handle, (), |eng| eng.take_back_learning(id as u64));
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeSetSnippet(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    trigger: jstring,
    expansion: jstring,
) {
    let t = from_jstring(env, trigger);
    let e = from_jstring(env, expansion);
    with_engine(handle, (), |eng| eng.set_snippet(&t, &e));
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeClearSnippets(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) {
    with_engine(handle, (), |eng| eng.clear_snippets());
}

/// All personal snippets as a JSON object, trigger to expansion.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeSnippetsJson(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) -> jstring {
    let json = with_engine(handle, "{}".to_string(), |eng| {
        let mut entries: Vec<String> = eng
            .brain
            .snippets
            .iter()
            .map(|(t, e)| format!("\"{}\":\"{}\"", escape_json(t), escape_json(e)))
            .collect();
        entries.sort_unstable();
        format!("{{{}}}", entries.join(","))
    });
    to_jstring(env, &json)
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeExpandSnippet(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    trigger: jstring,
) -> jstring {
    let t = from_jstring(env, trigger);
    let res = with_engine(handle, String::new(), |eng| {
        eng.expand_snippet_trigger(&t).unwrap_or_default()
    });
    to_jstring(env, &res)
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeRevertRetroactive(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    restored_prev: jstring,
    by_user: jboolean,
) {
    let w = from_jstring(env, restored_prev);
    with_engine(handle, (), |eng| eng.revert_retroactive_in_lattice(&w, by_user));
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeSeedPrefix(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    prefix: jstring,
    preceding_context: jstring,
    now_ms: jlong,
) {
    let p = from_jstring(env, prefix);
    let ctx_s = from_jstring(env, preceding_context);
    with_engine(handle, (), |eng| {
        eng.seed_prefix(&p, &ctx_s, now_ms.max(0) as u64)
    });
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeDiscardPendingObs(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) {
    with_engine(handle, (), |eng| eng.discard_pending_observation());
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeFlushPendingObs(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) {
    with_engine(handle, (), |eng| eng.flush_pending_observation());
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeCalibrateWord(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    expected_word: jstring,
    coords: jfloatArray,
    timestamps: jlongArray,
) -> jint {
    let word = from_jstring(env, expected_word);
    let fns = &**env;
    let flen = if coords.is_null() {
        0
    } else {
        (fns.v1_1.GetArrayLength)(env, coords) as usize
    };
    let mut floats = vec![0.0_f32; flen];
    if flen > 0 {
        (fns.v1_1.GetFloatArrayRegion)(env, coords, 0, flen as jsize, floats.as_mut_ptr());
    }
    let tlen = if timestamps.is_null() {
        0
    } else {
        (fns.v1_1.GetArrayLength)(env, timestamps) as usize
    };
    let mut ts_arr = vec![0i64; tlen];
    if tlen > 0 {
        (fns.v1_1.GetLongArrayRegion)(env, timestamps, 0, tlen as jsize, ts_arr.as_mut_ptr());
    }
    let mut taps = Vec::with_capacity(flen / 3);
    for (i, chunk) in floats.chunks_exact(3).enumerate() {
        let ts = ts_arr
            .get(i)
            .copied()
            .filter(|&v| v > 0)
            .map(|v| v as u64)
            .unwrap_or((i as u64 + 1) * 140);
        taps.push(TapPoint {
            x: chunk[0],
            y: chunk[1],
            timestamp_ms: ts,
            touch_major: 0.0,
            touch_minor: 0.0,
            orientation: chunk[2],
            press: None,
        });
    }
    with_engine(handle, 0, |eng| eng.calibrate_word(&word, &taps) as jint)
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeForgetWord(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    word: jstring,
) -> jboolean {
    let w = from_jstring(env, word);
    let ok = with_engine(handle, false, |eng| eng.forget_word_explicit(&w));
    if ok { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeIsUsuallyLowerCase(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    word: jstring,
) -> jboolean {
    let w = from_jstring(env, word);
    let lower = with_engine(handle, false, |eng| eng.is_usually_lower_case(&w));
    if lower { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeRemoveAntiCorrection(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    raw: jstring,
    rejected: jstring,
) -> jboolean {
    let r = from_jstring(env, raw);
    let j = from_jstring(env, rejected);
    let ok = with_engine(handle, false, |eng| eng.remove_anti_correction(&r, &j));
    if ok { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeBrainInspectorJson(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) -> jstring {
    let json = with_engine(handle, "{}".to_string(), |eng| {
        let (learned, anti, cal_keys, best_posture) = eng.inspector_snapshot();
        let st = &eng.brain.stats;
        let wpm = safe_f32(st.avg_wpm());
        let accept_pct = if st.total_autocorrects > 0 {
            let kept = st.total_autocorrects.saturating_sub(st.total_reverts);
            safe_f32((kept as f32 / st.total_autocorrects as f32) * 100.0)
        } else {
            100.0
        };
        let mut s = String::with_capacity(2048);
        s.push_str(&format!(
            "{{\"totalWords\":{},\"autocorrects\":{},\"reverts\":{},\"acceptPct\":{:.1},\"avgWpm\":{:.1},\"calibratedKeys\":{},\"posture\":{},\"neuralLoaded\":{},\"learned\":[",
            st.total_words,
            st.total_autocorrects,
            st.total_reverts,
            accept_pct,
            wpm,
            cal_keys,
            best_posture as u8,
            eng.model.is_loaded()
        ));
        for (i, (w, cnt, pin)) in learned.iter().enumerate() {
            if i > 0 {
                s.push(',');
            }
            s.push_str(&format!(
                "{{\"w\":\"{}\",\"n\":{},\"p\":{}}}",
                escape_json(w),
                cnt,
                pin
            ));
        }
        s.push_str("],\"anti\":[");
        for (i, (r, j, pen)) in anti.iter().enumerate() {
            if i > 0 {
                s.push(',');
            }
            s.push_str(&format!(
                "{{\"r\":\"{}\",\"j\":\"{}\",\"p\":{:.1}}}",
                escape_json(r),
                escape_json(j),
                safe_f32(*pen)
            ));
        }
        s.push_str("]}");
        s
    });
    to_jstring(env, &json)
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeOnWordDeleted(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    deleted_word: jstring,
) {
    let w = from_jstring(env, deleted_word);
    with_engine(handle, (), |eng| eng.on_word_deleted_matching(&w));
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeOnWordRestored(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    word: jstring,
) {
    let w = from_jstring(env, word);
    with_engine(handle, (), |eng| eng.on_word_restored(&w));
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeDebugGaussians(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) -> jstring {
    let json = with_engine(handle, "[]".to_string(), |eng| {
        let gs = eng.debug_gaussians();
        let mut s = String::with_capacity(1024);
        s.push('[');
        for (i, g) in gs.iter().enumerate() {
            if i > 0 {
                s.push(',');
            }
            s.push_str(&format!(
                "{{\"c\":\"{}\",\"x\":{:.4},\"y\":{:.4},\"sx\":{:.4},\"sy\":{:.4},\"n\":{}}}",
                g.ch,
                safe_f32(g.mean_x),
                safe_f32(g.mean_y),
                safe_f32(g.std_x),
                safe_f32(g.std_y),
                g.samples
            ));
        }
        s.push(']');
        s
    });
    to_jstring(env, &json)
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_NativeEngine_nativeStatsJson(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) -> jstring {
    let (panics, panic_at) = PANICS.lock().unwrap_or_else(|e| e.into_inner()).clone();
    let json = with_engine(handle, "{}".to_string(), |eng| {
        let (lex_n, learned_n, anti_n, neural, posture) = eng.stats_summary();
        let call_ms = safe_f32(eng.model.call_ms());
        format!(
            "{{\"lexiconWords\":{lex_n},\"learnedWords\":{learned_n},\"antiCorrections\":{anti_n},\"neuralLoaded\":{neural},\"modelCallMs\":{call_ms:.1},\"posture\":{posture},\"panics\":{panics},\"panicAt\":\"{}\"}}",
            escape_json(&panic_at)
        )
    });
    to_jstring(env, &json)
}

#[cfg(test)]
mod tests {
    use super::*;
    use fluxkey_core::spatial::default_qwerty_layout;

    fn type_word(h: &SharedEngine, word: &str) {
        let layout = default_qwerty_layout();
        for (i, b) in word.bytes().enumerate() {
            let g = layout[(b - b'a') as usize];
            h.run(|eng| eng.push_tap(TapPoint::simple(g.x, g.y, (i as u64 + 1) * 70)));
        }
    }

    #[test]
    fn a_panic_is_counted_by_its_place_and_not_by_its_words() {
        count_panics();
        count_panics();
        let h = SharedEngine::new();
        assert!(h.run(|_| -> () { panic!("typed text") }).is_none());
        let (count, at) = PANICS.lock().unwrap().clone();
        assert_eq!(count, 1);
        assert!(at.starts_with("fluxkey-ffi/src/lib.rs:"), "{at}");
        assert!(!at.contains("typed"));
    }

    fn committed(wire: &str) -> &str {
        wire.split('\u{1F}').next().unwrap()
    }

    #[test]
    fn a_word_is_committed_with_or_without_the_engine() {
        let h = SharedEngine::new();
        type_word(&h, "teh");
        assert_eq!(committed(&commit_word(&h, 1000, false)), "the");
        assert_eq!(committed(&commit_word(&h, 1000, false)), "", "no word");
        assert_eq!(h.panics(), 0);
    }

    #[test]
    fn literal_fallback_matches_the_commit_wire_layout() {
        let fields = |w: &str| w.split('\u{1F}').map(str::to_string).collect::<Vec<_>>();
        assert_eq!(fields(&literal_commit_wire("Don't")), ["Don't", "Don't", "0", "", "", "", ""]);
        assert_eq!(literal_commit_wire(""), "");

        let h = SharedEngine::new();
        type_word(&h, "hello");
        let wire = commit_word(&h, 1000, false);
        let header = wire.split('\u{1E}').next().unwrap();
        assert_eq!(fields(header).len(), 7);
    }
}
