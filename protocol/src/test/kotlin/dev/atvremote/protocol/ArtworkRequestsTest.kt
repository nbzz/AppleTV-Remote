package dev.atvremote.protocol

import dev.atvremote.protocol.airplay.ArtworkRequests
import dev.atvremote.protocol.mrp.ArtworkKey
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class ArtworkRequestsTest {
    private val first = ArtworkKey("Infuse", 0, "one", "First")

    @Test fun missingOrEmptyReplyRetriesTwiceAndNeverRestartsOnClockTicks() = runTest {
        val calls = mutableListOf<Pair<String, Long>>()
        val requests = ArtworkRequests(this) { id, _ -> calls += id to currentTime }
        requests.update(first, false)
        runCurrent()
        repeat(10) { requests.update(first, false) }
        advanceUntilIdle()
        requests.update(first, false)
        advanceUntilIdle()
        assertEquals(listOf(0L, 1000L, 4000L), calls.map { it.second })
        assertEquals(3, calls.map { it.first }.distinct().size)
        assertEquals(first, requests.match(calls.first().first))
    }

    @Test fun successOrInlineCoverCancelsRetriesAndInvalidatesPastAttempts() = runTest {
        val calls = mutableListOf<String>()
        val requests = ArtworkRequests(this) { id, _ -> calls.add(id) }
        requests.update(first, false)
        advanceTimeBy(1100)
        assertEquals(first, requests.match(calls.first()))
        requests.update(first, true)
        advanceUntilIdle()
        assertEquals(2, calls.size)
        calls.forEach { assertNull(requests.match(it)) }
    }

    @Test fun changingItemAndClosingCancelWorkEvenIfOldItemReturns() = runTest {
        val calls = mutableListOf<String>()
        val requests = ArtworkRequests(this) { id, _ -> calls.add(id) }
        requests.update(first, false)
        runCurrent()
        requests.update(first.copy(itemId = "two"), false)
        runCurrent()
        requests.update(first, false)
        runCurrent()
        assertNull(requests.match(calls.first()))
        assertEquals(first, requests.match(calls.last()))
        requests.close()
        requests.update(first.copy(itemId = "three"), false)
        advanceUntilIdle()
        assertEquals(3, calls.size)
        assertNull(requests.match(calls.last()))
    }
}
