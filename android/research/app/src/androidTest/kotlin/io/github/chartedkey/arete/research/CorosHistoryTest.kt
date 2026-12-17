package io.github.chartedkey.arete.research

import androidx.test.platform.app.InstrumentationRegistry
import io.github.chartedkey.arete.research.connectors.coros.*
import io.github.chartedkey.arete.research.core.*
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CorosHistoryTest {
    @Test fun importResumesAndRevisesWithoutDevicesOrOwnerData() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as ResearchApplication
        val repo = app.repository
        val id = ConnectionId(UUID.randomUUID().toString())
        val source = SourceId("coros.${id.value}")
        val day = COROS_FIRST_DAY
        val owner = AccountRef("synthetic-owner")
        val connection = Connection(id, COROS, owner, "Synthetic COROS", ConnectionState.CONNECTED)
        repo.register(connection, Source(source, id, connection.label, false), emptyList(), emptyList())
        val calls = mutableListOf<String>()
        var offline = true
        var score = 84
        var duration = "0:45:00"
        val reader = object : CorosReader {
            override suspend fun read(connection: ConnectionId, tool: String, arguments: JSONObject): JSONObject {
                assertEquals(id, connection)
                assertEquals("20261212", arguments.getString("startDate"))
                assertEquals("20261212", arguments.getString("endDate"))
                calls += tool
                val text = when (tool) {
                    "querySleepOverview" -> "Sleep Overview\n$day\nSleep Score: $score\nDaily Sleep: 8h 15min\nMain Sleep (asleep): 8h 5min"
                    "queryDailyHealthData" -> {
                        assertEquals("heartRate", arguments.getString("metrics"))
                        if (offline) throw CorosFailure(CorosProblem.NETWORK)
                        "$day: Heart Rate: Avg: 68 bpm | Min: 40 bpm"
                    }
                    "querySleepHrv" -> "$day\nAverage HRV: 42.7 ms"
                    "querySportRecords" -> "Sport Records (1 record)\n1. Sport(123) — $day\nDuration: $duration | Label ID: synthetic-private"
                    else -> error("Unexpected tool")
                }
                return JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))
            }
        }
        suspend fun collect() = CorosSync(app, reader) { day }.collect(connection) {}
        try {
            val failure = runCatching { collect() }.exceptionOrNull()
            assertEquals(CorosProblem.NETWORK, (failure as CorosFailure).problem)
            assertFalse(checkNotNull(repo.checkpoint(source)).complete)
            assertEquals(3, repo.history(true).count { it.source.id == source })
            offline = false
            collect()
            assertEquals(1, calls.count { it == "querySleepOverview" })
            assertTrue(checkNotNull(repo.checkpoint(source)).complete)
            assertEquals(4L, repo.stats(source).pages)
            assertEquals(7L, repo.stats(source).processed)
            assertEquals(6, repo.dailyCoverage(source, day, day).count { it.provisional })
            val workout = app.training.entries().single { it.key.source == source }
            assertEquals(day, workout.date)
            collect()
            assertEquals(6, repo.history(false).count { it.source.id == source })
            assertEquals(1, app.training.revisionHistory(workout.key).size)
            score = 87
            duration = "0:46:00"
            collect()
            assertEquals(7, repo.history(false).count { it.source.id == source })
            assertEquals(2, app.training.revisionHistory(workout.key).size)
            assertEquals(1, app.training.entries().count { it.key.source == source })
            val event = SyncEvent(SyncResult.GAPS, coros = CorosResource.PULSE, gap = CorosGap.FORMAT,
                corosFormat = CorosFormat.DAILY_FIELD)
            val row = event.json()
            assertTrue("queryDailyHealthData · FORMAT · DAILY_FIELD" in SyncEvent.read(row).text())
            row.remove("dailyPulse")
            row.put("corosFormat", "private-marker")
            val old = SyncEvent.read(row)
            assertTrue("queryAvgHeartRate" in old.text() && "private-marker" !in old.text())
            val report = app.diagnosticReport()
            assertTrue("querySportRecords" in report && "queryDailyHealthData" in report)
            assertFalse("synthetic-private" in report || owner.value in report || id.value in report || "42.7 ms" in report)
            val bytes = ByteArrayOutputStream()
            ResearchArchive(repo.reports, app.training).write(ExportSelection(day, day, mapOf(source to "COROS"),
                repo.reports.metrics(source).toSet(), listOf(workout), api = true), bytes)
            val files = mutableMapOf<String, String>()
            ZipInputStream(bytes.toByteArray().inputStream()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    files[entry.name] = zip.readBytes().decodeToString()
                }
            }
            assertTrue(files.keys.any { it.startsWith("api/") })
            assertFalse(files.values.any { "synthetic-private" in it || owner.value in it })
            assertTrue(files.getValue("training.csv").contains(day.toString()))
            assertTrue(files.getValue("measurements.csv").contains("coros.sleep.hrv"))
            assertFalse(calls.contains("queryDevices"))
        } finally {
            repo.disconnect(id)
        }
        Unit
    }
}
