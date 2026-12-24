package dev.fluxkey.ime

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

data class CandidateInfo(
    val word: String,
    val score: Float,
    val spatial: Float,
    val lm: Float,
    val personal: Float,
)

data class CommitResult(
    val committed: String,
    val raw: String,
    val autocorrected: Boolean,
    val merged: Boolean,
    val mergedOld: String,
    val snippet: Boolean,
    val emojiHint: String?,
    val retroOld: String?,
    val retroNew: String?,
    val candidates: List<CandidateInfo>,
    /**
     * The space of a real keyboard was typed one letter too early or too late. Then [retroOld], [retroNew] and [committed]
     * belong together: if the word before cannot be changed, [raw] is what has to be written.
     */
    val movedSpace: Boolean = false,
)

data class GaussianOverlayPoint(
    val ch: Char,
    val meanX: Float,
    val meanY: Float,
    val stdX: Float,
    val stdY: Float,
    val samples: Int,
)

data class EngineStats(
    val lexiconWords: Int,
    val learnedWords: Int,
    val antiCorrections: Int,
    val neuralLoaded: Boolean,
    val posture: Int,
    /** How long one look of the model at the likely words usually takes on this phone, 0 if unknown. */
    val modelCallMs: Float,
    /** How often something in the engine failed and was caught in this process, and where in its source the last time. */
    val panics: Int = 0,
    val panicAt: String = "",
)

data class LearnedEntry(val word: String, val count: Int, val pinned: Boolean)
data class AntiCorrectionEntry(val raw: String, val rejected: String, val penalty: Float)
data class LastSlotInfo(
    val word: String,
    val raw: String,
    val autocorrected: Boolean,
    /** What the word before was and is, if the commit of this one changed it. */
    val retroOld: String?,
    val retroNew: String?,
    val alts: List<String>,
)

data class BrainInspectorData(
    val totalWords: Long,
    val autocorrects: Long,
    val reverts: Long,
    val acceptPct: Float,
    val avgWpm: Float,
    val calibratedKeys: Int,
    val posture: Int,
    val neuralLoaded: Boolean,
    val learned: List<LearnedEntry>,
    val anti: List<AntiCorrectionEntry>,
)

/** How shift stood when a letter was typed. The native side relies on the order. */
enum class LetterCase {
    LOWER,

    /** Capitalized by the keyboard at a sentence start or because of the field, not by the user. */
    AUTO,
    SHIFT,
}

/**
 * Thread-safe Kotlin wrapper around `libfluxkey.so`.
 * Uses ReentrantReadWriteLock so `close()` can never free native memory during an active call.
 */
