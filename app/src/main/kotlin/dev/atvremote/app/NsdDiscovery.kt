package dev.atvremote.app

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import dev.atvremote.protocol.discovery.AppleTvDevice
import dev.atvremote.protocol.discovery.COMPANION_SERVICE_TYPE
import dev.atvremote.protocol.discovery.DeviceDiscovery
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Service discovery backed by Android's NsdManager.
 *
 * Resolve services as they arrive. Older platforms reject simultaneous
 * resolutions, so list scans and targeted recovery share a single resolver.
 */
class NsdDiscovery(context: Context) : DeviceDiscovery {

    private val nsd = context.applicationContext
        .getSystemService(Context.NSD_SERVICE) as NsdManager

    private val resolver = Mutex()

    suspend fun find(key: String): AppleTvDevice? =
        search(3500, key) {}.firstOrNull { it.credentialKey == key }

    override suspend fun scan(timeoutMs: Long): List<AppleTvDevice> = scan(timeoutMs) {}

    /**
     * Reports each device the moment it resolves, so the list fills in while
     * discovery is still running instead of arriving all at once at the end.
     */
    suspend fun scan(timeoutMs: Long, onResolved: (AppleTvDevice) -> Unit): List<AppleTvDevice> =
        search(timeoutMs, null, onResolved)

    private suspend fun search(
        timeoutMs: Long,
        target: String?,
        onResolved: (AppleTvDevice) -> Unit,
    ): List<AppleTvDevice> = withContext(Dispatchers.IO) {
        val found = Channel<NsdServiceInfo>(Channel.UNLIMITED)
        val resolved = linkedMapOf<String, AppleTvDevice>()

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onServiceFound(serviceInfo: NsdServiceInfo) { found.trySend(serviceInfo) }
            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { found.close() }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }

        try {
            nsd.discoverServices(COMPANION_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            withTimeoutOrNull(timeoutMs) {
                for (info in found) {
                    if (info.serviceName in resolved) continue
                    val tv = resolver.withLock { withTimeoutOrNull(1500) { resolve(info) } } ?: continue
                    resolved[info.serviceName] = tv
                    onResolved(tv)
                    if (tv.credentialKey == target) break
                }
            }
        } finally {
            found.cancel()
            runCatching { nsd.stopServiceDiscovery(listener) }
        }
        resolved.values.toList()
    }

    private suspend fun resolve(info: NsdServiceInfo): AppleTvDevice? =
        suspendCancellableCoroutine { cont: CancellableContinuation<AppleTvDevice?> ->
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    if (cont.isActive) cont.resume(null)
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    if (!cont.isActive) return
                    val host = serviceInfo.host?.hostAddress
                    cont.resume(
                        if (host == null) null else AppleTvDevice(
                            name = serviceInfo.serviceName,
                            address = host,
                            port = serviceInfo.port,
                            model = serviceInfo.txt("rpMd"),
                            identifier = serviceInfo.txt("rpMRtID"),
                        )
                    )
                }
            })
        }

    private fun NsdServiceInfo.txt(key: String): String? =
        attributes[key]?.toString(Charsets.UTF_8)
}
