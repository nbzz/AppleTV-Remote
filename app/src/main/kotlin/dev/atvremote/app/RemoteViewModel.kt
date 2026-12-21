package dev.atvremote.app

import android.app.Application
import android.widget.Toast
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.atvremote.protocol.companion.AppInfo
import dev.atvremote.protocol.companion.AppleTvRemote
import dev.atvremote.protocol.companion.Button
import dev.atvremote.protocol.companion.CompanionClient
import dev.atvremote.protocol.companion.MediaCapabilities
import dev.atvremote.protocol.companion.TouchPhase
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import dev.atvremote.protocol.airplay.Ap2Session
import dev.atvremote.protocol.airplay.AirPlayAuth
import dev.atvremote.protocol.airplay.AirPlayConnection
import dev.atvremote.protocol.mrp.NowPlaying
import dev.atvremote.protocol.mrp.Track
import dev.atvremote.protocol.mrp.PlaybackState
import dev.atvremote.protocol.discovery.AppleTvDevice
import dev.atvremote.protocol.hap.HapException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Where the user currently is in the connect/pair/control flow. */
sealed interface Screen {
    data object DeviceList : Screen
    data class PinEntry(val device: AppleTvDevice, val forAirPlay: Boolean = false) : Screen
    data class Remote(val device: AppleTvDevice) : Screen
}

enum class RemotePanel {
    REMOTE, KEYBOARD, APPS;

    fun forLayout(landscape: Boolean) = if (landscape && this == REMOTE) APPS else this
}

data class UiState(
    val screen: Screen = Screen.DeviceList,
    val devices: List<AppleTvDevice> = emptyList(),
    val scanning: Boolean = false,
    val busy: Boolean = false,
    val apps: List<AppInfo> = emptyList(),
    val volume: Double? = null,
    /** Null until the device reports what it can actually control. */
    val capabilities: MediaCapabilities? = null,
    val panel: RemotePanel = RemotePanel.REMOTE,
    /** Text currently in the focused field on the TV, null if none is focused. */
    val fieldText: String? = null,
    /**
     * Whether the TV itself reports a focused field, as opposed to the user
     * having opened the keyboard by hand.
     */
    val textFieldFocused: Boolean = false,
    val fieldToken: Long = System.nanoTime(),
    val mediaToken: Long = System.nanoTime(),
    val checkingField: Boolean = false,
    val nowPlaying: NowPlaying? = null,
    val rejectedTracks: Set<Track> = emptySet(),
    /** Playhead in seconds as of [playheadAt], or null if none is known. */
    val playhead: Double? = null,
    val playheadAt: Long = 0L,
    val playheadRate: Double = 0.0,
    val artwork: Bitmap? = null,
    val airplayPaired: Boolean = false,
    val nowPlayingError: String? = null,
    val reconnecting: Boolean = false,
    val offline: Boolean = false,
    /** True while the one-shot startup auto-connect is in flight. */
    val autoConnecting: Boolean = false,
    /** The device to offer a wake-and-retry for after a failed connect. */
    val wakeTarget: AppleTvDevice? = null,
    val padSettings: PadSettings = PadSettings(),
    val error: String? = null,
    val pairedKeys: Set<String> = emptySet(),
) {
    fun togglePanel(target: RemotePanel): UiState =
        copy(panel = if (panel == target) RemotePanel.REMOTE else target)

    // An update for an already focused TV field must not reopen a keyboard
    // the user has dismissed or replaced with the app grid.
    fun withTextFocus(text: String?): UiState = copy(
        panel = when {
            text != null && !textFieldFocused -> RemotePanel.KEYBOARD
            text == null && panel == RemotePanel.KEYBOARD -> RemotePanel.REMOTE
            else -> panel
        },
        fieldToken = if ((text != null) != textFieldFocused) System.nanoTime() else fieldToken,
        textFieldFocused = text != null, fieldText = text, checkingField = false,
    )

    // Infuse may retain a paused playhead after clearing the current item.
    // Keep genuine pauses and allow a playing stream to lack a title.
    val currentMedia: NowPlaying? get() = nowPlaying?.takeIf {
        when (it.playbackState) {
            PlaybackState.STOPPED -> false
            PlaybackState.PLAYING, PlaybackState.SEEKING -> true
            else -> !it.title.isNullOrBlank() || !it.artist.isNullOrBlank() || it.artwork?.isNotEmpty() == true
        }
    }

    val activePlayer get() = airplayPaired && !offline && !reconnecting &&
        when (currentMedia?.playbackState) {
            PlaybackState.PLAYING, PlaybackState.PAUSED, PlaybackState.SEEKING -> true
            else -> false
        }

    val canSeek get() = activePlayer && playhead != null && nowPlaying?.position != null
    val canPrevious get() = canNavigate(Track.PREVIOUS)
    val canNext get() = canNavigate(Track.NEXT)

    fun companionSupports(track: Track) = when (track) {
        Track.NEXT -> capabilities?.nextTrack == true
        Track.PREVIOUS -> capabilities?.previousTrack == true
    }

    fun canNavigate(track: Track) = activePlayer && track !in rejectedTracks &&
        (companionSupports(track) || nowPlaying?.navigation?.command(track) != null)

    fun sameItem(other: NowPlaying?) = nowPlaying?.appName == other?.appName &&
        nowPlaying?.itemId == other?.itemId && nowPlaying?.title == other?.title
}

