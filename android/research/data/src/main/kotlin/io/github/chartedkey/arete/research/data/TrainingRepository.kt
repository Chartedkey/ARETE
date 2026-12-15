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
    val localOriginals: OriginalStatus?,
)
data class TrainingStagedOriginal(val original: TrainingOriginal, val file: File)
data class DecodedTrainingOriginal(val staged: TrainingStagedOriginal, val document: TrainingDocument?)

class TrainingRepository internal constructor(private val database: ResearchDatabase, directory: File) {
    private val dao = database.training()
    private val sources = database.rows()
    private val files = TrainingFiles(directory)
    private val cleanedFiles = OriginalFiles(File(directory, "connect-json"))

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
            saveSummaries(expected.source, page)
            expected.copy(offset = Math.addExact(expected.offset, page.size), pageHash = hash,
                complete = page.size < pageSize, retryAt = null).also { dao.upsert(it.toRow()) }
        }

    suspend fun importProviderSummaries(source: SourceId, page: List<TrainingSummary>, allowDisconnected: Boolean = false) {
        database.withTransaction {
            if (!allowDisconnected) requireConnected(source)
            val pending = if (allowDisconnected) page.filter { item ->
                val latest = dao.latest(source.value, item.id, TrainingOrigin.PROVIDER_SUMMARY.name, "")
                latest?.cleanedDigest != null && latest.cleanedDigest == item.sourceRecord?.let { fingerprint(it.original.bytes) }
            } else page
            saveSummaries(source, pending)
        }
    }

    private suspend fun saveSummaries(source: SourceId, page: List<TrainingSummary>) {
        for ((id, document, sourceRecord) in page) {
            val key = TrainingKey(source, id)
            val state = dao.activity(key.source.value, key.externalId) ?: TrainingRow(
                key.source.value, id, null, null, null, "PENDING", "PENDING", "PENDING", "PENDING", null, null, null, null,
            )
            dao.upsert(state.copy(type = document.type ?: state.type, date = (document.start?.date ?: document.calendarDate)?.toString() ?: state.date,
                summary = TrainingStatus.AVAILABLE.name))
            require(sourceRecord == null || sourceRecord.data == document)
            saveVersion(key, TrainingOrigin.PROVIDER_SUMMARY, document, sourceRecord = sourceRecord)
        }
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

    suspend fun work(key: TrainingKey): TrainingWork? {
        val (work, digests, originals) = database.withTransaction {
            val row = dao.activity(key.source.value, key.externalId) ?: return@withTransaction null
            Triple(row.toWork(), row.activeDigests(), activeOriginals(key, row))
        } ?: return null
        return work.copy(localOriginals = inspectActive(digests, originals))
    }

    suspend fun localOriginalStatus(key: TrainingKey): OriginalStatus? {
        val (digests, originals) = database.withTransaction {
            val row = requireActivity(key)
            row.activeDigests() to activeOriginals(key, row)
        }
        return inspectActive(digests, originals)
    }

    private suspend fun inspectActive(digests: Set<String>, originals: List<TrainingOriginal>): OriginalStatus? {
        if (digests.isEmpty()) return null
        if (digests.size != originals.size) return OriginalStatus.CORRUPT
        return runInterruptible(Dispatchers.IO) {
            val statuses = originals.map(files::inspect)
            when {
                OriginalStatus.CORRUPT in statuses -> OriginalStatus.CORRUPT
                OriginalStatus.MISSING in statuses -> OriginalStatus.MISSING
                else -> OriginalStatus.AVAILABLE
            }
        }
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

    suspend fun details(key: TrainingKey, status: TrainingStatus, document: TrainingDocument?,
                        sourceRecord: TrainingProviderRecord? = null) = database.withTransaction {
        requireConnected(key.source)
        val row = requireActivity(key)
        require(sourceRecord == null || sourceRecord.data == document)
        if (document != null) saveVersion(key, TrainingOrigin.PROVIDER_DETAIL, document, sourceRecord = sourceRecord)
        dao.upsert(row.copy(type = document?.type ?: row.type, date = document?.start?.date?.toString() ?: row.date,
            detail = status.name))
    }

    suspend fun originalStatus(key: TrainingKey, status: TrainingStatus) = database.withTransaction {
        requireConnected(key.source)
        dao.upsert(requireActivity(key).copy(original = status.name))
    }

    suspend fun confirmNotModified(key: TrainingKey, conditionalEtag: String?): Boolean = database.withTransaction {
        requireConnected(key.source)
        val row = requireActivity(key)
        val valid = conditionalEtag != null && row.etag == conditionalEtag &&
            inspectActive(row.activeDigests(), activeOriginals(key, row)) == OriginalStatus.AVAILABLE
        if (valid) dao.upsert(row.copy(original = TrainingStatus.AVAILABLE.name, checkedDetail = latestDetail(key)))
        valid
    }

    suspend fun staging(): File = runInterruptible(Dispatchers.IO) { files.staging() }

    suspend fun unpack(download: File, stage: File): List<TrainingStagedOriginal> = runInterruptible(Dispatchers.IO) {
        files.extract(download, stage).map { (original, path) -> TrainingStagedOriginal(original, path) }
    }

    suspend fun storeOriginals(key: TrainingKey, decoded: List<DecodedTrainingOriginal>, decoder: String, etag: String?) {
        val documents = decoded.associate { it.staged.original to it.document }
        storeOriginals(key, decoded.map { it.staged }, decoder, etag) { documents[it.original] }
    }

    suspend fun storeOriginals(key: TrainingKey, staged: List<TrainingStagedOriginal>, decoder: String, etag: String?,
                               decode: suspend (TrainingStagedOriginal) -> TrainingDocument?) {
        require(staged.isNotEmpty())
        database.withTransaction {
            requireConnected(key.source)
            val row = requireActivity(key)
            var successes = 0
            for (file in staged) {
                val document = decode(file)
                runInterruptible(Dispatchers.IO) { files.publish(file.original, file.file) }
                saveVersion(key, TrainingOrigin.ORIGINAL, document, file.original, decoder)
                if (document != null) successes++
            }
            val status = processedStatus(successes, staged.size)
            dao.upsert(row.copy(original = TrainingStatus.AVAILABLE.name, processed = status.name,
                etag = etag, checkedDetail = latestDetail(key),
                activeOriginals = staged.joinToString(",") { it.original.digest }))
        }
    }

    /** Load current documents and one previous successful FIT result when needed. */
    suspend fun versions(key: TrainingKey, history: Boolean = false, includeFitData: Boolean = true): List<TrainingVersion> =
        database.withTransaction {
            val active = requireActivity(key).activeDigests()
            val rows = dao.revisions(key.source.value, key.externalId)
            val current = currentRevisions(rows, active)
            val currentRefs = current.map { it.ref() }.toSet()
            val fallback = if (current.any { it.stream == TrainingOrigin.ORIGINAL.name && it.fingerprint == NO_DOCUMENT }) {
                rows.filter { it.stream == TrainingOrigin.ORIGINAL.name && it.ref() !in currentRefs && it.fingerprint != NO_DOCUMENT }
                    .maxByOrNull { Instant.parse(it.recordedAt) }
            } else null
            val selected = if (history) rows else current + listOfNotNull(fallback)
            selected.map {
                val currentVersion = it.ref() in currentRefs
                if (!includeFitData && it.stream == TrainingOrigin.ORIGINAL.name) {
                    TrainingVersion(it.metadata(currentVersion), null)
                } else it.version(currentVersion)
            }
        }

    suspend fun revisionHistory(key: TrainingKey): List<TrainingRevision> = database.withTransaction {
        val row = requireActivity(key)
        val all = dao.revisions(key.source.value, key.externalId)
        val current = currentRevisions(all, row.activeDigests()).map { it.ref() }.toSet()
        all.sortedByDescending { Instant.parse(it.recordedAt) }.map { it.metadata(it.ref() in current) }
    }

    suspend fun readRevision(key: TrainingKey, ref: TrainingRevisionRef): TrainingVersion? = database.withTransaction {
        val active = requireActivity(key).activeDigests()
        val row = dao.revision(key.source.value, key.externalId, ref.origin.name, ref.part, ref.revision)
            ?: return@withTransaction null
        val latest = dao.latest(key.source.value, key.externalId, ref.origin.name, ref.part)
        row.version(row == latest && (ref.origin != TrainingOrigin.ORIGINAL || ref.part in active))
    }

    private fun currentRevisions(rows: List<TrainingRevisionRow>, active: Set<String>) = rows
        .filter { it.stream != TrainingOrigin.ORIGINAL.name || it.part in active }
        .distinctBy { it.stream to it.part }

    private fun TrainingRevisionRow.ref() = TrainingRevisionRef(TrainingOrigin.valueOf(stream), part, revision)

    private fun TrainingRevisionRow.metadata(current: Boolean) = TrainingRevision(ref(), original(), decoder,
        Instant.parse(recordedAt), fingerprint != NO_DOCUMENT, cleanedDigest, current)

    private suspend fun TrainingRevisionRow.version(current: Boolean): TrainingVersion {
        val chunks = dao.chunks(source, externalId, stream, part, revision)
        return TrainingVersion(metadata(current), if (chunks.isEmpty()) null else {
            runInterruptible(Dispatchers.Default) { TrainingDocumentCodec.decode(chunks) }
        })
    }

    suspend fun providerOriginal(key: TrainingKey, ref: TrainingRevisionRef): Original? = database.withTransaction {
        require(ref.origin != TrainingOrigin.ORIGINAL && ref.part.isEmpty())
        val revision = dao.revision(key.source.value, key.externalId, ref.origin.name, ref.part, ref.revision)
            ?: return@withTransaction null
        val row = revision.cleanedDigest?.let { dao.json(it) } ?: return@withTransaction null
        runInterruptible(Dispatchers.IO) {
            cleanedFiles.read(OriginalRow(row.digest, row.mediaType, row.size))?.let { Original(row.digest, row.mediaType, it) }
        }
    }

    /** Replaying a historical snapshot must not replace the current provider result. */
    suspend fun reprocessProvider(key: TrainingKey, ref: TrainingRevisionRef, record: TrainingProviderRecord): Boolean =
        database.withTransaction {
            require(ref.origin != TrainingOrigin.ORIGINAL && ref.part.isEmpty())
            val latest = dao.latest(key.source.value, key.externalId, ref.origin.name, "")
            if (latest?.ref() != ref || latest.cleanedDigest != fingerprint(record.original.bytes)) return@withTransaction false
            saveVersion(key, ref.origin, record.data, sourceRecord = record)
            val row = requireActivity(key)
            if (ref.origin == TrainingOrigin.PROVIDER_DETAIL || dao.latest(key.source.value, key.externalId,
                    TrainingOrigin.PROVIDER_DETAIL.name, "") == null) {
                dao.upsert(row.copy(type = record.data.type ?: row.type, date = record.data.start?.date?.toString() ?: row.date))
            }
            true
        }

    suspend fun originals(key: TrainingKey): List<TrainingOriginal> = database.withTransaction {
        activeOriginals(key, requireActivity(key))
    }

    private fun TrainingRow.activeDigests(): Set<String> = activeOriginals?.split(",").orEmpty().toSet()

    private suspend fun activeOriginals(key: TrainingKey, row: TrainingRow): List<TrainingOriginal> =
        if (row.activeOriginals.isNullOrEmpty()) emptyList() else {
            row.activeDigests().mapNotNull { dao.latest(key.source.value, key.externalId, TrainingOrigin.ORIGINAL.name, it)?.original() }
        }

    suspend fun staleOriginals(decoder: String): List<Pair<TrainingKey, TrainingOriginal>> =
        dao.staleOriginals(decoder).map { TrainingKey(SourceId(it.source), it.externalId) to checkNotNull(it.original()) }

    suspend fun verifiedOriginal(original: TrainingOriginal): File? = runInterruptible(Dispatchers.IO) { files.verified(original) }

    suspend fun reprocess(key: TrainingKey, decoder: String, documents: Map<TrainingOriginal, TrainingDocument?>) {
        reprocess(key, decoder, documents.keys.toList()) { documents[it] }
    }

    suspend fun reprocess(key: TrainingKey, decoder: String, targets: List<TrainingOriginal>,
                          decode: suspend (TrainingOriginal) -> TrainingDocument?): TrainingStatus =
        database.withTransaction {
            val row = requireActivity(key)
            val active = activeOriginals(key, row)
            check(targets.isNotEmpty() && active.toSet().containsAll(targets))
            for (original in targets) {
                val document = decode(original)
                saveVersion(key, TrainingOrigin.ORIGINAL, document, original, decoder)
            }
            val successful = active.count {
                dao.latest(key.source.value, key.externalId, TrainingOrigin.ORIGINAL.name, it.digest)
                    ?.let { revision -> revision.fingerprint != NO_DOCUMENT } == true
            }
            processedStatus(successful, active.size).also { dao.upsert(row.copy(processed = it.name)) }
        }

    private fun processedStatus(successes: Int, size: Int) = when (successes) {
        0 -> TrainingStatus.INVALID
        size -> TrainingStatus.AVAILABLE
        else -> TrainingStatus.PARTIAL
    }

    suspend fun validateOriginals(): Boolean {
        val referenced = dao.referencedFiles()
        val json = dao.jsonDigests()
        return runInterruptible(Dispatchers.IO) {
            referenced.all(files::valid) && json.all { cleanedFiles.inspect(it) == OriginalStatus.AVAILABLE }
        }
    }

    private suspend fun saveVersion(key: TrainingKey, origin: TrainingOrigin, document: TrainingDocument?,
                                    original: TrainingOriginal? = null, decoder: String? = null,
                                    sourceRecord: TrainingProviderRecord? = null) {
        val chunks = document?.let { runInterruptible(Dispatchers.Default) { TrainingDocumentCodec.encode(it) } }
        val hash = chunks?.let { blocks ->
            val sha = MessageDigest.getInstance("SHA-256")
            for (chunk in blocks) {
                sha.update(chunk.encodeToByteArray())
                sha.update(0)
            }
            sha.digest().hex()
        } ?: NO_DOCUMENT
        val part = original?.digest.orEmpty()
        val previous = dao.latest(key.source.value, key.externalId, origin.name, part)
        require(sourceRecord == null || (origin != TrainingOrigin.ORIGINAL && sourceRecord.original.bytes.size in 1..2 * 1024 * 1024))
        val cleanedDigest = sourceRecord?.let {
            val stored = runInterruptible(Dispatchers.IO) { cleanedFiles.store(it.original) }
            dao.insert(TrainingJsonRow(stored.digest, stored.mediaType, stored.size))
            stored.digest
        }
        val version = sourceRecord?.normalizer ?: decoder
        if (previous != null && previous.fingerprint == hash && previous.decoder == version &&
            previous.cleanedDigest == cleanedDigest) return
        val revision = (previous?.revision ?: 0) + 1
        dao.insert(TrainingRevisionRow(key.source.value, key.externalId, origin.name, part, revision, hash,
            original?.size, original?.mediaType, version, Instant.now().toString(), cleanedDigest))
        if (chunks != null) dao.insert(chunks.mapIndexed { index, chunk ->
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
            TrainingStatus.valueOf(processed), etag, checkedDetail, latestDetail(key), enrichedGeneration, null)
    }

    private fun TrainingRevisionRow.original(): TrainingOriginal? =
        originalSize?.let { TrainingOriginal(part, it, checkNotNull(mediaType)) }

    private fun TrainingCheckpointRow.toModel() = TrainingCheckpoint(SourceId(source), LocalDate.parse(first),
        LocalDate.parse(last), generation, offset, pageHash, complete, retryAt?.let(Instant::parse), settled)

    private fun TrainingCheckpoint.toRow() = TrainingCheckpointRow(source.value, first.toString(), last.toString(),
        generation, offset, pageHash, complete, retryAt?.toString(), settled)

    private fun fingerprint(text: String) = fingerprint(text.encodeToByteArray())
    private fun fingerprint(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).hex()

    private companion object { const val NO_DOCUMENT = "-" }
}
