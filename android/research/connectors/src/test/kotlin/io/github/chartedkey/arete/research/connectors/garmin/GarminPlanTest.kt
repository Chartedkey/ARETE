package io.github.chartedkey.arete.research.connectors.garmin

import io.github.chartedkey.arete.research.core.*
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GarminPlanTest {
    private val today = LocalDate.of(2026, 12, 14)
    private val step = GarminMetric.STEPS.definition.id

    @Test fun plannedCountsUseOfficialRangesAndDailyPaths() {
        for ((days, count) in mapOf(7L to 25, 30L to 110, 90L to 322)) {
            val first = today.minusDays(days - 1)
            val plan = GarminPlan.create(first, today, GarminSyncMode.INCREMENTAL, emptyList())
            assertEquals(count, plan.requests.size)
            assertEquals(today, plan.requests.first().last)
            for (endpoint in GarminEndpoint.entries) {
                val requests = plan.requests.filter { it.endpoint == endpoint }
                assertEquals(days.toInt(), requests.flatMap { it.dates().toList() }.distinct().size)
                assertTrue(requests.all { if (endpoint.ranged) it.dates().count() <= 7 else it.first == it.last })
                assertEquals(first, requests.minOf { it.first })
                assertEquals(today, requests.maxOf { it.last })
            }
            val decoded = GarminPlan.restore(plan.encode())!!
            assertEquals(plan.requests.drop(2), decoded.requests.drop(2))
        }
        val dates = today.minusDays(6)
        assertEquals("/sleep-service/sleep/dailySleepSummariesByDate?startDate=$dates&endDate=$today",
            GarminRequest(GarminEndpoint.SLEEP, dates, today).path())
        assertEquals("/hrv-service/hrv/daily/$dates/$today", GarminRequest(GarminEndpoint.HRV_SUMMARY, dates, today).path())
        assertEquals("/usersummary-service/v2/dailysummaries?startDate=$dates&endDate=$today",
            GarminRequest(GarminEndpoint.DAILY, dates, today).path())
        assertEquals("/wellness-service/wellness/bodyBattery/reports/daily?startDate=$dates&endDate=$today",
            GarminRequest(GarminEndpoint.BATTERY, dates, today).path())
    }

    @Test fun incrementalRefreshesThreeDaysWhileGapsStayOnTheirOwnPlan() {
        val first = today.minusDays(8)
        val missing = first.plusDays(2)
        val partial = first.plusDays(3)
        val denied = first.plusDays(1)
        val provisional = first.plusDays(4)
        val coverage = generateSequence(first) { it.plusDays(1).takeIf { day -> day <= today } }.flatMap { day ->
            GarminEndpoint.entries.asSequence().flatMap { endpoint ->
                endpoint.metricIds.asSequence().map { id ->
                    DailyCoverage(day, id, when {
                        id == step && day == missing -> Availability.EMPTY
                        id == step && day == partial -> Availability.PARTIAL
                        id == step && day == denied -> Availability.DENIED
                        else -> Availability.AVAILABLE
                    }, provisional = id == step && day == provisional)
                }
            }
        }.toList()
        val incremental = GarminPlan.create(first, today, GarminSyncMode.INCREMENTAL, coverage)
        assertEquals(14, incremental.requests.size)
        assertTrue(today.minusDays(2) >= incremental.requests.first().first)
        assertEquals(listOf(provisional), incremental.requests.filter { it.first < today.minusDays(2) }.map { it.first })
        val gaps = GarminPlan.create(first, today, GarminSyncMode.GAPS, coverage)
        assertEquals(listOf(GarminRequest(GarminEndpoint.DAILY, missing, provisional)), gaps.requests)
        val shortened = GarminPlan.create(partial, today, GarminSyncMode.GAPS, coverage)
        assertEquals(GarminRequest(GarminEndpoint.DAILY, partial, provisional), shortened.requests.single())
    }

    @Test fun coverageDistinguishesNeverRequestedPendingAndIncomplete() {
        val first = today.minusDays(8)
        val rows = listOf(
            DailyCoverage(first, step, Availability.AVAILABLE),
            DailyCoverage(first.plusDays(1), step, Availability.PARTIAL),
            DailyCoverage(first.plusDays(2), step, Availability.EMPTY),
            DailyCoverage(first.plusDays(3), step, Availability.UNSUPPORTED),
            DailyCoverage(first.plusDays(4), step, Availability.DENIED),
            DailyCoverage(first.plusDays(5), step, Availability.ERROR),
            DailyCoverage(today, step, Availability.AVAILABLE, provisional = true),
        )
        val pending = listOf(GarminRequest(GarminEndpoint.DAILY, first.plusDays(6), first.plusDays(6)))
        assertEquals(mapOf(Availability.AVAILABLE to 1, Availability.PARTIAL to 2, Availability.EMPTY to 1,
            Availability.UNSUPPORTED to 1, Availability.DENIED to 1, Availability.ERROR to 1,
            Availability.NOT_SYNCED to 1, Availability.NOT_REQUESTED to 1),
            summarizeGarminCoverage(first, today, rows, pending)[step])
    }

    @Test fun archivedRangeCanBeRenormalizedWithoutGarmin() {
        val range = GarminRequest(GarminEndpoint.SLEEP, today.minusDays(1), today)
        val key = "test-fixture-personal-key"
        val body = JSONArray("""[
          {"calendarDate":"${range.first}","sleepTimeSeconds":24000,
           "sleepScores":{"overall":{"value":75,"qualifierKey":"GOOD","optimalEnd":80}},
           "userProfilePK":123456789,"userNote":"note","sleepNeed":{"deviceId":87654321,"actual":490},"feedbackPhrase":"$key"},
          {"calendarDate":"$today","sleepTimeSeconds":24400,"averageRespirationValue":14}
        ]""")
        val page = normalizeGarminResponse(range, body, today, listOf(key))
        assertEquals(3, page.measurements.size)
        val raw = page.originals.single()
        assertTrue(page.measurements.all { it.originalKey == raw.key })
        val envelope = JSONObject(raw.bytes.decodeToString())
        assertEquals(GARMIN_CLEANED_MEDIA_TYPE, raw.mediaType)
        assertEquals(2, envelope.getInt("normalizerVersion"))
        assertEquals("s", envelope.getJSONObject("normalizedMetricUnits").getString("garmin.sleep"))
        assertEquals(80, envelope.getJSONArray("response").getJSONObject(0).getJSONObject("sleepScores")
            .getJSONObject("overall").getInt("optimalEnd"))
        val text = raw.bytes.decodeToString()
        listOf("deviceId", "87654321", "userProfilePK", "123456789", "userNote", key).forEach { assertFalse(text.contains(it)) }
        val replay = replayGarminOriginal(raw)
        assertEquals(page.measurements, replay.measurements)
        assertTrue(replay.dailyCoverage.isEmpty())
        assertTrue(replay.originals.single().bytes.contentEquals(raw.bytes))
        assertTrue(page.dailyCoverage.filter { it.date == today }.all { it.provisional })
    }

    @Test fun invalidRangeIsNotEmptyAndMissingDaysStayDistinct() {
        val range = GarminRequest(GarminEndpoint.DAILY, today.minusDays(1), today)
        val good = normalizeGarminResponse(range, JSONObject("""{"data":[{"calendarDate":"${range.first}","movement":{"steps":{"value":3}}}]}"""), today)
        assertEquals(Availability.AVAILABLE, good.dailyCoverage.single { it.metricId == step && it.date == range.first }.status)
        assertEquals(Availability.EMPTY, good.dailyCoverage.single { it.metricId == step && it.date == today }.status)
        val invalid = normalizeGarminResponse(range, JSONObject("""{"data":{"calendarDate":"$today"}}"""), today)
        assertTrue(invalid.dailyCoverage.all { it.status == Availability.ERROR })
    }

    @Test fun cancellationsAndTransportFailuresDoNotProduceAdvanceablePages() = runTest {
        val id = ConnectionId("fixture")
        val connection = Connection(id, GARMIN_PROVIDER, null, "Garmin fixture", ConnectionState.CONNECTED)
        val vault = object : GarminCredentials {
            override suspend fun read() = "fixture-only-personal-key"
            override suspend fun save(key: String) = Unit
            override suspend fun remove() = Unit
        }
        var mode = 0
        val now = Instant.parse("2026-12-14T05:30:00Z")
        val adapter = GarminAdapter({ vault }, GarminTransport { _, _, tokenExchange ->
            if (tokenExchange) GarminResponse(200, "e30.e30.fixture") else when (mode) {
                0 -> throw IOException("offline fixture")
                1 -> throw CancellationException("cancellation fixture")
                2 -> GarminResponse(500)
                else -> GarminResponse(200, "{}")
            }
        }, { now }, {})
        val plan = GarminPlan.create(today.minusDays(3), today, GarminSyncMode.INCREMENTAL, emptyList())
        val position = 1
        val request = plan.requests[position]
        assertEquals(PageResult.Failed(SourceFailure.Transport), adapter.fetch(connection, request, today))
        assertEquals(3L, adapter.requestCount(id))
        mode = 1
        assertTrue(runCatching { adapter.fetch(connection, request, today) }.exceptionOrNull() is CancellationException)
        mode = 2
        val resumed = GarminPlan.restore(plan.encode())!!.requests[position]
        assertEquals(request, resumed)
        val failedResource = adapter.fetch(connection, resumed, today) as PageResult.Received
        assertTrue(failedResource.page.dailyCoverage.all { it.status == Availability.ERROR })
        mode = 3
        assertTrue(adapter.fetch(connection, plan.requests[position + 1], today) is PageResult.Received)
    }
}
