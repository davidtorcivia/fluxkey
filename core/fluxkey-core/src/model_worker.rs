//! The language model at work while the user types.
//!
//! One background thread owns the model (`TapDecoder`). It answers how probable a word is after the text
//! before it. The taps have no part in that, so a score holds until the next word begins:
//!   - After every word it reads the new text, which is most of the work, and predicts the next word.
//!   - After every tap it scores the words the engine hesitates between. Usually there are none.
//!   - If the word before could be another one, it also scores the new word after each of those. That comes
//!     last, and Space does not wait for it.
//!
//! When Space comes, the engine takes what is there and decides without the model if there is nothing.
//!
//! How the two sides meet:
//!   - The engine only counts: each change of the word or the text before it moves `epoch` on, and the
//!     thread is woken. Nothing is copied and nothing is waited for.
//!   - The thread then takes a short look at the engine (`Job`, made by `FluxKeyEngine::model_job`). That
//!     needs the engine's lock for about as long as a commit. It always looks at the present state, so
//!     whatever it missed in between is skipped.
//!   - While the network runs, the thread holds no lock. It looks at `context` before every layer and drops
//!     work for an earlier text. Another tap does not stop it: the scores are still right, and on a slow
//!     device no pass would ever be finished.
//!   - `take_scores` waits at Space, but only if the thread is on exactly this word and nearly done.
//!
//! Lock order: engine, then `incoming` or `results`. The thread never asks for the engine while it holds one
//! of the others, and never holds one of them while the network runs.
//!
//! Tests and the evaluation run the same code inside the engine's calls instead, see `Inline`.

use std::collections::{HashMap, VecDeque};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex, MutexGuard, OnceLock};
use std::thread::Thread;
use std::time::{Duration, Instant};

use crate::gguf_lm::Halt;
use crate::tap_lm::{context_window, Capitals, ScoreOptions, Stop, TapDecoder, WordScore};

mod boost;
#[cfg(test)]
mod tests;

/// Space waits this long at most for scores that are about to be ready.
pub const SPACE_WAIT: Duration = Duration::from_millis(6);

/// If one scoring call typically takes longer than this, the model is left alone: most answers would come
/// after Space, and the work would never end.
const IDLE_ABOVE: Duration = Duration::from_millis(150);
/// A device can be slow for a while only, such as while it starts an app. Measure again after this long, and
/// each time it is still slow after twice as long, up to a limit.
const TRY_AGAIN: Duration = Duration::from_secs(5);
const TRY_AGAIN_MAX: Duration = Duration::from_secs(60);
/// The typical time is the median of so many calls.
const CALLS: usize = 15;
const FIRST_CALLS: usize = 3;

/// After this long without work, Android may have dropped the weights from memory.
const COLD_AFTER: Duration = Duration::from_secs(60);

/// `ln 0.25`. A next word is shown if the model gives it this probability. On held-out text that is about one
/// word in five, and 38% of those are right.
const NEXT_WORD_LP: f32 = -1.386;

const ALL: ScoreOptions = ScoreOptions {
    fold_initial_case: true,
    require_end: false,
    prune_margin: 12.0,
    max_steps: 64,
    max_rounds: usize::MAX,
};
/// Only what is known already.
const KNOWN: ScoreOptions = ScoreOptions { max_rounds: 0, ..ALL };

/// The engine's state as far as the model is concerned.
#[derive(Debug, Clone, Default)]
pub struct Job {
    epoch: u64,
    context: u64,
    /// `context_window` of the text before the word.
    pub window: String,
    pub capitals: Capitals,
    /// A word is being typed.
    pub typing: bool,
    /// The candidates the engine hesitates between, or just the one it will take.
    pub words: Vec<String>,
    /// It does hesitate, so their scores decide about this word.
    pub open: bool,
    /// Words that could stand in place of the last one, and `window` with each of them.
    pub others: Vec<(String, String)>,
}