class NativeEngine : BrainCodec, AutoCloseable {
    companion object {
        init {
            System.loadLibrary("fluxkey")
        }

        @JvmStatic private external fun nativeCreate(): Long
        @JvmStatic private external fun nativeDestroy(handle: Long)
        @JvmStatic private external fun nativeLoadLexicon(handle: Long, data: ByteArray): Int
        @JvmStatic private external fun nativeLoadLexiconFd(handle: Long, fd: Int, offset: Long, length: Long): Int
        @JvmStatic private external fun nativeLoadNgram(handle: Long, data: ByteArray): Boolean
        @JvmStatic private external fun nativeLoadNgramFd(handle: Long, fd: Int, offset: Long, length: Long): Boolean
        @JvmStatic private external fun nativeSetIncognito(handle: Long, incognito: Boolean)
        @JvmStatic private external fun nativeLoadGgufFile(handle: Long, path: String, mayPack: Boolean): Int
        @JvmStatic private external fun nativeUnloadGguf(handle: Long)
        @JvmStatic private external fun nativeLoadBrain(handle: Long, data: ByteArray): Boolean
        @JvmStatic private external fun nativeSaveBrain(handle: Long): ByteArray
        @JvmStatic private external fun nativeSetLayout(handle: Long, chars: String, rects: FloatArray)
        @JvmStatic private external fun nativeSetLandscape(handle: Long, landscape: Boolean)
        @JvmStatic private external fun nativeSetOneHandedMode(handle: Long, mode: Int)
        @JvmStatic private external fun nativeSetAppPackage(handle: Long, pkg: String)
        @JvmStatic private external fun nativeSetContextText(handle: Long, text: String)
        @JvmStatic private external fun nativeOnCharDeleted(handle: Long, text: String)
        @JvmStatic private external fun nativeNoteTextBefore(handle: Long, text: String, typed: Boolean)
        @JvmStatic private external fun nativePushTap(
            handle: Long,
            x: Float,
            y: Float,
            timestampMs: Long,
            touchMajor: Float,
            touchMinor: Float,
            orientation: Float,
            letterCase: Int,
        ): String
        @JvmStatic private external fun nativePushPress(
            handle: Long,
            key: Char,
            downMs: Long,
            letterCase: Int,
            shiftHeld: Boolean,
        ): String
        @JvmStatic private external fun nativePopTap(handle: Long): String
        @JvmStatic private external fun nativePushApostrophe(handle: Long): String
        @JvmStatic private external fun nativePeekLastSlotJson(handle: Long): String
        @JvmStatic private external fun nativeClearWord(handle: Long)
        @JvmStatic private external fun nativeResetSentence(handle: Long)
        @JvmStatic private external fun nativeCommitWord(
            handle: Long,
            nowMs: Long,
            isEnter: Boolean,
        ): String
        @JvmStatic private external fun nativeCycleNext(handle: Long): String
        @JvmStatic private external fun nativeRevertAndLearn(handle: Long): String
        @JvmStatic private external fun nativeTakeBackPrevious(handle: Long): String
        @JvmStatic private external fun nativeLearnWord(handle: Long, word: String)
        @JvmStatic private external fun nativeLearnLate(handle: Long, word: String, rejected: String, isByHand: Boolean)
        @JvmStatic private external fun nativeRejectLate(handle: Long, typed: String, rejected: String)
        @JvmStatic private external fun nativeNewestLesson(handle: Long): Long
        @JvmStatic private external fun nativeTakeBackLearning(handle: Long, id: Long)
        @JvmStatic private external fun nativeForgetWord(handle: Long, word: String): Boolean
        @JvmStatic private external fun nativeIsUsuallyLowerCase(handle: Long, word: String): Boolean
        @JvmStatic private external fun nativeRemoveAntiCorrection(handle: Long, raw: String, rejected: String): Boolean
        @JvmStatic private external fun nativeSetSnippet(handle: Long, trigger: String, expansion: String)
        @JvmStatic private external fun nativeClearSnippets(handle: Long)
        @JvmStatic private external fun nativeSnippetsJson(handle: Long): String
        @JvmStatic private external fun nativeExpandSnippet(handle: Long, trigger: String): String
        @JvmStatic private external fun nativeRevertRetroactive(handle: Long, restoredPrev: String, byUser: Boolean)
        @JvmStatic private external fun nativeSeedPrefix(
            handle: Long,
            prefix: String,
            precedingContext: String,
            nowMs: Long,
        )
        @JvmStatic private external fun nativeDiscardPendingObs(handle: Long)
        @JvmStatic private external fun nativeFlushPendingObs(handle: Long)
        @JvmStatic private external fun nativeNextWord(handle: Long, timeoutMs: Int): String
        @JvmStatic private external fun nativeSetNextWordWanted(handle: Long, wanted: Boolean)
        @JvmStatic private external fun nativeCalibrateWord(
            handle: Long,
            expectedWord: String,
            coords: FloatArray,
            timestamps: LongArray,
        ): Int
        @JvmStatic private external fun nativeOnWordDeleted(handle: Long, deletedWord: String)
        @JvmStatic private external fun nativeOnWordRestored(handle: Long, word: String)
        @JvmStatic private external fun nativeDebugGaussians(handle: Long): String
        @JvmStatic private external fun nativeStatsJson(handle: Long): String
        @JvmStatic private external fun nativeBrainInspectorJson(handle: Long): String
    }

    private val lock = ReentrantReadWriteLock()
    private var handle: Long = nativeCreate()

    private inline fun <T> withHandle(default: T, block: (Long) -> T): T = lock.read {
        val h = handle
        if (h == 0L) default else block(h)
    }

