package dev.fluxkey.ime

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
class PrefsAndClipboardTest {
    private val app: Application = RuntimeEnvironment.getApplication()

    @Test fun `snippets keep line breaks and tabs`() {
        val prefs = FluxPrefs(app)
        assertFalse(prefs.correctEverywhere)
        prefs.putSnippet("addr", "1 Main St\nTown\tUK")
        prefs.putSnippet("@@", "me@example.com")
        assertEquals(mapOf("addr" to "1 Main St\nTown\tUK", "@@" to "me@example.com"), prefs.getSnippets())
        prefs.putSnippet("addr", "")
        assertEquals(mapOf("@@" to "me@example.com"), prefs.getSnippets())
    }

    @Test fun `prose fields are few, newest first, and not in the backup`() {
        val prefs = FluxPrefs(app)
        assertEquals(emptyList<String>(), prefs.proseFields)
        for (i in 1..120) prefs.rememberField("com.example.app #$i 80001", true)
        prefs.rememberField("com.example.app #50 80001", true)
        assertEquals(100, prefs.proseFields.size)
        assertEquals(listOf("com.example.app #50 80001", "com.example.app #120 80001"), prefs.proseFields.take(2))
        assertEquals(true, prefs.wantsCorrections("com.example.app #50 80001"))
        prefs.rememberField("com.example.app #50 80001", false)
        assertEquals(false, prefs.wantsCorrections("com.example.app #50 80001"))
        assertEquals(100, prefs.proseFields.size)
        prefs.rememberField("com.example.app #50 80001", null)
        assertEquals(null, prefs.wantsCorrections("com.example.app #50 80001"))
        assertEquals("com.example.app #120 80001", prefs.proseFields.first())
        prefs.putSnippet("omw", "on my way")
        val backup = BrainStore.get(app).export()
        assertFalse(backup?.toString(Charsets.ISO_8859_1).orEmpty().contains("com.example.app"))
        for (key in prefs.proseFields) prefs.rememberField(key, null)
        assertEquals(emptyList<String>(), prefs.proseFields)
    }

    @Test fun `snippets of older versions are still read`() {
        app.getSharedPreferences("fluxkey_prefs", Context.MODE_PRIVATE).edit()
            .putString("snippets", "@@\tme@example.com\nbrb\tbe right back").commit()
        val prefs = FluxPrefs(app)
        assertEquals("be right back", prefs.getSnippets()["brb"])
        prefs.putSnippet("omw", "on my way")
        assertEquals(setOf("@@", "brb", "omw"), prefs.getSnippets().keys)
    }

    @Test fun `clipboard chip goes away with the clip`() {
        // Clip timestamps come from Robolectric's clock, which starts near 0.
        ShadowSystemClock.advanceBy(Duration.ofMillis(System.currentTimeMillis() - SystemClock.uptimeMillis() - 1000))
        val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val monitor = SmartClipboardMonitor(app)
        monitor.start()
        cm.setPrimaryClip(ClipData.newPlainText("", "Your code is 847291"))
        assertEquals("847291", monitor.getFreshChip()?.pasteText)
        cm.setPrimaryClip(ClipData.newRawUri("", Uri.parse("content://photos/1")))
        assertNull(monitor.getFreshChip())
        cm.setPrimaryClip(ClipData.newPlainText("", "secret"))
        assertNotNull(monitor.getFreshChip())
        cm.clearPrimaryClip()
        assertNull(monitor.getFreshChip())
    }
}