/// `ln P(word | text before it)`, as far as it was ready when Space came.
#[derive(Debug, Clone, Default)]
pub struct ModelScores {
    next: HashMap<String, WordScore>,
    /// The same with another word in place of the last one, by (that word, new word).
    after: HashMap<(String, String), WordScore>,
    /// Words that were compared to the end. Some may be far behind the others, and then it is not known how far.
    settled: Vec<String>,
}

impl ModelScores {
    /// `None` if the model was not asked in time or cannot produce the word. Always finite. `word` is spelled
    /// as in `Job::words`.
    pub fn next(&self, word: &str) -> Option<WordScore> {
        self.next.get(word).copied().filter(|s| s.logp.is_finite())
    }

    /// How much more probable `word` would be with `other` in place of the last word. `None` unless both
    /// probabilities are known exactly.
    pub fn gain_after(&self, other: &str, word: &str) -> Option<f32> {
        let after = self.after.get(&(other.to_string(), word.to_string()))?;
        let next = self.next(word)?;
        (after.exact && next.exact && after.logp.is_finite()).then_some(after.logp - next.logp)
    }

    #[cfg(test)]
    pub(crate) fn with(next: &[(&str, f32, bool)], after: &[(&str, &str, f32, bool)]) -> Self {
        let next = next.iter().map(|&(w, logp, exact)| (w.to_string(), WordScore { logp, exact }));
        let after = after.iter().map(|&(o, w, logp, exact)| ((o.to_string(), w.to_string()), WordScore { logp, exact }));
        Self { next: next.collect(), after: after.collect(), settled: Vec::new() }
    }

    /// Whether a comparison of `words` has nothing left to compute.
    pub fn settles<'a>(&self, mut words: impl Iterator<Item = &'a str>) -> bool {
        words.all(|w| self.settled.iter().any(|s| s == w) || self.next.get(w).is_some_and(|s| s.exact))
    }

    fn settles_after(&self, words: &[String], others: &[(String, String)]) -> bool {
        let exact = |s: Option<&WordScore>| s.is_some_and(|s| s.exact);
        words.iter().all(|w| {
            exact(self.next.get(w)) && others.iter().all(|(o, _)| exact(self.after.get(&(o.clone(), w.clone()))))
        })
    }
}

#[derive(Default)]
struct Results {
    epoch: u64,
    context: u64,
    /// They hold for all words after the same text with the same `capitals`.
    scores: ModelScores,
    capitals: Capitals,
    /// Set while scores that decide about the word of `epoch` are being computed.
    since: Option<Instant>,
    /// Everything for `epoch` is done.
    finished: bool,
    /// The next word after this text, once that is settled.
    next_word: Option<Option<String>>,
}

enum Incoming {
    Load(Box<TapDecoder>),
    Unload,
}

/// What engine and worker share.
pub struct Shared {
    epoch: AtomicU64,
    context: AtomicU64,
    /// There is a change the thread was not woken for yet.
    posted: AtomicBool,
    loaded: AtomicBool,
    next_word_wanted: AtomicBool,
    quit: AtomicBool,
    /// How often `incoming` was filled.
    models: AtomicU32,
    /// Typical duration of a scoring call in microseconds, 0 if unknown.
    call_us: AtomicU32,
    /// Passes over the weights so far.
    passes: AtomicU64,
    thread: OnceLock<Thread>,
    incoming: Mutex<Option<Incoming>>,
    results: Mutex<Results>,
    /// `results` got something new, or became pointless to wait for.
    ready: Condvar,
    /// Makes each layer take this many microseconds longer, or panic if it is negative.
    #[cfg(test)]
    trouble: std::sync::atomic::AtomicI64,
}

/// Nothing panics while holding one of these locks, so the data is good even if the lock says otherwise.
fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

