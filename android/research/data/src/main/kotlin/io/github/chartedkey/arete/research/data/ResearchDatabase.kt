package io.github.chartedkey.arete.research.data

import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Entity(tableName = "connections")
internal data class ConnectionRow(@PrimaryKey val id: String, val provider: String, val account: String?, val label: String, val state: String)

@Entity(tableName = "sources", foreignKeys = [ForeignKey(ConnectionRow::class, ["id"], ["connectionId"])], indices = [Index("connectionId")])
internal data class SourceRow(@PrimaryKey val id: String, val connectionId: String, val label: String, val synthetic: Boolean)

@Entity(tableName = "devices", primaryKeys = ["connectionId", "ref"],
    foreignKeys = [ForeignKey(ConnectionRow::class, ["id"], ["connectionId"])])
internal data class DeviceRow(val connectionId: String, val ref: String, val model: String, val evidence: String?)

@Entity(tableName = "metrics")
internal data class MetricRow(@PrimaryKey val id: String, val label: String, val unit: String, val kind: String)

@Entity(tableName = "original_blobs")
internal data class OriginalRow(@PrimaryKey val digest: String, val mediaType: String, val size: Int)

@Entity(tableName = "source_originals", primaryKeys = ["sourceId", "digest"], foreignKeys = [
    ForeignKey(SourceRow::class, ["id"], ["sourceId"]),
    ForeignKey(OriginalRow::class, ["digest"], ["digest"]),
], indices = [Index("digest")])
internal data class SourceOriginalRow(val sourceId: String, val digest: String)

@Entity(tableName = "measurement_revisions", primaryKeys = ["sourceId", "recordId", "revision"],
    foreignKeys = [
        ForeignKey(SourceRow::class, ["id"], ["sourceId"]),
        ForeignKey(MetricRow::class, ["id"], ["metricId"]),
        ForeignKey(OriginalRow::class, ["digest"], ["digest"]),
    ], indices = [Index("metricId"), Index("digest"), Index("startMillis")])
internal data class MeasurementRow(
    val sourceId: String, val recordId: String, val revision: Long, val metricId: String, val unit: String,
    val start: String, val startMillis: Long, val endExclusive: String?,
    val startOffset: String?, val endOffset: String?, val localDate: String?, val zone: String?,
    val device: String?, val originApp: String?, val sensor: String?, val method: String,
    val value: Double?, val digest: String?, val receivedAt: String, val attribution: String? = null,
)

@Entity(tableName = "series_samples", primaryKeys = ["sourceId", "recordId", "revision", "ordinal"],
    foreignKeys = [ForeignKey(MeasurementRow::class, ["sourceId", "recordId", "revision"], ["sourceId", "recordId", "revision"])])
internal data class SampleRow(val sourceId: String, val recordId: String, val revision: Long, val ordinal: Int, val time: String, val value: Double?)

@Entity(tableName = "checkpoints", foreignKeys = [ForeignKey(SourceRow::class, ["id"], ["sourceId"])])
internal data class CheckpointRow(@PrimaryKey val sourceId: String, val page: Long, val nextCursor: String?)

@Entity(tableName = "metric_availability", primaryKeys = ["sourceId", "metricId"],
    foreignKeys = [ForeignKey(SourceRow::class, ["id"], ["sourceId"]), ForeignKey(MetricRow::class, ["id"], ["metricId"])],
    indices = [Index("metricId")])
internal data class AvailabilityRow(val sourceId: String, val metricId: String, val status: String)

@Entity(tableName = "daily_coverage", primaryKeys = ["sourceId", "date", "metricId"], foreignKeys = [
    ForeignKey(SourceRow::class, ["id"], ["sourceId"]), ForeignKey(MetricRow::class, ["id"], ["metricId"]),
], indices = [Index("metricId")])
internal data class DailyCoverageRow(val sourceId: String, val date: String, val metricId: String, val status: String,
    val provisional: Boolean)

@Entity(tableName = "sync_totals", foreignKeys = [ForeignKey(SourceRow::class, ["id"], ["sourceId"])])
internal data class SyncTotalsRow(@PrimaryKey val sourceId: String, val requests: Long, val records: Long,
    val gaps: Long, val corrections: Long, val errors: Long)

@Entity(tableName = "observations")
internal data class ObservationRow(@PrimaryKey val id: String, val occurredAt: String, val note: String, val editedAt: String?)

@Entity(tableName = "settings")
internal data class SettingRow(@PrimaryKey val key: String, val value: String)

