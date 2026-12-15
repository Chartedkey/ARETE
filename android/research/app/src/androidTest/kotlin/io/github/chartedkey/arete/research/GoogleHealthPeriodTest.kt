package io.github.chartedkey.arete.research

import androidx.test.platform.app.InstrumentationRegistry
import io.github.chartedkey.arete.research.connectors.googlehealth.*
import io.github.chartedkey.arete.research.core.*
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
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
    private val last = LocalDate.of(2025, 3, 15)
    private val first = last.minusDays(6)
    private val recent = last.minusDays(2)
    private val requests = mutableListOf<HealthWindow>()
    private val full = HealthPeriod(checkNotNull(healthStart(healthPreset(7, last), last)), last, HealthSyncMode.FULL)
    private var stopAt: Int? = null
    private val paused = CompletableDeferred<Unit>()

    private fun sync() = GoogleHealthSync(repo, app.training, app.updateEngine, app.googleSession, app.googleApi, adapter,
        fetchPage = { window, token ->
            assertNull(token)
            if (requests.size == stopAt) {
                paused.complete(Unit)
                awaitCancellation()
            }
            requests += window
            val body = if (window.resource == HealthResource.HEART && window.first == recent) JSONObject("""
                {"dataPoints":[{"name":"users/synthetic/dataPoints/one",
                 "heartRate":{"sampleTime":{"physicalTime":"${recent}T09:00:00Z","utcOffset":"0s"},"beatsPerMinute":"65"}}]}
            """) else JSONObject()
            HealthPageResponse(body, HealthHttpInfo(200, 200))
        }, activeOwner = { account }, currentDay = { last })

    private fun fixture(block: suspend () -> Unit) = runBlocking {
        repo.register(connection, Source(source, id, connection.label, false), emptyList(), adapter.descriptor.metrics)
        try {
            withTimeout(120_000) { block() }
        } finally {
            repo.disconnect(id)
        }
    }

    private suspend fun report(): String {
        val alias = sourceAlias(connection, repo.measurementCatalog().sources.indexOfFirst { it.id == source } + 1)
        val text = app.diagnosticReport()
        assertFalse(text.contains(id.value))
        assertFalse(text.contains(account.value))
        return text.substringAfter("$alias · ").substringBefore("\n\n")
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
        collector.collect(connection, HealthPeriod(recent, last, HealthSyncMode.INCREMENTAL)) {}
        val originals = repo.sourceOriginalDigests(source)
        assertTrue(originals.isNotEmpty())
        requests.clear()
        collector.collect(connection, full.copy(mode = HealthSyncMode.INCREMENTAL)) {}
        assertDays(recent)
        val incremental = report()
        assertTrue("Режим последнего плана · INCREMENTAL" in incremental)
        assertTrue("Запрошено · $first…$last" in incremental)
        assertTrue("Обработано по всем окнам дня · $recent…$last" in incremental)
        assertTrue("Вне плана режима · $first…${recent.minusDays(1)}" in incremental)
        assertFalse("google-health.heart-rate $first" in incremental)
        requests.clear()
        collector.collect(connection, full) {}
        assertDays(first)
        val complete = report()
        assertTrue("Режим последнего плана · FULL" in complete)
        assertTrue("Обработано по всем окнам дня · $first…$last" in complete)
        assertTrue("Не обработано полностью · нет" in complete)
        assertTrue("google-health.heart-rate $first…${recent.minusDays(1)} EMPTY" in complete)
        assertTrue("google-health.heart-rate $last EMPTY · предварительно" in complete)
        assertTrue("Статус плана · GAPS" in complete)
        assertTrue(repo.sourceOriginalDigests(source).containsAll(originals))
    }

    private suspend fun interrupt(period: HealthPeriod) = coroutineScope {
        stopAt = 3
        val job = async { sync().collect(connection, period) {} }
        paused.await()
        job.cancelAndJoin()
        stopAt = null
        assertFalse(repo.checkpoint(source)!!.complete)
        assertEquals(SyncResult.STOPPED, journal(repo.setting(journalKey(source))).last().state)
    }

    @Test fun stoppedWeekRetainsPendingWindowsAndResumesAfterRecreatingCollector() = fixture {
        interrupt(full)
        val stopped = report()
        assertTrue("Статус плана · STOPPED" in stopped)
        assertTrue("Остались окна · $first…$last" in stopped)
        assertTrue("Обработано по всем окнам дня · нет" in stopped)
        assertTrue("Завершение плана · —" in stopped)
        val start = Instant.parse(stopped.substringAfter("Начало плана · ").substringBefore('\n'))
        val collector = sync()
        val pending = checkNotNull(collector.pendingPlan(id))
        assertEquals(full, pending)
        collector.collect(connection, pending) {}
        assertDays(first)
        val complete = report()
        assertTrue("Начало плана · $start" in complete)
        assertTrue(Instant.parse(complete.substringAfter("Завершение плана · ").substringBefore('\n')) >= start)
        assertTrue("Остались окна · нет" in complete)
        assertNull(collector.pendingPlan(id))
    }

    @Test fun explicitFullWeekReplacesShorterPendingPeriodWithSameStart() = fixture {
        val old = full.copy(last = last.minusDays(1))
        interrupt(old)
        val collector = sync()
        assertEquals(old, collector.pendingPlan(id))
        requests.clear()
        collector.collect(connection, full) {}
        assertDays(first)
        assertTrue("Запрошено · $first…$last" in report())
    }

    @Test fun missingUsesExistingCoverageAndBlockedFullAttemptDoesNotRelabelIt() = fixture {
        val collector = sync()
        collector.collect(connection, HealthPeriod(recent, last, HealthSyncMode.INCREMENTAL)) {}
        requests.clear()
        collector.collect(connection, full.copy(mode = HealthSyncMode.MISSING)) {}
        val heart = requests.filter { it.resource == HealthResource.HEART }.map { it.first }
        assertEquals(6, heart.size)
        assertFalse(recent in heart)
        assertTrue(first in heart && last in heart)
        val checkpoint = repo.checkpoint(source)
        repo.putSetting(GoogleHealthSync.setting(id, "retryAfter"), Instant.now().plusSeconds(120).toString())
        val failure = runCatching { collector.collect(connection, full) {} }.exceptionOrNull()
        assertEquals(429, (failure as HealthFailure).status)
        assertEquals(checkpoint, repo.checkpoint(source))
        val text = report()
        assertTrue("Последняя попытка до запуска плана · FULL · $first…$last" in text)
        assertTrue("Обработано окон · 0" in text)
        assertTrue("Режим последнего плана · MISSING" in text)
    }
}