/**
 * The playhead right now, carried forward from the last anchor.
 *
 * The Apple TV reports a position occasionally, not every second, so the
 * scrubber has to run the clock itself between updates.
 */
fun UiState.positionNow(nowMs: Long = SystemClock.elapsedRealtime()): Double? {
    val base = playhead ?: return null
    val since = (nowMs - playheadAt).coerceAtLeast(0) / 1000.0
    return (base + since * playheadRate).coerceAtMost(nowPlaying?.position?.second ?: Double.MAX_VALUE)
}

/**
 * Fold in a now-playing update, re-anchoring the playhead only when the device
 * reports a new one or playback starts or stops. Re-anchoring on every message
 * would let a metadata-only update — fresh artwork, say — rewind the scrubber
 * to a position sampled seconds ago.
 */
fun UiState.withNowPlaying(playing: NowPlaying?, nowMs: Long = SystemClock.elapsedRealtime()): UiState {
    if (playing == null) {
        return copy(
            nowPlaying = null, rejectedTracks = emptySet(), artwork = null,
            mediaToken = System.nanoTime(), playhead = null, playheadRate = 0.0,
        )
    }
    val updated = copy(
        nowPlaying = playing,
        mediaToken = if (sameItem(playing) && nowPlaying?.playbackState != PlaybackState.STOPPED)
            mediaToken else System.nanoTime(),
        rejectedTracks = if (sameItem(playing)) rejectedTracks else emptySet(),
        artwork = artwork.takeIf { playing.artwork === nowPlaying?.artwork },
    )
    val rate = if (playing.playbackState == PlaybackState.PLAYING) playing.playbackRate else 0.0
    val newItem = if (playing.itemId != null && nowPlaying?.itemId != null) {
        playing.itemId != nowPlaying.itemId
    } else {
        nowPlaying?.title != null && playing.title != nowPlaying.title
    }
    val resampled = newItem || playing.position?.first != nowPlaying?.position?.first
    if (!resampled && rate == playheadRate) return updated
    return updated.copy(
        playhead = if (resampled) playing.position?.first else positionNow(nowMs),
        playheadAt = nowMs,
        playheadRate = rate,
    )
}

class RemoteViewModel(app: Application) : AndroidViewModel(app) {

    private val discovery = NsdDiscovery(app)
    private val store = CredentialStore(app)

    /** Sent during pairing; it is what the Apple TV lists us as. */
    private val deviceName = app.ownDeviceName()

    /** Network work outlives individual composables, so it gets its own scope. */
    private val netScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // A Link lives for one user selection, across any number of socket replacements.
    private class Link(@Volatile var device: AppleTvDevice, parent: CoroutineScope) {
        val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
        val gate = RecoveryGate<AppleTvRemote?>(scope)
        @Volatile var control: AppleTvRemote? = null
        @Volatile var opening: AppleTvRemote? = null
        @Volatile var media: Ap2Session? = null
        var recovery: Job? = null
        var mediaRetry: Job? = null
        var mediaFailures = 0
        @Volatile var lastVerified: Long? = null
    }

    @Volatile private var link: Link? = null
    private val remote get() = link?.control
    @Volatile private var foreground = false
    private var airplayConnection: AirPlayConnection? = null
    private var airplayPairing: AirPlayAuth.AirPlayPairing? = null
    private var pairingClient: CompanionClient? = null
    private var pairingSession: CompanionClient.PairingSession? = null

    private val padInput = Channel<PadEvent>(Channel.UNLIMITED)
    private val padPrefs = app.getSharedPreferences("pad", Application.MODE_PRIVATE)
    private val _state = MutableStateFlow(UiState(padSettings = PadSettings(
        sensitivity = padPrefs.getFloat("sensitivity", 1f).coerceIn(.5f, 2f),
        protectPlayback = padPrefs.getBoolean("protectPlayback", true),
    )))
    val state: StateFlow<UiState> = _state.asStateFlow()

    /** Whether the media notification's service has been asked to run. */
    private var notificationRunning = false

    /** Guards the one-shot startup auto-connect. */
    private var autoConnectAttempted = false

    /** Last prompt posted, so an unchanged one is not reposted on every update. */
    private var keyboardPrompt: Pair<Long, String?>? = null
    private val playbackRequests = PlaybackRequests()

    init {
        dev.atvremote.protocol.Log.enabled = BuildConfig.WIRE_LOGGING
        NotificationBridge.handleCommands(::handleRemoteCommand)
        viewModelScope.launch {
            _state.collect {
                syncNotification(it)
                syncKeyboardNotification(it)
            }
        }
        // Decode once for both the card and the system session. The protocol
        // reuses the same byte array when the cover has not changed.
        viewModelScope.launch {
            state.map { it.nowPlaying?.artwork }.distinctUntilChanged().collectLatest { bytes ->
                if (bytes == null) return@collectLatest
                val bitmap = withContext(Dispatchers.Default) {
                    runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
                }
                _state.update { if (it.nowPlaying?.artwork === bytes) it.copy(artwork = bitmap) else it }
            }
        }
        drainTouchInput()
        autoConnectIfSingle()
        scan()
    }

    // ----------------------------------------------------- media notification