@Dao
internal interface ResearchDao {
    @Insert suspend fun insert(row: ConnectionRow)
    @Insert suspend fun insert(row: SourceRow)
    @Insert suspend fun insert(row: DeviceRow)
    @Insert suspend fun insert(row: MetricRow)
    @Insert suspend fun insert(row: OriginalRow)
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insert(row: SourceOriginalRow)
    @Insert suspend fun insert(row: MeasurementRow)
    @Insert suspend fun insertSamples(rows: List<SampleRow>)
    @Upsert suspend fun upsert(row: CheckpointRow)
    @Upsert suspend fun upsert(rows: List<AvailabilityRow>)
    @Upsert suspend fun upsertCoverage(rows: List<DailyCoverageRow>)
    @Upsert suspend fun upsert(row: SyncTotalsRow)
    @Upsert suspend fun upsert(row: ObservationRow)
    @Upsert suspend fun upsert(row: SettingRow)

    @Query("SELECT * FROM connections ORDER BY label, id") suspend fun connections(): List<ConnectionRow>
    @Query("SELECT * FROM connections WHERE id = :id") suspend fun connection(id: String): ConnectionRow?
    @Query("UPDATE connections SET state = 'DISCONNECTED' WHERE id = :id") suspend fun disconnect(id: String)
    @Query("UPDATE connections SET state = :state WHERE id = :id") suspend fun setConnectionState(id: String, state: String)
    @Query("SELECT * FROM sources WHERE id = :id") suspend fun source(id: String): SourceRow?
    @Query("SELECT * FROM sources ORDER BY synthetic, label, id") suspend fun sources(): List<SourceRow>
    @Query("SELECT EXISTS(SELECT 1 FROM devices WHERE connectionId = :connectionId AND ref = :ref)")
    suspend fun hasDevice(connectionId: String, ref: String): Boolean
    @Query("SELECT * FROM metrics WHERE id = :id") suspend fun metric(id: String): MetricRow?
    @Query("SELECT * FROM metrics ORDER BY label, id") suspend fun metrics(): List<MetricRow>
    @Query("SELECT DISTINCT metricId FROM measurement_revisions WHERE sourceId = :source")
    suspend fun recordedMetrics(source: String): List<String>
    @Query("SELECT digest FROM measurement_revisions WHERE digest IS NOT NULL UNION SELECT digest FROM source_originals")
    suspend fun referencedDigests(): List<String>

    @Query("DELETE FROM series_samples WHERE sourceId IN (SELECT id FROM sources WHERE synthetic = 1)") suspend fun deleteDemoSamples()
    @Query("DELETE FROM measurement_revisions WHERE sourceId IN (SELECT id FROM sources WHERE synthetic = 1)") suspend fun deleteDemoMeasurements()
    @Query("DELETE FROM source_originals WHERE sourceId IN (SELECT id FROM sources WHERE synthetic = 1)") suspend fun deleteDemoOriginals()
    @Query("DELETE FROM checkpoints WHERE sourceId IN (SELECT id FROM sources WHERE synthetic = 1)") suspend fun deleteDemoCheckpoints()
    @Query("DELETE FROM metric_availability WHERE sourceId IN (SELECT id FROM sources WHERE synthetic = 1)") suspend fun deleteDemoAvailability()
    @Query("DELETE FROM daily_coverage WHERE sourceId IN (SELECT id FROM sources WHERE synthetic = 1)") suspend fun deleteDemoCoverage()
    @Query("DELETE FROM sync_totals WHERE sourceId IN (SELECT id FROM sources WHERE synthetic = 1)") suspend fun deleteDemoTotals()
    @Query("SELECT connectionId FROM sources GROUP BY connectionId HAVING MIN(synthetic) = 1") suspend fun demoConnections(): List<String>
    @Query("DELETE FROM sources WHERE synthetic = 1") suspend fun deleteDemoSources()
    @Query("DELETE FROM devices WHERE connectionId IN (:ids)") suspend fun deleteDevices(ids: List<String>)
    @Query("DELETE FROM connections WHERE id IN (:ids)") suspend fun deleteConnections(ids: List<String>)
    @Query("SELECT digest FROM original_blobs WHERE digest NOT IN (SELECT digest FROM measurement_revisions WHERE digest IS NOT NULL UNION SELECT digest FROM source_originals)")
    suspend fun unreferencedOriginals(): List<String>
    @Query("DELETE FROM original_blobs WHERE digest = :digest") suspend fun deleteOriginal(digest: String)

