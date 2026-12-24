package dev.fluxkey.ime

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderNode
import android.os.SystemClock
import kotlin.math.max
import kotlin.math.min

/**
 * Draws the key grid and everything animated on top of it.
 *
 * The resting grid is recorded into two [RenderNode]s (lowercase and uppercase), so a shift change
 * swaps nodes instead of redrawing, and animation frames only repaint the keys that are moving.
 */
internal class KeyboardRenderer(private val kb: KeyboardCanvasView) {

    private class TapAnim {
        var active = false
        var key: KeySpec? = null
        var startMs = 0L
        var releaseMs = 0L
        var released = false
        var touchX = 0f
        var touchY = 0f
        var popColor = 0
    }

    private val tapAnims = Array(12) { TapAnim() }
    private var tapAnimCursor = 0
    private var activeDownAnim: TapAnim? = null
    private var tapColorCounter = 0

    /**
     * Lettering of the resting keys as outlines. For a keyboard that is seen at many sizes: text would be
     * rasterised anew, and shift by a pixel, at each of them.
     */
    var outlined = false
    private val outline = Path()

    private var colorPop = ColorPopPalettes.byId(kb.prefs.colorPopId)
    private var activeAppPackage = ""
    private var chameleonColor = 0

    private val nodeLower = RenderNode("FluxKeyLower")
    private val nodeUpper = RenderNode("FluxKeyUpper")
    private var lowerDirty = true
    private var upperDirty = true

    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private var trailStartX = 0f
    private var trailStartY = 0f
    private var trailEndX = 0f
    private var trailEndY = 0f
    private var trailStartMs = 0L
    private var trailColor = 0
    private var trailActive = false

    private val xrayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    var xrayPoints: List<GaussianOverlayPoint> = emptyList()

    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    private val tmpRect = RectF()
    private val dirtyUnion = RectF()
    private val dirtyRect = Rect()
    private var hasDirtyBounds = false

    val accentColor: Int
        get() = when (colorPop.mode) {
            ColorPopMode.CHAMELEON_APP -> chameleonColor
            ColorPopMode.RAINBOW_PER_TAP -> ColorPopPalettes.rainbowForTapIndex(tapColorCounter, kb.paints.theme.isLight)
            else -> ColorPopPalettes.adaptForTheme(colorPop.previewColor, kb.paints.theme.isLight)
        }

    fun applyPrefs() {
        colorPop = ColorPopPalettes.byId(kb.prefs.colorPopId)
        setActiveAppPackage(activeAppPackage)
        kb.icons.setStrokeWidth(1.6f * kb.density)
        xrayPaint.color = kb.paints.theme.accentColor
        xrayPaint.strokeWidth = 1.5f * kb.density
    }

    fun setActiveAppPackage(pkg: String) {
        activeAppPackage = pkg
        chameleonColor = ColorPopPalettes.chameleonForApp(kb.context, pkg, kb.paints.theme.isLight)
    }

    fun invalidateCache() {
        lowerDirty = true
        upperDirty = true
    }

    fun releaseCache() {
        nodeLower.discardDisplayList()
        nodeUpper.discardDisplayList()
        invalidateCache()
    }

    fun startTap(k: KeySpec, x: Float, y: Float) {
        tapColorCounter++
        if (!kb.prefs.keyAnimEnabled) return
        val layout = kb.keyLayout
        val slot = tapAnims[tapAnimCursor]
        tapAnimCursor = (tapAnimCursor + 1) % tapAnims.size
        val normX = ((k.rect.centerX() - layout.dockLeft) / layout.dockWidth).coerceIn(0f, 1f)
        slot.active = true
        slot.key = k
        slot.startMs = SystemClock.uptimeMillis()
        slot.releaseMs = 0L
        slot.released = false
        slot.touchX = x
        slot.touchY = y
        slot.popColor = ColorPopPalettes.colorAt(colorPop, normX, tapColorCounter, chameleonColor, kb.paints.theme.isLight)
        activeDownAnim = slot
        kb.postInvalidateOnAnimation()
    }

