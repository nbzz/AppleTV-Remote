package dev.atvremote.app

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import dev.atvremote.protocol.companion.MediaCapabilities
import dev.atvremote.protocol.mrp.Navigation
import dev.atvremote.protocol.mrp.Track
import dev.atvremote.protocol.mrp.NowPlaying
import dev.atvremote.protocol.mrp.PlaybackState
import org.junit.Assert.*
import org.junit.Test

class PlaybackTest {
    private val track = NowPlaying(
        title = "Song", playbackState = PlaybackState.PLAYING,
        elapsedTime = 20.0, duration = 100.0, playbackRate = 1.5,
    )

    private val player = UiState(airplayPaired = true).withNowPlaying(track, 1000)

    @Test fun trackControlsNeedAnExplicitCapabilityInEachDirection() {
        assertFalse(player.canNext || player.canPrevious)
        val volumeOnly = player.copy(capabilities = MediaCapabilities(volume = true))
        assertFalse(volumeOnly.canNext || volumeOnly.canPrevious)
        val next = player.copy(capabilities = MediaCapabilities.fromFlags(4))
        assertTrue(next.canNext && !next.canPrevious)
        val previous = player.copy(capabilities = MediaCapabilities.fromFlags(8))
        assertTrue(previous.canPrevious && !previous.canNext)
        val mrp = volumeOnly.withNowPlaying(track.copy(navigation = Navigation(previous = 35)), 2000)
        assertTrue(mrp.canPrevious && !mrp.canNext)
        assertFalse(mrp.withNowPlaying(track, 3000).canPrevious)
    }

    @Test fun noMediaControlsForInactivePlayerOrDisconnectedSession() {
        val both = player.copy(capabilities = MediaCapabilities.fromFlags(12))
        assertTrue(both.canNext && both.canPrevious && both.canSeek)
        listOf(
            both.copy(offline = true), both.copy(reconnecting = true), both.copy(airplayPaired = false),
            both.withNowPlaying(null, 2000),
            both.withNowPlaying(track.copy(playbackState = PlaybackState.STOPPED), 2000),
        ).forEach { assertFalse(it.canNext || it.canPrevious || it.canSeek) }
        assertFalse(both.withNowPlaying(track.copy(duration = null), 2000).canSeek)
        assertTrue(both.withNowPlaying(track.copy(playbackState = PlaybackState.PAUSED), 2000).canSeek)
    }

    @Test fun clearedPausedItemWithStaleInfuseTimeDoesNotExposeControls() {
        val idle = NowPlaying(appName = "Infuse", playbackState = PlaybackState.PAUSED,
            elapsedTime = 25.0, duration = 1419.0, navigation = Navigation(next = 5))
        val state = player.withNowPlaying(idle, 2000)
        assertNull(state.currentMedia)
        assertFalse(state.canSeek || state.canPrevious || state.canNext || state.activePlayer)
        assertNull(player.withNowPlaying(track.copy(playbackState = PlaybackState.STOPPED), 2000).currentMedia)
        val paused = state.withNowPlaying(idle.copy(title = "Episode"), 3000)
        assertTrue(paused.canSeek)
        assertEquals("Episode", paused.currentMedia?.title)
        val live = state.withNowPlaying(NowPlaying(playbackState = PlaybackState.PLAYING), 3000)
        assertNotNull(live.currentMedia)
        assertFalse(live.canSeek)
    }

    @Test fun rejectedDirectionStaysHiddenUntilItemChanges() {
        val rejected = player.copy(capabilities = MediaCapabilities.fromFlags(12), rejectedTracks = setOf(Track.NEXT))
        assertTrue(rejected.canPrevious && !rejected.canNext)
        assertFalse(rejected.withNowPlaying(track.copy(elapsedTime = 25.0), 2000).canNext)
        assertTrue(rejected.withNowPlaying(track.copy(title = "New"), 3000).canNext)
    }

    @Test fun infuseTitlesKeepEpisodeNamesAndRemoveOnlyRepeatedNumbers() {
        val series = "青之芦苇 - 第 2 季 ∙ 第 12 集"
        val numbered = track.copy(title = "$series - 第 12 集").mediaLabels()
        assertEquals(MediaLabels("青之芦苇", null, "第 2 季 · 第 12 集"), numbered)
        assertEquals("第 2 季 · 第 12 集", numbered.subtitle)
        val named = track.copy(title = "$series - 决赛").mediaLabels()
        assertEquals(MediaLabels("青之芦苇", "决赛", "第 2 季 · 第 12 集"), named)
        assertEquals("第 2 季 · 第 12 集 · 决赛", named.subtitle)
        assertEquals(MediaLabels("A - B", "Artist"), track.copy(title = "A - B", artist = "Artist").mediaLabels())
    }

    @Test fun artworkFitsPostersStillsAndAlbumsWithoutCropping() {
        fun checkSize(w: Int, h: Int, expectedWidth: Float, expectedHeight: Float) {
            val size = artworkSize(w, h)
            assertEquals(expectedWidth, size.width.value, 0.01f)
            assertEquals(expectedHeight, size.height.value, 0.01f)
        }
        checkSize(104, 156, 64f, 96f)
        checkSize(1920, 1080, 112f, 63f)
        checkSize(400, 400, 76f, 76f)
        checkSize(300, 400, 72f, 96f)
    }

    @Test fun sideBySideCardFitsPosterAndReservesRoomForEveryControl() {
        val width = inlineArtworkWidth(305.dp, buttonCount = 2, fontScale = 1f)
        assertEquals(DpSize(100.dp, 150.dp), artworkSize(104, 156, width))
        assertEquals(DpSize(100.dp, 100.dp), artworkSize(400, 400, width))
        assertEquals(DpSize(100.dp, 56.25.dp), artworkSize(1920, 1080, width))
        val four = inlineArtworkWidth(305.dp, buttonCount = 4, fontScale = 1f)!!
        assertTrue(305.dp - four - mediaColumnGap + mediaControlInset * 2 >= 48.dp * 4)
    }

    @Test fun cardMovesControlsBelowWhenWidthIsLimitedAndStaysCompactWhenIdle() {
        assertNull(inlineArtworkWidth(256.dp, buttonCount = 4, fontScale = 1f))
        assertNull(inlineArtworkWidth(305.dp, buttonCount = 2, fontScale = 1.5f))
        assertNull(inlineArtworkWidth(305.dp, buttonCount = 0, fontScale = 1f))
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
