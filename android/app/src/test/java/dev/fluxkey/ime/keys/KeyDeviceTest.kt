package dev.fluxkey.ime.keys

import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** `InputDevice.Builder` is there, but not for apps. Its setters differ a little between versions. */
internal fun inputDevice(
    id: Int, name: String, sources: Int, isExternal: Boolean = false, isAlphabetic: Boolean = false,
    width: Float? = null, height: Float? = null, isVirtual: Boolean = false,
): InputDevice {
    val type = Class.forName("android.view.InputDevice\$Builder")
    val builder = type.getConstructor().newInstance()
    fun set(setter: String, value: Any) {
        type.methods.first { it.name == setter && it.parameterCount == 1 }.invoke(builder, value)
    }
    set("setId", id)
    set("setName", name)
    set("setDescriptor", name)
    set("setSources", sources)
    set("setExternal", isExternal)
    set("setKeyboardType", if (isAlphabetic) InputDevice.KEYBOARD_TYPE_ALPHABETIC else InputDevice.KEYBOARD_TYPE_NONE)
    // Before Android 17 the number alone says so.
    if (isVirtual && type.methods.any { it.name == "setIsVirtualDevice" }) set("setIsVirtualDevice", true)
    val range = type.methods.first { it.name == "addMotionRange" }
    width?.let { range.invoke(builder, MotionEvent.AXIS_X, sources, 0f, it, 0f, 0f, 0f) }
    height?.let { range.invoke(builder, MotionEvent.AXIS_Y, sources, 0f, it, 0f, 0f, 0f) }
    return type.getMethod("build").invoke(builder) as InputDevice
}

@RunWith(RobolectricTestRunner::class)
class KeyDeviceTest {
    private val devices = LinkedHashMap<Int, InputDevice>()

    /** What the key map of each device says for Alt. The others know letters only, and an accent. */
    private val printed = HashMap<Int, Map<Int, Char>>()
    private var lookups = 0
    private val maps = KeyMaps { id, code, meta ->
        lookups++
        val letter = code - KeyEvent.KEYCODE_A
        when {
            code == KeyEvent.KEYCODE_1 -> if (meta and KeyEvent.META_SHIFT_ON != 0) '!'.code else '1'.code
            code == KeyEvent.KEYCODE_SPACE -> ' '.code
            letter !in 0..25 -> 0
            code == KeyEvent.KEYCODE_Q && meta and KeyEvent.META_ALT_RIGHT_ON != 0 ->
                if (meta and KeyEvent.META_SHIFT_ON != 0) 'Ω'.code else '@'.code
            meta and KeyEvent.META_ALT_ON == 0 -> 'a'.code + letter
            else -> printed[id]?.get(code)?.code ?: if (code == KeyEvent.KEYCODE_C) 'ç'.code else 0
        }
    }

    /** It starts when a test first needs it, with the [devices] of that moment. */
    private val keyboard by lazy { KeyDevice(devices::get, { devices.keys.toIntArray() }, maps) }

    private fun add(device: InputDevice) {
        devices[device.id] = device
    }

    private fun event(
        code: Int, deviceId: Int = 0, scan: Int = 30, action: Int = KeyEvent.ACTION_DOWN, repeat: Int = 0, meta: Int = 0, flags: Int = 0,
    ) = KeyEvent(990, 1000, action, code, repeat, meta, deviceId, scan, flags, InputDevice.SOURCE_KEYBOARD)

    private val titan get() = inputDevice(5, "TitanKey", InputDevice.SOURCE_KEYBOARD, isAlphabetic = true)
    private val bluetooth get() = inputDevice(7, "Desk", InputDevice.SOURCE_KEYBOARD, isExternal = true, isAlphabetic = true)

    @Test
    fun `everything of the event arrives`() {
        val key = keyboard.read(event(KeyEvent.KEYCODE_E, scan = 18, repeat = 3, meta = KeyEvent.META_ALT_ON))
        assertEquals(KeyIn(KeyEvent.KEYCODE_E, 18, true, 3, 1000, 'e'.code, '2'.code, KeyEvent.META_ALT_ON), key)
        val up = keyboard.read(event(KeyEvent.KEYCODE_E, scan = 18, action = KeyEvent.ACTION_UP, flags = KeyEvent.FLAG_CANCELED))
        assertFalse(up.isDown)
        assertTrue(up.isCancelled)
    }