    fun releaseTap() {
        activeDownAnim?.let { a ->
            if (!a.released) {
                a.released = true
                a.releaseMs = SystemClock.uptimeMillis()
                kb.postInvalidateOnAnimation()
            }
        }
        activeDownAnim = null
    }

    fun startTrail(x0: Float, y0: Float, x1: Float, y1: Float, color: Int) {
        trailStartX = x0
        trailStartY = y0
        trailEndX = x1
        trailEndY = y1
        trailColor = color
        trailStartMs = SystemClock.uptimeMillis()
        trailActive = true
        kb.postInvalidateOnAnimation()
    }

    /** Drops running animations: their key rects belong to a layout that is going away. */
    fun cancelAnimations() {
        activeDownAnim = null
        for (a in tapAnims) a.active = false
        trailActive = false
    }

    fun draw(canvas: Canvas) {
        val upper = kb.shiftMode != ShiftMode.LOWER && kb.mode == KeyboardMode.QWERTY
        if (canvas.isHardwareAccelerated) {
            staticNode(upper)?.let { canvas.drawRenderNode(it) }
        } else {
            drawStaticKeys(canvas, upper)
        }
        if (kb.mode == KeyboardMode.QWERTY && kb.shiftMode == ShiftMode.CAPS_LOCK) {
            // The cached uppercase grid shows one-shot shift; caps lock is painted over it.
            kb.keyLayout.shiftKey?.let { drawKey(canvas, it, kb.paints.specialKey, ShiftMode.CAPS_LOCK) }
        }

        val now = SystemClock.uptimeMillis()
        hasDirtyBounds = false
        var needsNextFrame = false
        if (kb.prefs.keyAnimEnabled) {
            for (anim in tapAnims) {
                if (anim.active && drawTapAnim(canvas, anim, now)) needsNextFrame = true
            }
        } else {
            kb.pressedKey?.let { drawKey(canvas, it, kb.paints.pressedKey, kb.shiftMode, spaceBarAlpha = 150) }
        }

        if (kb.prefs.debugXray && kb.mode == KeyboardMode.QWERTY && xrayPoints.isNotEmpty()) drawXray(canvas)
        if (kb.punctuationFan.isOpen) kb.punctuationFan.draw(canvas)
        // A swipe can start on the letters of the search.
        if (kb.emojiSearch.isActive) kb.emojiSearch.draw(canvas)
        if (trailActive && drawTrail(canvas, now)) needsNextFrame = true
        if (!kb.emojiSearch.isActive && kb.hud.isVisible) kb.hud.draw(canvas)

        if (needsNextFrame) requestNextFrame()
    }

    private fun staticNode(upper: Boolean): RenderNode? {
        val w = kb.width
        val h = kb.height
        if (w <= 0 || h <= 0) return null
        val node = if (upper) nodeUpper else nodeLower
        val dirty = (if (upper) upperDirty else lowerDirty) ||
            !node.hasDisplayList() || node.width != w || node.height != h
        if (!dirty) return node

        node.setPosition(0, 0, w, h)
        val c = node.beginRecording(w, h)
        try {
            drawStaticKeys(c, upper)
        } finally {
            node.endRecording()
        }
        if (upper) upperDirty = false else lowerDirty = false
        return node
    }

    private fun drawStaticKeys(c: Canvas, upper: Boolean) {
        c.drawRect(0f, 0f, kb.width.toFloat(), kb.height.toFloat(), kb.paints.background)
        drawGutterButtons(c)
        val shift = if (upper) ShiftMode.ONE_SHOT else ShiftMode.LOWER
        for (k in kb.keyLayout.keys) {
            drawKey(c, k, kb.paints.forKey(k.action), shift, outlined = outlined)
            drawHint(c, k, outlined)
        }
    }

    /** One-handed gutter: expand and flip-side buttons. */
    fun drawGutterButtons(c: Canvas) {
        val layout = kb.keyLayout
        if (!layout.isDocked) return
        val expand = layout.oneHandExpandRect
        val flip = layout.oneHandFlipRect
        val cornerR = CORNER_DP * kb.density
        val color = kb.paints.theme.hintTextColor
        c.drawRoundRect(expand, cornerR, cornerR, kb.paints.specialKey)
        c.drawRoundRect(flip, cornerR, cornerR, kb.paints.specialKey)
        drawEdge(c, expand)
        drawEdge(c, flip)
        kb.icons.drawExpand(c, expand.centerX(), expand.centerY(), 7f * kb.density, color)
        kb.icons.drawChevron(
            c, flip.centerX(), flip.centerY(), 6.5f * kb.density, color, pointsLeft = kb.prefs.oneHandedMode == 2,
        )
    }

