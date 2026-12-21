package dev.atvremote.app

import dev.atvremote.app.PadAction.*
import dev.atvremote.protocol.companion.Button
import dev.atvremote.protocol.companion.TouchPhase.*
import org.junit.Assert.*
import org.junit.Test

class PadGestureTest {
    private val sent = mutableListOf<PadAction>()

    private fun start(
        key: Button = Button.SELECT,
        playback: Boolean = false,
        settings: PadSettings = PadSettings(),
    ) = PadGesture(key, 0, settings, playback, sent::add)

    private fun touches(): List<Touch> {
        val samples = sent.map { it as Touch }
        var pressed = false
        var lastTime = 0L
        for (s in samples) {
            assertTrue(s.x in 0..1000 && s.y in 0..1000)
            assertTrue(s.timeMs >= lastTime)
            lastTime = s.timeMs
            when (s.phase) {
                PRESS -> { assertFalse(pressed); pressed = true }
                RELEASE -> { assertTrue(pressed); pressed = false }
                HOLD -> assertTrue(pressed)
                CLICK -> fail("A swipe must not synthesize a click")
            }
        }
        assertFalse(pressed)
        return samples
    }

    @Test fun tapZonesFollowActualPadDimensions() {
        assertEquals(Button.SELECT, padKey(200f, 100f, 400f, 200f))
        assertEquals(Button.UP, padKey(200f, 10f, 400f, 200f))
        assertEquals(Button.DOWN, padKey(200f, 190f, 400f, 200f))
        assertEquals(Button.LEFT, padKey(40f, 100f, 400f, 200f))
        assertEquals(Button.RIGHT, padKey(360f, 100f, 400f, 200f))
        assertEquals(Button.SELECT, padKey(200f, 10f, 400f, 60f))
    }

    @Test fun smallDriftPreservesTheOriginalTapTarget() {
        for (key in listOf(Button.SELECT, Button.UP, Button.DOWN, Button.LEFT, Button.RIGHT)) {
            val g = start(key)
            g.move(7f, 5f, 20)
            g.move(-4f, -6f, 55)
            assertTrue(sent.isEmpty())
            g.finish(75)
            assertEquals(listOf(Tap(key)), sent)
            sent.clear()
        }
    }

    @Test fun swipingRightFromLeftRimNeverSendsLeft() {
        val g = start(Button.LEFT)
        g.move(18f, 0f, 25)
        assertTrue(sent.first() is Touch)
        g.move(60f, 0f, 80)
        g.finish(85)
        val stream = touches()
        assertTrue(stream.last().x > stream.first().x)
        assertEquals(1, stream.count { it.phase == PRESS })
    }

    @Test fun flickEndingOnUpStillMoves() {
        val g = start()
        g.move(18f, 0f, 16)
        g.finish(16)
        val samples = touches()
        assertEquals(listOf(PRESS, HOLD, RELEASE), samples.map { it.phase })
        assertEquals(samples[1].x, samples[2].x)
        assertTrue(samples[1].x > samples[0].x)
    }

    @Test fun playbackProtectsHorizontalTapsWithoutSlowingVerticalNavigation() {
        val g = start(playback = true)
        g.move(38f, 2f, 60)
        g.finish(65)
        assertEquals(listOf(Tap(Button.SELECT)), sent)
        sent.clear()
        val vertical = start(playback = true)
        vertical.move(1f, -19f, 30)
        vertical.finish(35)
        assertTrue(touches().last().y < touches().first().y)
    }

    @Test fun playbackGateDoesNotDumpTheEntireDeadZoneIntoFirstMove() {
        val g = start(playback = true)
        g.move(58f, 0f, 90)
        assertTrue(sent.isEmpty())
        g.move(61f, 0f, 100)
        g.finish(100)
        val samples = touches()
        assertTrue(samples.last().x - samples.first().x in 30..90)
        assertTrue(samples.first().timeMs > 0)
    }

    @Test fun optionalGuardAndSensitivityAreRespected() {
        fun travel(sensitivity: Float): Int {
            sent.clear()
            val g = start(playback = true, settings = PadSettings(sensitivity, protectPlayback = false))
            g.move(28f, 0f, 65)
            g.finish(70)
            val samples = touches()
            return samples.last().x - samples.first().x
        }
        assertTrue(travel(1.5f) > travel(.7f))
    }