    fun loadLexicon(data: ByteArray): Int = withHandle(-1) { nativeLoadLexicon(it, data) }
    fun loadLexiconFd(fd: Int, offset: Long, length: Long): Int =
        withHandle(-1) { nativeLoadLexiconFd(it, fd, offset, length) }
    fun loadNgram(data: ByteArray): Boolean = withHandle(false) { nativeLoadNgram(it, data) }
    fun loadNgramFd(fd: Int, offset: Long, length: Long): Boolean =
        withHandle(false) { nativeLoadNgramFd(it, fd, offset, length) }

    /**
     * Positive if the model is ready for use. Can take a second or more. If it [mayPack], a file that is not packed yet is
     * written anew, which needs room for a second one.
     */
    fun loadGgufFile(path: String, mayPack: Boolean): Int = withHandle(-1) { nativeLoadGgufFile(it, path, mayPack) }
    fun unloadGguf() = withHandle(Unit) { nativeUnloadGguf(it) }

    override val isOpen: Boolean get() = lock.read { handle != 0L }
    override fun loadBrain(data: ByteArray): Boolean = withHandle(false) { nativeLoadBrain(it, data) }
    override fun saveBrain(): ByteArray = withHandle(ByteArray(0)) { nativeSaveBrain(it) }

    fun setLayout(chars: String, rects: FloatArray) = withHandle(Unit) { nativeSetLayout(it, chars, rects) }
    fun setLandscape(landscape: Boolean) = withHandle(Unit) { nativeSetLandscape(it, landscape) }
    fun setOneHandedMode(mode: Int) = withHandle(Unit) { nativeSetOneHandedMode(it, mode) }
    fun setIncognito(incognito: Boolean) = withHandle(Unit) { nativeSetIncognito(it, incognito) }
    fun setAppPackage(pkg: String) = withHandle(Unit) { nativeSetAppPackage(it, pkg) }
    fun setContextText(text: String) = withHandle(Unit) { nativeSetContextText(it, text) }

    /** A character before the cursor was deleted and [text] is left there. Also sets the context. */
    fun onCharDeleted(text: String) = withHandle(Unit) { nativeOnCharDeleted(it, text) }

    /**
     * [text], which is not a word the engine committed, now stands right before the cursor. If it was not [typed], the
     * language model does not get to see it.
     */
    fun noteTextBefore(text: String, typed: Boolean) = withHandle(Unit) { nativeNoteTextBefore(it, text, typed) }

    /** Returns the word so far, in the case it was typed in, and the correction it would get. */
    fun pushTap(
        x: Float,
        y: Float,
        timestampMs: Long,
        touchMajor: Float,
        touchMinor: Float,
        orientation: Float,
        letterCase: LetterCase,
    ): Pair<String, String> = withHandle("" to "") {
        val raw = nativePushTap(it, x, y, timestampMs, touchMajor, touchMinor, orientation, letterCase.ordinal)
        val tab = raw.indexOf('\t')
        if (tab >= 0) raw.substring(0, tab) to raw.substring(tab + 1) else raw to raw
    }

    /**
     * [pushTap] for a real key, which was pressed at [downMs] of the event itself. The word so far is always the keys, and
     * nothing is learned about touch. [shiftHeld] means that Shift was down at that moment, not only tapped before.
     */
    fun pushPress(key: Char, downMs: Long, letterCase: LetterCase, shiftHeld: Boolean): Pair<String, String> =
        withHandle("" to "") {
            val raw = nativePushPress(it, key, downMs, letterCase.ordinal, shiftHeld)
            val tab = raw.indexOf('\t')
            if (tab >= 0) raw.substring(0, tab) to raw.substring(tab + 1) else raw to raw
        }

    fun popTap(): Pair<String, String> = withHandle("" to "") {
        val raw = nativePopTap(it)
        val tab = raw.indexOf('\t')
        if (tab >= 0) raw.substring(0, tab) to raw.substring(tab + 1) else raw to raw
    }