    /** A key at rest: background plus glyph or label. */
    private fun drawKey(c: Canvas, k: KeySpec, background: Paint, shift: ShiftMode, spaceBarAlpha: Int = SPACE_BAR_ALPHA, outlined: Boolean = false) {
        val density = kb.density
        val theme = kb.paints.theme
        val r = k.rect
        c.drawRoundRect(r, CORNER_DP * density, CORNER_DP * density, background)
        drawEdge(c, r)
        if (k.action == KeyAction.SPACE) {
            drawSpaceGlyph(c, r, theme.hintTextColor, spaceBarAlpha)
        } else if (!kb.icons.drawForKey(c, k, r.centerX(), r.centerY(), ICON_DP * density, theme.keyTextColor, shift)) {
            drawLabel(c, k, shift, r.centerY(), 1f, theme.keyTextColor, outlined)
        }
    }

    /** Where the keys are as dark as the gaps between them, a hairline shows them. */
    fun drawEdge(c: Canvas, r: RectF, strength: Float = 1f) {
        val color = kb.paints.theme.keyEdgeColor
        if (color == 0) return
        val half = 0.5f * kb.density
        edgePaint.strokeWidth = 2 * half
        edgePaint.color = withAlpha(color, (255f * strength).toInt())
        val corner = CORNER_DP * kb.density - half
        c.drawRoundRect(r.left + half, r.top + half, r.right - half, r.bottom - half, corner, corner, edgePaint)
    }

    private fun drawLabel(c: Canvas, k: KeySpec, shift: ShiftMode, centerY: Float, scale: Float, color: Int, outlined: Boolean = false) {
        val label = if (k.action == KeyAction.LETTER && shift != ShiftMode.LOWER) k.label.uppercase() else k.label
        val paint = kb.paints.text
        paint.textSize = (if (label.length >= 2) 14f else 20f) * scale * kb.density
        paint.color = color
        print(c, label, k.rect.centerX(), paint.centeredBaseline(centerY), paint, outlined)
    }

    /** The outline of the label of [k] where the resting keyboard has it. */
    fun outlineLabel(k: KeySpec, into: Path) {
        val paint = kb.paints.text
        paint.textSize = (if (k.label.length >= 2) 14f else 20f) * kb.density
        paint.getTextPath(k.label, 0, k.label.length, k.rect.centerX(), paint.centeredBaseline(k.rect.centerY()), into)
    }

    private fun drawHint(c: Canvas, k: KeySpec, outlined: Boolean = false) {
        if (k.action == KeyAction.MODE_EMOJI && kb.canDictate) {
            val d = kb.density
            kb.icons.drawMicrophone(c, k.rect.right - 7.5f * d, k.rect.top + 8f * d, 4.2f * d, kb.paints.theme.hintTextColor)
        }
        if (k.hint.isEmpty()) return
        val density = kb.density
        val paint = kb.paints.hint
        paint.textSize = (if (k.hint.length > 1) 7.5f else 9.5f) * density
        print(c, k.hint, k.rect.right - 4f * density, k.rect.top + 11f * density, paint, outlined)
    }

    private fun print(c: Canvas, text: String, x: Float, y: Float, paint: Paint, outlined: Boolean) {
        if (outlined) {
            paint.getTextPath(text, 0, text.length, x, y, outline)
            c.drawPath(outline, paint)
        } else {
            c.drawText(text, x, y, paint)
        }
    }

    /** Where the line on the space bar [key] is. */
    fun placeSpaceBar(key: RectF, into: RectF, widthFrac: Float = 0.28f, heightDp: Float = 2.5f) {
        val halfW = key.width() * widthFrac * 0.5f
        val halfH = heightDp * kb.density * 0.5f
        into.set(key.centerX() - halfW, key.centerY() - halfH, key.centerX() + halfW, key.centerY() + halfH)
    }

