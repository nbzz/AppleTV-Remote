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
 * One physical drag maps to one virtual contact. Map positions directly so
 * changing speed, reversing direction or circling cannot accumulate drift.
 */
private class PadSurface(
    private val pad: PadContact,
    private val sensitivity: Float,
    private val send: (PadAction) -> Unit,
) {
    private lateinit var last: PadAction.Touch
    private var pending: PadAction.Touch? = null

    private fun coordinate(origin: Float, delta: Float): Int {
        val travel = delta * pad.scale
        val room = if (travel > 0) 1000f - origin else origin
        if (room <= 0f || travel == 0f) return origin.roundToInt().coerceIn(0, 1000)
        // At 100% this is linear. Above 100% taper the gain towards the
        // boundary, leaving space for corrections even at high sensitivity.
        val fraction = (abs(travel) / room).coerceAtMost(1f)
        val gain = sensitivity / (1f + (sensitivity - 1f).coerceAtLeast(0f) * fraction)
        val distance = min(abs(travel), room) * gain
        return (origin + if (travel > 0) distance else -distance).roundToInt().coerceIn(0, 1000)
    }

    private fun sample(x: Float, y: Float, phase: TouchPhase, time: Long) = PadAction.Touch(
        coordinate(pad.originX, x), coordinate(pad.originY, y), phase, time,
    )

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