    /**
     * Mirror the connection into the notification.
     *
     * The service cannot reach the Apple TV itself, so it is handed a flat
     * snapshot and sends commands back the other way.
     *
     * It runs for as long as the remote is connected rather than only while
     * something plays. Two reasons: Android 12 forbids starting a foreground
     * service from the background, so waiting for playback would mean the
     * notification could never appear unless the app happened to be open; and
     * the foreground service is itself what keeps the connections alive once
     * the app leaves the screen.
     */
    private fun syncNotification(state: UiState) {
        val device = (state.screen as? Screen.Remote)?.device
        if (device == null) {
            // A null snapshot is the service's cue to stop itself.
            if (notificationRunning) {
                notificationRunning = false
                NotificationBridge.publish(null)
            }
            return
        }

        val playing = state.currentMedia?.takeIf { state.activePlayer }
        val labels = playing?.mediaLabels()
        val status = when {
            state.reconnecting -> str(R.string.reconnecting)
            state.offline -> str(R.string.notif_disconnected)
            playing != null -> null
            state.nowPlayingError != null -> str(R.string.notif_media_unavailable)
            else -> str(R.string.notif_connected)
        }
        NotificationBridge.publish(
            NowPlayingSnapshot(
                deviceName = device.name,
                token = state.mediaToken,
                status = status,
                positionAt = if (state.canSeek) state.playheadAt else 0L,
                title = labels?.title ?: playing?.let { str(R.string.now_playing) },
                artist = labels?.subtitle ?: playing?.appName,
                album = playing?.album,
                artwork = state.artwork.takeIf { playing != null },
                canPrevious = playing != null && state.canPrevious,
                canNext = playing != null && state.canNext,
                rate = if (state.canSeek) state.playheadRate.toFloat() else 0f,
                playing = playing?.playbackState == PlaybackState.PLAYING,
                position = state.playhead.takeIf { state.canSeek },
                duration = playing?.position?.second?.takeIf { state.canSeek },
                volume = state.volume?.takeIf { playing != null && state.capabilities?.volume == true },
            )
        )

        if (!notificationRunning) {
            notificationRunning = true
            // Connecting always follows a tap, so this start is a foreground
            // one — but a race with the app being dismissed would otherwise
            // take the whole process down, and losing the notification is a
            // far better outcome than a crash.
            runCatching {
                ContextCompat.startForegroundService(
                    getApplication(),
                    Intent(getApplication(), NowPlayingService::class.java),
                )
            }.onFailure {
                notificationRunning = false
                android.util.Log.w("atv", "could not start the now-playing notification", it)
            }
        }
    }

    /**
     * Offer the keyboard for as long as the TV is asking for text.
     *
     * Repost on changes to clear the direct reply spinner. Never include
     * the contents of the field in the notification.
     */
    private fun syncKeyboardNotification(state: UiState) {
        val device = (state.screen as? Screen.Remote)?.device
        if (device == null || !state.textFieldFocused) {
            if (keyboardPrompt != null) {
                keyboardPrompt = null
                KeyboardNotification.hide(getApplication())
            }
            return
        }

        val prompt = state.fieldToken to state.fieldText
        if (prompt == keyboardPrompt) return
        keyboardPrompt = prompt
        KeyboardNotification.show(getApplication(), device.name, state.fieldToken)
    }

    private fun handleRemoteCommand(request: RemoteCommand, token: Long) {
        if (!state.value.accepts(request, token)) return
        val received = SystemClock.elapsedRealtime()
        // Never retry an ambiguous result or apply a delayed action to a new session.
        command(retry = false) {
            val current = state.value
            val now = SystemClock.elapsedRealtime()
            if (remote !== this || !current.accepts(request, token) || now - received > 3000L) return@command
            when (request) {
                is RemoteCommand.SetPlaying -> when (playbackRequests.decide(current, request.playing, now)) {
                    PlaybackAction.PLAY -> play()
                    PlaybackAction.PAUSE -> pause()
                    PlaybackAction.TOGGLE -> press(Button.PLAY_PAUSE)
                    PlaybackAction.IGNORE -> Unit
                }
                RemoteCommand.Previous -> navigateTrack(Track.PREVIOUS, current)
                RemoteCommand.Next -> navigateTrack(Track.NEXT, current)
                is RemoteCommand.Skip, is RemoteCommand.SeekTo -> {
                    val position = current.positionNow(now) ?: return@command
                    val duration = current.currentMedia?.position?.second ?: return@command
                    val delta = request.seekDelta(position, duration) ?: return@command
                    skipBy(delta)
                    nudgePlayhead(delta, token, current.playheadAt)
                }
                is RemoteCommand.SetVolume -> {
                    setVolume(request.level)
                    refreshVolume()
                }
                is RemoteCommand.AdjustVolume -> {
                    press(if (request.direction > 0) Button.VOLUME_UP else Button.VOLUME_DOWN)
                    refreshVolume()
                }
                is RemoteCommand.SendText -> submitText(request.text)
            }
        }
    }

    fun dismissError() = _state.update { it.copy(error = null) }

    /**
     * Straight into the remote when exactly one pairing exists — the common
     * single-TV case; the back arrow on the remote returns to the list. With
     * two or more pairings the choice stays with the user. Runs once per app
     * start: re-running it after a failed connect would loop.
     */
    private fun autoConnectIfSingle() {
        if (autoConnectAttempted) return
        autoConnectAttempted = true
        val last = store.loadLastDevice() ?: return
        val keys = store.pairedKeys()
        if (keys.size == 1 && last.credentialKey in keys) {
            // Hold the list back while the automatic connect runs, so the
            // user never sees the device screen flash past on the way to the
            // remote.
            _state.update { it.copy(autoConnecting = true) }
            connect(last)
        }
    }

