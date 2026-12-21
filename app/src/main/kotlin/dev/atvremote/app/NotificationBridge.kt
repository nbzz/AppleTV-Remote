package dev.atvremote.app

import android.graphics.Bitmap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * What the media notification needs in order to draw itself.
 *
 * A flattened copy rather than the live [UiState]: the service has no business
 * knowing about screens or pairing, and the playhead has to be sampled at a
 * known instant to be useful to the system's scrubber.
 */
data class NowPlayingSnapshot(
    val deviceName: String,
    val token: Long,
    /** Non-null for a plain connection notification without media controls. */
    val status: String?,
    val positionAt: Long,
    /** Null while connected with nothing playing. */
    val title: String?,
    val artist: String?,
    val album: String?,
    val artwork: Bitmap?,
    val canPrevious: Boolean,
    val canNext: Boolean,
    val rate: Float,
    val playing: Boolean,
    /** Playhead in seconds when this snapshot was taken. */
    val position: Double?,
    /** Item length in seconds, null when the device reports none. */
    val duration: Double?,
    /** Level in 0..1, or null when the Apple TV cannot route volume. */
    val volume: Double?,
    val supportsRewind: Boolean = false,
    val supportsForward: Boolean = false,
) {
    val active get() = status == null
    val canSeek get() = active && duration != null && position != null

    val canRewind get() = canSeek || (active && supportsRewind)
    val canForward get() = canSeek || (active && supportsForward)

    // The system fills missing track slots first, then the expanded row.
    val timedButtons: List<MediaButton> get() = when {
        !canRewind && !canForward -> emptyList()
        !canRewind -> listOf(MediaButton.FORWARD)
        !canForward -> listOf(MediaButton.REWIND)
        canPrevious && !canNext -> listOf(MediaButton.FORWARD, MediaButton.REWIND)
        else -> listOf(MediaButton.REWIND, MediaButton.FORWARD)
    }

    val buttons: List<MediaButton> get() = buildList {
        if (!active) return@buildList
        if (canPrevious) add(MediaButton.PREVIOUS)
        if (canRewind) add(MediaButton.REWIND)
        add(if (playing) MediaButton.PAUSE else MediaButton.PLAY)
        if (canForward) add(MediaButton.FORWARD)
        if (canNext) add(MediaButton.NEXT)
    }
}

/** What a notification can ask the Apple TV to do. */
sealed interface RemoteCommand {
    /** Typed into the shade's reply field while the TV has a field focused. */
    data class SendText(val text: String) : RemoteCommand
    data object ClearText : RemoteCommand

    data class SetPlaying(val playing: Boolean) : RemoteCommand
    data object Previous : RemoteCommand
    data object Next : RemoteCommand
    data class Skip(val seconds: Double) : RemoteCommand
    data class SeekTo(val seconds: Double) : RemoteCommand
    data class SetVolume(val level: Double) : RemoteCommand
    /** Positive raises, negative lowers; the system's own volume convention. */
    data class AdjustVolume(val direction: Int) : RemoteCommand
}

/**
 * Handoff between the view model, which owns the connection, and the
 * notifications, which cannot reach it.
 *
 * Process-wide state rather than binder plumbing: both live in the same
 * process, and the foreground service is what keeps that process alive.
 */
object NotificationBridge {

    private val _snapshot = MutableStateFlow<NowPlayingSnapshot?>(null)

    /** Null means there is nothing to show, which stops the service. */
    val snapshot: StateFlow<NowPlayingSnapshot?> = _snapshot.asStateFlow()

    @Volatile
    private var handler: ((RemoteCommand, Long) -> Unit)? = null

    fun publish(snapshot: NowPlayingSnapshot?) {
        _snapshot.value = snapshot
    }

    /** The view model claims command handling for as long as it is alive. */
    fun handleCommands(handler: ((RemoteCommand, Long) -> Unit)?) {
        this.handler = handler
    }

    /** Dropped when nothing is connected, which is the honest outcome. */
    fun send(command: RemoteCommand, token: Long) {
        handler?.invoke(command, token)
    }
}
