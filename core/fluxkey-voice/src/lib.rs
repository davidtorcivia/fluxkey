//! Speech to text on this device: a thin layer over `tinyasr`, for English and one speaker at a time. It knows nothing
//! of the typing engine and shares no lock with it.
//!
//! Whoever calls it catches panics. After one, the [`Voice`] must not be used again.

use tinyasr::{Event, Files, Models, Options, Session, Word};

/// The model file knows two more languages, and each one allowed costs a pass of its own.
const LANGS: [&str; 1] = ["en"];

/// More are only faster by wall clock, and the waiting between their steps is work too.
const THREADS: usize = 1;

const BEAM: usize = 4;

/// Half a second of silence, before and after what was said. The model overhears fewer short answers with it.
static HUSH: [f32; 8000] = [0.0; 8000];

/// For how much sound a session may commit nothing. It decodes all of that again and again, and while others talk too it
/// can go on so for minutes, until one call takes longer than anyone waits and a GB of memory. A session cuts a long
/// sentence itself after 20 seconds, so one speaker rarely gets here.
const LONGEST_OPEN: usize = 25 * 16_000;

/// The loaded models and at most one dictation.
pub struct Voice {
    dictation: Option<Dictation>,
    /// From `Box::into_raw`: the dictation borrows it, so it must stay where it is.
    models: *mut Models,
}

struct Dictation {
    session: Session<'static>,
    /// What will not change any more.
    done: String,
    /// The rest, which may.
    open: String,
    /// How many samples came since the last commit.
    open_for: usize,
}

impl Voice {
    /// `asr` and `vad` are the contents of the two model files. They are not needed any more afterwards.
    pub fn open(asr: &[u8], vad: &[u8]) -> Result<Voice, &'static str> {
        let mut models = Models::load(Files { asr, vad })?;
        if !models.langs().contains(&LANGS[0]) {
            return Err("the model knows no English");
        }
        models.set_threads(THREADS);
        Ok(Voice { dictation: None, models: Box::into_raw(Box::new(models)) })
    }

    /// Takes the next sound, 16 kHz mono, and begins a dictation if there is none. Returns all of its text so far.
    pub fn push(&mut self, sound: &[i16]) -> String {
        let sound: Vec<f32> = sound.iter().map(|&s| s as f32 / 32768.0).collect();
        // SAFETY: only `drop` frees the models, after the dictation.
        let models: &'static Models = unsafe { &*self.models };
        let dictation = self.dictation.get_or_insert_with(|| Dictation::new(models));
        if dictation.open_for >= LONGEST_OPEN {
            dictation.renew(models);
        }
        dictation.listen(&sound);
        dictation.text()
    }

    /// Ends the dictation and returns its final text.
    pub fn finish(&mut self) -> String {
        let Some(mut dictation) = self.dictation.take() else { return String::new() };
        dictation.listen(&HUSH);
        let events = dictation.session.finish();
        dictation.read(events);
        dictation.text()
    }

    /// Forgets the dictation, if there is one.
    pub fn cancel(&mut self) {
        self.dictation = None;
    }
}

impl Drop for Voice {
    fn drop(&mut self) {
        self.dictation = None;
        // SAFETY: made by `Box::into_raw`, and nothing borrows it any more.
        drop(unsafe { Box::from_raw(self.models) });
    }
}

impl Dictation {
    fn new(models: &'static Models) -> Dictation {
        // `low_cpu` rewrites the open sentence half as often, which halves the work and changes the final text little.
        let options = Options { beam: BEAM, low_cpu: true, ..Options::default() };
        let session = Session::new(models, &LANGS, options);
        let mut dictation = Dictation { session, done: String::new(), open: String::new(), open_for: 0 };
        dictation.listen(&HUSH);
        dictation
    }

    /// Goes on in a new session, with everything up to here committed.
    fn renew(&mut self, models: &'static Models) {
        let events = self.session.finish();
        self.read(events);
        let mut done = std::mem::take(&mut self.done);
        // Dots for a speaker who was cut off, but nobody was.
        done.truncate(done.trim_end_matches("...").len());
        *self = Dictation { done, ..Dictation::new(models) };
    }

    fn listen(&mut self, sound: &[f32]) {
        self.open_for += sound.len();
        let events = self.session.push(sound);
        self.read(events);
    }

    fn read(&mut self, events: Vec<Event>) {
        for event in events {
            match event {
                Event::Commit(words) => {
                    append(&mut self.done, &words);
                    self.open.clear();
                    self.open_for = 0;
                }
                Event::Partial { open, tail } => {
                    self.open.clear();
                    append(&mut self.open, &open);
                    append(&mut self.open, &tail);
                }
                // Not with one language and without the model for paragraphs.
                Event::Replace(_) | Event::Language(_) | Event::Eou { .. } => {}
            }
        }
    }

    fn text(&self) -> String {
        let gap = if self.done.is_empty() || self.open.is_empty() { "" } else { " " };
        [&self.done, gap, &self.open].concat()
    }
}

fn append(text: &mut String, words: &[Word]) {
    for word in words {
        if !text.is_empty() {
            text.push(' ');
        }
        // The model learned other languages too, and with them their quotation marks.
        text.push_str(&word.text.replace(['«', '»'], "\""));
    }
}