    fun scan() {
        _state.update { it.copy(scanning = true, error = null) }

        // The last device connected to appears immediately, ahead of any
        // discovery answer — stored credentials make it tappable right away.
        store.loadLastDevice()?.let { last ->
            _state.update { s ->
                if (s.devices.any { it.credentialKey == last.credentialKey }) s
                else s.copy(
                    devices = s.devices + last,
                    pairedKeys = s.pairedKeys + last.credentialKey,
                )
            }
        }

        viewModelScope.launch {
            val found = runCatching { discovery.scan(5000, ::onDeviceResolved) }
                .getOrDefault(emptyList())
            _state.update { s ->
                // A paired device that is asleep will not answer discovery;
                // keep it listed rather than dropping it off the screen.
                val last = store.loadLastDevice()
                val merged = if (last != null && found.none { it.credentialKey == last.credentialKey }) {
                    found + last
                } else found
                s.copy(
                    scanning = false,
                    devices = merged,
                    pairedKeys = merged.filter { store.isPaired(it.credentialKey) }
                        .map { it.credentialKey }.toSet(),
                )
            }
        }
    }

    /** Merge a freshly resolved device into the list without duplicates. */
    private fun onDeviceResolved(device: AppleTvDevice) {
        _state.update { s ->
            if (s.devices.any { it.credentialKey == device.credentialKey }) s
            else s.copy(
                devices = s.devices + device,
                pairedKeys = if (store.isPaired(device.credentialKey)) {
                    s.pairedKeys + device.credentialKey
                } else s.pairedKeys,
            )
        }
    }

    /** Connect if already paired, otherwise begin pair-setup. */
    fun select(device: AppleTvDevice) {
        val credentials = store.load(device.credentialKey)
        if (credentials != null) connect(device) else startPairing(device)
    }

    private fun startPairing(device: AppleTvDevice) {
        _state.update { it.copy(busy = true, error = null) }
        netScope.launch {
            try {
                val client = CompanionClient(device.address, device.port, netScope)
                client.connect()
                pairingSession = client.startPairing(deviceName)
                pairingClient = client
                _state.update { it.copy(busy = false, screen = Screen.PinEntry(device)) }
            } catch (e: Exception) {
                closePairing()
                _state.update { it.copy(busy = false, error = str(R.string.err_pairing_start, e.message ?: "")) }
            }
        }
    }

    fun submitPin(device: AppleTvDevice, pin: String) {
        if ((_state.value.screen as? Screen.PinEntry)?.forAirPlay == true) {
            submitAirPlayPin(device, pin)
            return
        }
        val session = pairingSession ?: return
        _state.update { it.copy(busy = true, error = null) }
        netScope.launch {
            try {
                val credentials = session.complete(pin)
                store.save(device.credentialKey, credentials)
                closePairing()
                connect(device)
            } catch (e: Exception) {
                closePairing()
                _state.update {
                    it.copy(busy = false, screen = Screen.DeviceList, error = e.message ?: str(R.string.err_pairing_failed))
                }
            }
        }
    }

    private fun submitAirPlayPin(device: AppleTvDevice, pin: String) {
        val pairing = airplayPairing ?: return
        _state.update { it.copy(busy = true, error = null) }
        netScope.launch {
            try {
                val credentials = pairing.complete(pin)
                store.saveAirPlay(device.credentialKey, credentials)
                closeAirPlayPairing()
                _state.update {
                    it.copy(busy = false, screen = Screen.Remote(device), airplayPaired = true)
                }
                link?.let { startNowPlaying(it) }
            } catch (e: Exception) {
                closeAirPlayPairing()
                _state.update {
                    it.copy(
                        busy = false,
                        autoConnecting = false,
                        wakeTarget = null,
                        screen = Screen.Remote(device),
                        error = e.message ?: str(R.string.err_airplay_pairing_failed),
                    )
                }
            }
        }
    }

    fun cancelPairing() {
        closePairing()
        closeAirPlayPairing()
        val screen = _state.value.screen
        val back = if (screen is Screen.PinEntry && screen.forAirPlay) {
            Screen.Remote(screen.device)
        } else {
            Screen.DeviceList
        }
        _state.update { it.copy(screen = back, busy = false) }
    }

    private fun closePairing() {
        runCatching { pairingClient?.close() }
        pairingClient = null
        pairingSession = null
    }

    @Synchronized
    fun setForeground(visible: Boolean) {
        foreground = visible
        val owner = link ?: return
        if (visible) {
            owner.mediaFailures = 0
            checkConnection(owner)
        } else {
            // Keep working sockets for lock-screen controls. No retry loop in the background.
            owner.lastVerified = null
            owner.recovery?.cancel()
            owner.mediaRetry?.cancel()
        }
    }

    @Synchronized
    fun networkChanged() {
        if (!foreground) return
        link?.let {
            it.mediaFailures = 0
            checkConnection(it)
        }
    }

