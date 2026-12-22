//! The language model at work while the user types.
//!
//! One background thread owns the model (`TapDecoder`). After every tap it scores the words the engine
//! would choose from, and after every word it predicts the next one. When Space comes, the engine takes
//! what is there and decides without the model if there is nothing.
//!
//! How the two sides meet:
//!   - The engine only counts: each change of the word or the text before it moves `epoch` on, and the
//!     thread is woken. Nothing is copied and nothing is waited for.
//!   - The thread then takes a short look at the engine (`Job`, made by `FluxKeyEngine::model_job`). That
//!     needs the engine's lock for about as long as a commit. It always looks at the present state, so
//!     whatever it missed in between is skipped.
//!   - While the network runs, the thread holds no lock. It looks at `epoch` before every layer and drops
//!     work that is out of date; passes that were finished are not repeated.
//!   - `scores` waits at Space, but only if the thread is on exactly this word and nearly done.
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

use crate::gguf_lm::{CharMix, Halt};
use crate::tap_lm::{context_window, Capitals, ScoreOptions, Stop, TapDecoder, WordScore};

mod boost;
#[cfg(test)]
mod tests;

/// How many candidates are scored, and how many on a slow device. What was typed literally is added.
pub const WORDS: usize = 6;
const FEW_WORDS: usize = 3;

/// Space waits this long at most for scores that are about to be ready.
pub const SPACE_WAIT: Duration = Duration::from_millis(6);

// What one scoring call takes, typically, decides how much is asked.
/// Slower than this: fewer words, and no refinement.
const FEW_ABOVE: Duration = Duration::from_millis(25);
/// Slower than this: only when no tap has come for `PAUSE`.
const PAUSES_ABOVE: Duration = Duration::from_millis(60);
/// Slower than this the scores would come after Space anyway.
const IDLE_ABOVE: Duration = Duration::from_millis(150);
const PAUSE: Duration = Duration::from_millis(100);
/// A device can be slow for a while only. Measure again after this long.
const TRY_AGAIN: Duration = Duration::from_secs(60);
/// The typical time is the median of so many calls.
const CALLS: usize = 15;
const FIRST_CALLS: usize = 3;

/// After this long without work, Android may have dropped the weights from memory.
const COLD_AFTER: Duration = Duration::from_secs(60);

/// A next word is shown if the model gives it this probability. On held-out text that is one word in nine,
/// and half of those are right.
const NEXT_WORD_LP: f32 = -1.0;

/// What the model is asked about a word.
#[derive(Debug, Clone, Copy)]
pub struct Ask {
    /// How many of the engine's candidates.
    pub words: usize,
    /// Also score them against the taps, not only against the text before the word. Without this, and
    /// without `proposals`, the network does not read the taps, and a tap that brings no new candidate
    /// costs nothing.
    pub taps: bool,
    /// How many words of its own the model should name. Costs one to three more passes per tap.
    pub proposals: usize,
}

impl Default for Ask {
    fn default() -> Self {
        Self { words: WORDS, taps: true, proposals: 0 }
    }
}

const FIRST_ROUND: ScoreOptions = ScoreOptions {
    fold_initial_case: true,
    require_end: false,
    prune_margin: 12.0,
    max_steps: 64,
    max_rounds: 1,
};
const ALL_ROUNDS: ScoreOptions = ScoreOptions { max_rounds: usize::MAX, ..FIRST_ROUND };

/// The engine's state as far as the model is concerned.
#[derive(Debug, Clone, Default)]
pub struct Job {
    epoch: u64,
    context: u64,
    /// `context_window` of the text before the word.
    pub window: String,
    pub mixes: Vec<CharMix>,
    pub capitals: Capitals,
    /// Best first.
    pub words: Vec<String>,
}

/// What the model says about one word. `None` if it was not asked in time or cannot produce the word. Always
/// finite.
#[derive(Debug, Clone, Copy, PartialEq, Default)]
pub struct ModelScore {
    /// `ln P(word | text before it)`.
    pub next: Option<WordScore>,
    /// `ln P(word | text before it, taps)`.
    pub taps: Option<WordScore>,
}

