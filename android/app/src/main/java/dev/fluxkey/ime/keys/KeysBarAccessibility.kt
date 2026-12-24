package dev.fluxkey.ime.keys

import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityNodeProvider
import dev.fluxkey.ime.EmojiCatalog
import dev.fluxkey.ime.KeySpeech

/** Shows a screen reader the words and results of the bar, and at rest the way to the keyboard. Costs nothing while there is none. */
internal class KeysBarAccessibility(private val bar: KeysBar) : AccessibilityNodeProvider() {
    private val manager = bar.context.getSystemService(AccessibilityManager::class.java)
    private var hovered = NONE
    private var focused = NONE
    private val box = RectF()
    private val bounds = Rect()
    private val onScreen = IntArray(2)

    private val isEnabled get() = manager?.isEnabled == true
    private val isTouchExploring get() = isEnabled && manager?.isTouchExplorationEnabled == true

    fun onContentChanged() {
        if (!isEnabled) return
        if (focused != NONE && !placeOf(focused)) clearFocus(focused)
        send(HOST, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE)
    }

    fun onDetached() {
        hovered = NONE
        focused = NONE
    }

    fun onHover(event: MotionEvent): Boolean {
        if (!isTouchExploring) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> hover(idAt(event.x, event.y))
            MotionEvent.ACTION_HOVER_EXIT -> hover(NONE)
            else -> return false
        }
        return true
    }

    private fun hover(id: Int) {
        if (id == hovered) return
        val before = hovered
        hovered = id
        if (id != NONE) send(id, AccessibilityEvent.TYPE_VIEW_HOVER_ENTER)
        if (before != NONE) send(before, AccessibilityEvent.TYPE_VIEW_HOVER_EXIT)
    }

    private fun idAt(x: Float, y: Float): Int {
        val target = bar.targetAt(x, y)
        return when {
            target != KeysBar.NONE -> target
            bar.form == BarForm.REST -> HOST
            else -> if (bar.typedRow(box) && box.contains(x, y)) TYPED else NONE
        }
    }

    private fun isButton(id: Int) = id >= KeysBar.RESULT || id != TYPED && bar.line.words.getOrNull(id)?.isFixed == false
    private fun classOf(id: Int) = if (isButton(id)) "android.widget.Button" else "android.widget.TextView"

    private fun placeOf(id: Int) = if (id == TYPED) bar.typedRow(box) else bar.cellOf(id, box)

    private fun nameOf(id: Int): String = when {
        id == TYPED -> bar.state?.typed.let { if (it.isNullOrEmpty() || bar.isPrivate) "Search" else "Searching $it" }
        id >= KeysBar.RESULT -> bar.state?.let { it.results.getOrNull(id - KeysBar.RESULT)?.let { r -> spokenName(r, it.typed, bar.isPrivate) } }.orEmpty()
        else -> bar.line.words.getOrNull(id)?.spoken.orEmpty()
    }

    override fun createAccessibilityNodeInfo(id: Int): AccessibilityNodeInfo? {
        if (id == HOST) return hostNode()
        if (!placeOf(id)) return null
        @Suppress("DEPRECATION")
        val node = AccessibilityNodeInfo.obtain(bar, id)
        node.packageName = bar.context.packageName
        node.className = classOf(id)
        node.contentDescription = nameOf(id)
        node.setParent(bar)
        node.isEnabled = true
        node.isImportantForAccessibility = true
        node.isVisibleToUser = bar.isShown
        box.roundOut(bounds)
        @Suppress("DEPRECATION")
        node.setBoundsInParent(bounds)
        bar.getLocationOnScreen(onScreen)
        bounds.offset(onScreen[0], onScreen[1])
        node.setBoundsInScreen(bounds)
        node.isFocusable = true
        node.isAccessibilityFocused = id == focused
        node.addAction(if (id == focused) AccessibilityAction.ACTION_CLEAR_ACCESSIBILITY_FOCUS else AccessibilityAction.ACTION_ACCESSIBILITY_FOCUS)
        node.isSelected = if (id >= KeysBar.RESULT) id - KeysBar.RESULT == bar.state?.chosen else id == bar.line.marked
        if (isButton(id)) {
            node.isClickable = true
            node.addAction(AccessibilityAction.ACTION_CLICK)
        }
        return node
    }

    private fun hostNode(): AccessibilityNodeInfo {
        @Suppress("DEPRECATION")
        val node = AccessibilityNodeInfo.obtain(bar)
        bar.onInitializeAccessibilityNodeInfo(node)
        node.className = "android.inputmethodservice.KeyboardView"
        if (bar.form == BarForm.REST) {
            node.contentDescription = "Show the keyboard"
            node.isClickable = true
            node.addAction(AccessibilityAction.ACTION_CLICK)
        } else {
            // The view is clickable only to receive touches.
            node.isClickable = false
            node.removeAction(AccessibilityAction.ACTION_CLICK)
        }
        if (bar.typedRow(box)) node.addChild(bar, TYPED)
        for (id in bar.targets()) node.addChild(bar, id)
        return node
    }

    override fun performAction(id: Int, action: Int, arguments: Bundle?): Boolean {
        if (id == HOST) {
            if (action != AccessibilityNodeInfo.ACTION_CLICK) return bar.performAccessibilityAction(action, arguments)
            if (bar.form != BarForm.REST) return false
            send(HOST, AccessibilityEvent.TYPE_VIEW_CLICKED)
            bar.onKeyboard()
            return true
        }
        if (!placeOf(id)) return false
        return when (action) {
            AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS -> focus(id)
            AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS -> clearFocus(id)
            AccessibilityNodeInfo.ACTION_CLICK -> {
                if (!isButton(id)) return false
                send(id, AccessibilityEvent.TYPE_VIEW_CLICKED)
                bar.take(id)
                true
            }
            else -> false
        }
    }

    private fun focus(id: Int): Boolean {
        if (!isTouchExploring || id == focused) return false
        if (focused != NONE) clearFocus(focused)
        focused = id
        bar.invalidate()
        send(id, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED)
        return true
    }

    private fun clearFocus(id: Int): Boolean {
        if (id != focused) return false
        focused = NONE
        bar.invalidate()
        send(id, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED)
        return true
    }

    override fun findFocus(focus: Int): AccessibilityNodeInfo? =
        if (focus == AccessibilityNodeInfo.FOCUS_ACCESSIBILITY && focused != NONE) createAccessibilityNodeInfo(focused) else null

    fun announce(text: String) {
        if (isEnabled) send(newEvent(AccessibilityEvent.TYPE_ANNOUNCEMENT).apply { this.text.add(text) })
    }

    private fun send(id: Int, type: Int, change: Int = 0) {
        if (!isEnabled) return
        val event = newEvent(type)
        event.contentChangeTypes = change
        if (id != HOST) {
            event.setSource(bar, id)
            event.className = classOf(id)
            if (placeOf(id)) event.contentDescription = nameOf(id)
        }
        send(event)
    }

    @Suppress("DEPRECATION")
    private fun newEvent(type: Int): AccessibilityEvent = AccessibilityEvent.obtain(type).apply {
        packageName = bar.context.packageName
        className = KeysBar::class.java.name
        isEnabled = true
        setSource(bar)
    }

    private fun send(event: AccessibilityEvent) {
        bar.parent?.requestSendAccessibilityEvent(bar, event)
    }

    companion object {
        private const val HOST = View.NO_ID
        private const val NONE = Int.MIN_VALUE
        private const val TYPED = 900

        /** A sign can find itself, and then it is as secret as the letters. */
        fun spokenName(result: LineResult, typed: String, isPrivate: Boolean): String =
            if (isPrivate && result.label.equals(typed, ignoreCase = true)) "What was typed" else spokenName(result)

        private fun spokenName(result: LineResult): String {
            val label = result.label
            val sign = KeySpeech.symbol(label)
            if (sign != label) return sign
            val isRead = label.any { it.isLetterOrDigit() && it.code < 0x2000 }
            // One sign has a good name in Unicode, but a letter of another alphabet and a picture made of signs do not.
            val isOne = label.codePointCount(0, label.length) == 1
            val isStrange = if (isOne) isRead && Character.UnicodeScript.of(label.codePointAt(0)) != Character.UnicodeScript.LATIN else !SignNames.isEmoji(label)
            if (isStrange) SignNames.nameOf(label)?.let { return it }
            return if (isRead) label else EmojiCatalog.spokenName(label)
        }
    }
}