    @Query("SELECT * FROM original_blobs WHERE digest = :digest") suspend fun original(digest: String): OriginalRow?
    @Query("SELECT digest FROM source_originals WHERE sourceId = :sourceId ORDER BY digest") suspend fun sourceOriginals(sourceId: String): List<String>
    @Query("SELECT original_blobs.* FROM original_blobs JOIN source_originals USING(digest) WHERE sourceId = :sourceId AND digest = :digest")
    suspend fun sourceOriginal(sourceId: String, digest: String): OriginalRow?
    @Query("SELECT * FROM original_blobs WHERE digest = :digest AND EXISTS (SELECT 1 FROM measurement_revisions WHERE sourceId = :source AND digest = :digest)")
    suspend fun exportOriginal(source: String, digest: String): OriginalRow?
    @Query("SELECT * FROM checkpoints WHERE sourceId = :sourceId") suspend fun checkpoint(sourceId: String): CheckpointRow?
    @Query("SELECT * FROM metric_availability WHERE sourceId = :sourceId") suspend fun availability(sourceId: String): List<AvailabilityRow>
    @Query("SELECT * FROM daily_coverage WHERE sourceId = :sourceId AND date BETWEEN :first AND :last ORDER BY date, metricId")
    suspend fun dailyCoverage(sourceId: String, first: String, last: String): List<DailyCoverageRow>
    @Query("SELECT * FROM daily_coverage WHERE date = :date ORDER BY sourceId, metricId")
    suspend fun coverageOn(date: String): List<DailyCoverageRow>
    @Query("SELECT * FROM sync_totals WHERE sourceId = :sourceId") suspend fun syncTotals(sourceId: String): SyncTotalsRow?
    @Query("SELECT * FROM observations ORDER BY occurredAt DESC, id") suspend fun observations(): List<ObservationRow>
    @Query("SELECT value FROM settings WHERE `key` = :key") suspend fun setting(key: String): String?

    @Query("SELECT * FROM measurement_revisions WHERE sourceId = :sourceId AND recordId = :recordId AND revision = :revision")
    suspend fun revision(sourceId: String, recordId: String, revision: Long): MeasurementRow?
    @Query("SELECT * FROM measurement_revisions WHERE sourceId = :sourceId AND recordId = :recordId ORDER BY revision DESC LIMIT 1")
    suspend fun latestRevision(sourceId: String, recordId: String): MeasurementRow?
    @Query("SELECT * FROM series_samples WHERE sourceId = :sourceId AND recordId = :recordId AND revision = :revision ORDER BY ordinal")
    suspend fun samples(sourceId: String, recordId: String, revision: Long): List<SampleRow>
    @Query("""
        SELECT fact.* FROM measurement_revisions AS fact
        WHERE :latestOnly = 0 OR NOT EXISTS (
            SELECT 1 FROM measurement_revisions AS newer
            WHERE newer.sourceId = fact.sourceId AND newer.recordId = fact.recordId AND newer.revision > fact.revision
        )
        ORDER BY fact.startMillis DESC, fact.sourceId, fact.recordId, fact.revision DESC
    """)
    suspend fun history(latestOnly: Boolean): List<MeasurementRow>

    @Query("""SELECT fact.* FROM measurement_revisions fact JOIN sources s ON fact.sourceId = s.id
        JOIN connections c ON c.id = s.connectionId
        WHERE c.provider != 'google-health' AND NOT EXISTS (
          SELECT 1 FROM measurement_revisions newer WHERE newer.sourceId = fact.sourceId
          AND newer.recordId = fact.recordId AND newer.revision > fact.revision)
        ORDER BY fact.startMillis DESC""")
    suspend fun recentHistory(): List<MeasurementRow>

    @Query("""
        SELECT start FROM measurement_revisions
        WHERE sourceId = :source AND startOffset IS NOT NULL AND startMillis = (
            SELECT MAX(startMillis) FROM measurement_revisions WHERE sourceId = :source AND startOffset IS NOT NULL
        )
    """)
    suspend fun latestMeasurementStarts(source: String): List<String>

    @Query("""SELECT fact.* FROM measurement_revisions fact
        WHERE fact.sourceId = :source AND fact.startMillis >= :start AND fact.startMillis < :end
        AND fact.metricId IN ('google-health.heart-rate.beatsPerMinute', 'google-health.distance.millimeters', 'google-health.steps.count')
        AND NOT EXISTS (SELECT 1 FROM measurement_revisions newer WHERE newer.sourceId = fact.sourceId
            AND newer.recordId = fact.recordId AND newer.revision > fact.revision)
        ORDER BY fact.startMillis LIMIT :limit""")
    suspend fun measurementsBetween(source: String, start: Long, end: Long, limit: Int): List<MeasurementRow>

