package dev.fluxkey.ime

import android.content.Context

/**
 * Turns speech into text: all that [VoiceInput] asks of a speech model, whichever it is.
 *
 * Every call comes from the same thread, which belongs to this engine alone, so none has to be quick. After [open] there
 * are any number of dictations, one after the other. Each is a row of [push] and then one [finish] or [cancel]; the next
 * [push] begins a new one. [close] comes last, also if [open] failed.
 *
 * Anything may be thrown. That ends the dictation with the text there is, and the engine is closed and not used again. So
 * is one that takes longer than [VoiceInput.PATIENCE_MS] for a call, as soon as that returns.
 */
internal interface SpeechEngine : AutoCloseable {
    /** Loads the model. What is said meanwhile is kept and comes right after. */
    fun open()

    /**
     * The next piece of sound, 16 kHz mono: [VoiceInput.CHUNK] samples, the last piece of a dictation may have fewer. The
     * array is not used again. Returns the text of the whole dictation as far as it is known, which may still change, or
     * an empty one.
     */
    fun push(samples: ShortArray): String

    /** There is no more sound. Returns the whole text, with punctuation and capitals. Empty if nothing was said. */
    fun finish(): String

    /** Forgets the dictation. Also called where there is none. */
    fun cancel()

    override fun close()

    companion object {
        /**
         * How to make an engine, or null as long as there is none on this phone. Then the keyboard only shows the way to
         * [VoicePage], and the microphone is never asked for. Asked on the main thread each time a field is entered, so
         * it must be quick and load nothing. What it returns is called on the engine's thread.
         */
        var provider: (Context) -> (() -> SpeechEngine)? = VoiceModel::engine
    }
}
