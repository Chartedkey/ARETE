package io.github.chartedkey.arete.research

import androidx.test.platform.app.InstrumentationRegistry
import io.github.chartedkey.arete.research.connectors.garmin.GARMIN_PROVIDER
import io.github.chartedkey.arete.research.connectors.googlehealth.GOOGLE_HEALTH
import io.github.chartedkey.arete.research.core.*
import io.github.chartedkey.arete.research.data.RoomResearchRepository
import java.io.ByteArrayOutputStream
import java.time.*
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class UpgradeExportTest {
    private val date = LocalDate.parse("2025-03-05")
    private val time = Instant.parse("2025-03-05T05:30:01.123456789Z")
    private val marker = "synthetic-private-marker"

    // Only APIs present in the signed 0.3.1 baseline may be called during this phase.
    private suspend fun seed(repo: RoomResearchRepository, source: SourceId, id: ConnectionId, google: Boolean) {
        val provider = if (google) GOOGLE_HEALTH else GARMIN_PROVIDER
        val metric = MetricDefinition(MetricId(if (google) "google-health.heart-rate.beatsPerMinute" else "garmin.heart_rate"),
            "Fixture", UnitCode("bpm"), ValueKind.SERIES)
        repo.register(Connection(id, provider, if (google) AccountRef(marker) else null, marker, ConnectionState.CONNECTED),
            Source(source, id, marker, false), emptyList(), listOf(metric))
        val fact = Measurement(marker, 1, metric.id, metric.canonicalUnit,
            ObservedInterval(time, startOffset = ZoneOffset.ofHoursMinutes(5, 45), localDate = date),
            Provenance(null, marker, null, Method.UNKNOWN, if (google) OriginAttribution(platform = "FITBIT") else null),
            null, listOf(Sample(time, 67.123456789)))
        val settings = if (!google) emptyMap() else mapOf(
            "${source.value}.plan" to """{"first":"2025-03-05","last":"2025-03-05","mode":"FULL","id":"fixture","windows":[["HEART","2025-03-05","2025-03-06"]]}""",
            "${source.value}.position" to """{"i":0,"p":1,"token":"$marker","seen":[],"partial":false,"restarted":false,"hasGaps":false}""")
        assertTrue(repo.savePageWithSettings(source, null, ResearchPage(listOf(fact), emptyList(), emptyMap(),
            if (google) "fixture/0/1/false" else "garmin2/1"), settings) is WriteOutcome.Accepted)
        repo.disconnect(id)
    }

    @Test fun offlineHistoryAndCursor() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val phase = InstrumentationRegistry.getArguments().getString("upgrade")
        val repo = RoomResearchRepository.open(context)
        val sources = mutableMapOf<SourceId, String>()
        for (google in listOf(false, true)) {
            val name = if (google) "google-health" else "garmin"
            val id = ConnectionId(if (phase == null) UUID.randomUUID().toString()
                else UUID.nameUUIDFromBytes(name.encodeToByteArray()).toString())
            val source = SourceId("$name.${id.value}")
            sources[source] = name
            if (phase != "verify") seed(repo, source, id, google)
        }
        if (phase != "seed") verify(context.applicationContext as ResearchApplication, repo, sources)
    }

    private suspend fun verify(app: ResearchApplication, repo: RoomResearchRepository, sources: Map<SourceId, String>) {
        val report = app.diagnosticReport()
        assertFalse(report.contains(marker))
        assertFalse(report.contains("67.123456789"))
        for ((source, name) in sources) {
            assertFalse(report.contains(source.value))
            val fact = repo.measurementRevisions(source, marker).single().measurement
            assertEquals(time, fact.samples.single().time)
            assertEquals(67.123456789, fact.samples.single().value!!, 0.0)
            if (name == "google-health") {
                assertEquals("FITBIT", fact.provenance.attribution?.platform)
                assertEquals("fixture/0/1/false", repo.checkpoint(source)?.nextCursor)
                val saved = org.json.JSONObject(repo.setting("${source.value}.position")!!)
                assertEquals(marker, HealthPosition.decode(saved).token)
                assertEquals(PendingHealthSync(date, HealthSyncMode.FULL),
                    app.googleSync.pendingPlan(ConnectionId(source.value.substringAfter('.'))))
            } else assertEquals("garmin2/1", repo.checkpoint(source)?.nextCursor)
        }
        val bytes = ByteArrayOutputStream()
        val selection = ExportSelection(date, date, sources, setOf(MetricId("garmin.heart_rate"),
            MetricId("google-health.heart-rate.beatsPerMinute")), emptyList())
        ResearchArchive(repo.reports, app.training).write(selection, bytes)
        ZipInputStream(bytes.toByteArray().inputStream()).use {
            assertEquals("measurements.csv", it.nextEntry.name)
            val lines = it.readBytes().decodeToString().lines().filter(String::isNotEmpty)
            assertEquals(3, lines.size)
            assertTrue(lines.drop(1).all { line -> line.contains(time.toString()) && line.contains("+05:45") })
            assertEquals("README.txt", it.nextEntry.name)
            assertEquals("manifest.json", it.nextEntry.name)
            assertNull(it.nextEntry)
        }
    }
}