    fun pushApostrophe(): Pair<String, String> = withHandle("" to "") {
        val raw = nativePushApostrophe(it)
        val tab = raw.indexOf('\t')
        if (tab >= 0) raw.substring(0, tab) to raw.substring(tab + 1) else raw to raw
    }

    fun peekLastSlot(): LastSlotInfo? {
        val wire = withHandle("") { nativePeekLastSlotJson(it) }
        if (wire.isEmpty()) return null
        val fields = wire.split('\u001F')
        if (fields.size < 5 || fields[0].isEmpty()) return null
        return LastSlotInfo(
            word = fields[0],
            raw = fields[1].ifEmpty { fields[0] },
            autocorrected = fields[2] == "1",
            retroOld = fields[3].ifEmpty { null },
            retroNew = fields[4].ifEmpty { null },
            alts = fields.drop(5).filter { it.isNotEmpty() },
        )
    }

    fun clearWord() = withHandle(Unit) { nativeClearWord(it) }
    fun resetSentence() = withHandle(Unit) { nativeResetSentence(it) }

    /**
     * [nowMs] is when Space or whatever ended the word was pressed, on the clock of the letters. Enter may send the text, so
     * with [isEnter] a word that exists as typed stays, and so does the word before.
     */
    fun commitWord(nowMs: Long, isEnter: Boolean = false): CommitResult {
        val empty = CommitResult("", "", false, false, "", false, null, null, null, emptyList())
        val wire = withHandle("") { nativeCommitWord(it, nowMs, isEnter) }
        if (wire.isEmpty()) return empty
        return runCatching {
            val recEnd = wire.indexOf('\u001E').let { if (it < 0) wire.length else it }
            var cur = 0
            fun nextHeaderField(): String {
                if (cur > recEnd) return ""
                val sep = wire.indexOf('\u001F', cur)
                return if (sep < 0 || sep > recEnd) {
                    val v = wire.substring(cur, recEnd)
                    cur = recEnd + 1
                    v
                } else {
                    val v = wire.substring(cur, sep)
                    cur = sep + 1
                    v
                }
            }
            val committed = nextHeaderField()
            val raw = nextHeaderField()
            val flags = nextHeaderField().firstOrNull()?.let { it - '0' } ?: 0
            val mergedOld = nextHeaderField()
            val emojiHint = nextHeaderField().ifEmpty { null }
            val retroOld = nextHeaderField().ifEmpty { null }
            val retroNew = nextHeaderField().ifEmpty { null }

            val cands = ArrayList<CandidateInfo>(6)
            var rPos = recEnd + 1
            while (rPos < wire.length) {
                val rEnd = wire.indexOf('\u001E', rPos).let { if (it < 0) wire.length else it }
                var fPos = rPos
                fun nextCandField(): String {
                    if (fPos > rEnd) return ""
                    val sep = wire.indexOf('\u001F', fPos)
                    return if (sep < 0 || sep > rEnd) {
                        val v = wire.substring(fPos, rEnd)
                        fPos = rEnd + 1
                        v
                    } else {
                        val v = wire.substring(fPos, sep)
                        fPos = sep + 1
                        v
                    }
                }
                val cw = nextCandField()
                if (cw.isNotEmpty()) {
                    cands.add(
                        CandidateInfo(
                            word = cw,
                            score = nextCandField().toFloatOrNull() ?: 0f,
                            spatial = nextCandField().toFloatOrNull() ?: 0f,
                            lm = nextCandField().toFloatOrNull() ?: 0f,
                            personal = nextCandField().toFloatOrNull() ?: 0f,
                        )
                    )
                }
                rPos = rEnd + 1
            }

            CommitResult(
                committed = committed,
                raw = raw,
                autocorrected = (flags and 1) != 0,
                merged = (flags and 2) != 0,
                mergedOld = mergedOld,
                snippet = (flags and 4) != 0,
                emojiHint = emojiHint,
                retroOld = retroOld,
                retroNew = retroNew,
                candidates = cands,
                movedSpace = (flags and 8) != 0,
            )
        }.getOrDefault(empty)
    }

