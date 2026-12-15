package io.github.chartedkey.arete.research

import io.github.chartedkey.arete.research.connectors.googlehealth.*
import io.github.chartedkey.arete.research.core.*
import io.github.chartedkey.arete.research.data.ExportPoint
import java.io.*
import java.security.MessageDigest
import java.time.*
import java.util.zip.*
import kotlinx.coroutines.runBlocking
import org.json.*
import org.junit.Assert.*
import org.junit.Test

class ReportsTest {
    private val point = ExportPoint("synthetic", 7, true, "google-health.heart-rate.beatsPerMinute", "bpm",
        "2025-03-05T00:00:00.123456789Z", null, "+05:45", null, "2025-03-05", "automatic",
        "app,with\"quote", null, OriginAttribution(platform = "FITBIT"), null,
        "2025-03-05T00:00:00.123456789Z", 1.2345678901234567, 0, null, null)

    @Test fun csvRoundTripsTimePrecisionOffsetsNullsAndQuoting() {
        val writer = StringWriter()
        val csv = Csv(writer)
        csv.measurement("A", point, "1|2", false)
        val line = writer.toString()
        assertTrue(line.startsWith("A,synthetic,7,true,google-health.heart-rate.beatsPerMinute,bpm,1.2345678901234567,2025-03-05T00:00:00.123456789Z,"))
        assertTrue(line.contains(",+05:45,,2025-03-05,,0,automatic,\"app,with\"\"quote\","))
        assertTrue(line.endsWith(",1|2,\r\n"))
        val civil = point.copy(metric = "google-health.daily-resting-heart-rate.beatsPerMinute",
            sample = null, value = null, startOffset = null)
        assertNull(civil.observedTime())
        assertNull(civil.copy(metric = "garmin.steps", start = "2025-03-05T00:00:00Z").observedTime())
        assertNull(civil.copy(metric = "coros.sleep.score", start = "2025-03-05T00:00:00Z").observedTime())
        csv.row("a\rb\nc", null, 0.0)
        assertTrue(writer.toString().endsWith("\"a\rb\nc\",,0.0\r\n"))
    }

    @Test fun offlineLargeZipCountsAndChecksumsCoverUncompressedBytes() = runBlocking {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            val archive = ArchiveWriter(zip)
            archive.csv("measurements.csv") {
                row("ordinal", "time", "value")
                repeat(150_000) { row(it, point.sample, point.value) }
            }
            archive.entry("api/test.json") { it.write("{}".encodeToByteArray()); 1L }
            archive.finish(JSONObject())
        }
        val digests = mutableMapOf<String, String>()
        ZipInputStream(bytes.toByteArray().inputStream()).use { input ->
            repeat(2) {
                val path = input.nextEntry.name
                val hash = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(8192)
                var lines = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    hash.update(buffer, 0, count)
                    for (i in 0 until count) if (buffer[i] == 10.toByte()) lines++
                }
                if (path == "measurements.csv") assertEquals(150001, lines)
                digests[path] = hash.digest().joinToString("") { "%02x".format(it) }
            }
            assertEquals("manifest.json", input.nextEntry.name)
            val manifest = JSONObject(input.readBytes().decodeToString())
            assertEquals(1, manifest.getInt("version"))
            val files = manifest.getJSONArray("files")
            assertEquals(2, files.length())
            repeat(2) {
                val file = files.getJSONObject(it)
                assertEquals(digests[file.getString("path")], file.getString("sha256"))
                assertEquals(if (it == 0) 150000 else 1, file.getInt("records"))
            }
            assertNull(input.nextEntry)
        }
    }

    @Test fun diagnosticIgnoresCredentialsIdentityMeasurementsAndCursorAcrossRestart() {
        val secret = "synthetic-private-marker"
        val connection = Connection(ConnectionId(secret), GOOGLE_HEALTH, AccountRef(secret), secret, ConnectionState.CONNECTED)
        val rows = JSONArray()
        repeat(40) {
            rows.put(SyncEvent(SyncResult.LIMITED, Instant.ofEpochSecond(it.toLong()), 429,
                resource = HealthResource.HEART, reason = HealthReason.HTTP_STATUS).json()
                .put("token", secret).put("measurement", 1234.56789).put("url", secret))
        }
        val history = journal(rows.toString())
        assertEquals(24, history.size)
        assertEquals(16L, history.first().time.epochSecond)
        val text = diagnosticSource(sourceAlias(connection, 1), connection.state, Checkpoint(2, secret),
            SyncTotals(), SyncStats(1, 3, 2, 1), history)
        assertTrue(text.contains("HTTP 429"))
        assertTrue(text.contains("отклонено 1"))
        assertFalse(text.contains(secret))
        assertFalse(text.contains("1234.56789"))
        assertTrue(journal(JSONArray().put(rows.getJSONObject(0).put("reason", secret)).toString()).isEmpty())
    }

    @Test fun pageMetadataRoundTripsAndSuccessfulPagesKeepRecentProblems() {
        val date = LocalDate.parse("2025-03-05")
        val problem = SyncEvent(SyncResult.GAPS, resource = HealthResource.HEART, reason = HealthReason.INVALID_RECORDS,
            page = SyncPage(date, date.plusDays(2), 3, 10, 7, 3))
        val json = problem.json()
        assertEquals(problem, SyncEvent.read(JSONObject(json.toString())))
        val legacy = JSONObject(json.toString()).apply { remove("page") }
        assertNull(SyncEvent.read(legacy).page)

        val saved = SyncEvent(SyncResult.PAGE_SAVED, resource = HealthResource.HEART)
        var history = listOf(problem)
        repeat(40) { history = keepRecentEvents(history + saved) }
        assertEquals(24, history.size)
        assertEquals(problem, history.first())
        assertTrue(history.drop(1).all { it == saved })
    }

    @Test fun relatedSeriesKeepOverlappingWorkoutsAndExclusiveEnd() {
        val zero = Instant.EPOCH
        val index = WorkoutIndex(listOf(WorkoutWindow(1, zero, zero.plusSeconds(5)),
            WorkoutWindow(2, zero.plusSeconds(1), zero.plusSeconds(2))))
        assertEquals("", index.related(zero.minusNanos(1)))
        assertEquals("1|2", index.related(zero.plusSeconds(1)))
        assertEquals("1", index.related(zero.plusSeconds(2)))
        assertEquals("", index.related(zero.plusSeconds(5)))
    }

    @Test fun multipleAutomaticPassesAndCyclicCursorAfterRestore() {
        val budget = HealthPageBudget()
        val pauses = (0..165).filter { budget.begin(HealthPosition(index = it)) }
        assertEquals(listOf(80, 160), pauses)
        val old = JSONObject("""{"i":1,"p":4,"token":"a","seen":[],"partial":false,"restarted":false}""")
        val restored = HealthPosition.decode(old)
        budget.begin(restored)
        assertFalse(budget.cyclic(restored, "b"))
        val next = restored.copy(page = 5, token = "b")
        budget.begin(next)
        assertTrue(budget.cyclic(next, "a"))
        assertTrue(budget.cyclic(next.copy(page = 499), "fresh"))
        budget.begin(next.restartWindow())
        assertFalse(budget.cyclic(HealthPosition(), "a"))
    }
}
