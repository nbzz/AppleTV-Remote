package dev.atvremote.protocol

import dev.atvremote.protocol.mrp.*
import kotlin.test.*

class PlaybackRequestsTest {
    @Test fun artworkRequestUsesCurrentIndexAndFixed64Dimensions() {
        val message = Protobuf.decode(PlaybackRequests.queueItem("test", 7, includeArtwork = true))
        assertEquals(32L, message.varint(1))
        assertEquals("test", message.string(2))
        val options = assertNotNull(message.message(37))
        assertEquals(7L, options.varint(1))
        assertEquals(1L, options.varint(2))
        assertEquals(400.0, options.double(4))
        assertEquals(400.0, options.double(5))
        assertEquals(true, options.bool(13))
        val timing = Protobuf.decode(PlaybackRequests.queueItem("test", 7, false)).message(37)!!
        assertEquals(true, timing.bool(3))
        assertEquals(true, timing.bool(8))
        assertFalse(timing.has(4) || timing.has(5) || timing.has(13))
    }

    private val key = QueueKey("player", 7, "episode-7", "Title")

    private fun response(app: String, id: String, title: String): ProtoMessage {
        val path = Protobuf.Builder().message(2, Protobuf.Builder().string(2, app))
        val item = Protobuf.Builder().string(1, id)
            .message(2, Protobuf.Builder().string(1, title)).bytes(3, byteArrayOf(1, 2))
        val queue = Protobuf.Builder().message(2, item)
        return Protobuf.decode(Protobuf.Builder().message(3, queue).message(9, path).build())
    }

    @Test fun oneItemQueueSliceMayRepresentANonzeroPosition() {
        assertContentEquals(byteArrayOf(1, 2), key.matchItem(response("player", "episode-7", "Title"))?.bytes(3))
    }

    @Test fun ignoresLateOrMismatchedImages() {
        assertNull(key.matchItem(response("other", "episode-7", "Title"))?.bytes(3))
        assertNull(key.matchItem(response("player", "episode-6", "Title")))
        assertNull(key.matchItem(response("player", "episode-7", "Old")))
    }

    @Test fun trackCommandsUseMrpCodesAndNeverSeekOrSkipChapters() {
        fun command(code: Long, enabled: Boolean = true) = Protobuf.Builder().varint(1, code).bool(2, enabled)
        val supported = Protobuf.Builder().message(1, command(5, false)).message(1, command(34))
            .message(1, command(19)).message(1, command(26))
        val controls = Navigation.read(Protobuf.decode(supported.build()))
        assertEquals(34, controls.next)
        assertNull(controls.previous)
        assertEquals(6, controls.withDefaults(Navigation(previous = 6)).previous)
        for (track in Track.entries) {
            val message = Protobuf.decode(PlaybackRequests.navigate("test", track.code))
            assertEquals(1L, message.varint(1))
            assertEquals(if (track == Track.NEXT) 5L else 6L, message.message(6)?.varint(1))
        }
    }

    @Test fun disabledTrackDoesNotReturnThroughAppDefaults() {
        val previous = Protobuf.Builder().varint(1, 6).bool(2, false)
        val player = Navigation.read(Protobuf.decode(Protobuf.Builder().message(1, previous).build()))
        val controls = player.withDefaults(Navigation(next = 5, previous = 6))
        assertEquals(5, controls.next)
        assertNull(controls.previous)
    }

    @Test fun rejectionOrMissingResultIsNotSuccess() {
        fun outcome(error: Long, status: Long): Boolean {
            val result = Protobuf.Builder().varint(1, error).varint(2, status)
            return PlaybackRequests.success(Protobuf.decode(Protobuf.Builder().message(7, result).build()))
        }
        assertTrue(outcome(0, 0))
        assertFalse(outcome(8, 0))
        assertFalse(outcome(0, 2))
        assertFalse(PlaybackRequests.success(Protobuf.decode(byteArrayOf())))
    }
}