impl Shared {
    fn new() -> Self {
        Self {
            epoch: AtomicU64::new(1),
            context: AtomicU64::new(1),
            posted: AtomicBool::new(false),
            loaded: AtomicBool::new(false),
            next_word_wanted: AtomicBool::new(false),
            quit: AtomicBool::new(false),
            models: AtomicU32::new(0),
            call_us: AtomicU32::new(0),
            passes: AtomicU64::new(0),
            thread: OnceLock::new(),
            incoming: Mutex::new(None),
            results: Mutex::new(Results::default()),
            ready: Condvar::new(),
            #[cfg(test)]
            trouble: Default::default(),
        }
    }

    /// Whether to drop the work for `context` with the model that came as number `model`. Asked before every
    /// layer.
    fn is_past(&self, context: u64, model: u32) -> bool {
        #[cfg(test)]
        match self.trouble.load(Ordering::Relaxed) {
            us if us < 0 => panic!("a bug in the network"),
            us => std::thread::sleep(Duration::from_micros(us as u64)),
        }
        self.context.load(Ordering::Relaxed) != context
            || self.models.load(Ordering::Relaxed) != model
            || self.quit.load(Ordering::Relaxed)
    }

    pub fn is_loaded(&self) -> bool {
        self.loaded.load(Ordering::Acquire)
    }

    /// Wake the thread if there is something new. Call this after letting go of the engine's lock, which is
    /// the first thing the thread wants.
    pub fn wake(&self) {
        if self.posted.swap(false, Ordering::AcqRel) {
            if let Some(thread) = self.thread.get() {
                thread.unpark();
            }
        }
    }

    fn post(&self) {
        self.epoch.fetch_add(1, Ordering::AcqRel);
        self.posted.store(true, Ordering::Release);
    }

    fn hand_over(&self, what: Incoming) {
        let mut incoming = lock(&self.incoming);
        let load = matches!(what, Incoming::Load(_));
        let replaced = incoming.replace(what);
        self.models.fetch_add(1, Ordering::AcqRel);
        self.loaded.store(load, Ordering::Release);
        self.call_us.store(0, Ordering::Relaxed);
        drop(incoming);
        // Nobody will bring what somebody may be waiting for.
        self.forget();
        self.post();
        self.wake();
        drop(replaced);
    }

    /// The model goes away when the thread sees this, before the next layer.
    pub fn unload(&self) {
        if self.is_loaded() {
            self.hand_over(Incoming::Unload);
        }
    }

    pub fn set_next_word_wanted(&self, wanted: bool) {
        if self.next_word_wanted.swap(wanted, Ordering::AcqRel) == wanted {
            return;
        }
        if wanted {
            self.post();
            self.wake();
        } else {
            // For whoever waits for one.
            self.update(|_| {});
        }
    }

    /// Wait until the next word after the present text is known. `None` if the model is unsure or absent,
    /// if it takes too long or if the text changes.
    pub fn next_word(&self, timeout: Duration) -> Option<String> {
        let context = self.context.load(Ordering::Acquire);
        let until = Instant::now() + timeout;
        let mut results = lock(&self.results);
        loop {
            let pointless = !self.is_loaded()
                || !self.next_word_wanted.load(Ordering::Acquire)
                || self.context.load(Ordering::Acquire) != context;
            if pointless {
                return None;
            }
            if let (true, Some(word)) = (results.context == context, &results.next_word) {
                return word.clone();
            }
            let left = until.checked_duration_since(Instant::now()).filter(|d| !d.is_zero())?;
            results = self.ready.wait_timeout(results, left).unwrap_or_else(|e| e.into_inner()).0;
        }
    }

    /// The scores for the word being committed, which has these `capitals`. `None` without a model.
    fn take_scores(&self, capitals: Capitals) -> Option<ModelScores> {
        if !self.is_loaded() {
            return None;
        }
        let (epoch, context) = (self.epoch.load(Ordering::Acquire), self.context.load(Ordering::Acquire));
        let mut results = lock(&self.results);
        let coming = |r: &Results| r.epoch == epoch && r.since.is_some();
        if let Some(since) = results.since.filter(|_| coming(&results)) {
            let typical = Duration::from_micros(self.call_us.load(Ordering::Relaxed).into());
            if typical.saturating_sub(since.elapsed()) <= SPACE_WAIT {
                let waited = self.ready.wait_timeout_while(results, SPACE_WAIT, |r| coming(r));
                results = waited.unwrap_or_else(|e| e.into_inner()).0;
            }
        }
        // The text changes with this commit, so they are of no more use here.
        let scores = std::mem::take(&mut results.scores);
        let right = results.context == context && results.capitals == capitals;
        Some(if right { scores } else { ModelScores::default() })
    }