    private fun drawSpaceGlyph(
        c: Canvas,
        rect: RectF,
        color: Int,
        barAlpha: Int,
        widthFrac: Float = 0.28f,
        barHdp: Float = 2.5f,
        padlockScale: Float = 1f,
        liftY: Float = 0f,
    ) {
        val density = kb.density
        if (kb.incognito) {
            kb.icons.drawPadlock(
                c, rect.centerX(), rect.centerY() - liftY, 5.5f * padlockScale * density, 2f * density, color,
            )
            return
        }
        placeSpaceBar(rect, tmpRect, widthFrac, barHdp)
        val barH = tmpRect.height()
        kb.paints.fill.color = withAlpha(color, barAlpha)
        c.drawRoundRect(tmpRect, barH, barH, kb.paints.fill)
    }

    /** One frame of a tap pop; returns true while it still needs another. */
    private fun drawTapAnim(canvas: Canvas, anim: TapAnim, now: Long): Boolean {
        val k = anim.key ?: return false
        val density = kb.density
        val theme = kb.paints.theme
        val r = k.rect
        expandDirty(r.left, r.top, r.right, r.bottom)
        val elapsed = (now - anim.startMs).coerceAtLeast(0L)
        val fade = if (anim.released) {
            (1f - (now - anim.releaseMs).coerceAtLeast(0L) / 210f).coerceIn(0f, 1f)
        } else {
            1f
        }
        if (fade <= 0.01f) {
            anim.active = false
            return false
        }

        val expandT = (elapsed / 155f).coerceIn(0f, 1f)
        val easedExpand = 1f - (1f - expandT) * (1f - expandT) * (1f - expandT)
        val easedFade = fade * fade

        // Plain round rects, no clipPath: clips would cost a stencil switch per key per frame.
        val cornerR = CORNER_DP * density
        val fill = kb.paints.fill
        canvas.drawRoundRect(r, cornerR, cornerR, kb.paints.forKey(k.action))
        fill.color = withAlpha(anim.popColor, (56f * easedFade).toInt())
        canvas.drawRoundRect(r, cornerR, cornerR, fill)
        drawEdge(canvas, r)

        val safeRx = min(cornerR, r.width() * 0.5f)
        val safeRy = min(cornerR, r.height() * 0.5f)
        val cx0 = anim.touchX.coerceIn(r.left + safeRx, r.right - safeRx)
        val cy0 = anim.touchY.coerceIn(r.top + safeRy, r.bottom - safeRy)
        val halfW0 = (r.width() * 0.20f).coerceAtLeast(safeRx)
        val halfH0 = (r.height() * 0.24f).coerceAtLeast(safeRy)
        tmpRect.set(
            lerp(cx0 - halfW0, r.left, easedExpand).coerceAtLeast(r.left),
            lerp(cy0 - halfH0, r.top, easedExpand).coerceAtLeast(r.top),
            lerp(cx0 + halfW0, r.right, easedExpand).coerceAtMost(r.right),
            lerp(cy0 + halfH0, r.bottom, easedExpand).coerceAtMost(r.bottom),
        )
        val bloomR = cornerR + (1f - easedExpand) * 6f * density
        fill.color = withAlpha(anim.popColor, (128f * easedFade * (1f - 0.34f * easedExpand)).toInt())
        canvas.drawRoundRect(tmpRect, bloomR, bloomR, fill)
        drawHint(canvas, k)

        val lift = easedFade * 2.4f * density
        val scale = 1f + 0.16f * easedFade
        if (k.action == KeyAction.SPACE) {
            drawSpaceGlyph(
                canvas,
                r,
                color = blendColor(theme.hintTextColor, anim.popColor, 0.75f * easedFade),
                barAlpha = (120f + 110f * easedFade).toInt(),
                widthFrac = 0.28f + 0.14f * easedFade,
                barHdp = 2.5f + 1.0f * easedFade,
                padlockScale = scale,
                liftY = lift * 0.5f,
            )
        } else {
            val iconColor = blendColor(theme.keyTextColor, anim.popColor, 0.75f * easedFade)
            val iconSize = (ICON_DP * scale) * density
            if (!kb.icons.drawForKey(canvas, k, r.centerX(), r.centerY() - lift * 0.5f, iconSize, iconColor, kb.shiftMode)) {
                val labelColor = blendColor(theme.keyTextColor, anim.popColor, 0.55f * easedFade)
                drawLabel(canvas, k, kb.shiftMode, r.centerY() - lift, scale, labelColor)
            }
        }
        // A held key that finished expanding is static: no more frames until it is released.
        return anim.released || elapsed < 155L
    }

