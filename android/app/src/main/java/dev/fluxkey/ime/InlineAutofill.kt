package dev.fluxkey.ime

import android.annotation.TargetApi
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InlineSuggestion
import android.view.inputmethod.InlineSuggestionsRequest
import android.view.inputmethod.InlineSuggestionsResponse
import android.widget.inline.InlineContentView

/**
 * Shows password manager suggestions above the keys, whichever app they come from.
 *
 * The keyboard never learns what they say: it hands out a style, receives finished views of another
 * process, and is told that one was tapped, not which text goes where.
 *
 * Everything runs on the main thread. [generation] changes whenever the views on their way have become
 * useless, so a late one is dropped.
 */
@TargetApi(Build.VERSION_CODES.R)
internal class InlineAutofill(
    private val context: Context,
    private val prefs: FluxPrefs,
    private val onPicked: () -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val strip = InlineSuggestionStrip(context, ::dismiss).apply { visibility = View.GONE }
    private var host: InlineSuggestionHost? = null
    private var generation = 0

    /** Closed by the user; stays closed until another field or another set of suggestions. */
    private var dismissed = false

    private val closeEmptyStrip = Runnable { if (strip.isEmpty) host?.showStrip(false) }

    /**
     * Puts the strip above [keyboard]. The strip outlives the input view, which the system replaces on
     * rotation: a suggestion can only be turned into a view once.
     */
    fun wrap(keyboard: KeyboardCanvasView): View {
        (keyboard.parent as? ViewGroup)?.removeView(keyboard)
        applyTheme()
        return InlineSuggestionHost(context, strip, keyboard).also { host = it }
    }

    fun applyTheme() = strip.applyTheme(theme())

    /** The keyboard moved to the other side or changed its width. */
    fun onDockChanged() {
        host?.requestLayout()
    }

    private fun theme() = FluxThemes.resolve(context, prefs.themeId)

    fun createRequest(uiExtras: Bundle): InlineSuggestionsRequest? {
        dismissed = false
        val theme = theme()
        strip.setPillColor(theme.keyBgColor)
        val width = host?.width?.takeIf { it > 0 } ?: context.resources.displayMetrics.widthPixels
        return InlineSuggestionStyle.createRequest(context, uiExtras, theme, width)
    }

    fun onResponse(response: InlineSuggestionsResponse) {
        generation++
        handler.removeCallbacksAndMessages(null)
        val (pinned, others) = response.inlineSuggestions.partition { it.info.isPinned }
        val wanted = others.take(InlineSuggestionStyle.MAX_SUGGESTIONS) + pinned.take(MAX_PINNED)
        if (dismissed || wanted.isEmpty()) clear() else inflate(wanted)
    }

    /**
     * Asks for all views and shows them together, so the row does not build up chip by chip under the
     * finger. The old ones stay until then. Whatever takes longer than [LATE_MS] is added when it comes.
     */
    private fun inflate(suggestions: List<InlineSuggestion>) {
        val expected = generation
        val views = arrayOfNulls<InlineContentView>(suggestions.size)
        var missing = suggestions.size
        var shown = false
        fun show() {
            shown = true
            val (pinned, others) = suggestions.indices.partition { suggestions[it].info.isPinned }
            val chips = others.mapNotNull { views[it] }
            val pinnedChips = pinned.mapNotNull { views[it] }
            if (chips.isEmpty() && pinnedChips.isEmpty()) {
                clear()
            } else {
                handler.removeCallbacks(closeEmptyStrip)
                strip.setChips(chips, pinnedChips)
                host?.showStrip(true)
            }
        }
        suggestions.forEachIndexed { i, suggestion ->
            val onView = { view: InlineContentView? ->
                if (expected == generation) {
                    missing--
                    views[i] = view?.also(::listenForTap)
                    if (missing == 0 || (shown && view != null)) show()
                }
            }
            val height = chipHeight(suggestion)
            try {
                suggestion.inflate(context, Size(ViewGroup.LayoutParams.WRAP_CONTENT, height), context.mainExecutor, onView)
            } catch (_: RuntimeException) {
                // A size its manager does not allow, or a suggestion that was used before.
                handler.post { onView(null) }
            }
        }
        handler.postDelayed({ if (!shown) show() }, LATE_MS)
    }

    /** The manager may have replaced the size limits from the request with its own. */
    private fun chipHeight(suggestion: InlineSuggestion): Int {
        val spec = suggestion.info.inlinePresentationSpec
        val wanted = (InlineSuggestionStyle.CHIP_HEIGHT_DP * context.resources.displayMetrics.density).toInt()
        return minOf(maxOf(wanted, spec.minSize.height), spec.maxSize.height)
    }

    /** The view gets no touches of its own; its process reports the tap and the system calls the listener. */
    private fun listenForTap(view: InlineContentView) {
        view.setOnClickListener { onPicked() }
        // A listener makes it clickable, and then the end of a sideways drag would count as a tap.
        view.isClickable = false
    }

    /** The cursor left the field, usually for another one: the keyboard may stay, so its space does too. */
    fun onFieldChanged() {
        dismissed = false
        generation++
        handler.removeCallbacksAndMessages(null)
        clear()
    }

    /** The keyboard goes away. The system sends the suggestions again if it comes back to the same field. */
    fun onKeyboardHidden() {
        onFieldChanged()
        handler.removeCallbacksAndMessages(null)
        host?.hideStripNow()
    }

    private fun dismiss() {
        dismissed = true
        generation++
        handler.removeCallbacksAndMessages(null)
        strip.clearChips()
        host?.showStrip(false)
    }

    /**
     * Takes the suggestions away at once but keeps their space a moment longer: the next field of a form
     * usually has its own, and the app would be resized twice.
     */
    private fun clear() {
        strip.clearChips()
        handler.removeCallbacks(closeEmptyStrip)
        handler.postDelayed(closeEmptyStrip, KEEP_SPACE_MS)
    }

    private companion object {
        const val MAX_PINNED = 2
        const val LATE_MS = 250L
        const val KEEP_SPACE_MS = 400L
    }
}
