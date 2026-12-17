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

class WatchLab011Test {
    @get:Rule val folder = TemporaryFolder()
    private val began = Receipt(Instant.parse("2026-12-11T00:00:00Z"), 10_000)
    private fun bootPoint(ms: Long, ibi: List<Int?>? = null, status: List<Int?>? = null) =
        Point(ms, "elapsed_since_boot_ms", 70, 1, ibi, status)

    @Test fun presetsCustomAndUntilStoppedHaveExplicitBounds() {
        assertEquals(listOf(15L, 60L, 120L, 480L), presetMinutes)
        assertEquals(480 * MINUTE_MS, RecordingPlan.samsung(480).durationMs)
        assertEquals("custom", RecordingPlan.samsung(650).mode)
        assertEquals(720 * MINUTE_MS, RecordingPlan.samsung(720).durationMs)
        assertEquals(720 * MINUTE_MS, RecordingPlan.samsung(1, untilStopped = true).durationMs)
        assertThrows(IllegalArgumentException::class.java) { RecordingPlan.samsung(0) }
        assertThrows(IllegalArgumentException::class.java) { RecordingPlan.samsung(721) }
    }

    @Test fun elapsedDeadlineSeparatesLateDeliveriesAndExcludesUnplacedIbi() {
        val window = RecordingWindow(began, RecordingPlan.samsung(1))
        val end = window.plannedEnd
        val screens = ScreenTimeline(began.elapsed, true)
        screens.observe(began.elapsed + 100, false)
        val delayed = Receipt(window.utcAt(end + 10_000), end + 10_000)
        assertFalse(window.elapsedDeadlineReached(end - 1))
        assertTrue(window.elapsedDeadlineReached(end))
        val old = window.classify(bootPoint(end - 5), delayed, end, screens)
        assertEquals(WindowPosition.WITHIN, old.position)
        assertTrue(old.includeHr)
        assertFalse(old.includeIbi)
        assertEquals(ScreenState.OFF, old.screen)
        assertEquals(WindowPosition.AT_OR_AFTER_END, window.classify(bootPoint(end), delayed, end, screens).position)
        assertEquals(WindowPosition.UNKNOWN_LATE,
            window.classify(Point(0, "sdk_timestamp_ms", 76, 1), delayed, end, screens).position)
        val beforeEnd = Receipt(window.utcAt(end - 2), end - 2)
        val unknown = window.classify(Point(0, "sdk_timestamp_ms", 76, 1), beforeEnd, end, screens)
        assertEquals(ScreenState.UNKNOWN, unknown.screen)
        assertEquals(WindowPosition.DELIVERY_ONLY, unknown.position)
        val wallJump = beforeEnd.copy(utc = beforeEnd.utc.plusSeconds(600))
        val epoch = Point(beforeEnd.utc.toEpochMilli(), "sdk_timestamp_ms", 76, 1)
        assertEquals("sdk_epoch_inferred", window.classify(epoch, beforeEnd, end, screens).basis)
        assertEquals("receipt_only", window.classify(epoch, wallJump, end, screens).basis)
        assertEquals(2, screens.segments(began.elapsed, end).length())
    }

    @Test fun qualityUsesFiveMinuteBinsAndDoesNotJoinRunsAcrossInvalidOrBatchedLists() {
        val w = RecordingWindow(began, RecordingPlan.samsung(15))
        val q = Quality(w, Source.SAMSUNG)
        val screens = ScreenTimeline(began.elapsed, false)
        val beat = bootPoint(began.elapsed, listOf(801, 802, 803, 804, null, 805), listOf(0, 0, -1, 0, 0, 0))
        q.add(beat, w.classify(beat, began, w.plannedEnd, screens), began, 1, 2, false)
        q.add(beat, w.classify(beat, began, w.plannedEnd, screens), began, 1, 2, true)
        val receipt = Receipt(began.utc.plusMillis(301_000), began.elapsed + 301_000)
        val unknown = Point(0, "sdk_timestamp_ms", 70, 1, listOf(701), listOf(0))
        q.add(unknown, w.classify(unknown, receipt, w.plannedEnd, screens), receipt, 2, 1, false)
        val bins = q.json().getJSONArray("buckets")
        val first = bins.getJSONObject(0)
        assertEquals(4, first.getInt("ibiValid"))
        assertEquals(6, first.getInt("ibiTotal"))
        assertEquals(3L, first.getLong("validIbiRunCount"))
        assertEquals(2, first.getJSONObject("validIbiRunLengthsBeats").getInt("1"))
        assertEquals(1, first.getInt("duplicates"))
        assertEquals(1, first.getInt("batches"))
        assertEquals(2, first.getInt("deliveredSamples"))
        assertEquals(300_000, bins.getJSONObject(1).getInt("relativeStartMs"))
        assertEquals(1, bins.getJSONObject(1).getJSONObject("screenSamples").getInt("UNKNOWN"))
        assertFalse(q.json().toString().contains("heartRateBpm"))
    }

