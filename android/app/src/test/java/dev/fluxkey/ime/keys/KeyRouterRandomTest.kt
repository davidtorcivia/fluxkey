package dev.fluxkey.ime.keys

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.random.Random

/** Fingers that do anything: rolls, holds, brushed keys, and a phone that loses and cancels events. */
class KeyRouterRandomTest {
    private class Down(val name: String, val isOurs: Boolean, val timeMs: Long) {
        var repeats = 0
    }

    /** [flaws]: events get lost or cancelled, and speech, line and focus change on their own. */
    private inner class Hands(seed: Int, private val flaws: Boolean, private val hasMeta: Boolean) {
        val random = Random(seed)
        val board = FakeKeyboard()
        val timer = FakeTimer()
        val router = KeyRouter(board, board, timer)
        val down = LinkedHashMap<String, Down>()
        private val lastDownMs = HashMap<String, Long>()
        private val lastUpMs = HashMap<String, Long>()
        val story = ArrayList<String>()

        /** Letters that went down, and those that came out somewhere, in their order. */
        val pressed = StringBuilder()

        private val names = Keys.letters.map { it.toString() } + List(8) { Keys.SPACE } + List(5) { Keys.SHIFT } +
            List(5) { Keys.ALT } + List(6) { Keys.SYM } + List(3) { Keys.BACK } + List(2) { Keys.ENTER } +
            listOf("left shift", "left", "recent", "back key", "tab", "volume", "fn")

        private val meta: Int
            get() = if (!hasMeta) 0 else down.keys.fold(0) { bits, name ->
                bits or when (name) {
                    Keys.SHIFT, "left shift" -> KeyEvent.META_SHIFT_ON
                    Keys.ALT -> KeyEvent.META_ALT_ON
                    Keys.SYM -> KeyEvent.META_SYM_ON
                    else -> 0
                }
            }

        private fun check(isTrue: Boolean, what: String) {
            if (!isTrue) fail("$what after\n${story.takeLast(25).joinToString("\n")}")
        }

        fun send(name: String, isDown: Boolean, repeat: Int = 0, isCancelled: Boolean = false): Boolean {
            val before = board.log.size
            val isOurs = router.onKey(Keys.event(name, isDown, timer.nowMs, repeat, meta, isCancelled))
            story += "${timer.nowMs} ${if (isDown) "down" else "up"} $name $repeat ${if (isCancelled) "cancelled " else ""}-> " +
                "$isOurs ${board.log.drop(before)} ${board.field} line=${board.isLineOpen} speaking=${board.isSpeaking}"
            return isOurs
        }

        fun step() {
            val pause = if (random.nextInt(10) == 0) random.nextLong(1500) else random.nextLong(130)
            timer.moveTo(timer.nowMs + pause)
            for ((name, key) in down.entries.toList()) {
                val isDue = timer.nowMs - key.timeMs > 60 + random.nextInt(400)
                if (!isDue) continue
                if (random.nextInt(3) == 0) {
                    check(send(name, true, ++key.repeats) == key.isOurs, "repeat unlike down")
                    continue
                }
                down.remove(name)
                lastUpMs[name] = timer.nowMs
                val isLost = flaws && random.nextInt(40) == 0
                if (!isLost) check(send(name, false, 0, flaws && random.nextInt(40) == 0) == key.isOurs, "up unlike down")
            }
            if (flaws) surprise()
            val name = names[random.nextInt(names.size)]
            if (name in down || down.size > 3) return
            // Faster is no finger.
            if (timer.nowMs - (lastDownMs[name] ?: 0) < KeyTimes.BOUNCE_AFTER_DOWN) return
            if (timer.nowMs - (lastUpMs[name] ?: 0) < KeyTimes.BOUNCE_AFTER_UP) return
            lastDownMs[name] = timer.nowMs
            down[name] = Down(name, false, timer.nowMs)
            val isOurs = send(name, true)
            down[name] = Down(name, isOurs, timer.nowMs)
            if (name.single() in 'a'..'z' && isOurs) pressed.append(name)
        }

        private fun String.single() = if (length == 1) this[0] else ' '

        private fun surprise() {
            when (random.nextInt(200)) {
                0 -> {
                    board.field = KeyFieldKind.entries.random(random)
                    router.forget()
                    if (board.isLineOpen) board.line(LineEvent.Close)
                    board.isSpeaking = false
                }
                1 -> board.isSpeaking = !board.isSpeaking
                2 -> if (board.isLineOpen) board.line(LineEvent.Close)
                3 -> router.onSwipe(Swipe.entries.random(random), timer.nowMs)
                4 -> if (board.isLineOpen && board.isLineEmpty) router.onSlide(1, 0)
            }
            if (random.nextInt(50) == 0) board.field = KeyFieldKind.TEXT
        }

        /** Whatever happened, a moment later the keys write again. */
        fun checkNothingSticks(seed: Int) {
            if (hasMeta) down.clear()
            timer.moveTo(timer.nowMs + if (hasMeta) 500 else KeyTimes.LOST + 1)
            assertEquals("seed $seed: something still waits", 0, timer.count)
            board.field = KeyFieldKind.TEXT
            if (board.isLineOpen) board.line(LineEvent.Close)
            board.isSpeaking = false
            // The first letter tells what is not down any more. A lock may stay until the word ends.
            for (name in listOf("b", Keys.SPACE, "a")) {
                timer.moveTo(timer.nowMs + 60)
                send(name, true)
                timer.moveTo(timer.nowMs + 60)
                send(name, false)
                timer.moveTo(timer.nowMs + 100)
            }
            check(board.log.takeLast(2) == listOf("space", "a"), "seed $seed: ${board.log.takeLast(3)}")
            check(board.mark == null, "a mark stays")
        }
    }

