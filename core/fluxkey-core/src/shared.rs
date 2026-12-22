//! The engine as the app uses it: behind a lock, safe against panics, with the language model working in the
//! background.

use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::Path;
use std::sync::atomic::{AtomicU32, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::Duration;

use crate::brain::BrainSnapshot;
use crate::gguf_lm::GgufTransformerLm;
use crate::model_worker::{Source, Worker};
use crate::tap_lm::TapDecoder;
use crate::FluxKeyEngine;

struct Inner {
    engine: Mutex<FluxKeyEngine>,
    panics: AtomicU32,
}

impl Inner {
    fn lock(&self) -> MutexGuard<'_, FluxKeyEngine> {
        self.engine.lock().unwrap_or_else(|poisoned| {
            self.panics.fetch_add(1, Ordering::Relaxed);
            let mut guard = poisoned.into_inner();
            guard.recover_after_panic();
            self.engine.clear_poison();
            guard
        })
    }
}

pub struct SharedEngine {
    inner: Arc<Inner>,
    worker: Worker,
}

impl Default for SharedEngine {
    fn default() -> Self {
        Self::new()
    }
}

impl SharedEngine {
    pub fn new() -> Self {
        let engine = FluxKeyEngine::new();
        let worker = Worker::new(Arc::clone(&engine.model.shared));
        Self { inner: Arc::new(Inner { engine: Mutex::new(engine), panics: AtomicU32::new(0) }), worker }
    }

    /// Run `f` on the engine. If it panics, return `None` and leave the engine idle but usable, with
    /// everything learned or loaded still in place. The guard is held outside `catch_unwind`, so a
    /// panic in `f` does not poison the mutex.
    pub fn run<R>(&self, f: impl FnOnce(&mut FluxKeyEngine) -> R) -> Option<R> {
        let mut guard = self.inner.lock();
        let result = catch_unwind(AssertUnwindSafe(|| f(&mut guard)));
        if result.is_err() {
            self.inner.panics.fetch_add(1, Ordering::Relaxed);
            guard.recover_after_panic();
        }
        drop(guard);
        self.worker.shared.wake();
        result.ok()
    }

    /// Panics caught (and recovered from) so far, so the app can log what would otherwise be silent.
    pub fn panics(&self) -> u32 {
        self.inner.panics.load(Ordering::Relaxed)
    }

    /// `false` means the bytes were rejected and the engine is unchanged.
    pub fn load_brain(&self, bytes: &[u8]) -> bool {
        // Parsed before taking the engine lock, so neither a slow nor a bad file can disturb typing.
        match catch_unwind(|| BrainSnapshot::parse(bytes)) {
            Ok(Ok(snapshot)) => self.run(|eng| eng.install_brain(snapshot)).is_some(),
            _ => false,
        }
    }

    /// Load the language model and give it to the worker, which starts to warm it up. Takes a while, but
    /// not on any lock. If it `may_pack`, the file is rewritten the first time in the form the kernels read.
    /// Without that the model only needs more memory. Returns the size of its vocabulary, or `None` if this
    /// file is of no use, in which case the present model stays.
    pub fn load_model(&self, path: impl AsRef<Path>, may_pack: bool) -> Option<usize> {
        let path = path.as_ref();
        let decoder = catch_unwind(|| {
            if may_pack {
                let _ = GgufTransformerLm::pack_file(path);
            }
            GgufTransformerLm::load_file(path).and_then(TapDecoder::new)
        });
        self.use_model(decoder.ok()?.ok()?)
    }

    pub fn use_model(&self, decoder: TapDecoder) -> Option<usize> {
        let size = decoder.model().vocab_size();
        let engine = Arc::downgrade(&self.inner);
        let look = move |words: usize| {
            let inner = engine.upgrade()?;
            let guard = inner.lock();
            // It only reads, so after a panic the engine is as it was.
            let job = catch_unwind(AssertUnwindSafe(|| guard.model_job(words)));
            if job.is_err() {
                inner.panics.fetch_add(1, Ordering::Relaxed);
            }
            job.ok()
        };
        self.worker.load(decoder, || Box::new(look) as Source).then_some(size)
    }

    pub fn unload_model(&self) {
        self.worker.shared.unload();
    }

    pub fn has_model(&self) -> bool {
        self.worker.shared.is_loaded()
    }

    /// Whether to predict the next word after each word.
    pub fn set_next_word_wanted(&self, wanted: bool) {
        self.worker.shared.set_next_word_wanted(wanted);
    }

