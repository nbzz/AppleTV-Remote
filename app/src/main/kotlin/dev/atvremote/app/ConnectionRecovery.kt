package dev.atvremote.app

import dev.atvremote.protocol.discovery.AppleTvDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** One foreground probe or reconnect per selected TV. Callers share the
 * result without owning (or cancelling) the underlying network operation. */
internal class RecoveryGate<T>(private val scope: CoroutineScope) {
    private var task: Deferred<T>? = null

    @Synchronized
    fun pending(): Deferred<T>? = task?.takeUnless { it.isCompleted }

    @Synchronized
    fun start(block: suspend () -> T): Deferred<T> =
        pending() ?: scope.async { block() }.also { task = it }
}

/** The Companion port can rotate while the phone is asleep. Only retry
 * a different endpoint that advertises the same device identity. */
internal suspend fun <T> connectToDevice(
    saved: AppleTvDevice,
    find: suspend (String) -> AppleTvDevice?,
    open: suspend (AppleTvDevice) -> T,
): Pair<AppleTvDevice, T> {
    try {
        return saved to open(saved)
    } catch (failure: Exception) {
        currentCoroutineContext().ensureActive()
        val resolved = runCatching { find(saved.credentialKey) }.getOrNull()
        currentCoroutineContext().ensureActive()
        if (resolved == null || resolved.credentialKey != saved.credentialKey ||
            (resolved.address == saved.address && resolved.port == saved.port)
        ) throw failure
        return resolved to open(resolved)
    }
}

internal fun needsBackgroundCheck(foreground: Boolean, verifiedAt: Long?, now: Long): Boolean =
    !foreground && (verifiedAt == null || now - verifiedAt >= 15_000L)
