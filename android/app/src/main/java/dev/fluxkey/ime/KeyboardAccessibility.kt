package dev.fluxkey.ime

import android.content.Context
import android.graphics.Rect
import android.graphics.RectF
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityNodeProvider
import kotlin.math.max

/**
 * Exposes the canvas to screen readers as a tree of virtual nodes, one per key, tab and emoji cell.
 *
 * Every entry point returns immediately while accessibility is off, so sighted typing pays nothing.
 *
 * Keys are marked as text entry keys. Lift-to-type is then the screen reader's job: it follows the
 * user's typing preference and activates the key with ACTION_CLICK. Activating keys from hover exit
 * here as well would type every character twice.
 */
internal class KeyboardAccessibility(private val kb: KeyboardCanvasView) : AccessibilityNodeProvider() {

    private val manager = kb.context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
    private var hoveredId = NONE
    private var focusedId = NONE

    private val tmpRectF = RectF()
    private val tmpRect = Rect()
    private val hostOnScreen = IntArray(2)

    private var obscureCheckedAtMs = 0L
    private var obscureCached = false

    private val isEnabled: Boolean get() = manager?.isEnabled == true
    private val isTouchExploring: Boolean get() = isEnabled && manager?.isTouchExplorationEnabled == true

    // ---- Calls from the keyboard ----

    fun onContentChanged() {
        if (!isEnabled) return
        if (focusedId != NONE && !contains(focusedId)) clearFocus(focusedId)
        sendEvent(HOST, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE)
    }

    /** A swipe opened another page of the emoji panel. */
    fun onCategoryTurned() {
        if (!isEnabled) return
        onContentChanged()
        announce(describe(GRID))
    }

    fun onModeChanged(mode: KeyboardMode) {
        if (isEnabled) announce(KeySpeech.mode(mode))
    }

    fun onShiftChanged() {
        if (!isEnabled) return
        onContentChanged()
        val shiftKey = kb.keyLayout.shiftKey
        if (shiftKey == null) {
            // The three-row layout has no shift key whose description could change.
            if (kb.shiftMode == ShiftMode.CAPS_LOCK) announce("Caps lock")
            return
        }
        sendEvent(
            keyId(shiftKey),
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.CONTENT_CHANGE_TYPE_CONTENT_DESCRIPTION,
        )
    }

    fun onSearchResults(query: String, results: List<String>) {
        if (!isEnabled) return
        onContentChanged()
        val first = results.firstOrNull()
        announce(
            when {
                query.isEmpty() -> "Search emoji"
                first == null -> "$query, no results"
                else -> "$query, first result: ${EmojiCatalog.spokenName(first)}"
            }
        )
    }

    /**
     * Speaks a HUD message, except in password fields, where it could contain what was typed.
     * [spoken] overrides the text derived from the pill; an empty string keeps it silent.
     */
    fun onHudMessage(primary: String, alt: String, spoken: String?) {
        if (!isEnabled || kb.isPasswordField) return
        val text = spoken ?: if (KeySpeech.isHudAnnounced(primary, alt)) KeySpeech.hud(primary, alt) else ""
        if (text.isNotEmpty()) announce(text)
    }

    /** How long a HUD message has to stay reachable for this user. */
    fun hudDurationMs(durationMs: Long): Long {
        if (!isEnabled) return durationMs
        val recommended = manager?.getRecommendedTimeoutMillis(
            durationMs.toInt(),
            AccessibilityManager.FLAG_CONTENT_TEXT or AccessibilityManager.FLAG_CONTENT_CONTROLS,
        )?.toLong() ?: durationMs
        return if (isTouchExploring) max(recommended, TOUCH_EXPLORATION_HUD_MS) else recommended
    }

    fun onDetached() {
        hoveredId = NONE
        focusedId = NONE
    }

