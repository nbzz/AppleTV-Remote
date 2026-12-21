package dev.atvremote.app

import dev.atvremote.protocol.companion.RtiSession
import dev.atvremote.protocol.mrp.PlaybackState
import kotlin.math.roundToInt

/** Shared by notification actions and MediaSession custom actions. */
enum class MediaButton(val icon: Int, val label: Int, val command: RemoteCommand) {
    PREVIOUS(R.drawable.ic_media_previous, R.string.previous_track, RemoteCommand.Previous),
    REWIND(R.drawable.ic_media_rewind, R.string.skip_back, RemoteCommand.Skip(-10.0)),
    PLAY(R.drawable.ic_media_play, R.string.play, RemoteCommand.SetPlaying(true)),
    PAUSE(R.drawable.ic_media_pause, R.string.pause, RemoteCommand.SetPlaying(false)),
    FORWARD(R.drawable.ic_media_forward, R.string.skip_forward, RemoteCommand.Skip(10.0)),
    NEXT(R.drawable.ic_media_next, R.string.next_track, RemoteCommand.Next);

    fun actionId(token: Long) = "dev.atvremote.app.$name.$token"
}

internal fun List<MediaButton>.compactIndices(): IntArray {
    val centre = indexOfFirst { it == MediaButton.PLAY || it == MediaButton.PAUSE }
    if (centre < 0) return intArrayOf()
    return listOf(0, centre, lastIndex).distinct().toIntArray()
}

internal fun RemoteCommand.seekDelta(position: Double, duration: Double): Double? {
    val target = when (this) {
        is RemoteCommand.Skip -> position + seconds
        is RemoteCommand.SeekTo -> seconds
        else -> return null
    }
    if (!position.isFinite() || !target.isFinite() || !duration.isFinite() || duration <= 0) return null
    return (target.coerceIn(0.0, duration) - position).takeUnless { it == 0.0 }
}

internal fun relativeSeconds(fraction: Float): Int =
    ((fraction.coerceIn(0f, 1f) - 0.5f) * 120f).roundToInt()

internal fun UiState.skipDelta(command: RemoteCommand, nowMs: Long): Double? {
    if (!canSeek) return (command as? RemoteCommand.Skip)?.seconds?.takeIf { canSkip(it) }
    return command.seekDelta(positionNow(nowMs) ?: return null, currentMedia?.position?.second ?: return null)
}

private fun UiState.canSkip(seconds: Double) = seconds.isFinite() &&
    ((seconds < 0 && canRewind) || (seconds > 0 && canForward))

/** Check again after the TV has replied to the text session refresh. */
internal fun UiState.acceptsField(session: RtiSession, token: Long): Boolean =
    screen is Screen.Remote && !offline && !reconnecting && fieldToken == token &&
        fieldSession?.sessionUuid.contentEquals(session.sessionUuid)

/** Recheck after any connection probe. An old button never belongs to a new item. */
internal fun UiState.accepts(command: RemoteCommand, token: Long): Boolean {
    if (screen !is Screen.Remote || offline || reconnecting) return false
    if (command is RemoteCommand.SendText || command == RemoteCommand.ClearText) {
        return textFieldFocused && fieldToken == token &&
            (command !is RemoteCommand.SendText || command.text.isNotEmpty())
    }
    if (!activePlayer || mediaToken != token) return false
    return when (command) {
        RemoteCommand.Next -> canNext
        RemoteCommand.Previous -> canPrevious
        is RemoteCommand.Skip -> canSkip(command.seconds)
        is RemoteCommand.SeekTo -> canSeek && command.seconds.isFinite()
        is RemoteCommand.SetVolume -> capabilities?.volume == true && command.level in 0.0..1.0
        is RemoteCommand.AdjustVolume -> capabilities?.volume == true &&
            (command.direction == 1 || command.direction == -1)
        is RemoteCommand.SetPlaying -> true
        is RemoteCommand.SendText, RemoteCommand.ClearText -> false
    }
}

internal enum class PlaybackAction { PLAY, PAUSE, TOGGLE, IGNORE }

/** Only use a toggle when the last confirmed state is the opposite of the request. */
internal class PlaybackRequests {
    private var lastToken: Long? = null
    private var lastRequest = false
    private var lastAt = 0L

    @Synchronized
    fun decide(state: UiState, play: Boolean, now: Long): PlaybackAction {
        if (!state.activePlayer) return PlaybackAction.IGNORE
        val known = state.currentMedia?.playbackState
        val action = when {
            play && state.capabilities?.play == true -> PlaybackAction.PLAY
            !play && state.capabilities?.pause == true -> PlaybackAction.PAUSE
            play && known == PlaybackState.PAUSED -> PlaybackAction.TOGGLE
            !play && known == PlaybackState.PLAYING -> PlaybackAction.TOGGLE
            else -> return PlaybackAction.IGNORE
        }
        // A player's capability flags may change ahead of its state update.
        if (action == PlaybackAction.TOGGLE && lastToken == state.mediaToken &&
            lastRequest == play && now - lastAt < 1500L
        ) return PlaybackAction.IGNORE
        lastToken = state.mediaToken
        lastRequest = play
        lastAt = now
        return action
    }
}
