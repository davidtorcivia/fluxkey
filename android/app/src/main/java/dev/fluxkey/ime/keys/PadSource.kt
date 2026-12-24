package dev.fluxkey.ime.keys

import android.view.InputDevice
import android.view.MotionEvent

/**
 * Turns the motion on the keys into samples for [PadSwipes].
 *
 * It can arrive through two doors, `onGenericMotionEvent` and the window of the keyboard. Both may hand over
 * everything they get: what was seen before gets the same answer again, and nothing else happens.
 */
internal class PadSource(
    private val moment: KeyMoment,
    private val swipes: PadSwipes,
    /** The surface, for events that do not say where they come from. */
    private val surface: () -> InputDevice?,
    private val find: (Int) -> InputDevice? = InputDevice::getDevice,
) {
    /** The keys do report touches. On some phones a setting stops them. */
    var isSeen = false
        private set

    private var isTouching = false

    /** This touch is ours. Decided when it begins, so that nobody gets half of it. */
    private var isOurs = false
    private var hasMoreFingers = false

    private var lastAction = -1
    private var lastMs = NEVER

    private var deviceId = Int.MIN_VALUE
    private var left = 0f
    private var top = 0f
    private var width = PadLimits.WIDTH
    private var height = PadLimits.HEIGHT

    /** False if the app should have it, to scroll. */
    fun onMotion(event: MotionEvent): Boolean {
        val device = find(event.deviceId)
        val isSurface = if (device != null) {
            KeyDevice.isKeySurface(device)
        } else {
            event.isFromSource(InputDevice.SOURCE_TOUCHPAD)
        }
        if (!isSurface) return false
        val action = event.actionMasked
        if (event.eventTime < lastMs || event.eventTime == lastMs && action == lastAction) return isOurs
        isSeen = true
        measure(event, device)

        when (action) {
            MotionEvent.ACTION_DOWN -> start()
            MotionEvent.ACTION_MOVE -> if (!isTouching || event.eventTime - lastMs > PadLimits.LOST_TOUCH_MS) start()
        }
        val since = lastMs
        lastAction = action
        lastMs = event.eventTime
        if (isOurs) {
            when (action) {
                MotionEvent.ACTION_DOWN -> send(PadAction.DOWN, event)
                MotionEvent.ACTION_MOVE -> if (!hasMoreFingers) {
                    for (i in 0 until event.historySize) {
                        val timeMs = event.getHistoricalEventTime(i)
                        if (timeMs > since) send(PadAction.MOVE, event.getHistoricalX(i), event.getHistoricalY(i), timeMs)
                    }
                    send(PadAction.MOVE, event)
                }
                // The phone has gestures of its own for these.
                MotionEvent.ACTION_POINTER_DOWN -> {
                    hasMoreFingers = true
                    send(PadAction.CANCEL, event)
                }
                MotionEvent.ACTION_UP -> if (!hasMoreFingers) send(PadAction.UP, event)
                MotionEvent.ACTION_CANCEL -> send(PadAction.CANCEL, event)
            }
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) isTouching = false
        return isOurs
    }

    private fun start() {
        isTouching = true
        hasMoreFingers = false
        isOurs = when (moment.field) {
            KeyFieldKind.NONE -> false
            // There is nothing to swipe in a terminal, but much to scroll.
            KeyFieldKind.KEYS -> moment.isLineOpen
            else -> true
        }
    }

    private fun send(action: PadAction, event: MotionEvent) = send(action, event.x, event.y, event.eventTime)

    private fun send(action: PadAction, x: Float, y: Float, timeMs: Long) =
        swipes.onSample(action, (x - left) / width * PadLimits.WIDTH, (y - top) / height * PadLimits.HEIGHT, timeMs)

    /** Asks the device how large the surface is, once. */
    private fun measure(event: MotionEvent, device: InputDevice?) {
        if (event.deviceId == deviceId) return
        deviceId = event.deviceId
        val from = device ?: surface()
        fun range(axis: Int) = from?.run { getMotionRange(axis, InputDevice.SOURCE_TOUCHPAD) ?: getMotionRange(axis) }
        val across = range(MotionEvent.AXIS_X)
        val along = range(MotionEvent.AXIS_Y)
        left = across?.min ?: 0f
        top = along?.min ?: 0f
        width = across?.range?.takeIf { it > 0 } ?: PadLimits.WIDTH
        height = along?.range?.takeIf { it > 0 } ?: PadLimits.HEIGHT
    }

    private companion object {
        const val NEVER = Long.MIN_VALUE / 2
    }
}
