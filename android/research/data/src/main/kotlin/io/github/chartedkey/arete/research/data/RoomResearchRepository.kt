package io.github.chartedkey.arete.research.data

import android.content.Context
import androidx.room.withTransaction
import io.github.chartedkey.arete.research.core.*
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class ComparisonPoint(val sourceId: String, val localDate: String, val metricId: String,
                           val unit: String, val method: String, val value: Double,
                           val start: Instant? = null, val end: Instant? = null, val platform: String? = null,
                           val startOffset: String? = null, val endOffset: String? = null)

internal data class ComparisonRow(
    val sourceId: String, val localDate: String, val metricId: String, val unit: String,
    val method: String, val value: Double, val start: String, val endExclusive: String?,
    val startOffset: String?, val endOffset: String?, val attribution: String?, val sampleTime: String?,
) {
    // Keep private record identifiers and the rest of the provenance document out of the UI.
    fun point() = ComparisonPoint(sourceId, localDate, metricId, unit, method, value,
        Instant.parse(sampleTime ?: start), endExclusive?.let(Instant::parse),
        attribution?.let { org.json.JSONObject(it).opt("platform") as? String }, startOffset, endOffset)
}

data class MeasurementCatalog(val sources: List<Source>, val metrics: List<MetricDefinition>)
data class SourceDayCoverage(val sourceId: SourceId, val coverage: DailyCoverage)
data class MeasurementDay(val items: List<HistoryItem>, val coverage: List<SourceDayCoverage>)

