package dev.fluxkey.ime

import org.junit.Assert.assertTrue
import org.junit.Test

/** Dictates into an editor that applies its edits at the end of a batch, as Compose text fields do. */
class QueuedEditorDictationTest : DictationTest() {
    override val queued get() = true

    @Test fun `this is the other editor`() = assertTrue(queued)
}