    fn update(&self, f: impl FnOnce(&mut Results)) {
        f(&mut lock(&self.results));
        self.ready.notify_all();
    }

    fn forget(&self) {
        self.update(|r| *r = Results::default());
    }
}

/// Median time of the recent scoring calls and what follows from it.
struct Pace {
    recent: VecDeque<Duration>,
    idle_since: Option<Instant>,
    /// How long to leave the model alone if it is too slow.
    pause: Duration,
}

impl Default for Pace {
    fn default() -> Self {
        Self { recent: VecDeque::new(), idle_since: None, pause: TRY_AGAIN }
    }
}

impl Pace {
    fn typical(&self) -> Option<Duration> {
        let mut sorted: Vec<Duration> = self.recent.iter().copied().collect();
        sorted.sort_unstable();
        sorted.get(sorted.len() / 2).copied().filter(|_| sorted.len() >= FIRST_CALLS)
    }

    fn finished(&mut self, took: Duration) {
        if self.recent.len() == CALLS {
            self.recent.pop_front();
        }
        self.recent.push_back(took);
    }

    /// A call that was stopped would have taken longer than this. Without counting those, a device where
    /// no call ever finishes would look unmeasured.
    fn stopped(&mut self, after: Duration) {
        if self.typical().is_none_or(|typical| after > typical) {
            self.finished(after);
        }
    }

    fn is_too_slow(&mut self, now: Instant) -> bool {
        let Some(typical) = self.typical() else { return false };
        if typical <= IDLE_ABOVE {
            self.pause = TRY_AGAIN;
            return false;
        }
        let since = *self.idle_since.get_or_insert(now);
        let try_again = now.duration_since(since) >= self.pause;
        if try_again {
            *self = Self { pause: (self.pause * 2).min(TRY_AGAIN_MAX), ..Self::default() };
        }
        !try_again
    }
}

/// The side that runs the network, whichever thread it is on.
#[derive(Default)]
struct Runner {
    decoder: Option<Box<TapDecoder>>,
    last: Option<Instant>,
}

impl Runner {
    /// Do `job` and publish the scores as they come. Returns how long the first call that needed the network
    /// took. With `rounds` 1 only what the text alone gives is there in time.
    fn work(&mut self, job: &Job, rounds: usize, shared: &Shared, stop: Stop) -> (Option<Duration>, Result<(), Halt>) {
        let Some(d) = self.decoder.as_mut() else { return (None, Ok(())) };
        let start = Instant::now();
        let mut asks = job.open;
        shared.update(|r| {
            if r.context != job.context {
                *r = Results { context: job.context, ..Results::default() };
            }
            if job.typing && r.capitals != job.capitals {
                r.scores = ModelScores::default();
                r.capitals = job.capitals;
            }
            if job.typing || job.window.is_empty() {
                // Too late to suggest anything, or nothing to go by.
                r.next_word.get_or_insert(None);
            }
            asks = asks && !r.scores.settles(job.words.iter().map(String::as_str));
            r.epoch = job.epoch;
            r.since = asks.then_some(start);
            r.finished = false;
        });
        if self.last.replace(start).is_some_and(|last| start - last > COLD_AFTER) {
            // Read the weights now rather than after the first tap.
            d.model_mut().truncate_slots(0);
        }
        d.record_window(job.window.clone());
        d.set_capitals(job.capitals);

        let passes = d.model().pass_count();
        let mut took = None;
        let mut timed = |d: &TapDecoder| {
            if d.model().pass_count() > passes {
                took.get_or_insert_with(|| start.elapsed());
            }
        };
        let done = (|| {
            let others: Vec<&str> = job.others.iter().map(|o| o.1.as_str()).collect();
            if !job.typing || rounds == 1 {
                // The text up to the word, which all scores begin with.
                let read = d.score_next_after(&others, &[], &ALL, stop).map(drop);
                timed(d);
                read?;
            }
            if !job.typing {
                return Self::predict(d, job, shared, stop);
            }
            if asks && !Self::score(d, job, &[], &KNOWN, shared, stop)? && rounds > 1 {
                let scored = Self::score(d, job, &[], &ALL, shared, stop);
                timed(d);
                scored?;
            }
            shared.update(|r| r.since = None);
            if !job.others.is_empty() && !lock(&shared.results).scores.settles_after(&job.words, &job.others) {
                let opts = if rounds > 1 { &ALL } else { &KNOWN };
                let scored = Self::score(d, job, &job.others, opts, shared, stop);
                timed(d);
                scored?;
            }
            shared.update(|r| r.finished = r.epoch == job.epoch);
            Ok(())
        })();
        shared.passes.fetch_add(d.model().pass_count() - passes, Ordering::Relaxed);
        (took, done)
    }