class RoomResearchRepository internal constructor(
    private val database: ResearchDatabase,
    private val originals: OriginalFiles,
    private val clock: Clock = Clock.systemUTC(),
) : ResearchRepository {
    private val rows = database.rows()
    val reports = ResearchReads(database, originals)

    suspend fun connectionTransaction(write: suspend () -> Unit) = database.withTransaction { write() }

    override suspend fun register(connection: Connection, source: Source, devices: List<Device>, metrics: List<MetricDefinition>) {
        require(source.connectionId == connection.id && devices.all { it.connectionId == connection.id })
        database.withTransaction {
            val existingConnection = rows.connection(connection.id.value)
            val connectionRow = ConnectionRow(connection.id.value, connection.provider.value, connection.account?.value,
                connection.label, connection.state.name)
            if (existingConnection == null) {
                rows.insert(connectionRow)
            } else {
                require(existingConnection == connectionRow)
            }
            rows.insert(SourceRow(source.id.value, source.connectionId.value, source.label, source.synthetic))
            for (device in devices) {
                if (!rows.hasDevice(device.connectionId.value, device.ref.value)) {
                    rows.insert(DeviceRow(device.connectionId.value, device.ref.value, device.model, device.evidence))
                }
            }
            registerMetrics(metrics)
        }
    }

    // Older connections can gain new metrics without replacing their source or history.
    suspend fun registerMetrics(metrics: List<MetricDefinition>) {
        database.withTransaction {
            for (metric in metrics) {
                val row = MetricRow(metric.id.value, metric.label, metric.canonicalUnit.value, metric.kind.name)
                val existing = rows.metric(row.id)
                if (existing == null) rows.insert(row) else require(existing.unit == row.unit && existing.kind == row.kind)
            }
        }
    }

    override suspend fun connections(): List<Connection> = rows.connections().map {
        Connection(ConnectionId(it.id), ProviderId(it.provider), it.account?.let(::AccountRef), it.label, ConnectionState.valueOf(it.state))
    }

    override suspend fun disconnect(connectionId: ConnectionId) = rows.disconnect(connectionId.value)

    suspend fun setConnectionState(connectionId: ConnectionId, state: ConnectionState) =
        rows.setConnectionState(connectionId.value, state.name)

    suspend fun deleteDemoHistory() {
        val unused = database.withTransaction {
            val demoConnections = rows.demoConnections()
            rows.deleteDemoSamples()
            rows.deleteDemoMeasurements()
            rows.deleteDemoOriginals()
            rows.deleteDemoAvailability()
            rows.deleteDemoCoverage()
            rows.deleteDemoTotals()
            rows.deleteDemoCheckpoints()
            rows.deleteDemoSources()
            for (ids in demoConnections.chunked(500)) {
                rows.deleteDevices(ids)
                rows.deleteConnections(ids)
            }
            rows.unreferencedOriginals().also { digests -> digests.forEach { rows.deleteOriginal(it) } }
        }
        database.withTransaction {
            for (digest in unused) if (rows.original(digest) == null) {
                withContext(Dispatchers.IO) { originals.delete(digest) }
            }
        }
    }

    override suspend fun checkpoint(sourceId: SourceId): Checkpoint? =
        rows.checkpoint(sourceId.value)?.let { Checkpoint(it.page, it.nextCursor) }

    suspend fun checkpointWithSetting(sourceId: SourceId, key: String): Pair<Checkpoint?, String?> =
        database.withTransaction { checkpoint(sourceId) to rows.setting(key) }

    // A report must not pair the new plan with the preceding plan's position or counters.
    suspend fun checkpointWithSettings(sourceId: SourceId, keys: List<String>): Pair<Checkpoint?, Map<String, String?>> =
        database.withTransaction { checkpoint(sourceId) to keys.associateWith { rows.setting(it) } }

    override suspend fun availability(sourceId: SourceId): Map<MetricId, Availability> =
        rows.availability(sourceId.value).associate { MetricId(it.metricId) to Availability.valueOf(it.status) }

    suspend fun dailyCoverage(sourceId: SourceId, first: LocalDate, last: LocalDate): List<DailyCoverage> =
        rows.dailyCoverage(sourceId.value, first.toString(), last.toString()).map {
            DailyCoverage(LocalDate.parse(it.date), MetricId(it.metricId), Availability.valueOf(it.status), it.provisional)
        }

    suspend fun syncTotals(sourceId: SourceId): SyncTotals = rows.syncTotals(sourceId.value)?.let {
        SyncTotals(it.requests, it.records, it.gaps, it.corrections, it.errors)
    } ?: SyncTotals()

    suspend fun recordSyncAttempts(sourceId: SourceId, requests: Long, errors: Long) = database.withTransaction {
        addSyncTotals(sourceId, SyncTotals(requests = requests, errors = errors))
    }

    private suspend fun addSyncTotals(sourceId: SourceId, more: SyncTotals) {
        val old = syncTotals(sourceId)
        rows.upsert(SyncTotalsRow(sourceId.value, old.requests + more.requests, old.records + more.records,
            old.gaps + more.gaps, old.corrections + more.corrections, old.errors + more.errors))
    }

    suspend fun sourceOriginalDigests(sourceId: SourceId): List<String> = rows.sourceOriginals(sourceId.value)

    suspend fun readSourceOriginal(sourceId: SourceId, digest: String): Original? = withContext(Dispatchers.IO) {
        val row = rows.sourceOriginal(sourceId.value, digest) ?: return@withContext null
        originals.read(row)?.let { Original(digest, row.mediaType, it) }
    }

    override suspend fun savePage(sourceId: SourceId, expected: Checkpoint?, page: ResearchPage): WriteOutcome =
        savePageWithSettings(sourceId, expected, page, emptyMap())

    suspend fun savePageWithSettings(sourceId: SourceId, expected: Checkpoint?, page: ResearchPage,
        settings: Map<String, String>, requests: Long? = null,
        trainingWrite: (suspend () -> Unit)? = null): WriteOutcome {
        val byKey = page.originals.associateBy { it.key }
        val nextCursor = page.nextCursor
        val referenced = page.measurements.mapNotNull { it.originalKey }.toSet()
        if (byKey.size != page.originals.size || !byKey.keys.containsAll(referenced) ||
            (!page.retainOriginals && byKey.keys != referenced) || byKey.keys.any(String::isBlank) ||
            (page.assignLocalRevisions && page.measurements.any { it.originalKey == null }) ||
            page.dailyCoverage.distinctBy { it.date to it.metricId }.size != page.dailyCoverage.size ||
            page.originals.any { it.mediaType.isBlank() } ||
            (nextCursor != null && (nextCursor.isBlank() || nextCursor == expected?.nextCursor))) {
            return WriteOutcome.InvalidPage
        }

        return try {
            database.withTransaction {
                val source = rows.source(sourceId.value) ?: return@withTransaction WriteOutcome.Disconnected
                val connection = rows.connection(source.connectionId)
                if (connection?.state != ConnectionState.CONNECTED.name) return@withTransaction WriteOutcome.Disconnected
                if (checkpoint(sourceId) != expected) return@withTransaction WriteOutcome.StaleCheckpoint

                val stored = withContext(Dispatchers.IO) {
                    byKey.mapValues { (_, original) -> originals.store(original) }
                }
                for (blob in stored.values) {
                    val previous = rows.original(blob.digest)
                    requirePage(previous == null || previous == blob)
                    if (previous == null) rows.insert(blob)
                    if (page.retainOriginals) rows.insert(SourceOriginalRow(sourceId.value, blob.digest))
                }
                val received = clock.instant().toString()
                var corrections = 0L
                for (measurement in page.measurements) {
                    val digest = stored[measurement.originalKey]?.digest
                    if (saveMeasurement(source, measurement, digest, received, page.assignLocalRevisions)) corrections++
                }
                for (metric in page.availability.keys) requirePage(rows.metric(metric.value) != null)
                rows.upsert(page.availability.map { (id, value) -> AvailabilityRow(sourceId.value, id.value, value.name) })
                for (id in page.dailyCoverage.map { it.metricId }.distinct()) requirePage(rows.metric(id.value) != null)
                rows.upsertCoverage(page.dailyCoverage.map {
                    DailyCoverageRow(sourceId.value, it.date.toString(), it.metricId.value, it.status.name, it.provisional)
                })
                if (requests != null) addSyncTotals(sourceId, SyncTotals(requests, page.measurements.size.toLong(),
                    page.dailyCoverage.count { it.status == Availability.PARTIAL || it.status == Availability.EMPTY }.toLong(),
                    corrections, if (page.dailyCoverage.any { it.status in setOf(Availability.ERROR, Availability.DENIED) }) 1 else 0))
                trainingWrite?.invoke()
                val next = Checkpoint((expected?.page ?: 0) + 1, page.nextCursor)
                rows.upsert(CheckpointRow(sourceId.value, next.page, next.nextCursor))
                settings.forEach { (key, value) -> rows.upsert(SettingRow(key, value)) }
                WriteOutcome.Accepted(next)
            }
        } catch (_: InvalidPage) {
            WriteOutcome.InvalidPage
        }
    }

    suspend fun replayPage(sourceId: SourceId, page: ResearchPage, trainingWrite: suspend () -> Unit): Boolean {
        val original = page.originals.singleOrNull() ?: return false
        val digest = withContext(Dispatchers.IO) { originals.store(original).digest }
        return try {
            database.withTransaction {
                val source = rows.source(sourceId.value) ?: return@withTransaction false
                if (rows.sourceOriginal(source.id, digest) == null) return@withTransaction false
                val received = clock.instant().toString()
                for (measurement in page.measurements) {
                    if (rows.latestRevision(source.id, measurement.recordId)?.digest == digest) {
                        saveMeasurement(source, measurement, digest, received, true)
                    }
                }
                trainingWrite()
                true
            }
        } catch (_: InvalidPage) {
            false
        }
    }

    private suspend fun saveMeasurement(source: SourceRow, measurement: Measurement, digest: String?, received: String,
        assignLocalRevision: Boolean): Boolean {
        val metric = rows.metric(measurement.metricId.value)
        val interval = measurement.interval
        val end = interval.endExclusive
        val provenance = measurement.provenance
        requirePage(metric?.unit == measurement.unit.value)
        requirePage(when (metric?.kind) {
            ValueKind.SCALAR.name -> measurement.samples.isEmpty()
            ValueKind.SERIES.name -> measurement.value == null && measurement.samples.all {
                it.time >= interval.start && (end == null || it.time < end)
            }
            else -> false
        })
        requirePage(provenance.device?.let { rows.hasDevice(source.connectionId, it.value) } ?: true)
        val row = MeasurementRow(
            source.id, measurement.recordId, measurement.revision, measurement.metricId.value, measurement.unit.value,
            interval.start.toString(), interval.start.toEpochMilli(), interval.endExclusive?.toString(),
            interval.startOffset?.id, interval.endOffset?.id, interval.localDate?.toString(), interval.zone?.id,
            provenance.device?.value, provenance.originApp, provenance.sensor, provenance.method.value,
            measurement.value, digest, received, provenance.attribution?.toJson()?.toString(),
        )
        val samples = measurement.samples.mapIndexed { index, sample ->
            SampleRow(source.id, row.recordId, row.revision, index, sample.time.toString(), sample.value)
        }
        if (assignLocalRevision) {
            val latest = rows.latestRevision(source.id, row.recordId)
            val oldUpdated = latest?.attribution?.let { org.json.JSONObject(it).toAttribution().updated }
            if (oldUpdated != null && provenance.attribution?.updated?.let { it < oldUpdated } == true) return false
            if (latest != null && latest == row.copy(revision = latest.revision, digest = latest.digest, receivedAt = latest.receivedAt)
                && rows.samples(source.id, row.recordId, latest.revision) == samples.map { it.copy(revision = latest.revision) }) return false
            val revision = (latest?.revision ?: 0L) + 1
            rows.insert(row.copy(revision = revision))
            rows.insertSamples(samples.map { it.copy(revision = revision) })
            return latest != null
        }
        val existing = rows.revision(source.id, row.recordId, row.revision)
        if (existing != null) {
            requirePage(existing == row.copy(receivedAt = existing.receivedAt) &&
                rows.samples(source.id, row.recordId, row.revision) == samples)
            return false
        }
        rows.insert(row)
        rows.insertSamples(samples)
        return false
    }

    override suspend fun history(latestOnly: Boolean): List<HistoryItem> = database.withTransaction {
        rows.history(latestOnly).map { historyItem(it) }
    }

    suspend fun latestMeasurement(source: SourceId): Instant? =
        rows.latestMeasurementStarts(source.value).maxOfOrNull(Instant::parse)

    suspend fun recentHistory(): List<HistoryItem> = database.withTransaction {
        rows.recentHistory().map { historyItem(it) }
    }

    suspend fun measurementsBetween(sourceId: SourceId, start: Instant, end: Instant, limit: Int): List<HistoryItem> =
        database.withTransaction {
            rows.measurementsBetween(sourceId.value, start.toEpochMilli(), end.toEpochMilli(), limit).map { historyItem(it) }
        }

    /** Latest revision across the full history, projected only for the requested fields and dates. */
    suspend fun comparison(first: LocalDate, last: LocalDate, metrics: List<String>, source: SourceId? = null) =
        withContext(Dispatchers.Default) {
            require(last in first..first.plusDays(89))
            rows.comparison(first.toString(), last.toString(), metrics, source?.value).map { it.point() }
        }

    /** Stream just the selected episode. Garmin stores many sample times under one daily record. */
    suspend fun episodePulse(source: SourceId, metric: String, first: Instant, until: Instant,
                             platform: String?, accept: (Instant, Double) -> Unit) =
        withContext(Dispatchers.IO) {
            require(first < until && until <= first.plusSeconds(86400))
            val sql = """SELECT s.time, s.value, m.attribution
                FROM measurement_revisions m JOIN series_samples s USING(sourceId,recordId,revision)
                JOIN sources src ON src.id=m.sourceId
                WHERE m.sourceId=? AND src.synthetic=0 AND m.metricId=? AND m.unit='bpm'
                  AND m.startMillis BETWEEN ? AND ?
                  AND s.value IS NOT NULL AND NOT EXISTS (
                      SELECT 1 FROM measurement_revisions n WHERE n.sourceId=m.sourceId
                      AND n.recordId=m.recordId AND n.revision>m.revision)
            """
            // Google heart-rate records start at the sample. Garmin indexes the parent daily series.
            val earliest = if (platform == null) first.minusSeconds(2 * 86400) else first
            val query = androidx.sqlite.db.SimpleSQLiteQuery(sql, arrayOf<Any>(source.value, metric,
                earliest.toEpochMilli(), until.toEpochMilli()))
            database.openHelper.readableDatabase.query(query).use { row ->
                while (row.moveToNext()) {
                    coroutineContext.ensureActive()
                    val time = Instant.parse(row.getString(0))
                    if (time < first || time >= until) continue
                    if (platform != null && row.getString(2)?.let { org.json.JSONObject(it).opt("platform") } != platform) continue
                    accept(time, row.getDouble(1))
                }
            }
        }

    suspend fun measurementCatalog(): MeasurementCatalog = database.withTransaction {
        MeasurementCatalog(rows.sources().map { it.toSource() }, rows.metrics().map {
            MetricDefinition(MetricId(it.id), it.label, UnitCode(it.unit), ValueKind.valueOf(it.kind))
        })
    }

    /** Match the recorded calendar date first (e.g. the sleep wake date). Use the viewer's day for undated records. */
    suspend fun measurementDay(date: LocalDate, zone: ZoneId, sourceId: SourceId?, metricId: MetricId?,
                               summary: Boolean): MeasurementDay = database.withTransaction {
        val start = date.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val items = rows.measurementsOn(date.toString(), start, end, sourceId?.value, metricId?.value, summary)
            .map { historyItem(it) }
        val sources = rows.sources().filter { sourceId == null || it.id == sourceId.value }
            .filter { !summary || !it.synthetic }.map { it.id }.toSet()
        val metrics = rows.metrics().filter { metricId == null || it.id == metricId.value }
            .filter { !summary || it.kind == ValueKind.SCALAR.name }.map { it.id }.toSet()
        val coverage = rows.coverageOn(date.toString()).filter { it.sourceId in sources && it.metricId in metrics }.map {
            SourceDayCoverage(SourceId(it.sourceId),
                DailyCoverage(date, MetricId(it.metricId), Availability.valueOf(it.status), it.provisional))
        }
        MeasurementDay(items, coverage)
    }

    suspend fun measurementRevisions(sourceId: SourceId, recordId: String): List<HistoryItem> = database.withTransaction {
        rows.revisions(sourceId.value, recordId).map { historyItem(it) }
    }

    private suspend fun historyItem(row: MeasurementRow): HistoryItem {
        val owner = checkNotNull(rows.source(row.sourceId))
        val samples = rows.samples(row.sourceId, row.recordId, row.revision).map { Sample(Instant.parse(it.time), it.value) }
        val measurement = Measurement(row.recordId, row.revision, MetricId(row.metricId), UnitCode(row.unit),
            ObservedInterval(Instant.parse(row.start), row.endExclusive?.let(Instant::parse),
                row.startOffset?.let(ZoneOffset::of), row.endOffset?.let(ZoneOffset::of),
                row.localDate?.let(LocalDate::parse), row.zone?.let(ZoneId::of)),
            Provenance(row.device?.let(::DeviceRef), row.originApp, row.sensor, Method(row.method),
                row.attribution?.let { org.json.JSONObject(it) }?.toAttribution()),
            row.value, samples)
        return HistoryItem(owner.toSource(), rows.connection(owner.connectionId)?.state == ConnectionState.CONNECTED.name,
            measurement, row.digest, Instant.parse(row.receivedAt))
    }

    private fun SourceRow.toSource() = Source(SourceId(id), ConnectionId(connectionId), label, synthetic)

    override suspend fun inspectOriginal(digest: String): OriginalStatus =
        withContext(Dispatchers.IO) { originals.inspect(digest) }

    override suspend fun saveObservation(observation: Observation) =
        rows.upsert(ObservationRow(observation.id, observation.occurredAt.toString(), observation.note, observation.editedAt?.toString()))

    override suspend fun observations(): List<Observation> =
        rows.observations().map { Observation(it.id, Instant.parse(it.occurredAt), it.note, it.editedAt?.let(Instant::parse)) }

    override suspend fun putSetting(key: String, value: String) = rows.upsert(SettingRow(key, value))
    override suspend fun setting(key: String): String? = rows.setting(key)

    fun training(directory: File) = TrainingRepository(database, directory)

    suspend fun validateAfterUpdate(): Boolean = withContext(Dispatchers.IO) {
        val sqliteHealthy = database.openHelper.readableDatabase.query("PRAGMA quick_check(1)").use {
            it.moveToFirst() && it.getString(0) == "ok"
        }
        sqliteHealthy && rows.referencedDigests().all { originals.inspect(it) == OriginalStatus.AVAILABLE }
    }

    companion object {
        fun open(context: Context): RoomResearchRepository =
            RoomResearchRepository(ResearchDatabase.open(context), OriginalFiles(File(context.filesDir, "originals")))
    }
}