    private fun outcomes(log: List<String>) = log.count {
        it.length == 1 || it.length > 2 && it[1] == ' ' || it.startsWith("sign ") ||
            it.startsWith("line ") && it.length == 6 || it.startsWith("ctrl ") || it == "next" || it == "take back"
    }

    @Test
    fun `ups are answered as their downs and nothing sticks`() {
        repeat(100_000) { seed ->
            val hands = Hands(seed, flaws = true, hasMeta = seed % 4 != 0)
            repeat(20) { hands.step() }
            hands.checkNothingSticks(seed)
        }
    }

    @Test
    fun `no letter is lost or comes twice`() {
        var letters = 0
        repeat(20_000) { seed ->
            val hands = Hands(seed, flaws = false, hasMeta = true)
            // A command that means nothing in the line or while speaking.
            var silent = 0
            var commands = 0
            var seen = 0
            fun isElsewhere(): Boolean {
                val news = hands.board.log.drop(seen)
                seen = hands.board.log.size
                return hands.board.isSpeaking || hands.board.isLineOpen || "talk true" in news || "line Open" in news
            }
            repeat(40) {
                val wasElsewhere = isElsewhere()
                val before = hands.pressed.length
                hands.step()
                if (hands.pressed.length > before && Keys.SYM in hands.down) commands++
                if (wasElsewhere || isElsewhere()) {
                    silent += commands
                    commands = 0
                }
                if (Keys.SYM !in hands.down) commands = 0
            }
            hands.timer.moveTo(hands.timer.nowMs + 1000)
            if (isElsewhere()) silent += commands
            val missing = hands.pressed.length - outcomes(hands.board.log)
            letters += hands.pressed.length
            if (missing < 0 || missing > silent) {
                fail("seed $seed: $missing of ${hands.pressed.length} missing, $silent may be\n${hands.story.joinToString("\n")}")
            }
        }
        assertTrue("$letters", letters > 100_000)
    }

    @Test
    fun `fast typing without Sym and Alt comes out as pressed`() {
        repeat(5_000) { seed ->
            val random = Random(seed)
            val board = FakeKeyboard()
            val timer = FakeTimer()
            val router = KeyRouter(board, board, timer)
            val events = ArrayList<KeyIn>()
            val wanted = StringBuilder()
            var at = 1_000_100L
            val free = HashMap<String, Long>()
            var isShiftFree = at
            repeat(60) {
                at += 45 + random.nextLong(150)
                val name = if (random.nextInt(6) == 0) Keys.SPACE else Keys.letters.random(random).toString()
                at = maxOf(at, (free[name] ?: 0) + 20)
                val upMs = at + 40 + random.nextLong(160)
                // Shift goes down well before its letter and up after the letter went down.
                val isCapital = name != Keys.SPACE && random.nextInt(8) == 0 && at - 25 > isShiftFree
                if (isCapital) {
                    val shiftUp = at + 5 + random.nextLong(35)
                    events += Keys.event(Keys.SHIFT, true, at - 20)
                    events += Keys.event(Keys.SHIFT, false, shiftUp)
                    isShiftFree = shiftUp + 40
                }
                events += Keys.event(name, true, at)
                events += Keys.event(name, false, upMs)
                free[name] = upMs
                wanted.append(if (isCapital) name.uppercase() else name)
            }
            for (event in events.sortedBy { it.timeMs }) {
                timer.moveTo(event.timeMs)
                assertTrue(router.onKey(event))
            }
            assertEquals("seed $seed", wanted.toString(), board.text.toString())
        }
    }
}
