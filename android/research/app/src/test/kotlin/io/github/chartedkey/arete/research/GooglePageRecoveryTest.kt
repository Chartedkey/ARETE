package io.github.chartedkey.arete.research

import io.github.chartedkey.arete.research.connectors.googlehealth.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GooglePageRecoveryTest {
    private val changes = MutableStateFlow(1L)
    private val lost = HealthFailure(503, reason = HealthReason.NETWORK,
        http = HealthHttpInfo(network = HealthNetworkIssue.TIMEOUT))
    private val success = HealthPageResponse(JSONObject(), HealthHttpInfo(200))

    @Test fun newValidatedNetworkRetriesSamePageOnlyOnceInAPlan() = runBlocking {
        val recovery = GooglePageRecovery(changes, { true })
        var calls = 0
        val response = recovery.fetch({ changes.value++ }) {
            calls++
            if (calls == 1) throw lost
            success
        }
        assertSame(success, response)
        assertEquals(2, calls)
        val next = runCatching { recovery.fetch({ fail() }) { calls++; throw lost } }
        assertSame(lost, next.exceptionOrNull())
        assertEquals(3, calls)
    }

    @Test fun stopWhileWaitingReleasesRequestWithoutRetry() = runBlocking {
        val recovery = GooglePageRecovery(changes, { true })
        var calls = 0
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) {
            recovery.fetch({}) { calls++; throw lost }
        }
        waiting.cancelAndJoin()
        changes.value++
        assertEquals(1, calls)
    }

    @Test fun meteredOrUnchangedNetworkTimesOutAndTlsOrQuotaNeverWait() = runBlocking {
        for (changed in listOf(false, true)) {
            val recovery = GooglePageRecovery(changes, { !changed }, timeoutMillis = 30L)
            var calls = 0
            val result = runCatching {
                recovery.fetch({ if (changed) changes.value++ }) { calls++; throw lost }
            }
            assertSame(lost, result.exceptionOrNull())
            assertEquals(1, calls)
        }
        for (failure in listOf(HealthFailure(429), HealthFailure(401), HealthFailure(503),
            HealthFailure(503, reason = HealthReason.NETWORK, http = HealthHttpInfo(network = HealthNetworkIssue.TLS)))) {
            val recovery = GooglePageRecovery(changes, { true })
            val result = runCatching { recovery.fetch({ fail() }) { throw failure } }
            assertSame(failure, result.exceptionOrNull())
        }
    }

    @Test fun diagnosticsStoreCategoryOnlyAndReadLegacyEvents() {
        val event = SyncEvent(SyncResult.FAILED, reason = HealthReason.NETWORK, network = HealthNetworkIssue.DNS)
        assertEquals(event, SyncEvent.read(event.json()))
        assertTrue(event.text().contains("DNS"))
        val legacy = event.json().apply { remove("network") }
        assertNull(SyncEvent.read(legacy).network)
        val unknown = SyncEvent.read(legacy.put("network", "synthetic-private"))
        assertFalse(unknown.text().contains("synthetic-private"))
    }
}
