package dev.fluxkey.ime

/**
 * Carries the snippets through a backup. The list in the settings is the real one and the keyboard copies
 * it into its engine, but a backup consists of the brain file only.
 */
internal class BackupSnippets(private val prefs: FluxPrefs) {
    /** Adds the snippets of an imported [brain] to the settings. Existing ones win. */
    fun restore(brain: ByteArray) = NativeEngine().use { e ->
        if (!e.loadBrain(brain)) return@use
        val imported = e.snippets()
        // Through the engine, so that "OMW" in the settings and "omw" in the backup count as the same trigger.
        val existing = e.copySettings().keys
        prefs.addMissingSnippets(imported - existing)
    }

    /**
     * Makes [brain] contain exactly the snippets of the settings, which may have changed since the
     * keyboard last saved. Null stands for no brain and is returned if there are no snippets either.
     */
    fun embed(brain: ByteArray?): ByteArray? = NativeEngine().use { e ->
        if (brain != null && !e.loadBrain(brain)) return@use brain
        if (e.snippets() == e.copySettings()) brain else e.saveBrain()
    }

    private fun NativeEngine.copySettings(): Map<String, String> {
        clearSnippets()
        for ((trigger, expansion) in prefs.getSnippets()) setSnippet(trigger, expansion)
        return snippets()
    }
}
