package dev.atvremote.protocol.airplay

import dev.atvremote.protocol.mrp.Mrp
import dev.atvremote.protocol.mrp.NowPlaying
import dev.atvremote.protocol.mrp.PlaybackState
import dev.atvremote.protocol.mrp.ProtoMessage

/** Late cover updates can target a previous player or a different queue entry. */
internal fun NowPlaying.mergeContentUpdate(update: ProtoMessage, activeBundle: String): NowPlaying {
    val source = update.message(Mrp.UPDATE_PLAYER_PATH)
        ?.message(Mrp.PATH_CLIENT)?.string(Mrp.CLIENT_BUNDLE_ID)
    if (source != null && source != activeBundle) return this

    var current = this
    for (item in update.messages(Mrp.UPDATE_ITEMS)) {
        val id = item.string(Mrp.CI_IDENTIFIER)
        if (id != null && current.itemId != null && id != current.itemId) continue
        current = current.mergeMedia(item)
    }
    return current
}

/** Merge partial MRP metadata, clearing old fields before applying the new item's values. */
internal fun NowPlaying.mergeMedia(
    item: ProtoMessage?,
    info: ProtoMessage? = null,
    nowSeconds: Double = System.currentTimeMillis() / 1000.0,
): NowPlaying {
    if (item == null && info == null) return this
    val meta = item?.message(Mrp.CI_METADATA)
    val id = item?.string(Mrp.CI_IDENTIFIER)
    val name = meta?.string(Mrp.META_TITLE) ?: info?.string(Mrp.NP_TITLE)
    val changed = if (id != null && itemId != null) {
        id != itemId
    } else {
        name != null && title != null && name != title
    }
    val base = if (changed) NowPlaying(appName = appName, playbackState = playbackState) else this
    val image = item?.bytes(Mrp.CI_ARTWORK_DATA)
    val length = meta?.double(Mrp.META_DURATION) ?: info?.double(Mrp.NP_DURATION) ?: base.duration
    val rate = meta?.double(Mrp.META_PLAYBACK_RATE)?.takeIf { it.isFinite() && it >= 0 }
        ?: base.playbackRate
    val sample = meta?.double(Mrp.META_ELAPSED)
        ?.takeIf { it.isFinite() && it >= 0 && (length == null || it <= length) }
    val elapsed = if (sample != null && playbackState == PlaybackState.PLAYING) {
        // The TV may have sampled the position long before we connected.
        val age = meta.double(Mrp.META_ELAPSED_TIMESTAMP)?.let { snapshotAge(nowSeconds, it) } ?: 0.0
        (sample + age * rate).coerceAtMost(length ?: Double.MAX_VALUE)
    } else sample
    return base.copy(
        itemId = id ?: base.itemId,
        title = name ?: base.title,
        artist = meta?.string(Mrp.META_TRACK_ARTIST) ?: meta?.string(Mrp.META_SUBTITLE)
            ?: info?.string(Mrp.NP_ARTIST) ?: base.artist,
        album = meta?.string(Mrp.META_ALBUM) ?: info?.string(Mrp.NP_ALBUM) ?: base.album,
        artwork = when {
            image == null || image.contentEquals(base.artwork) -> base.artwork
            image.isEmpty() -> null
            else -> image
        },
        duration = length,
        elapsedTime = elapsed ?: info?.double(Mrp.NP_ELAPSED) ?: base.elapsedTime,
        playbackRate = rate,
    )
}

/** A queue reply may lag live playback. Only fill missing values, never rewind
 * a known playhead or carry timing across a player/episode change. */
internal fun NowPlaying.fillFromQueue(item: ProtoMessage, info: ProtoMessage?): NowPlaying {
    val cover = artwork ?: item.bytes(Mrp.CI_ARTWORK_DATA)?.takeIf { it.isNotEmpty() }
    if (position != null) return copy(artwork = cover)
    val id = item.string(Mrp.CI_IDENTIFIER)
    val name = item.message(Mrp.CI_METADATA)?.string(Mrp.META_TITLE) ?: info?.string(Mrp.NP_TITLE)
    if ((itemId == null || id != itemId) && (title.isNullOrBlank() || name != title)) {
        return copy(artwork = cover)
    }
    val matchingInfo = info?.takeIf { it.string(Mrp.NP_TITLE)?.let { t -> t == title } != false }
    val sample = NowPlaying(playbackState = playbackState, playbackRate = playbackRate)
        .mergeMedia(item, matchingInfo)
    val length = duration?.takeIf { it.isFinite() && it > 0 }
        ?: sample.duration?.takeIf { it.isFinite() && it > 0 }
    return copy(
        artwork = cover,
        duration = length,
        elapsedTime = elapsedTime?.takeIf { it.isFinite() && it >= 0 }
            ?: sample.elapsedTime?.takeIf { it.isFinite() && it >= 0 },
    )
}

// Accept Apple (2001) and Unix timestamps, ignoring future and stale samples.
private fun snapshotAge(now: Double, timestamp: Double): Double {
    val delta = now - timestamp
    val appleAge = delta - 978_307_200.0
    val valid = 0.0..43_200.0
    return when {
        appleAge in valid -> appleAge
        delta in valid -> delta
        else -> 0.0
    }
}
