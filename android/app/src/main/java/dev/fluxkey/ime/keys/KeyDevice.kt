package dev.fluxkey.ime.keys

import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent

/** The character of a key with these `META_*`, 0 if there is none. */
internal fun interface KeyMaps {
    fun charOf(deviceId: Int, code: Int, meta: Int): Int
}

/**
 * Knows the keyboards of this phone and turns their events into [KeyIn].
 *
 * The configuration says "no keyboard" now and then while someone types, so nothing here asks it.
 */
internal class KeyDevice(
    private val find: (Int) -> InputDevice? = InputDevice::getDevice,
    private val ids: () -> IntArray = InputDevice::getDeviceIds,
    private val maps: KeyMaps = KeyMaps(::charFromPhone),
) {
    /** What one keyboard writes, for A to Z. */
    private class Letters(val isBuiltIn: Boolean, val plain: IntArray, val alt: IntArray)

    private val known = HashMap<Int, Letters>()
    private var hasBuiltIn: Boolean? = null

    /** The device that a letter came from which only the phone itself can have sent. */
    private var provenBy: Int? = null
    private var externalInUse: Int? = null

    /** What says it is built in, but came only later, is another app's. */
    private val ownDevices = devices().filter { !it.isExternal }.map { it.descriptor }.toSet()

    /** [KeyIn.id] of the key that the user made Sym, 0 if none. */
    var symKey = 0

    /** While that key is down: what the phone calls it. 0 otherwise. */
    private var symCode = 0

    /** The keyboard of the phone itself, without a key pressed. */
    val isBuiltInThere: Boolean
        get() = provenBy != null || hasBuiltIn ?: (builtIn() != null).also { hasBuiltIn = it }

    /** The user wants the glass, until they press a letter again. */
    var hasGivenWay = false
        private set

    /** Real keys take the place of the glass. Another keyboard counts from its first letter. */
    val isInUse: Boolean get() = !hasGivenWay && (isBuiltInThere || externalInUse != null)

    /** The keys can feel a thumb. Whether they tell us is another matter: see [PadSource.isSeen]. */
    fun surface(): InputDevice? = devices().firstOrNull(::isKeySurface)

    fun read(event: KeyEvent): KeyIn {
        val letters = lettersOf(event)
        val index = event.keyCode - KeyEvent.KEYCODE_A
        val isLetter = index in 0..25
        val meta = metaOf(event)
        if (isLetter && event.action == KeyEvent.ACTION_DOWN) {
            if (letters.isBuiltIn) {
                provenBy = event.deviceId
                hasGivenWay = false
            } else if (event.deviceId != KeyCharacterMap.VIRTUAL_KEYBOARD) {
                externalInUse = event.deviceId
                hasGivenWay = false
            }
        }
        val key = KeyIn(
            code = event.keyCode,
            scan = event.scanCode,
            isDown = event.action == KeyEvent.ACTION_DOWN,
            repeat = event.repeatCount,
            timeMs = event.eventTime,
            // Nothing else can say what Shift makes of a digit.
            plain = if (isLetter) letters.plain[index] else charOf(event, meta and SHIFTS),
            alt = when {
                !letters.isBuiltIn && meta and KeyEvent.META_ALT_RIGHT_ON != 0 -> altGrOf(event, meta and SHIFTS)
                isLetter -> letters.alt[index]
                else -> charOf(event, KeyEvent.META_ALT_ON)
            },
            meta = meta,
            isCancelled = event.isCanceled,
            isBuiltIn = letters.isBuiltIn,
        )
        return if (isSymKey(event)) key.copy(code = KeyEvent.KEYCODE_SYM, plain = 0, alt = 0) else key
    }

    private fun isSymKey(event: KeyEvent) =
        symKey != 0 && symKey == if (event.scanCode != 0) event.scanCode else -event.keyCode

    /** The key that the user made Sym can be Ctrl or Alt for the phone. The other keys must not take it for that. */
    private fun metaOf(event: KeyEvent): Int {
        if (isSymKey(event)) symCode = if (event.action == KeyEvent.ACTION_DOWN) event.keyCode else 0
        val bits = when (symCode) {
            KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT -> KeyEvent.META_CTRL_MASK
            KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT -> KeyEvent.META_ALT_MASK
            KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT -> KeyEvent.META_SHIFT_MASK
            KeyEvent.KEYCODE_META_LEFT, KeyEvent.KEYCODE_META_RIGHT -> KeyEvent.META_META_MASK
            else -> 0
        }
        val meta = event.metaState
        if (meta and bits != 0) return meta and bits.inv() or KeyEvent.META_SYM_ON
        // Its up got lost. Space sits on the fingerprint sensor, which knows nothing of the other keys.
        if (!isSymKey(event) && event.keyCode != KeyEvent.KEYCODE_SPACE) symCode = 0
        return meta
    }

    /** What only the right Alt writes. A sign that comes with either Alt is one for the left. */
    private fun altGrOf(event: KeyEvent, shift: Int): Int {
        val char = charOf(event, shift or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON)
        return if (char == charOf(event, shift or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON)) 0 else char
    }

    /** A keyboard came, went or got another layout. */
    fun devicesChanged() {
        known.clear()
        hasBuiltIn = null
        if (externalInUse?.let(find) == null) externalInUse = null
        if (provenBy?.let(::isOwn) == false && builtIn() == null) provenBy = null
    }

    /** The keys of the phone often come without a device. */
    private fun isOwn(id: Int) = id <= 0 || find(id)?.let(::isOwn) == true
    private fun isOwn(device: InputDevice) = !device.isExternal && device.descriptor in ownDevices

    fun giveWay() {
        externalInUse = null
        hasGivenWay = true
    }

    /** The user wants the keys again. */
    fun comeBack() {
        hasGivenWay = false
    }

    fun fieldClosed() {
        externalInUse = null
    }

    private fun devices() = ids().asSequence().mapNotNull(find)

    private fun builtIn() = devices().firstOrNull {
        !it.isVirtual && isOwn(it) && it.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC
    }

    private fun charOf(event: KeyEvent, meta: Int) = maps.charOf(event.deviceId, event.keyCode, meta).coerceAtLeast(0)

    private fun lettersOf(event: KeyEvent): Letters {
        val id = event.deviceId
        // The same number stands for typing apps and, on some phones, for keys that a system app sends on.
        val isFromApp = id == KeyCharacterMap.VIRTUAL_KEYBOARD && event.scanCode == 0
        return known.getOrPut(if (isFromApp) Int.MIN_VALUE else id) { lettersOf(id, !isFromApp && isOwn(id)) }
    }

    private fun lettersOf(id: Int, isBuiltIn: Boolean): Letters {
        fun row(device: Int, meta: Int) = IntArray(26) { maps.charOf(device, KeyEvent.KEYCODE_A + it, meta).coerceAtLeast(0) }

        val plain = row(id, 0)
        for (i in plain.indices) if (plain[i] <= ' '.code) plain[i] = 'a'.code + i
        var alt = row(id, KeyEvent.META_ALT_ON)
        // Keys often come without their device. Then the map is a general one, with accents and no digits.
        if (isBuiltIn && !isPrinted(alt)) {
            alt = builtIn()?.let { row(it.id, KeyEvent.META_ALT_ON) }?.takeIf(::isPrinted) ?: ELITE
        }
        return Letters(isBuiltIn, plain, alt)
    }

    /** Signs and digits on most letters, as on a phone. */
    private fun isPrinted(alt: IntArray) = alt.count { it in '!'.code..'~'.code && !it.toChar().isLetter() } >= 13

    internal companion object {
        /** Printed on the Titan 2 Elite, A to Z. */
        private val ELITE = IntArray(26).also { signs ->
            val printed = "Q0 W1 E2 R3 T( Y) U_ I- O+ P@ A* S4 D5 F6 G/ H: J# K' L\" Z7 X8 C9 V? B! N, M."
            for (key in printed.split(' ')) signs[key[0] - 'A'] = key[1].code
        }

        /** The surface of the keys is a device of its own. */
        fun isKeySurface(device: InputDevice) = device.name == "touchPad" ||
            !device.isExternal && !device.isVirtual && device.supportsSource(InputDevice.SOURCE_TOUCHPAD)
    }
}

private const val SHIFTS = KeyEvent.META_SHIFT_MASK or KeyEvent.META_NUM_LOCK_ON

private fun charFromPhone(deviceId: Int, code: Int, meta: Int): Int {
    val char = try {
        KeyCharacterMap.load(deviceId).get(code, meta)
    } catch (_: KeyCharacterMap.UnavailableException) {
        0
    }
    // An accent that waits for its letter.
    return if (char and KeyCharacterMap.COMBINING_ACCENT != 0) 0 else char
}
