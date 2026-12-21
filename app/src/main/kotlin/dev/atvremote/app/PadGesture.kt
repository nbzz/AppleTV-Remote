package dev.atvremote.app

import dev.atvremote.protocol.companion.Button
import dev.atvremote.protocol.companion.TouchPhase
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

data class PadSettings(
    val sensitivity: Float = 1f,
    val protectPlayback: Boolean = true,
)

internal sealed interface PadAction {
    data class Tap(val key: Button) : PadAction
    data class Down(val key: Button) : PadAction
    data class Up(val key: Button) : PadAction
    data class Touch(val x: Int, val y: Int, val phase: TouchPhase, val timeMs: Long) : PadAction
}

internal fun padKey(x: Float, y: Float, width: Float, height: Float): Button {
    val dx = x - width / 2
    val dy = y - height / 2
    return when {
        hypot(dx, dy) < min(width, height) * .38f -> Button.SELECT
        abs(dx) > abs(dy) -> if (dx > 0) Button.RIGHT else Button.LEFT
        else -> if (dy > 0) Button.DOWN else Button.UP
    }
}

/**
 * One finger, one decision. Distances are dp from the original down position.
 * No HID key goes out until a tap or hold wins against a drag.
 */
internal class PadGesture(
    private val key: Button,
    private val startMs: Long,
    settings: PadSettings,
    pad: PadContact,
    playing: Boolean,
    private val send: (PadAction) -> Unit,
) {
    private enum class State { PENDING, HELD, DRAG, DONE }
    private var state = State.PENDING
    private val protect = playing && settings.protectPlayback
    private val surface = PadSurface(pad, settings.sensitivity, send)
    private var tapPossible = true
    val pending get() = state == State.PENDING

    // tvOS also times the held key. Start it before the normal Android
    // deadline, preserving extra time selected in accessibility settings.
    fun holdDelay(systemMs: Long): Long {
        val base = if (key == Button.SELECT) 260L else 220L
        return minOf(systemMs, base + (systemMs - 400L).coerceAtLeast(0))
    }

    fun hold() {
        // A slow drag can still cross the threshold after the hold deadline.
        if (!pending || !tapPossible) return
        state = State.HELD
        send(PadAction.Down(key))
    }

    fun move(x: Float, y: Float, timeMs: Long) {
        if (state == State.DRAG) {
            surface.move(x, y, timeMs)
            return
        }
        if (!pending) return

        val distance = hypot(x, y)
        if (distance < 10f) return
        // A blocked seek or a drag that returns to its origin must never
        // select the focused app, even if it ends before the hold deadline.
        tapPossible = false
        val guarded = protect && abs(x) > abs(y) * 1.25f
        val threshold = if (key == Button.SELECT) 40f else 32f
        if (guarded && distance < threshold) return

        state = State.DRAG
        // For normal navigation forward the entire stroke. A protected seek
        // starts just behind the finger to avoid jumping by the guard distance.
        val skip = if (guarded) (threshold - 12f) / distance else 0f
        val elapsed = (timeMs - startMs).coerceAtLeast(0L)
        surface.begin(x * skip, y * skip, startMs + (elapsed * skip).toLong())
        surface.move(x, y, timeMs)
    }

    fun finish(timeMs: Long, cancelled: Boolean = false) {
        val previous = state
        state = State.DONE
        when (previous) {
            State.PENDING -> if (!cancelled && tapPossible) send(PadAction.Tap(key))
            State.HELD -> send(PadAction.Up(key))
            State.DRAG -> surface.end(timeMs, cancelled)
            State.DONE -> Unit
        }
    }
}

/** Actual contact and pad bounds, in dp, frozen at finger down. */
internal class PadContact(width: Float, height: Float, x: Float, y: Float) {
    // One scale for both axes keeps a circle round on a rectangular pad.
    val scale = 1000f / maxOf(width, height, 1f)
    val originX = 500f + (x - width / 2) * scale
    val originY = 500f + (y - height / 2) * scale
}

/**
 * Bound the motion sent during a drag. Consume excess travel right away:
 * a stationary finger must never have a backlog, and the first reverse
 * sample must move back, even after a very fast swipe.
 */
private class PadAxis(private val origin: Float, private val gain: Float) {
    private var previous = 0f
    private var offset = 0f

    fun position(delta: Float, limit: Float): Int {
        val input = delta.coerceIn(-origin, 1000f - origin) * gain
        val step = input - previous
        if (step != 0f) {
            // Retrace the shortened excursion proportionally on the way
            // back, so a normal loop still closes around its starting point.
            val returning = previous * input >= 0f && abs(input) < abs(previous)
            val wanted = when {
                returning -> offset * (input / previous) - offset
                previous * input < 0f -> input - offset
                else -> step
            }
            val movement = if (wanted * step > 0f) wanted.coerceIn(-limit, limit) else 0f
            offset = (offset + movement).coerceIn(-origin, 1000f - origin)
            previous = input
        }
        return (origin + offset).roundToInt()
    }
}

/** One physical drag maps to one virtual contact. */
private class PadSurface(
    private val pad: PadContact,
    sensitivity: Float,
    private val send: (PadAction) -> Unit,
) {
    private lateinit var last: PadAction.Touch
    private var pending: PadAction.Touch? = null
    private var lastInputMs = 0L
    // Keep the whole physical pad usable even at the top of the slider.
    private val gain = if (sensitivity <= 1f) .60f * sensitivity else .60f + .40f * (sensitivity - 1f)
    private val unitsPerMs = 1.4f * sensitivity.coerceAtMost(1f)
    private val horizontal = PadAxis(pad.originX, gain)
    private val vertical = PadAxis(pad.originY, gain)

    private fun sample(x: Float, y: Float, phase: TouchPhase, time: Long): PadAction.Touch {
        // A late frame or a pause does not buy a burst of extra motion.
        val elapsed = (time - lastInputMs).coerceIn(1L, 30L)
        val limit = if (phase == TouchPhase.PRESS) 1000f else elapsed * unitsPerMs
        lastInputMs = time
        return PadAction.Touch(
            horizontal.position(x * pad.scale, limit), vertical.position(y * pad.scale, limit),
            phase, time,
        )
    }

    fun begin(x: Float, y: Float, time: Long) = emit(sample(x, y, TouchPhase.PRESS, time))

    fun move(x: Float, y: Float, time: Long) {
        val next = sample(x, y, TouchPhase.HOLD, time)
        val point = pending ?: last
        if (point.x == next.x && point.y == next.y) return

        // Coalesce high-rate samples only on a continuing path. A sharp
        // corner or reversal needs its turning point, even within one frame.
        if (pending != null) {
            val dot = (point.x - last.x) * (next.x - point.x) + (point.y - last.y) * (next.y - point.y)
            if (dot <= 0) emit(point)
        }
        if (time - last.timeMs >= 8) emit(next) else pending = next
    }

    fun end(time: Long, cancelled: Boolean) {
        pending?.let { emit(it) }
        if (cancelled || time - last.timeMs >= 40) {
            emit(last.copy(phase = TouchPhase.HOLD, timeMs = time))
        }
        emit(last.copy(phase = TouchPhase.RELEASE, timeMs = time))
    }

    private fun emit(point: PadAction.Touch) {
        last = point
        pending = null
        send(point)
    }
}
