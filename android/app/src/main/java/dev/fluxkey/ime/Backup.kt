package dev.fluxkey.ime

import android.content.Context
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * What a new phone needs, in one file: a zip of the brain with the shortcuts and the settings.
 * Up to 1.10.1 a backup was the brain alone, which can still be read.
 */
internal object Backup {
    private const val WORDS = "words.flb"

    /** The last entry. Without it the file was cut off. */
    private const val SETTINGS = "settings.json"

    /** Null if there are words but none of their files can be read. The same content gives the same bytes. */
    fun build(app: Context): ByteArray? {
        val store = BrainStore.get(app)
        val brain = store.export()
        if (brain == null && !store.isEmpty()) return null
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            fun put(name: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(name).apply { time = 0L })
                zip.write(bytes)
                zip.closeEntry()
            }
            if (brain != null) put(WORDS, brain)
            put(SETTINGS, FluxPrefs(app).exportSettings().toString(1).toByteArray())
        }
        return out.toByteArray()
    }

    /** Checks the whole file before anything on this phone is replaced. */
    fun restore(app: Context, input: InputStream): BrainImport {
        val bytes = BrainStore.readAtMost(input, BrainStore.MAX_BYTES) ?: return BrainImport.TOO_LARGE
        val store = BrainStore.get(app)
        if (!String(bytes, 0, minOf(bytes.size, 4), Charsets.ISO_8859_1).startsWith("PK")) return store.importFrom(bytes.inputStream())
        val (brain, settings) = unpack(bytes) ?: return BrainImport.NOT_A_BRAIN
        if (brain != null) store.importFrom(brain.inputStream()).let { if (it != BrainImport.IMPORTED) return it }
        FluxPrefs(app).importSettings(settings)
        return BrainImport.IMPORTED
    }

    private fun unpack(bytes: ByteArray): Pair<ByteArray?, JSONObject>? = try {
        var brain: ByteArray? = null
        var settings: JSONObject? = null
        ZipInputStream(bytes.inputStream()).use { zip ->
            // Reading an entry to its end also checks its checksum.
            fun content() = BrainStore.readAtMost(zip, BrainStore.MAX_BYTES) ?: throw IOException("too large")
            generateSequence { zip.nextEntry }.forEach {
                when (it.name) {
                    WORDS -> brain = content()
                    SETTINGS -> settings = JSONObject(String(content()))
                }
            }
        }
        settings?.let { brain to it }
    } catch (_: IOException) {
        null
    } catch (_: JSONException) {
        null
    } catch (_: IllegalArgumentException) {
        // An entry name that is no text.
        null
    }
}
