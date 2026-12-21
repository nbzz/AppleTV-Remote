package dev.atvremote.protocol.mrp

import java.util.UUID

/** MRP and Companion use different numbers for the same commands. */
enum class Track(val code: Int) { NEXT(5), PREVIOUS(6) }

data class Navigation(
    val next: Int? = null,
    val previous: Int? = null,
    private val disabled: Set<Int> = emptySet(),
) {
    fun command(track: Track): Int? = if (track == Track.NEXT) next else previous

    // A per-player rejection takes precedence over the app's default command.
    fun withDefaults(defaults: Navigation) = Navigation(
        next ?: defaults.next?.takeUnless { it in disabled },
        previous ?: defaults.previous?.takeUnless { it in disabled },
    )

    companion object {
        fun read(supported: ProtoMessage): Navigation {
            val commands = supported.messages(1).mapNotNull { entry ->
                val code = entry.varint(1)?.toInt() ?: return@mapNotNull null
                code to (entry.bool(2) == true)
            }.toMap()
            // NextInContext and PreviousInContext are distinct from chapters and timed skips.
            return Navigation(
                listOf(Track.NEXT.code, 34).firstOrNull { commands[it] == true },
                listOf(Track.PREVIOUS.code, 35).firstOrNull { commands[it] == true },
                commands.filterValues { !it }.keys,
            )
        }
    }
}

internal object PlaybackRequests {
    private fun envelope(type: Long, identifier: String) = Protobuf.Builder()
        .varint(Mrp.FIELD_TYPE, type)
        .string(Mrp.FIELD_IDENTIFIER, identifier)
        .string(Mrp.FIELD_UNIQUE_IDENTIFIER, UUID.randomUUID().toString())

    // Request timing independently of artwork. Some players publish the new
    // episode before its duration, even when the cover is already available.
    fun queueItem(id: String, index: Int, includeArtwork: Boolean): ByteArray {
        val options = Protobuf.Builder().varint(1, index.toLong()).varint(2, 1)
            .bool(3, true).bool(8, true) // includeMetadata, includeInfo
        if (includeArtwork) options.double(4, 400.0).double(5, 400.0).bool(13, true)
        return envelope(32, id).message(37, options).build()
    }

    fun navigate(id: String, command: Int) = envelope(1, id)
        .message(6, Protobuf.Builder().varint(1, command.toLong()))
        .build()

    fun success(message: ProtoMessage): Boolean {
        val result = message.message(7) ?: return false
        val detail = result.message(6)
        return (message.varint(4) ?: 0L) == 0L && (result.varint(1) ?: 0L) == 0L &&
            (result.varint(2) ?: 0L) == 0L && (detail?.varint(2) ?: 0L) == 0L &&
            detail?.messages(3)?.none { (it.varint(1) ?: 0L) != 0L } != false
    }
}

/** Match even a one-item slice of a queue whose current position is nonzero. */
internal data class QueueKey(val bundle: String, val index: Int, val itemId: String?, val title: String?) {
    fun matchItem(state: ProtoMessage): ProtoMessage? {
        val client = state.message(Mrp.STATE_PLAYER_PATH)?.message(Mrp.PATH_CLIENT)
            ?.string(Mrp.CLIENT_BUNDLE_ID)
        if (client != null && client != bundle) return null
        val items = state.message(Mrp.STATE_PLAYBACK_QUEUE)?.messages(Mrp.QUEUE_CONTENT_ITEMS) ?: return null
        val item = items.getOrNull(index) ?: items.singleOrNull() ?: return null
        val id = item.string(Mrp.CI_IDENTIFIER)
        if (id != null && itemId != null && id != itemId) return null
        val name = item.message(Mrp.CI_METADATA)?.string(Mrp.META_TITLE)
        if (title != null && name != null && title != name) return null
        return item
    }
}