    @Query("""
        SELECT fact.* FROM measurement_revisions AS fact
        JOIN sources AS source ON source.id = fact.sourceId
        JOIN metrics AS metric ON metric.id = fact.metricId
        WHERE (:sourceId IS NULL OR fact.sourceId = :sourceId)
          AND (:metricId IS NULL OR fact.metricId = :metricId)
          AND (:summary = 0 OR (source.synthetic = 0 AND metric.kind = 'SCALAR'))
          AND (fact.localDate = :date OR (
              fact.localDate IS NULL AND fact.startMillis >= :startMillis AND fact.startMillis < :endMillis
          ))
          AND NOT EXISTS (
              SELECT 1 FROM measurement_revisions AS newer
              WHERE newer.sourceId = fact.sourceId AND newer.recordId = fact.recordId AND newer.revision > fact.revision
          )
        ORDER BY source.synthetic, source.label, metric.label, fact.startMillis DESC, fact.sourceId, fact.recordId
    """)
    suspend fun measurementsOn(date: String, startMillis: Long, endMillis: Long, sourceId: String?,
                               metricId: String?, summary: Boolean): List<MeasurementRow>

    @Query("""
        SELECT fact.sourceId, fact.localDate, fact.metricId, fact.unit, fact.method,
               COALESCE(fact.value, sample.value) AS value,
               fact.start, fact.endExclusive, fact.startOffset, fact.endOffset, fact.attribution, sample.time AS sampleTime
        FROM measurement_revisions fact JOIN sources s ON fact.sourceId = s.id
        LEFT JOIN series_samples sample ON sample.sourceId = fact.sourceId AND sample.recordId = fact.recordId
             AND sample.revision = fact.revision AND fact.value IS NULL
        WHERE s.synthetic = 0 AND fact.localDate BETWEEN :first AND :last
        AND (:source IS NULL OR fact.sourceId = :source)
        AND fact.metricId IN (:metrics) AND COALESCE(fact.value, sample.value) IS NOT NULL
        AND NOT EXISTS (SELECT 1 FROM measurement_revisions newer WHERE newer.sourceId = fact.sourceId
            AND newer.recordId = fact.recordId AND newer.revision > fact.revision)
        ORDER BY fact.startMillis, fact.recordId
    """)
    suspend fun comparison(first: String, last: String, metrics: List<String>, source: String?): List<ComparisonRow>

    @Query("SELECT * FROM measurement_revisions WHERE sourceId = :sourceId AND recordId = :recordId ORDER BY revision DESC")
    suspend fun revisions(sourceId: String, recordId: String): List<MeasurementRow>
}

@Database(
    entities = [ConnectionRow::class, SourceRow::class, DeviceRow::class, MetricRow::class, OriginalRow::class,
        MeasurementRow::class, SampleRow::class, CheckpointRow::class, AvailabilityRow::class, ObservationRow::class, SettingRow::class,
        SourceOriginalRow::class, DailyCoverageRow::class, SyncTotalsRow::class, PhysicalTrainingRow::class,
        TrainingRow::class, TrainingRevisionRow::class, TrainingChunkRow::class, TrainingCheckpointRow::class, TrainingJsonRow::class],
    version = 7,
    exportSchema = true,
)
internal abstract class ResearchDatabase : RoomDatabase() {
    abstract fun rows(): ResearchDao
    abstract fun training(): TrainingDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE observations ADD COLUMN editedAt TEXT")
            }
        }
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `source_originals` (`sourceId` TEXT NOT NULL, `digest` TEXT NOT NULL, PRIMARY KEY(`sourceId`, `digest`), FOREIGN KEY(`sourceId`) REFERENCES `sources`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION, FOREIGN KEY(`digest`) REFERENCES `original_blobs`(`digest`) ON UPDATE NO ACTION ON DELETE NO ACTION)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_source_originals_digest` ON `source_originals` (`digest`)")
            }
        }
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `daily_coverage` (`sourceId` TEXT NOT NULL, `date` TEXT NOT NULL, `metricId` TEXT NOT NULL, `status` TEXT NOT NULL, `provisional` INTEGER NOT NULL, PRIMARY KEY(`sourceId`, `date`, `metricId`), FOREIGN KEY(`sourceId`) REFERENCES `sources`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION, FOREIGN KEY(`metricId`) REFERENCES `metrics`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_daily_coverage_metricId` ON `daily_coverage` (`metricId`)")
                db.execSQL("CREATE TABLE IF NOT EXISTS `sync_totals` (`sourceId` TEXT NOT NULL, `requests` INTEGER NOT NULL, `records` INTEGER NOT NULL, `gaps` INTEGER NOT NULL, `corrections` INTEGER NOT NULL, `errors` INTEGER NOT NULL, PRIMARY KEY(`sourceId`), FOREIGN KEY(`sourceId`) REFERENCES `sources`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION)")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) = createTrainingTables(db)
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) = addTrainingJson(db)
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE measurement_revisions ADD COLUMN attribution TEXT")
            }
        }

        fun open(context: Context, name: String = "research.db"): ResearchDatabase =
            Room.databaseBuilder(context, ResearchDatabase::class.java, name).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7).build()
    }
}
