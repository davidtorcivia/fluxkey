package dev.fluxkey.ime

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process

/** Where [VoiceInput] hears from, used once. All calls come from the thread that records. */
internal interface Microphone {
    /** Throws if the microphone is not to be had. */
    fun start()

    /** Waits for the next [count] samples and puts them into [into]. Returns how many there are, 0 or less if it was lost. */
    fun read(into: ShortArray, offset: Int, count: Int): Int

    /** Also after a [start] that failed. */
    fun stop()
}

/** The phone's own. Whoever makes one has made sure of the permission. The sound goes nowhere but to the reader. */
internal class DeviceMicrophone(context: Context) : Microphone {
    private val audio = context.getSystemService(AudioManager::class.java)
    private var record: AudioRecord? = null

    /** Music would be taken down as words. */
    private val quiet = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        .build()

    @SuppressLint("MissingPermission")
    override fun start() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        audio.requestAudioFocus(quiet)
        val format = AudioFormat.ENCODING_PCM_16BIT
        val smallest = AudioRecord.getMinBufferSize(VoiceInput.RATE, AudioFormat.CHANNEL_IN_MONO, format)
        val record = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            VoiceInput.RATE,
            AudioFormat.CHANNEL_IN_MONO,
            format,
            // Room for a second, in case the phone is busy.
            maxOf(smallest, 2 * VoiceInput.RATE),
        )
        this.record = record
        check(record.state == AudioRecord.STATE_INITIALIZED)
        record.startRecording()
        check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING)
    }

    override fun read(into: ShortArray, offset: Int, count: Int): Int = record?.read(into, offset, count) ?: 0

    override fun stop() {
        record?.release()
        audio.abandonAudioFocusRequest(quiet)
    }
}
