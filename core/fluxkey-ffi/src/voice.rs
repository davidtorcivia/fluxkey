//! The speech engine (`dev.fluxkey.ime.VoiceEngine`). Kotlin makes all calls for a handle on one thread. The typing
//! engine is not involved.

use std::panic::{catch_unwind, AssertUnwindSafe};

use fluxkey_core::mmap::MappedBytes;
use fluxkey_voice::Voice;
use jni_sys::{jclass, jlong, jshortArray, jsize, jstring, JNIEnv};

use super::{count_panics, from_jstring, to_jstring};

/// What a handle points to. Empty after a panic: whatever state it left behind is not used again.
type Slot = Option<Voice>;

/// Null if there is nothing to ask, or no longer.
unsafe fn ask(env: *mut JNIEnv, handle: jlong, f: impl FnOnce(&mut Voice) -> String) -> jstring {
    // SAFETY: a handle that is not 0 comes from `nativeOpen`, and Kotlin has only one thread for it.
    let Some(slot) = (handle as *mut Slot).as_mut() else { return std::ptr::null_mut() };
    match catch_unwind(AssertUnwindSafe(|| slot.as_mut().map(f))) {
        Ok(Some(text)) => to_jstring(env, &text),
        Ok(None) => std::ptr::null_mut(),
        Err(_) => {
            let _ = catch_unwind(AssertUnwindSafe(|| *slot = None));
            std::ptr::null_mut()
        }
    }
}

/// 0 if these are not the two model files.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_VoiceEngine_nativeOpen(
    env: *mut JNIEnv,
    _cls: jclass,
    asr: jstring,
    vad: jstring,
) -> jlong {
    count_panics();
    let (asr, vad) = (from_jstring(env, asr), from_jstring(env, vad));
    let opened = catch_unwind(|| {
        // Mapped, so that the model is in memory once and not twice while it loads.
        let (asr, vad) = (MappedBytes::map_file(asr).ok()?, MappedBytes::map_file(vad).ok()?);
        Voice::open(&asr, &vad).ok()
    });
    match opened {
        Ok(Some(voice)) => Box::into_raw(Box::new(Some(voice) as Slot)) as jlong,
        _ => 0,
    }
}

/// Null if it failed for good.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_VoiceEngine_nativePush(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    samples: jshortArray,
) -> jstring {
    let fns = &**env;
    let mut sound = vec![0i16; (fns.v1_1.GetArrayLength)(env, samples) as usize];
    (fns.v1_1.GetShortArrayRegion)(env, samples, 0, sound.len() as jsize, sound.as_mut_ptr());
    ask(env, handle, |voice| voice.push(&sound))
}

/// Null if it failed for good.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_VoiceEngine_nativeFinish(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) -> jstring {
    ask(env, handle, Voice::finish)
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_VoiceEngine_nativeCancel(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) {
    ask(env, handle, |voice| {
        voice.cancel();
        String::new()
    });
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_fluxkey_ime_VoiceEngine_nativeClose(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) {
    if handle != 0 {
        let _ = catch_unwind(|| drop(Box::from_raw(handle as *mut Slot)));
    }
}
