package dev.atvremote.app

import dev.atvremote.app.PadAction.*
import dev.atvremote.protocol.companion.Button
import dev.atvremote.protocol.companion.TouchPhase.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class PadGestureTest {
    private val sent = mutableListOf<PadAction>()

    private fun start(
        key: Button = Button.SELECT,
        playback: Boolean = false,
        settings: PadSettings = PadSettings(),
        contact: PadContact = PadContact(300f, 300f, 150f, 150f),
    ) = PadGesture(key, 0, settings, contact, playback, sent::add)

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
        val g = start(Button.LEFT, contact = PadContact(300f, 300f, 15f, 150f))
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

    @Test fun protectedSwipeDoesNotSeekTapOrHoldAndVerticalStillWorks() {
        val g = start(playback = true)
        g.move(38f, 2f, 60)
        g.move(2f, 0f, 120)
        g.hold()
        g.finish(400)
        assertTrue(sent.isEmpty())
        sent.clear()
        val vertical = start(playback = true)
        vertical.move(1f, -19f, 30)
        vertical.finish(35)
        assertTrue(touches().last().y < touches().first().y)
    }

    @Test fun playbackGateDoesNotDumpTheEntireDeadZoneIntoFirstMove() {
        val g = start(playback = true)
        g.move(38f, 0f, 90)
        assertTrue(sent.isEmpty())
        g.move(41f, 0f, 100)
        g.finish(100)
        val samples = touches()
        assertTrue(samples.last().x - samples.first().x in 15..32)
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
        g.move(14f, 0f, 200)
        g.hold()
        assertTrue(sent.first() is Touch)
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

    @Test fun threeCirclesStayInOneStrokeAndReturnToStart() {
        for (direction in listOf(-1, 1)) {
            sent.clear()
            val g = start(contact = PadContact(330f, 280f, 165f, 62f))
            var time = 0L
            for (i in 1..360) {
                // Three turns, with a faster first half of each revolution.
                time += if (i % 120 < 60) 6L else 15L
                val angle = direction * i * PI / 60
                g.move((78 * sin(angle)).toFloat(), (78 * (1 - cos(angle))).toFloat(), time)
            }
            g.finish(time)
            val stream = touches()
            val strokes = stream.count { it.phase == PRESS }
            assertEquals("strokes=$strokes, extra delay=${stream.last().timeMs - time}ms", 1, strokes)
            assertEquals(stream.first().x, stream.last().x)
            assertEquals(stream.first().y, stream.last().y)
            assertEquals(time, stream.last().timeMs)
            val area = stream.zipWithNext().sumOf { (a, b) -> a.x * b.y - b.x * a.y }
            assertTrue(direction * area > 0)
        }
    }

    @Test fun smallLoopsNearRimCloseAtDifferentSpeedsAndSensitivities() {
        for (sensitivity in listOf(.5f, 1f, 1.5f, 2f)) {
            for (hz in listOf(60, 90, 120, 144)) {
                sent.clear()
                val g = start(Button.LEFT, settings = PadSettings(sensitivity),
                    contact = PadContact(330f, 280f, 22f, 120f))
                for (i in 1..hz) {
                    val angle = 2 * PI * i / hz
                    g.move((20 * sin(angle)).toFloat(), (20 * (1 - cos(angle))).toFloat(), i * 1000L / hz)
                }
                g.finish(1000)
                val stream = touches()
                assertEquals(1, stream.count { it.phase == PRESS })
                assertEquals(stream.first().x, stream.last().x)
                assertEquals(stream.first().y, stream.last().y)
                assertTrue(stream.any { it.x > stream.first().x })
                assertTrue(stream.any { it.x < stream.first().x })
                assertTrue(stream.any { it.y > stream.first().y })
            }
        }
    }

    @Test fun slowShortSwipeDoesNotLaunchTheFocusedApp() {
        val g = start()
        g.move(18f, 0f, 170)
        g.finish(190)
        assertTrue(sent.toString(), sent.firstOrNull() is Touch)
    }

    @Test fun edgeToEdgeSwipesStayContinuousAtEverySensitivity() {
        for (speed in listOf(.5f, 1f, 2f)) {
            for ((x, y) in listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1, 1 to 1, -1 to 1)) {
                sent.clear()
                val pad = PadContact(300f, 300f, 150f - x * 150, 150f - y * 150)
                val g = start(settings = PadSettings(speed), contact = pad)
                for (i in 1..100) g.move(x * i * 3f, y * i * 3f, i * 10L)
                g.finish(1001)
                val stream = touches()
                assertEquals(1, stream.count { it.phase == PRESS })
                assertEquals(1001L, stream.last().timeMs)
                val travel = (600 * speed).toInt().coerceAtMost(1000)
                assertEquals(x * travel, stream.last().x - stream.first().x)
                assertEquals(y * travel, stream.last().y - stream.first().y)
                for ((a, b) in stream.zipWithNext().filter { it.second.phase == HOLD }) {
                    assertTrue((b.x - a.x) * x + (b.y - a.y) * y > 0)
                }
            }
        }
    }

    @Test fun rectangularPadKeepsBothAxesAtSameScale() {
        val g = start(contact = PadContact(400f, 200f, 200f, 100f))
        for (i in 1..10) g.move(8f * i, 0f, i * 10L)
        for (i in 1..10) g.move(80 - 8f * i, 8f * i, 100 + i * 10L)
        for (i in 1..10) g.move(-8f * i, 80 - 8f * i, 200 + i * 10L)
        for (i in 1..10) g.move(-80 + 8f * i, -8f * i, 300 + i * 10L)
        g.finish(410)
        assertEquals(listOf(620 to 500, 500 to 620, 380 to 500, 500 to 380),
            touches().filter { it.phase == HOLD && it.timeMs % 100 == 0L }.map { it.x to it.y })
    }

    @Test fun rapidDirectionChangeKeepsTheCorner() {
        val g = start()
        g.move(30f, 0f, 30)
        g.move(42f, 0f, 33)
        g.move(42f, 12f, 36)
        g.finish(37)
        val points = touches().filter { it.phase == HOLD }
        assertEquals(3, points.size)
        assertTrue(points[1].x > points[0].x)
        assertEquals(points[0].y, points[1].y)
        assertEquals(points[1].x, points[2].x)
        assertTrue(points[2].y > points[1].y)
    }

    @Test fun refreshRateDoesNotChangeSteadyDragTravelSignificantly() {
        val distances = listOf(60, 90, 120, 144).map { hz ->
            sent.clear()
            val g = start(contact = PadContact(700f, 700f, 50f, 350f))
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

    @Test fun movingOutsideThePadAndBackDoesNotWrapOrAddDelay() {
        val g = start()
        for (i in 1..19) g.move(10f * i, 0f, 20L * i)
        for (i in 1..19) g.move(190 - 10f * i, 0f, 380L + 20L * i)
        g.finish(761)
        val stream = touches()
        assertEquals(800, stream.maxOf { it.x })
        assertEquals(500, stream.minOf { it.x })
        assertEquals(500, stream.last().x)
        assertEquals(761L, stream.last().timeMs)
        assertEquals(1, stream.count { it.phase == PRESS })
    }

    @Test fun horizontalBurstIsLimitedWhileFingerIsStillDown() {
        for (direction in listOf(-1, 1)) {
            for (sensitivity in listOf(.5f, 1f, 2f)) {
                sent.clear()
                val g = start(settings = PadSettings(sensitivity))
                g.move(direction * 48f, 0f, 8)
                g.move(direction * 80f, 0f, 16)
                g.move(direction * 120f, 0f, 24)
                val moving = sent.map { it as Touch }
                assertTrue(moving.none { it.phase == RELEASE })
                assertTrue(moving.zipWithNext().all { (a, b) -> (b.x - a.x) * direction in 1..12 })
                val stopped = moving.last()
                g.move(direction * 120f, 0f, 150)
                assertEquals(stopped, sent.last())
                g.move(direction * 105f, 0f, 166)
                assertTrue(((sent.last() as Touch).x - stopped.x) * direction < 0)
                g.finish(180)
                touches()
            }
        }
    }

    @Test fun aDelayedFirstFrameCannotJumpAcrossThePad() {
        val g = start()
        g.move(135f, 0f, 180)
        assertTrue((sent.last() as Touch).x in 501..542)
        g.finish(200)
        assertEquals(1, touches().count { it.phase == PRESS })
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