    @Test
    fun `keys without a device are those of the phone, with its printed signs`() {
        for (letter in Keys.letters) {
            val key = keyboard.read(event(KeyEvent.KEYCODE_A + (letter - 'a')))
            assertTrue(key.isBuiltIn)
            assertEquals(letter.code, key.plain)
            assertEquals("$letter", Keys.signOf(letter), key.alt.toChar())
        }
        assertTrue("a letter from there is proof enough", keyboard.isInUse)
    }

    @Test
    fun `signs printed on this phone win over the table`() {
        printed[5] = (0..25).associate { KeyEvent.KEYCODE_A + it to '!' + it }
        add(titan)
        assertEquals('!'.code, keyboard.read(event(KeyEvent.KEYCODE_A, deviceId = 5)).alt)
        assertEquals("the event does not name its device", '#'.code, keyboard.read(event(KeyEvent.KEYCODE_C)).alt)
    }

    @Test
    fun `without a phone's key map the keys of the phone have the table`() {
        add(titan)
        assertEquals('9'.code, keyboard.read(event(KeyEvent.KEYCODE_C, deviceId = 5)).alt)
    }

    @Test
    fun `another keyboard has its own signs`() {
        add(bluetooth)
        val key = keyboard.read(event(KeyEvent.KEYCODE_C, deviceId = 7))
        assertFalse(key.isBuiltIn)
        assertEquals('ç'.code, key.alt)
        assertEquals(0, keyboard.read(event(KeyEvent.KEYCODE_D, deviceId = 7)).alt)
        assertEquals('!'.code, keyboard.read(event(KeyEvent.KEYCODE_1, deviceId = 7, meta = KeyEvent.META_SHIFT_ON)).plain)
        assertEquals('1'.code, keyboard.read(event(KeyEvent.KEYCODE_1, deviceId = 7, meta = KeyEvent.META_ALT_ON)).plain)
    }

    @Test
    fun `keys that an app types have no scan code`() {
        assertFalse(keyboard.read(event(KeyEvent.KEYCODE_A, deviceId = KeyCharacterMap.VIRTUAL_KEYBOARD, scan = 0)).isBuiltIn)
        assertFalse(keyboard.isInUse)
        assertTrue(keyboard.read(event(KeyEvent.KEYCODE_A, deviceId = KeyCharacterMap.VIRTUAL_KEYBOARD)).isBuiltIn)
        assertTrue(keyboard.isInUse)
    }

    @Test
    fun `which keyboards are in use`() {
        add(titan)
        assertTrue(keyboard.isBuiltInThere)
        assertTrue(keyboard.isInUse)
        devices.clear()
        keyboard.devicesChanged()
        assertFalse(keyboard.isInUse)
        add(inputDevice(-1, "Virtual", InputDevice.SOURCE_KEYBOARD, isAlphabetic = true, isVirtual = true))
        add(inputDevice(2, "gpio-keys", InputDevice.SOURCE_KEYBOARD))
        add(bluetooth)
        keyboard.devicesChanged()
        assertFalse(keyboard.isBuiltInThere)
        assertFalse("not before its first letter", keyboard.isInUse)
        keyboard.read(event(KeyEvent.KEYCODE_VOLUME_UP, deviceId = 7))
        assertFalse(keyboard.isInUse)
        keyboard.read(event(KeyEvent.KEYCODE_A, deviceId = 7))
        assertTrue(keyboard.isInUse)
        keyboard.fieldClosed()
        assertFalse(keyboard.isInUse)
        keyboard.read(event(KeyEvent.KEYCODE_A, deviceId = 7))
        devices.remove(7)
        keyboard.devicesChanged()
        assertFalse("it is gone", keyboard.isInUse)
        add(titan)
        keyboard.devicesChanged()
        assertTrue("the same as at the start", keyboard.isBuiltInThere)
        assertTrue(keyboard.isBuiltInThere)
        assertTrue(keyboard.isInUse)
    }

