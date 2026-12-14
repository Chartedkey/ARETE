package io.github.chartedkey.arete.research.connectors.garmin

import io.github.chartedkey.arete.research.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class GarminTrainingTest {
    private val now = Instant.parse("2026-12-14T12:00:00Z")
    private val id = ConnectionId("training-fixture")
    private val connection = Connection(id, GARMIN_PROVIDER, null, "Test", ConnectionState.CONNECTED)
    private val key = "synthetic-activity-key"
    private val day = LocalDate.parse("2026-12-13")

    @Test fun listPaginationAndDetailUseOnlyAuditedPathsAndUnits() = runBlocking {
        val paths = mutableListOf<String>()
        val adapter = adapter(GarminTransport { path, _, tokenExchange ->
            if (tokenExchange) return@GarminTransport GarminResponse(200, "fake.payload.signature")
            paths += path
            when {
                path.contains("start=0") -> GarminResponse(200, """
                    [{"activityId":123,"activityType":{"typeKey":"running"},"startTimeGMT":"2026-12-13 22:30:01",
                      "startTimeLocal":"2026-12-14 01:30:01","distance":1234.5}]
                """.trimIndent())
                path.contains("start=100") -> GarminResponse(200, "[]")
                else -> GarminResponse(200, """
                    {"activityId":123,"activityTypeDTO":{"typeKey":"running"},"summaryDTO":{
                     "duration":61.25,"movingDuration":60,"elapsedDuration":90,"averageHR":142,
                     "anaerobicTrainingEffect":2.5,"activityTrainingLoad":53,"directWorkoutRpe":70}}
                """.trimIndent())
            }
        })
        val page = (adapter.trainingPage(connection, day, day.plusDays(1), 0) as GarminTrainingResult.Data).value
        assertEquals("123", page.single().id)
        val data = page.single().data
        assertEquals(Instant.parse("2026-12-13T22:30:01Z"), data.start?.instant)
        assertEquals(day.plusDays(1), data.start?.date)
        assertEquals(ZoneOffset.ofHours(3), data.start?.offset)
        assertEquals(1234.5, data.values.single().value, 0.0)
        assertEquals("m", data.values.single().unit)
        assertTrue((adapter.trainingPage(connection, day, day.plusDays(1), 100) as GarminTrainingResult.Data).value.isEmpty())
        val detail = (adapter.trainingDetail(connection, "123") as GarminTrainingResult.Data).value.data
        assertEquals(TrainingMethod.USER_REPORTED, detail.values.single { it.metric == "rpe" }.method)
        assertEquals(TrainingMethod.DEVICE_ESTIMATE, detail.values.single { it.metric == "training_load" }.method)
        assertTrue(detail.values.none { it.metric == "distance" })
        assertEquals(listOf(
            "/activitylist-service/activities/search/activities?start=0&limit=100&startDate=2026-12-13&endDate=2026-12-14",
            "/activitylist-service/activities/search/activities?start=100&limit=100&startDate=2026-12-13&endDate=2026-12-14",
            "/activity-service/activity/123",
        ), paths)
    }

    @Test fun cleanedJsonRetainsDocumentedSportFieldsAndReplaysWithoutIdentifiers() {
        val secret = "private_personal_secret"
        val response = GarminResponse(200, """
            [{"activityId":123,"activityName":"private training","ownerId":456,"ownerDisplayName":"private display name",
              "activityType":{"typeKey":"running","parentTypeId":90},
              "startTimeGMT":"2026-12-13 22:30:01","startLatitude":55.3,"avgPower":201,
              "averageRunningCadenceInStepsPerMinute":165.5,"arbitraryMetric":912,
              "summarizedExerciseSets":[{"category":"PRIVATE_TEXT","sets":2,"reps":5,"volume":100000,"token":"$secret"}],
              "password":"$secret"}]
        """.trimIndent(), sensitiveValues = listOf(secret))
        val row = response.parseActivityPage().single()
        val record = checkNotNull(row.sourceRecord)
        val cleaned = record.original.bytes.decodeToString()
        val payload = org.json.JSONObject(cleaned).getJSONObject("response")
        assertEquals(165.5, payload.getDouble("averageRunningCadenceInStepsPerMinute"), 0.0)
        assertEquals(2, payload.getJSONArray("summarizedExerciseSets").getJSONObject(0).getInt("sets"))
        assertEquals(201.0, record.data.values.single { it.metric == "power_avg" }.value, 0.0)
        for (excluded in listOf("private training", "private display name", "ownerId", "activityId", "parentTypeId", "Latitude",
            "arbitraryMetric", "PRIVATE_TEXT", "token", secret)) {
            assertFalse("Unexpected content in cleaned original: $excluded", cleaned.contains(excluded))
        }
        assertEquals(record.data, replayGarminTrainingOriginal(record.original, TrainingOrigin.PROVIDER_SUMMARY).data)

        val detail = GarminResponse(200, """
            {"activityId":123,"description":"personal comment","summaryDTO":{"trainingEffect":3.5,"minHR":87},
             "splitSummaries":[{"splitType":"INTERVAL_ACTIVE","distance":500,"startLongitude":12,"actorId":321}]}
        """.trimIndent()).parseActivityDetail("123")
        val detailClean = org.json.JSONObject(detail.original.bytes.decodeToString()).getJSONObject("response")
        assertEquals(87, detailClean.getJSONObject("summaryDTO").getInt("minHR"))
        val split = detailClean.getJSONArray("splitSummaries").getJSONObject(0)
        assertEquals(setOf("distance", "splitType"), split.keys().asSequence().toSet())
        assertEquals(3.5, detail.data.values.single { it.metric == "training_effect_aerobic" }.value, 0.0)
        assertEquals(detail.data, replayGarminTrainingOriginal(detail.original, TrainingOrigin.PROVIDER_DETAIL).data)
    }

    @Test fun fileRefreshesOnceOn401AndReportsRetryAfterIndependently() = runBlocking {
        var exchanges = 0
        var downloads = 0
        val bearer = mutableListOf<String>()
        val transport = object : GarminTransport {
            override suspend fun request(path: String, authorization: String, tokenExchange: Boolean): GarminResponse {
                assertTrue(tokenExchange)
                assertEquals(TOKEN_PATH, path)
                assertEquals("ApiKey $key", authorization)
                return GarminResponse(200, "fake.payload.signature${++exchanges}")
            }

            override suspend fun download(path: String, authorization: String, target: File, maxBytes: Long,
                                          etag: String?, diagnostic: (FitDownloadDiagnostic) -> Unit): GarminResponse {
                assertEquals("/download-service/files/activity/123", path)
                assertEquals("\"cached-condition\"", etag)
                bearer += authorization
                return when (++downloads) {
                    1 -> GarminResponse(401)
                    2 -> GarminResponse(304)
                    3 -> GarminResponse(429, retryAt = now.plusSeconds(180))
                    else -> GarminResponse(403)
                }
            }
        }
        val adapter = adapter(transport)
        val output = File("synthetic-unused-test-download")
        assertEquals(GarminTrainingResult.NotModified, adapter.trainingFile(connection, "123", output, 100, "\"cached-condition\""))
        assertEquals(listOf("Bearer fake.payload.signature1", "Bearer fake.payload.signature2"), bearer)
        assertEquals(GarminTrainingResult.Interrupted(SourceFailure.RateLimited(now.plusSeconds(180).epochSecond)),
            adapter.trainingFile(connection, "123", output, 100, "\"cached-condition\""))
        assertEquals(GarminTrainingResult.Unavailable(TrainingStatus.DENIED),
            adapter.trainingFile(connection, "123", output, 100, "\"cached-condition\""))
    }

    private fun adapter(transport: GarminTransport) = GarminAdapter(
        { object : GarminCredentials {
            override suspend fun read() = key
            override suspend fun save(key: String) = Unit
            override suspend fun remove() = Unit
        } }, transport, { now }, {},
    )
}
