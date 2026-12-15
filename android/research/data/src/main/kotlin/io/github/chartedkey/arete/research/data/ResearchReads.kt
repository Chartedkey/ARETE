package io.github.chartedkey.arete.research.data

import androidx.sqlite.db.SimpleSQLiteQuery
import io.github.chartedkey.arete.research.core.*
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.*
import org.json.JSONObject

data class ExportPoint(
    val record: String, val revision: Long, val current: Boolean, val metric: String, val unit: String,
    val start: String, val end: String?, val startOffset: String?, val endOffset: String?,
    val date: String?, val method: String, val app: String?, val sensor: String?,
    val attribution: OriginAttribution?, val digest: String?, val sample: String?, val value: Double?,
    val ordinal: Int?, val zone: String?, val device: String?,
)

data class CoverageRange(val metric: MetricId, val status: Availability, val provisional: Boolean,
                         val first: LocalDate, val last: LocalDate)

/** Read-only projections. Never materialize the full measurement history or issue one query per sample. */
class ResearchReads internal constructor(private val db: ResearchDatabase, private val files: OriginalFiles) {
    suspend fun metrics(source: SourceId) = db.rows().recordedMetrics(source.value).map(::MetricId)

    suspend fun points(source: SourceId, metrics: Set<MetricId>, first: LocalDate, last: LocalDate,
                       consume: (ExportPoint) -> Unit) = withContext(Dispatchers.IO) {
        if (metrics.isEmpty()) return@withContext
        val from = first.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
        val until = last.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
        val query = SimpleSQLiteQuery("""
            SELECT m.recordId,m.revision,m.metricId,m.unit,m.start,m.endExclusive,m.startOffset,m.endOffset,
                   m.localDate,m.method,m.originApp,m.sensor,m.attribution,m.digest,s.time,
                   CASE WHEN s.ordinal IS NULL THEN m.value ELSE s.value END,s.ordinal,m.zone,m.device,
                   NOT EXISTS (
                       SELECT 1 FROM measurement_revisions newer
                       WHERE newer.sourceId=m.sourceId AND newer.recordId=m.recordId AND newer.revision>m.revision
                   )
            FROM measurement_revisions m LEFT JOIN series_samples s USING(sourceId,recordId,revision)
            WHERE m.sourceId=? AND (m.localDate BETWEEN ? AND ? OR
                (m.localDate IS NULL AND m.startMillis >= ? AND m.startMillis < ?))
            ORDER BY m.recordId,m.revision,s.ordinal
        """, arrayOf<Any>(source.value, first.toString(), last.toString(), from, until))
        db.openHelper.readableDatabase.query(query).use { row ->
            while (row.moveToNext()) {
                ensureActive()
                if (MetricId(row.getString(2)) !in metrics) continue
                consume(ExportPoint(row.getString(0), row.getLong(1), row.getInt(19) != 0, row.getString(2), row.getString(3),
                    row.getString(4), row.getString(5), row.getString(6), row.getString(7), row.getString(8),
                    row.getString(9), row.getString(10), row.getString(11),
                    row.getString(12)?.let { JSONObject(it).toAttribution() }, row.getString(13), row.getString(14),
                    if (row.isNull(15)) null else row.getDouble(15), if (row.isNull(16)) null else row.getInt(16),
                    row.getString(17), row.getString(18)))
            }
        }
    }

    suspend fun cleaned(source: SourceId, digest: String): Original? = withContext(Dispatchers.IO) {
        val row = db.rows().exportOriginal(source.value, digest) ?: return@withContext null
        files.read(row)?.let { Original(digest, row.mediaType, it) }
    }

    suspend fun trainingProgress(source: SourceId) = db.training().checkpoint(source.value)?.let {
        TrainingCheckpoint(source, LocalDate.parse(it.first), LocalDate.parse(it.last), it.generation,
            it.offset, it.pageHash, it.complete, it.retryAt?.let(Instant::parse), it.settled)
    }

    suspend fun coverage(source: SourceId) = withContext(Dispatchers.IO) {
        val sql = """SELECT metricId,status,provisional,date FROM daily_coverage
            WHERE sourceId=? ORDER BY metricId,date"""
        db.openHelper.readableDatabase.query(SimpleSQLiteQuery(sql, arrayOf(source.value))).use { row ->
            buildList {
                var range: CoverageRange? = null
                while (row.moveToNext()) {
                    ensureActive()
                    val metric = MetricId(row.getString(0))
                    val status = Availability.valueOf(row.getString(1))
                    val provisional = row.getInt(2) != 0
                    val day = LocalDate.parse(row.getString(3))
                    val previous = range
                    range = if (previous != null && previous.metric == metric && previous.status == status &&
                        previous.provisional == provisional && day == previous.last.plusDays(1)) {
                        previous.copy(last = day)
                    } else {
                        if (previous != null) add(previous)
                        CoverageRange(metric, status, provisional, day, day)
                    }
                }
                range?.let(::add)
            }
        }
    }
}