    @Test
    fun `what comes later is not built in, whatever it says`() {
        add(inputDevice(2, "gpio-keys", InputDevice.SOURCE_KEYBOARD))
        assertFalse(keyboard.isInUse)
        add(inputDevice(9, "scrcpy", InputDevice.SOURCE_KEYBOARD, isAlphabetic = true))
        keyboard.devicesChanged()
        assertFalse(keyboard.isBuiltInThere)
        assertFalse(keyboard.isInUse)
        assertFalse(keyboard.read(event(KeyEvent.KEYCODE_A, deviceId = 9)).isBuiltIn)
        assertTrue("from its first letter on", keyboard.isInUse)
        assertFalse(keyboard.isBuiltInThere)
        devices.remove(9)
        keyboard.devicesChanged()
        assertFalse(keyboard.isInUse)
    }

    @Test
    fun `keys of an unknown device are not the phone's`() {
        assertFalse(keyboard.read(event(KeyEvent.KEYCODE_A, deviceId = 12)).isBuiltIn)
        assertFalse(keyboard.isBuiltInThere)
        keyboard.devicesChanged()
        assertFalse(keyboard.isInUse)
    }

    @Test
    fun `a letter proves the phone's keys as long as they are there`() {
        // Its type says nothing, so only a letter does.
        add(inputDevice(5, "TitanKey", InputDevice.SOURCE_KEYBOARD))
        assertFalse(keyboard.isBuiltInThere)
        keyboard.read(event(KeyEvent.KEYCODE_A, deviceId = 5))
        assertTrue(keyboard.isBuiltInThere)
        add(bluetooth)
        keyboard.devicesChanged()
        assertTrue(keyboard.isBuiltInThere)
        devices.remove(5)
        keyboard.devicesChanged()
        assertFalse(keyboard.isBuiltInThere)
        assertFalse(keyboard.isInUse)
        // The number is another keyboard's now.
        devices[5] = inputDevice(5, "Desk", InputDevice.SOURCE_KEYBOARD, isExternal = true, isAlphabetic = true)
        keyboard.devicesChanged()
        assertFalse(keyboard.read(event(KeyEvent.KEYCODE_A, deviceId = 5)).isBuiltIn)
        // Without a device there is nothing that could go.
        keyboard.read(event(KeyEvent.KEYCODE_A))
        devices.clear()
        keyboard.devicesChanged()
        assertTrue(keyboard.isBuiltInThere)
    }

    @Test
    fun `which phone feels a thumb on its keys`() {
        add(titan)
        add(inputDevice(8, "Magic", InputDevice.SOURCE_TOUCHPAD, isExternal = true))
        assertNull(keyboard.surface())
        add(inputDevice(6, "touchPad", InputDevice.SOURCE_TOUCHPAD))
        assertNotNull(keyboard.surface())
    }

    @Test
    fun `the user chooses the Sym key`() {
        keyboard.symKey = 251
        val key = keyboard.read(event(403, scan = 251))
        assertEquals(KeyEvent.KEYCODE_SYM, key.code)
        assertEquals(251, key.scan)
        keyboard.symKey = -KeyEvent.KEYCODE_ALT_LEFT
        assertEquals(KeyEvent.KEYCODE_SYM, keyboard.read(event(KeyEvent.KEYCODE_ALT_LEFT, scan = 0)).code)
    }