    /// Score the words after the text, and after the text with each of `others`. False if something is left to
    /// compute.
    fn score(
        d: &mut TapDecoder,
        job: &Job,
        others: &[(String, String)],
        opts: &ScoreOptions,
        shared: &Shared,
        stop: Stop,
    ) -> Result<bool, Halt> {
        let words: Vec<&str> = job.words.iter().map(String::as_str).collect();
        let windows: Vec<&str> = others.iter().map(|o| o.1.as_str()).collect();
        let (scores, are_final) = d.score_next_after(&windows, &words, opts, stop)?;
        let mut scores = scores.into_iter();
        shared.update(|r| {
            // Unless the model was unloaded or Space took the results.
            if r.context != job.context || r.epoch != job.epoch {
                return;
            }
            for (word, score) in job.words.iter().zip(scores.next().unwrap_or_default()) {
                add(&mut r.scores.next, word.clone(), score);
            }
            for ((other, _), scores) in others.iter().zip(scores) {
                for (word, score) in job.words.iter().zip(scores) {
                    add(&mut r.scores.after, (other.clone(), word.clone()), score);
                }
            }
            if are_final {
                r.scores.settled = job.words.clone();
            }
        });
        Ok(are_final)
    }

    /// Between two words: what the next one could be.
    fn predict(d: &mut TapDecoder, job: &Job, shared: &Shared, stop: Stop) -> Result<(), Halt> {
        let known = lock(&shared.results).next_word.is_some();
        if known || !shared.next_word_wanted.load(Ordering::Acquire) {
            return Ok(());
        }
        // Once a letter is typed, nobody wants to know any more.
        let stop = || stop() || shared.epoch.load(Ordering::Relaxed) != job.epoch;
        let best = d.predict_next(1, &stop)?.pop();
        let word = best.filter(|b| b.logp >= NEXT_WORD_LP && is_plain_word(&b.word)).map(|b| b.word);
        shared.update(|r| {
            if r.context == job.context {
                r.next_word = Some(word);
            }
        });
        Ok(())
    }
}

/// Keep what is exact, and leave out what says nothing.
fn add<K: std::hash::Hash + Eq>(scores: &mut HashMap<K, WordScore>, key: K, score: WordScore) {
    if score.exact || score.logp < 0.0 && scores.get(&key).is_none_or(|old| !old.exact) {
        scores.insert(key, score);
    }
}

fn is_plain_word(word: &str) -> bool {
    word.len() >= 2
        && word.starts_with(|c: char| c.is_ascii_alphabetic())
        && word.chars().all(|c| c.is_ascii_alphabetic() || c == '\'')
}

/// Looks at the engine: `None` if it is gone.
pub type Source = Box<dyn Fn() -> Option<Job> + Send>;

