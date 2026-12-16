package io.github.chartedkey.arete.research.connectors.googlehealth

import io.github.chartedkey.arete.research.core.Method
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GoogleHealthTest {
    private val date = LocalDate.parse("2025-03-05")
    private val adapter = GoogleHealthAdapter()

    @Test fun listAndRollupUseDifferentDocumentedFiltersAndOpaqueCursor() {
        val token = "opaque+/= & next"
        assertEquals(token, window(HealthResource.HEART).request(token).query["pageToken"])
        assertTrue(window(HealthResource.HEART).request(token).query.getValue("filter").startsWith("heart_rate.sample_time.civil_time"))
        assertTrue(window(HealthResource.SLEEP).request(null).query.getValue("filter").startsWith("sleep.interval.civil_end_time"))
        assertTrue(window(HealthResource.EXERCISE).request(null).query.getValue("filter").startsWith("exercise.interval.civil_start_time"))
        assertTrue(window(HealthResource.RESTING).request(null).query.getValue("filter").startsWith("daily_resting_heart_rate.date"))
        val rollup = window(HealthResource.TOTAL_ENERGY).request(token)
        assertEquals("dataTypes/total-calories/dataPoints:dailyRollUp", rollup.path)
        assertEquals(token, rollup.body?.getString("pageToken"))
        assertEquals("users/me/dataSourceFamilies/google-wearables", rollup.body?.getString("dataSourceFamily"))
    }

    @Test fun sourceAttributionFrequencyAndPrivacySurviveNormAndLocalReplay() {
        val data = JSONObject("""
        {"nextPageToken":"insecure-cursor","dataPoints":[
          {"name":"users/abc/dataTypes/heart-rate/dataPoints/secret-id","accessToken":"discard",
           "dataSource":{"platform":"FITBIT","application":{"packageName":"com.fitbit.FitbitMobile"},
             "device":{"displayName":"Fitbit Air","manufacturer":"Fitbit","serialNumber":"private"}},
           "heartRate":{"sampleTime":{"physicalTime":"2025-03-05T00:00:01.013Z","utcOffset":"10800s"},"beatsPerMinute":"132"}},
          {"name":"users/abc/dataTypes/heart-rate/dataPoints/apple-id",
           "dataSource":{"platform":"HEALTH_KIT","application":{"packageName":"com.apple.health"},"device":{"manufacturer":"Apple"}},
           "heartRate":{"sampleTime":{"physicalTime":"2025-03-05T00:00:04Z","utcOffset":"-3600s",
             "civilTime":{"date":{"year":2025,"month":3,"day":5}}},"beatsPerMinute":"121"}}
        ]}""")
        val normalized = adapter.normalize(window(HealthResource.HEART), data, "local-source")
        assertEquals("insecure-cursor", normalized.nextToken)
        assertEquals(listOf(132.0, 121.0), normalized.page.measurements.map { it.samples.single().value })
        assertEquals(Instant.parse("2025-03-05T00:00:01.013Z"), normalized.page.measurements[0].samples.single().time)
        assertEquals("Fitbit Air", normalized.page.measurements[0].provenance.attribution?.model)
        assertEquals("HEALTH_KIT", normalized.page.measurements[1].provenance.attribution?.platform)
        assertNull(normalized.page.measurements[1].provenance.attribution?.model)
        assertEquals(ZoneOffset.ofHours(-1), normalized.page.measurements[1].interval.startOffset)
        val saved = normalized.page.originals.single()
        for (marker in listOf("private", "secret-id", "apple-id", "insecure-cursor", "accessToken")) {
            assertFalse(saved.bytes.decodeToString().contains(marker))
        }
        assertEquals(normalized.page.measurements, adapter.replay(saved).page.measurements)
    }

    @Test fun sleepIncludesSeparateAwakeningsAndWakeDateAcrossOffsets() {
        val input = JSONObject("""
        {"dataPoints":[{"name":"users/demo/dataTypes/sleep/dataPoints/fixture",
          "sleep":{"type":"STAGES","interval":{"startTime":"2025-03-04T20:01:00Z","endTime":"2025-03-05T04:01:00Z",
            "startUtcOffset":"10800s","endUtcOffset":"14400s"},
          "summary":{"minutesAwake":"10","minutesAsleep":"470"},
          "metadata":{"mainSleep":true,"processed":true},
          "stages":[{"type":"LIGHT","startTime":"2025-03-05T02:05:00Z","endTime":"2025-03-05T02:35:00Z"}],
          "shortAwakenings":[{"type":"AWAKE","startTime":"2025-03-05T02:10:00Z","endTime":"2025-03-05T02:11:00Z"}]}}]}
        """)
        val result = adapter.normalize(window(HealthResource.SLEEP), input, "fixture")
        val records = result.page.measurements.associateBy { it.metricId.value.substringAfterLast('.') }
        assertEquals(600.0, records.getValue("minutesAwake").value)
        assertEquals(1800.0, records.getValue("LIGHT").value)
        assertEquals(60.0, records.getValue("SHORT_AWAKENING").value)
        assertTrue(records.values.all { it.interval.localDate == date })
        assertEquals(ZoneOffset.ofHours(4), records.getValue("minutesAwake").interval.endOffset)
    }

    @Test fun rollupKeepsZeroAndSourceFamilyWhileIntervalOverlapStaysSeparate() {
        val json = JSONObject("""
          {"rollupDataPoints":[{"civilStartTime":{"date":{"year":2025,"month":3,"day":5}},"totalCalories":{"kcalSum":0}}]}
        """)
        val rollup = adapter.normalize(window(HealthResource.TOTAL_ENERGY), json, "fixture").page.measurements.single()
        assertEquals(0.0, rollup.value)
        assertEquals("google-wearables", rollup.provenance.attribution?.family)
        assertNull(rollup.provenance.attribution?.model)
        val json2 = JSONObject("""
          {"dataPoints":[{"name":"users/test/dataPoints/a","distance":{"interval":{"startTime":"2025-03-05T09:00:00Z","endTime":"2025-03-05T09:01:00Z"},"millimeters":"250"}},
          {"name":"users/test/dataPoints/b","distance":{"interval":{"startTime":"2025-03-05T09:00:30Z","endTime":"2025-03-05T09:01:30Z"},"millimeters":"500"}}]}
        """)
        val records = adapter.normalize(window(HealthResource.DISTANCE), json2, "fixture").page.measurements
        assertEquals(listOf(0.25, 0.5), records.map { it.samples.single().value })
    }

    @Test fun hrvMethodAndExerciseUseOnlyDocumentedMetrics() {
        val hrv = JSONObject("""
        {"dataPoints":[{"heartRateVariability":{"sampleTime":{"physicalTime":"2025-03-05T03:00:00Z"},
          "rootMeanSquareOfSuccessiveDifferencesMilliseconds":27,"metadata":{"highFrequencyPower":4.5},"rr":[1,2]}}]}""")
        val measurements = adapter.normalize(window(HealthResource.HRV), hrv, "fixture").page.measurements
        assertEquals(Method.RMSSD, measurements.first().provenance.method)
        assertEquals("source-unit", measurements.last().unit.value)
        val exercise = JSONObject("""
        {"dataPoints":[{"name":"users/test/dataPoints/ex1","exercise":{"exerciseType":"TREADMILL",
          "interval":{"startTime":"2025-03-05T18:00:00Z","endTime":"2025-03-05T18:30:00Z"},
          "activeDuration":"1790s","metricsSummary":{"averageHeartRateBeatsPerMinute":"140","distanceMillimeters":2400000,
          "steps":"4000","cardioLoad":99,"activeZoneMinutes":"25"},
          "exerciseEvents":[{"exerciseEventType":"PAUSE","eventTime":"2025-03-05T18:04:00Z"}]}}]}""")
        val page = adapter.normalize(window(HealthResource.EXERCISE), exercise, "fixture")
        val entry = page.exercises.single()
        assertEquals("running", entry.data.type)
        assertEquals(2400.0, entry.data.values.first { it.metric == "distance" }.value, 0.0)
        assertFalse(entry.data.values.any { it.metric.contains("cardio") })
        assertEquals("PAUSE", entry.data.segments.single().code)
        assertEquals(entry.id, adapter.replay(page.page.originals.single()).exercises.single().id)
    }

    @Test fun accessChecksUseActualScopesAndRefreshOnceAfter401() = runBlocking {
        val old = HealthGrant("synthetic-old", setOf(HealthScope.METRICS))
        val fresh = HealthGrant("synthetic-new", setOf(HealthScope.METRICS))
        val calls = mutableListOf<String>()
        val credentials = object : HealthCredentials {
            override fun current() = old
            override suspend fun refresh(rejected: HealthGrant): HealthGrant? = fresh.takeIf { rejected === old }
        }
        val api = GoogleHealthApi(credentials, HealthTransport { _, bearer ->
            calls += bearer
            if (bearer == old.bearer) HealthResponse(401) else HealthResponse(200, JSONObject())
        }, {})
        api.page(window(HealthResource.HEART), null)
        assertEquals(listOf(old.bearer, fresh.bearer), calls)
        val denied = runCatching { api.page(window(HealthResource.SLEEP), null) }.exceptionOrNull() as HealthFailure
        assertEquals(403, denied.status)
        assertEquals(2, calls.size)
        assertFalse(old.toString().contains(old.bearer))
    }

    @Test fun quotaRetryAfterAndNoFollowForRedirectStatus() = runBlocking {
        val grant = HealthGrant("synthetic-only", setOf(HealthScope.METRICS))
        val credentials = object : HealthCredentials {
            override fun current() = grant
            override suspend fun refresh(rejected: HealthGrant) = null
        }
        val until = Instant.parse("2031-02-01T22:00:00Z")
        var count = 0
        val api = GoogleHealthApi(credentials, HealthTransport { _, _ ->
            count++
            if (count == 1) HealthResponse(429, retryAt = until) else HealthResponse(302)
        }, {})
        val limit = runCatching { api.page(window(HealthResource.HRV), null) }.exceptionOrNull() as HealthFailure
        assertEquals(429, limit.status)
        assertEquals(until, limit.retryAt)
        val redirect = runCatching { api.page(window(HealthResource.HRV), null) }.exceptionOrNull() as HealthFailure
        assertEquals(302, redirect.status)
        assertEquals(2, count)
        assertEquals(until.plusSeconds(60), healthRetryAfter("60", until))
    }

    @Test fun activeMinutesUsesRegisteredMetricsAndSkipsBrokenRecordsWithoutLosingTheirPage() {
        val raw = JSONObject("""
          {"nextPageToken":"continue","dataPoints":[
            {"activeMinutes":{"interval":{"startTime":"2025-03-05T09:00:00Z","endTime":"2025-03-05T09:01:00Z"},
              "activeMinutesByActivityLevel":[{"activityLevel":"LIGHT","activeMinutes":"3"},
                {"activityLevel":"MODERATE","activeMinutes":"4"},{"activityLevel":"VIGOROUS","activeMinutes":"5"},
                {"activityLevel":"FUTURE_LEVEL","activeMinutes":"6"}]}},
            {"activeMinutes":{"interval":{"startTime":"2025-03-05T09:10:00Z","endTime":"2025-03-05T09:09:00Z"}}},
            false
          ]}
        """)
        val page = adapter.normalize(window(HealthResource.ACTIVE_MINUTES), raw, "fixture")
        assertEquals(3, page.count)
        assertEquals(2, page.malformed)
        assertEquals(1, page.partialRecords)
        assertEquals("continue", page.nextToken)
        assertEquals(listOf(3.0, 4.0, 5.0), page.page.measurements.map { it.samples.single().value })
        assertEquals(listOf("LIGHTLY_ACTIVE", "MODERATELY_ACTIVE", "VERY_ACTIVE"),
            page.page.measurements.map { it.metricId.value.substringAfterLast('.') })
        assertTrue(page.page.measurements.all { measurement -> adapter.descriptor.metrics.any { it.id == measurement.metricId } })
        assertTrue(page.page.originals.single().bytes.decodeToString().contains("\"LIGHT\""))
    }

    @Test fun badFieldsAndAnOverflowingPaceDoNotAbortValidTrainingOrExposeAsComplete() {
        val raw = JSONObject("""
          {"dataPoints":[
            {"exercise":{"exerciseType":"TREADMILL","interval":{"startTime":"2025-03-05T09:00:00Z","endTime":"2025-03-05T09:01:00Z"},
              "metricsSummary":{"averagePaceSecondsPerMeter":1e308,"steps":"125","distanceMillimeters":"unexpected"},
              "exerciseEvents":[{"exerciseEventType":"PAUSE","eventTime":"bad"}]}},
            {"exercise":{"exerciseType":"RUNNING","interval":{"startTime":"2025-03-05T10:00:00Z","endTime":"2025-03-05T10:01:00Z"},
              "metricsSummary":{"averagePaceSecondsPerMeter":0.32}}}
          ]}
        """)
        val page = adapter.normalize(window(HealthResource.EXERCISE), raw, "fixture")
        assertEquals(2, page.count)
        assertEquals(0, page.malformed)
        assertEquals(1, page.partialRecords)
        assertEquals(2, page.exercises.size)
        assertFalse(page.exercises.first().data.values.any { it.metric == "pace_avg" })
        assertEquals(125.0, page.exercises.first().data.values.single { it.metric == "steps" }.value, 0.0)
        assertEquals(320.0, page.exercises.last().data.values.single { it.metric == "pace_avg" }.value, 0.0)
    }

    @Test fun validDateDoesNotMakeAnUnrepresentableSampleTimestampWritable() {
        val raw = JSONObject("""
          {"dataPoints":[
            {"heartRate":{"sampleTime":{"physicalTime":"+999999999-01-01T00:00:00Z",
              "civilTime":{"date":{"year":2025,"month":3,"day":5}}},"beatsPerMinute":"100"}},
            {"heartRate":{"sampleTime":{"physicalTime":"2025-03-05T09:00:00Z"},"beatsPerMinute":"91"}}
          ]}
        """)
        val page = adapter.normalize(window(HealthResource.HEART), raw, "fixture")
        assertEquals(2, page.count)
        assertEquals(1, page.malformed)
        assertEquals(91.0, checkNotNull(page.page.measurements.single().samples.single().value), 0.0)
    }

    @Test fun malformedCursorDoesNotDiscardValidRecordsOnItsPage() {
        val raw = JSONObject("""
          {"nextPageToken":{"unknown":"value"},"dataPoints":[
            {"heartRate":{"sampleTime":{"physicalTime":"2025-03-05T09:00:00Z"},"beatsPerMinute":"91"}}
          ]}
        """)
        val page = adapter.normalize(window(HealthResource.HEART), raw, "fixture")
        assertTrue(page.invalidCursor)
        assertNull(page.nextToken)
        assertEquals(1, page.page.measurements.size)
        assertFalse(page.page.originals.single().bytes.decodeToString().contains("nextPageToken"))
    }

    @Test fun pageMetadataSeparatesHttpStatusFromTheParsingError() = runBlocking {
        val grant = HealthGrant("synthetic-token", setOf(HealthScope.METRICS))
        val credentials = object : HealthCredentials {
            override fun current() = grant
            override suspend fun refresh(rejected: HealthGrant) = null
        }
        val http = HealthHttpInfo(200, 156)
        val api = GoogleHealthApi(credentials, HealthTransport { _, _ ->
            throw HealthFailure(422, reason = HealthReason.INVALID_JSON, http = http)
        }, {})
        val failure = runCatching { api.page(window(HealthResource.HEART), null) }.exceptionOrNull() as HealthFailure
        assertEquals(422, failure.status)
        assertEquals(200, failure.http.status)
        assertEquals(156, failure.http.responseBytes)
        assertEquals(HealthReason.INVALID_JSON, failure.reason)
        assertFalse(failure.toString().contains(grant.bearer))
    }

    @Test fun networkFailuresAreBoundedRedactedAndKeepTheRequestCursor() = runBlocking {
        val grant = HealthGrant("synthetic-only", setOf(HealthScope.METRICS))
        val credentials = object : HealthCredentials {
            override fun current() = grant
            override suspend fun refresh(rejected: HealthGrant) = null
        }
        val secret = "synthetic-secret"
        for ((exception, expected) in listOf(
            java.net.UnknownHostException(secret) to HealthNetworkIssue.DNS,
            java.net.ConnectException(secret) to HealthNetworkIssue.CONNECT,
            java.net.SocketTimeoutException(secret) to HealthNetworkIssue.TIMEOUT,
            java.net.SocketException(secret) to HealthNetworkIssue.INTERRUPTED,
            javax.net.ssl.SSLHandshakeException(secret) to HealthNetworkIssue.TLS,
            java.io.IOException(secret) to HealthNetworkIssue.IO,
        )) {
            var calls = 0
            val api = GoogleHealthApi(credentials, HealthTransport { request, _ ->
                calls++
                assertEquals(secret, request.query["pageToken"])
                throw exception
            }, {})
            val failure = runCatching { api.page(window(HealthResource.HEART), secret) }.exceptionOrNull() as HealthFailure
            assertEquals(if (expected == HealthNetworkIssue.TLS) 1 else 3, calls)
            assertEquals(expected, failure.http.network)
            assertNull(failure.http.status)
            assertNull(failure.cause)
            assertFalse(failure.toString().contains(secret))
        }
    }

    private fun window(resource: HealthResource) = HealthWindow(resource, date, date.plusDays(1))
}
