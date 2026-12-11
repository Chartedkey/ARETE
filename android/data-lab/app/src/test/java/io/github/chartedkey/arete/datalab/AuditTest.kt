package io.github.chartedkey.arete.datalab

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset

class AuditTest {
    private val metric = Metric("sleep", "Сон", "start, end, samples", "интервал")
    private val samsung = Origin(SourceCategory.SAMSUNG, DeviceCategory.WATCH, "private.package", "private.model")
    private val other = Origin(SourceCategory.OTHER, DeviceCategory.PHONE, "other.private")
    private val window = AuditWindow.from(LocalDate.parse("2026-01-01"), LocalDate.parse("2027-01-01"),
        ZoneOffset.UTC, Instant.parse("2027-06-01T00:00:00Z"))

    @Test fun calendarUsesSelectedZoneAndCapsAtNow() {
        val zone = ZoneId.of("America/New_York")
        val cutoff = time("2026-12-11T00:00:00Z")
        val cut = AuditWindow.from(LocalDate.parse("2026-01-01"), LocalDate.parse("2027-01-01"), zone, cutoff)
        assertEquals(time("2026-01-01T05:00:00Z"), cut.start)
        assertEquals(cutoff, cut.end)
        assertEquals(time("2026-04-01T04:00:00Z"), cut.chunks()[3].start)
        assertFalse(cut.contains(cutoff))
        assertEquals(12, cut.months().size)
    }

    @Test fun paginationRepeatBoundaryAndOverlappingOrigins() = runTest {
        val previous = row("before", "2025-12-31T23:00:00Z", "2026-01-01T01:00:00Z",
            samples = listOf("2025-12-31T23:59:50Z", "2026-01-01T00:00:00Z", "2026-01-01T00:00:15Z"))
        val overlap = row("overlap", "2026-01-31T23:30:00Z", "2026-02-01T00:30:00Z", origin = other)
        val point = row("point", "2026-02-01T00:00:00Z")
        val recordAtExclusiveEnd = row("outside", "2027-01-01T00:00:00Z")
        val reader = fake { range, page ->
            when {
                range.start < window.start && page == null -> Page(listOf(previous, overlap), "more")
                range.start < window.start -> Page(listOf(previous, recordAtExclusiveEnd), null)
                range.start == time("2026-02-01T00:00:00Z") -> Page(listOf(overlap, point), null)
                else -> Page(emptyList(), null)
            }
        }
        val result = scanMetric(reader, metric, window)
        assertEquals(result, scanMetric(reader, metric, window))
        assertEquals(Coverage.SUCCESS, result.status)
        assertEquals(Totals(3, 2, 0, 3), result.totals)
        assertEquals(2L, result.months.getValue(YearMonth.parse("2026-01")).records)
        assertEquals(2L, result.months.getValue(YearMonth.parse("2026-02")).records)
        assertEquals(0L, result.months.getValue(YearMonth.parse("2026-03")).records)
        assertEquals(2, result.origins.size)
        assertEquals(Cadence(1, 15, 16, 15), result.cadence)
        assertEquals(2L, scanMetric(reader, metric, window, { it == samsung }).totals.records)
        assertEquals(window.start, result.first)
    }

    @Test fun historyDistinctFromDataAccessAndEmptiness() = runTest {
        for (history in listOf(History.DENIED, History.UNAVAILABLE)) {
            val result = scanMetric(fake(history), metric, window)
            assertEquals(Coverage.PARTIAL, result.status)
            assertEquals(history, result.history)
            assertEquals(0L, result.totals.records)
        }
        assertEquals(Coverage.EMPTY, scanMetric(fake(), metric, window).status)
        val denied = fake(denied = Coverage.DENIED) { _, _ -> error("must not read") }
        assertEquals(Coverage.DENIED, scanMetric(denied, metric, window).status)
    }

