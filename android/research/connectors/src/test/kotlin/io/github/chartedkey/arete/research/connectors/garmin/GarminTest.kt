package io.github.chartedkey.arete.research.connectors.garmin

import io.github.chartedkey.arete.research.core.*
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.util.Base64
import kotlinx.coroutines.test.runTest
import org.json.JSONTokener
import org.junit.Assert.*
import org.junit.Test

class GarminTest {
    private val now = Instant.parse("2026-10-25T02:00:00Z")
    private val date = LocalDate.of(2026, 10, 25)
    private val id = ConnectionId("fixture")
    private val connection = Connection(id, GARMIN_PROVIDER, null, "Garmin fixture", ConnectionState.CONNECTED)
    private val key = "test-fixture-personal-key"
    private val token = jwt(now.plusSeconds(3600))
    private fun jwt(expiry: Instant) = "e30.${Base64.getUrlEncoder().withoutPadding()
        .encodeToString("""{"exp":${expiry.epochSecond}}""".encodeToByteArray())}.fixture"

    private class Vault(var key: String? = null) : GarminCredentials {
        override suspend fun read() = key
        override suspend fun save(key: String) { this.key = key }
        override suspend fun remove() { key = null }
    }

    private fun cursor(endpoint: GarminEndpoint, from: LocalDate = date) = GarminCursor(from, date, date, endpoint)
    private fun normalize(endpoint: GarminEndpoint, json: String, secrets: List<String> = emptyList()) =
        normalizeGarmin(cursor(endpoint), JSONTokener(json).nextValue(), secrets)
    private fun ResearchPage.value(metric: GarminMetric) = measurements.singleOrNull { it.metricId == metric.definition.id }?.value

    @Test fun tokenParsingHandlesPlainAndWrappedTokensAndLimitsLifetime() {
        assertEquals(token, parseGarminAccess(token, now).token)
        assertEquals(token, parseGarminAccess("""{"access_token":"$token"}""", now).token)
        assertEquals(now.plusSeconds(86400), parseGarminAccess(jwt(now.plusSeconds(172800)), now).expiresAt)
        assertFalse(parseGarminAccess(token, now).toString().contains(token))
        val expired = runCatching { parseGarminAccess(jwt(now), now) }.exceptionOrNull() as GarminFailure
        assertEquals(SourceFailure.AuthorizationRequired, expired.problem)
        assertFalse(runCatching { parseGarminAccess("failure-$key", now) }.exceptionOrNull().toString().contains(key))
    }

    @Test fun tokenRefreshAndOne401RetryUseTheSameReadEndpoint() = runTest {
        val vault = Vault()
        var clock = now
        var exchanges = 0
        var reads = 0
        var reject = false
        val adapter = GarminAdapter({ vault }, GarminTransport { path, authorization, exchange ->
            if (exchange) {
                assertEquals(TOKEN_PATH, path)
                assertEquals("ApiKey $key", authorization)
                exchanges++
                GarminResponse(200, jwt(clock.plusSeconds(120)))
            } else {
                assertEquals("/hrv-service/hrv/2026-10-25", path)
                assertTrue(authorization.startsWith("Bearer "))
                reads++
                GarminResponse(if (reject) 401 else 200, "{}")
            }
        }, { clock }, {})
        adapter.authorize(id, key)
        assertEquals(key, vault.key)
        assertTrue(adapter.read(connection, cursor(GarminEndpoint.HRV_SERIES).encode()) is PageResult.Received)
        clock = clock.plusSeconds(100)
        adapter.read(connection, cursor(GarminEndpoint.HRV_SERIES).encode())
        assertEquals(2, exchanges)
        reject = true
        assertEquals(PageResult.Failed(SourceFailure.AuthorizationRequired), adapter.read(connection, cursor(GarminEndpoint.HRV_SERIES).encode()))
        assertEquals(3, exchanges)
        assertEquals(4, reads)
        adapter.forget(id)
        assertNull(vault.key)
    }

    @Test fun metric403DoesNotInvalidateKeyAndRateLimitPausesCursor() = runTest {
        var mode = 403
        var reads = 0
        val retry = now.plusSeconds(70)
        val adapter = GarminAdapter({ Vault(key) }, GarminTransport { _, _, exchange ->
            if (exchange) GarminResponse(200, token) else {
                reads++
                if (mode == 0) throw IOException("synthetic transport error")
                GarminResponse(mode, if (mode == 200) "{}" else null, retry)
            }
        }, { now }, {})
        val sleep = cursor(GarminEndpoint.SLEEP).encode()
        val forbidden = adapter.read(connection, sleep) as PageResult.Received
        assertTrue(forbidden.page.availability.values.all { it == Availability.DENIED })
        assertEquals(GarminEndpoint.HRV_SUMMARY, GarminCursor.decode(forbidden.page.nextCursor)?.endpoint)
        mode = 429
        assertEquals(PageResult.Failed(SourceFailure.RateLimited(retry.epochSecond)), adapter.read(connection, sleep))
        mode = 0
        val offline = adapter.read(connection, sleep) as PageResult.Received
        assertTrue(offline.page.availability.values.all { it == Availability.ERROR })
        assertEquals(4, reads)
        mode = 200
        assertTrue(adapter.read(connection, sleep) is PageResult.Received)

        val revoked = GarminAdapter({ Vault(key) }, GarminTransport { _, _, _ -> GarminResponse(403) }, { now }, {})
        assertEquals(PageResult.Failed(SourceFailure.AuthorizationRequired), revoked.read(connection, sleep))
    }

    @Test fun renewedTokenRecoversA401AndTemporaryServerErrorsRetryOnce() = runTest {
        val requests = mutableListOf<String>()
        var exchanges = 0
        var reads = 0
        val renewed = jwt(now.plusSeconds(7200))
        val adapter = GarminAdapter({ Vault(key) }, GarminTransport { path, authorization, exchange ->
            if (exchange) {
                exchanges++
                GarminResponse(200, if (exchanges == 1) token else renewed)
            } else {
                requests += path
                reads++
                when (reads) {
                    1 -> GarminResponse(503)
                    2 -> GarminResponse(401)
                    else -> {
                        assertEquals("Bearer $renewed", authorization)
                        GarminResponse(200, "{}")
                    }
                }
            }
        }, { now }, {})
        assertTrue(adapter.read(connection, cursor(GarminEndpoint.HEART).encode()) is PageResult.Received)
        assertEquals(2, exchanges)
        assertEquals(3, reads)
        assertEquals(setOf(GarminEndpoint.HEART.path(date)), requests.toSet())
    }

    @Test fun datedPaginationResumesAndRunsNewestFirst() {
        val first = GarminCursor.start(date.minusDays(29), date)
        assertEquals(210, first.totalRequests)
        assertEquals(0, first.completedRequests)
        val requests = generateSequence(first) { page -> GarminCursor.decode(page.encode())!!.next() }.toList()
        assertEquals(210, requests.size)
        assertEquals(210, requests.map { it.endpoint.path(it.date) }.distinct().size)
        assertEquals(date, requests[6].date)
        assertEquals(date.minusDays(1), requests[7].date)
        assertEquals(209, requests.last().completedRequests)
        assertNull(requests.last().next())
        assertNull(GarminCursor.decode("v1/2026-10-25/2026-10-27/2026-10-24/HEART"))
    }

    @Test fun dailySummaryReadsPublishedDataEnvelopeAndKeepsExplicitZero() {
        val page = normalize(GarminEndpoint.DAILY, """{"data":[{"calendarDate":"$date",
          "movement":{"steps":{"value":0}},"calories":{"burnedTotal":1630},
          "stress":{"avgLevel":22,"highStressDurationInMillis":60000},"respiration":{"avgValue":14},
          "bodyBattery":{"minValue":6,"maxValue":90,"latestValue":32}}]}""")
        assertEquals(0.0, page.value(GarminMetric.STEPS))
        assertEquals(1630.0, page.value(GarminMetric.TOTAL_CALORIES))
        assertNull(page.value(GarminMetric.ACTIVE_CALORIES))
        assertEquals(22.0, page.value(GarminMetric.STRESS))
        assertEquals(60.0, page.value(GarminMetric.HIGH_STRESS))
        assertEquals(14.0, page.value(GarminMetric.RESPIRATION))
        assertEquals(32.0, page.value(GarminMetric.BATTERY_LATEST))
        assertTrue(page.measurements.all { it.provenance.device == null && it.interval.localDate == date })
        assertTrue(page.retainOriginals && page.assignLocalRevisions)
    }

    @Test fun sleepDurationsAndHrvNeverInventSamplesOrNightlyAverage() {
        val sleep = normalize(GarminEndpoint.SLEEP, """{"dailySleepDTO":{"calendarDate":"$date",
            "sleepStartTimestampGMT":"2026-10-24T21:00:00Z","sleepEndTimestampGMT":"2026-10-25T05:30:00Z",
            "sleepStartTimestampLocal":"2026-10-24T23:00:00","sleepEndTimestampLocal":"2026-10-25T06:30:00",
            "sleepTimeSeconds":26000,"deepSleepSeconds":3400,"remSleepSeconds":4700,"awakeSleepSeconds":0}}""")
        assertEquals(3400.0, sleep.value(GarminMetric.DEEP_SLEEP))
        assertNull(sleep.value(GarminMetric.LIGHT_SLEEP))
        assertTrue(sleep.measurements.all { it.samples.isEmpty() })
        assertEquals(7200, sleep.measurements.first().interval.startOffset?.totalSeconds)
        assertEquals(3600, sleep.measurements.first().interval.endOffset?.totalSeconds)
        val hrv = normalize(GarminEndpoint.HRV_SUMMARY, """{"hrvSummaries":[{"calendarDate":"$date","weeklyAvg":44,
            "lastNightAvg":null,"baseline":{"balancedLow":25,"balancedUpper":45}}]}""")
        assertNull(hrv.value(GarminMetric.NIGHT_HRV))
        assertEquals(25.0, hrv.value(GarminMetric.BASELINE_LOW))
        assertEquals(45.0, hrv.value(GarminMetric.BASELINE_HIGH))
        val chart = normalize(GarminEndpoint.HRV_SERIES, """{"hrvReadings":[
            {"readingTimeGMT":"2026-10-25T01:10:00","hrvValue":34},
            {"readingTimeGMT":"2026-10-25T01:20:00","hrvValue":null}]}""")
        assertEquals(listOf(34.0, null), chart.measurements.single().samples.map { it.value })
        assertEquals(Availability.PARTIAL, chart.availability[GarminMetric.HRV_SERIES.definition.id])
    }

    @Test fun descriptorsSelectRealSamplesAndOriginalsDiscardCredentials() {
        val heart = normalize(GarminEndpoint.HEART, """{"restingHeartRate":48,"heartRateValueDescriptors":[
            {"index":1,"key":"timestamp"},{"index":0,"key":"heartRate"}],"heartRateValues":[
            [62,1792885200000],[null,1792885320000]],"userProfilePK":123456789,"token":"$token","raw":"$key"}""",
            listOf(key, token))
        assertEquals(48.0, heart.value(GarminMetric.RESTING_HR))
        assertEquals(listOf(62.0, null), heart.measurements.single { it.samples.isNotEmpty() }.samples.map { it.value })
        val original = heart.originals.single().bytes.decodeToString()
        listOf("userProfilePK", "123456789", token, key).forEach { assertFalse(original.contains(it)) }

        val battery = normalize(GarminEndpoint.BATTERY, """[{"date":"$date","bodyBatteryValuesArray":[[1792885200000,"MEASURED",50],
            [1792885320000,null,null]]}]""")
        assertEquals(listOf(50.0, null), battery.measurements.single().samples.map { it.value })
        val missing = normalize(GarminEndpoint.OXYGEN, """{"calendarDate":"$date","monitoringEnvironmentValues":[[1792885200000,420]]}""")
        assertTrue(missing.measurements.isEmpty())
        assertTrue(missing.originals.isNotEmpty())
        val real = normalize(GarminEndpoint.OXYGEN, """{"calendarDate":"$date","averageSpO2":97,"lowestSpO2":0,
            "spO2SingleValuesDescriptorList":[{"spo2ValueDescriptorIndex":0,"spo2ValueDescriptorKey":"timestamp"},
            {"spo2ValueDescriptorIndex":1,"spo2ValueDescriptorKey":"spo2Level"}],
            "spO2SingleValues":[[1792885200000,96],[1792885320000,0]]}""")
        assertEquals(97.0, real.value(GarminMetric.SPO2_AVERAGE))
        assertNull(real.value(GarminMetric.SPO2_MIN))
        assertEquals(listOf(96.0, null), real.measurements.single { it.samples.isNotEmpty() }.samples.map { it.value })
    }
}