private class InvalidPage : RuntimeException()
private fun requirePage(condition: Boolean) { if (!condition) throw InvalidPage() }

/** The database refers only to complete files. An interrupted write may leave an unreferenced blob. */
internal class OriginalFiles(private val directory: File) {
    fun delete(digest: String) { File(directory, digest).delete() }

    fun read(row: OriginalRow): ByteArray? {
        if (!row.digest.matches(Regex("[0-9a-f]{64}")) || row.size !in 0..(2 * 1024 * 1024)) return null
        return try {
            File(directory, row.digest).inputStream().use { stream ->
                val bytes = ByteArray(row.size)
                java.io.DataInputStream(stream).readFully(bytes)
                bytes.takeIf { stream.read() == -1 && hash(it) == row.digest }
            }
        } catch (_: java.io.IOException) { null }
    }

    fun store(original: Original): OriginalRow {
        val digest = hash(original.bytes)
        val target = File(directory, digest)
        if (inspect(digest) != OriginalStatus.AVAILABLE) {
            Files.createDirectories(directory.toPath())
            val temporary = File.createTempFile("original-", ".tmp", directory)
            try {
                FileOutputStream(temporary).use { stream ->
                    stream.write(original.bytes)
                    stream.fd.sync()
                }
                Files.move(temporary.toPath(), target.toPath(), ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            } finally {
                temporary.delete()
            }
        }
        return OriginalRow(digest, original.mediaType, original.bytes.size)
    }

    fun inspect(digest: String): OriginalStatus {
        if (!digest.matches(Regex("[0-9a-f]{64}"))) return OriginalStatus.MISSING
        val target = File(directory, digest)
        if (!target.isFile) return OriginalStatus.MISSING
        return try {
            val hasher = MessageDigest.getInstance("SHA-256")
            target.inputStream().use { stream ->
                val buffer = ByteArray(64 * 1024)
                var count = stream.read(buffer)
                while (count >= 0) {
                    hasher.update(buffer, 0, count)
                    count = stream.read(buffer)
                }
            }
            if (hasher.digest().joinToString("") { "%02x".format(it) } == digest) OriginalStatus.AVAILABLE else OriginalStatus.CORRUPT
        } catch (_: java.io.IOException) {
            OriginalStatus.CORRUPT
        }
    }

    private fun hash(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
