package dev.fluxkey.ime

import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.RuntimeEnvironment

/** The same against an editor that applies its edits at the end of a batch, as Compose text fields do. */
class QueuedEditorBridgeTest : InputConnectionBridgeTest() {
    override val queued get() = true

    @Test fun `the editor keeps edits back until the batch ends`() {
        val ed = FakeEditor(RuntimeEnvironment.getApplication(), "one ", queued = true)
        ed.ic.beginBatchEdit()
        ed.ic.commitText("two", 1)
        assertEquals("one ", ed.ic.getTextBeforeCursor(9, 0).toString())
        ed.ic.endBatchEdit()
        assertEquals("one two|", ed.toString())
        assertEquals(listOf("one two|"), ed.batches)
    }
}
