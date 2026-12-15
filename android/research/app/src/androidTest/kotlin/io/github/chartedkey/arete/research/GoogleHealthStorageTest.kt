package io.github.chartedkey.arete.research

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.chartedkey.arete.research.connectors.googlehealth.*
import io.github.chartedkey.arete.research.core.*
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
}
