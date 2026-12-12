package io.github.chartedkey.arete.datalab

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.zip.ZipFile

class CollectorTest {
    @get:Rule val folder = TemporaryFolder()

    private val winter = NightWindow.parse("2026-01-21", "UTC", "2026-01-20T18:00",
        "2026-01-21T18:00", Instant.parse("2026-01-21T11:00:00Z"))

    @Test fun dstMidnightAndCapKeepLocalDateAndOffsets() {
        val window = NightWindow.parse("2026-03-29", "Europe/Berlin", "2026-03-28T18:00",
            "2026-03-29T18:00", Instant.parse("2026-03-29T23:00:00Z"))
        assertEquals(23, Duration.between(window.start, window.end).toHours())
        assertEquals("+01:00", window.json().getString("startOffset"))
        assertEquals("+02:00", window.json().getString("endOffset"))
        assertEquals(listOf(LocalDate.parse("2026-01-20"), LocalDate.parse("2026-01-21")), winter.days)
        assertTrue(winter.json().getBoolean("cappedAtNow"))
        assertFalse(winter.contains(winter.end))
        assertThrows(IllegalArgumentException::class.java) {
            NightWindow.parse("2026-03-29", "Europe/Berlin", "2026-03-29T02:10", "2026-03-29T18:00", window.end)
        }
    }

    @Test fun fitbitSleepOverlapPreservesIntervalsStagesAndNonTargetSources() = runTest {
        val metric = googleCollectorMetrics.first { it.id == "sleep" }
        val value = obj("interval" to obj("startTime" to "2026-01-20T17:10:00Z", "endTime" to "2026-01-21T07:00:00Z"),
            "stages" to JSONArray(listOf(obj("type" to "LIGHT"))),
            "shortAwakenings" to JSONArray(listOf(obj("type" to "AWAKE"))))
        fun point(platform: String, model: String?) = obj("name" to "users/synthetic/dataPoints/secret-id",
            "sleep" to value, "dataSource" to obj("platform" to platform, "device" to obj("displayName" to model)))
        val source = FitbitCollector(get = { path, params ->
            assertTrue(path.endsWith("/sleep/dataPoints"))
            assertTrue(params.getValue("filter").startsWith("sleep.interval.end_time >="))
            HttpPage(200, obj("nextPageToken" to "transient", "dataPoints" to JSONArray(listOf(
                point("FITBIT", "Fitbit Air"), point("HEALTH_KIT", "Other"), point("FITBIT", null)))))
        })
        val page = source.page(metric, winter, null)
        assertEquals(1, page.rows.size)
        assertEquals(2, page.excludedByProvenance)
        val row = page.rows.single()
        assertEquals("2026-01-20T17:10:00Z", row.getString("startUtc"))
        assertEquals("2026-01-20T18:00:00Z", row.getString("analysisClipStartUtc"))
        assertEquals(1, row.getJSONObject("vendorFields").getJSONArray("shortAwakenings").length())
        assertEquals("transient", page.next)
        assertFalse(page.raw.toString().contains("transient"))
        assertFalse(page.raw.toString().contains("secret-id"))
        assertTrue(page.raw.toString().contains("HEALTH_KIT"))
    }

    @Test fun googleDailyRhrUsesVendorDateAndPreservesNullAndZero() = runTest {
        val metric = googleCollectorMetrics.single { it.id == "daily-resting-heart-rate" }
        val origin = obj("platform" to "FITBIT", "device" to obj("displayName" to "Fitbit Air"))
        fun point(day: Int, bpm: Int?) = obj("dataSource" to origin, "dailyRestingHeartRate" to
            obj("date" to obj("year" to 2026, "month" to 1, "day" to day), "beatsPerMinute" to bpm))
        val source = FitbitCollector(get = { _, query ->
            assertEquals("daily_resting_heart_rate.date >= \"2026-01-20\" AND daily_resting_heart_rate.date < \"2026-01-22\"",
                query["filter"])
            HttpPage(200, obj("dataPoints" to JSONArray(listOf(point(20, 0), point(21, null), point(22, 8)))))
        })
        val rows = source.page(metric, winter, null).rows
        assertEquals(listOf("2026-01-20", "2026-01-21"), rows.map { it.string("vendorDate") })
        assertEquals(0, rows.first().getJSONObject("vendorFields").getInt("beatsPerMinute"))
        assertTrue(rows.last().getJSONObject("vendorFields").isNull("beatsPerMinute"))
        assertTrue(rows.all { it.string("scope") == "vendor_daily" && it.isNull("startUtc") })
    }