    /** Register the probe before returning to the UI so the first tap can join it. */
    @Synchronized
    private fun checkConnection(owner: Link) {
        if (!foreground || link !== owner || state.value.screen !is Screen.Remote) return
        owner.recovery?.cancel()
        val first = owner.gate.start { recover(owner, verify = true) }
        owner.recovery = owner.scope.launch {
            var connected = first.await()
            for (pause in listOf(1000L, 3000L)) {
                if (connected?.isConnected == true && owner.control === connected) break
                delay(pause)
                if (!foreground || link !== owner || state.value.screen !is Screen.Remote) return@launch
                connected = ready(owner)
            }
        }
    }

    private suspend fun ready(owner: Link): AppleTvRemote? {
        if (link !== owner || state.value.screen !is Screen.Remote) return null
        // Lock-screen commands have no Activity.onResume callback. Probe
        // the first command of a burst, without a periodic background timer.
        val verify = needsBackgroundCheck(foreground, owner.lastVerified, SystemClock.elapsedRealtime())
        val pending = owner.gate.pending()
        val current = owner.control
        val r = when {
            pending != null -> pending.await()
            !verify && current?.isConnected == true -> current
            else -> owner.gate.start { recover(owner, verify = verify) }.await()
        }
        return r?.takeIf { link === owner && owner.control === it && it.isConnected }
    }

    private suspend fun establish(
        owner: Link,
        device: AppleTvDevice,
        credentials: dev.atvremote.protocol.hap.Credentials,
    ): AppleTvRemote {
        val r = AppleTvRemote(device.address, device.port, credentials, owner.scope, deviceName)
        owner.opening = r
        fun current() = link === owner && (owner.control === r || owner.opening === r)
        r.onDisconnect = {
            synchronized(this) {
                if (link === owner && owner.control === r) {
                    owner.control = null
                    r.close()
                    stopMedia(owner)
                    _state.update { it.disconnected() }
                    checkConnection(owner)
                }
            }
        }
        r.onTextFocus = { session ->
            _state.update { st ->
                if (current()) st.withTextFocus(session?.textBeforeCursor) else st
            }
        }
        r.onCapabilities = { caps ->
            _state.update { if (current()) it.copy(capabilities = caps) else it }
            if (caps.volume && remote === r) refreshVolume()
        }
        try {
            withTimeoutOrNull(6500) {
                r.connect(timeoutMs = 1800)
                currentCoroutineContext().ensureActive()
                if (!r.isConnected) throw java.io.IOException("closed")
                r
            } ?: throw java.io.IOException("connection timed out")
            return r
        } catch (e: Exception) {
            owner.opening = null
            r.close()
            throw e
        }
    }

    private fun UiState.disconnected() = withNowPlaying(null).copy(
        offline = true, capabilities = null, volume = null, textFieldFocused = false,
        fieldText = null, checkingField = false, panel = RemotePanel.REMOTE,
    )

    /** All socket changes go through the selected TV's gate. */
    private suspend fun recover(owner: Link, verify: Boolean = false, initial: Boolean = false): AppleTvRemote? {
        if (link !== owner) return null
        val old = owner.control
        if (old != null && old.isConnected) {
            if (!verify) return old
            val live = runCatching { old.probe() }.isSuccess
            currentCoroutineContext().ensureActive()
            if (live && old === remote && old.isConnected) {
                owner.lastVerified = SystemClock.elapsedRealtime()
                startNowPlaying(owner)
                if (state.value.capabilities?.volume == true) refreshVolume()
                return old
            }
        }
        val known = owner.device
        synchronized(this) {
            if (link !== owner) return null
            owner.control = null
            old?.close()
            stopMedia(owner)
            _state.update { it.disconnected().copy(reconnecting = !initial) }
        }
        try {
            val credentials = store.load(known.credentialKey) ?: throw java.io.IOException("not connected")
            val (device, r) = connectToDevice(known, discovery::find) {
                establish(owner, it, credentials)
            }
            synchronized(this) {
                if (link !== owner || !r.isConnected) {
                    r.close()
                    throw java.io.IOException("closed")
                }
                owner.device = device
                owner.control = r
                owner.lastVerified = SystemClock.elapsedRealtime()
                owner.opening = null
                owner.mediaFailures = 0
                store.saveLastDevice(device)
                _state.update {
                    it.copy(
                        busy = false, autoConnecting = false, wakeTarget = null,
                        screen = Screen.Remote(device), reconnecting = false, offline = false,
                        error = null, apps = if (initial) emptyList() else it.apps,
                        airplayPaired = store.isAirPlayPaired(device.credentialKey),
                    )
                }
            }
            startNowPlaying(owner)
            if (state.value.capabilities?.volume == true) refreshVolume()
            return r
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            synchronized(this) {
                if (link !== owner) return null
                owner.opening?.close()
                owner.opening = null
                if (initial) {
                    val stale = e is HapException
                    if (stale && !state.value.autoConnecting) forgetPairing(known)
                    _state.update {
                        it.copy(
                            busy = false, autoConnecting = false, reconnecting = false, offline = false,
                            wakeTarget = if (stale) null else known, screen = Screen.DeviceList,
                            error = if (stale) str(R.string.err_stale_pairing)
                            else str(R.string.err_connect, e.message ?: ""),
                        )
                    }
                } else {
                    // Never discard a pairing during automatic wake/network recovery.
                    _state.update { it.disconnected().copy(reconnecting = false) }
                }
            }
            return null
        }
    }

    /** Drop the Companion pairing and stop listing the device as paired. */
    private fun forgetPairing(device: AppleTvDevice) {
        store.forget(device.credentialKey)
        _state.update { it.copy(pairedKeys = it.pairedKeys - device.credentialKey) }
    }