    fun cycleNext(): Pair<String, String>? = withHandle(null) {
        val res = nativeCycleNext(it)
        val tab = res.indexOf('\t')
        if (tab >= 0) res.substring(0, tab) to res.substring(tab + 1) else null
    }

    fun revertAndLearn(): Pair<String, String>? = withHandle(null) {
        val res = nativeRevertAndLearn(it)
        val tab = res.indexOf('\t')
        if (tab >= 0) res.substring(0, tab) to res.substring(tab + 1) else null
    }

    /**
     * Takes back the newest change of a finished word: of the last one, or of the one before it. The word being typed stays.
     * Returns what stands in the text now and what has to stand there, both up to the end of the last finished word, or null
     * if there is nothing to take back: `quick brown` and `quikc brown`. A word that is the same in both is only there to
     * find the place. A moved space is one change of two words: `you can sleep` and `yo ucan sleep`. The engine already goes
     * by the second, so if the text cannot be changed, tell it the context again.
     */
    fun takeBackPrevious(): Pair<String, String>? = withHandle(null) {
        val res = nativeTakeBackPrevious(it)
        val tab = res.indexOf('\t')
        if (tab >= 0) res.substring(0, tab) to res.substring(tab + 1) else null
    }

    fun learnWord(word: String) = withHandle(Unit) { nativeLearnWord(it, word) }

    /**
     * Learns a word that the engine no longer has at hand, as it stands in the text, and that it was not to become
     * [rejected], which can be empty. Without [isByHand] the keyboard made its first letter a capital, or all of them.
     */
    fun learnLate(word: String, rejected: String, isByHand: Boolean) =
        withHandle(Unit) { nativeLearnLate(it, word, rejected, isByHand) }

    /** [typed], which can be two words, was not to become [rejected]. The engine no longer has it at hand. */
    fun rejectLate(typed: String, rejected: String) = withHandle(Unit) { nativeRejectLate(it, typed, rejected) }

    /**
     * The number of what the user taught last with one of the calls that learn by their own hand. The numbers grow. 0 if there
     * is nothing, or if anything else was learned since.
     */
    fun newestLesson(): Long = withHandle(0L) { nativeNewestLesson(it) }

    /**
     * The user takes back the [newestLesson]: the words, spellings and rejected corrections are exactly as before. Does
     * nothing if [id] is another one.
     */
    fun takeBackLearning(id: Long) = withHandle(Unit) { nativeTakeBackLearning(it, id) }
    fun forgetWord(word: String): Boolean = withHandle(false) { nativeForgetWord(it, word) }

    /** Whether [word] has a capital only because it begins a sentence. False if it is unknown: it can be a name. */
    fun isUsuallyLowerCase(word: String): Boolean = withHandle(false) { nativeIsUsuallyLowerCase(it, word) }
    fun removeAntiCorrection(raw: String, rejected: String): Boolean =
        withHandle(false) { nativeRemoveAntiCorrection(it, raw, rejected) }
    fun setSnippet(trigger: String, expansion: String) = withHandle(Unit) { nativeSetSnippet(it, trigger, expansion) }
    fun clearSnippets() = withHandle(Unit) { nativeClearSnippets(it) }
    /** Trigger to expansion. The engine keeps triggers made of letters only in lower case. */
    fun snippets(): Map<String, String> {
        val o = JSONObject(withHandle("{}") { nativeSnippetsJson(it) })
        return o.keys().asSequence().associateWith { o.getString(it) }
    }
    fun expandSnippet(trigger: String): String? = withHandle(null) {
        val res = nativeExpandSnippet(it, trigger)
        res.ifEmpty { null }
    }
    fun revertRetroactive(restoredPrev: String, byUser: Boolean) =
        withHandle(Unit) { nativeRevertRetroactive(it, restoredPrev, byUser) }
    fun seedPrefix(prefix: String, precedingContext: String, nowMs: Long) =
        withHandle(Unit) { nativeSeedPrefix(it, prefix, precedingContext, nowMs) }
    fun discardPendingObs() = withHandle(Unit) { nativeDiscardPendingObs(it) }
    fun flushPendingObs() = withHandle(Unit) { nativeFlushPendingObs(it) }

