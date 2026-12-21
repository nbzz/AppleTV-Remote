package dev.atvremote.protocol.airplay

import dev.atvremote.protocol.mrp.ArtworkKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID

/** A late reply from any attempt can win. Switching items or receiving inline art retires all IDs. */
internal class ArtworkRequests(
    private val scope: CoroutineScope,
    private val send: (String, ArtworkKey) -> Unit,
) {
    private var current: ArtworkKey? = null
    private var loaded = false
    private var closed = false
    private var job: Job? = null
    private val pending = mutableSetOf<String>()

    @Synchronized
    fun update(key: ArtworkKey, hasImage: Boolean): Boolean {
        if (closed || (key == current && hasImage == loaded)) return false
        job?.cancel()
        pending.clear()
        current = key
        loaded = hasImage
        if (!hasImage && (key.itemId != null || !key.title.isNullOrBlank())) {
            job = scope.launch {
                // Covers can become available after the initial metadata push.
                for (pause in listOf(0L, 1000L, 3000L)) {
                    delay(pause)
                    val id = "cover-" + UUID.randomUUID()
                    synchronized(this@ArtworkRequests) {
                        if (!isActive) return@launch
                        pending.add(id)
                    }
                    send(id, key)
                }
            }
        }
        return true
    }

    @Synchronized
    fun match(id: String): ArtworkKey? = current?.takeIf { id in pending }

    @Synchronized
    fun close() {
        closed = true
        job?.cancel()
        pending.clear()
    }
}
