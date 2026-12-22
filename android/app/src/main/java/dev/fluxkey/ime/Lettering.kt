package dev.fluxkey.ime

import android.content.Context
import android.graphics.Typeface

/** Schibsted Grotesk (SIL Open Font License, see assets/fonts/OFL.txt), on the keys and in the settings. */
internal object Lettering {
    private var keys: Typeface? = null
    private var text: Typeface? = null

    /** Key labels, titles and names. */
    fun keys(context: Context): Typeface = keys ?: load(context, "fonts/schibsted_keys.ttf", "sans-serif-medium").also { keys = it }

    /** Anything smaller. */
    fun text(context: Context): Typeface = text ?: load(context, "fonts/schibsted_text.ttf", "sans-serif").also { text = it }

    private fun load(context: Context, asset: String, otherwise: String): Typeface =
        runCatching { Typeface.createFromAsset(context.assets, asset) }.getOrNull() ?: Typeface.create(otherwise, Typeface.NORMAL)
}
