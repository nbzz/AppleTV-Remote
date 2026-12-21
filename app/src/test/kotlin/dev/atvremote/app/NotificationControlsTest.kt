package dev.atvremote.app

import dev.atvremote.app.MediaButton.*
import dev.atvremote.protocol.companion.MediaCapabilities
import dev.atvremote.protocol.discovery.AppleTvDevice
import dev.atvremote.protocol.mrp.NowPlaying
import dev.atvremote.protocol.mrp.PlaybackState
import dev.atvremote.protocol.companion.RtiSession
import org.junit.Assert.*
import org.junit.Test

class NotificationControlsTest {
    private val episode = NowPlaying(
        title = "Episode", appName = "Infuse", itemId = "12", playbackState = PlaybackState.PLAYING,
        duration = 100.0, elapsedTime = 30.0,
    )
    private val state = UiState(
        screen = Screen.Remote(AppleTvDevice("TV", "127.0.0.1", 1)),
        airplayPaired = true, capabilities = MediaCapabilities(volume = true),
    ).withNowPlaying(episode, 1000)
    private val paused = state.withNowPlaying(episode.copy(playbackState = PlaybackState.PAUSED), 1500)
    private val video = NowPlayingSnapshot(
        deviceName = "TV", token = state.mediaToken, status = null, positionAt = 1000,
        title = "Episode", artist = "Infuse", album = null, artwork = null,
        canPrevious = false, canNext = false, rate = 1f, playing = true,
        position = 30.0, duration = 100.0, volume = .5,
    )

    @Test fun distinctPlayAndPauseUseAdvertisedCommandsEvenIfMetadataLags() {
        val gate = PlaybackRequests()
        val explicit = state.copy(capabilities = MediaCapabilities(play = true, pause = true))
        assertEquals(PlaybackAction.PAUSE, gate.decide(explicit, false, 20))
        assertEquals(PlaybackAction.PAUSE, gate.decide(explicit, false, 30))
        assertEquals(PlaybackAction.PLAY, gate.decide(explicit, true, 40))
        assertEquals(PlaybackAction.IGNORE, gate.decide(explicit.copy(offline = true), true, 80))
    }

    @Test fun duplicateRequestsCannotImmediatelyToggleBack() {
        val gate = PlaybackRequests()
        assertEquals(PlaybackAction.IGNORE, gate.decide(state, true, 0))
        assertEquals(PlaybackAction.TOGGLE, gate.decide(state, false, 1))
        assertEquals(PlaybackAction.IGNORE, gate.decide(state, false, 150))
        assertEquals(PlaybackAction.IGNORE, gate.decide(paused, false, 200))
        assertEquals(PlaybackAction.TOGGLE, gate.decide(paused, true, 300))
        assertEquals(PlaybackAction.IGNORE, gate.decide(paused, true, 400))
        assertEquals(PlaybackAction.TOGGLE, gate.decide(paused, true, 2000))
        assertEquals(PlaybackAction.IGNORE,
            gate.decide(state.withNowPlaying(episode.copy(playbackState = PlaybackState.SEEKING), 2100), false, 2100))
    }

    @Test fun oldActionsExpireOnItemChangeOrReconnectButSurvivePauseAndArtwork() {
        val token = state.mediaToken
        val seek = RemoteCommand.SeekTo(33.0)
        assertTrue(paused.accepts(seek, token))
        assertTrue(state.withNowPlaying(episode.copy(artwork = byteArrayOf(1)), 1600).accepts(seek, token))
        val next = state.withNowPlaying(episode.copy(itemId = "13"), 2000)
        val reconnected = state.withNowPlaying(null, 2000).withNowPlaying(episode, 2200)
        assertNotEquals(PLAY.actionId(token), PLAY.actionId(next.mediaToken))
        assertNotEquals(PAUSE.actionId(token), PLAY.actionId(token))
        for (stale in listOf(next, reconnected, state.copy(reconnecting = true), state.copy(offline = true),
            state.copy(screen = Screen.DeviceList))) {
            assertFalse(stale.accepts(seek, token))
            assertFalse(stale.accepts(PAUSE.command, token))
        }
    }

    @Test fun infuseOnlyGetsTimedSkipsAndPlayback() {
        assertEquals(listOf(REWIND, PAUSE, FORWARD), video.buttons)
        assertEquals(listOf(REWIND, FORWARD), video.timedButtons)
        assertFalse(state.accepts(RemoteCommand.Previous, state.mediaToken))
        assertFalse(state.accepts(RemoteCommand.Next, state.mediaToken))
        val idle = video.copy(status = "Connected")
        assertTrue(idle.buttons.isEmpty() && idle.timedButtons.isEmpty())
        val live = video.copy(playing = false, position = null)
        assertEquals(listOf(PLAY), live.buttons)
        assertTrue(live.timedButtons.isEmpty())
        assertEquals(FORWARD, video.copy(canPrevious = true).timedButtons.first())
    }

