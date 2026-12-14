package io.github.chartedkey.arete.research.data

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.chartedkey.arete.research.core.*
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RepositoryTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val name = "test-${UUID.randomUUID()}.db"
    private val directory = File(context.cacheDir, name)
    private lateinit var database: ResearchDatabase
    private lateinit var repo: RoomResearchRepository

    private val hrv = MetricId("hrv")
    private val unit = UnitCode("ms")
    private val source = SourceId("first")
    private val provider = ProviderId("fixture")
    private val epoch = Instant.parse("2026-10-25T01:30:00Z")
    private val interval = ObservedInterval(epoch, startOffset = ZoneOffset.ofHours(1),
        localDate = LocalDate.of(2026, 10, 25), zone = ZoneId.of("Europe/Berlin"))
    private val raw = Original("input", "text/plain", "synthetic input".toByteArray())

    @get:Rule val migration = MigrationTestHelper(instrumentation, ResearchDatabase::class.java)

    @Before fun open() {
        database = ResearchDatabase.open(context, name)
        repo = RoomResearchRepository(database, OriginalFiles(directory))
    }

    @After fun cleanup() {
        database.close()
        context.deleteDatabase(name)
        directory.deleteRecursively()
    }

    private suspend fun register(id: SourceId, providerId: ProviderId = provider, synthetic: Boolean = true,
                                 additionalMetrics: List<MetricDefinition> = emptyList()) {
        val connectionId = ConnectionId(id.value)
        repo.register(
            Connection(connectionId, providerId, AccountRef(id.value), id.value, ConnectionState.CONNECTED),
            Source(id, connectionId, id.value, synthetic),
            listOf(Device(connectionId, DeviceRef("watch"), "Watch", null), Device(connectionId, DeviceRef("sensor"), "Sensor", "synthetic")),
            listOf(MetricDefinition(hrv, "HRV", unit, ValueKind.SCALAR)) + additionalMetrics,
        )
    }

    private fun measure(id: String, revision: Long = 1, value: Double? = 0.0, method: Method = Method.RMSSD,
                        device: DeviceRef = DeviceRef("watch"), metric: MetricId = hrv) =
        Measurement(id, revision, metric, unit, interval, Provenance(device, "demo", null, method), value, originalKey = raw.key)

    private suspend fun write(expected: Checkpoint?, vararg values: Measurement, cursor: String? = null): WriteOutcome =
        repo.savePage(source, expected, ResearchPage(values.toList(), if (values.isEmpty()) emptyList() else listOf(raw),
            mapOf(hrv to if (values.isEmpty()) Availability.EMPTY else Availability.AVAILABLE), cursor))

    private suspend fun accept(expected: Checkpoint?, vararg values: Measurement, cursor: String? = null): Checkpoint =
        (write(expected, *values, cursor = cursor) as WriteOutcome.Accepted).checkpoint

    @Test fun sourceCountsAndAdditionalProviderUseSameSchema() = runBlocking {
        assertTrue(repo.connections().isEmpty())
        repeat(7) { index ->
            register(SourceId("source-$index"), if (index < 2) provider else ProviderId("demo-$index"))
            assertEquals(index + 1, repo.connections().size)
        }
        assertEquals(2, repo.connections().count { it.provider == provider })
        assertTrue(database.rows().hasDevice("source-0", "watch"))
        assertTrue(database.rows().hasDevice("source-0", "sensor"))
        assertTrue(database.rows().hasDevice("source-1", "watch"))
    }

    @Test fun revisionsDeduplicationEmptyResponseAndReopenPreserveHistory() = runBlocking {
        register(source)
        val initial = measure("hrv")
        val first = accept(null, initial)
        assertEquals(WriteOutcome.StaleCheckpoint, write(null, initial))
        val replay = accept(first, initial)
        assertEquals(1, repo.history(false).size)

        val corrected = measure("hrv", 3, 41.0)
        val late = measure("hrv", 2, 39.0)
        val sdnn = measure("sdnn", value = null, method = Method.SDNN, device = DeviceRef("sensor"))
        val unknown = measure("unclassified", value = 40.0, method = Method.UNKNOWN)
        val partial = accept(replay, corrected, sdnn, unknown, cursor = "next")
        val complete = accept(partial, late)
        assertEquals(WriteOutcome.InvalidPage, write(complete, corrected.copy(value = 47.0)))
        val empty = accept(complete)
        assertEquals(Availability.EMPTY, repo.availability(source)[hrv])

        database.close()
        open()
        val history = repo.history(false)
        assertEquals(5, history.size)
        assertEquals(0.0, history.single { it.measurement == initial.withoutLocalKey() }.measurement.value)
        assertNull(history.single { it.measurement.provenance.method == Method.SDNN }.measurement.value)
        assertEquals(setOf(Method.RMSSD, Method.SDNN, Method.UNKNOWN), history.map { it.measurement.provenance.method }.toSet())
        assertTrue(history.all { it.measurement.interval == interval })
        assertEquals(corrected.withoutLocalKey(), repo.history(true).single { it.measurement.recordId == "hrv" }.measurement)
        val digest = checkNotNull(history.first().originalDigest)
        assertEquals(OriginalStatus.AVAILABLE, repo.inspectOriginal(digest))
        assertTrue(File(directory, digest).delete())
        assertEquals(OriginalStatus.MISSING, repo.inspectOriginal(digest))
        assertEquals(5, repo.history(false).size)

        repo.disconnect(ConnectionId(source.value))
        assertTrue(repo.history(false).none { it.sourceIsConnected })
        assertEquals(empty, repo.checkpoint(source))
        assertEquals(WriteOutcome.Disconnected, write(empty, corrected))
    }

    @Test fun daySummarySelectsRealScalarsByCalendarDateAndKeepsCoverageDistinct() = runBlocking {
        val demo = SourceId("demo")
        val series = MetricId("night-series")
        val absent = MetricId("oxygen")
        val day = LocalDate.of(2026, 10, 25)
        val zone = ZoneId.of("Europe/Berlin")
        register(source, synthetic = false, additionalMetrics = listOf(
            MetricDefinition(series, "Night series", unit, ValueKind.SERIES),
            MetricDefinition(absent, "Oxygen", UnitCode("%"), ValueKind.SCALAR),
        ))
        register(demo)
        val overnight = measure("overnight", value = 42.0).copy(interval = ObservedInterval(
            Instant.parse("2026-10-24T20:00:00Z"), localDate = day,
        ))
        val points = listOf(Sample(epoch.minusSeconds(3600), 41.0), Sample(epoch, null))
        val timeSeries = measure("series", metric = series, value = null).copy(
            interval = ObservedInterval(points.first().time, localDate = day), samples = points,
        )
        val realCoverage = listOf(
            DailyCoverage(day, hrv, Availability.AVAILABLE, provisional = true),
            DailyCoverage(day, series, Availability.PARTIAL),
            DailyCoverage(day, absent, Availability.EMPTY),
            DailyCoverage(day.minusDays(1), hrv, Availability.ERROR),
        )
        assertTrue(repo.savePage(source, null, ResearchPage(listOf(overnight, timeSeries), listOf(raw),
            emptyMap(), null, dailyCoverage = realCoverage)) is WriteOutcome.Accepted)
        assertTrue(repo.savePage(demo, null, ResearchPage(listOf(measure("overnight", value = 0.0)), listOf(raw),
            emptyMap(), null, dailyCoverage = listOf(DailyCoverage(day, hrv, Availability.EMPTY)))) is WriteOutcome.Accepted)
        repo.disconnect(ConnectionId(source.value))

        val summary = repo.measurementDay(day, zone, null, null, summary = true)
        assertEquals(overnight.withoutLocalKey(), summary.items.single().measurement)
        assertFalse(summary.items.single().sourceIsConnected)
        assertEquals(setOf(realCoverage[0], realCoverage[2]), summary.coverage.map { it.coverage }.toSet())
        assertTrue(summary.coverage.all { it.sourceId == source })
        assertTrue(repo.measurementDay(day.minusDays(1), zone, null, null, summary = true).items.isEmpty())

        val archive = repo.measurementDay(day, zone, source, series, summary = false)
        assertEquals(points, archive.items.single().measurement.samples)
        assertEquals(realCoverage[1], archive.coverage.single().coverage)
        val demoArchive = repo.measurementDay(day, zone, demo, hrv, summary = false)
        assertEquals(0.0, demoArchive.items.single().measurement.value)
        assertTrue(demoArchive.items.single().source.synthetic)
    }

    @Test fun correctedDateDoesNotExposeOldRevisionAndLocalDayIncludesBothDstOffsets() = runBlocking {
        register(source)
        val zone = ZoneId.of("Europe/Berlin")
        val day = LocalDate.of(2026, 10, 25)
        fun undated(id: String, instant: String) = measure(id).copy(interval = ObservedInterval(Instant.parse(instant)))
        val initial = measure("corrected", value = 39.0)
        val first = accept(null, initial,
            undated("before", "2026-10-24T21:59:59Z"), undated("summer", "2026-10-25T00:30:00Z"),
            undated("winter", "2026-10-25T01:30:00Z"), undated("end", "2026-10-25T22:59:59Z"),
            undated("after", "2026-10-25T23:00:00Z"))
        val corrected = initial.copy(revision = 2L, value = 40.0, interval = interval.copy(localDate = day.plusDays(1)))
        accept(first, corrected)

        val firstDay = repo.measurementDay(day, zone, source, hrv, summary = false)
        assertEquals(setOf("summer", "winter", "end"), firstDay.items.map { it.measurement.recordId }.toSet())
        val secondDay = repo.measurementDay(day.plusDays(1), zone, source, hrv, summary = false)
        assertEquals(setOf("corrected", "after"), secondDay.items.map { it.measurement.recordId }.toSet())
        val revisions = repo.measurementRevisions(source, "corrected")
        assertEquals(listOf(corrected.withoutLocalKey(), initial.withoutLocalKey()), revisions.map { it.measurement })
        assertTrue(revisions.all { it.originalDigest != null })
    }

    @Test fun trainingCheckpointResumesAndRevisionsDeduplicateWithoutTouchingPhysiology() = runBlocking {
        register(source, synthetic = false)
        val health = accept(null, measure("physiology", value = 42.0))
        var training = repo.training(File(directory, "training"))
        val day = checkNotNull(interval.localDate)
        val type = TrainingDocument("running", TrainingTime(epoch, null, null), values =
            listOf(TrainingValue("distance", 100.0, "m", TrainingMethod.RECORDED)))
        val first = training.begin(source, day, day)
        val next = training.savePage(first, listOf(TrainingSummary("1", type)), 1)
        assertFalse(next.complete)
        assertEquals(1, next.offset)
        try {
            training.savePage(first, listOf(TrainingSummary("2", type)), 1)
            fail("Stale checkpoint was accepted")
        } catch (_: IllegalStateException) { }
        try {
            training.savePage(next, listOf(TrainingSummary("1", type)), 1)
            fail("Repeated full page was accepted")
        } catch (_: IllegalStateException) { }
        database.close()
        open()
        training = repo.training(File(directory, "training"))
        assertEquals(next, training.begin(source, day, day))
        val end = training.savePage(next, listOf(TrainingSummary("2", type)), 2)
        assertTrue(end.complete)
        assertEquals(end, training.begin(source, day, day))
        val key = TrainingKey(source, "1")
        training.details(key, TrainingStatus.AVAILABLE, type)
        training.details(key, TrainingStatus.AVAILABLE, type)
        training.details(key, TrainingStatus.AVAILABLE, type.copy(values =
            listOf(TrainingValue("distance", 103.0, "m", TrainingMethod.RECORDED))))
        training.details(key, TrainingStatus.DENIED, null)
        assertEquals(TrainingStatus.DENIED, training.entries().first { it.key == key }.detail)
        assertEquals(
            listOf(2L, 1L),
            training.versions(key, history = true).filter { it.origin == TrainingOrigin.PROVIDER_DETAIL }.map { it.revision },
        )
        training.markEnriched(end, key)
        assertEquals(end.generation, training.work(key)?.enrichedGeneration)
        training.finish(end)
        assertNotEquals(end.generation, training.begin(source, day, day).generation)
        assertEquals(health, repo.checkpoint(source))
        assertEquals(42.0, repo.history(true).single().measurement.value)
        repo.disconnect(ConnectionId(source.value))
        assertEquals(2, training.entries().size)
        assertNotNull(training.versions(key).firstOrNull())
    }

    @Test fun trainingArchiveLimitsAndOriginalReprocessingPreservePreviousVersions() = runBlocking {
        register(source, synthetic = false)
        val training = repo.training(File(directory, "training"))
        val stage = training.staging()
        try {
            val day = checkNotNull(interval.localDate)
            val key = TrainingKey(source, "1")
            val checkpoint = training.begin(source, day, day)
            val doc = TrainingDocument("running", TrainingTime(epoch, null, null))
            training.savePage(checkpoint, listOf(TrainingSummary("1", doc)), 100)
            val download = File(stage, "bundle")
            fun zip(vararg data: Pair<String, ByteArray>) {
                java.util.zip.ZipOutputStream(download.outputStream()).use { output ->
                    for ((name, bytes) in data) {
                        output.putNextEntry(java.util.zip.ZipEntry(name))
                        output.write(bytes)
                        output.closeEntry()
                    }
                }
            }
            val a = ByteArray(16) { 0x11 }
            val b = ByteArray(32) { 0x22 }
            zip("first.fit" to a, "folder/second.FIT" to b, "duplicate.fit" to a)
            val originals = training.unpack(download, stage)
            assertEquals(2, originals.size)
            training.storeOriginals(key, originals.mapIndexed { i, file ->
                DecodedTrainingOriginal(file, doc.takeIf { i == 0 })
            }, "test/1", null)
            assertEquals(TrainingStatus.PARTIAL, training.entries().single().processed)
            assertArrayEquals(a, training.verifiedOriginal(originals.first().original)?.readBytes())
            assertTrue(training.validateOriginals())
            val first = originals[0].original
            val second = originals[1].original
            assertEquals(setOf(key to first, key to second), training.staleOriginals("test/2").toSet())
            training.reprocess(key, "test/2", mapOf(first to doc))
            assertEquals(TrainingStatus.PARTIAL, training.entries().single().processed)
            try {
                training.reprocess(key, "test/2", listOf(second)) { throw kotlinx.coroutines.CancellationException() }
                fail("Interrupted decoding must not commit a new revision")
            } catch (_: kotlinx.coroutines.CancellationException) { }
            assertEquals(listOf(key to second), training.staleOriginals("test/2"))
            training.reprocess(key, "test/2", mapOf(second to doc))
            assertTrue(training.staleOriginals("test/2").isEmpty())
            assertEquals(TrainingStatus.AVAILABLE, training.entries().single().processed)
            assertEquals(4, training.versions(key, history = true).count { it.origin == TrainingOrigin.ORIGINAL })

            zip("../escape.fit" to a)
            try {
                training.unpack(download, stage)
                fail("Unsafe archive accepted")
            } catch (_: TrainingFileException) { }
            download.writeBytes(byteArrayOf(80, 75, 4, 3) + ByteArray(20))
            try {
                training.unpack(download, stage)
                fail("Broken archive accepted")
            } catch (_: java.util.zip.ZipException) { }
            download.writeBytes(byteArrayOf(80, 75, 4))
            try {
                training.unpack(download, stage)
                fail("Truncated transfer accepted")
            } catch (_: TrainingFileException) { }
            assertEquals(2, training.originals(key).size)
            assertTrue(training.validateOriginals())
        } finally {
            stage.deleteRecursively()
        }
        Unit
    }

    @Test fun fitStorageIntegrityRejects304AndPreservesEarlierDecodedRevisions() = runBlocking {
        register(source, synthetic = false)
        val payload = File(directory, "workouts")
        val training = repo.training(payload)
        val day = checkNotNull(interval.localDate)
        val key = TrainingKey(source, "55")
        val summary = TrainingDocument("running", TrainingTime(epoch, null, null))
        val checkpoint = training.begin(source, day, day)
        training.savePage(checkpoint, listOf(TrainingSummary(key.externalId, summary)), 100)

        suspend fun store(contents: ByteArray, result: TrainingDocument?): TrainingOriginal {
            val stage = training.staging()
            return try {
                val download = File(stage, "download")
                java.util.zip.ZipOutputStream(download.outputStream()).use {
                    it.putNextEntry(java.util.zip.ZipEntry("synthetic.fit"))
                    it.write(contents)
                    it.closeEntry()
                }
                val original = training.unpack(download, stage).single()
                training.storeOriginals(key, listOf(DecodedTrainingOriginal(original, result)), "fixture/1", "\"test\"")
                original.original
            } finally { stage.deleteRecursively() }
        }

        val good = ByteArray(16) { 0x11 }
        val old = store(good, summary)
        assertEquals(OriginalStatus.AVAILABLE, training.work(key)?.localOriginals)
        assertTrue(training.confirmNotModified(key, "\"test\""))
        assertFalse(training.confirmNotModified(key, null))
        val oldFile = File(payload, old.digest)
        assertTrue(oldFile.delete())
        assertEquals(OriginalStatus.MISSING, training.work(key)?.localOriginals)
        assertFalse(training.confirmNotModified(key, "\"test\""))
        assertEquals(summary, training.versions(key).single { it.origin == TrainingOrigin.ORIGINAL }.data)

        val recovered = store(good, summary)
        assertEquals(old, recovered)
        assertEquals(1, training.revisionHistory(key).count { it.ref.origin == TrainingOrigin.ORIGINAL })
        // A same-length corruption must still fail SHA-256 verification.
        oldFile.writeBytes(ByteArray(good.size) { 0x33 })
        assertEquals(OriginalStatus.CORRUPT, training.work(key)?.localOriginals)
        assertFalse(training.confirmNotModified(key, "\"test\""))
        store(good, summary)

        val replacement = store(ByteArray(good.size) { 0x22 }, null)
        assertNotEquals(old.digest, replacement.digest)
        assertEquals(TrainingStatus.INVALID, training.entries().single().processed)
        val current = training.versions(key).filter { it.origin == TrainingOrigin.ORIGINAL }
        assertEquals(replacement, current.single { it.metadata.current }.original)
        val prior = current.single { !it.metadata.current }
        assertEquals(summary, prior.data)
        assertEquals(old, prior.original)
        val history = training.revisionHistory(key)
        assertEquals(2, history.count { it.ref.origin == TrainingOrigin.ORIGINAL })
        assertEquals(summary, training.readRevision(key, prior.metadata.ref)?.data)
        assertArrayEquals(good, training.verifiedOriginal(old)?.readBytes())
        val interrupted = training.staging()
        try {
            val archive = File(interrupted, "download")
            java.util.zip.ZipOutputStream(archive.outputStream()).use {
                for (i in 0..1) {
                    it.putNextEntry(java.util.zip.ZipEntry("$i.fit"))
                    it.write(ByteArray(16) { (0x50 + i).toByte() })
                    it.closeEntry()
                }
            }
            val staged = training.unpack(archive, interrupted)
            assertTrue(staged.last().file.delete())
            try {
                training.storeOriginals(key, staged.map { DecodedTrainingOriginal(it, summary) }, "fixture/1", null)
                fail("Incomplete FIT bundle was committed")
            } catch (_: TrainingFileException) { }
            assertEquals(listOf(replacement), training.originals(key))
            assertEquals(2, training.revisionHistory(key).count { it.ref.origin == TrainingOrigin.ORIGINAL })
        } finally {
            interrupted.deleteRecursively()
        }
        assertTrue(training.validateOriginals())
    }

    @Test fun trainingJsonDeduplicatesAndFailedTransactionsCannotPublishRevisions() = runBlocking {
        register(source, synthetic = false)
        val payload = File(directory, "training-json-test")
        val training = repo.training(payload)
        val day = checkNotNull(interval.localDate)
        val summary = TrainingDocument("running", TrainingTime(epoch, null, null))
        val original = Original("fixture", "application/vnd.arete.garmin.training+json",
            """{"formatVersion":1,"normalizerVersion":1,"response":{"distance":100}}""".encodeToByteArray())
        val record = TrainingProviderRecord(summary, original, "fixture/1")
        val key = TrainingKey(source, "55")
        val checkpoint = training.begin(source, day, day)
        val bad = record.copy(data = summary.copy(type = "walking"))
        try {
            training.savePage(checkpoint, listOf(TrainingSummary("55", summary, record),
                TrainingSummary("56", summary, bad)), 100)
            fail("Invalid batch was committed")
        } catch (_: IllegalArgumentException) { }
        assertTrue(training.entries().isEmpty())
        assertEquals(checkpoint, training.begin(source, day, day))

        val finished = training.savePage(checkpoint, listOf(TrainingSummary("55", summary, record),
            TrainingSummary("56", summary, record)), 100)
        training.finish(finished)
        val old = training.revisionHistory(key).single()
        assertArrayEquals(original.bytes, training.providerOriginal(key, old.ref)?.bytes)
        assertEquals(1, File(payload, "connect-json").listFiles()?.size)
        val rewritten = record.copy(normalizer = "fixture/2")
        assertTrue(training.reprocessProvider(key, old.ref, rewritten))
        assertFalse(training.reprocessProvider(key, old.ref, record))
        val history = training.revisionHistory(key)
        assertEquals(2, history.size)
        assertEquals(1, history.map { it.cleanedOriginalDigest }.distinct().size)
        assertEquals(1, File(payload, "connect-json").listFiles()?.size)
        assertTrue(training.validateOriginals())

        val legacy = """{"schema":1,"type":"running","values":[{"metric":"distance","value":100,"unit":"m","method":"RECORDED"}],"points":[],"segments":[]}"""
        val legacyDocument = TrainingDocumentCodec.decode(legacy.chunked(13))
        assertEquals(100.0, legacyDocument.values.single().value, 0.0)
        val large = legacyDocument.copy(points = (0 until 300).map {
            TrainingPoint(epoch.plusSeconds(it.toLong()), legacyDocument.values)
        })
        val chunks = TrainingDocumentCodec.encode(large)
        assertEquals(4, chunks.size)
        assertEquals(large, TrainingDocumentCodec.decode(chunks))
    }

    @Test fun migrationFromReleasedV4RetainsPhysiologyIncludingOriginalsCoverageAndCheckpoint() = runBlocking {
        val oldName = "research-v4-${UUID.randomUUID()}.db"
        val files = OriginalFiles(directory)
        val original = files.store(raw)
        try {
            migration.createDatabase(oldName, 4).use { db ->
                db.execSQL("INSERT INTO connections VALUES ('old', 'garmin.personal', NULL, 'Old', 'CONNECTED')")
                db.execSQL("INSERT INTO sources VALUES ('old-source', 'old', 'Old', 0)")
                db.execSQL("INSERT INTO metrics VALUES ('hrv', 'HRV', 'ms', 'SCALAR')")
                db.execSQL("INSERT INTO original_blobs VALUES (?, ?, ?)", arrayOf<Any?>(original.digest, original.mediaType, original.size))
                db.execSQL("INSERT INTO source_originals VALUES ('old-source', ?)", arrayOf(original.digest))
                db.execSQL("""INSERT INTO measurement_revisions
                    (sourceId, recordId, revision, metricId, unit, start, startMillis, method, value, digest, receivedAt)
                    VALUES ('old-source','fixture',1,'hrv','ms',?,?,'rmssd',42,?,?)""",
                    arrayOf<Any?>(epoch.toString(), epoch.toEpochMilli(), original.digest, epoch.toString()))
                db.execSQL("INSERT INTO checkpoints VALUES ('old-source', 7, 'continue')")
                db.execSQL("INSERT INTO daily_coverage VALUES ('old-source', '2026-10-25', 'hrv', 'AVAILABLE', 0)")
            }
            migration.runMigrationsAndValidate(oldName, 7, true,
                ResearchDatabase.MIGRATION_4_5, ResearchDatabase.MIGRATION_5_6, ResearchDatabase.MIGRATION_6_7).close()
            val db = ResearchDatabase.open(context, oldName)
            try {
                val updated = RoomResearchRepository(db, files)
                val oldSource = SourceId("old-source")
                val day = LocalDate.of(2026, 10, 25)
                assertEquals(42.0, updated.history(true).single().measurement.value)
                assertEquals(Checkpoint(7, "continue"), updated.checkpoint(oldSource))
                assertEquals(Availability.AVAILABLE, updated.dailyCoverage(oldSource, day, day).single().status)
                assertArrayEquals(raw.bytes, updated.readSourceOriginal(oldSource, original.digest)?.bytes)
                assertTrue(updated.validateAfterUpdate())
                assertEquals(0, updated.training(File(directory, "training")).begin(oldSource, day, day).offset)
            } finally {
                db.close()
            }
        } finally {
            context.deleteDatabase(oldName)
        }
        Unit
    }

    @Test fun googleArchiveStaysSeparateAndCanReplayAfterDisconnect() = runBlocking {
        register(source, synthetic = false)
        val google = SourceId("google-health.fixture")
        val owner = ConnectionId("google-fixture")
        val metric = MetricId("google-health.heart-rate.fixture")
        repo.register(Connection(owner, ProviderId("google-health"), AccountRef("opaque-fixture"), "Google", ConnectionState.CONNECTED),
            Source(google, owner, "Google", false), emptyList(), listOf(MetricDefinition(metric, "HR", UnitCode("bpm"), ValueKind.SCALAR)))
        accept(null, measure("garmin-fixture"))
        val attribution = OriginAttribution("HEALTH_KIT", "Apple", updated = epoch, originalRecordHash = "opaque")
        val measurement = Measurement("google-fixture", 1, metric, UnitCode("bpm"), interval,
            Provenance(null, "com.apple.health", null, Method.UNKNOWN, attribution), 0.0, originalKey = "page")
        val original = Original("page", "application/vnd.arete.google-health+json", "{}".encodeToByteArray())
        val page = ResearchPage(listOf(measurement), listOf(original), emptyMap(), "opaque-cursor",
            retainOriginals = true, assignLocalRevisions = true)
        val saved = repo.savePage(google, null, page) as WriteOutcome.Accepted
        assertTrue(repo.savePage(google, saved.checkpoint, page.copy(nextCursor = null)) is WriteOutcome.Accepted)
        val current = repo.history(true).single { it.source.id == google }
        assertEquals(0.0, current.measurement.value)
        assertEquals(attribution, current.measurement.provenance.attribution)
        assertNotNull(current.originalDigest)
        assertEquals(1, repo.measurementRevisions(google, "google-fixture").size)
        repo.disconnect(owner)
        val corrected = page.copy(measurements = listOf(measurement.copy(value = 1.0)))
        assertTrue(repo.replayPage(google, corrected) {})
        assertEquals(listOf(1.0, 0.0), repo.measurementRevisions(google, "google-fixture").map { it.measurement.value })
        assertTrue(repo.history(true).any { it.measurement.recordId == "garmin-fixture" })
        assertTrue(repo.validateAfterUpdate())
    }

    @Test fun invalidMeasurementRollsBackFactsAndCheckpoint() = runBlocking {
        register(source)
        val before = accept(null, measure("previous"), cursor = "next")
        val outcome = write(before, measure("valid"), measure("invalid", metric = MetricId("missing")))
        assertEquals(WriteOutcome.InvalidPage, outcome)
        assertEquals(before, repo.checkpoint(source))
        assertEquals(listOf("previous"), repo.history(false).map { it.measurement.recordId })
        accept(before, measure("valid"))
        assertEquals(2, repo.history(false).size)
    }

    @Test fun migrationPreservesV1ObservationAndEnablesEdits() = runBlocking {
        val migratedName = "migrated-${UUID.randomUUID()}.db"
        try {
            migration.createDatabase(migratedName, 1).use { db ->
                db.execSQL("INSERT INTO observations (id, occurredAt, note) VALUES ('old', '2026-10-25T01:30:00Z', 'synthetic note')")
                db.execSQL("INSERT INTO settings (`key`, value) VALUES ('appearance', 'DARK')")
            }
            migration.runMigrationsAndValidate(migratedName, 2, true, ResearchDatabase.MIGRATION_1_2).close()
            val db = ResearchDatabase.open(context, migratedName)
            try {
                val migrated = RoomResearchRepository(db, OriginalFiles(directory))
                val original = Observation("old", epoch, "synthetic note")
                assertEquals(listOf(original), migrated.observations())
                assertEquals("DARK", migrated.setting("appearance"))
                val edited = original.copy(note = "edited", editedAt = epoch.plusSeconds(5))
                migrated.saveObservation(edited)
                assertEquals(listOf(edited), migrated.observations())
            } finally {
                db.close()
            }
        } finally {
            context.deleteDatabase(migratedName)
        }
        Unit
    }

    @Test fun migrationFromReleasedV2PreservesSourcesAndCheckpoints() = runBlocking {
        val migratedName = "research-v2-${UUID.randomUUID()}.db"
        try {
            migration.createDatabase(migratedName, 2).use { db ->
                db.execSQL("INSERT INTO connections VALUES ('old', 'fixture', NULL, 'Old', 'DISCONNECTED')")
                db.execSQL("INSERT INTO sources VALUES ('old-source', 'old', 'Old', 1)")
                db.execSQL("INSERT INTO checkpoints VALUES ('old-source', 7, 'continue')")
                db.execSQL("INSERT INTO observations (id, occurredAt, note, editedAt) VALUES ('old-note', '2026-10-25T01:30:00Z', 'saved', NULL)")
            }
            migration.runMigrationsAndValidate(migratedName, 4, true, ResearchDatabase.MIGRATION_2_3, ResearchDatabase.MIGRATION_3_4).close()
            val db = ResearchDatabase.open(context, migratedName)
            try {
                val migrated = RoomResearchRepository(db, OriginalFiles(directory))
                assertEquals(ConnectionState.DISCONNECTED, migrated.connections().single().state)
                assertEquals(Checkpoint(7, "continue"), migrated.checkpoint(SourceId("old-source")))
                assertEquals(listOf(Observation("old-note", epoch, "saved")), migrated.observations())
            } finally {
                db.close()
            }
        } finally {
            context.deleteDatabase(migratedName)
        }
        Unit
    }

    @Test fun garminStyleReplayCorrectionsAndDemoDeletionPreserveRealHistory() = runBlocking {
        val real = RoomResearchRepository(database, OriginalFiles(directory))
        val realId = ConnectionId("garmin")
        val realSource = SourceId("garmin-source")
        real.register(Connection(realId, ProviderId("garmin.personal"), null, "Garmin", ConnectionState.CONNECTED),
            Source(realSource, realId, "Garmin", false), emptyList(), listOf(MetricDefinition(hrv, "HRV", unit, ValueKind.SCALAR)))
        register(source)
        accept(null, measure("demo"))
        val measured = Measurement("day", 1, hrv, unit, interval, Provenance(null, "Garmin", null, Method("garmin_hrv")),
            42.0, originalKey = raw.key)
        val originalWithoutFact = Original("empty", "application/json", "{}".encodeToByteArray())
        val firstPage = ResearchPage(listOf(measured), listOf(raw, originalWithoutFact), mapOf(hrv to Availability.AVAILABLE),
            "next", retainOriginals = true, assignLocalRevisions = true)
        val first = (real.savePage(realSource, null, firstPage) as WriteOutcome.Accepted).checkpoint
        val replay = (real.savePage(realSource, first, firstPage.copy(nextCursor = "replay")) as WriteOutcome.Accepted).checkpoint
        assertEquals(1, real.history(false).count { it.source.id == realSource })
        val correction = firstPage.copy(measurements = listOf(measured.copy(value = 43.0)), nextCursor = null)
        val last = (real.savePageWithSettings(realSource, replay, correction, mapOf("checkpoint-fixture" to "complete"))
            as WriteOutcome.Accepted).checkpoint
        assertEquals("complete", real.setting("checkpoint-fixture"))
        real.disconnect(realId)
        real.deleteDemoHistory()
        val history = real.history(false)
        assertTrue(history.all { !it.source.synthetic && !it.sourceIsConnected })
        assertEquals(listOf(43.0, 42.0), history.map { it.measurement.value })
        assertEquals(listOf(2L, 1L), history.map { it.measurement.revision })
        assertEquals(last, real.checkpoint(realSource))
        assertEquals(2, database.rows().referencedDigests().size)
        assertTrue(real.validateAfterUpdate())
        assertEquals(WriteOutcome.Disconnected, real.savePage(realSource, last, correction))
    }

    @Test fun datedCoverageCheckpointAndRevisionOriginalsSurviveReopen() = runBlocking {
        register(source)
        var storage = RoomResearchRepository(database, OriginalFiles(directory))
        val first = interval.localDate!!
        val next = first.plusDays(1)
        val full = DailyCoverage(first, hrv, Availability.AVAILABLE)
        val partial = DailyCoverage(next, hrv, Availability.PARTIAL, provisional = true)
        val initial = ResearchPage(listOf(measure("one", value = 39.0)), listOf(raw), emptyMap(), "garmin2/1",
            retainOriginals = true, assignLocalRevisions = true, dailyCoverage = listOf(full, partial))
        val saved = storage.savePageWithSettings(source, null, initial, mapOf("plan-fixture" to "range fixture"), requests = 1)
            as WriteOutcome.Accepted
        storage.recordSyncAttempts(source, 2, 1)
        database.close()
        open()
        storage = RoomResearchRepository(database, OriginalFiles(directory))
        assertEquals(saved.checkpoint, storage.checkpoint(source))
        assertEquals("range fixture", storage.setting("plan-fixture"))
        assertEquals(listOf(full, partial), storage.dailyCoverage(source, first, next))
        assertEquals(emptyList<DailyCoverage>(), storage.dailyCoverage(source, next.plusDays(1), next.plusDays(1)))
        assertEquals(SyncTotals(3, 1, 1, 0, 1), storage.syncTotals(source))
        val correctedRaw = raw.copy(bytes = "synthetic corrected".encodeToByteArray())
        val corrected = initial.copy(measurements = listOf(measure("one", value = 41.0)), originals = listOf(correctedRaw),
            dailyCoverage = listOf(full, partial.copy(status = Availability.EMPTY, provisional = false)), nextCursor = null)
        assertEquals(WriteOutcome.StaleCheckpoint, storage.savePage(source, null, corrected))
        val finished = storage.savePageWithSettings(source, saved.checkpoint, corrected, emptyMap(), requests = 1) as WriteOutcome.Accepted
        val revisions = storage.history(false).sortedBy { it.measurement.revision }
        assertEquals(listOf(39.0, 41.0), revisions.map { it.measurement.value })
        val digests = revisions.map { checkNotNull(it.originalDigest) }
        assertEquals(digests.toSet(), storage.sourceOriginalDigests(source).toSet())
        assertArrayEquals(raw.bytes, storage.readSourceOriginal(source, digests[0])?.bytes)
        assertArrayEquals(correctedRaw.bytes, storage.readSourceOriginal(source, digests[1])?.bytes)
        assertNull(storage.readSourceOriginal(SourceId("other"), digests.last()))
        storage.savePageWithSettings(source, finished.checkpoint, corrected, emptyMap(), requests = 1)
        assertEquals(2, storage.history(false).size)
        assertEquals(SyncTotals(5, 3, 3, 1, 1), storage.syncTotals(source))
    }

    private fun Measurement.withoutLocalKey() = copy(originalKey = null)
}