    private fun str(id: Int, vararg args: Any?): String =
        getApplication<Application>().getString(id, *args)

    private fun isConnectionLost(e: Throwable): Boolean {
        val message = (e.message ?: "").lowercase()
        return e is java.io.IOException ||
            "broken pipe" in message ||
            "closed" in message ||
            "reset" in message ||
            "not connected" in message ||
            "timed out" in message
    }

    private fun friendlyError(e: Throwable): String =
        if (isConnectionLost(e)) str(R.string.err_lost_connection)
        else e.message ?: str(R.string.err_generic)

    @Synchronized
    private fun connect(device: AppleTvDevice) {
        if (store.load(device.credentialKey) == null) {
            startPairing(device)
            return
        }
        releaseLink()
        val owner = Link(device, netScope)
        link = owner
        _state.update { it.copy(busy = true, error = null) }
        owner.gate.start { recover(owner, initial = true) }
    }

    // ------------------------------------------------------- now playing

    private fun stopMedia(owner: Link) {
        owner.mediaRetry?.cancel()
        val session = owner.media
        owner.media = null
        session?.close()
    }

    @Synchronized
    private fun startNowPlaying(owner: Link) {
        if (link !== owner || owner.control == null || !state.value.airplayPaired ||
            state.value.screen !is Screen.Remote
        ) return
        val existing = owner.media
        if (existing != null && !existing.feedbackStale) return
        stopMedia(owner)
        val device = owner.device
        val credentials = store.loadAirPlay(device.credentialKey) ?: return
        val session = Ap2Session(device.address, credentials, owner.scope, deviceName)
        owner.media = session
        if (BuildConfig.DEBUG) session.onMediaDiagnostic = { android.util.Log.d("AtvMedia", it) }
        _state.update { it.withNowPlaying(null).copy(nowPlayingError = null) }
        session.onNowPlaying = { np ->
            synchronized(this) {
                if (link === owner && owner.media === session) {
                    owner.mediaFailures = 0
                    _state.update { it.withNowPlaying(np) }
                }
            }
        }
        session.onDisconnect = { cause -> mediaLost(owner, session, cause) }
        owner.scope.launch {
            try {
                session.connect()
                if (link !== owner || owner.media !== session) session.close()
            } catch (e: Exception) {
                mediaLost(owner, session, e)
                session.close()
            }
        }
    }

    @Synchronized
    private fun mediaLost(owner: Link, session: Ap2Session, cause: Throwable?) {
        if (link !== owner || owner.media !== session) return
        owner.media = null
        session.close()
        if (cause is HapException) {
            // Offer manual pairing without deleting stored credentials on a wake-up failure.
            _state.update { it.withNowPlaying(null).copy(airplayPaired = false) }
            return
        }
        _state.update { it.withNowPlaying(null).copy(nowPlayingError = cause?.message) }
        if (!foreground || owner.control == null || owner.mediaFailures >= 3) return
        val backoff = 1000L shl owner.mediaFailures
        owner.mediaFailures++
        owner.mediaRetry = owner.scope.launch {
            delay(backoff)
            if (foreground) startNowPlaying(owner)
        }
    }

    /** Begin the separate AirPlay pairing that now-playing requires. */
    fun startAirPlayPairing(device: AppleTvDevice) {
        _state.update { it.copy(busy = true, error = null) }
        netScope.launch {
            try {
                val connection = AirPlayConnection(device.address, 7000)
                connection.connect()
                airplayPairing = AirPlayAuth.startPairing(connection, deviceName)
                airplayConnection = connection
                _state.update {
                    it.copy(busy = false, screen = Screen.PinEntry(device, forAirPlay = true))
                }
            } catch (e: Exception) {
                closeAirPlayPairing()
                _state.update {
                    it.copy(busy = false, error = str(R.string.err_airplay_pairing_start, e.message ?: ""))
                }
            }
        }
    }

    private fun closeAirPlayPairing() {
        runCatching { airplayConnection?.close() }
        airplayConnection = null
        airplayPairing = null
    }

    @Synchronized
    private fun releaseLink() {
        val previous = link ?: return
        link = null
        previous.scope.cancel()
        previous.opening?.close()
        previous.control?.close()
        stopMedia(previous)
    }

    @Synchronized
    fun disconnect() {
        releaseLink()
        _state.update {
            it.disconnected().copy(
                screen = Screen.DeviceList, apps = emptyList(), reconnecting = false,
                offline = false, busy = false, error = null,
            )
        }
    }

    // ------------------------------------------------------------- commands

    /** Wait for a wake-up probe before sending input. Retry a command once
     * on a new socket, never after the user leaves the selected TV. */
    private fun command(retry: Boolean = true, block: suspend AppleTvRemote.() -> Unit) {
        val owner = link ?: return
        owner.scope.launch {
            val r = ready(owner) ?: return@launch
            try {
                r.block()
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (link !== owner) return@launch
                if (!isConnectionLost(e)) {
                    _state.update { it.copy(error = friendlyError(e)) }
                    return@launch
                }
                val fresh = replaceFailed(owner, r) ?: return@launch
                if (retry) runCatching { fresh.block() }.onFailure { failure ->
                    if (link === owner) _state.update { it.copy(error = friendlyError(failure)) }
                }
            }
        }
    }

