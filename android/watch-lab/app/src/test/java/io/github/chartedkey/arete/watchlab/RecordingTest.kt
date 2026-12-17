package io.github.chartedkey.arete.watchlab

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant
import java.util.zip.ZipFile

class RecordingTest {
    @get:Rule val folder = TemporaryFolder()
    private val receipt = Receipt(Instant.parse("2026-12-11T00:00:00Z"), 10)
    private fun point(time: Long, ibi: List<Int?>? = null, status: List<Int?>? = null, hrStatus: Int = 1) =
        Point(time, "sdk_timestamp_ms", 70, hrStatus, ibi, status)

    @Test fun preservesBatchIbiOnceAndKeepsNullsAndDifferentTimestamps() {
        val batch = listOf(point(1000, listOf(801, 802, 803), listOf(0, -1, null)), point(2000))
        val stats = SessionStats(Source.SAMSUNG)
        for (row in batch) assertTrue(stats.accept(row))
        assertFalse(stats.accept(batch.first()))
        assertTrue(stats.accept(point(1000, listOf(801, 802, 803), listOf(0, -1, null), -3)))
        val counts = stats.json()
        assertEquals(2L, counts.getLong("validIbi"))
        assertEquals(4L, counts.getLong("invalidIbi"))
        assertEquals(2L, counts.getLong("validHr"))
        assertEquals(1L, counts.getLong("nullIbiLists"))
        assertEquals(1L, counts.getLong("exactDuplicates"))
        assertEquals(1L, counts.getLong("outOfOrder"))
        val raw = batch[0].json(receipt, 1, Source.SAMSUNG, 3, 0)
        assertEquals(batch[0], Point.read(JSONObject(raw.toString())))
        assertEquals(1000L, raw.getLong("measurementTimestampMs"))
        assertEquals(10L, raw.getLong("receivedElapsedMs"))
        assertTrue(batch[1].json(receipt, 2, Source.SAMSUNG, 3, 1).isNull("ibiMs"))
    }

    @Test fun healthServicesNeverFabricatesIbiAndSamsungDetectsCadenceGaps() {
        val health = SessionStats(Source.HEALTH_SERVICES)
        health.accept(Point(23, "elapsed_since_boot_ms", 72.5, null))
        assertEquals(1L, health.validHr)
        assertEquals(0L, health.validIbi)
        assertTrue(health.json().isNull("gapsAtLeast3s"))
        val samsung = SessionStats(Source.SAMSUNG)
        listOf(1000L, 2000L, 7500L).forEach { samsung.accept(point(it)) }
        assertEquals(1L, samsung.json().getLong("gapsAtLeast3s"))
        assertEquals(5500L, samsung.json().getLong("maxGapMs"))
    }

    @Test fun interruptedJournalKeepsDurableRowsAndRemovesIncompleteTail() {
        val store = Journal(folder.newFolder())
        val session = store.start(Source.SAMSUNG, receipt)
        val raw = File(session, "measurements.jsonl")
        store.append(session, listOf(point(1234, listOf(801), listOf(0)).json(receipt, 1, Source.SAMSUNG, 1, 0)))
        raw.appendText("{\"" + "x".repeat(9000))
        assertEquals(listOf(session.name), store.recover())
        assertEquals(1, raw.readLines().size)
        val summary = store.read(session)
        assertEquals("INTERRUPTED", summary.getString("status"))
        assertEquals(1, summary.getJSONObject("counts").getInt("storedRows"))
        assertTrue(store.recover().isEmpty())
    }

    @Test fun logsRotateAtFiveFilesAndNeverContainExceptionMessages() {
        val directory = folder.newFolder()
        val log = RotatingEvents(directory, maxBytes = 120)
        repeat(30) { log.append(JSONObject().put("event", it).put("padding", "x".repeat(60)).toString()) }
        assertEquals(5, directory.listFiles()!!.size)
        assertTrue(directory.listFiles()!!.all { it.length() <= 120 })
        assertEquals(listOf(25, 26, 27, 28, 29), log.snapshot().map { JSONObject(it).getInt("event") })
        val error = sanitized(IllegalStateException("TOKEN=private; mac=00:11:22:33"))
        assertTrue(error.toString().contains("IllegalStateException"))
        assertTrue(error.getJSONArray("frames").length() > 0)
        assertFalse(error.toString().contains("TOKEN"))
    }

    @Test fun diagnosticZipDoesNotIncludeMeasurementsAndMatchesChecksums() {
        val store = Journal(folder.newFolder())
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher())
        try {
            val diag = Diagnostics(scope, store.diagnostics) { receipt }
            val session = store.start(Source.SAMSUNG, receipt)
            store.append(session, listOf(point(1234, listOf(801), listOf(0)).json(receipt, 1, Source.SAMSUNG, 1, 0)))
            store.save(session, store.read(session).put("status", "COMPLETED"))
            val export = DiagnosticArchive(store, diag)
            val file = export.create(JSONObject().put("schemaVersion", 1), session, false).single()
            assertEquals(file.nameWithoutExtension, file.sha256())
            ZipFile(file).use { zip ->
                assertNull(zip.getEntry("measurements.jsonl"))
                val checksums = zip.getInputStream(zip.getEntry("checksums.sha256")).bufferedReader().readLines()
                assertEquals(5, checksums.size)
                for (line in checksums) {
                    val (expected, name) = line.split("  ", limit = 2)
                    val content = zip.getInputStream(zip.getEntry(name)).readBytes()
                    assertEquals(expected, java.security.MessageDigest.getInstance("SHA-256").digest(content)
                        .joinToString("") { "%02x".format(it) })
                }
            }
            ZipFile(export.create(JSONObject(), session, true).single()).use { zip ->
                assertNotNull(zip.getEntry("measurements.jsonl"))
            }
        } finally { scope.cancel() }
    }

    @Test fun unsupportedBatteryValuesRemainNull() {
        val state = Battery(null, null, null, null, null, false, false, null, 50)
        val fields = state.csv(receipt, true, 0, "test").trim().split(',')
        assertEquals(List(5) { "null" }, fields.subList(3, 8))
        assertEquals("false", fields[12])
    }

    @Test fun diagnosticsIncludeSelectedSessionEventsAndQualityWithoutRaw() = kotlinx.coroutines.runBlocking {
        val store = Journal(folder.newFolder())
        val scope = CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
        try {
            val diagnostics = Diagnostics(scope, store.diagnostics) { receipt }
            val selected = store.start(Source.SAMSUNG, receipt)
            val another = store.start(Source.SAMSUNG, receipt)
            store.saveQuality(selected, JSONObject().put("buckets", org.json.JSONArray()))
            diagnostics.emit("sdk_flush_callback", "sdk_flush", selected.name)
            diagnostics.emit("unrelated_session", "sdk_flush", another.name)
            diagnostics.flush()
            val archive = DiagnosticArchive(store, diagnostics).create(JSONObject(), selected, false).single()
            ZipFile(archive).use { zip ->
                val log = zip.getInputStream(zip.getEntry("events.jsonl")).bufferedReader().readText()
                assertTrue(log.contains("sdk_flush_callback"))
                assertFalse(log.contains("unrelated_session"))
                assertNotNull(zip.getEntry("quality_5m.json"))
                assertNull(zip.getEntry("measurements.jsonl"))
            }
        } finally { scope.cancel() }
    }

}
