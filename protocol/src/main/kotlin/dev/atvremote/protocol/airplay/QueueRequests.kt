package dev.atvremote.protocol.airplay

import dev.atvremote.protocol.mrp.QueueKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID

/** A late reply from any attempt can win. Retire IDs on item change or when both fields arrive. */
internal class QueueRequests(
    private val scope: CoroutineScope,
    private val send: (String, QueueKey, Boolean) -> Unit,
) {
    private var current: QueueKey? = null
    private var needCover = false
    private var needTiming = false
    private var closed = false
    private var job: Job? = null
    private val pending = mutableSetOf<String>()

    @Synchronized
    fun update(key: QueueKey, hasImage: Boolean, missingTiming: Boolean = false): Boolean {
        if (closed) return false
        val changed = current != key
        val start = changed || (!needCover && !hasImage) || (!needTiming && missingTiming)
        needCover = !hasImage
        needTiming = missingTiming
        if (!start && (needCover || needTiming)) return false
        job?.cancel()
        pending.clear()
        current = key
        if ((needCover || needTiming) && (key.itemId != null || !key.title.isNullOrBlank())) {
            job = scope.launch {
                for (pause in listOf(0L, 1000L, 3000L, 8000L)) {
                    delay(pause)
                    val id = "queue-" + UUID.randomUUID()
                    val artwork = synchronized(this@QueueRequests) {
                        if (!isActive || (pause == 8000L && !needTiming)) return@launch
                        pending.add(id)
                        needCover && pause != 8000L
                    }
                    send(id, key, artwork)
                }
            }
        }
        return changed
    }

    @Synchronized
    fun match(id: String): QueueKey? = current?.takeIf { id in pending }

    @Synchronized
    fun close() {
        closed = true
        job?.cancel()
        pending.clear()
    }
}
