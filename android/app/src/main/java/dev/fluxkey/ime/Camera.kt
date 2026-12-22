package dev.fluxkey.ime

import kotlin.math.PI
import kotlin.math.cosh
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * What the camera sees: the keyboard enlarged [scale] times, with its point ([x], [y]) at the middle of
 * the pane. Above [sky] and from [ground] down there is only the page colour. On the way to and from a
 * [steady] frame that edge goes straight from one place to the other.
 */
internal class Frame(val scale: Float, val x: Float, val y: Float, val ground: Float, val sky: Float = 0f, val steady: Boolean = false)

/**
 * Where a camera stands on its way from one [Frame] to another. It goes the way a camera operator
 * would: back far enough to see where it is going, then in again (van Wijk and Nuij, "Smooth and
 * efficient zooming and panning").
 *
 * [travel] runs on every frame of a move, so it works on plain fields and allocates nothing.
 */
internal class Camera {
    var scale = 1f
        private set
    var x = 0f
        private set
    var y = 0f
        private set
    var ground = 0f
        private set
    var sky = 0f
        private set

    private var width = 1f
    private var height = 1f
    private var scale0 = 1f
    private var x0 = 0f
    private var y0 = 0f
    private var ground0 = 0f
    private var sky0 = 0f
    private var x1 = 0f
    private var y1 = 0f
    private var scale1 = 1f
    private var ground1 = 0f
    private var sky1 = 0f

    private var clears = false
    private var distance = 0f
    private var bend = 0f
    private var bendCosh = 1f
    private var bendSinh = 0f
    private var length = 0f

    fun jump(to: Frame, height: Float) {
        scale = to.scale
        x = to.x
        y = to.y
        ground = to.ground.coerceAtMost(height)
        sky = to.sky
    }

    /**
     * Plans the way between two frames for a pane [width] by [height]. With [clears] the page leaves the
     * picture on the journey and is back when the camera arrives.
     */
    fun plan(from: Frame, to: Frame, width: Float, height: Float, clears: Boolean) {
        this.width = width
        this.height = height
        scale0 = from.scale
        x0 = from.x
        y0 = from.y
        ground0 = from.ground.coerceAtMost(height)
        sky0 = from.sky
        scale1 = to.scale
        x1 = to.x
        y1 = to.y
        ground1 = to.ground.coerceAtMost(height)
        sky1 = to.sky

        val w0 = width / scale0
        val w1 = width / scale1
        distance = hypot(x1 - x0, y1 - y0)
        this.clears = clears && distance > w1 * 0.1f
        if (distance <= w0 * STILL) {
            distance = 0f
            return
        }
        val r2 = RHO * RHO
        bend = turn((w1 * w1 - w0 * w0 + r2 * r2 * distance * distance) / (2 * w0 * r2 * distance))
        length = (turn((w1 * w1 - w0 * w0 - r2 * r2 * distance * distance) / (2 * w1 * r2 * distance)) - bend) / RHO
        bendCosh = cosh(bend)
        bendSinh = sinh(bend)
    }

    /** Goes to [t], from 0 to 1, of the planned way. */
    fun travel(t: Float) {
        // Not before the old page has faded, and over by the time the new one appears.
        val part = ((t - 0.05f) / 0.8f).coerceIn(0f, 1f)
        val away = if (clears) (sin(part * PI.toFloat()) * 1.35f).coerceIn(0f, 1f) else 0f
        val edge = ground0 + (ground1 - ground0) * t
        ground = edge + (height - edge) * away
        sky = sky0 + (sky1 - sky0) * t
        if (t >= 1f) {
            scale = scale1
            x = x1
            y = y1
            return
        }
        if (distance == 0f) {
            scale = scale0 * exp(t * ln(scale1 / scale0))
            x = x0 + (x1 - x0) * t
            y = y0 + (y1 - y0) * t
            return
        }
        val at = RHO * t * length + bend
        val w0 = width / scale0
        scale = width * cosh(at) / (w0 * bendCosh)
        val gone = w0 / (RHO * RHO) * (bendCosh * tanh(at) - bendSinh) / distance
        x = x0 + (x1 - x0) * gone
        y = y0 + (y1 - y0) * gone
    }

    private fun turn(b: Float) = ln(max(sqrt(b * b + 1) - b, 1e-6f))

    private companion object {
        /** How much a journey prefers zooming out over flying low. */
        const val RHO = 1.25f
        /** Share of the picture's width that counts as standing still. */
        const val STILL = 0.001f
    }
}