    @Test fun partialErrorAndCancellationDoNotExposeProviderMessages() = runTest {
        val mixed = fake { range, _ ->
            if (range.start < window.start) throw SecurityException("PRECISE PRIVATE CONTENT")
            Page(emptyList(), null)
        }
        val result = scanMetric(mixed, metric, window)
        assertEquals(Coverage.PARTIAL, result.status)
        assertFalse(technicalJson(listOf(result)).contains("PRECISE PRIVATE CONTENT"))
        assertEquals(Coverage.ERROR, scanMetric(fake { _, _ -> error("private") }, metric, window).status)
        try {
            scanMetric(fake { _, _ -> throw CancellationException() }, metric, window)
            fail("Cancellation must propagate")
        } catch (_: CancellationException) {
            // Expected.
        }
    }

    @Test fun repeatedPaginationTokenStopsMetricWithoutDroppingReadRecords() = runTest {
        val sample = row("one", "2026-01-03T08:13:52Z")
        val result = scanMetric(fake { _, _ -> Page(listOf(sample), "same-token") }, metric, window)
        assertEquals(Coverage.PARTIAL, result.status)
        assertEquals(1L, result.totals.records)
    }

    @Test fun exportOmitsObservationsAndExactOriginFields() = runTest {
        val privateRow = row("private-id", "2026-01-03T08:13:52Z").copy(preview = "117 уд/мин")
        val result = scanMetric(fake { _, _ -> Page(listOf(privateRow), null) }, metric, window)
        val json = technicalJson(listOf(result))
        val markdown = technicalMarkdown(listOf(result))
        for (report in listOf(json, markdown)) {
            for (privateText in listOf("private-id", "08:13:52", "117 уд/мин", "private.package", "private.model")) {
                assertFalse(report.contains(privateText))
            }
            assertTrue(report.contains("2026-01"))
        }
        assertTrue(json.contains("SAMSUNG"))
    }

    @Test fun aggregateBucketsAreNotRawRecords() = runTest {
        val daily = metric.copy(aggregate = true)
        val day = row("bucket", "2026-01-03T00:00:00Z", "2026-01-04T00:00:00Z")
        val adapter = fake(History.PROVIDER) { range, _ ->
            assertTrue(range.start >= window.start)
            Page(if (range.start == window.start) listOf(day, day) else emptyList(), null)
        }
        val scan = scanMetric(adapter, daily, window)
        assertEquals(Coverage.SUCCESS, scan.status)
        assertEquals(Totals(0, 0, 0, 1, buckets = 1), scan.totals)
        assertEquals(1L, scan.months.getValue(YearMonth.parse("2026-01")).buckets)
        assertTrue(technicalJson(listOf(scan)).contains("\"buckets\": 1"))
    }

    @Test fun associateIsOwnedByParentQueryButCountedInItsOwnMonth() = runTest {
        val child = row("child", "2026-02-01T00:03:00Z").copy(queryAnchor = time("2026-01-31T23:00:00Z"))
        val result = scanMetric(fake(History.PROVIDER) { range, _ ->
            Page(if (range.start < window.start) listOf(child) else emptyList(), null)
        }, metric, window)
        assertEquals(Coverage.SUCCESS, result.status)
        assertEquals(1L, result.totals.records)
        assertEquals(0L, result.months.getValue(YearMonth.parse("2026-01")).records)
        assertEquals(1L, result.months.getValue(YearMonth.parse("2026-02")).records)
    }

    private fun fake(
        history: History = History.GRANTED,
        denied: Coverage? = null,
        read: (ClosedOpenRange, String?) -> Page = { _, _ -> Page(emptyList(), null) }
    ) = object : ReadAdapter {
        override val channel = "Synthetic"
        override val metrics = listOf(metric)
        override suspend fun access() = Access(history, mapOf(metric.key to denied))
        override suspend fun read(metric: Metric, range: ClosedOpenRange, page: String?) = read(range, page)
    }

    private fun row(id: String, start: String, end: String? = null, origin: Origin = samsung,
        samples: List<String> = emptyList()) =
        Observation(id, time(start), end?.let(::time), ZoneOffset.UTC, ZoneOffset.UTC, origin, samples.map(::time))

    private fun time(value: String) = Instant.parse(value)
}