    private suspend fun replaceFailed(owner: Link, r: AppleTvRemote): AppleTvRemote? {
        synchronized(this) {
            if (link !== owner) return null
            if (owner.control === r) {
                owner.control = null
                r.close()
                stopMedia(owner)
                _state.update { it.disconnected() }
            }
        }
        return ready(owner)
    }

    fun press(button: Button) = command { press(button) }

    /** Press and hold, which tvOS treats as a separate gesture from a tap. */
    fun hold(button: Button) = command { press(button, holdMs = HOLD_MS) }

    fun holdHome() = command { holdHome() }

    /**
     * tvOS exposes sleep and wake as distinct commands rather than a toggle,
     * and nothing on the wire reports which state the device is in, so the two
     * stay separate here instead of being guessed at.
     */
    fun sleep() = command { sleep() }

    fun wake() = command { wake() }
    fun swipe(sx: Int, sy: Int, ex: Int, ey: Int, ms: Long) = command { swipe(sx, sy, ex, ey, ms) }

    // -------------------------------------------------- touch-surface stream

    private class PadRoute(val owner: Link, val offset: Long) {
        var target: AppleTvRemote? = null
        var started = false
        var lastTouchSentAt: Long? = null
    }
    private data class PadEvent(val route: PadRoute, val action: PadAction)

    /** Bind at the first event, after any wake-up check. Once a key or drag
     * starts, its remaining samples must never move to a different socket. */
    internal fun padSender(): (PadAction) -> Unit {
        val owner = link ?: return {}
        val route = PadRoute(owner, System.nanoTime() - SystemClock.uptimeMillis() * 1_000_000)
        return { action -> padInput.trySend(PadEvent(route, action)) }
    }

    private fun drainTouchInput() {
        netScope.launch {
            for ((route, action) in padInput) {
                val owner = route.owner
                if (owner !== link || state.value.screen !is Screen.Remote) continue
                try {
                    if (!route.started) {
                        route.started = true
                        route.target = ready(owner)
                    }
                    val target = route.target ?: continue
                    if (target !== remote || link !== owner) continue
                    when (action) {
                        is PadAction.Tap -> target.press(action.key)
                        is PadAction.Down -> target.buttonDown(action.key)
                        is PadAction.Up -> target.buttonUp(action.key)
                        is PadAction.Touch -> {
                            // PRESS and the first movement become available together
                            // when the drag wins. Avoid a burst on the wire as well
                            // as bounding the speed in the sample timestamps.
                            if (action.phase == TouchPhase.HOLD) {
                                route.lastTouchSentAt?.let { sentAt ->
                                    val wait = 6L - (SystemClock.uptimeMillis() - sentAt)
                                    if (wait > 0) delay(wait)
                                }
                            }
                            if (target !== remote || link !== owner) continue
                            val sample = route.offset + action.timeMs * 1_000_000
                            target.touch(action.x, action.y, action.phase, sample)
                            route.lastTouchSentAt = SystemClock.uptimeMillis()
                        }
                    }
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (owner !== link) continue
                    val failed = route.target
                    if (failed != null && isConnectionLost(e)) {
                        // Recovery can be cancelled if the user disconnects.
                        runCatching { replaceFailed(owner, failed) }
                        currentCoroutineContext().ensureActive()
                    } else {
                        _state.update { it.copy(error = friendlyError(e)) }
                    }
                }
            }
        }
    }

    /**
     * Nudge a sleeping Apple TV. A bare Companion session — connect,
     * authenticate, one WAKE press — is all a sleeping device will answer,
     * so this skips the full remote handshake, then retries the real connect
     * once the TV has had a moment to come up.
     */
    fun wakeDevice(device: AppleTvDevice) {
        val credentials = store.load(device.credentialKey) ?: return
        _state.update { it.copy(busy = true, error = null, wakeTarget = null) }
        netScope.launch {
            val result = runCatching {
                val client = CompanionClient(device.address, device.port, netScope)
                try {
                    client.connect()
                    client.authenticate(credentials)
                    client.hidButton(Button.WAKE.code, down = false)
                } finally {
                    client.close()
                }
            }
            val failure = result.exceptionOrNull()
            when {
                failure == null -> {
                    delay(2500)
                    connect(device)
                }
                failure is HapException -> {
                    forgetPairing(device)
                    _state.update { it.copy(busy = false, error = str(R.string.err_stale_pairing)) }
                }
                else -> _state.update { it.copy(busy = false, error = str(R.string.wake_failed)) }
            }
        }
    }

    /**
     * Whether the phone's hardware volume keys should drive the TV's volume:
     * while the remote itself is on screen and the Apple TV reports it can
     * route volume. Everywhere else the keys stay with the phone.
     */
    fun handlesVolumeKeys(): Boolean =
        state.value.screen is Screen.Remote && state.value.capabilities?.volume == true

    /** A hardware volume-key press (repeats arrive as more presses). */
    fun onVolumeKey(up: Boolean) = if (up) volumeUp() else volumeDown()

    fun volumeUp() = command {
        press(Button.VOLUME_UP)
        refreshVolume()
    }

    fun volumeDown() = command {
        press(Button.VOLUME_DOWN)
        refreshVolume()
    }

    /** Jump straight to a level, which is what the notification's slider does. */
    fun setVolume(level: Double) {
        val clamped = level.coerceIn(0.0, 1.0)
        _state.update { it.copy(volume = clamped) }
        command { setVolume(clamped) }
    }

