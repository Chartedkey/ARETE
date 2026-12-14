package io.github.chartedkey.arete.research.data

import androidx.room.*
import androidx.sqlite.db.SupportSQLiteDatabase

@Entity(tableName = "physical_training")
internal data class PhysicalTrainingRow(@PrimaryKey val id: String)

@Entity(tableName = "training_activity", primaryKeys = ["source", "externalId"], foreignKeys = [
    ForeignKey(SourceRow::class, ["id"], ["source"]),
    ForeignKey(PhysicalTrainingRow::class, ["id"], ["physicalId"]),
], indices = [Index("physicalId"), Index("date")])
internal data class TrainingRow(
    val source: String, val externalId: String, val physicalId: String?, val type: String?, val date: String?,
    val summary: String, val detail: String, val original: String, val processed: String,
    val etag: String?, val checkedDetail: Long?, val activeOriginals: String?, val enrichedGeneration: String?,
)

@Entity(tableName = "training_json")
internal data class TrainingJsonRow(@PrimaryKey val digest: String, val mediaType: String, val size: Int)

@Entity(tableName = "training_revision", primaryKeys = ["source", "externalId", "stream", "part", "revision"],
    foreignKeys = [
        ForeignKey(TrainingRow::class, ["source", "externalId"], ["source", "externalId"]),
        ForeignKey(TrainingJsonRow::class, ["digest"], ["cleanedDigest"]),
    ], indices = [Index("cleanedDigest")])
internal data class TrainingRevisionRow(
    val source: String, val externalId: String, val stream: String, val part: String, val revision: Long,
    val fingerprint: String, val originalSize: Long?, val mediaType: String?, val decoder: String?, val recordedAt: String,
    val cleanedDigest: String?,
)

@Entity(tableName = "training_chunk", primaryKeys = ["source", "externalId", "stream", "part", "revision", "ordinal"],
    foreignKeys = [ForeignKey(TrainingRevisionRow::class, ["source", "externalId", "stream", "part", "revision"],
        ["source", "externalId", "stream", "part", "revision"])])
internal data class TrainingChunkRow(
    val source: String, val externalId: String, val stream: String, val part: String, val revision: Long,
    val ordinal: Int, val json: String,
)

@Entity(tableName = "training_checkpoint", foreignKeys = [ForeignKey(SourceRow::class, ["id"], ["source"])])
internal data class TrainingCheckpointRow(
    @PrimaryKey val source: String, val first: String, val last: String, val generation: String,
    val offset: Int, val pageHash: String?, val complete: Boolean, val retryAt: String?, val settled: Boolean,
)

@Dao
internal interface TrainingDao {
    @Query("SELECT * FROM training_activity WHERE source = :source AND externalId = :id")
    suspend fun activity(source: String, id: String): TrainingRow?
    @Query("SELECT * FROM training_activity ORDER BY date DESC, source, externalId")
    suspend fun activities(): List<TrainingRow>
    @Query("""SELECT * FROM training_activity WHERE source = :source AND (date BETWEEN :first AND :last OR date IS NULL)
        AND summary = 'AVAILABLE' ORDER BY date DESC, externalId""")
    suspend fun period(source: String, first: String, last: String): List<TrainingRow>
    @Upsert suspend fun upsert(activity: TrainingRow)
    @Query("SELECT * FROM training_checkpoint WHERE source = :source")
    suspend fun checkpoint(source: String): TrainingCheckpointRow?
    @Upsert suspend fun upsert(checkpoint: TrainingCheckpointRow)
    @Query("""SELECT * FROM training_revision WHERE source = :source AND externalId = :id
        AND stream = :stream AND part = :part ORDER BY revision DESC LIMIT 1""")
    suspend fun latest(source: String, id: String, stream: String, part: String): TrainingRevisionRow?
    @Query("""SELECT * FROM training_revision WHERE source = :source AND externalId = :id
        ORDER BY stream, part, revision DESC""")
    suspend fun revisions(source: String, id: String): List<TrainingRevisionRow>
    @Query("""SELECT json FROM training_chunk WHERE source = :source AND externalId = :id AND stream = :stream
        AND part = :part AND revision = :revision ORDER BY ordinal""")
    suspend fun chunks(source: String, id: String, stream: String, part: String, revision: Long): List<String>
    @Query("""SELECT * FROM training_revision WHERE source = :source AND externalId = :id
        AND stream = :stream AND part = :part AND revision = :revision""")
    suspend fun revision(source: String, id: String, stream: String, part: String, revision: Long): TrainingRevisionRow?
    @Query("SELECT * FROM training_json WHERE digest = :digest")
    suspend fun json(digest: String): TrainingJsonRow?
    @Query("SELECT digest FROM training_json")
    suspend fun jsonDigests(): List<String>
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insert(original: TrainingJsonRow)
    @Query("""SELECT r.* FROM training_activity a JOIN training_revision r
        ON a.source = r.source AND a.externalId = r.externalId
        WHERE r.stream = 'ORIGINAL' AND r.originalSize IS NOT NULL
        AND instr(',' || a.activeOriginals || ',', ',' || r.part || ',') > 0
        AND (r.decoder IS NULL OR r.decoder != :decoder)
        AND NOT EXISTS (SELECT 1 FROM training_revision newer
            WHERE newer.source = r.source AND newer.externalId = r.externalId
            AND newer.stream = r.stream AND newer.part = r.part AND newer.revision > r.revision)
        ORDER BY a.date DESC, r.source, r.externalId, r.part""")
    suspend fun staleOriginals(decoder: String): List<TrainingRevisionRow>
    @Query("SELECT DISTINCT part FROM training_revision WHERE originalSize IS NOT NULL")
    suspend fun referencedFiles(): List<String>
    @Insert suspend fun insert(revision: TrainingRevisionRow)
    @Insert suspend fun insert(chunks: List<TrainingChunkRow>)
}

