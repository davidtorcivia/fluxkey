package dev.fluxkey.ime

import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout

/** What the keyboard has learned from the user, and how to take it back. */
internal class WordsPage(host: SettingsActivity) : Page(host, "Your words") {
    override val crop = Crops::words

    private val totals = kit.note().apply {
        setPadding(paddingLeft, kit.dp(28), paddingRight, 0)
        visibility = View.GONE
    }
    private val lists = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
    private var data: BrainInspectorData? = null
    private var showsAll = false

    private enum class Kind { NOTE, FIRST_HEADING, HEADING, LEARNED, KEPT, MORE, REMOVED }
    private data class Line(val kind: Kind, val text: String, val rejected: List<String> = emptyList())
    private class Shown(val line: Line, val kit: Kit, val view: View)

    private val shown = ArrayList<Shown>()
    private var lines = emptyList<Line>()
    private val fillMore = Runnable(::fill)

    /** The word just removed. Its line offers to bring it back until another is removed or the page is left. */
    private var removed: String? = null
    private var removal: ((NativeEngine) -> Unit)? = null

    /** Removed for good, though the list from before may still have them. */
    private val gone = HashSet<String>()

    init {
        addPicture()
        add(kit.title(title))
        add(lists)
        add(totals)
        kit.painted { for (s in shown) s.kit.repaint(it) }
    }

    override fun onShown() {
        super.onShown()
        host.loadWords(::render)
    }

    override fun onHidden() = finish()
    override fun onPaused() = finish()

    override fun save(out: Bundle) = out.putBoolean("all", showsAll)
    override fun restore(state: Bundle) {
        showsAll = state.getBoolean("all")
    }

    private fun render(new: BrainInspectorData) {
        data = new
        val speed = if (new.avgWpm >= 1f) ", %.0f a minute".format(new.avgWpm) else ""
        totals.text = "%,d words typed".format(new.totalWords) + speed
        totals.visibility = if (new.totalWords > 0) View.VISIBLE else View.GONE
        list()
    }

    private fun list() {
        val data = data ?: return
        val lines = ArrayList<Line>()
        fun word(line: Line) {
            lines += if (line.text == removed) Line(Kind.REMOVED, line.text) else line
        }
        // Turning a correction down also teaches the word. It is shown once, where it says more.
        val kept = data.anti.groupBy({ it.raw }, { it.rejected }).filterKeys { it !in gone }
            .toSortedMap(String.CASE_INSENSITIVE_ORDER.thenBy { it })
        val turnedDown = data.anti.mapTo(HashSet()) { it.raw.lowercase() }
        val learned = data.learned.filter { it.word.lowercase() !in turnedDown && it.word !in gone }
        if (learned.isEmpty()) {
            lines += Line(Kind.NOTE, "Swipe up after a word to add it.")
        } else {
            if (kept.isNotEmpty()) lines += Line(Kind.FIRST_HEADING, "Learned")
            // The other list should not be a long way down.
            val short = !showsAll && kept.isNotEmpty() && learned.size > SHORT + 1
            for (item in if (short) learned.take(SHORT) else learned) word(Line(Kind.LEARNED, item.word))
            if (short) lines += Line(Kind.MORE, "Show all %,d".format(learned.size))
        }
        if (kept.isNotEmpty()) lines += Line(Kind.HEADING, "Never corrected")
        for ((raw, rejected) in kept) word(Line(Kind.KEPT, raw, rejected))
        show(lines)
    }

    /** Lines that stay the same stay in place, under whatever finger or focus is on them. */
    private fun show(new: List<Line>) {
        lines = new
        val wanted = lines.toSet()
        for (i in shown.indices.reversed()) if (shown[i].line !in wanted) {
            shown.removeAt(i)
            lists.removeViewAt(i)
        }
        fill()
    }

    /** Puts [lines] on the page, a screenful at a time so that a long list does not keep it waiting. */
    private fun fill() {
        lists.removeCallbacks(fillMore)
        var built = 0
        for ((i, line) in lines.withIndex()) {
            if (shown.getOrNull(i)?.line == line) continue
            val old = if (i < shown.size) shown.indexOfFirst { it.line == line } else -1
            if (old < 0 && built++ == SCREENFUL) {
                lists.post(fillMore)
                return
            }
            val item = if (old >= 0) shown.removeAt(old).also { lists.removeViewAt(old) } else {
                val own = Kit(host, kit.palette)
                Shown(line, own, build(own, line))
            }
            shown.add(i, item)
            lists.addView(item.view, i)
        }
    }

    private fun build(kit: Kit, line: Line): View = when (line.kind) {
        Kind.NOTE -> kit.note(line.text)
        Kind.FIRST_HEADING -> kit.heading(line.text, first = true)
        Kind.HEADING -> kit.heading(line.text)
        Kind.MORE -> kit.row(line.text) {
            showsAll = true
            list()
        }
        Kind.LEARNED -> removable(kit, line, "Remove ${line.text}") { it.forgetWord(line.text) }
        Kind.KEPT -> removable(kit, line, "Correct ${line.text} again") { engine ->
            for (r in line.rejected) engine.removeAntiCorrection(line.text, r)
            engine.forgetWord(line.text)
        }.apply { besides("to " + line.rejected.joinToString(", ")) }
        Kind.REMOVED -> LinearLayout(host).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = kit.dp(Kit.LARGE_ROW)
            setPadding(kit.dp(Kit.INSET), 0, kit.dp(Kit.INSET - 12), 0)
            addView(kit.text(Kit.BODY, color = Palette::secondary).apply {
                text = "Removed ${line.text}"
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }, LinearLayout.LayoutParams(0, Kit.WRAP, 1f))
            addView(kit.textButton("Undo") {
                removed = null
                removal = null
                list()
            })
        }
    }

    private fun removable(kit: Kit, line: Line, action: String, change: (NativeEngine) -> Unit) = kit.largeRow(line.text).apply {
        // The cross ends on the text inset.
        setPadding(kit.dp(Kit.INSET), 0, kit.dp(6), 0)
        addView(kit.iconButton(Glyph.REMOVE, action, Palette::secondary) {
            // That was the last chance for the one before it.
            finish()
            removed = line.text
            removal = change
            list()
        })
    }

    /** Makes a removal final. It is applied to the newest saved words, so whatever the keyboard learned in the meantime stays. */
    private fun finish() {
        val word = removed ?: return
        val change = removal ?: return
        removed = null
        removal = null
        gone.add(word)
        host.editWords(change) { data, saved ->
            gone.remove(word)
            render(data)
            if (!saved) host.showMessage("The change could not be saved.")
        }
        list()
    }

    private companion object {
        /** Learned words shown before a second list. */
        const val SHORT = 5
        const val SCREENFUL = 20
    }
}
