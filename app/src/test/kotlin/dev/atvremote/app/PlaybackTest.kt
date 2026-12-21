package dev.atvremote.app

import dev.atvremote.protocol.companion.MediaCapabilities
import dev.atvremote.protocol.mrp.NowPlaying
import dev.atvremote.protocol.mrp.PlaybackState
import org.junit.Assert.*
import org.junit.Test

class PlaybackTest {
    private val track = NowPlaying(
        title = "Song", playbackState = PlaybackState.PLAYING,
        elapsedTime = 20.0, duration = 100.0, playbackRate = 1.5,
    )

    @Test fun trackControlsRespectEachCapabilityAndReconnection() {
        val unknown = UiState()
        assertTrue(unknown.canNext && unknown.canPrevious)
        val next = unknown.copy(capabilities = MediaCapabilities.fromFlags(4))
        assertTrue(next.canNext && !next.canPrevious)
        val previous = unknown.copy(capabilities = MediaCapabilities.fromFlags(8))
        assertTrue(previous.canPrevious && !previous.canNext)
        val reconnecting = unknown.copy(reconnecting = true)
        assertFalse(reconnecting.canPrevious || reconnecting.canNext)
    }

    @Test fun pairedPlayerCanTryMrpWhenCompanionOnlyAdvertisesVolume() {
        val player = UiState(airplayPaired = true, nowPlaying = track,
            capabilities = MediaCapabilities(volume = true))
        assertTrue(player.canNext && player.canPrevious)
        assertFalse(player.copy(offline = true).canNext)
        assertFalse(player.copy(reconnecting = true).canPrevious)
        assertFalse(player.copy(airplayPaired = false).canNext)
    }

    @Test fun coverUpdateKeepsAnchorAndPauseFreezesAtCurrentPosition() {
        val playing = UiState().withNowPlaying(track, 1000)
        val art = playing.withNowPlaying(track.copy(artwork = byteArrayOf(1)), 3000)
        assertEquals(26.0, art.positionNow(5000))
        val paused = art.withNowPlaying(track.copy(playbackState = PlaybackState.PAUSED), 5000)
        assertEquals(26.0, paused.positionNow(7000))
        val resumed = paused.withNowPlaying(track, 8000)
        assertEquals(29.0, resumed.positionNow(10000))
        assertEquals(100.0, resumed.positionNow(100000))
    }

    @Test fun trackChangeWithSameElapsedValueResetsAnchor() {
        val playing = UiState().withNowPlaying(track, 1000)
        val next = playing.withNowPlaying(track.copy(title = "New"), 5000)
        assertEquals(20.0, next.positionNow(5000))
        assertNull(next.withNowPlaying(null, 6000).positionNow(7000))
    }

    @Test fun lateDurationMakesPlayheadAvailable() {
        val live = UiState().withNowPlaying(track.copy(duration = null), 1000)
        assertNull(live.positionNow(3000))
        assertEquals(20.0, live.withNowPlaying(track, 4000).positionNow(4000))
    }
}