internal fun createTrainingTables(db: SupportSQLiteDatabase) {
    db.execSQL("CREATE TABLE IF NOT EXISTS physical_training (id TEXT NOT NULL PRIMARY KEY)")
    db.execSQL("""CREATE TABLE IF NOT EXISTS training_activity (
        source TEXT NOT NULL, externalId TEXT NOT NULL, physicalId TEXT, type TEXT, date TEXT,
        summary TEXT NOT NULL, detail TEXT NOT NULL, original TEXT NOT NULL, processed TEXT NOT NULL,
        etag TEXT, checkedDetail INTEGER, activeOriginals TEXT, enrichedGeneration TEXT, PRIMARY KEY(source, externalId),
        FOREIGN KEY(source) REFERENCES sources(id) ON UPDATE NO ACTION ON DELETE NO ACTION,
        FOREIGN KEY(physicalId) REFERENCES physical_training(id) ON UPDATE NO ACTION ON DELETE NO ACTION)""")
    db.execSQL("CREATE INDEX IF NOT EXISTS index_training_activity_physicalId ON training_activity(physicalId)")
    db.execSQL("CREATE INDEX IF NOT EXISTS index_training_activity_date ON training_activity(date)")
    db.execSQL("""CREATE TABLE IF NOT EXISTS training_revision (
        source TEXT NOT NULL, externalId TEXT NOT NULL, stream TEXT NOT NULL, part TEXT NOT NULL, revision INTEGER NOT NULL,
        fingerprint TEXT NOT NULL, originalSize INTEGER, mediaType TEXT, decoder TEXT, recordedAt TEXT NOT NULL,
        PRIMARY KEY(source, externalId, stream, part, revision),
        FOREIGN KEY(source, externalId) REFERENCES training_activity(source, externalId) ON UPDATE NO ACTION ON DELETE NO ACTION)""")
    db.execSQL("""CREATE TABLE IF NOT EXISTS training_chunk (
        source TEXT NOT NULL, externalId TEXT NOT NULL, stream TEXT NOT NULL, part TEXT NOT NULL, revision INTEGER NOT NULL,
        ordinal INTEGER NOT NULL, json TEXT NOT NULL, PRIMARY KEY(source, externalId, stream, part, revision, ordinal),
        FOREIGN KEY(source, externalId, stream, part, revision) REFERENCES
        training_revision(source, externalId, stream, part, revision) ON UPDATE NO ACTION ON DELETE NO ACTION)""")
    db.execSQL("""CREATE TABLE IF NOT EXISTS training_checkpoint (
        source TEXT NOT NULL PRIMARY KEY, first TEXT NOT NULL, last TEXT NOT NULL, generation TEXT NOT NULL,
        offset INTEGER NOT NULL, pageHash TEXT, complete INTEGER NOT NULL, retryAt TEXT, settled INTEGER NOT NULL,
        FOREIGN KEY(source) REFERENCES sources(id) ON UPDATE NO ACTION ON DELETE NO ACTION)""")
}

internal fun addTrainingJson(db: SupportSQLiteDatabase) {
    db.execSQL("CREATE TABLE IF NOT EXISTS training_json (digest TEXT NOT NULL PRIMARY KEY, mediaType TEXT NOT NULL, size INTEGER NOT NULL)")
    db.execSQL("ALTER TABLE training_revision ADD COLUMN cleanedDigest TEXT REFERENCES training_json(digest) ON UPDATE NO ACTION ON DELETE NO ACTION")
    db.execSQL("CREATE INDEX IF NOT EXISTS index_training_revision_cleanedDigest ON training_revision(cleanedDigest)")
}
