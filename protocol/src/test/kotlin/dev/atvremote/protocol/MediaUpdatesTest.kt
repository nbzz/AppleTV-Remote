package dev.atvremote.protocol

import dev.atvremote.protocol.airplay.fillFromQueue
import dev.atvremote.protocol.airplay.mergeContentUpdate
import dev.atvremote.protocol.airplay.mergeMedia
import dev.atvremote.protocol.mrp.*
import kotlin.test.*

class MediaUpdatesTest {
    private val now = 1_800_000_000L
    private val playing = NowPlaying(playbackState = PlaybackState.PLAYING)

    private fun item(timestamp: Long, rate: Long = 2) = Protobuf.decode(
        Protobuf.Builder().message(2, Protobuf.Builder()
            .varint(14, 120).varint(35, 10).varint(39, rate).varint(74, timestamp)
        ).build()
    )

    @Test fun advancesFromAppleOrUnixTimestampAtPlaybackRate() {
        for (offset in listOf(978_307_200L, 0L)) {
            val media = playing.mergeMedia(item(now - offset - 15), nowSeconds = now.toDouble())
            assertEquals(40.0, media.elapsedTime)
            assertEquals(2.0, media.playbackRate)
        }
    }

    @Test fun ignoresUntrustedSamplesAndRespectsDuration() {
        for (timestamp in listOf(now + 1, now - 50_000)) {
            assertEquals(10.0, playing.mergeMedia(item(timestamp), nowSeconds = now.toDouble()).elapsedTime)
        }
        assertEquals(120.0, playing.mergeMedia(item(now - 90), nowSeconds = now.toDouble()).elapsedTime)
    }

    @Test fun pauseAndZeroRatePreventExtrapolation() {
        val paused = playing.copy(playbackState = PlaybackState.PAUSED)
        assertEquals(10.0, paused.mergeMedia(item(now - 5), nowSeconds = now.toDouble()).elapsedTime)
        assertEquals(10.0, playing.mergeMedia(item(now - 5, 0), nowSeconds = now.toDouble()).elapsedTime)
    }

    @Test fun sameSizeCoverChangesAreVisibleAndUnchangedBytesAreReused() {
        val initial = playing.copy(artwork = byteArrayOf(1, 2))
        val cover = Protobuf.decode(Protobuf.Builder().bytes(3, byteArrayOf(2, 1)).build())
        val changed = initial.mergeMedia(cover)
        assertNotEquals(initial, changed)
        assertContentEquals(byteArrayOf(2, 1), changed.artwork)
        assertSame(changed.artwork, changed.mergeMedia(cover).artwork)
    }

    @Test fun newItemDropsOldCoverAndRetainsNewTimingFromInfo() {
        val initial = playing.copy(itemId = "1", title = "Intro", artist = "Artist",
            duration = 60.0, elapsedTime = 30.0, artwork = byteArrayOf(1))
        val next = Protobuf.decode(Protobuf.Builder().string(1, "2").build())
        val info = Protobuf.decode(Protobuf.Builder().string(9, "Intro").varint(4, 2).build())
        val updated = initial.mergeMedia(next, info)
        assertNull(updated.artwork)
        assertNull(updated.artist)
        assertNull(updated.duration)
        assertEquals(2.0, updated.elapsedTime)
    }

    @Test fun changingEpisodesCanFillTimingAfterCoverWithoutReusingPreviousPosition() {
        val old = playing.copy(itemId = "1", title = "First", elapsedTime = 1350.0, duration = 1419.0)
        val episode = Protobuf.Builder().string(1, "2")
            .message(2, Protobuf.Builder().string(1, "Second")).bytes(3, byteArrayOf(42))
        val next = old.mergeMedia(Protobuf.decode(episode.build()))
        assertNull(next.position)
        val timing = Protobuf.decode(Protobuf.Builder().string(1, "2").message(2,
            Protobuf.Builder().string(1, "Second").varint(14, 1500).varint(35, 12)).build())
        val restored = next.fillFromQueue(timing, null)
        assertEquals(12.0 to 1500.0, restored.position)
        assertSame(next.artwork, restored.artwork)
        assertEquals(45.0, restored.copy(elapsedTime = 45.0).fillFromQueue(timing, null).elapsedTime)
    }

    @Test fun unidentifiableQueueItemsCannotRestoreTimeAndLiveStreamsRemainUnseekable() {
        val stream = playing.copy(itemId = "live", title = "Stream")
        assertNull(stream.fillFromQueue(item(now), null).position)
        val live = Protobuf.decode(Protobuf.Builder().string(1, "live").build())
        val info = Protobuf.decode(Protobuf.Builder().string(9, "Old").varint(3, 1500).varint(4, 30).build())
        assertNull(stream.fillFromQueue(live, info).position)
    }

    @Test fun delayedArtworkOnlyAppliesToTheActiveAppAndItem() {
        val initial = playing.copy(itemId = "current")
        fun update(app: String, id: String): ProtoMessage {
            val path = Protobuf.Builder().message(2, Protobuf.Builder().string(2, app))
            val cover = Protobuf.Builder().string(1, id).bytes(3, byteArrayOf(9))
            return Protobuf.decode(Protobuf.Builder().message(1, cover).message(2, path).build())
        }
        assertSame(initial, initial.mergeContentUpdate(update("other", "current"), "music"))
        assertSame(initial, initial.mergeContentUpdate(update("music", "old"), "music"))
        val fresh = initial.mergeContentUpdate(update("music", "current"), "music")
        assertContentEquals(byteArrayOf(9), fresh.artwork)
    }

    @Test fun titleOnlyChangeAlsoClearsOldCover() {
        val initial = playing.copy(title = "A", artwork = byteArrayOf(1))
        val info = Protobuf.decode(Protobuf.Builder().string(9, "B").build())
        assertNull(initial.mergeMedia(null, info).artwork)
    }
}
