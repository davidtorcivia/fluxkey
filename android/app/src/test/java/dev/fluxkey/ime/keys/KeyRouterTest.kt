package dev.fluxkey.ime.keys

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyRouterTest {
    private val board = FakeKeyboard()
    private val timer = FakeTimer()
    private val router = KeyRouter(board, board, timer)

    /** Off: the phone does not say in each event which modifiers are down. */
    private var hasMeta = true
    private val held = HashSet<String>()

    private val meta: Int
        get() = if (!hasMeta) 0 else held.fold(0) { bits, name ->
            bits or when (name) {
                Keys.SHIFT, "left shift" -> KeyEvent.META_SHIFT_ON
                Keys.ALT -> KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON
                Keys.SYM -> KeyEvent.META_SYM_ON
                "fn as ctrl" -> KeyEvent.META_CTRL_ON
                else -> 0
            }
        }

    private fun pause(ms: Long) = timer.moveTo(timer.nowMs + ms)

    private fun down(name: String, after: Long = 0): Boolean {
        pause(after)
        held += name
        return router.onKey(Keys.event(name, true, timer.nowMs, meta = meta))
    }

    private fun repeat(name: String, count: Int, after: Long = 50): Boolean {
        pause(after)
        return router.onKey(Keys.event(name, true, timer.nowMs, count, meta))
    }

    private fun up(name: String, after: Long = 0, isCancelled: Boolean = false): Boolean {
        pause(after)
        held -= name
        return router.onKey(Keys.event(name, false, timer.nowMs, meta = meta, isCancelled = isCancelled))
    }

    private fun tap(name: String, after: Long = 200, hold: Long = 60): Boolean {
        val isOurs = down(name, after)
        assertEquals("up like down: $name", isOurs, up(name, hold))
        return isOurs
    }

    private fun type(text: String) = text.forEach { tap(it.toString()) }

    /** What was done since the last question. */
    private fun done() = board.log.joinToString(", ").also { board.log.clear() }

    private fun expect(what: String) = assertEquals(what, done())

    private fun openLine() {
        tap(Keys.SYM)
        expect("line Open")
    }

    private fun speak() {
        board.isSpeaking = true
    }

    // --- Letters

    @Test
    fun `a letter is written when it goes down`() {
        assertTrue(down("h"))
        expect("h")
        assertTrue(up("h", 60))
        expect("")
    }

    @Test
    fun `letters that overlap come in the order they went down`() {
        down("t"); down("h", 40); up("t", 20); down("e", 40); up("e", 10); up("h", 10)
        expect("t, h, e")
    }

    @Test
    fun `the first letter held becomes a capital, once`() {
        down("h")
        for (i in 0..5) repeat("h", i + 1, if (i == 0) 340 else 50)
        up("h", 50)
        expect("h, held capital")
    }

    @Test
    fun `a letter let go before is no capital`() {
        down("h"); up("h", 349); pause(500)
        expect("h")
    }

    @Test
    fun `only the first letter of a word, and only alone`() {
        type("h")
        down("i", 100); pause(500); up("i")
        expect("h, i")
        tap(Keys.SPACE)
        done()
        down("t"); down("h", 200); pause(500); up("t"); up("h")
        expect("t, h")
        tap(Keys.SPACE)
        done()
        down("t"); down(Keys.SHIFT, 200); pause(500); up("t"); up(Keys.SHIFT)
        expect("t")
    }

    @Test
    fun `an app that is busy does not turn a short press into a capital`() {
        down("h")
        timer.moveUnnoticed(timer.nowMs + 600)
        router.onKey(Keys.event("h", false, timer.nowMs - 500))
        timer.moveTo(timer.nowMs + 10)
        expect("h")
    }

    @Test
    fun `a timer that is faster than the news of the key takes its capital back`() {
        fun late(name: String, isDown: Boolean, downMs: Long) = router.onKey(Keys.event(name, isDown, downMs))
        down("h")
        val at = timer.nowMs
        pause(400)
        late("h", false, at + 80)
        expect("h, held capital, not held")
        late("i", true, at + 200)
        expect("i")
        tap(Keys.SPACE)
        done()
        // The next letter says so as well, even while the first one is still down.
        down("t", 200)
        val then = timer.nowMs
        pause(400)
        late("h", true, then + 120)
        late("t", false, then + 160)
        expect("t, held capital, not held, h")
        tap(Keys.SPACE)
        done()
        board.holdLetter = HoldLetter.SIGN
        down("k", 200)
        val sign = timer.nowMs
        pause(400)
        late("k", false, sign + 100)
        expect("k, held ', not held")
    }

    @Test
    fun `a letter that was held stays a capital`() {
        down("h"); pause(400)
        // It went down before the letter.
        router.onKey(Keys.event("t", false, timer.nowMs - 300))
        up("h")
        tap("i")
        expect("h, held capital, i")
    }

    @Test
    fun `holding gives the printed sign or nothing, if wanted`() {
        board.holdLetter = HoldLetter.SIGN
        type("don")
        down("k", 200); pause(400); up("k")
        expect("d, o, n, k, held '")
        board.holdLetter = HoldLetter.NOTHING
        tap(Keys.SPACE)
        down("k", 200); pause(400); up("k")
        expect("space, k")
    }

    @Test
    fun `no held capital in passwords, numbers and on other keyboards`() {
        board.field = KeyFieldKind.PASSWORD
        down("h"); pause(500); up("h")
        expect("h")
        board.field = KeyFieldKind.TEXT
        board.isWordEmpty = true
        router.onKey(Keys.event("h", true, timer.nowMs + 100).copy(isBuiltIn = false))
        pause(700)
        expect("h")
    }

    @Test
    fun `a contact that bounces does nothing`() {
        down("l"); down("l", 39); up("l", 10); down("l", 14); up("l", 60)
        expect("l")
        down("l", 15); up("l", 60)
        expect("l")
    }

    @Test
    fun `another keyboard may be faster than fingers`() {
        for (i in 0..3) router.onKey(Keys.event("l", i % 2 == 0, timer.nowMs + i).copy(isBuiltIn = false))
        expect("l, l")
    }

    @Test
    fun `a Shift that bounces is still held`() {
        down(Keys.SHIFT); up(Keys.SHIFT, 20); down(Keys.SHIFT, 5)
        down("a", 100); up("a", 50); down("b", 50); up("b", 50); up(Keys.SHIFT, 20)
        type("c")
        expect("a HELD, b HELD, c")
    }

    // --- Shift and Alt

    @Test
    fun `Shift for one letter, for a word, and off again`() {
        tap(Keys.SHIFT)
        assertEquals("SHIFT", board.mark)
        type("ab")
        assertNull(board.mark)
        expect("a NEXT_ONLY, b")
        tap(Keys.SHIFT); tap(Keys.SHIFT)
        assertEquals("SHIFT locked", board.mark)
        type("ab"); tap(Keys.SPACE); type("c")
        expect("a WHOLE_WORD, b WHOLE_WORD, space, c")
        repeat(3) { tap(Keys.SHIFT) }
        assertNull(board.mark)
        type("d")
        expect("d")
    }

    @Test
    fun `Shift held is for what is typed meanwhile`() {
        down(Keys.SHIFT); down("t", 50); up(Keys.SHIFT, 30); up("t", 30); down("h", 30)
        expect("t HELD, h")
        assertNull(board.mark)
    }

    @Test
    fun `a Shift let go late is no tap`() {
        down(Keys.SHIFT); tap("i", 50); down(Keys.SPACE, 50); up(Keys.SHIFT, 20); up(Keys.SPACE, 20); type("a")
        expect("i HELD, space, a")
    }

    @Test
    fun `Shift that overtakes Space is for the next letter`() {
        down(Keys.SHIFT); down(Keys.SPACE, 30); up(Keys.SPACE, 40); up(Keys.SHIFT, 30); type("t")
        expect("space, t NEXT_ONLY")
    }

    @Test
    fun `Shift held long or cancelled is no tap`() {
        tap(Keys.SHIFT, hold = 400); type("a")
        down(Keys.SHIFT, 100); up(Keys.SHIFT, 50, isCancelled = true); type("b")
        expect("a, b")
    }

    @Test
    fun `either Shift will do`() {
        down(Keys.SHIFT); down("left shift", 50); down("a", 50); up("a", 50); up(Keys.SHIFT, 20); down("b", 50); up("b", 50)
        up("left shift", 20); type("c")
        expect("a HELD, b HELD, c")
    }

    @Test
    fun `Alt gives the printed sign, for one key, for a word or while held`() {
        tap(Keys.ALT); type("wa")
        expect("sign 1, a")
        tap(Keys.ALT); tap(Keys.ALT); type("we"); assertEquals("ALT locked", board.mark); tap(Keys.SPACE); type("w")
        expect("sign 1, sign 2, space, w")
        down(Keys.ALT, 100); tap("d", 50); tap(Keys.SPACE, 50); tap("f", 50); up(Keys.ALT, 50); type("a")
        expect("sign 5, space, sign 6, a")
    }

    @Test
    fun `an apostrophe does not end a word in capitals`() {
        tap(Keys.SHIFT); tap(Keys.SHIFT); type("d"); tap(Keys.ALT)
        assertEquals("ALT", board.mark)
        type("k")
        assertEquals("SHIFT locked", board.mark)
        type("t")
        expect("d WHOLE_WORD, sign ', t WHOLE_WORD")
    }

    @Test
    fun `the last of two taps counts`() {
        tap(Keys.SHIFT); tap(Keys.ALT); type("w"); tap(Keys.ALT); tap(Keys.SHIFT); type("w")
        expect("sign 1, w NEXT_ONLY")
    }

    @Test
    fun `an up that got lost locks nothing`() {
        for (key in listOf(Keys.SHIFT, Keys.ALT, Keys.SYM, "fn as ctrl")) {
            down(key, 500)
            // The phone knows that it is up.
            held.clear()
            pause(500)
            type("ab")
            expect("a, b")
        }
        hasMeta = false
        for (key in listOf(Keys.SHIFT, Keys.ALT, Keys.SYM, "fn as ctrl")) {
            down(key, 500)
            pause(KeyTimes.LOST + 1)
            type("ab")
            expect("a, b")
        }
    }

    @Test
    fun `Space knows nothing of the other keys`() {
        down(Keys.ALT); tap("d", 50)
        router.onKey(Keys.event(Keys.SPACE, true, timer.nowMs + 50))
        router.onKey(Keys.event(Keys.SPACE, false, timer.nowMs + 90))
        pause(100)
        tap("f", 50)
        expect("sign 5, space, sign 6")
    }

    // --- Backspace, Enter, Space

    @Test
    fun `Backspace held takes letters, then words, at a pace one can follow`() {
        down(Keys.BACK)
        for (i in 1..8) repeat(Keys.BACK, i, if (i == 1) 400 else 50)
        assertEquals("back" + ", back again".repeat(8), done())
        for (i in 9..18) repeat(Keys.BACK, i)
        expect("delete word, delete word, delete word")
        up(Keys.BACK, 20)
    }

    @Test
    fun `Backspace takes back what the same Alt has written`() {
        down(Keys.ALT); tap("w", 60); tap("q", 60); down(Keys.BACK, 60)
        expect("sign 1, sign 0, back")
        for (i in 1..8) repeat(Keys.BACK, i, if (i == 1) 400 else 50)
        for (i in 9..10) repeat(Keys.BACK, i)
        assertEquals(List(8) { "back again" } + "delete word", board.log)
        done()
        up(Keys.BACK); tap(Keys.BACK, 60); up(Keys.ALT)
        expect("back")
        // Another Alt, and twice with one.
        down(Keys.ALT, 300); tap(Keys.BACK, 60); tap(Keys.BACK, 60); up(Keys.ALT)
        expect("delete word, delete word")
        // A tap on Alt before does not count.
        tap(Keys.ALT, 300); tap("w"); down(Keys.ALT, 300); tap(Keys.BACK, 60); up(Keys.ALT)
        expect("sign 1, delete word")
    }

    @Test
    fun `Alt and Backspace take one word`() {
        down(Keys.ALT); down(Keys.BACK, 50)
        for (i in 1..20) assertTrue(repeat(Keys.BACK, i))
        up(Keys.BACK); up(Keys.ALT)
        expect("delete word")
        type("w")
        expect("w")
    }

    @Test
    fun `an Alt that nobody holds deletes no word`() {
        type("hi"); tap(Keys.ALT); tap(Keys.BACK)
        assertNull(board.mark)
        type("w")
        expect("h, i, back, w")
        tap(Keys.ALT); tap(Keys.ALT); type("we"); tap(Keys.BACK)
        assertEquals("ALT locked", board.mark)
        type("r")
        expect("sign 1, sign 2, back, sign 3")
    }

    @Test
    fun `Enter, new line, and no second Enter`() {
        down(Keys.ENTER); repeat(Keys.ENTER, 1, 400); repeat(Keys.ENTER, 2); up(Keys.ENTER)
        expect("enter USUAL")
        down(Keys.SHIFT); tap(Keys.ENTER, 50); up(Keys.SHIFT)
        expect("enter NEW_LINE")
        tap(Keys.SHIFT); tap(Keys.ENTER); tap(Keys.ENTER)
        expect("enter NEW_LINE, enter USUAL")
        tap(Keys.SHIFT); tap(Keys.SHIFT); type("h"); tap(Keys.ENTER); type("h")
        expect("h WHOLE_WORD, enter USUAL, h")
    }

    @Test
    fun `Space held is one space`() {
        down(Keys.SPACE); repeat(Keys.SPACE, 1, 400); repeat(Keys.SPACE, 2); up(Keys.SPACE)
        expect("space")
    }

    // --- Sym held

    @Test
    fun `Sym with a letter is a command when the letter goes up`() {
        for (letter in "cxvab") {
            down(Keys.SYM, 300); down("$letter", 80)
            expect("")
            up("$letter", 60)
            expect("ctrl $letter")
            up(Keys.SYM, 60)
            expect("")
        }
    }

    @Test
    fun `or when it stays down`() {
        down(Keys.SYM); down("c", 80); pause(249)
        expect("")
        pause(1)
        expect("ctrl c")
        up("c"); up(Keys.SYM)
        expect("")
    }

    @Test
    fun `Sym does the swipes`() {
        down(Keys.SYM); tap("z", 80); tap("n"); tap(Keys.BACK); up(Keys.SYM, 50)
        expect("take back, next, delete word")
        pause(100)
        down(Keys.SYM); tap(Keys.ENTER, 100); up(Keys.SYM, 50)
        expect("enter SEND")
        type("a")
        expect("a")
    }

    @Test
    fun `several commands with one press of Sym`() {
        down(Keys.SYM)
        for (i in 1..4) repeat(Keys.SYM, i, if (i == 1) 400 else 50)
        tap("a"); tap("c"); up(Keys.SYM, 100)
        expect("ctrl a, ctrl c")
    }

    @Test
    fun `Sym let go too early after a long hold is still a command`() {
        down(Keys.SYM); down("c", 450); up(Keys.SYM, 60); up("c", 20)
        expect("ctrl c")
    }

    @Test
    fun `nothing replaces a text that is selected as a whole`() {
        down(Keys.SYM); tap("a", 80); down("c", 60); up(Keys.SYM, 50); up("c", 20)
        expect("ctrl a, ctrl c")
        down(Keys.SYM, 300); tap("v", 80); down("a", 60); up(Keys.SYM, 50); up("a", 20)
        expect("ctrl v, a")
    }

    @Test
    fun `Sym and Enter or Backspace let go in the wrong order`() {
        down(Keys.SYM); down(Keys.ENTER, 120); up(Keys.SYM, 50); up(Keys.ENTER, 20)
        expect("enter SEND")
        down(Keys.SYM, 300); down(Keys.BACK, 50); up(Keys.SYM, 50); up(Keys.BACK, 20)
        expect("delete word")
    }

    @Test
    fun `Sym and Enter send only if nobody can have meant less`() {
        down(Keys.SYM); down(Keys.ENTER, 15); up(Keys.ENTER, 45); up(Keys.SYM, 20)
        expect("enter USUAL")
        down(Keys.SYM, 1000); down(Keys.ENTER, 99); up(Keys.SYM, 30); up(Keys.ENTER, 20)
        expect("enter USUAL")
        down(Keys.ENTER, 1000); down(Keys.SYM, 10); up(Keys.ENTER, 50); up(Keys.SYM, 20)
        expect("enter USUAL")
        down("k", 1000); down(Keys.SYM, 120); up("k"); down(Keys.ENTER, 129); up(Keys.ENTER, 50); up(Keys.SYM, 20)
        expect("k, enter USUAL")
        down(Keys.SYM, 1000); tap("v", 100); down(Keys.ENTER, 100); up(Keys.ENTER, 50); up(Keys.SYM, 20)
        expect("ctrl v, enter USUAL")
        type("k"); down(Keys.SYM, 100); down(Keys.ENTER, 100); up(Keys.ENTER, 50); up(Keys.SYM, 20)
        expect("k, enter SEND")
    }

    @Test
    fun `Sym hit together with another key means nothing`() {
        for (key in listOf("m", Keys.SPACE, Keys.BACK, Keys.ENTER)) {
            val what = mapOf(Keys.SPACE to "space", Keys.ENTER to "enter USUAL")[key] ?: key
            // First Sym or the other key, and either of them up first.
            down(Keys.SYM, 1000); down(key, 49); up(key, 50); up(Keys.SYM, 10); type("a")
            down(Keys.SYM, 1000); down(key, 49); up(Keys.SYM, 50); up(key, 10); type("a")
            down(key, 1000); down(Keys.SYM, 49); up(key, 50); up(Keys.SYM, 10); type("a")
            down(key, 1000); down(Keys.SYM, 49); up(Keys.SYM, 50); up(key, 10); type("a")
            expect(List(4) { "$what, a" }.joinToString(", "))
        }
    }

    @Test
    fun `Sym in a word that comes slowly`() {
        // "to make", with Sym just before and just after the m.
        for (ms in listOf(120L, 180L, 250L)) {
            tap("o", ms); tap(Keys.SPACE, ms - 60)
            down(Keys.SYM, ms - 70); down("m", 10); up("m", 60); up(Keys.SYM, 10); tap("a", ms - 70)
            tap(Keys.SPACE, ms - 60)
            down("m", ms - 60); down(Keys.SYM, 10); up(Keys.SYM, 50); up("m", 10); tap("a", ms - 70)
            expect("o, space, m, a, space, m, a")
        }
        // Space is typing too.
        tap(Keys.SPACE, 500); down(Keys.SYM, 60); up(Keys.SYM, 50); down("a", 60); up("a", 60)
        expect("space, a")
    }

    @Test
    fun `Alt hit together with a letter means nothing`() {
        down("z"); down(Keys.ALT, 20); up("z", 60); up(Keys.ALT, 10); type("a")
        down(Keys.ALT, 500); down("z", 20); up("z", 60); up(Keys.ALT, 10); type("a")
        expect("z, a, z, a")
        down(Keys.ALT, 500); down("z", 30); up("z", 60); up(Keys.ALT, 10)
        expect("sign 7")
        // Two thumbs.
        down("z", 500); down(Keys.SHIFT, 20); up("z", 60); down("t", 20); up("t", 20); up(Keys.SHIFT, 20)
        expect("z, t HELD")
        down(Keys.SPACE, 500); down(Keys.SHIFT, 20); down("t", 20); up(Keys.SPACE, 20); up("t", 20); up(Keys.SHIFT, 20)
        expect("space, t HELD")
        down(Keys.SPACE, 500); down(Keys.ALT, 20); up(Keys.SPACE, 20); down("t", 40); up("t", 40); up(Keys.ALT, 20)
        expect("space, sign (")
    }

    @Test
    fun `a full keyboard has its keys apart`() {
        fun key(code: Int, isDown: Boolean, after: Long, plain: Char = '\u0000'): Boolean {
            pause(after)
            return router.onKey(KeyIn(code, code, isDown, 0, timer.nowMs, plain.code, 0, KeyEvent.META_ALT_RIGHT_ON, isBuiltIn = false))
        }
        key(KeyEvent.KEYCODE_ALT_RIGHT, true, 0); key(KeyEvent.KEYCODE_C, true, 30, 'c')
        key(KeyEvent.KEYCODE_C, false, 40, 'c'); key(KeyEvent.KEYCODE_ALT_RIGHT, false, 10)
        expect("ctrl c")
    }

    // --- Speaking

    @Test
    fun `speech lasts as long as Sym is held`() {
        down(Keys.SYM); down(Keys.SPACE, 80); up(Keys.SPACE, 40); pause(109)
        expect("")
        pause(1)
        expect("talk true")
        up(Keys.SYM, 2000)
        expect("talk false")
    }

    @Test
    fun `or goes on if Sym is let go soon`() {
        down(Keys.SYM); down(Keys.SPACE, 80); pause(150); up(Keys.SYM, 599); up(Keys.SPACE)
        expect("talk true")
        type("a")
        expect("talk false, a")
    }

    @Test
    fun `Sym brushed on the way to Space is a space`() {
        down(Keys.SYM); down(Keys.SPACE, 30); up(Keys.SYM, 60); up(Keys.SPACE, 20); type("a")
        expect("space, a")
    }

    @Test
    fun `each key while speaking`() {
        fun check(what: String, vararg names: String) {
            speak()
            down(names[0], 300)
            names.drop(1).forEach { down(it, 100) }
            names.reversed().forEach { up(it, 60) }
            expect(what)
            assertNull(board.mark)
            router.forget()
        }
        check("talk false, h", "h")
        check("talk false", Keys.SPACE)
        check("drop speech", Keys.BACK)
        check("drop speech", Keys.ALT, Keys.BACK)
        check("talk false", Keys.ENTER)
        check("talk false", Keys.SYM)
        check("drop speech", "back key")
        for (key in listOf("c", "z", "n", "q", Keys.BACK, Keys.ENTER)) check("", Keys.SYM, key)
        check("", Keys.SHIFT)
        check("", Keys.ALT)
        check("", Keys.SHIFT, Keys.ENTER)
        speak()
        down(Keys.SYM, 300); down(Keys.SPACE, 50); up(Keys.SPACE, 200); up(Keys.SYM, 700)
        expect("")
        assertFalse(tap("left"))
        expect("talk false")
        for (swipe in Swipe.entries) {
            speak()
            router.onSwipe(swipe, timer.nowMs)
            expect("")
        }
    }

    @Test
    fun `a key that ended speech does nothing more while it is held`() {
        for (key in listOf(Keys.BACK, Keys.SPACE, Keys.ENTER, "h")) {
            speak()
            down(key, 300)
            done()
            for (i in 1..12) repeat(key, i, if (i == 1) 400 else 50)
            up(key)
            expect("")
        }
    }

    @Test
    fun `speech that begins or ends under a key`() {
        down("h"); speak(); pause(500); up("h")
        expect("h")
        down(Keys.SYM); board.isSpeaking = false; up(Keys.SYM, 50)
        expect("")
        down(Keys.BACK, 300); speak(); repeat(Keys.BACK, 1, 400); up(Keys.BACK)
        expect("back")
    }

    // --- The line

    @Test
    fun `each key in the line`() {
        openLine()
        type("cat")
        expect("line c, line a, line t")
        down(Keys.ALT, 100); tap("j", 50); up(Keys.ALT, 50); tap(Keys.ALT); type("w")
        expect("line #, line 1")
        tap(Keys.BACK)
        expect("line Delete")
        for ((key, what) in listOf("n" to "Next", Keys.BACK to "Clear", "z" to "KeepLetters")) {
            down(Keys.SYM, 200); tap(key, 60); up(Keys.SYM, 50)
            expect("line $what")
        }
        for ((key, what) in listOf(Keys.SPACE to "Take", Keys.ENTER to "Take", Keys.SYM to "KeepLetters", Keys.BACK to "Close", "back key" to "Close")) {
            openLine()
            tap(key)
            expect("line $what")
        }
        openLine()
        for (key in listOf("c", "v", "q", Keys.ENTER)) {
            down(Keys.SYM, 200); tap(key, 100); up(Keys.SYM, 50)
        }
        down(Keys.SHIFT, 100); tap(Keys.ENTER, 50); up(Keys.SHIFT)
        expect("")
        assertFalse(tap("left"))
        expect("line Close")
    }

    @Test
    fun `swipes in the line`() {
        for ((swipe, what) in listOf(Swipe.LEFT to "Clear", Swipe.DOWN to "Next", Swipe.RIGHT to "Take", Swipe.UP to "KeepLetters")) {
            if (!board.isLineOpen) openLine()
            router.onSwipe(swipe, timer.nowMs)
            expect("line $what")
        }
    }

    @Test
    fun `Sym and Space in the line speak instead`() {
        openLine()
        down(Keys.SYM, 200); down(Keys.SPACE, 50); pause(200)
        expect("line Close, talk true")
        up(Keys.SYM, 1000)
        expect("talk false")
    }

    @Test
    fun `letters typed before Sym is up are for the line`() {
        down(Keys.SYM); down("c", 60); down("a", 60); up(Keys.SYM, 20); up("c", 20); down("t", 20); up("a", 20); up("t", 50)
        expect("line Open, line c, line a, line t")
    }

    @Test
    fun `Sym between two letters was a slip`() {
        tap("h"); down(Keys.SYM, 40); down("e", 80)
        expect("h, e")
        up(Keys.SYM, 30); up("e", 30); type("y")
        expect("y")
        // Even when it is up again by then.
        down("h", 300); down(Keys.SYM, 60); up(Keys.SYM, 40); up("h", 10); down("e", 60)
        expect("h, e")
        pause(500)
        expect("")
        // And with a space.
        down("d", 300); down(Keys.SYM, 60); down(Keys.SPACE, 40); up("d", 10); up(Keys.SYM, 20); up(Keys.SPACE, 20); type("a")
        expect("d, space, a")
        down("d", 300); down(Keys.SYM, 60); down(Keys.SPACE, 40); down("i", 80)
        expect("d, space, i")
    }

    @Test
    fun `Sym right after a letter opens the line a moment later`() {
        down("h"); down(Keys.SYM, 60); up(Keys.SYM, 40); up("h", 10)
        expect("h")
        pause(100)
        expect("line Open")
        type("a")
        expect("line a")
    }

    @Test
    fun `Backspace that closed the line leaves the text alone`() {
        openLine()
        type("a")
        done()
        down(Keys.BACK, 200)
        for (i in 1..9) repeat(Keys.BACK, i, if (i == 1) 400 else 50)
        up(Keys.BACK)
        expect("line Delete")
        down(Keys.BACK, 200)
        for (i in 1..9) repeat(Keys.BACK, i, if (i == 1) 400 else 50)
        up(Keys.BACK)
        expect("line Close")
    }

    @Test
    fun `after moving the cursor the next key is for the text`() {
        openLine()
        router.onSlide(1, 0); router.onSlide(0, -1)
        expect("cursor 1 0, cursor 0 -1")
        type("a")
        expect("line Close, a")
        openLine()
        router.onSlide(1, 0)
        done()
        down(Keys.SYM, 100); tap("v", 50); up(Keys.SYM, 50)
        expect("line Close, ctrl v")
        openLine()
        type("a")
        done()
        router.onSlide(1, 0)
        expect("")
    }

    @Test
    fun `the line that closes under Sym does not open again`() {
        openLine()
        down(Keys.SYM, 200)
        board.isLineOpen = false
        up(Keys.SYM, 60)
        expect("")
    }

    // --- Swipes

    @Test
    fun `swipes in the text`() {
        tap(Keys.SHIFT)
        for (swipe in listOf(Swipe.LEFT, Swipe.RIGHT, Swipe.DOWN, Swipe.UP)) router.onSwipe(swipe, timer.nowMs)
        assertNull(board.mark)
        expect("delete word, space, next, take back")
        for (field in listOf(KeyFieldKind.KEYS, KeyFieldKind.NONE)) {
            board.field = field
            for (swipe in Swipe.entries) router.onSwipe(swipe, timer.nowMs)
        }
        expect("")
    }

    // --- Other fields

    @Test
    fun `a terminal gets its keys as they are`() {
        board.field = KeyFieldKind.KEYS
        for (key in listOf("a", Keys.SPACE, Keys.BACK, Keys.ENTER, Keys.SHIFT, Keys.ALT, "left")) assertFalse(tap(key))
        down("h", 200); pause(500); assertFalse(up("h"))
        down(Keys.ALT); assertFalse(tap("w", 50)); up(Keys.ALT)
        expect("")
        for (letter in "czn") {
            assertTrue(down(Keys.SYM, 200)); assertTrue(tap("$letter", 60)); assertTrue(up(Keys.SYM, 50))
            expect("ctrl $letter")
        }
        openLine()
        assertTrue(tap("a")); assertTrue(tap(Keys.ALT)); assertTrue(tap("w")); assertTrue(tap(Keys.SPACE))
        expect("line a, line 1, line Take")
        assertFalse(tap("a"))
        speak()
        assertTrue(tap("a"))
        expect("talk false, a")
        // The space is written, so the letter has to go the same way.
        tap("d"); down(Keys.SYM, 40); down(Keys.SPACE, 60); assertTrue(down("i", 40))
        expect("space, i")
    }

    @Test
    fun `numbers need no Alt`() {
        board.field = KeyFieldKind.NUMBER
        type("wer"); down(Keys.ALT, 100); tap("m", 50); up(Keys.ALT)
        expect("sign 1, sign 2, sign 3, sign .")
        openLine()
        type("w")
        expect("line w")
    }

    @Test
    fun `passwords work as text`() {
        board.field = KeyFieldKind.PASSWORD
        type("a"); tap(Keys.SHIFT); type("b"); down(Keys.ALT, 100); tap(Keys.BACK, 50); up(Keys.ALT)
        expect("a, b NEXT_ONLY, delete word")
    }

    @Test
    fun `without a field every key is the app's`() {
        board.field = KeyFieldKind.NONE
        for (key in listOf("a", Keys.SPACE, Keys.BACK, Keys.ENTER, Keys.SHIFT, Keys.ALT, Keys.SYM, "back key")) assertFalse(tap(key))
        expect("")
    }

    @Test
    fun `keys that are not ours`() {
        openLine()
        for (key in listOf("recent", "fn", "volume", "red", "home")) {
            assertFalse(tap(key))
            assertFalse(endsWord(Keys.event(key, true, 0)))
        }
        expect("")
        board.isLineOpen = false
        for (key in listOf("tab", "left", "esc")) {
            assertFalse(tap(key))
            assertTrue(endsWord(Keys.event(key, true, 0)))
        }
        assertFalse(tap("back key"))
        assertFalse(endsWord(Keys.event("a", true, 0)))
        expect("")
    }

    @Test
    fun `real Ctrl and Meta are the app's`() {
        assertFalse(down("fn as ctrl")); assertFalse(tap("c", 50)); assertFalse(tap(Keys.SPACE, 50)); assertFalse(up("fn as ctrl"))
        assertTrue(endsWord(Keys.event("c", true, 0, meta = KeyEvent.META_CTRL_ON)))
        assertFalse(router.onKey(Keys.event("c", true, timer.nowMs + 500, meta = KeyEvent.META_META_ON)))
        expect("")
    }

    @Test
    fun `a key that was made Ctrl works even if the letter does not know`() {
        hasMeta = false
        assertFalse(down("fn as ctrl")); assertTrue(tap("c", 50)); up("fn as ctrl")
        type("c")
        expect("ctrl c, c")
    }

    @Test
    fun `another keyboard keeps its Shift, and its right Alt is Sym`() {
        fun key(code: Int, isDown: Boolean, meta: Int = 0, plain: Char = '\u0000', after: Long = 50): Boolean {
            pause(after)
            return router.onKey(KeyIn(code, code, isDown, 0, timer.nowMs, plain.code, 0, meta, isBuiltIn = false))
        }
        assertFalse(key(KeyEvent.KEYCODE_SHIFT_LEFT, true, KeyEvent.META_SHIFT_ON))
        assertFalse(key(KeyEvent.KEYCODE_DPAD_LEFT, true, KeyEvent.META_SHIFT_ON))
        assertTrue(key(KeyEvent.KEYCODE_A, true, KeyEvent.META_SHIFT_ON, 'a'))
        assertFalse(key(KeyEvent.KEYCODE_SHIFT_LEFT, false))
        expect("a HELD")
        assertTrue(key(KeyEvent.KEYCODE_B, true, KeyEvent.META_CAPS_LOCK_ON, 'b'))
        expect("b WHOLE_WORD")
        assertFalse(key(KeyEvent.KEYCODE_F, true, KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON, 'f'))
        val altGr = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON
        assertTrue(key(KeyEvent.KEYCODE_ALT_RIGHT, true, altGr, after = 500))
        assertTrue(key(KeyEvent.KEYCODE_C, true, altGr, 'c'))
        assertTrue(key(KeyEvent.KEYCODE_C, false, altGr, 'c'))
        assertTrue(key(KeyEvent.KEYCODE_ALT_RIGHT, false))
        expect("ctrl c")
    }

    @Test
    fun `right Alt writes what another keyboard has there`() {
        fun tap(code: Int, plain: Char, altGr: Char = '\u0000', isShift: Boolean = false, after: Long = 20): Boolean {
            pause(after)
            val meta = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON or if (isShift) KeyEvent.META_SHIFT_ON else 0
            val key = KeyIn(code, code, true, 0, timer.nowMs, plain.code, altGr.code, meta, isBuiltIn = false)
            val isOurs = router.onKey(key)
            pause(50)
            assertEquals(isOurs, router.onKey(key.copy(isDown = false, timeMs = timer.nowMs)))
            return isOurs
        }
        val alt = KeyIn(KeyEvent.KEYCODE_ALT_RIGHT, 100, true, 0, timer.nowMs, 0, 0, KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON, isBuiltIn = false)
        router.onKey(alt)
        assertTrue(tap(KeyEvent.KEYCODE_Q, 'q', '@'))
        assertTrue(tap(KeyEvent.KEYCODE_A, 'a', 'ą'))
        assertTrue(tap(KeyEvent.KEYCODE_A, 'a', 'Ą', isShift = true))
        assertTrue(tap(KeyEvent.KEYCODE_7, '7', '{'))
        // It is up late.
        assertTrue(tap(KeyEvent.KEYCODE_C, 'c'))
        router.onKey(alt.copy(isDown = false, timeMs = timer.nowMs, meta = 0))
        expect("sign @, ą, ą HELD, sign {, c")
        pause(500)
        router.onKey(alt.copy(timeMs = timer.nowMs))
        assertTrue(tap(KeyEvent.KEYCODE_C, 'c'))
        router.onKey(alt.copy(isDown = false, timeMs = timer.nowMs, meta = 0))
        expect("ctrl c")
    }

    @Test
    fun `the maker's own code for Sym`() {
        val key = Keys.event(Keys.SYM, true, timer.nowMs).copy(code = 405)
        assertTrue(router.onKey(key))
        assertTrue(router.onKey(key.copy(isDown = false, timeMs = key.timeMs + 60)))
        expect("line Open")
        // Someone made it Tab.
        assertFalse(router.onKey(key.copy(code = KeyEvent.KEYCODE_TAB, timeMs = key.timeMs + 500)))
    }

    // --- Another field

    @Test
    fun `a new field knows no old keys, but the ups keep their answer`() {
        down(Keys.SHIFT); down(Keys.BACK, 50)
        router.forget()
        done()
        assertTrue(repeat(Keys.BACK, 1, 400))
        assertTrue(repeat(Keys.SHIFT, 1))
        assertTrue(up(Keys.BACK))
        held.clear()
        type("a")
        assertTrue(up(Keys.SHIFT))
        expect("a")
        down("h", 300); router.forget(); pause(500)
        assertEquals("nothing waits any more", 0, timer.count)
        expect("h")
        down(Keys.SYM, 50); down("c", 50); router.forget(); up("c", 50); up(Keys.SYM, 50)
        expect("")
        tap(Keys.SHIFT); router.forget()
        assertNull(board.mark)
    }

    @Test
    fun `keys that went down elsewhere`() {
        assertFalse(up("a"))
        assertFalse(up(Keys.SYM))
        assertTrue(repeat(Keys.BACK, 5))
        assertTrue(up(Keys.BACK))
        assertTrue(repeat(Keys.SYM, 5))
        assertTrue(up(Keys.SYM))
        expect("")
    }

    @Test
    fun `an up is answered as its down was, whatever the field is by then`() {
        assertTrue(down("a"))
        board.field = KeyFieldKind.KEYS
        assertTrue(repeat("a", 1, 400))
        assertTrue(up("a"))
        assertFalse(down("b", 200))
        board.field = KeyFieldKind.TEXT
        assertFalse(repeat("b", 1, 400))
        assertFalse(up("b"))
        assertTrue(down("c", 200))
        board.field = KeyFieldKind.NONE
        assertTrue(up("c"))
    }
}
