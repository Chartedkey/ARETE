package io.github.chartedkey.arete.research

import androidx.test.platform.app.InstrumentationRegistry
import io.github.chartedkey.arete.research.connectors.googlehealth.*
import io.github.chartedkey.arete.research.core.*
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GoogleHealthPeriodTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as ResearchApplication
    private val repo = app.repository
    private val adapter = GoogleHealthAdapter()
    private val id = ConnectionId(UUID.randomUUID().toString())
    private val source = GoogleHealthSync.source(id)
    private val account = AccountRef("synthetic-period")
    private val connection = Connection(id, GOOGLE_HEALTH, account, "Synthetic", ConnectionState.CONNECTED)
    private val last = LocalDate.now()
    private val first = last.minusDays(6)
    private val recent = last.minusDays(2)
    private val requests = mutableListOf<HealthWindow>()
    private var stopAt: Int? = null

    private fun sync() = GoogleHealthSync(repo, app.training, app.updateEngine, app.googleSession, app.googleApi, adapter,
        fetchPage = { window, token ->
            assertNull(token)
            if (requests.size == stopAt) throw CancellationException()
            requests += window
            val body = if (window.resource == HealthResource.HEART && window.first == recent) JSONObject("""
                {"dataPoints":[{"name":"users/synthetic/dataPoints/one",
                 "heartRate":{"sampleTime":{"physicalTime":"${recent}T09:00:00Z","utcOffset":"0s"},"beatsPerMinute":"65"}}]}
            """) else JSONObject()
            HealthPageResponse(body, HealthHttpInfo(200, 200))
        }, activeOwner = { account })

    private fun fixture(block: suspend () -> Unit) = runBlocking {
        repo.register(connection, Source(source, id, connection.label, false), emptyList(), adapter.descriptor.metrics)
        try {
            withTimeout(120_000) { block() }
        } finally {
            repo.disconnect(id)
        }
    }

    private suspend fun assertDays(from: LocalDate) {
        val coverage = repo.dailyCoverage(source, first, last)
        val days = generateSequence(from) { it.plusDays(1) }.takeWhile { it <= last }.toSet()
        for (resource in HealthResource.entries) {
            val windows = requests.filter { it.resource == resource }
            val dates = windows.flatMap { w -> generateSequence(w.first) { it.plusDays(1) }.takeWhile { it < w.endExclusive }.toList() }
            assertEquals(days.sorted(), dates.sorted())
            val rows = coverage.filter { it.metricId.value == "google-health.${resource.path}" }
            assertEquals(days, rows.map { it.date }.toSet())
            for (row in rows) {
                val measured = row.date == recent && resource == HealthResource.HEART
                assertEquals(if (measured) Availability.AVAILABLE else Availability.EMPTY, row.status)
                assertEquals(row.date == last, row.provisional)
            }
        }
        assertTrue(repo.checkpoint(source)!!.complete)
        assertEquals(requests.size.toLong(), repo.stats(source).pages)
        assertEquals(0L, repo.stats(source).errors)
    }

    @Test fun fullWeekAfterIncrementalCoversEveryResourceIncludingEmptyAndProvisionalDays() = fixture {
        val collector = sync()
        collector.collect(connection, recent, last, HealthSyncMode.INCREMENTAL) {}
        val originals = repo.sourceOriginalDigests(source)
        assertTrue(originals.isNotEmpty())
        requests.clear()
        collector.collect(connection, first, last, HealthSyncMode.INCREMENTAL) {}
        assertDays(recent)
        requests.clear()
        collector.collect(connection, first, last, HealthSyncMode.FULL) {}
        assertDays(first)
        assertTrue(repo.sourceOriginalDigests(source).containsAll(originals))
    }

    @Test fun stoppedWeekRetainsPendingWindowsAndResumesAfterRecreatingCollector() = fixture {
        stopAt = 3
        try {
            sync().collect(connection, first, last, HealthSyncMode.FULL) {}
            fail("Expected interruption")
        } catch (_: CancellationException) {
            assertFalse(repo.checkpoint(source)!!.complete)
            assertEquals(SyncResult.STOPPED, journal(repo.setting(journalKey(source))).last().state)
        }
        val collector = sync()
        val pending = checkNotNull(collector.pendingPlan(id))
        assertEquals(first, pending.first)
        assertEquals(HealthSyncMode.FULL, pending.mode)
        stopAt = null
        collector.collect(connection, pending.first, last, pending.mode) {}
        assertDays(first)
    }
}