    @Test fun holdsStartEarlierButRespectAnExtendedAccessibilityTimeout() {
        assertEquals(260L, start().holdDelay(400))
        assertEquals(220L, start(Button.RIGHT).holdDelay(400))
        assertEquals(860L, start().holdDelay(1000))
    }

    @Test fun longPressDoesNotBecomeSwipeOrSecondTap() {
        for (key in listOf(Button.SELECT, Button.RIGHT)) {
            val g = start(key)
            g.hold()
            g.move(150f, 0f, 700)
            g.finish(800)
            g.finish(800, cancelled = true)
            assertEquals(listOf(Down(key), Up(key)), sent)
            sent.clear()
        }
    }

    @Test fun slowDeliberateMovementCanContinuePastLongPressDeadline() {
        val g = start()
        g.move(14f, 0f, 350)
        g.hold()
        assertTrue(sent.isEmpty())
        g.move(26f, 0f, 600)
        g.finish(650)
        assertTrue(touches().isNotEmpty())
    }

    @Test fun cancelDoesNotTapAndAlwaysReleasesAnActiveGesture() {
        start().finish(20, cancelled = true)
        assertTrue(sent.isEmpty())
        val held = start(Button.UP)
        held.hold()
        held.finish(500, cancelled = true)
        assertEquals(listOf(Down(Button.UP), Up(Button.UP)), sent)
        sent.clear()
        val g = start()
        g.move(0f, 40f, 50)
        g.finish(55, cancelled = true)
        assertEquals(RELEASE, touches().last().phase)
    }

    @Test fun continuousDragCrossesMultipleEdgesInAllDirections() {
        for ((x, y) in listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1, 1 to 1, -1 to 1)) {
            sent.clear()
            val g = start()
            for (i in 1..100) g.move(x * i * 6f, y * i * 6f, i * 10L)
            g.finish(1001)
            val stream = touches()
            assertTrue(stream.count { it.phase == PRESS } >= 3)
            for ((i, sample) in stream.dropLast(1).withIndex()) {
                if (sample.phase != RELEASE) continue
                assertEquals(stream[i - 2].x, stream[i - 1].x)
                assertEquals(stream[i - 2].y, stream[i - 1].y)
                assertTrue(stream[i - 1].timeMs - stream[i - 2].timeMs >= 12)
            }
            val travel = stream.zipWithNext().filter { it.second.phase == HOLD }
                .sumOf { (a, b) -> (b.x - a.x) * x + (b.y - a.y) * y }
            assertTrue(travel > 1800)
        }
    }

    @Test fun refreshRateDoesNotChangeSteadyDragTravelSignificantly() {
        val distances = listOf(60, 90, 120, 144).map { hz ->
            sent.clear()
            val g = start()
            for (frame in 1..hz) {
                val t = frame * 1000L / hz
                g.move(.6f * t, 0f, t)
            }
            g.finish(1000)
            touches().zipWithNext().filter { it.second.phase == HOLD }
                .sumOf { (a, b) -> b.x - a.x }
        }
        assertTrue(distances.toString(), distances.max() < distances.min() * 1.04)
    }

    @Test fun aReversalAfterAWrapCanGoBackAcrossTheEdge() {
        val g = start()
        for (i in 1..75) g.move(i * 5f, 0f, i * 10L)
        for (i in 76..150) g.move((150 - i) * 5f, 0f, i * 10L)
        g.finish(1510)
        val steps = touches().zipWithNext().filter { it.second.phase == HOLD }
            .map { (a, b) -> b.x - a.x }
        assertTrue(steps.filter { it > 0 }.sum() > 1000)
        assertTrue(steps.filter { it < 0 }.sum() < -1000)
    }

    @Test fun highRefreshSamplesKeepLastPositionAndInputTime() {
        val g = start()
        g.move(20f, 0f, 20)
        g.move(26f, 0f, 22)
        g.move(31f, 0f, 24)
        g.finish(25)
        val stream = touches()
        val last = stream.last { it.phase == HOLD }
        assertEquals(24L, last.timeMs)
        assertEquals(last.x, stream.last().x)
        assertTrue(stream.count { it.phase == HOLD } < 3)
    }
}
