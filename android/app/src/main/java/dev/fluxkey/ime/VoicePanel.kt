package dev.fluxkey.ime

import android.graphics.Canvas
import android.graphics.RectF
import android.os.SystemClock
import android.view.MotionEvent
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min

/** Takes the place of the keys while the user dictates: a microphone that moves with the voice, Cancel and Done. */
internal class VoicePanel(private val kb: KeyboardCanvasView) {
    var isOpen = false
        private set

    /** The microphone is off. The final text takes a moment. */
    var isFinishing = false
        set(value) {
            field = value
            finishingAt = SystemClock.uptimeMillis()
            level = 0f
            kb.invalidate()
        }
    private var finishingAt = 0L

    /** How loud it is, from 0 to 1. */
    var level = 0f
        set(value) {
            if (field == value) return
            field = value
            kb.invalidate()
        }

    /** [level] as it is drawn, which follows quickly and falls slowly. */
    private var shown = 0f
    private var drawnAt = 0L

    val cancelRect = RectF()
    val doneRect = RectF()

    /** The microphone. It is Done as well, but the space around it is not: a palm lands there. */
    private val discRect = RectF()

    private var pressed: RectF? = null
    private var pointerId = -1

    /** What was tapped last. Null if nothing was, and it closes by itself. */
    private var tapped: RectF? = null
    private var closedAt = -LATE_MS
    private val arcRect = RectF()

    fun open() {
        isOpen = true
        isFinishing = false
        shown = 0f
        pressed = null
        tapped = null
        kb.invalidate()
    }

    fun close() {
        isOpen = false
        pressed = null
        closedAt = SystemClock.uptimeMillis()
        kb.invalidate()
    }

    fun place() {
        val density = kb.density
        val layout = kb.keyLayout
        // Where the space bar was.
        val row = layout.keys.last().rect
        val top = row.top
        val bottom = row.bottom
        val w = layout.dockWidth * 0.3f
        val margin = 3f * density
        cancelRect.set(layout.dockLeft + margin, top, layout.dockLeft + w, bottom)
        doneRect.set(layout.dockRight - w, top, layout.dockRight - margin, bottom)
        val r = min(42f * density, (top - 16f * density) * 0.5f / HALO_MAX)
        val cx = (layout.dockLeft + layout.dockRight) * 0.5f
        val cy = (4f * density + top) * 0.5f
        discRect.set(cx - r, cy - r, cx + r, cy + r)
    }

    fun draw(canvas: Canvas) {
        place()
        val density = kb.density
        val theme = kb.paints.theme
        val fill = kb.paints.fill
        canvas.drawRect(0f, 0f, kb.width.toFloat(), kb.height.toFloat(), kb.paints.background)
        kb.drawGutterButtons(canvas)
        val now = SystemClock.uptimeMillis()
        val moves = follow(now)

        val cx = discRect.centerX()
        val cy = discRect.centerY()
        val r = discRect.width() * 0.5f
        // Where the keys are as dark as the gaps between them, it shows by its edge, as they do.
        val hasEdge = theme.keyEdgeColor != 0
        fill.color = if (hasEdge) theme.keyEdgeColor else theme.keyBgColor and 0x00FFFFFF or (0x70 shl 24)
        val halo = r * (1f + (HALO_MAX - 1f) * shown)
        canvas.drawCircle(cx, cy, if (hasEdge) maxOf(halo, r + density) else halo, fill)
        canvas.drawOval(discRect, if (pressed === discRect) kb.paints.pressedKey else kb.paints.key)
        kb.icons.drawMicrophone(canvas, cx, cy, r * 0.5f, if (isFinishing) theme.hintTextColor else theme.keyTextColor, shown)

        // Only if it takes long enough to wonder.
        val turning = isFinishing && now - finishingAt > WAIT_MS
        if (turning) {
            arcRect.set(discRect)
            arcRect.inset(-5f * density, -5f * density)
            kb.icons.drawArc(canvas, arcRect, (now - finishingAt) % 1400L * 360f / 1400f, theme.hintTextColor)
        }

        drawButton(canvas, cancelRect, "Cancel", isMain = false)
        drawButton(canvas, doneRect, "Done", isMain = true)
        if (moves || turning) kb.postInvalidateOnAnimation() else if (isFinishing) kb.postInvalidateDelayed(WAIT_MS)
    }

    /** Moves [shown] towards [level]. Returns whether there is some way left. */
    private fun follow(now: Long): Boolean {
        val elapsed = (now - drawnAt).coerceIn(0L, 50L)
        drawnAt = now
        shown += (level - shown) * (1f - exp(-elapsed / if (level > shown) 50f else 180f))
        if (abs(level - shown) > 0.004f) return true
        shown = level
        return false
    }

    private fun drawButton(canvas: Canvas, rect: RectF, label: String, isMain: Boolean) {
        val corner = KeyboardRenderer.CORNER_DP * kb.density
        val theme = kb.paints.theme
        val isPressed = pressed === rect
        val text = kb.paints.text
        val fill = kb.paints.fill
        fill.color = when {
            isPressed -> theme.keyPressedBgColor
            isMain -> theme.keyTextColor
            else -> theme.specialKeyBgColor
        }
        canvas.drawRoundRect(rect, corner, corner, fill)
        if (!isMain) kb.renderer.drawEdge(canvas, rect)
        text.textSize = 14f * kb.density
        text.color = if (isMain && !isPressed) theme.bgColor else theme.keyTextColor
        canvas.drawText(label, rect.centerX(), text.centeredBaseline(rect.centerY()), text)
    }

    /** The finger that opened this can still be down. It does nothing here. */
    fun onTouch(event: MotionEvent) {
        val i = event.actionIndex
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val x = event.getX(i)
                val y = event.getY(i)
                if (kb.handleGutterTap(x, y)) return
                pressed = targetAt(x, y) ?: return
                pointerId = event.getPointerId(i)
                kb.listener.onKeyTouchDown()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val target = pressed
                if (target == null || event.getPointerId(i) != pointerId) return
                pressed = null
                if (targetAt(event.getX(i), event.getY(i)) === target) {
                    tapped = target
                    if (target === cancelRect) kb.listener.onVoiceCancel() else kb.listener.onVoiceDone()
                }
            }
            MotionEvent.ACTION_CANCEL -> pressed = null
        }
        kb.invalidate()
    }

    /**
     * True if a finger lands where a button was a moment ago, and must have meant that. The keys have come back under it,
     * and Enter, which can send the message, is one of them.
     */
    fun isLateTap(event: MotionEvent): Boolean {
        if (event.actionMasked != MotionEvent.ACTION_DOWN && event.actionMasked != MotionEvent.ACTION_POINTER_DOWN) return false
        if (event.eventTime - closedAt > LATE_MS) return false
        val target = targetAt(event.getX(event.actionIndex), event.getY(event.actionIndex)) ?: return false
        // After a button only a double tap can be meant for it.
        return tapped == null || target === tapped
    }

    private fun targetAt(x: Float, y: Float): RectF? {
        place()
        // Down to the edge of the screen, as with the space bar.
        val slop = 8f * kb.density
        return when {
            discRect.contains(x, y) -> discRect
            y < cancelRect.top - slop -> null
            x <= cancelRect.right + slop -> cancelRect
            x >= doneRect.left - slop -> doneRect
            else -> null
        }
    }

    private companion object {
        /** The size of the circle behind the microphone when it is loudest, by that of the microphone's own. */
        const val HALO_MAX = 1.55f
        const val WAIT_MS = 400L
        const val LATE_MS = 500L
    }
}