/// The thread. Started with the first model, it lives until `quit`.
fn run(shared: &Shared, source: &Source) {
    let boost = boost::Boost::new();
    let mut runner = Runner::default();
    let mut pace = Pace::default();
    let mut seen = 0;
    while !shared.quit.load(Ordering::Acquire) {
        let mut next = lock(&shared.incoming);
        let (incoming, model) = (next.take(), shared.models.load(Ordering::Acquire));
        drop(next);
        if let Some(what) = incoming {
            pace = Pace::default();
            runner = Runner::default();
            shared.forget();
            if let Incoming::Load(decoder) = what {
                runner.decoder = Some(decoder);
            }
            seen = 0;
        }
        let epoch = shared.epoch.load(Ordering::Acquire);
        if epoch == seen || runner.decoder.is_none() {
            std::thread::park();
            continue;
        }
        if pace.is_too_slow(Instant::now()) {
            let context = shared.context.load(Ordering::Acquire);
            shared.update(|r| *r = Results { context, next_word: Some(None), ..Results::default() });
            seen = epoch;
            continue;
        }
        let Some(job) = source() else {
            seen = epoch;
            continue;
        };
        seen = job.epoch;
        let stop = || shared.is_past(job.context, model);
        match catch_unwind(AssertUnwindSafe(|| runner.work(&job, 2, shared, &stop))) {
            Ok((took, done @ (Ok(()) | Err(Halt::Stopped)))) => {
                if let Some(took) = took {
                    if done.is_ok() {
                        pace.finished(took);
                        boost.worked(took);
                    } else {
                        pace.stopped(took);
                    }
                    let typical = pace.typical().unwrap_or_default().as_micros();
                    shared.call_us.store(typical.min(u32::MAX as u128) as u32, Ordering::Relaxed);
                }
            }
            // Broken weights or a bug. The engine does without from here on.
            Ok((_, Err(Halt::Failed(_)))) | Err(_) => {
                runner = Runner::default();
                let next = lock(&shared.incoming);
                if next.is_none() {
                    shared.loaded.store(false, Ordering::Release);
                }
                drop(next);
                shared.forget();
            }
        }
    }
}

/// When the evaluation asks the model.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum When {
    EachTap,
    /// With the finished word only: cheaper, and the same scores as after the last tap.
    AtCommit,
}

/// The worker's work done in place, for tests and the evaluation.
#[derive(Debug, Clone, Copy)]
pub struct Inline {
    pub when: When,
    /// 0: the scores never arrive. 1: only those that the text alone gives. More: all.
    pub rounds: usize,
    /// With `When::EachTap`, the scores arrive so many changes late.
    pub late: usize,
    /// Also in private fields, which is how `fluxkey-bench` switches learning off.
    pub in_private: bool,
}

impl Default for Inline {
    fn default() -> Self {
        Self { when: When::EachTap, rounds: 2, late: 0, in_private: false }
    }
}

struct InPlace {
    opts: Inline,
    runner: Runner,
    late: VecDeque<Job>,
}

/// The engine's end.
pub struct ModelLink {
    pub(crate) shared: Arc<Shared>,
    in_place: Option<Box<InPlace>>,
    /// The taps and the text that `epoch` and `context` stand for.
    revision: u64,
    text: String,
    window: String,
    posted_at: Instant,
}

impl Default for ModelLink {
    fn default() -> Self {
        Self {
            shared: Arc::new(Shared::new()),
            in_place: None,
            revision: 0,
            text: String::new(),
            window: String::new(),
            posted_at: Instant::now(),
        }
    }
}

impl ModelLink {
    pub fn is_loaded(&self) -> bool {
        self.shared.is_loaded()
    }

    /// Typical duration of a scoring call, 0 if unknown.
    pub fn call_ms(&self) -> f32 {
        self.shared.call_us.load(Ordering::Relaxed) as f32 / 1000.0
    }

    /// Passes over the weights so far.
    pub fn passes(&self) -> u64 {
        self.shared.passes.load(Ordering::Relaxed)
    }

