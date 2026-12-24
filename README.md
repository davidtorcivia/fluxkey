# FluxKey

Ultra-fast, lightweight, 100% offline, English-only Android keyboard inspired by Fleksy (`~9 MB` signed release APK).

## Highlights
- **120Hz Custom Canvas UI:** Dual GPU `RenderNode` static key cache, zero-alloc touch hot path with unbuffered touch dispatch, borderless color-pop animations, Material You Dynamic Monet + Auto System Dark/Light themes, differentiated `VibrationEffect.Composition` haptics, and system edge-back gesture exclusion.
- **Compact & Context-Aware Layouts:** Adjustable 4-row default and Ultra-Minimal 3-row mode, dedicated `123` / `=\<` symbol pages, every emoji of Unicode 18 that the phone can draw with keyword search and skin tones (hold an emoji), automatic `NumPad` / `PhonePad` for numeric and phone fields, URL (`/`, `.com`) and Email (`@`, `.com`) bottom rows, One-Handed Quick Dock, and ergonomic Foldable/Tablet Split mode (`>= 600 dp`).
- **Knows What a Field Is For:** Corrects message boxes even where the app asks for no suggestions, as Instagram does, and picks up on them in unknown apps. Usernames, codes, and program code stay as typed; passwords are never learned.
- **Voice Typing:** Hold the emoji key and speak, up to three minutes at a time. Punctuation comes by itself, and the sound never leaves the phone. Needs a one-time download of 34 MB.
- **Real Keys:** On a phone with a keyboard of its own, everything happens on the keys, and a thin bar at the lower edge is all that is left on the screen. See [Real keys](#real-keys).
- **Close-Up Settings:** Every settings screen is a close-up of your own keys. Seven themes plus Match system, and gestures that play on the keys.
- **Inline Autofill:** Logins, passkeys, and addresses from any password manager that supports Android's inline suggestions, above the keys (Android 11+).
- **Fleksy-Class Gestures & Hardened Incognito:**
  - **Swipe Left:** Delete previous word (hold to repeat; Swipe Up restores up to 10 deleted words).
  - **Swipe Right / Space:** Commit word + space; **Double Space / Double Swipe Right** inserts `. ` atomically.
  - **Automatic Spaces:** A space follows a mark like `.` or `:`. If what you type next makes it a smiley, an address or an abbreviation (`:)`, `example.com`, `p.m.`), the text stays as typed.
  - **Swipe Down:** Cycle autocorrect alternatives or trailing punctuation in-place.
  - **Swipe Up:** Revert autocorrect & learn word permanently, take back a change to the word before, restore deleted words, take back a dictation, or quick-flick digits on `Q..P`.
  - **Shift Inside a Word:** Capitalizes the next letter (`iPhone`, `McDonald`, `PDFs`). Such words are kept exactly as typed and learned with their capitals.
  - **Hold Space / 2-Finger Drag:** Smooth cursor scrubbing; **Hold `.` + Slide:** Floating punctuation fan.
  - **Emoji Panel:** Swipe sideways to the next group. The emoji search takes the swipes for delete, undo and space too, and its results can be dragged.
  - **Incognito Lockout:** Zero brain/spatial/emoji persistence and Spacebar padlock indicator in password and `IME_FLAG_NO_PERSONALIZED_LEARNING` fields.
- **Rust Typing Brain (`fluxkey-core`):**
  - Posture-aware per-key 2D Gaussian touch model with decoupled left/right thumb drift Kalmans and adaptive dwell tap-roll blending.
  - Position- & velocity-aware spatial + cognitive/phonetic A* trie decoder (fat-finger misses, insertions, deletions, transpositions, contractions, missed-space splitting, and accidental-space merging).
  - 3-word sliding Viterbi lattice for retroactive 1-word lookahead fixes (`want too go` -> `want to go`). The strip shows such a change, and Swipe Up takes it back.
  - Zero-parse `mmap` binary assets: `FLX2` lexicon (`2.78 MB`, 89.6k words, names with their capitals) + `FLN3` bigram/trigram model (`1.04 MB`).
  - Optional **language model** (FUTO's English tap model as fine-tuned by `trevon`, GGUF, 38 MB, non-commercial), downloaded in the settings and run on the phone in pure Rust with kernels for ARM `sdot` and `i8mm`.
    - It helps to choose between the likely words where the keyboard hesitates, which is about one word in ten with careful taps. It can correct the previous word once the next one is there, and it suggests the next word.
    - It works on a background thread while you type. At Space the keyboard uses what is ready and otherwise decides without it; it waits a few milliseconds at most.
    - On 25,106 words of text that nothing was tuned on, typed with simulated careful taps and before anything is learned, 99.35% came out right instead of 98.93%, and 0.18% instead of 0.32% were right as typed and then changed. One check takes about 6 ms on a fast phone from 2023.
  - Portable local backup of learned words, shortcuts, touch calibration and settings, by hand or as a file that is kept up to date once a day, a page to review and remove learned words, and Guided Calibration that can show where each key is hit.

## Real keys
Made for phones like the Titan 2 Elite, whose keys can feel a thumb that swipes over them. Without that, and on keyboards with a cable or Bluetooth, everything works with the keys alone. There, the right Alt is Sym unless it types signs.

| Keys | |
|---|---|
| Shift or Alt | for the next key; twice, until the word ends |
| Hold a letter | capital, or the printed sign, or nothing |
| Swipe left / right / up / down | delete word, space, take back, next choice |
| Alt + Backspace | delete word |
| Shift + Enter | new line |
| Sym | opens the line: find signs, emoji and shortcuts by name. Space takes one, Sym keeps the letters, Back closes it. While it is empty, a thumb on the keys moves the cursor |
| Sym + C, X, V, A | copy, cut, paste, select all |
| Sym + Z, N, Backspace | swipe up, down, left |
| Sym + Enter | send |
| Sym + Space, held | speak |
| Sym + another letter | Ctrl and that letter |

The bar shows what was corrected, what else it could be, and the word that probably comes next. Another keyboard has the bar from its first letter on; a tap on the empty bar brings the keyboard on the screen back. On a phone with its own keys, hold the bar for that. The next letter from a key ends it.

## Build & Install
Requires JDK 21, Android SDK/NDK, Rust (`cargo-ndk` + `aarch64-linux-android` & `x86_64-linux-android` targets), and Gradle.

```bash
chmod +x build.sh
./build.sh            # builds debug + release APKs
./build.sh install    # builds and installs release APK via adb
```

For custom release signing, create `android/keystore.properties` (gitignored) or export `FLUXKEY_STORE_FILE`, `FLUXKEY_STORE_PASS`, `FLUXKEY_KEY_ALIAS`, and `FLUXKEY_KEY_PASS`:

```properties
storeFile=../fluxkey-release.jks
storePassword=your-store-password
keyAlias=fluxkey
keyPassword=your-key-password
```

If no release keystore is configured, release builds fall back to the local debug signing key.

Each build puts what a crash report is read with into `symbols/<version>/` (gitignored). Keep it with the release:

```bash
# Names the function and line of an exception
$ANDROID_HOME/cmdline-tools/latest/bin/retrace symbols/1.13.0/mapping.txt fluxkey-crash.txt
# The same for the "pc" of a native frame that has the BuildId of our library
$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/*/bin/llvm-symbolizer -e symbols/1.13.0/arm64-v8a/libfluxkey.so 0x4fe2a
```

## Tests & Benchmarks
```bash
# Unit tests + synthetic blind-typing benchmark
cd core && cargo test && cargo run --release -p fluxkey-bench -- bench ../android/app/src/main/assets/lexicon.flx ../android/app/src/main/assets/ngram.fln

# Rebuild FLX2/FLN3 assets from pinned public word lists; --check only compares
./training/setup_models.sh

# Accuracy on your own text (one sentence per line, words only) with careful (0.6) and sloppy (1.0) taps
cd core && cargo run --release -p fluxkey-bench -- eval ~/my_texts.txt

# Rebuild the emoji list from pinned Unicode and CLDR data
python3 training/make_emoji.py

# Seed personal vocabulary offline from your own text export
python3 training/seed_personal_corpus.py --personal ~/my_texts.txt --base-freq training/data/words.txt --base-bigrams training/data/bigrams.txt --out-dir training/data/personalized
```

## Voice typing
The recognizer is [TinyASR](https://github.com/dkaraush/tinyasr) in Rust, on a thread and in a crate of its own (`core/fluxkey-voice`), with a model of 38 MB and [Silero VAD](https://github.com/snakers4/silero-vad). Both come from Hugging Face at a pinned revision and are checked against a pinned SHA-256; nothing is downloaded before you ask for it. The sound is only ever in memory.

On 151 recordings of people dictating mails, notes and chats, 6.1% of the words came out wrong, and 12.0% on 50 of them with noise added. 91 recordings without speech (silence, noise, coughs) gave no words. Of 60 meeting snippets of one to three seconds, 4 stayed empty. Listening took 0.22 seconds of one x86 core per second of sound, 0.08 without speech. Speed and battery use on real phones have not been measured yet.

`libfluxkey.so` grows from 1.16 to 1.81 MB for arm64-v8a and from 1.35 to 2.37 MB for x86_64. While it listens the recognizer uses about 85 MB of memory (measured on x86), which it gives back a minute after the last dictation.

The tests that need the model are skipped without it:

```bash
# A directory with en-ru-uk.tzf, silero_vad.onnx and clips: x.wav (16 kHz mono, 16 bit) with its text in x.txt
export FLUXKEY_VOICE_MODEL=~/voice
cd core && cargo test --release -p fluxkey-voice -- --include-ignored
```

TinyASR and its models are under the GPL, version 3 or later, and were trained primarily on [YODAS v3](https://huggingface.co/datasets/espnet/yodas3) (ESPnet, CC BY 3.0). Silero VAD is under the MIT license. The full texts are in [`voice.txt`](android/app/src/main/assets/voice.txt) and [`gpl-3.0.txt`](android/app/src/main/assets/gpl-3.0.txt), which are also in the APK.

## Word lists
The dictionary is merged from [FrequencyWords](https://github.com/hermitdave/FrequencyWords) (subtitles) and Robyn Speer's [wordfreq](https://github.com/rspeer/wordfreq) and may be shared under CC BY-SA 4.0. All sources and licences are in [`word-lists.txt`](android/app/src/main/assets/word-lists.txt), which is also in the APK. To give a word a capital or to keep it out, edit [`training/words`](training/words) and run `training/setup_models.sh`.

## Calligraphy
The strokes of the hand that writes dictated words are derived from [Pinyon Script](https://github.com/SorkinType/Pinyon) and Petit Formal Script (Pablo Impallari, Brenda Gallo, Rodrigo Fuenzalida) by [`training/make_calligraphy.py`](training/make_calligraphy.py) and are under the SIL Open Font License, version 1.1. The full text is in [`OFL.txt`](android/app/src/main/assets/calligraphy/OFL.txt), which is also in the APK.

## License
FluxKey is free software under the [GNU General Public License, version 3](LICENSE). The word lists and the calligraphy above and the optional downloads have licences of their own.