    @Test fun infuseEpisodeWithNoTimelineRetainsOnlyAdvertisedRelativeControls() {
        val next = state.withNowPlaying(
            episode.copy(itemId = "13", duration = null, elapsedTime = null), 2000
        ).copy(capabilities = MediaCapabilities(skipBackward = true, skipForward = true))
        assertFalse(next.canSeek)
        assertFalse(next.accepts(RemoteCommand.SeekTo(30.0), next.mediaToken))
        assertTrue(next.accepts(REWIND.command, next.mediaToken))
        assertTrue(next.accepts(FORWARD.command, next.mediaToken))
        assertFalse(next.accepts(REWIND.command, state.mediaToken))
        assertEquals(-10.0, next.skipDelta(REWIND.command, 2200))
        assertEquals(10.0, next.skipDelta(FORWARD.command, 2200))
        assertNull(next.skipDelta(RemoteCommand.SeekTo(60.0), 2200))
        assertFalse(next.copy(offline = true).canForward)
        assertFalse(next.copy(capabilities = MediaCapabilities(skipForward = true)).canRewind)
        val item = video.copy(duration = null, position = null, supportsRewind = true, supportsForward = true)
        assertFalse(item.canSeek)
        assertEquals(listOf(REWIND, PAUSE, FORWARD), item.buttons)
        assertEquals(listOf(FORWARD), item.copy(supportsRewind = false).timedButtons)
        assertTrue(item.copy(status = "Offline").timedButtons.isEmpty())
        val restored = next.withNowPlaying(episode.copy(itemId = "13"), 3000)
        assertTrue(restored.canSeek)
        assertEquals(30.0, restored.positionNow(3000))
    }

    @Test fun relativeControlUsesSignedSecondsAndReturnsToZero() {
        assertEquals(-60, relativeSeconds(-0.1f))
        assertEquals(-30, relativeSeconds(0.25f))
        assertEquals(0, relativeSeconds(0.5f))
        assertEquals(30, relativeSeconds(0.75f))
        assertEquals(60, relativeSeconds(1.1f))
    }

    @Test fun compactControlsAlwaysContainPlayOrPauseExactlyOnce() {
        for (mask in 0..15) {
            val item = video.copy(
                canPrevious = mask and 1 != 0, canNext = mask and 2 != 0,
                duration = if (mask and 4 != 0) 80.0 else null, playing = mask and 8 != 0,
            )
            val buttons = item.buttons
            val compact = buttons.compactIndices().map { buttons[it] }
            assertTrue(compact.size in 1..3)
            assertEquals(compact.distinct(), compact)
            assertEquals(1, compact.count { it == PLAY || it == PAUSE })
            assertEquals(item.canPrevious, PREVIOUS in compact)
            assertEquals(item.canNext, NEXT in compact)
        }
    }

    @Test fun relativeAndAbsoluteSeeksRespectBothEnds() {
        assertEquals(-3.0, REWIND.command.seekDelta(3.0, 100.0))
        assertEquals(2.0, FORWARD.command.seekDelta(98.0, 100.0))
        assertEquals(5.0, RemoteCommand.SeekTo(40.0).seekDelta(35.0, 100.0))
        assertNull(FORWARD.command.seekDelta(100.0, 100.0))
        assertNull(RemoteCommand.SeekTo(Double.NaN).seekDelta(35.0, 100.0))
    }

    @Test fun zeroAndMuteCodesNeverTurnDownTheVolume() {
        for (direction in listOf(-100, 0, 100, 101)) {
            assertFalse(state.accepts(RemoteCommand.AdjustVolume(direction), state.mediaToken))
        }
        assertTrue(state.accepts(RemoteCommand.AdjustVolume(-1), state.mediaToken))
        assertTrue(state.accepts(RemoteCommand.AdjustVolume(1), state.mediaToken))
    }

    @Test fun appAndNotificationCommandsExpireOnNewMediaOrReconnect() {
        val source = state.copy(capabilities = MediaCapabilities.fromFlags(12))
        val other = source.withNowPlaying(episode.copy(itemId = "13"), 2000)
        val restored = source.withNowPlaying(null, 2000).withNowPlaying(episode, 3000)
        for (request in listOf(REWIND.command, FORWARD.command, RemoteCommand.SeekTo(40.0),
            NEXT.command, PREVIOUS.command)) {
            assertTrue(source.accepts(request, source.mediaToken))
            assertFalse(other.accepts(request, source.mediaToken))
            assertFalse(restored.accepts(request, source.mediaToken))
        }
    }

    @Test fun changingFieldsWithoutBlurInvalidatesQueuedTextAndClear() {
        val first = state.withTextFocus(RtiSession(byteArrayOf(1), "same"))
        val replacement = RtiSession(byteArrayOf(2), "same")
        val second = first.withTextFocus(replacement)
        assertNotEquals(first.fieldToken, second.fieldToken)
        assertFalse(second.accepts(RemoteCommand.SendText("old"), first.fieldToken))
        assertFalse(second.accepts(RemoteCommand.ClearText, first.fieldToken))
        // A switch can first be discovered by the final refresh immediately before sending.
        assertFalse(first.acceptsField(replacement, first.fieldToken))
        assertTrue(second.acceptsField(replacement.copy(sessionUuid = byteArrayOf(2)), second.fieldToken))
    }

    @Test fun replyIsBoundToOneContinuousFocus() {
        val first = state.withTextFocus(RtiSession(byteArrayOf(1), ""))
        val message = RemoteCommand.SendText("Example")
        assertTrue(first.withTextFocus(RtiSession(byteArrayOf(1), "a")).accepts(message, first.fieldToken))
        val closed = first.withTextFocus(null)
        assertFalse(closed.accepts(message, first.fieldToken))
        assertFalse(closed.withTextFocus(RtiSession(byteArrayOf(1), "")).accepts(message, first.fieldToken))
    }
}