    pub(crate) fn run_in_place(&mut self, decoder: TapDecoder, opts: Inline) {
        let runner = Runner { decoder: Some(Box::new(decoder)), last: None };
        self.in_place = Some(Box::new(InPlace { opts, runner, late: VecDeque::new() }));
        self.shared.loaded.store(true, Ordering::Release);
    }

    pub(crate) fn in_place(&self) -> Option<Inline> {
        self.in_place.as_ref().map(|p| p.opts)
    }

    /// The word is at `revision` now, after `text`. False if that is nothing new. With `opened`, a keyboard
    /// that was away for long prepares anyway.
    pub(crate) fn note(&mut self, revision: u64, text: &str, opened: bool) -> bool {
        let mut new_text = None;
        if text != self.text {
            self.text = text.into();
            new_text = Some(context_window(text, &self.window)).filter(|w| *w != self.window);
        }
        let now = Instant::now();
        let cold = opened && now - self.posted_at > COLD_AFTER;
        if new_text.is_none() && revision == self.revision && !cold {
            return false;
        }
        self.posted_at = now;
        self.revision = revision;
        if let Some(window) = new_text {
            self.window = window;
            self.shared.context.fetch_add(1, Ordering::AcqRel);
        }
        self.shared.post();
        true
    }

    #[cfg(test)]
    pub(crate) fn window(&self) -> &str {
        &self.window
    }

    /// The present text, for the engine to fill in the rest.
    pub(crate) fn job(&self) -> Job {
        Job {
            epoch: self.shared.epoch.load(Ordering::Acquire),
            context: self.shared.context.load(Ordering::Acquire),
            window: self.window.clone(),
            ..Job::default()
        }
    }

    pub(crate) fn work_in_place(&mut self, job: Job) {
        let Some(p) = &mut self.in_place else { return };
        p.late.push_back(job);
        while p.late.len() > p.opts.late {
            let job = p.late.pop_front().expect("not empty");
            if p.opts.rounds > 0 {
                let (_, done) = p.runner.work(&job, p.opts.rounds, &self.shared, &|| false);
                done.expect("the model works");
            }
        }
    }

    /// Whether the word being typed is scored by now, and whether that is final.
    #[cfg(test)]
    pub fn scored(&self) -> (bool, bool) {
        let r = lock(&self.shared.results);
        let current = r.epoch == self.shared.epoch.load(Ordering::Acquire);
        (current && r.since.is_none() && !r.scores.next.is_empty(), current && r.finished)
    }

    /// What is known about the candidates of the word being committed. `None` without a model.
    pub(crate) fn take_scores(&self, capitals: Capitals) -> Option<ModelScores> {
        self.shared.take_scores(capitals)
    }
}

/// Starts the thread when there is a first model for it, and ends it.
pub(crate) struct Worker {
    pub shared: Arc<Shared>,
    starting: Mutex<()>,
}

impl Worker {
    pub fn new(shared: Arc<Shared>) -> Self {
        Self { shared, starting: Mutex::new(()) }
    }

    /// `source` is only used if the thread does not run yet. False if it cannot be started.
    pub fn load(&self, decoder: TapDecoder, source: impl FnOnce() -> Source) -> bool {
        let starting = lock(&self.starting);
        if self.shared.thread.get().is_none() {
            let (shared, source) = (Arc::clone(&self.shared), source());
            let started = std::thread::Builder::new().name("model".into()).spawn(move || run(&shared, &source));
            let Ok(handle) = started else { return false };
            let _ = self.shared.thread.set(handle.thread().clone());
        }
        drop(starting);
        self.shared.hand_over(Incoming::Load(Box::new(decoder)));
        true
    }
}

impl Drop for Worker {
    /// The thread ends by itself, at the next layer. It owns or shares all it uses, so nobody has to wait.
    fn drop(&mut self) {
        self.shared.quit.store(true, Ordering::Release);
        self.shared.loaded.store(false, Ordering::Release);
        self.shared.post();
        self.shared.wake();
        self.shared.ready.notify_all();
    }
}
