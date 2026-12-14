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
    val value: Double?, val digest: String?, val receivedAt: String,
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
    @Upsert suspend fun upsert(row: ObservationRow)
    @Upsert suspend fun upsert(row: SettingRow)

    @Query("SELECT * FROM connections ORDER BY label, id") suspend fun connections(): List<ConnectionRow>
    @Query("SELECT * FROM connections WHERE id = :id") suspend fun connection(id: String): ConnectionRow?
    @Query("UPDATE connections SET state = 'DISCONNECTED' WHERE id = :id") suspend fun disconnect(id: String)
    @Query("UPDATE connections SET state = :state WHERE id = :id") suspend fun setConnectionState(id: String, state: String)
    @Query("SELECT * FROM sources WHERE id = :id") suspend fun source(id: String): SourceRow?
    @Query("SELECT EXISTS(SELECT 1 FROM devices WHERE connectionId = :connectionId AND ref = :ref)")
    suspend fun hasDevice(connectionId: String, ref: String): Boolean
    @Query("SELECT * FROM metrics WHERE id = :id") suspend fun metric(id: String): MetricRow?
    @Query("SELECT digest FROM measurement_revisions WHERE digest IS NOT NULL UNION SELECT digest FROM source_originals")
    suspend fun referencedDigests(): List<String>

    @Query("DELETE FROM series_samples WHERE sourceId IN (SELECT id FROM sources WHERE synthetic = 1)") suspend fun deleteDemoSamples()
    @Query("DELETE FROM measurement_revisions WHERE sourceId IN (SELECT id FROM sources WHERE synthetic = 1)") suspend fun deleteDemoMeasurements()
    @Query("DELETE FROM source_originals WHERE sourceId IN (SELECT id FROM sources WHERE synthetic = 1)") suspend fun deleteDemoOriginals()
    @Query("DELETE FROM checkpoints WHERE sourceId IN (SELECT id FROM sources WHERE synthetic = 1)") suspend fun deleteDemoCheckpoints()
    @Query("DELETE FROM metric_availability WHERE sourceId IN (SELECT id FROM sources WHERE synthetic = 1)") suspend fun deleteDemoAvailability()
    @Query("SELECT connectionId FROM sources GROUP BY connectionId HAVING MIN(synthetic) = 1") suspend fun demoConnections(): List<String>
    @Query("DELETE FROM sources WHERE synthetic = 1") suspend fun deleteDemoSources()
    @Query("DELETE FROM devices WHERE connectionId IN (:ids)") suspend fun deleteDevices(ids: List<String>)
    @Query("DELETE FROM connections WHERE id IN (:ids)") suspend fun deleteConnections(ids: List<String>)
    @Query("SELECT digest FROM original_blobs WHERE digest NOT IN (SELECT digest FROM measurement_revisions WHERE digest IS NOT NULL UNION SELECT digest FROM source_originals)")
    suspend fun unreferencedOriginals(): List<String>
    @Query("DELETE FROM original_blobs WHERE digest = :digest") suspend fun deleteOriginal(digest: String)

    @Query("SELECT * FROM original_blobs WHERE digest = :digest") suspend fun original(digest: String): OriginalRow?
    @Query("SELECT * FROM checkpoints WHERE sourceId = :sourceId") suspend fun checkpoint(sourceId: String): CheckpointRow?
    @Query("SELECT * FROM metric_availability WHERE sourceId = :sourceId") suspend fun availability(sourceId: String): List<AvailabilityRow>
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
}

@Database(
    entities = [ConnectionRow::class, SourceRow::class, DeviceRow::class, MetricRow::class, OriginalRow::class,
        MeasurementRow::class, SampleRow::class, CheckpointRow::class, AvailabilityRow::class, ObservationRow::class, SettingRow::class,
        SourceOriginalRow::class],
    version = 3,
    exportSchema = true,
)
internal abstract class ResearchDatabase : RoomDatabase() {
    abstract fun rows(): ResearchDao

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

        fun open(context: Context, name: String = "research.db"): ResearchDatabase =
            Room.databaseBuilder(context, ResearchDatabase::class.java, name).addMigrations(MIGRATION_1_2, MIGRATION_2_3).build()
    }
}