    @Test fun garminReadsBothDatesAndKeepsPartialSeries() = runTest {
        val requests = mutableListOf<String>()
        val source = GarminCollector(get = { path, query ->
            assertTrue(path.endsWith("/dailyHeartRate"))
            val day = query.getValue("date")
            requests += day
            if (day == "2026-01-20") HttpPage(404)
            else HttpPage(200, obj("heartRateValues" to JSONArray(listOf(JSONArray(listOf(
                Instant.parse("2026-01-21T00:00:00Z").toEpochMilli(), 0))))))
        }, ownerConfirmed = true)
        val rows = mutableListOf<JSONObject>()
        val result = captureMetric(source, garminCollectorMetrics.first { it.id == "heart_rate" }, winter) { _, _, page -> rows += page }
        assertEquals(winter.days.map(LocalDate::toString), requests)
        assertEquals(Availability.PARTIAL, result.status)
        assertEquals(0, rows.single().getInt("value"))
        assertFalse(rows.single().getBoolean("targetDeviceConfirmed"))
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun backoffAndExpiredAuthAreDistinctAndBounded() = runTest {
        var requests = 0
        val result = readRemote({ _, _ ->
            when (++requests) {
                1 -> HttpPage(429, retrySeconds = 1)
                2 -> HttpPage(503)
                else -> HttpPage(200, JSONObject())
            }
        }, "/read", emptyMap())
        assertTrue(result is JSONObject)
        assertTrue(testScheduler.currentTime >= 1700)
        assertEquals(3, requests)
        val expired = runCatching { readRemote({ _, _ -> HttpPage(401) }, "/read", emptyMap()) }.exceptionOrNull()
        assertEquals(Availability.EXPIRED, (expired as CollectorFailure).status)
    }

    @Test fun paginationLimitAndFailureRetainPagesWithoutTokens() = runTest {
        val metric = googleCollectorMetrics.first { it.id == "heart-rate" }
        var requests = 0
        val source = FitbitCollector(get = { _, query ->
            requests++
            if (requests == 2) assertEquals("do-not-persist", query["pageToken"])
            HttpPage(200, obj("nextPageToken" to "do-not-persist", "access_token" to "fake-secret"))
        })
        val kept = mutableListOf<String>()
        val result = captureMetric(source, metric, winter) { _, raw, _ -> kept += raw.toString() }
        assertEquals(2, kept.size)
        assertEquals(Availability.PARTIAL, result.status)
        assertTrue(kept.none { "do-not-persist" in it || "fake-secret" in it })
    }

    @Test fun fitbitImportRetainsLastPageAndReportsMissingPages() = runTest {
        val file = folder.newFile().apply { writeText("""{"dataPoints":[],"areteImportOmittedCursor":true}""") }
        val source = FitbitCollector(null) { listOf(file) }
        val result = captureMetric(source, googleCollectorMetrics.first(), winter) { _, _, _ -> }
        assertEquals(1, result.pages)
        assertEquals(Availability.PARTIAL, result.status)
        assertEquals("remaining_json_pages_not_imported", result.reason)
    }

    @Test fun samsungRequiresExactRecognizedOriginAndExplicitModelMapping() = runTest {
        val key = Metric("sleep", "Сон", "stages", "vendor")
        val watch = Origin(SourceCategory.SAMSUNG, DeviceCategory.WATCH, "com.sec.android.app.shealth", "SM-L000")
        fun point(id: String, origin: Origin) = Observation(id, winter.start.minusSeconds(500),
            winter.start.plusSeconds(1800), null, null, origin, collectorFields = obj("score" to 0))
        val reader = object : ReadAdapter {
            override val channel = "synthetic"
            override val metrics = listOf(key)
            override suspend fun access() = Access(History.PROVIDER, mapOf("sleep" to null))
            override suspend fun read(metric: Metric, range: ClosedOpenRange, page: String?) = Page(
                listOf(point("watch", watch), point("phone", watch.copy(device = DeviceCategory.PHONE))), null)
        }
        val before = LocalCollector(CollectorDevice.SAMSUNG, reader)
        assertEquals(setOf("candidate:SM-L000"), before.page(before.metrics.first(), winter, null).mappings)
        assertTrue(before.page(before.metrics.first(), winter, null).rows.isEmpty())
        val after = LocalCollector(CollectorDevice.SAMSUNG, reader, "SM-L000")
        val page = after.page(after.metrics.first(), winter, null)
        assertEquals(1, page.rows.size)
        assertEquals(1, page.excludedByProvenance)
        assertEquals("owner_confirmed_model", page.rows.single().string("deviceMapping"))
    }

    @Test fun cancellationPreservesCompletedPagesAndCanBeReadAfterRestart() = runTest {
        val store = store()
        val run = store.create(winter)
        val waiting = CompletableDeferred<Unit>()
        val source = synthetic("sdk", "sleep") { cursor ->
            if (cursor == null) CollectorPage(JSONObject(), listOf(obj("recordId" to "fixture")), "next")
            else { waiting.complete(Unit); CompletableDeferred<CollectorPage>().await() }
        }
        val task = async { store.collect(run, source, retry = false) {} }
        waiting.await()
        task.cancelAndJoin()
        val reopened = store.reviews(store.history().single(), CollectorDevice.SAMSUNG).single()
        assertEquals(Availability.CANCELLED, reopened.status)
        assertEquals(1, reopened.report.getInt("pages"))
        assertEquals(1, reopened.report.getInt("records"))
    }

    @Test fun threeArchivesSeparateSourcesImagesAndManualValuesAndValidateManifest() = runTest {
        val store = store()
        val run = store.create(winter)
        val sdk = "samsung_health_data_sdk_1_1_0"
        val row = obj("recordId" to "duplicate", "version" to "1", "source" to obj("device" to "fixture"),
            "vendorFields" to obj("value" to 0))
        listOf(synthetic(sdk, "oxygen_saturation") { CollectorPage(JSONObject(), listOf(row)) },
            synthetic(sdk, "sleep_oxygen") { CollectorPage(JSONObject(), listOf(row)) },
            synthetic("android_health_connect", "oxygen_saturation") { CollectorPage(JSONObject(), listOf(row)) }).forEach {
            store.collect(run, it, false) {}
        }
        val image = store.addScreenshot(run, CollectorDevice.SAMSUNG,
            byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0))
        val manual = ManualValue(label = "ВСР", value = "0", method = "RMSSD", unit = "ms", screenshots = setOf(image))
        store.saveManual(run, CollectorDevice.SAMSUNG, manual)
        store.saveManual(run, CollectorDevice.SAMSUNG, manual.copy(notes = "synthetic edit"))
        store.saveContext(run, obj("wake" to "synthetic"), true)
        val contexts = CollectorDevice.entries.map { device ->
            val archive = store.archive(run, device)
            assertEquals("${device.filename}_2026-01-21.zip", archive.name)
            ZipFile(archive).use { zip ->
                fun bytes(name: String) = zip.getInputStream(zip.getEntry(name)).use { it.readBytes() }
                val inventory = bytes("checksums.sha256").decodeToString().trim().lines()
                assertEquals(zip.size() - 1, inventory.size)
                inventory.forEach { line ->
                    val (hash, name) = line.split("  ", limit = 2)
                    assertEquals(hash, digest(bytes(name)))
                }
                val manifest = JSONObject(bytes("manifest.json").decodeToString())
                assertEquals(1, manifest.getInt("schemaVersion"))
                if (device == CollectorDevice.SAMSUNG) {
                    assertEquals(1, bytes("normalized/$sdk/oxygen_saturation.jsonl").decodeToString().trim().lines().size)
                    assertNotNull(zip.getEntry("normalized/android_health_connect/oxygen_saturation.jsonl"))
                    assertNotNull(zip.getEntry("raw/$sdk/sleep_oxygen/0001.json"))
                    assertNotNull(zip.getEntry("manual/screenshots/$image"))
                    val value = JSONArray(bytes("manual/values.json").decodeToString()).getJSONObject(0)
                    assertEquals("manual_vendor_ui", value.getString("provenance"))
                    assertEquals(0, value.getInt("value"))
                    assertFalse(bytes("diagnostics.json").decodeToString().contains("vendorFields"))
                } else {
                    assertNull(zip.getEntry("manual/values.json"))
                    assertNull(zip.getEntry("manual/screenshots/$image"))
                }
                bytes("manual/common_context.json").decodeToString()
            }
        }
        assertEquals(1, contexts.distinct().size)
        store.removeScreenshot(run, CollectorDevice.SAMSUNG, image)
        assertTrue(store.manual(run, CollectorDevice.SAMSUNG).single().screenshots.isEmpty())
    }

    private fun store() = CollectorStore(folder.newFolder(), "0.2.0-dev", 3, "synthetic")

    private fun synthetic(channelName: String, metricId: String, fetch: suspend (String?) -> CollectorPage): CollectorSource =
        object : CollectorSource {
            override val channel = channelName
            override val device = CollectorDevice.SAMSUNG
            override val metrics = listOf(CollectorMetric(metricId, "Test", "%"))
            override suspend fun page(metric: CollectorMetric, window: NightWindow, cursor: String?) = fetch(cursor)
        }
}