    private fun refreshVolume() {
        val r = remote ?: return
        netScope.launch {
            val v = runCatching { r.getVolume() }.getOrNull()
            _state.update { if (remote === r) it.copy(volume = v) else it }
        }
    }

    fun setPadSettings(settings: PadSettings) {
        _state.update { it.copy(padSettings = settings) }
        padPrefs.edit()
            .putFloat("sensitivity", settings.sensitivity)
            .putBoolean("protectPlayback", settings.protectPlayback)
            .apply()
    }

    fun togglePanel(target: RemotePanel) {
        _state.update { it.togglePanel(target) }
        if (target == RemotePanel.KEYBOARD && state.value.panel == target) refreshTextField()
    }

    fun closePanel(expected: RemotePanel) = _state.update {
        if (it.panel == expected) it.copy(panel = RemotePanel.REMOTE) else it
    }

    /** Ask the device whether a text field is focused, and what it holds. */
    private fun refreshTextField() = command {
        if (state.value.panel != RemotePanel.KEYBOARD) return@command
        _state.update { it.copy(checkingField = true) }
        try {
            val session = textInputSession()
            _state.update {
                if (remote === this && it.checkingField && it.panel == RemotePanel.KEYBOARD)
                    it.copy(fieldText = session?.textBeforeCursor)
                else it
            }
        } finally {
            _state.update { if (remote === this) it.copy(checkingField = false) else it }
        }
    }

    fun sendText(text: String) {
        if (text.isEmpty()) return
        command(retry = false) { submitText(text) }
    }

    private suspend fun AppleTvRemote.submitText(text: String) {
        val result = sendText(text, clearPrevious = false)
        _state.update {
            if (remote !== this) it
            else if (result == null) it.copy(fieldText = null, error = str(R.string.err_no_field))
            else it.copy(fieldText = result)
        }
    }

    fun clearText() = command(retry = false) {
        val result = sendText("", clearPrevious = true)
        _state.update { if (remote === this) it.copy(fieldText = result) else it }
    }

    fun loadApps() = command {
        val apps = listApps()
        _state.update { if (remote === this) it.copy(apps = apps) else it }
    }

    fun launchApp(bundleId: String) = command { launchApp(bundleId) }

    /** Long enough for tvOS to read a hold rather than a tap. */
    private val HOLD_MS = 1000L

    fun skipToPrevious() {
        if (state.value.canPrevious) navigate(Track.PREVIOUS)
    }

    fun skipToNext() {
        if (state.value.canNext) navigate(Track.NEXT)
    }

    private fun navigate(track: Track) = command(retry = false) {
        navigateTrack(track, state.value)
    }

    private suspend fun AppleTvRemote.navigateTrack(track: Track, current: UiState) {
        if (!current.canNavigate(track)) return
        if (current.companionSupports(track)) {
            if (track == Track.NEXT) nextTrack() else previousTrack()
            return
        }
        // A timeout is ambiguous. Never resend a skip to a second channel.
        val session = link?.media ?: return
        val result = session.navigate(track)
        if (result == true || link?.media !== session) return
        if (result == false) {
            _state.update {
                if (link?.media === session && it.sameItem(current.nowPlaying))
                    it.copy(rejectedTracks = it.rejectedTracks + track)
                else it
            }
        }
        viewModelScope.launch {
            if (link?.media === session && state.value.sameItem(current.nowPlaying)) {
                val message = if (result == false) R.string.track_rejected else R.string.track_unconfirmed
                Toast.makeText(getApplication<Application>(), message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** Seek relative to the current position; negative rewinds. */
    fun skip(seconds: Double) {
        if (!state.value.canSeek) return
        nudgePlayhead(seconds)
        command(retry = false) { skipBy(seconds) }
    }

    /**
     * Seek to an absolute position. Companion Link only offers a relative
     * skip, so this asks for the difference from where the playhead is
     * believed to be.
     */
    fun seekTo(seconds: Double) {
        val current = _state.value.positionNow() ?: return
        skip(seconds - current)
    }

    /**
     * Move the local anchor immediately, so the scrubber follows the finger
     * instead of snapping back until the device reports the new position.
     */
    private fun nudgePlayhead(seconds: Double, token: Long? = null, anchor: Long? = null) = _state.update { s ->
        // A fresh playhead from the TV wins over the local estimate.
        if (token != null && (s.mediaToken != token || s.playheadAt != anchor)) return@update s
        val from = s.positionNow() ?: return@update s
        // Only META_ELAPSED is sanity-checked on the way in, so a duration
        // that is negative or NaN reaches here intact and would make coerceIn
        // throw on its own arguments.
        val limit = s.nowPlaying?.duration?.takeIf { it.isFinite() && it > 0 }
            ?: Double.MAX_VALUE
        s.copy(
            playhead = (from + seconds).coerceIn(0.0, limit),
            playheadAt = SystemClock.elapsedRealtime(),
        )
    }

    override fun onCleared() {
        // The notification outlives neither the connection nor this view model,
        // which owns it, so both go at once.
        NotificationBridge.handleCommands(null)
        NotificationBridge.publish(null)
        notificationRunning = false
        keyboardPrompt = null
        KeyboardNotification.hide(getApplication())
        releaseLink()
        closePairing()
        closeAirPlayPairing()
        netScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        super.onCleared()
    }
}