    @Test
    fun `the chosen Sym key is no Ctrl and no Alt any more`() {
        val ctrl = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        assertEquals(ctrl, keyboard.read(event(KeyEvent.KEYCODE_C, meta = ctrl)).meta)
        keyboard.symKey = 251
        val shift = KeyEvent.META_SHIFT_ON
        fun fn(action: Int) = keyboard.read(event(KeyEvent.KEYCODE_CTRL_LEFT, scan = 251, action = action, meta = if (action == KeyEvent.ACTION_DOWN) ctrl else 0))
        assertEquals(KeyEvent.META_SYM_ON, fn(KeyEvent.ACTION_DOWN).meta)
        assertEquals("the sensor under Space", 0, keyboard.read(event(KeyEvent.KEYCODE_SPACE)).meta)
        val key = keyboard.read(event(KeyEvent.KEYCODE_C, meta = ctrl or shift))
        assertEquals(KeyEvent.META_SYM_ON or shift, key.meta)
        assertFalse(endsWord(key))
        fn(KeyEvent.ACTION_UP)
        assertEquals("another Ctrl", ctrl, keyboard.read(event(KeyEvent.KEYCODE_C, meta = ctrl)).meta)
        fn(KeyEvent.ACTION_DOWN)
        keyboard.read(event(KeyEvent.KEYCODE_C))
        assertEquals("its up got lost", ctrl, keyboard.read(event(KeyEvent.KEYCODE_C, meta = ctrl)).meta)
    }

    @Test
    fun `the chosen Sym key does all that Sym does`() {
        keyboard.symKey = 251
        val board = FakeKeyboard()
        val timer = FakeTimer()
        val router = KeyRouter(board, board, timer)
        fun key(code: Int, scan: Int, isDown: Boolean, meta: Int) {
            val action = if (isDown) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP
            val key = keyboard.read(KeyEvent(0, timer.nowMs, action, code, 0, meta, 0, scan))
            assertTrue(router.onKey(key))
            timer.moveTo(timer.nowMs + 200)
        }
        val ctrl = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        for ((code, scan) in listOf(KeyEvent.KEYCODE_C to 46, KeyEvent.KEYCODE_Z to 44, KeyEvent.KEYCODE_SPACE to 57)) {
            key(KeyEvent.KEYCODE_CTRL_LEFT, 251, true, ctrl)
            key(code, scan, true, ctrl)
            key(code, scan, false, ctrl)
            key(KeyEvent.KEYCODE_CTRL_LEFT, 251, false, 0)
        }
        assertEquals(listOf("ctrl c", "take back", "talk true"), board.log)
    }

    @Test
    fun `right Alt of another keyboard`() {
        add(bluetooth)
        add(titan)
        val altGr = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON
        fun alt(code: Int, meta: Int, deviceId: Int = 7) = keyboard.read(event(code, deviceId, meta = meta)).alt.toChar()
        assertEquals('@', alt(KeyEvent.KEYCODE_Q, altGr))
        assertEquals('Ω', alt(KeyEvent.KEYCODE_Q, altGr or KeyEvent.META_SHIFT_ON))
        assertEquals("nothing there", '\u0000', alt(KeyEvent.KEYCODE_D, altGr))
        assertEquals("the left one does it too", '\u0000', alt(KeyEvent.KEYCODE_C, altGr))
        assertEquals('ç', alt(KeyEvent.KEYCODE_C, KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON))
        assertEquals("the Alt of the phone is a right one", '0', alt(KeyEvent.KEYCODE_Q, altGr, deviceId = 5))
        // As Sym it writes nothing.
        keyboard.symKey = 100
        keyboard.read(event(KeyEvent.KEYCODE_ALT_RIGHT, 7, scan = 100, meta = altGr))
        val key = keyboard.read(event(KeyEvent.KEYCODE_Q, 7, meta = altGr))
        assertEquals(KeyEvent.META_SYM_ON, key.meta)
        assertEquals(0, key.alt)
    }

    @Test
    fun `the key map is asked once`() {
        keyboard.read(event(KeyEvent.KEYCODE_A))
        lookups = 0
        for (letter in 0..25) keyboard.read(event(KeyEvent.KEYCODE_A + letter))
        assertEquals(0, lookups)
    }

    @Test
    fun `it works with what Android gives`() {
        val key = KeyDevice().read(event(KeyEvent.KEYCODE_G))
        assertEquals('g'.code, key.plain)
        assertEquals('/'.code, key.alt)
        assertEquals(' '.code, KeyDevice().read(event(KeyEvent.KEYCODE_SPACE)).plain)
    }
}
