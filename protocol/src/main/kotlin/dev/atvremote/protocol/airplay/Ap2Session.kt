package dev.atvremote.protocol.airplay

import dev.atvremote.protocol.Log
import dev.atvremote.protocol.hap.Credentials
import dev.atvremote.protocol.mrp.QueueKey
import dev.atvremote.protocol.mrp.Navigation
import dev.atvremote.protocol.mrp.PlaybackRequests
import dev.atvremote.protocol.mrp.Track
import dev.atvremote.protocol.mrp.Mrp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import dev.atvremote.protocol.mrp.NowPlaying
import dev.atvremote.protocol.mrp.PlaybackState
import dev.atvremote.protocol.mrp.ProtoMessage
import dev.atvremote.protocol.plist.BinaryPlist
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID
import kotlin.random.Random

/**
 * AirPlay 2 session carrying MRP, which is how now-playing metadata is exposed
 * from tvOS 15 onwards.
 *
 * Bringing this up is a fixed sequence: verify credentials on the control
 * connection, SETUP an event channel (unused, but required), RECORD, then SETUP
 * the data channel that actually carries MRP. Each channel gets its own
 * encryption keys derived from the same shared secret.
 */
class Ap2Session(
    private val host: String,
    private val credentials: Credentials,
    private val scope: CoroutineScope,
    private val deviceName: String = "Android Remote",
) {
    private var connection: AirPlayConnection? = null
    private var eventChannel: EventChannel? = null
    private var dataChannel: DataStreamChannel? = null
    private var feedbackJob: Job? = null
    @Volatile private var lastFeedbackMs = 0L

    /** A sleeping phone can miss feedback without seeing a TCP close. */
    val feedbackStale: Boolean
        get() = lastFeedbackMs != 0L && System.currentTimeMillis() - lastFeedbackMs !in 0L..10_000L

    @Volatile private var nowPlaying = NowPlaying()
    private val locations = mutableMapOf<String, Int>()
    private val commands = mutableMapOf<String, Navigation>()
    private val defaults = mutableMapOf<String, Navigation>()
    private val queueRequests = QueueRequests(scope) { id, key, artwork ->
        try {
            dataChannel?.sendProtobuf(PlaybackRequests.queueItem(id, key.index, artwork))
        } catch (e: Exception) {
            onMediaDiagnostic?.invoke("queue request failed")
        }
    }
    private val replies = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    var onMediaDiagnostic: ((String) -> Unit)? = null

    suspend fun navigate(track: Track): Boolean? {
        val code = nowPlaying.navigation.command(track) ?: return null
        val channel = dataChannel ?: return null
        val id = UUID.randomUUID().toString()
        val reply = CompletableDeferred<Boolean>()
        replies[id] = reply
        return try {
            channel.sendProtobuf(PlaybackRequests.navigate(id, code))
            withTimeoutOrNull(2500) { reply.await() }
        } finally {
            replies.remove(id)
        }
    }

    /** Per-app state, keyed by bundle identifier. */
    private val clients = LinkedHashMap<String, NowPlaying>()
    private var activeBundleId: String? = null

    var onNowPlaying: ((NowPlaying) -> Unit)? = null
    var onDisconnect: ((Throwable?) -> Unit)? = null

    suspend fun connect() {
        val conn = AirPlayConnection(host, AIRPLAY_PORT)
        conn.connect()
        connection = conn

        Log.d { "ap2: control connected" }
        val verifier = AirPlayAuth.verify(conn, credentials)
        Log.d { "ap2: pair-verify ok" }

        // --- event channel (required even though we ignore its traffic) ---
        val eventResponse = setup(
            conn,
            linkedMapOf<Any?, Any?>(
                "isRemoteControlOnly" to true,
                "osName" to "iPhone OS",
                "sourceVersion" to "550.10",
                "timingProtocol" to "None",
                "model" to "iPhone14,3",
                "deviceID" to DEVICE_ID,
                "osVersion" to "16.7.2",
                "osBuildVersion" to "20H19",
                "macAddress" to DEVICE_ID,
                "sessionUUID" to UUID.randomUUID().toString().uppercase(),
                "name" to deviceName,
            ),
        )
        val eventPort = (eventResponse["eventPort"] as? Long)?.toInt()
            ?: error("device did not return an eventPort")
        Log.d { "ap2: eventPort=$eventPort" }

        // Read/write info are swapped here: this channel's traffic originates
        // at the receiver.
        val (eventOut, eventIn) = verifier.encryptionKeys(
            AirPlayAuth.EVENTS_SALT, AirPlayAuth.EVENTS_READ_INFO, AirPlayAuth.EVENTS_WRITE_INFO
        )
        val events = EventChannel(host, eventPort, eventOut, eventIn, scope)
        eventChannel = events
        events.onClosed = { onDisconnect?.invoke(it) }
        events.connect()

        Log.d { "ap2: event channel connected, sending RECORD" }
        conn.exchange("RECORD")
        Log.d { "ap2: RECORD ok" }

        // --- data channel: this is the one carrying MRP ---
        val seed = Random.nextLong(0, Long.MAX_VALUE)
        val dataResponse = setup(
            conn,
            linkedMapOf<Any?, Any?>(
                "streams" to listOf(
                    linkedMapOf<Any?, Any?>(
                        "controlType" to 2L,
                        "channelID" to UUID.randomUUID().toString().uppercase(),
                        "seed" to seed,
                        "clientUUID" to UUID.randomUUID().toString().uppercase(),
                        "type" to 130L,
                        "wantsDedicatedSocket" to true,
                        "clientTypeUUID" to "1910A70F-DBC0-4242-AF95-115DB30604E1",
                    )
                )
            ),
        )
        Log.d { "ap2: data SETUP ok" }
        val streams = dataResponse["streams"] as? List<*> ?: error("no streams in response")
        val dataPort = ((streams.firstOrNull() as? Map<*, *>)?.get("dataPort") as? Long)?.toInt()
            ?: error("device did not return a dataPort")

        // The seed participates in the salt, binding keys to this stream.
        val (dataOut, dataIn) = verifier.encryptionKeys(
            AirPlayAuth.DATASTREAM_SALT + seed,
            AirPlayAuth.DATASTREAM_OUTPUT_INFO,
            AirPlayAuth.DATASTREAM_INPUT_INFO,
        )
        val channel = DataStreamChannel(host, dataPort, dataOut, dataIn, scope)
        channel.onProtobuf = ::handleProtobuf
        channel.onClosed = { onDisconnect?.invoke(it) }
        dataChannel = channel
        channel.connect()
        Log.d { "ap2: data channel connected on $dataPort" }

        // MRP handshake. DEVICE_INFO must come first or the device stays mute.
        channel.sendProtobuf(Mrp.deviceInfo(String(credentials.clientId), deviceName))
        delay(300)
        channel.sendProtobuf(Mrp.setConnectionState())
        channel.sendProtobuf(Mrp.clientUpdatesConfig())

        Log.d { "ap2: MRP handshake sent" }
        startFeedback(conn)
    }

    private suspend fun setup(
        conn: AirPlayConnection,
        body: Map<Any?, Any?>,
    ): Map<*, *> {
        val response = conn.exchange(
            "SETUP",
            body = BinaryPlist.write(body),
            contentType = AirPlayConnection.BPLIST_CONTENT_TYPE,
        )
        if (!response.isSuccess) error("SETUP failed: ${response.code} ${response.message}")
        return BinaryPlist.read(response.body) as? Map<*, *>
            ?: error("SETUP response was not a plist")
    }

    /** iOS sends feedback every two seconds; without it the session is dropped. */
    private fun startFeedback(conn: AirPlayConnection) {
        lastFeedbackMs = System.currentTimeMillis()
        feedbackJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(2000)
                try {
                    conn.post("/feedback")
                    lastFeedbackMs = System.currentTimeMillis()
                } catch (e: Exception) {
                    if (isActive) onDisconnect?.invoke(e)
                    return@launch
                }
            }
        }
    }

    // ------------------------------------------------------------ messages

    private fun handleProtobuf(message: ProtoMessage) {
        val type = message.varint(Mrp.FIELD_TYPE)?.toInt()
        val id = message.string(Mrp.FIELD_IDENTIFIER)
        if (id != null && replies.containsKey(id)) {
            replies.remove(id)?.complete(PlaybackRequests.success(message))
            return
        }
        if (id != null && id.startsWith("queue-")) {
            val key = queueRequests.match(id) ?: return
            val state = message.message(Mrp.EXT_SET_STATE) ?: return
            val item = key.matchItem(state) ?: return
            val entry = clients[key.bundle] ?: return
            val updated = entry.fillFromQueue(item, state.message(Mrp.STATE_NOW_PLAYING_INFO))
            onMediaDiagnostic?.invoke("queue fields=${item.message(Mrp.CI_METADATA)?.fields?.keys?.sorted()} " +
                "cover=${updated.artwork?.size} timing=${updated.position != null}")
            if (updated != entry) {
                clients[key.bundle] = updated
                publish(updated, key.bundle)
            }
            return
        }
        Log.d {
            val detail = when (type) {
                Mrp.TYPE_SET_STATE -> {
                    val st = message.message(Mrp.EXT_SET_STATE)
                    "setState fields=${st?.fields?.keys?.sorted()} " +
                        "npInfo=${st?.message(Mrp.STATE_NOW_PLAYING_INFO)?.fields?.keys?.sorted()}"
                }
                Mrp.TYPE_UPDATE_CONTENT_ITEM -> {
                    val u = message.message(Mrp.EXT_UPDATE_CONTENT_ITEM)
                    "contentItems=${u?.messages(1)?.map { it.fields.keys.sorted() }}"
                }
                else -> "fields=${message.fields.keys.sorted()}"
            }
            "MRP type=$type $detail"
        }
        when (type) {
            72 -> {
                val state = message.message(75) ?: return
                val bundle = state.message(Mrp.STATE_PLAYER_PATH)?.message(Mrp.PATH_CLIENT)
                    ?.string(Mrp.CLIENT_BUNDLE_ID) ?: return
                defaults[bundle] = Navigation.read(state.message(2) ?: return)
                if (bundle == activeBundleId) clients[bundle]?.let { publish(it, bundle) }
            }
            Mrp.TYPE_SET_STATE -> applySetState(message.message(Mrp.EXT_SET_STATE))
            Mrp.TYPE_UPDATE_CONTENT_ITEM ->
                applyContentItems(message.message(Mrp.EXT_UPDATE_CONTENT_ITEM))
            Mrp.TYPE_SET_NOW_PLAYING_CLIENT ->
                applyActiveClient(message.message(Mrp.EXT_SET_NOW_PLAYING_CLIENT))
            else -> Unit
        }
    }

    /**
     * State arrives per player, one message per app, and the last one to speak
     * is not necessarily the one on screen. Each client's state is therefore
     * kept separately and only the active one — designated by
     * SET_NOW_PLAYING_CLIENT — is published.
     */
    private fun applySetState(state: ProtoMessage?) {
        if (state == null) return

        val bundleId = state.message(Mrp.STATE_PLAYER_PATH)
            ?.message(Mrp.PATH_CLIENT)
            ?.string(Mrp.CLIENT_BUNDLE_ID)
            ?: return

        var entry = clients[bundleId] ?: NowPlaying()

        if (state.has(Mrp.STATE_PLAYBACK_STATE)) {
            entry = entry.copy(
                playbackState = PlaybackState.from(state.varint(Mrp.STATE_PLAYBACK_STATE)),
                // A state-only resume may follow a zero-rate pause.
                playbackRate = entry.playbackRate.takeIf { it > 0.0 } ?: 1.0,
            )
        }
        state.string(Mrp.STATE_DISPLAY_NAME)?.let { entry = entry.copy(appName = it) }

        val queue = state.message(Mrp.STATE_PLAYBACK_QUEUE)
        val index = queue?.varint(Mrp.QUEUE_LOCATION)?.toInt() ?: 0
        if (queue != null) locations[bundleId] = index
        state.message(2)?.let { commands[bundleId] = Navigation.read(it) }
        val item = queue?.messages(Mrp.QUEUE_CONTENT_ITEMS)?.getOrNull(index)
        val meta = item?.message(Mrp.CI_METADATA)
        if (meta != null && (activeBundleId == null || activeBundleId == bundleId)) {
            onMediaDiagnostic?.invoke("player=$bundleId index=$index available=${meta.bool(19)} " +
                "url=${meta.has(70)} inline=${item.has(3)} fields=${meta.fields.keys.sorted()}")
        }
        entry = entry.mergeMedia(item, state.message(Mrp.STATE_NOW_PLAYING_INFO))

        clients[bundleId] = entry
        Log.d { "setState bundle=$bundleId active=$activeBundleId -> ${entry.describe()}" }
        if (bundleId == activeBundleId || activeBundleId == null) publish(entry, bundleId)
    }

    private fun applyActiveClient(message: ProtoMessage?) {
        val client = message?.message(Mrp.SNPC_CLIENT) ?: return
        val bundleId = client.string(Mrp.CLIENT_BUNDLE_ID) ?: return
        Log.d { "active client -> $bundleId (${client.string(Mrp.CLIENT_DISPLAY_NAME)})" }
        activeBundleId = bundleId

        val existing = clients[bundleId] ?: NowPlaying(
            appName = client.string(Mrp.CLIENT_DISPLAY_NAME)
        )
        clients[bundleId] = existing
        publish(existing, bundleId)
    }

    private fun applyContentItems(update: ProtoMessage?) {
        if (update == null) return
        val bundleId = activeBundleId ?: return
        val entry = (clients[bundleId] ?: NowPlaying()).mergeContentUpdate(update, bundleId)
        clients[bundleId] = entry
        publish(entry, bundleId)
    }

    private fun publish(entry: NowPlaying, bundle: String) {
        val navigation = (commands[bundle] ?: Navigation()).withDefaults(defaults[bundle] ?: Navigation())
        val state = entry.copy(navigation = navigation)
        val key = QueueKey(bundle, locations[bundle] ?: 0, state.itemId, state.title)
        val missingTiming = state.position == null && state.playbackState in
            listOf(PlaybackState.PLAYING, PlaybackState.PAUSED) && !state.title.isNullOrBlank()
        if (queueRequests.update(key, hasImage = state.artwork != null, missingTiming = missingTiming)) {
            onMediaDiagnostic?.invoke("active=$bundle navigation=$navigation inline=${state.artwork?.size}")
        }
        if (state == nowPlaying) return
        nowPlaying = state
        onNowPlaying?.invoke(state)
    }

    fun close() {
        onDisconnect = null
        onNowPlaying = null
        onMediaDiagnostic = null
        replies.values.forEach { it.complete(false) }
        replies.clear()
        queueRequests.close()
        feedbackJob?.cancel()
        dataChannel?.close()
        eventChannel?.close()
        connection?.close()
        connection = null
    }

    private companion object {
        const val AIRPLAY_PORT = 7000
        const val DEVICE_ID = "AA:BB:CC:DD:EE:FF"
    }
}
