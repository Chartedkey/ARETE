package io.github.chartedkey.arete.research.data

import androidx.room.withTransaction
import io.github.chartedkey.arete.research.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

data class TrainingCheckpoint(
    val source: SourceId, val first: LocalDate, val last: LocalDate, val generation: String,
    val offset: Int = 0, val pageHash: String? = null, val complete: Boolean = false, val retryAt: Instant? = null,
    val settled: Boolean = false,
)
data class TrainingWork(
    val key: TrainingKey, val detail: TrainingStatus, val original: TrainingStatus, val processed: TrainingStatus,
    val etag: String?, val lastCheckedDetail: Long?, val detailRevision: Long?, val enrichedGeneration: String?,
    val hasOriginals: Boolean,
)
data class TrainingStagedOriginal(val original: TrainingOriginal, val file: File)
data class DecodedTrainingOriginal(val staged: TrainingStagedOriginal, val document: TrainingDocument?)

class TrainingRepository internal constructor(private val database: ResearchDatabase, directory: File) {
    private val dao = database.training()
    private val sources = database.rows()
    private val files = TrainingFiles(directory)

    suspend fun begin(source: SourceId, first: LocalDate, last: LocalDate): TrainingCheckpoint = database.withTransaction {
        require(first <= last)
        requireConnected(source)
        val saved = dao.checkpoint(source.value)?.toModel()
        if (saved != null && !saved.settled && saved.first == first && saved.last == last) return@withTransaction saved
        TrainingCheckpoint(source, first, last, UUID.randomUUID().toString(), retryAt = saved?.retryAt).also {
            dao.upsert(it.toRow())
        }
    }

    suspend fun savePage(expected: TrainingCheckpoint, page: List<TrainingSummary>, pageSize: Int): TrainingCheckpoint =
        database.withTransaction {
            requireConnected(expected.source)
            check(dao.checkpoint(expected.source.value)?.toModel() == expected && !expected.complete)
            val hash = if (page.isEmpty()) null else fingerprint(page.map { it.id }.sorted().joinToString("\n"))
            check(page.size <= pageSize && (hash == null || hash != expected.pageHash))
            for ((id, document) in page) {
                val key = TrainingKey(expected.source, id)
                val state = dao.activity(key.source.value, key.externalId) ?: TrainingRow(
                    key.source.value, id, null, null, null, "PENDING", "PENDING", "PENDING", "PENDING", null, null, null, null,
                )
                dao.upsert(state.copy(type = document.type ?: state.type, date = document.start?.date?.toString() ?: state.date,
                    summary = TrainingStatus.AVAILABLE.name))
                saveVersion(key, TrainingOrigin.PROVIDER_SUMMARY, document)
            }
            expected.copy(offset = Math.addExact(expected.offset, page.size), pageHash = hash,
                complete = page.size < pageSize, retryAt = null).also { dao.upsert(it.toRow()) }
        }

    suspend fun finish(checkpoint: TrainingCheckpoint) = database.withTransaction {
        requireConnected(checkpoint.source)
        check(dao.checkpoint(checkpoint.source.value)?.toModel() == checkpoint && checkpoint.complete)
        dao.upsert(checkpoint.copy(settled = true, retryAt = null).toRow())
    }

    suspend fun markEnriched(checkpoint: TrainingCheckpoint, key: TrainingKey) = database.withTransaction {
        requireConnected(key.source)
        check(dao.checkpoint(key.source.value)?.toModel() == checkpoint)
        dao.upsert(requireActivity(key).copy(enrichedGeneration = checkpoint.generation))
    }

    suspend fun retryAfter(checkpoint: TrainingCheckpoint, retryAt: Instant) = database.withTransaction {
        requireConnected(checkpoint.source)
        check(dao.checkpoint(checkpoint.source.value)?.toModel() == checkpoint)
        dao.upsert(checkpoint.copy(retryAt = retryAt).toRow())
    }

    suspend fun work(source: SourceId, first: LocalDate, last: LocalDate): List<TrainingWork> = database.withTransaction {
        dao.period(source.value, first.toString(), last.toString()).map { it.toWork() }
    }