/// What was ready when Space came.
#[derive(Debug, Clone, Default)]
pub struct ModelScores {
    next: HashMap<String, WordScore>,
    taps: HashMap<String, WordScore>,
    /// Words the model came up with itself, given the taps, best first.
    pub proposals: Vec<(String, f32)>,
}

impl ModelScores {
    /// `word` is spelled as in `Job::words`.
    pub fn get(&self, word: &str) -> ModelScore {
        let of = |scores: &HashMap<String, WordScore>| scores.get(word).copied().filter(|s| s.logp.is_finite());
        ModelScore { next: of(&self.next), taps: of(&self.taps) }
    }
}

#[derive(Default)]
struct Results {
    epoch: u64,
    context: u64,
    /// `next` holds for all words after the same text with the same `capitals`, the rest only for `epoch`.
    scores: ModelScores,
    capitals: Capitals,
    /// Set while the first scores of `epoch` are being computed.
    since: Option<Instant>,
    /// All rounds for `epoch` are done.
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
    /// Typical duration of a scoring call in microseconds, 0 if unknown.
    call_us: AtomicU32,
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
            call_us: AtomicU32::new(0),
            thread: OnceLock::new(),
            incoming: Mutex::new(None),
            results: Mutex::new(Results::default()),
            ready: Condvar::new(),
            #[cfg(test)]
            trouble: Default::default(),
        }
    }

    /// Whether to drop the work for `epoch`. Asked before every layer.
    fn is_past(&self, epoch: u64) -> bool {
        #[cfg(test)]
        match self.trouble.load(Ordering::Relaxed) {
            us if us < 0 => panic!("a bug in the network"),
            us => std::thread::sleep(Duration::from_micros(us as u64)),
        }
        self.epoch.load(Ordering::Relaxed) != epoch || self.quit.load(Ordering::Relaxed)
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

    /// The scores for the word being committed, which has these `capitals`.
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
        if results.context != context {
            return None;
        }
        // The text changes with this commit, so they are of no more use here.
        let mut scores = std::mem::take(&mut results.scores);
        if results.epoch != epoch {
            scores.taps.clear();
            scores.proposals.clear();
            if results.capitals != capitals {
                scores.next.clear();
            }
        }
        Some(scores)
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
#[derive(Default)]
struct Pace {
    recent: VecDeque<Duration>,
    idle_since: Option<Instant>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Effort {
    Full,
    Few,
    InPauses,
    None,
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
        if after > self.typical().unwrap_or(FEW_ABOVE) {
            self.finished(after);
        }
    }

    fn effort(&mut self, now: Instant) -> Effort {
        match self.typical() {
            Some(t) if t > IDLE_ABOVE => {
                let since = *self.idle_since.get_or_insert(now);
                if now.duration_since(since) < TRY_AGAIN {
                    return Effort::None;
                }
                *self = Self::default();
                Effort::Full
            }
            Some(t) if t > PAUSES_ABOVE => Effort::InPauses,
            Some(t) if t > FEW_ABOVE => Effort::Few,
            _ => Effort::Full,
        }
    }
}

/// The side that runs the network, whichever thread it is on.
#[derive(Default)]
struct Runner {
    decoder: Option<Box<TapDecoder>>,
    ask: Ask,
    last: Option<Instant>,
}

impl Runner {
    /// Do `job` and publish the scores as they come. Returns how long the first ones took, if they needed the
    /// network. With `rounds` 1 it stops after them.
    fn work(&mut self, job: &Job, rounds: usize, shared: &Shared, stop: Stop) -> (Option<Duration>, Result<(), Halt>) {
        let Some(d) = self.decoder.as_mut() else { return (None, Ok(())) };
        let asked = !job.words.is_empty() && !job.mixes.is_empty();
        let start = Instant::now();
        let mut known = true;
        shared.update(|r| {
            if r.context != job.context {
                *r = Results { context: job.context, ..Results::default() };
            }
            r.epoch = job.epoch;
            r.since = asked.then_some(start);
            r.finished = false;
            r.scores.taps.clear();
            r.scores.proposals.clear();
            if asked && r.capitals != job.capitals {
                r.scores.next.clear();
                r.capitals = job.capitals;
            }
            if !job.mixes.is_empty() || job.window.is_empty() {
                // Too late to suggest anything, or nothing to go by.
                r.next_word.get_or_insert(None);
            }
            known = job.words.iter().all(|w| r.scores.next.get(w).is_some_and(|s| s.exact));
        });
        if self.last.replace(start).is_some_and(|last| start - last > COLD_AFTER) {
            // Read the weights now rather than after the first tap.
            d.model_mut().truncate_slots(0);
        }
        d.record_window(job.window.clone());
        let reads_taps = self.ask.taps || self.ask.proposals > 0;
        d.record_taps(if reads_taps { &job.mixes } else { &[] });
        d.set_capitals(job.capitals);
        if !asked {
            return (None, Self::prepare_next_word(d, job, shared, stop));
        }

        let words: Vec<&str> = job.words.iter().map(String::as_str).collect();
        // All of them, even if only one is new: how far a word is followed depends on the best one. What was
        // computed before costs nothing.
        let next = if known { &[] } else { &words[..] };
        let against_taps = if self.ask.taps { &words[..] } else { &[] };
        let passes = d.model().pass_count();
        // With the taps a pass is long, so there is something to show after the first round.
        let at_once = rounds > 1 && against_taps.is_empty();
        let opts = if at_once { &ALL_ROUNDS } else { &FIRST_ROUND };
        let first = Self::score(d, job, next, against_taps, opts, shared, stop);
        let took = (d.model().pass_count() > passes).then(|| start.elapsed());
        if first.is_err() || rounds <= 1 {
            return (took, first);
        }
        let rest = if at_once { first } else { Self::score(d, job, next, against_taps, &ALL_ROUNDS, shared, stop) };
        let own = rest.and_then(|()| Self::propose(d, job, self.ask.proposals, shared, stop));
        (took, own)
    }

    fn score(
        d: &mut TapDecoder,
        job: &Job,
        next: &[&str],
        against_taps: &[&str],
        opts: &ScoreOptions,
        shared: &Shared,
        stop: Stop,
    ) -> Result<(), Halt> {
        d.prepare(next, against_taps, opts, stop)?;
        let next_scores = if next.is_empty() { Vec::new() } else { d.score_next(next, opts, stop)? };
        let tap_scores =
            if against_taps.is_empty() { Vec::new() } else { d.score_detailed(against_taps, opts, stop)? };
        shared.update(|r| {
            // Unless the model was unloaded or Space took the results.
            if r.epoch == job.epoch {
                r.since = None;
                r.finished = opts.max_rounds > 1;
                let with = |words: &[&str], scores: Vec<WordScore>| {
                    words.iter().map(|w| w.to_string()).zip(scores).collect::<Vec<_>>()
                };
                r.scores.next.extend(with(next, next_scores));
                r.scores.taps.extend(with(against_taps, tap_scores));
            }
        });
        Ok(())
    }

    fn propose(d: &mut TapDecoder, job: &Job, most: usize, shared: &Shared, stop: Stop) -> Result<(), Halt> {
        if most == 0 {
            return Ok(());
        }
        let own = d.propose(most, stop)?;
        shared.update(|r| {
            if r.epoch == job.epoch {
                r.scores.proposals = own.into_iter().map(|p| (p.word, p.logp)).collect();
            }
        });
        Ok(())
    }

    /// Between two words: everything that can be known before the first tap.
    fn prepare_next_word(d: &mut TapDecoder, job: &Job, shared: &Shared, stop: Stop) -> Result<(), Halt> {
        if !job.mixes.is_empty() {
            return Ok(());
        }
        let known = lock(&shared.results).next_word.is_some();
        if known || !shared.next_word_wanted.load(Ordering::Acquire) {
            return d.score_next(&[], &FIRST_ROUND, stop).map(drop);
        }
        let best = d.predict_next(1, stop)?.pop();
        let word = best.filter(|b| b.logp >= NEXT_WORD_LP && is_plain_word(&b.word)).map(|b| b.word);
        shared.update(|r| {
            if r.context == job.context {
                r.next_word = Some(word);
            }
        });
        Ok(())
    }
}

fn is_plain_word(word: &str) -> bool {
    word.len() >= 2
        && word.starts_with(|c: char| c.is_ascii_alphabetic())
        && word.chars().all(|c| c.is_ascii_alphabetic() || c == '\'')
}

/// Looks at the engine: `None` if it is gone.
pub type Source = Box<dyn Fn(usize) -> Option<Job> + Send>;

/// The thread. Started with the first model, it lives until `quit`.
fn run(shared: &Shared, source: &Source) {
    let boost = boost::Boost::new();
    let mut runner = Runner::default();
    let mut pace = Pace::default();
    let mut seen = 0;
    while !shared.quit.load(Ordering::Acquire) {
        let incoming = lock(&shared.incoming).take();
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
        let effort = pace.effort(Instant::now());
        if effort == Effort::None {
            let context = shared.context.load(Ordering::Acquire);
            shared.update(|r| *r = Results { context, next_word: Some(None), ..Results::default() });
            seen = epoch;
            continue;
        }
        if effort == Effort::InPauses && !stays_at(shared, epoch, PAUSE) {
            continue;
        }
        let (words, rounds) = if effort == Effort::Full { (runner.ask.words, 2) } else { (FEW_WORDS, 1) };
        let Some(job) = source(words) else {
            seen = epoch;
            continue;
        };
        seen = job.epoch;
        let stop = || shared.is_past(job.epoch);
        let start = Instant::now();
        match catch_unwind(AssertUnwindSafe(|| runner.work(&job, rounds, shared, &stop))) {
            Ok((took, Ok(()) | Err(Halt::Stopped))) => {
                if let Some(took) = took {
                    let done = lock(&shared.results).since.is_none();
                    if done { pace.finished(took) } else { pace.stopped(took) }
                    let typical = pace.typical().unwrap_or_default().as_micros();
                    shared.call_us.store(typical.min(u32::MAX as u128) as u32, Ordering::Relaxed);
                }
                boost.worked(start.elapsed());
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

/// Whether nothing changes for `time`. Being woken alone says little, it may be for an earlier change.
fn stays_at(shared: &Shared, epoch: u64, time: Duration) -> bool {
    let until = Instant::now() + time;
    while shared.epoch.load(Ordering::Acquire) == epoch {
        match until.checked_duration_since(Instant::now()).filter(|left| !left.is_zero()) {
            Some(left) => std::thread::park_timeout(left),
            None => return true,
        }
    }
    false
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
    /// 0: the scores never arrive. 1: only the first round. More: all.
    pub rounds: usize,
    /// With `When::EachTap`, the scores arrive so many changes late.
    pub late: usize,
    pub ask: Ask,
    /// Also in private fields, which is how `fluxkey-bench` switches learning off.
    pub in_private: bool,
}

impl Default for Inline {
    fn default() -> Self {
        Self { when: When::EachTap, rounds: 2, late: 0, ask: Ask::default(), in_private: false }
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

    pub(crate) fn run_in_place(&mut self, decoder: TapDecoder, opts: Inline) {
        let runner = Runner { decoder: Some(Box::new(decoder)), ask: opts.ask, last: None };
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

    /// Fill in what the engine cannot know.
    pub(crate) fn job(&self, mixes: Vec<CharMix>, capitals: Capitals, words: Vec<String>) -> Job {
        Job {
            epoch: self.shared.epoch.load(Ordering::Acquire),
            context: self.shared.context.load(Ordering::Acquire),
            window: self.window.clone(),
            mixes,
            capitals,
            words,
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
