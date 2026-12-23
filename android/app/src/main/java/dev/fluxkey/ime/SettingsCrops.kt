package dev.fluxkey.ime

import android.graphics.RectF
import kotlin.math.min

/**
 * Where the camera stands for each screen: one letter, too large for its place and cut by the page or
 * the edge. Letters are placed by the ink they are printed with. What the clock and the way back need
 * stays clear, whatever the size of the screen.
 */
internal object Crops {
    /** The letter behind the main screen, standing on the page that cuts its lower bowl. */
    fun main(s: KeyStage): Frame {
        val key = s.letter('g')
        val ink = s.ink(key)
        val top = s.insetTop + 10f * s.density
        val width = ((s.horizon - top) / 0.86f * ink.width() / ink.height()).coerceAtMost(0.88f * s.paneWidth)
        // Its round right side stands on the margin of the text, and as round things do a little over it.
        val margin = s.paneWidth - (Kit.INSET - 1.5f) * s.density - width
        val left = min(margin, s.paneWidth / 3f).coerceAtLeast((s.paneWidth - width) / 2)
        return s.frame(width / ink.width(), ink.left, ink.top, left, top, s.horizon)
    }

    /** The same letter, as large as the names of the themes leave room for, between the title and the page. */
    fun themes(s: KeyStage, room: RectF): Frame {
        val ink = s.ink(s.letter('g'))
        return s.frame(room.width() / ink.width(), ink.left, ink.top, room.left, room.top, room.bottom, header(s), steady = true)
    }

    /** The first letter of the alphabet, running off the edge. */
    fun typing(s: KeyStage) = print(s, s.letter('a'), 0.78f * s.paneWidth, 0.31f * s.paneWidth, s.insetTop + 14f * s.density)

    /** Two strokes down and up again: the one that leaves the screen is cut on two sides. */
    fun words(s: KeyStage) =
        print(s, s.letter('w'), 1.12f * s.paneWidth, Kit.INSET * s.density, clear(s) + 10f * s.density)

    /** Low enough to show the legs part, which is what makes it a k. */
    fun shortcuts(s: KeyStage) = standing(s, 'k', 0.75f, 0.31f)

    /** A tall letter that shows at least the share [seen] of its height above the page. */
    private fun standing(s: KeyStage, letter: Char, seen: Float, left: Float): Frame {
        val top = s.insetTop + 14f * s.density
        val ink = s.ink(s.letter(letter))
        val tallest = (s.horizon - top) / seen
        return print(s, s.letter(letter), min(0.82f * s.paneWidth, tallest * ink.width() / ink.height()), left * s.paneWidth, top)
    }

    /** The widest letter for the lowest picture: only its shoulders look over the page. */
    fun shortcut(s: KeyStage) =
        print(s, s.letter('m'), (if (s.beside) 0.9f else 1.02f) * s.paneWidth, if (s.beside) 0.2f * s.paneWidth else (Kit.INSET + 48 + 36) * s.density, s.insetTop + 14f * s.density)

    /** Three characters on one key, too many for the screen. */
    fun model(s: KeyStage): Frame {
        // Cut where the 1 still has its flag, and before the notch of the 3.
        return print(s, s.key(KeyAction.MODE_SYMBOLS_1), 1.22f * s.paneWidth, -0.07f * s.paneWidth, clear(s) + 12f * s.density)
    }

    /** The key to hold: from the microphone in its corner down to where the face smiles. */
    fun voice(s: KeyStage): Frame {
        val key = s.key(KeyAction.MODE_EMOJI)
        val tall = key.rect.height() / key.rect.width()
        val width = min(1.15f * s.paneWidth, s.horizon / (0.57f * tall))
        val top = if (s.beside) clear(s) else s.horizon - 0.6f * tall * width
        return print(s, key, width, s.paneWidth - 0.95f * width, top)
    }

    /** Down to where the bowl closes, without which it could be an h. */
    fun backup(s: KeyStage) = standing(s, 'b', 0.93f, 0.35f)

    /**
     * The rows [gesture] touches, between [KeyStage.header] and the page. Fixed to the keys where they
     * are now: a gesture may change the layout while it plays.
     */
    fun gesture(s: KeyStage, gesture: Gesture, key: KeySpec, reach: Float): (KeyStage) -> Frame {
        val all = s.keys
        val gap = GAP * s.density
        fun top(row: Int) = all.filter { it.row == row }.minOf { it.rect.top } - gap
        fun bottom(row: Int) = all.filter { it.row == row }.maxOf { it.rect.bottom } + gap
        val last = all.maxOf { it.row }
        // What opens or changes around the key matters as much as the key.
        val whole = key.action == KeyAction.MODE_SYMBOLS_1 || key.action == KeyAction.ENTER
        val first = when {
            whole -> 0
            gesture.dy < 0 && key.row == 0 -> 0
            gesture.dy > 0 -> key.row
            else -> (key.row - 1).coerceAtLeast(0)
        }
        val end = if (whole) last else (first + 1).coerceAtMost(last)
        val from = min(top(first), key.rect.centerY() + (if (gesture.dy < 0) -reach else 0f) - ROOM * s.density)
        val to = bottom(end)
        // The marks to pick from open to the left of their key.
        val x = if (gesture.motion == Motion.TWO_FINGERS) key.rect.centerX() - reach else if (key.action == KeyAction.DOT) key.rect.right - 95f * s.density else key.rect.centerX() + gesture.dx * reach / 2
        return {
            val sky = if (it.beside) 0f else header(it)
            val height = it.horizon - sky
            val scale = min(height / (to - from), if (whole) it.fit else 3.2f * it.fit)
            val half = it.paneWidth / scale / 2
            val within = if (half * 2 >= it.preview.measuredWidth) it.preview.measuredWidth / 2f else x.coerceIn(half, it.preview.measuredWidth - half)
            it.frame(scale, within, (from + to) / 2, it.paneWidth / 2f, sky + height / 2, it.horizon, sky)
        }
    }

    /** Below this the picture is free: above are the clock and the way back. */
    fun clear(s: KeyStage) = if (s.beside) s.insetTop + 8f * s.density else header(s)

    /** The end of a header with the way back in it. */
    fun header(s: KeyStage) = s.insetTop + Kit.HEADER * s.density

    /**
     * What is printed on [key], [width] wide, with its upper left corner at ([left], [top]). Beside the
     * pages there is height to spare, so a letter the page would have cut stands lower.
     */
    private fun print(s: KeyStage, key: KeySpec, width: Float, left: Float, top: Float): Frame {
        val ink = s.ink(key)
        val spare = if (s.beside) (s.height - top - width * ink.height() / ink.width()).coerceAtLeast(0f) * 0.7f else 0f
        return s.frame(width / ink.width(), ink.left, ink.top, left, top + spare, s.horizon)
    }

    /** Half the space between two rows of keys, in dp. */
    private const val GAP = 4f
    /** Clear of a finger, in dp. */
    private const val ROOM = 20f
}
