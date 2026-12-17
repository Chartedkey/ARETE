package io.github.chartedkey.arete.research.connectors.coros

import io.github.chartedkey.arete.research.core.*
import java.time.LocalDate
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CorosHistoryTest {
    private val day = LocalDate.of(2026, 12, 12)
    private fun read(resource: CorosResource, text: String, through: LocalDate = day) =
        decodeHistory(CorosWindow(resource, day, through), day.plusDays(1), JSONObject().put("content",
            JSONArray().put(JSONObject().put("type", "text").put("text", text))))

    @Test fun inclusiveRangeNeverRequestsEarlierDaysOrDevices() {
        val end = day.plusDays(14)
        val plan = corosPlan(end)
        assertEquals(12, plan.size)
        for (resource in CorosResource.entries) {
            val windows = plan.filter { it.resource == resource }
            assertEquals("20261212", windows.first().arguments().getString("startDate"))
            assertEquals("20261226", windows.last().arguments().getString("endDate"))
            assertTrue(windows.zipWithNext().all { (a, b) -> a.last.plusDays(1) == b.first })
            assertTrue(resource.tool in readable && resource.tool != "queryDevices")
        }
        assertThrows(IllegalArgumentException::class.java) { corosPlan(day.minusDays(1)) }
    }

    @Test fun sleepUsesWakeDateNoAssumedOffsetAndNoDevice() {
        val batch = read(CorosResource.SLEEP, """
            Sleep Overview

            2026-12-12
            Sleep Score: 91
            Daily Sleep: 7h 57min (incl. naps)
            Main Sleep (asleep): 7h 57min
            Main Sleep Window: 23:28 - 07:30
            private-marker
        """.trimIndent())
        assertNull(batch.gap)
        assertEquals(listOf(91.0, 28620.0, 28620.0), batch.page.measurements.map { it.value })
        assertTrue(batch.page.measurements.all { it.interval.localDate == day && it.interval.startOffset == null &&
            it.provenance.device == null && it.provenance.method == Method.UNKNOWN })
        assertTrue(batch.page.originals.none { "private-marker" in it.bytes.decodeToString() })
        assertTrue(batch.page.assignLocalRevisions)
    }

    @Test fun boundedReadingsAndMissingDayAreNotConfusedWithEmptiness() {
        val pulse = read(CorosResource.PULSE, "$day: 66.25 bpm\n2026-12-13\nAverage Heart Rate: 59 bpm", day.plusDays(1))
        assertNull(pulse.gap)
        assertEquals(listOf(66.25, 59.0), pulse.page.measurements.map { it.value })
        assertTrue(pulse.page.dailyCoverage.last().provisional)
        val missing = read(CorosResource.PULSE, "2026-12-13: 60 bpm", day.plusDays(1))
        assertEquals(CorosGap.INCOMPLETE, missing.gap)
        assertEquals(Availability.PARTIAL, missing.page.dailyCoverage.first().status)
        val hrv = read(CorosResource.HRV, "$day\nAverage HRV: 31.26 ms\nBaseline: 39 ms")
        assertEquals(31.26, hrv.page.measurements.single().value!!, 0.0)
        assertEquals(Method.UNKNOWN, hrv.page.measurements.single().provenance.method)
        assertEquals(Availability.EMPTY, read(CorosResource.HRV, "No data").page.dailyCoverage.single().status)
        for (text in listOf("2026-12-11: 99 bpm", "2026-12-13: 99 bpm", "unknown", "access denied", "$day: 0 bpm",
            "$day: 66 bpm\n$day: 67 bpm", "66 bpm", "$day: 62 ms", "$day: 60 bpm in error")) {
            val result = read(CorosResource.PULSE, text)
            assertEquals(CorosGap.FORMAT, result.gap)
            assertTrue(result.page.dailyCoverage.isEmpty())
            assertTrue(result.page.measurements.isEmpty())
        }
    }

    @Test fun structuredDailyRowsAndJsonText() {
        val window = CorosWindow(CorosResource.HRV, day, day)
        val row = """{"data":[{"date":"20261212","avgHrv":48.2}]}"""
        val structured = decodeHistory(window, day, JSONObject().put("structuredContent", JSONObject(row)))
        assertEquals(48.2, structured.page.measurements.single().value!!, 0.0)
        assertEquals(48.2, read(CorosResource.HRV, row).page.measurements.single().value!!, 0.0)
        assertEquals(CorosGap.FORMAT, read(CorosResource.HRV, """{"error":"private","data":[]}""").gap)
    }

    @Test fun sportSummaryUsesOnlyReportedDayAndStableId() {
        val block = "Sport Records — $day to $day (1 records)\n\n1. Sport(9807) — $day\n" +
            "   Duration: 2:12:38 | Distance: 12.03 km\n   Average Pace: 11:01 /km"
        val workout = read(CorosResource.SPORTS, block).workouts.single()
        assertEquals(workout.id, read(CorosResource.SPORTS, block).workouts.single().id)
        assertEquals(day, workout.data.calendarDate)
        assertNull(workout.data.start)
        assertEquals(listOf(7958.0, 12030.0), workout.data.values.map { it.value })
        val named = block + "\nLabel ID: private-marker"
        val first = read(CorosResource.SPORTS, named).workouts.single()
        assertEquals(first.id, read(CorosResource.SPORTS, named.replace("12.03", "12.04")).workouts.single().id)
        assertFalse("private-marker" in first.sourceRecord!!.original.bytes.decodeToString())
        assertEquals(CorosGap.FORMAT, read(CorosResource.SPORTS, block.replace("1 records", "2 records")).gap)
        assertEquals(Availability.EMPTY, read(CorosResource.SPORTS, "Sport Records (0 records)").page.dailyCoverage.single().status)
    }

    @Test fun refusesTruncatedOrAmbiguousWorkoutLists() {
        val line = "1. Sport(1) — $day\nDuration: 0:12:00"
        assertEquals(CorosGap.FORMAT, read(CorosResource.SPORTS, "$line\n$line").gap)
        val full = (1..20).joinToString("\n") { "$line | Label ID: synthetic-$it" }
        assertEquals(CorosGap.LIMIT, read(CorosResource.SPORTS, full).gap)
    }

    @Test fun dailyPulseRequestsOnlyHeartRateAndKeepsTheAverage() {
        for (resource in CorosResource.entries) {
            val args = CorosWindow(resource, day, day).arguments()
            if (resource == CorosResource.PULSE) {
                assertEquals("queryDailyHealthData", resource.tool)
                assertEquals("heartRate", args.getString("metrics"))
            } else assertFalse(args.has("metrics"))
        }
        val batch = read(CorosResource.PULSE, "## $day\n**Heart Rate**: Avg: 67 bpm | Min: 48 bpm | Max: 141 bpm\nResting HR: 52 bpm")
        assertNull(batch.gap)
        assertEquals(67.0, batch.page.measurements.single().value!!, 0.0)
        assertTrue(batch.page.originals.single().bytes.decodeToString().contains("queryDailyHealthData"))
        for (line in listOf("Resting HR: 65 bpm", "Heart Rate: Max: 123 bpm", "Min: 48 bpm", "Avg HR: 20 ms")) {
            assertEquals(CorosGap.FORMAT, read(CorosResource.PULSE, "$day\n$line").gap)
        }
    }

    @Test fun formattedRepliesRetainUnitsAndRejectAmbiguousWrappers() {
        val window = CorosWindow(CorosResource.HRV, day, day)
        val raw = "```text\n## **$day**\n- **Average HRV:** 43 ms\n```"
        val wrapper = JSONObject().put("result", raw)
        val response = JSONObject().put("structuredContent", wrapper)
        assertEquals(43.0, decodeHistory(window, day, response).page.measurements.single().value!!, 0.0)
        val sleep = read(CorosResource.SLEEP, "\uFEFF```json\n[{\"date\":\"$day\",\"sleepScore\":85}]\n```")
        assertEquals(85.0, sleep.page.measurements.single().value!!, 0.0)
        val sports = read(CorosResource.SPORTS, "```\n1. Sport(1) — $day\nDuration: 0:05:00\n```")
        assertEquals(1, sports.workouts.size)
        wrapper.put("error", "confidential")
        assertEquals(CorosFormat.STRUCTURED, decodeHistory(window, day, response).format)
        assertEquals(CorosGap.FORMAT, read(CorosResource.HRV, raw.dropLast(3)).gap)
        assertEquals(CorosGap.FORMAT, read(CorosResource.HRV, "[] trailing").gap)
    }

    @Test fun failedDecodingReportsOnlyTheStage() {
        assertEquals(CorosFormat.DAILY_DATE, read(CorosResource.SLEEP, "private").format)
        assertEquals(CorosFormat.DAILY_FIELD, read(CorosResource.HRV, "$day\nprivate").format)
        assertEquals(CorosFormat.SPORTS_TEXT, read(CorosResource.SPORTS, "private").format)
        val partial = read(CorosResource.PULSE, "$day: 70 bpm\n$day: 60 bpm")
        assertEquals(CorosGap.FORMAT, partial.gap)
        assertTrue(partial.page.measurements.isEmpty() && partial.page.originals.isEmpty())
    }
}