    fun onHover(event: MotionEvent): Boolean {
        if (!isTouchExploring) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> setHovered(idAt(event.x, event.y))
            MotionEvent.ACTION_HOVER_EXIT -> setHovered(NONE)
            else -> return false
        }
        return true
    }

    private fun setHovered(id: Int) {
        if (id == hoveredId) return
        val previous = hoveredId
        hoveredId = id
        // Enter goes first, as framework views do, so the reader never sees a gap between two keys.
        if (id != NONE) sendEvent(id, AccessibilityEvent.TYPE_VIEW_HOVER_ENTER)
        if (previous != NONE) sendEvent(previous, AccessibilityEvent.TYPE_VIEW_HOVER_EXIT)
    }

    // ---- Which nodes exist, and where ----

    private fun childIds(): List<Int> = buildList {
        val layout = kb.keyLayout
        when {
            kb.voicePanel.isOpen -> {
                add(VOICE_CANCEL)
                add(VOICE_DONE)
            }
            kb.emojiSearch.isActive -> {
                add(SEARCH_QUERY)
                if (kb.emojiSearch.results.isNotEmpty()) add(SEARCH_LIST)
                add(SEARCH_CLOSE)
            }
            isHudReadable() -> {
                add(HUD)
                if (kb.hud.emoji != null) add(HUD_EMOJI)
            }
        }
        if (kb.voicePanel.isOpen) {
            // There are no keys.
        } else if (kb.mode == KeyboardMode.EMOJI) {
            add(TAB_SEARCH)
            for (i in layout.emojiTabRects.indices) add(TAB + i)
            add(GRID)
            for (i in layout.emojiBottomKeys.indices) add(EMOJI_BOTTOM_ROW * COLS_PER_ROW + i)
        } else {
            forEachKey { id, _ -> add(id) }
        }
        if (layout.isDocked) {
            add(GUTTER_EXPAND)
            add(GUTTER_FLIP)
        }
    }

    private fun visibleCellIds(): List<Int> {
        val panel = kb.emojiPanel
        return panel.currentList().indices.filter { panel.cellBounds(it, tmpRectF) }.map(::cellId)
    }

    private fun visibleMatchIds(): List<Int> {
        kb.emojiSearch.place()
        return kb.emojiSearch.results.indices.filter { kb.emojiSearch.itemBounds(it, tmpRectF) }.map { SEARCH_ITEM + it }
    }

    private fun contains(id: Int): Boolean = id == HOST || boundsOf(id, tmpRectF)

    private fun isHudReadable() = kb.mode != KeyboardMode.EMOJI && kb.prefs.showGhostHud && kb.hud.isVisible && !kb.isPasswordField

    /** Ids name a grid position, not a character: `123` and `ABC` share one, so focus survives the switch. */
    private inline fun forEachKey(block: (Int, KeySpec) -> Unit) {
        var row = -1
        var col = 0
        for (k in kb.keyLayout.keys) {
            if (k.row != row) {
                row = k.row
                col = 0
            }
            block(row * COLS_PER_ROW + col, k)
            col++
        }
    }

    private fun keyById(id: Int): KeySpec? {
        if (id < 0 || id >= KEY_ID_LIMIT) return null
        if (kb.mode == KeyboardMode.EMOJI) {
            return kb.keyLayout.emojiBottomKeys.getOrNull(id - EMOJI_BOTTOM_ROW * COLS_PER_ROW)
        }
        forEachKey { keyId, k -> if (keyId == id) return k }
        return null
    }

    private fun keyId(key: KeySpec): Int {
        forEachKey { id, k -> if (k === key) return id }
        return NONE
    }

    private fun cellId(index: Int) = CELL + kb.emojiPanel.categoryIndex * CELLS_PER_CATEGORY + index

    /** Index in the open emoji category, or -1 if [id] is not one of its cells. */
    private fun cellIndex(id: Int): Int {
        if (kb.mode != KeyboardMode.EMOJI || id < CELL) return -1
        val index = id - cellId(0)
        return if (index in kb.emojiPanel.currentList().indices) index else -1
    }

    /** The other skin tones and persons of the emoji in a cell. */
    private fun cellVariants(id: Int): List<String> {
        val emoji = kb.emojiPanel.currentList().getOrNull(cellIndex(id)) ?: return emptyList()
        return EmojiCatalog.variants(emoji).flatten()
    }

    private fun boundsOf(id: Int, out: RectF): Boolean {
        val layout = kb.keyLayout
        val inEmoji = kb.mode == KeyboardMode.EMOJI
        if (kb.voicePanel.isOpen != (id == VOICE_CANCEL || id == VOICE_DONE) && id != GUTTER_EXPAND && id != GUTTER_FLIP) return false
        val rect: RectF? = when (id) {
            VOICE_CANCEL, VOICE_DONE -> {
                kb.voicePanel.place()
                if (id == VOICE_DONE) kb.voicePanel.doneRect else kb.voicePanel.cancelRect
            }
            in 0 until KEY_ID_LIMIT -> keyById(id)?.rect
            GUTTER_EXPAND -> layout.oneHandExpandRect.takeIf { layout.isDocked }
            GUTTER_FLIP -> layout.oneHandFlipRect.takeIf { layout.isDocked }
            HUD, HUD_EMOJI -> if (!isHudReadable()) null else {
                kb.hud.place()
                if (id == HUD) kb.hud.rect else kb.hud.emojiRect.takeIf { kb.hud.emoji != null }
            }
            SEARCH_QUERY, SEARCH_CLOSE, SEARCH_LIST, in SEARCH_ITEM until CELL -> if (!kb.emojiSearch.isActive) null else {
                kb.emojiSearch.place()
                when (id) {
                    SEARCH_QUERY -> kb.emojiSearch.queryRect
                    SEARCH_CLOSE -> kb.emojiSearch.closeRect
                    SEARCH_LIST -> kb.emojiSearch.listRect
                    else -> return kb.emojiSearch.itemBounds(id - SEARCH_ITEM, out)
                }
            }
            TAB_SEARCH -> layout.emojiSearchTabRect.takeIf { inEmoji }
            in TAB until GRID -> if (inEmoji) layout.emojiTabRects.getOrNull(id - TAB) else null
            GRID -> {
                out.set(layout.dockLeft, kb.emojiPanel.gridTop, layout.dockRight, kb.emojiPanel.gridBottom)
                return inEmoji
            }
            else -> {
                val index = cellIndex(id)
                return index >= 0 && kb.emojiPanel.cellBounds(index, out)
            }
        }
        rect ?: return false
        out.set(rect)
        return true
    }

    private fun idAt(x: Float, y: Float): Int {
        val layout = kb.keyLayout
        if (layout.isInGutter(x)) {
            return when {
                layout.oneHandExpandRect.contains(x, y) -> GUTTER_EXPAND
                layout.oneHandFlipRect.contains(x, y) -> GUTTER_FLIP
                else -> NONE
            }
        }
        if (kb.voicePanel.isOpen) {
            return listOf(VOICE_CANCEL, VOICE_DONE).firstOrNull { boundsOf(it, tmpRectF) && tmpRectF.contains(x, y) } ?: NONE
        }
        if (kb.mode == KeyboardMode.EMOJI) {
            if (layout.emojiSearchTabRect.contains(x, y)) return TAB_SEARCH
            val tab = layout.emojiTabRects.indexOfFirst { it.contains(x, y) }
            if (tab >= 0) return TAB + tab
            val key = layout.emojiBottomKeys.indexOfFirst { it.rect.contains(x, y) }
            if (key >= 0) return EMOJI_BOTTOM_ROW * COLS_PER_ROW + key
            val cell = kb.emojiPanel.cellIndexAt(x, y)
            return if (cell in kb.emojiPanel.currentList().indices) cellId(cell) else NONE
        }
        if (y < kb.topBarPx) {
            // Above the keys nothing is under the finger, so sliding up here cancels lift-to-type.
            TOP_BAR_IDS.firstOrNull { boundsOf(it, tmpRectF) && tmpRectF.contains(x, y) }?.let { return it }
            val match = if (kb.emojiSearch.isActive) kb.emojiSearch.itemIndexAt(x, y) else -1
            return if (match in kb.emojiSearch.results.indices) SEARCH_ITEM + match else NONE
        }
        return layout.findKeyAt(x, y)?.let(::keyId) ?: NONE
    }

    // ---- Nodes ----

    override fun createAccessibilityNodeInfo(virtualViewId: Int): AccessibilityNodeInfo? {
        if (virtualViewId == HOST) return createHostNode()
        if (!boundsOf(virtualViewId, tmpRectF)) return null
        val node = obtainNode(virtualViewId)
        node.className = KEY_CLASS
        node.packageName = kb.context.packageName
        node.isEnabled = true
        node.isImportantForAccessibility = true
        tmpRectF.roundOut(tmpRect)
        @Suppress("DEPRECATION")
        node.setBoundsInParent(tmpRect)
        kb.getLocationOnScreen(hostOnScreen)
        tmpRect.offset(hostOnScreen[0], hostOnScreen[1])
        node.setBoundsInScreen(tmpRect)
        node.isVisibleToUser = kb.isShown

        val isCell = virtualViewId >= CELL
        when {
            isCell -> node.setParent(kb, GRID)
            virtualViewId >= SEARCH_ITEM -> node.setParent(kb, SEARCH_LIST)
            else -> node.setParent(kb)
        }
        node.contentDescription = describe(virtualViewId)

        if (virtualViewId == GRID) {
            describeList(node, "android.widget.GridView", kb.emojiPanel::canScroll, visibleCellIds())
            return node
        }
        if (virtualViewId == SEARCH_LIST) {
            describeList(node, "android.widget.HorizontalScrollView", kb.emojiSearch::canScroll, visibleMatchIds())
            return node
        }
        node.isFocusable = true
        node.isAccessibilityFocused = virtualViewId == focusedId
        node.addAction(
            if (virtualViewId == focusedId) {
                AccessibilityAction.ACTION_CLEAR_ACCESSIBILITY_FOCUS
            } else {
                AccessibilityAction.ACTION_ACCESSIBILITY_FOCUS
            }
        )
        if (virtualViewId == SEARCH_QUERY) {
            node.className = "android.widget.TextView"
            return node
        }
        node.isClickable = true
        node.addAction(AccessibilityAction.ACTION_CLICK)
        if (virtualViewId in TAB until GRID) node.isSelected = virtualViewId - TAB == kb.emojiPanel.categoryIndex
        val key = keyById(virtualViewId)
        if (key == null) {
            node.className = "android.widget.Button"
            if (isCell) {
                cellVariants(virtualViewId).forEachIndexed { i, form ->
                    node.addAction(AccessibilityAction(INSERT_VARIANT + i, "Insert ${EmojiCatalog.spokenName(form)}"))
                }
            }
        } else {
            node.isTextEntryKey = true
            longClickLabel(key)?.let {
                node.isLongClickable = true
                node.addAction(AccessibilityAction(AccessibilityNodeInfo.ACTION_LONG_CLICK, it))
            }
            for (action in customActions(key)) node.addAction(AccessibilityAction(action.id, action.label))
            if (key.action == KeyAction.DOT && !kb.emojiSearch.isActive && !shouldObscureKeys()) {
                kb.punctuationFan.options.forEachIndexed { i, mark ->
                    node.addAction(AccessibilityAction(INSERT_PUNCTUATION + i, "Insert ${KeySpeech.symbol(mark)}"))
                }
            }
        }
        return node
    }

    private fun createHostNode(): AccessibilityNodeInfo {
        @Suppress("DEPRECATION")
        val node = AccessibilityNodeInfo.obtain(kb)
        kb.onInitializeAccessibilityNodeInfo(node)
        node.className = "android.inputmethodservice.KeyboardView"
        // The view is clickable only to receive touches; as a node it is just the container.
        node.isClickable = false
        node.removeAction(AccessibilityAction.ACTION_CLICK)
        for (id in childIds()) node.addChild(kb, id)
        return node
    }

    private fun describeList(node: AccessibilityNodeInfo, className: String, canScroll: (Boolean) -> Boolean, children: List<Int>) {
        node.className = className
        val back = canScroll(false)
        val forward = canScroll(true)
        node.isScrollable = back || forward
        if (forward) node.addAction(AccessibilityAction.ACTION_SCROLL_FORWARD)
        if (back) node.addAction(AccessibilityAction.ACTION_SCROLL_BACKWARD)
        for (id in children) node.addChild(kb, id)
    }

    // The replacing constructor needs API 30.
    @Suppress("DEPRECATION")
    private fun obtainNode(id: Int): AccessibilityNodeInfo = AccessibilityNodeInfo.obtain(kb, id)

    private fun describe(id: Int): String = when (id) {
        in 0 until KEY_ID_LIMIT -> keyById(id)?.let(::describeKey).orEmpty()
        GUTTER_EXPAND -> "Full width keyboard"
        GUTTER_FLIP -> if (kb.prefs.oneHandedMode == 2) "Move keyboard left" else "Move keyboard right"
        VOICE_CANCEL -> "Cancel"
        VOICE_DONE -> "Done"
        HUD -> kb.hud.spokenText
        HUD_EMOJI -> "Insert ${kb.hud.emoji?.let(EmojiCatalog::spokenName)}"
        SEARCH_QUERY -> if (kb.emojiSearch.isQueryEmpty) "Search emoji" else "Searching ${kb.emojiSearch.queryText}"
        SEARCH_CLOSE -> "Close search"
        SEARCH_LIST -> "Results"
        in SEARCH_ITEM until CELL -> EmojiCatalog.spokenName(kb.emojiSearch.results[id - SEARCH_ITEM])
        TAB_SEARCH -> "Search emoji"
        in TAB until GRID -> EmojiCatalog.CATEGORIES[id - TAB].name
        GRID -> EmojiCatalog.CATEGORIES[kb.emojiPanel.categoryIndex].name
        else -> EmojiCatalog.spokenName(kb.emojiPanel.currentList()[cellIndex(id)])
    }

    private fun describeKey(k: KeySpec): String = when {
        isCharacterKey(k) && shouldObscureKeys() -> KeySpeech.OBSCURED
        kb.emojiSearch.isActive && k.action == KeyAction.ENTER -> "Insert first result"
        else -> KeySpeech.key(k, kb.shiftMode)
    }

    private fun isCharacterKey(k: KeySpec) =
        k.action == KeyAction.LETTER || k.action == KeyAction.SYMBOL || k.action == KeyAction.DOT

    /**
     * In a password field, characters are named only if the user asked for that or nobody else can
     * hear them. Checked at most once a second: a reader asks for every key in a burst.
     */
    private fun shouldObscureKeys(): Boolean {
        if (!kb.isPasswordField) return false
        val now = SystemClock.uptimeMillis()
        if (obscureCheckedAtMs == 0L || now - obscureCheckedAtMs > 1000L) {
            obscureCheckedAtMs = now
            obscureCached = !speaksPasswords() && !hasPrivateAudio()
        }
        return obscureCached
    }

    @Suppress("DEPRECATION")
    private fun speaksPasswords(): Boolean =
        Settings.Secure.getInt(kb.context.contentResolver, Settings.Secure.ACCESSIBILITY_SPEAK_PASSWORD, 0) != 0

    private fun hasPrivateAudio(): Boolean {
        val audio = kb.context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in PRIVATE_AUDIO_TYPES }
    }

    // ---- Actions ----

    /** Gestures a screen reader user cannot perform, as named actions. */
    private enum class CustomAction(val id: Int, val label: String) {
        DELETE_WORD(CUSTOM_ACTION, "Delete last word"),
        NEXT_SUGGESTION(CUSTOM_ACTION + 1, "Next suggestion"),
        UNDO(CUSTOM_ACTION + 2, "Undo or learn word"),
        CURSOR_LEFT(CUSTOM_ACTION + 3, "Move cursor left"),
        CURSOR_RIGHT(CUSTOM_ACTION + 4, "Move cursor right"),
        SPACE(CUSTOM_ACTION + 5, "Insert space"),
        DELETE(CUSTOM_ACTION + 6, "Delete character"),
        SHIFT(CUSTOM_ACTION + 7, "Shift"),
    }

    private fun customActions(k: KeySpec): List<CustomAction> = when {
        kb.emojiSearch.isActive -> emptyList()
        k.action == KeyAction.SPACE -> SPACE_ACTIONS
        k.action == KeyAction.BACKSPACE -> DELETE_ACTIONS
        // The three-row layout has no space, delete or shift key at all, only swipes.
        kb.mode == KeyboardMode.QWERTY && kb.prefs.minimal3Row -> MISSING_KEY_ACTIONS
        else -> emptyList()
    }

    private fun longClickLabel(k: KeySpec): String? = when {
        kb.emojiSearch.isActive -> null
        k.action == KeyAction.SHIFT -> "Caps lock"
        k.action == KeyAction.ENTER -> "One-handed keyboard".takeIf { kb.canToggleOneHanded }
        k.action == KeyAction.MODE_EMOJI -> "Dictate".takeIf { kb.hasVoiceKey }
        k.hint.isEmpty() -> null
        shouldObscureKeys() -> "Insert alternate character"
        else -> "Insert ${KeySpeech.symbol(k.hint)}"
    }

    override fun performAction(virtualViewId: Int, action: Int, arguments: Bundle?): Boolean {
        if (virtualViewId == HOST) return kb.performAccessibilityAction(action, arguments)
        if (!contains(virtualViewId)) return false
        return when (action) {
            AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS -> requestFocus(virtualViewId)
            AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS -> clearFocus(virtualViewId)
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> scroll(virtualViewId, forward = true)
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> scroll(virtualViewId, forward = false)
            AccessibilityNodeInfo.ACTION_CLICK -> click(virtualViewId)
            AccessibilityNodeInfo.ACTION_LONG_CLICK -> longClick(virtualViewId)
            else -> performCustom(virtualViewId, action)
        }
    }

    private fun click(id: Int): Boolean {
        if (id == GRID || id == SEARCH_LIST || id == SEARCH_QUERY) return false
        // Sent first: the click may replace the layout, and the event describes the key as it was.
        sendEvent(id, AccessibilityEvent.TYPE_VIEW_CLICKED)
        val key = keyById(id)
        when {
            key != null -> {
                kb.listener.onKeyTouchDown()
                kb.commitKey(key, key.rect.centerX(), key.rect.centerY(), SystemClock.uptimeMillis())
            }
            id == GUTTER_EXPAND -> kb.setOneHandedMode(0)
            id == GUTTER_FLIP -> kb.flipOneHandedSide()
            id == VOICE_CANCEL -> kb.listener.onVoiceCancel()
            id == VOICE_DONE -> kb.listener.onVoiceDone()
            id == HUD -> kb.listener.onHudPillTap()
            id == HUD_EMOJI -> kb.hud.tapEmoji()
            id == SEARCH_CLOSE -> kb.exitEmojiSearch()
            id in SEARCH_ITEM until CELL -> kb.pickEmojiFromSearch(kb.emojiSearch.results[id - SEARCH_ITEM])
            id == TAB_SEARCH -> kb.enterEmojiSearch()
            id in TAB until GRID -> kb.emojiPanel.selectCategory(id - TAB)
            else -> kb.emojiPanel.pick(kb.emojiPanel.currentList()[cellIndex(id)])
        }
        return true
    }

    private fun longClick(id: Int): Boolean {
        val key = keyById(id) ?: return false
        if (longClickLabel(key) == null) return false
        sendEvent(id, AccessibilityEvent.TYPE_VIEW_LONG_CLICKED)
        kb.listener.onKeyTouchDown()
        when (key.action) {
            KeyAction.SHIFT -> kb.toggleCapsLock()
            KeyAction.ENTER -> kb.toggleOneHanded()
            KeyAction.MODE_EMOJI -> kb.listener.onVoiceKey()
            else -> kb.listener.onSymbolTap(key.hint)
        }
        return true
    }

    private fun performCustom(id: Int, action: Int): Boolean {
        if (id >= CELL) {
            kb.emojiPanel.pickVariant(cellVariants(id).getOrNull(action - INSERT_VARIANT) ?: return false)
            return true
        }
        val key = keyById(id) ?: return false
        val mark = kb.punctuationFan.options.getOrNull(action - INSERT_PUNCTUATION)
        if (mark != null && key.action == KeyAction.DOT && !kb.emojiSearch.isActive) {
            kb.listener.onSymbolTap(mark)
            return true
        }
        when (customActions(key).firstOrNull { it.id == action } ?: return false) {
            CustomAction.DELETE_WORD -> kb.listener.onSwipeLeftDeleteWord()
            CustomAction.NEXT_SUGGESTION -> kb.listener.onSwipeDownCycle()
            CustomAction.UNDO -> kb.listener.onSwipeUpUndoOrLearn(null)
            CustomAction.CURSOR_LEFT -> kb.listener.onCursorScrub(-1)
            CustomAction.CURSOR_RIGHT -> kb.listener.onCursorScrub(1)
            CustomAction.SPACE -> kb.listener.onSpaceTap(SystemClock.uptimeMillis())
            CustomAction.DELETE -> kb.listener.onBackspaceTap()
            CustomAction.SHIFT -> kb.listener.onShiftTap()
        }
        return true
    }

    private fun scroll(id: Int, forward: Boolean): Boolean {
        when {
            id == GRID && kb.emojiPanel.canScroll(forward) -> kb.emojiPanel.scrollPage(forward)
            id == SEARCH_LIST && kb.emojiSearch.canScroll(forward) -> kb.emojiSearch.scrollPage(forward)
            else -> return false
        }
        sendEvent(id, AccessibilityEvent.TYPE_VIEW_SCROLLED)
        onContentChanged()
        return true
    }

    private fun requestFocus(id: Int): Boolean {
        if (!isTouchExploring || id == focusedId || id == GRID || id == SEARCH_LIST) return false
        if (focusedId != NONE) clearFocus(focusedId)
        focusedId = id
        kb.invalidate()
        sendEvent(id, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED)
        return true
    }

    private fun clearFocus(id: Int): Boolean {
        if (id != focusedId) return false
        focusedId = NONE
        kb.invalidate()
        sendEvent(id, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED)
        return true
    }

    override fun findFocus(focus: Int): AccessibilityNodeInfo? =
        if (focus == AccessibilityNodeInfo.FOCUS_ACCESSIBILITY && focusedId != NONE) {
            createAccessibilityNodeInfo(focusedId)
        } else {
            null
        }

    // ---- Events ----

    private fun announce(text: String) = send(newEvent(AccessibilityEvent.TYPE_ANNOUNCEMENT).apply { this.text.add(text) })

    private fun sendEvent(id: Int, type: Int, contentChange: Int = 0) {
        if (!isEnabled) return
        val event = newEvent(type)
        event.contentChangeTypes = contentChange
        if (id == HOST) {
            event.setSource(kb)
        } else {
            event.setSource(kb, id)
            event.className = KEY_CLASS
            if (contains(id)) event.contentDescription = describe(id)
        }
        send(event)
    }

    @Suppress("DEPRECATION")
    private fun newEvent(type: Int): AccessibilityEvent = AccessibilityEvent.obtain(type).apply {
        packageName = kb.context.packageName
        className = KeyboardCanvasView::class.java.name
        isEnabled = true
        setSource(kb)
    }

    private fun send(event: AccessibilityEvent) {
        kb.parent?.requestSendAccessibilityEvent(kb, event)
    }

    private companion object {
        const val HOST = View.NO_ID
        const val NONE = Int.MIN_VALUE

        const val COLS_PER_ROW = 32
        const val EMOJI_BOTTOM_ROW = 4
        const val KEY_ID_LIMIT = (EMOJI_BOTTOM_ROW + 1) * COLS_PER_ROW
        const val GUTTER_EXPAND = 200
        const val GUTTER_FLIP = 201
        const val VOICE_CANCEL = 202
        const val VOICE_DONE = 203
        const val HUD = 210
        const val HUD_EMOJI = 211
        const val SEARCH_QUERY = 220
        const val SEARCH_CLOSE = 221
        const val SEARCH_LIST = 222
        const val TAB_SEARCH = 250
        const val TAB = 251
        const val GRID = 300
        const val SEARCH_ITEM = 400
        const val CELL = 1000
        const val CELLS_PER_CATEGORY = 1000

        /** Custom action ids need a non-zero top byte, or they are read as built-in action flags. */
        const val CUSTOM_ACTION = 0x7F100000
        const val INSERT_PUNCTUATION = CUSTOM_ACTION + 0x100
        const val INSERT_VARIANT = CUSTOM_ACTION + 0x200

        const val KEY_CLASS = "android.inputmethodservice.Keyboard\$Key"
        const val TOUCH_EXPLORATION_HUD_MS = 8000L

        val TOP_BAR_IDS = listOf(HUD_EMOJI, HUD, SEARCH_CLOSE, SEARCH_QUERY)

        val SPACE_ACTIONS = listOf(
            CustomAction.DELETE_WORD,
            CustomAction.NEXT_SUGGESTION,
            CustomAction.UNDO,
            CustomAction.CURSOR_LEFT,
            CustomAction.CURSOR_RIGHT,
        )
        val DELETE_ACTIONS = listOf(CustomAction.DELETE_WORD, CustomAction.UNDO)
        val MISSING_KEY_ACTIONS = listOf(
            CustomAction.SPACE,
            CustomAction.DELETE,
            CustomAction.DELETE_WORD,
            CustomAction.SHIFT,
            CustomAction.NEXT_SUGGESTION,
            CustomAction.UNDO,
        )

        val PRIVATE_AUDIO_TYPES = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_HEARING_AID,
        )
    }
}