    /// The word that probably comes next. For a background thread: it waits, but not on the engine's lock.
    /// `None` if the model is unsure or absent, if it takes longer than `timeout` or if the text changes.
    pub fn next_word(&self, timeout: Duration) -> Option<String> {
        self.worker.shared.next_word(timeout)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::spatial::default_qwerty_layout;
    use crate::types::{letter_idx, TapPoint};

    fn type_word(h: &SharedEngine, word: &str) {
        let layout = default_qwerty_layout();
        for (i, c) in word.chars().enumerate() {
            let g = layout[letter_idx(c).unwrap()];
            h.run(|e| e.push_tap(TapPoint::simple(g.x, g.y, 80 * i as u64 + 80)));
        }
    }

    fn commit(h: &SharedEngine) -> String {
        h.run(|e| e.commit_word(1000).committed).unwrap()
    }

    #[test]
    fn a_panic_in_one_call_does_not_disable_later_calls() {
        let h = SharedEngine::new();
        h.run(|eng| {
            eng.learn_word_explicit("Zyxxy");
            eng.set_incognito(true);
        });
        type_word(&h, "hel");
        let before = h.run(|eng| eng.lexicon.word_count());

        assert!(h.run(|_| -> () { panic!("engine bug") }).is_none());

        assert!(!h.inner.engine.is_poisoned());
        assert_eq!(h.panics(), 1);
        assert_eq!(h.run(|eng| eng.has_active_word()), Some(false), "half-typed word is dropped");
        assert_eq!(h.run(|eng| eng.lexicon.word_count()), before);
        assert_eq!(h.run(|eng| eng.brain.learned_words.contains_key("zyxxy")), Some(true));

        type_word(&h, "teh");
        assert_eq!(commit(&h), "the");
        // Still incognito: nothing typed after the recovery may be learned.
        h.run(|eng| eng.reset_sentence());
        assert_eq!(h.run(|eng| eng.brain.session_cache.len()), Some(0));
    }

    #[test]
    fn an_already_poisoned_mutex_is_recovered() {
        let h = SharedEngine::new();
        type_word(&h, "hel");
        let _ = catch_unwind(AssertUnwindSafe(|| {
            let _guard = h.inner.engine.lock().unwrap();
            panic!("died holding the lock");
        }));
        assert!(h.inner.engine.is_poisoned());
        assert_eq!(h.run(|eng| eng.has_active_word()), Some(false));
        assert!(!h.inner.engine.is_poisoned());
        type_word(&h, "teh");
        assert_eq!(commit(&h), "the");
    }

    #[test]
    fn rejected_brain_leaves_the_engine_alone() {
        let h = SharedEngine::new();
        h.run(|eng| eng.learn_word_explicit("Zyxxy"));
        let good = h.run(|eng| eng.save_brain_bytes()).unwrap();
        type_word(&h, "hel");
        assert!(!h.load_brain(&good[..good.len() - 1]));
        assert!(!h.load_brain(&[]));
        assert_eq!(h.run(|eng| eng.brain.learned_words.len()), Some(1));
        assert_eq!(h.run(|eng| eng.has_active_word()), Some(true));
        assert_eq!(h.panics(), 0);
        assert!(SharedEngine::new().load_brain(&good));
    }

    #[test]
    fn only_a_tap_model_is_loaded() {
        let h = SharedEngine::new();
        assert_eq!(h.load_model("/no/such/file", true), None);
        let dir = std::env::temp_dir().join(format!("fluxkey_shared_{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("model.gguf");
        std::fs::write(&path, crate::tests::tiny_gguf()).unwrap();
        assert_eq!(h.load_model(&path, true), None);
        std::fs::write(&path, include_bytes!("../tests/data/tap_tiny_q8.bin")).unwrap();
        let plain = std::fs::read(&path).unwrap();
        let size = h.load_model(&path, false).unwrap();
        assert!(std::fs::read(&path).unwrap() == plain);
        assert_eq!(h.load_model(&path, true), Some(size));
        assert!(std::fs::read(&path).unwrap() != plain, "packed");
        assert!(size > 0 && h.has_model());
        // A bad file does not cost the good model.
        std::fs::write(dir.join("bad.gguf"), b"GGUF").unwrap();
        assert_eq!(h.load_model(dir.join("bad.gguf"), true), None);
        assert!(h.has_model());
        drop(h);
        // As in the settings: load, look at the size, close.
        assert_eq!(SharedEngine::new().load_model(&path, true), Some(size));
        std::fs::remove_dir_all(&dir).unwrap();
    }
}
