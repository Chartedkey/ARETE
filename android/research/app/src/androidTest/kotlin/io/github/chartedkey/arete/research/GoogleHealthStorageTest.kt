package io.github.chartedkey.arete.research

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.chartedkey.arete.research.connectors.googlehealth.*
import io.github.chartedkey.arete.research.core.*
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GoogleHealthStorageTest {
    @Test fun activeMinutesPageAdvancesPreviouslyBlockedCursorAndRetainsCleanedOriginal() = runBlocking {
        withTimeout(60_000) {
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as ResearchApplication
            val repository = app.repository
            val id = ConnectionId(UUID.randomUUID().toString())
            val source = GoogleHealthSync.source(id)
            val connection = Connection(id, GOOGLE_HEALTH, AccountRef("synthetic"), "Synthetic Google Health", ConnectionState.CONNECTED)
            val adapter = GoogleHealthAdapter()
            repository.register(connection, Source(source, id, connection.label, false), emptyList(), adapter.descriptor.metrics)
            try {
                val seeded = repository.savePage(source, null, ResearchPage(emptyList(), emptyList(), emptyMap(), "blocked"))
                    as WriteOutcome.Accepted
                val date = LocalDate.of(2025, 3, 5)
                val response = JSONObject("""
                    {"dataPoints":[{"activeMinutes":{"interval":{"startTime":"2025-03-05T10:00:00Z",
                      "endTime":"2025-03-05T10:01:00Z"},"activeMinutesByActivityLevel":[{"activityLevel":"LIGHT","activeMinutes":"7"}]}},
                      {"activeMinutes":{"interval":{"startTime":"bad"}}}]}
                """)
                val next = adapter.normalize(HealthWindow(HealthResource.ACTIVE_MINUTES, date, date.plusDays(1)), response, source.value)
                val oldMetric = next.page.measurements.single().copy(metricId = MetricId("google-health.active-minutes.LIGHT"))
                assertEquals(WriteOutcome.InvalidPage, repository.savePage(source, seeded.checkpoint,
                    next.page.copy(measurements = listOf(oldMetric), nextCursor = "next")))
                assertEquals(seeded.checkpoint, repository.checkpoint(source))
                assertEquals(1, next.malformed)
                assertTrue(repository.savePage(source, seeded.checkpoint, next.page.copy(nextCursor = "next")) is WriteOutcome.Accepted)
                assertEquals("next", repository.checkpoint(source)?.nextCursor)
                val history = repository.measurementDay(date, java.time.ZoneOffset.UTC, source, null, false).items.single()
                assertEquals(7.0, checkNotNull(history.measurement.samples.single().value), 0.0)
                val original = checkNotNull(repository.readSourceOriginal(source, checkNotNull(history.originalDigest)))
                assertTrue(original.bytes.decodeToString().contains("\"activityLevel\":\"LIGHT\""))
            } finally {
                repository.disconnect(id)
            }
        }
        Unit
    }

    @Test fun oneCollectionCrossesPageBudgetWithCommittedDataCountsAndCursor() = runBlocking {
        withTimeout(60_000) {
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as ResearchApplication
            val repo = app.repository
            val id = ConnectionId(UUID.randomUUID().toString())
            val source = GoogleHealthSync.source(id)
            val account = AccountRef("synthetic-account-marker")
            val connection = Connection(id, GOOGLE_HEALTH, account, "Synthetic fixture", ConnectionState.CONNECTED)
            val day = LocalDate.of(2025, 3, 5)
            val window = HealthWindow(HealthResource.HEART, day, day.plusDays(1))
            val plan = HealthPlan(day, day, HealthSyncMode.FULL, "synthetic-plan-marker", listOf(window))
            val positionKey = GoogleHealthSync.setting(id, "position")
            val adapter = GoogleHealthAdapter()
            val metric = MetricId("google-health.heart-rate.beatsPerMinute")
            val first = Instant.parse("2025-03-05T00:00:00.123456789Z")
            val value = "67.8912345"
            val budget = GoogleHealthSync.MAX_PAGES
            fun token(page: Int) = "synthetic-cursor-marker-$page"
            fun at(page: Int) = first.plusSeconds(page.toLong())
            repo.register(connection, Source(source, id, connection.label, false), emptyList(), adapter.descriptor.metrics)
            try {
                val seeded = repo.savePageWithSettings(source, null,
                    ResearchPage(emptyList(), emptyList(), emptyMap(), "${plan.id}/0/0/false"),
                    mapOf(GoogleHealthSync.setting(id, "plan") to plan.encode(), positionKey to HealthPosition().encode()))
                    as WriteOutcome.Accepted
                var requests = 0
                val sync = GoogleHealthSync(repo, app.training, app.updateEngine, app.googleSession, app.googleApi, adapter,
                    fetchPage = { requested, cursor ->
                        val page = ++requests
                        assertEquals(window, requested)
                        assertEquals(if (page == 1) null else token(page - 1), cursor)
                        if (page == budget + 1) {
                            assertEquals(Checkpoint(seeded.checkpoint.page + budget, "${plan.id}/0/$budget/false"),
                                repo.checkpoint(source))
                            assertEquals(token(budget), HealthPosition.decode(JSONObject(repo.setting(positionKey)!!)).token)
                            assertEquals(SyncStats(budget.toLong(), budget.toLong(), budget.toLong()), repo.stats(source))
                            val points = repo.measurementDay(day, ZoneOffset.UTC, source, metric, false).items
                            assertEquals((1..budget).map(::at).toSet(), points.map { it.measurement.interval.start }.toSet())
                            assertEquals(SyncPage(day, day, budget, 1, 1, 0), journal(repo.setting(journalKey(source))).last().page)
                        }
                        val rows = JSONArray().put(JSONObject("""{"name":"users/synthetic/dataPoints/page-$page",
                            "heartRate":{"sampleTime":{"physicalTime":"${at(page)}","utcOffset":"0s"},"beatsPerMinute":"$value"}}"""))
                        if (page == budget + 1) rows.put("synthetic-response-marker")
                        val response = JSONObject().put("dataPoints", rows)
                        if (page < budget + 2) response.put("nextPageToken", token(page))
                        HealthPageResponse(response, HealthHttpInfo(200, 300))
                    }, activeOwner = { account })
                sync.collect(connection, HealthPeriod(day, day, HealthSyncMode.FULL)) {}
                assertEquals(budget + 2, requests)
                assertEquals(Checkpoint(seeded.checkpoint.page + requests, null), repo.checkpoint(source))
                assertNull(HealthPosition.decode(JSONObject(repo.setting(positionKey)!!)).token)
                assertEquals(SyncStats(requests.toLong(), requests + 1L, requests.toLong(), 1, errors = 1), repo.stats(source))
                val points = repo.measurementDay(day, ZoneOffset.UTC, source, metric, false).items
                assertEquals((1..requests).map(::at).toSet(), points.map { it.measurement.interval.start }.toSet())
                assertEquals(at(requests), repo.latestMeasurement(source))

                val persisted = repo.setting(journalKey(source))!!
                val events = journal(persisted)
                assertEquals(24, events.size)
                val issue = events.single { it.page?.number == budget + 1 }
                assertEquals(SyncPage(day, day, budget + 1, 2, 1, 1), issue.page)
                val report = app.diagnosticReport()
                assertTrue(report.contains("страница ${budget + 1} · получено 2 · обработано 1 · отклонено 1"))
                assertTrue(report.contains("Запрос $day…$day"))
                for (privateValue in listOf(account.value, id.value, plan.id, token(budget), value, "synthetic-response-marker")) {
                    assertFalse(persisted.contains(privateValue))
                    assertFalse(report.contains(privateValue))
                }
            } finally {
                repo.disconnect(id)
            }
        }
        Unit
    }
}
