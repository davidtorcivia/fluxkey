package dev.fluxkey.ime

import android.content.Context
import android.os.Process
import java.io.File

/** The speech model in [dir], run by `voice.rs` in `libfluxkey`. A model that cannot be opened is deleted, but for the empty [dir]. */
internal class VoiceEngine(private val app: Context, private val dir: File = VoiceModel.home(app)) : SpeechEngine {
    private var handle = 0L

    override fun open() {
        // Also for the threads it starts. Whatever draws the keyboard comes first.
        Process.setThreadPriority(PRIORITY)
        CrashGuard.onSpeechBusy(app)
        synchronized(VoiceModel) {
            handle = nativeOpen(VoiceModel.file(dir, VoiceModel.ASR).path, VoiceModel.file(dir, VoiceModel.VAD).path)
            if (handle == 0L) dir.listFiles()?.forEach { it.delete() }
        }
        CrashGuard.onSpeechIdle(app)
        check(handle != 0L)
    }

    override fun push(samples: ShortArray): String {
        CrashGuard.onSpeechBusy(app)
        return checkNotNull(nativePush(handle, samples))
    }

    override fun finish(): String {
        CrashGuard.onSpeechBusy(app)
        val text = nativeFinish(handle)
        CrashGuard.onSpeechIdle(app)
        return checkNotNull(text)
    }

    override fun cancel() {
        nativeCancel(handle)
        CrashGuard.onSpeechIdle(app)
    }

    override fun close() {
        nativeClose(handle)
        handle = 0L
        CrashGuard.onSpeechIdle(app)
    }

    private companion object {
        init {
            System.loadLibrary("fluxkey")
        }

        /** Below everything else in the app, but not among what the system keeps on the slow cores. */
        const val PRIORITY = 5

        // Null, or 0 from the first, is a failure after which the handle is of no more use than to be closed.
        @JvmStatic external fun nativeOpen(asr: String, vad: String): Long
        @JvmStatic external fun nativePush(handle: Long, samples: ShortArray): String?
        @JvmStatic external fun nativeFinish(handle: Long): String?
        @JvmStatic external fun nativeCancel(handle: Long)
        @JvmStatic external fun nativeClose(handle: Long)
    }
}
