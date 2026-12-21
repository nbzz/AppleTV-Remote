package dev.atvremote.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.media.MediaMetadata
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Media notification for whatever the Apple TV is playing.
 *
 * The point of a service is not the notification itself but the process: a
 * foreground service is what keeps the Companion and MRP connections alive
 * once the app leaves the screen, which is exactly when a notification is
 * worth having.
 *
 * The scrubber and the buttons in the system's media controls are driven by
 * the [MediaSession], not by the notification's own actions — those are the
 * fallback for older shades — so both are kept in step.
 */
class NowPlayingService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var session: MediaSession

    private var displayed: NowPlayingSnapshot? = null
    private var volumeProvider: VolumeProvider? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()

        session = MediaSession(this, "RemoteForAppleTv")
        session.setSessionActivity(openApp())
        scope.launch {
            NotificationBridge.snapshot.collectLatest { snapshot ->
                if (snapshot == null) {
                    session.isActive = false
                    displayed = null
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else {
                    val previous = displayed
                    if (snapshot == previous) return@collectLatest
                    // Volume ticks need no new bitmap or notification.
                    if (previous != null && previous.copy(volume = snapshot.volume) == snapshot) {
                        displayed = snapshot
                        applyVolume(snapshot.volume, snapshot.token)
                        return@collectLatest
                    }
                    apply(snapshot)
                    notificationManager().notify(NOTIFICATION_ID, notification(snapshot))
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val snapshot = NotificationBridge.snapshot.value
        if (snapshot == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION_ID, notification(snapshot))
        if (snapshot != displayed) apply(snapshot)
        intent?.action?.let { dispatchButton(it, snapshot) }
        return START_NOT_STICKY
    }

    private fun dispatchButton(action: String, snapshot: NowPlayingSnapshot) {
        val button = snapshot.buttons.firstOrNull { it.actionId(snapshot.token) == action } ?: return
        NotificationBridge.send(button.command, snapshot.token)
    }

    private fun callbacks(token: Long) = object : MediaSession.Callback() {
        private fun send(command: RemoteCommand) = NotificationBridge.send(command, token)
        override fun onPlay() = send(RemoteCommand.SetPlaying(true))
        override fun onPause() = send(RemoteCommand.SetPlaying(false))
        override fun onRewind() = send(MediaButton.REWIND.command)
        override fun onFastForward() = send(MediaButton.FORWARD.command)
        override fun onSkipToPrevious() = send(RemoteCommand.Previous)
        override fun onSkipToNext() = send(RemoteCommand.Next)
        override fun onSeekTo(pos: Long) = send(RemoteCommand.SeekTo(pos / 1000.0))
        override fun onCustomAction(action: String, extras: Bundle?) {
            displayed?.takeIf { it.token == token }?.let { dispatchButton(action, it) }
        }
    }

    override fun onDestroy() {
        session.isActive = false
        session.release()
        scope.cancel()
        super.onDestroy()
    }

    /** Push the snapshot into the session, which is what the shade reads. */
    private fun apply(snapshot: NowPlayingSnapshot) {
        val previous = displayed
        displayed = snapshot
        if (!snapshot.active) {
            session.isActive = false
            session.setPlaybackState(null)
            session.setMetadata(null)
            session.setCallback(null)
            applyVolume(null, snapshot.token)
            return
        }
        if (previous?.token != snapshot.token || !previous.active) {
            session.setCallback(callbacks(snapshot.token))
            applyVolume(null, snapshot.token)
        }
        val metadata = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, snapshot.title ?: snapshot.deviceName)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, snapshot.artist ?: snapshot.deviceName)
            .putString(MediaMetadata.METADATA_KEY_ALBUM, snapshot.album)
            .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, snapshot.artwork)
        // A duration only means something alongside a position; without one the
        // system hides the scrubber, which beats drawing a bar that cannot move.
        snapshot.duration?.let {
            metadata.putLong(MediaMetadata.METADATA_KEY_DURATION, (it * 1000).toLong())
        }
        session.setMetadata(metadata.build())

        var actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE
        if (snapshot.canPrevious) actions = actions or PlaybackState.ACTION_SKIP_TO_PREVIOUS
        if (snapshot.canNext) actions = actions or PlaybackState.ACTION_SKIP_TO_NEXT
        // Both halves are needed: seeking is relative to the current playhead,
        // so advertising it without one gives the shade a scrubber whose every
        // drag is silently discarded.
        if (snapshot.canSeek) actions = actions or PlaybackState.ACTION_SEEK_TO
        if (snapshot.canRewind) actions = actions or PlaybackState.ACTION_REWIND
        if (snapshot.canForward) actions = actions or PlaybackState.ACTION_FAST_FORWARD

        val playback = PlaybackState.Builder()
            .setActions(actions)
            .setState(
                if (snapshot.playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                snapshot.position?.let { (it * 1000).toLong() } ?: PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                snapshot.rate,
                snapshot.positionAt,
            )
        for (button in snapshot.timedButtons) {
            playback.addCustomAction(button.actionId(snapshot.token), getString(button.label), button.icon)
        }
        session.setPlaybackState(playback.build())
        applyVolume(snapshot.volume, snapshot.token)
        session.isActive = true
    }

    /**
     * Expose volume as a remote one when the Apple TV can route it, which puts
     * a slider in the media controls. When it cannot, the session falls back to
     * local so the phone's own volume keys behave normally.
     */
    private fun applyVolume(level: Double?, token: Long) {
        if (level == null) {
            if (volumeProvider != null) {
                volumeProvider = null
                session.setPlaybackToLocal(android.media.AudioAttributes.Builder().build())
            }
            return
        }

        val steps = (level * VOLUME_STEPS).toInt().coerceIn(0, VOLUME_STEPS)
        val existing = volumeProvider
        if (existing != null) {
            if (existing.currentVolume != steps) existing.currentVolume = steps
            return
        }

        val provider = object : VolumeProvider(VOLUME_CONTROL_ABSOLUTE, VOLUME_STEPS, steps) {
            override fun onSetVolumeTo(volume: Int) {
                if (volume !in 0..VOLUME_STEPS) return
                currentVolume = volume
                NotificationBridge.send(RemoteCommand.SetVolume(volume / VOLUME_STEPS.toDouble()), token)
            }

            override fun onAdjustVolume(direction: Int) {
                NotificationBridge.send(RemoteCommand.AdjustVolume(direction), token)
            }
        }
        volumeProvider = provider
        session.setPlaybackToRemote(provider)
    }

    private fun notification(snapshot: NowPlayingSnapshot): Notification {
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(openApp())
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
        if (!snapshot.active) {
            // Retain the connection service, but leave the media player slot free.
            return builder.setContentTitle(snapshot.deviceName)
                .setContentText(snapshot.status)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .build()
        }
        val buttons = snapshot.buttons
        builder.setContentTitle(snapshot.title)
            .setContentText(snapshot.artist ?: snapshot.deviceName)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(snapshot.playing)
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(session.sessionToken)
                    .setShowActionsInCompactView(*buttons.compactIndices())
            )
        for (button in buttons) {
            builder.addAction(action(button.icon, getString(button.label), button.actionId(snapshot.token)))
        }
        if (snapshot.artist != null) builder.setSubText(snapshot.deviceName)
        snapshot.artwork?.let { builder.setLargeIcon(it) }
        return builder.build()
    }

    private fun action(icon: Int, title: String, action: String): Notification.Action {
        val intent = Intent(this, NowPlayingService::class.java).setAction(action)
        val pending = PendingIntent.getService(
            this,
            action.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Action.Builder(
            android.graphics.drawable.Icon.createWithResource(this, icon),
            title,
            pending,
        ).build()
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java)
            .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun notificationManager() = getSystemService(NotificationManager::class.java)

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_nowplaying),
            // Media controls are glanceable, not interruptive.
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notif_channel_nowplaying_desc)
            setShowBadge(false)
        }
        notificationManager().createNotificationChannel(channel)
    }

    companion object {
        private const val CHANNEL_ID = "now_playing_v2"
        private const val NOTIFICATION_ID = 1
        private const val VOLUME_STEPS = 20
    }
}
