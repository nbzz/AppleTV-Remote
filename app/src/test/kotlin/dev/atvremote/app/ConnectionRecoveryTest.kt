package dev.atvremote.app

import dev.atvremote.protocol.discovery.AppleTvDevice
import java.io.IOException
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ConnectionRecoveryTest {
    private val saved = AppleTvDevice("TV", "192.0.2.1", 1000, identifier = "living-room")

    @Test fun unlockAndConcurrentKeysShareOneAttempt() = runBlocking {
        val gate = RecoveryGate<String>(this)
        val reply = CompletableDeferred<String>()
        var opens = 0
        val probe = gate.start { opens++; reply.await() }
        val keys = List(12) { gate.start { opens++; "duplicate" } }
        assertSame(probe, gate.pending())
        reply.complete("ready")
        assertEquals(List(12) { "ready" }, keys.awaitAll())
        assertEquals(1, opens)
        assertNull(gate.pending())
        assertEquals("next wake", gate.start { "next wake" }.await())
    }

    @Test fun pausedActivityDoesNotCancelAnAttemptNeededByNotification() = runBlocking {
        val gate = RecoveryGate<Int>(this)
        val result = CompletableDeferred<Int>()
        val attempt = gate.start { result.await() }
        val screen = launch(start = CoroutineStart.UNDISPATCHED) { attempt.await() }
        screen.cancelAndJoin()
        assertSame(attempt, gate.start { 2 })
        result.complete(1)
        assertEquals(1, attempt.await())
    }

    @Test fun disconnectCancelsRecoveryAndPreventsLatePublish() = runBlocking {
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val gate = RecoveryGate<Unit>(owner)
        val unblock = CompletableDeferred<Unit>()
        var published = false
        val attempt = gate.start { unblock.await(); published = true }
        owner.cancel()
        unblock.complete(Unit)
        attempt.join()
        assertTrue(attempt.isCancelled)
        assertFalse(published)
    }

    @Test fun lockScreenChecksFirstActionButNotEveryVolumeStep() {
        assertTrue(needsBackgroundCheck(false, null, 20_000))
        assertFalse(needsBackgroundCheck(false, 20_000, 20_150))
        assertTrue(needsBackgroundCheck(false, 20_000, 35_000))
        assertFalse(needsBackgroundCheck(true, null, 35_000))
    }

    @Test fun fastPathDoesNotScan() = runBlocking {
        val result = connectToDevice(saved, { error("unexpected scan") }) { it.port }
        assertEquals(saved to 1000, result)
    }

    @Test fun rotatedPortAndAddressRecoveredForSameIdentity() = runBlocking {
        val moved = saved.copy(address = "192.0.2.2", port = 2000)
        val attempts = mutableListOf<AppleTvDevice>()
        val result = connectToDevice(saved, { key -> assertEquals(saved.credentialKey, key); moved }) {
            attempts += it
            if (it == saved) throw IOException("closed")
            it.port
        }
        assertEquals(listOf(saved, moved), attempts)
        assertEquals(moved to 2000, result)
    }

    @Test fun neverRetryUnchangedOrForeignEndpoints() = runBlocking {
        for (found in listOf(null, saved, saved.copy(identifier = "other", port = 2000))) {
            var attempts = 0
            val failure = runCatching {
                connectToDevice<Unit>(saved, { found }) { attempts++; throw IOException("offline") }
            }
            assertTrue(failure.exceptionOrNull() is IOException)
            assertEquals(1, attempts)
        }
    }
}