    @Test fun twelveHourReplayRecoversAndExportsEveryByteInCompanionCompatibleParts() {
        val journal = Journal(folder.newFolder())
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher())
        try {
            val window = RecordingWindow(began, RecordingPlan.samsung(720))
            val session = journal.start(Source.SAMSUNG, began, window.planMetadata())
            val screen = ScreenTimeline(began.elapsed, false)
            val raw = File(session, "measurements.jsonl")
            for (batch in 0 until 720) {
                val receiptElapsed = began.elapsed + batch * 60_000L + 59_500
                val receipt = Receipt(window.utcAt(receiptElapsed), receiptElapsed)
                val lines = (0 until 60).map { index ->
                    val second = batch * 60L + index
                    val point = bootPoint(began.elapsed + second * 1000,
                        if (index == 0) List(120) { 800 + it % 10 } else null,
                        if (index == 0) List(120) { 0 } else null)
                    window.classify(point, receipt, window.plannedEnd, screen)
                        .writeTo(point.json(receipt, second + 1, Source.SAMSUNG, batch.toLong(), index))
                        .put("batchSize", 60).put("exactDuplicate", false)
                }
                journal.append(session, lines)
            }
            val hash = raw.sha256()
            assertTrue(raw.length() in (RAW_PART_BYTES + 1) until (64L * 1024 * 1024))
            raw.appendText("{unfinished")
            assertEquals(listOf(session.name), journal.recover())
            assertEquals(hash, raw.sha256())
            val summary = journal.read(session)
            assertEquals("INTERRUPTED", summary.getString("status"))
            assertEquals(43_200, summary.getJSONObject("counts").getInt("storedRows"))
            val q = JSONObject(File(session, "quality_5m.json").readText())
            assertEquals(144, q.getJSONArray("buckets").length())
            val export = DiagnosticArchive(journal, Diagnostics(scope, journal.diagnostics) { began })
            val diagnostic = export.create(JSONObject(), session, false).single()
            ZipFile(diagnostic).use {
                assertNotNull(it.getEntry("quality_5m.json"))
                assertNull(it.getEntry("measurements.jsonl"))
            }
            val parts = export.create(JSONObject(), session, true)
            assertTrue(parts.size > 1)
            val inbox = ArchiveInbox(folder.newFolder())
            val reassembled = folder.newFile()
            reassembled.outputStream().use { output ->
                parts.forEachIndexed { index, part ->
                    assertTrue(part.length() <= ZIP_LIMIT)
                    val request = ArchiveRequest(part.sha256(), part.length())
                    val copy = part.inputStream().use { inbox.receive(request, it) }
                    ZipFile(copy).use { zip ->
                        val details = JSONObject(zip.getInputStream(zip.getEntry("manifest.json")).bufferedReader().readText())
                            .getJSONObject("rawArchive")
                        assertEquals(hash, details.getString("measurementsSha256"))
                        assertEquals(index + 1, details.getInt("part"))
                        zip.getInputStream(zip.getEntry(details.getString("entry"))).use { it.copyTo(output) }
                    }
                }
            }
            assertEquals(raw.length(), reassembled.length())
            assertEquals(hash, reassembled.sha256())
            println("Synthetic 12h: 43,200 rows; raw bytes=${raw.length()}; diagnostic ZIP bytes=${diagnostic.length()}; " +
                "raw ZIP parts=${parts.size}; total compressed bytes=${parts.sumOf(File::length)}")
        } finally { scope.cancel() }
    }
}