    /** Whether the model should think about the next word at all. */
    fun setNextWordWanted(wanted: Boolean) = withHandle(Unit) { nativeSetNextWordWanted(it, wanted) }

    /** Waits for the model's idea of the next word, up to [timeoutMs]. Null if it has none. Not for the main thread. */
    fun nextWord(timeoutMs: Int): String? = withHandle(null) { nativeNextWord(it, timeoutMs).ifEmpty { null } }

    fun calibrateWord(expectedWord: String, coords: FloatArray, timestamps: LongArray): Int =
        withHandle(0) { nativeCalibrateWord(it, expectedWord, coords, timestamps) }
    fun onWordDeleted(deletedWord: String = "") = withHandle(Unit) { nativeOnWordDeleted(it, deletedWord) }
    fun onWordRestored(word: String) = withHandle(Unit) { nativeOnWordRestored(it, word) }

    fun debugGaussians(): List<GaussianOverlayPoint> {
        val jsonStr = withHandle("[]") { nativeDebugGaussians(it) }
        return runCatching {
            val arr = JSONArray(jsonStr)
            val out = ArrayList<GaussianOverlayPoint>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val cStr = o.optString("c", "a")
                out.add(
                    GaussianOverlayPoint(
                        ch = if (cStr.isNotEmpty()) cStr[0] else 'a',
                        meanX = o.optDouble("x", 0.0).toFloat(),
                        meanY = o.optDouble("y", 0.0).toFloat(),
                        stdX = o.optDouble("sx", 0.04).toFloat(),
                        stdY = o.optDouble("sy", 0.14).toFloat(),
                        samples = o.optInt("n", 0),
                    )
                )
            }
            out
        }.getOrDefault(emptyList())
    }

    fun stats(): EngineStats {
        val jsonStr = withHandle("{}") { nativeStatsJson(it) }
        return runCatching {
            val o = JSONObject(jsonStr)
            EngineStats(
                lexiconWords = o.optInt("lexiconWords", 0),
                learnedWords = o.optInt("learnedWords", 0),
                antiCorrections = o.optInt("antiCorrections", 0),
                neuralLoaded = o.optBoolean("neuralLoaded", false),
                posture = o.optInt("posture", 0),
                modelCallMs = o.optDouble("modelCallMs", 0.0).toFloat(),
                panics = o.optInt("panics", 0),
                panicAt = o.optString("panicAt"),
            )
        }.getOrDefault(EngineStats(0, 0, 0, false, 0, 0f))
    }

    fun brainInspector(): BrainInspectorData {
        val empty = BrainInspectorData(0, 0, 0, 100f, 0f, 0, 0, false, emptyList(), emptyList())
        val jsonStr = withHandle("{}") { nativeBrainInspectorJson(it) }
        return runCatching {
            val o = JSONObject(jsonStr)
            val learned = mutableListOf<LearnedEntry>()
            o.optJSONArray("learned")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val it = arr.getJSONObject(i)
                    learned.add(LearnedEntry(it.optString("w"), it.optInt("n", 1), it.optBoolean("p", true)))
                }
            }
            val anti = mutableListOf<AntiCorrectionEntry>()
            o.optJSONArray("anti")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val it = arr.getJSONObject(i)
                    anti.add(AntiCorrectionEntry(it.optString("r"), it.optString("j"), it.optDouble("p", 0.0).toFloat()))
                }
            }
            BrainInspectorData(
                totalWords = o.optLong("totalWords", 0L),
                autocorrects = o.optLong("autocorrects", 0L),
                reverts = o.optLong("reverts", 0L),
                acceptPct = o.optDouble("acceptPct", 100.0).toFloat(),
                avgWpm = o.optDouble("avgWpm", 0.0).toFloat(),
                calibratedKeys = o.optInt("calibratedKeys", 0),
                posture = o.optInt("posture", 0),
                neuralLoaded = o.optBoolean("neuralLoaded", false),
                learned = learned,
                anti = anti,
            )
        }.getOrDefault(empty)
    }

    override fun close() = lock.write {
        val h = handle
        handle = 0L
        if (h != 0L) nativeDestroy(h)
    }
}