    suspend fun work(key: TrainingKey): TrainingWork? = database.withTransaction {
        dao.activity(key.source.value, key.externalId)?.toWork()
    }

    suspend fun entries(): List<TrainingEntry> = database.withTransaction {
        dao.activities().mapNotNull { row ->
            val owner = sources.source(row.source) ?: return@mapNotNull null
            val connection = sources.connection(owner.connectionId) ?: return@mapNotNull null
            TrainingEntry(TrainingKey(SourceId(row.source), row.externalId), ProviderId(connection.provider),
                Source(SourceId(owner.id), ConnectionId(owner.connectionId), owner.label, owner.synthetic),
                row.physicalId?.let(::PhysicalTraining), row.type, row.date?.let(LocalDate::parse),
                TrainingStatus.valueOf(row.summary), TrainingStatus.valueOf(row.detail),
                TrainingStatus.valueOf(row.original), TrainingStatus.valueOf(row.processed))
        }
    }

    suspend fun details(key: TrainingKey, status: TrainingStatus, document: TrainingDocument?) = database.withTransaction {
        requireConnected(key.source)
        val row = requireActivity(key)
        if (document != null) saveVersion(key, TrainingOrigin.PROVIDER_DETAIL, document)
        dao.upsert(row.copy(type = document?.type ?: row.type, date = document?.start?.date?.toString() ?: row.date,
            detail = status.name))
    }

    suspend fun originalStatus(key: TrainingKey, status: TrainingStatus, notModified: Boolean = false) =
        database.withTransaction {
            requireConnected(key.source)
            val row = requireActivity(key)
            dao.upsert(row.copy(original = status.name, checkedDetail =
                if (notModified) latestDetail(key) else row.checkedDetail))
        }

    suspend fun staging(): File = runInterruptible(Dispatchers.IO) { files.staging() }

    suspend fun unpack(download: File, stage: File): List<TrainingStagedOriginal> = runInterruptible(Dispatchers.IO) {
        files.extract(download, stage).map { (original, path) -> TrainingStagedOriginal(original, path) }
    }

    suspend fun storeOriginals(key: TrainingKey, decoded: List<DecodedTrainingOriginal>, decoder: String, etag: String?) {
        require(decoded.isNotEmpty())
        database.withTransaction {
            requireConnected(key.source)
            val row = requireActivity(key)
            runInterruptible(Dispatchers.IO) { decoded.forEach { files.publish(it.staged.original, it.staged.file) } }
            for ((staged, document) in decoded) {
                saveVersion(key, TrainingOrigin.ORIGINAL, document, staged.original, decoder)
            }
            val status = when (decoded.count { it.document != null }) {
                0 -> TrainingStatus.INVALID
                decoded.size -> TrainingStatus.AVAILABLE
                else -> TrainingStatus.PARTIAL
            }
            dao.upsert(row.copy(original = TrainingStatus.AVAILABLE.name, processed = status.name,
                etag = etag, checkedDetail = latestDetail(key),
                activeOriginals = decoded.joinToString(",") { it.staged.original.digest }))
        }
    }

    /** Fetch only current documents by default. Previous revisions remain addressable. */
    suspend fun versions(key: TrainingKey, history: Boolean = false): List<TrainingVersion> =
        database.withTransaction {
            val rows = dao.revisions(key.source.value, key.externalId)
            val active = dao.activity(key.source.value, key.externalId)?.activeOriginals?.split(",").orEmpty().toSet()
            val selected = if (history) rows else rows.filter { it.originalSize == null || it.part in active }
                .groupBy { it.stream to it.part }.values.map { revisions ->
                // Keep showing the last successful decode, even if a later decoder could not read the file.
                revisions.firstOrNull { it.fingerprint != NO_DOCUMENT } ?: revisions.first()
            }
            selected.map {
                val json = dao.chunks(it.source, it.externalId, it.stream, it.part, it.revision)
                TrainingVersion(TrainingOrigin.valueOf(it.stream), it.revision, it.original(), it.decoder,
                    Instant.parse(it.recordedAt), if (json.isEmpty()) null else TrainingDocumentCodec.decode(json.joinToString("")))
            }
        }

