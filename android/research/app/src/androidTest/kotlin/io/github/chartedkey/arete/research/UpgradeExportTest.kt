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

    // Only APIs present in the signed 0.3.4 baseline may be called during this phase.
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
        fun revision(number: Long, day: LocalDate, at: Instant) = fact.copy(revision = number,
            interval = fact.interval.copy(start = at, localDate = day), samples = listOf(Sample(at, 67.123456789)))
        val latestTime = time.plusSeconds(86_400).plusNanos(100)
        val revisions = listOf(fact, revision(2, date, time.plusNanos(1)), revision(3, date.plusDays(1), latestTime))
        val coverage = listOf(
            DailyCoverage(date, metric.id, Availability.AVAILABLE),
            DailyCoverage(date.plusDays(1), metric.id, Availability.AVAILABLE),
            DailyCoverage(date.plusDays(3), metric.id, Availability.AVAILABLE),
            DailyCoverage(date.plusDays(4), metric.id, Availability.AVAILABLE, provisional = true),
            DailyCoverage(date.plusDays(5), metric.id, Availability.ERROR),
        )
        assertTrue(repo.savePageWithSettings(source, null, ResearchPage(revisions, emptyList(), emptyMap(),
            if (google) "fixture/0/1/false" else "garmin2/1", dailyCoverage = coverage), settings) is WriteOutcome.Accepted)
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
        val latest = time.plusSeconds(86_400).plusNanos(100)
        val catalog = repo.measurementCatalog()
        val connections = repo.connections().associateBy { it.id }
        for ((source, name) in sources) {
            assertFalse(report.contains(source.value))
            val history = repo.measurementRevisions(source, marker).map { it.measurement }
            assertEquals(listOf(1L, 2L, 3L), history.map { it.revision }.sorted())
            val fact = history.single { it.revision == 1L }
            val index = catalog.sources.indexOfFirst { it.id == source }
            val connection = connections.getValue(catalog.sources[index].connectionId)
            val alias = sourceAlias(connection, index + 1)
            val section = report.lineSequence().dropWhile { !it.startsWith("$alias · ") }.drop(1)
                .takeWhile(String::isNotBlank).toList()
            assertTrue("Последнее измерение с подтверждённым временем · $latest" in section)
            val coverage = section.filter { it.startsWith("${fact.metricId.value} ") }.toSet()
            assertEquals(setOf(
                "${fact.metricId.value} $date…${date.plusDays(1)} AVAILABLE",
                "${fact.metricId.value} ${date.plusDays(3)} AVAILABLE",
                "${fact.metricId.value} ${date.plusDays(4)} AVAILABLE · предварительно",
                "${fact.metricId.value} ${date.plusDays(5)} ERROR",
            ), coverage)
            assertEquals(latest, repo.latestMeasurement(source))
            assertEquals(time, fact.samples.single().time)
            assertEquals(67.123456789, fact.samples.single().value!!, 0.0)
            if (name == "google-health") {
                assertTrue("Начало плана · —" in section)
                assertTrue("Завершение плана · —" in section)
                assertTrue("Статус плана · PENDING" in section)
                assertTrue("Остались окна · $date" in section)
                assertEquals("FITBIT", fact.provenance.attribution?.platform)
                assertEquals("fixture/0/1/false", repo.checkpoint(source)?.nextCursor)
                val saved = org.json.JSONObject(repo.setting("${source.value}.position")!!)
                assertEquals(marker, HealthPosition.decode(saved).token)
                assertEquals(HealthPeriod(date, date, HealthSyncMode.FULL),
                    app.googleSync.pendingPlan(ConnectionId(source.value.substringAfter('.'))))
            } else assertEquals("garmin2/1", repo.checkpoint(source)?.nextCursor)
        }
        assertCsv(app, repo, sources, date, 4)
        assertCsv(app, repo, sources, date.plusDays(1), 6)
        verifyGoogleRebind(app, repo, sources.entries.single { it.value == "google-health" }.key)
    }

    private suspend fun verifyGoogleRebind(app: ResearchApplication, repo: RoomResearchRepository, source: SourceId) {
        val session = GoogleHealthSession(app, resolveOwner = { AccountRef(marker) })
        val sync = GoogleHealthSync(repo, app.training, app.updateEngine, session,
            io.github.chartedkey.arete.research.connectors.googlehealth.GoogleHealthApi(session), app.googleAdapter)
        assertEquals(GoogleAccess.NO_SELECTION, sync.restoreAccess())
        val checkpoint = repo.checkpoint(source)
        val account = android.accounts.Account("synthetic-upgrade@example.invalid", "com.google")
        val scopes = googleHealthDataScopes
        val grant = io.github.chartedkey.arete.research.connectors.googlehealth.HealthGrant("synthetic-upgrade-grant", scopes)
        val id = ConnectionId(source.value.substringAfter('.'))
        sync.connect(grant, GoogleAuthorization(account, scopes))
        val selected = repo.connections().single { it.provider == GOOGLE_HEALTH && it.account == AccountRef(marker) }
        assertEquals(id, selected.id)
        assertEquals(ConnectionState.CONNECTED, selected.state)
        assertEquals(checkpoint, repo.checkpoint(source))
        assertEquals(3, repo.measurementRevisions(source, marker).size)
        sync.disconnect(selected, revoke = false)
    }

    // JUnit resolves test class method signatures while 0.3.2 is still installed.
    private suspend fun assertCsv(app: ResearchApplication, repo: RoomResearchRepository, sources: Map<SourceId, String>,
                                  through: LocalDate, expectedRows: Int) {
        val selection = ExportSelection(date, through, sources, setOf(MetricId("garmin.heart_rate"),
            MetricId("google-health.heart-rate.beatsPerMinute")), emptyList())
        val bytes = ByteArrayOutputStream()
        ResearchArchive(repo.reports, app.training).write(selection, bytes)
        ZipInputStream(bytes.toByteArray().inputStream()).use {
            assertEquals("measurements.csv", it.nextEntry.name)
            val lines = it.readBytes().decodeToString().lines().filter(String::isNotEmpty)
            assertEquals(expectedRows + 1, lines.size)
            val columns = lines.first().split(',')
            val current = columns.indexOf("current")
            val revision = columns.indexOf("revision")
            assertTrue(current >= 0)
            for (line in lines.drop(1)) {
                val row = line.split(',')
                assertEquals((row[revision] == "3").toString(), row[current])
                assertTrue(line.contains("+05:45"))
                if (row[revision] == "1") assertTrue(line.contains(time.toString()))
            }
            assertEquals("README.txt", it.nextEntry.name)
            assertEquals("manifest.json", it.nextEntry.name)
            assertNull(it.nextEntry)
        }
    }
}
