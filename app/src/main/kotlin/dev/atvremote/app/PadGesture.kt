package dev.atvremote.app

import dev.atvremote.protocol.companion.Button
import dev.atvremote.protocol.companion.TouchAcceleration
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
    playing: Boolean,
    private val send: (PadAction) -> Unit,
) {
    private enum class State { PENDING, HELD, DRAG, DONE }
    private var state = State.PENDING
    private val protect = playing && settings.protectPlayback
    private val surface = PadSurface(settings.sensitivity, send)
    private var maxDistance = 0f
    val pending get() = state == State.PENDING

    // tvOS also times the held key. Start it before the normal Android
    // deadline, preserving extra time selected in accessibility settings.
    fun holdDelay(systemMs: Long): Long {
        val base = if (key == Button.SELECT) 260L else 220L
        return minOf(systemMs, base + (systemMs - 400L).coerceAtLeast(0))
    }

    fun hold() {
        // A slow drag can still cross the threshold after the hold deadline.
        if (!pending || maxDistance > 10f) return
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
        maxDistance = maxOf(maxDistance, distance)
        val elapsed = (timeMs - startMs).coerceAtLeast(1)
        val speed = distance / elapsed
        // Players such as Infuse interpret small horizontal swipes as seeks.
        val threshold = when {
            protect && abs(x) >= abs(y) -> if (key == Button.SELECT) 60f else 40f
            speed >= .5f -> 16f
            else -> 24f
        }
        if (distance < threshold) return
        state = State.DRAG
        // Spend most of the dead zone on classification. Preserve the final
        // part of the movement and its timing, including a flick ending on UP.
        val kept = (distance - threshold + 12f) / distance
        val span = (elapsed * kept).toLong().coerceAtLeast(1)
        surface.begin(x, y, kept, timeMs - span)
        surface.move(x, y, timeMs)
    }

    fun finish(timeMs: Long, cancelled: Boolean = false) {
        val previous = state
        state = State.DONE
        when (previous) {
            State.PENDING -> if (!cancelled) send(PadAction.Tap(key))
            State.HELD -> send(PadAction.Up(key))
            State.DRAG -> surface.end(timeMs, cancelled)
            State.DONE -> Unit
        }
    }
}

/** Integrates physical motion on a finite 1000-unit virtual touch surface. */
private class PadSurface(
    private val sensitivity: Float,
    private val send: (PadAction) -> Unit,
) {
    private var x = 500f
    private var y = 500f
    private var fingerX = 0f
    private var fingerY = 0f
    private var lastMs = 0L
    private var lastSentMs = 0L
    private var pending: PadAction.Touch? = null
    private var gain = 1f
    private var settleMs = 0L

    fun begin(dx: Float, dy: Float, kept: Float, time: Long) {
        // Leave space on both sides for corrections and minor diagonal noise.
        val major = maxOf(abs(dx), abs(dy))
        x -= 400f * dx / major
        y -= 400f * dy / major
        fingerX = dx * (1f - kept)
        fingerY = dy * (1f - kept)
        lastMs = time
        emit(TouchPhase.PRESS, time)
    }

    fun move(fx: Float, fy: Float, time: Long) {
        val dt = (time - lastMs).coerceAtLeast(1)
        val dx = fx - fingerX
        val dy = fy - fingerY
        if (dx == 0f && dy == 0f) return
        val speed = hypot(dx, dy) * 1000f / (300f * dt)
        val target = TouchAcceleration.gain(speed)
        gain += (target - gain) * (dt / (dt + 16f))
        val scale = sensitivity * gain * (1000f / 300f)
        val start = lastMs
        lastMs = time
        fingerX = fx
        fingerY = fy

        // Split at each edge. Finish the current stroke and re-place the
        // finger at the opposite edge, preserving the unconsumed distance.
        var leftX = dx * scale
        var leftY = dy * scale
        var remaining = 1f
        repeat(16) {
            val tx = fraction(x, leftX)
            val ty = fraction(y, leftY)
            val part = min(tx, ty).coerceIn(0f, 1f)
            x = (x + leftX * part).coerceIn(0f, 1000f)
            y = (y + leftY * part).coerceIn(0f, 1000f)
            if (part >= 1f) {
                // Coalesce high refresh rate samples, retaining the last one.
                pending = sample(TouchPhase.HOLD, time)
                if (time - lastSentMs >= 10) flush()
                return
            }
            remaining *= 1f - part
            val edgeTime = start + (dt * (1f - remaining)).toLong()
            pending = null
            emit(TouchPhase.HOLD, edgeTime)
            // End each synthetic stroke at rest to avoid an unintended
            // fling halfway through a long drag.
            settle(edgeTime)
            emit(TouchPhase.RELEASE, edgeTime)
            if (tx <= ty) x = if (leftX > 0) 0f else 1000f
            if (ty <= tx) y = if (leftY > 0) 0f else 1000f
            emit(TouchPhase.PRESS, edgeTime)
            leftX *= 1f - part
            leftY *= 1f - part
        }
    }

    private fun fraction(pos: Float, delta: Float) = when {
        delta > 0 -> (1000f - pos) / delta
        delta < 0 -> -pos / delta
        else -> Float.POSITIVE_INFINITY
    }

    fun end(time: Long, cancelled: Boolean) {
        flush()
        if (cancelled) settle(time)
        else if (time - lastSentMs >= 40) emit(TouchPhase.HOLD, time)
        emit(TouchPhase.RELEASE, time)
    }

    private fun settle(time: Long) {
        settleMs += 12
        emit(TouchPhase.HOLD, time)
    }

    private fun sample(phase: TouchPhase, time: Long) =
        PadAction.Touch(x.roundToInt(), y.roundToInt(), phase, time + settleMs)

    private fun emit(phase: TouchPhase, time: Long) {
        lastSentMs = time
        send(sample(phase, time))
    }

    private fun flush() {
        pending?.let {
            lastSentMs = it.timeMs - settleMs
            send(it)
            pending = null
        }
    }
}