    suspend fun originals(key: TrainingKey): List<TrainingOriginal> = database.withTransaction {
        val active = requireActivity(key).activeOriginals?.split(",").orEmpty().toSet()
        dao.revisions(key.source.value, key.externalId).filter { it.part in active }
            .mapNotNull { it.original() }.distinctBy { it.digest }
    }

    suspend fun verifiedOriginal(original: TrainingOriginal): File? = runInterruptible(Dispatchers.IO) { files.verified(original) }

    suspend fun reprocess(key: TrainingKey, decoder: String, documents: Map<TrainingOriginal, TrainingDocument?>) =
        database.withTransaction {
            val row = requireActivity(key)
            val known = originals(key).toSet()
            check(documents.isNotEmpty() && known.containsAll(documents.keys))
            for ((original, document) in documents) saveVersion(key, TrainingOrigin.ORIGINAL, document, original, decoder)
            val processed = when {
                documents.values.all { it != null } -> TrainingStatus.AVAILABLE
                documents.values.all { it == null } -> TrainingStatus.INVALID
                else -> TrainingStatus.PARTIAL
            }
            dao.upsert(row.copy(processed = processed.name))
        }

    suspend fun validateOriginals(): Boolean = run {
        val referenced = dao.referencedFiles()
        runInterruptible(Dispatchers.IO) { referenced.all(files::valid) }
    }

    private suspend fun saveVersion(key: TrainingKey, origin: TrainingOrigin, document: TrainingDocument?,
                                    original: TrainingOriginal? = null, decoder: String? = null) {
        val json = document?.let(TrainingDocumentCodec::encode)
        val hash = json?.let(::fingerprint) ?: NO_DOCUMENT
        val part = original?.digest.orEmpty()
        val previous = dao.latest(key.source.value, key.externalId, origin.name, part)
        if (previous != null && previous.fingerprint == hash && previous.decoder == decoder) return
        val revision = (previous?.revision ?: 0) + 1
        dao.insert(TrainingRevisionRow(key.source.value, key.externalId, origin.name, part, revision, hash,
            original?.size, original?.mediaType, decoder, Instant.now().toString()))
        if (json != null) dao.insert(json.chunked(32_768).mapIndexed { index, chunk ->
            TrainingChunkRow(key.source.value, key.externalId, origin.name, part, revision, index, chunk)
        })
    }

    private suspend fun requireConnected(source: SourceId) {
        val owner = checkNotNull(sources.source(source.value))
        check(!owner.synthetic && sources.connection(owner.connectionId)?.state == ConnectionState.CONNECTED.name)
    }

    private suspend fun requireActivity(key: TrainingKey) = checkNotNull(dao.activity(key.source.value, key.externalId))
    private suspend fun latestDetail(key: TrainingKey) =
        dao.latest(key.source.value, key.externalId, TrainingOrigin.PROVIDER_DETAIL.name, "")?.revision
    private suspend fun TrainingRow.toWork(): TrainingWork {
        val key = TrainingKey(SourceId(source), externalId)
        return TrainingWork(key, TrainingStatus.valueOf(detail), TrainingStatus.valueOf(original),
            TrainingStatus.valueOf(processed), etag, checkedDetail, latestDetail(key), enrichedGeneration, !activeOriginals.isNullOrEmpty())
    }

    private fun TrainingRevisionRow.original(): TrainingOriginal? =
        originalSize?.let { TrainingOriginal(part, it, checkNotNull(mediaType)) }

    private fun TrainingCheckpointRow.toModel() = TrainingCheckpoint(SourceId(source), LocalDate.parse(first),
        LocalDate.parse(last), generation, offset, pageHash, complete, retryAt?.let(Instant::parse), settled)

    private fun TrainingCheckpoint.toRow() = TrainingCheckpointRow(source.value, first.toString(), last.toString(),
        generation, offset, pageHash, complete, retryAt?.toString(), settled)

    private fun fingerprint(text: String) = MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray()).hex()

    private companion object { const val NO_DOCUMENT = "-" }
}