    private fun drawXray(canvas: Canvas) {
        val layout = kb.keyLayout
        xrayPaint.alpha = 155
        for (pt in xrayPoints) {
            val cx = layout.dockLeft + pt.meanX * layout.dockWidth
            val cy = layout.letterGridTop + pt.meanY * layout.letterGridHeight
            val rx = pt.stdX * layout.dockWidth
            val ry = pt.stdY * layout.letterGridHeight
            tmpRect.set(cx - rx, cy - ry, cx + rx, cy + ry)
            canvas.drawOval(tmpRect, xrayPaint)
        }
    }

    /** One frame of the swipe trail; returns true while it still needs another. */
    private fun drawTrail(canvas: Canvas, now: Long): Boolean {
        val density = kb.density
        val pad = 14f * density
        expandDirty(
            min(trailStartX, trailEndX) - pad,
            min(trailStartY, trailEndY) - pad,
            max(trailStartX, trailEndX) + pad,
            max(trailStartY, trailEndY) + pad,
        )
        val t = ((now - trailStartMs) / 230f).coerceIn(0f, 1f)
        if (t >= 1f) {
            trailActive = false
            return false
        }
        val inv = (1f - t) * (1f - t)
        trailPaint.strokeWidth = (11f * inv + 2f) * density
        trailPaint.color = withAlpha(trailColor, (85f * inv).toInt())
        canvas.drawLine(trailStartX, trailStartY, trailEndX, trailEndY, trailPaint)
        trailPaint.strokeWidth = (4.2f * inv + 1f) * density
        trailPaint.color = withAlpha(trailColor, (235f * inv).toInt())
        canvas.drawLine(trailStartX, trailStartY, trailEndX, trailEndY, trailPaint)
        return true
    }

    private fun expandDirty(l: Float, t: Float, r: Float, b: Float) {
        val pad = 4f * kb.density
        if (hasDirtyBounds) {
            dirtyUnion.union(l - pad, t - pad, r + pad, b + pad)
        } else {
            dirtyUnion.set(l - pad, t - pad, r + pad, b + pad)
            hasDirtyBounds = true
        }
    }

    private fun requestNextFrame() {
        val w = kb.width
        val h = kb.height
        dirtyRect.set(
            dirtyUnion.left.toInt().coerceIn(0, w),
            dirtyUnion.top.toInt().coerceIn(0, h),
            dirtyUnion.right.toInt().coerceIn(0, w),
            dirtyUnion.bottom.toInt().coerceIn(0, h),
        )
        kb.postInvalidateOnAnimation(dirtyRect.left, dirtyRect.top, dirtyRect.right, dirtyRect.bottom)
    }

    private fun lerp(from: Float, to: Float, t: Float): Float = from + (to - from) * t

    private fun withAlpha(color: Int, alpha: Int): Int = (alpha.coerceIn(0, 255) shl 24) or (color and 0x00FFFFFF)

    private fun blendColor(c0: Int, c1: Int, t: Float): Int {
        val f = t.coerceIn(0f, 1f)
        val r = ((c0 shr 16 and 0xFF) + (((c1 shr 16 and 0xFF) - (c0 shr 16 and 0xFF)) * f)).toInt()
        val g = ((c0 shr 8 and 0xFF) + (((c1 shr 8 and 0xFF) - (c0 shr 8 and 0xFF)) * f)).toInt()
        val b = ((c0 and 0xFF) + (((c1 and 0xFF) - (c0 and 0xFF)) * f)).toInt()
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    companion object {
        const val CORNER_DP = 7f
        const val SPACE_BAR_ALPHA = 120
        const val ICON_DP = 8.5f
    }
}
