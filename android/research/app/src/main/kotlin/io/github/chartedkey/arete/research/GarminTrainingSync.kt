package io.github.chartedkey.arete.research

import io.github.chartedkey.arete.research.connectors.fit.FitTrainingDecoder
import io.github.chartedkey.arete.research.connectors.garmin.*
import io.github.chartedkey.arete.research.core.*
import io.github.chartedkey.arete.research.data.*
import io.github.chartedkey.arete.research.update.ResearchUpdateEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.LocalDate

internal class GarminTrainingSync(
    private val research: RoomResearchRepository,
    private val training: TrainingRepository,
    private val garmin: GarminAdapter,
    private val garminSync: GarminSync,
    private val updater: ResearchUpdateEngine,
    private val decoder: FitTrainingDecoder = FitTrainingDecoder(),
) {
    private val lastFitAttempts = MutableStateFlow<Map<TrainingKey, FitDownloadDiagnostic>>(emptyMap())
    val fitAttempts = lastFitAttempts.asStateFlow()

    suspend fun collect(connection: Connection, first: LocalDate, last: LocalDate, progress: (String) -> Unit): String =
        garminSync.exclusive {
            val source = SourceId("garmin.${connection.id.value}")
            check(connection.state == ConnectionState.CONNECTED && connection.provider == GARMIN_PROVIDER)
            garminSync.enforceRateLimit()
            var checkpoint = updater.coordinatedWrite { training.begin(source, first, last) }
            checkpoint.retryAt?.takeIf { it > Instant.now() }?.let {
                throw GarminFailure(SourceFailure.RateLimited(it.epochSecond))
            }
            try {
                var pages = 0
                while (!checkpoint.complete && pages < PAGE_BUDGET) {
                    progress("Получение списка · ${checkpoint.offset}")
                    val requestPage = SyncPage(first, last, checkpoint.offset / GARMIN_ACTIVITY_PAGE_SIZE + 1)
                    suspend fun record(state: SyncResult, page: SyncPage = requestPage) {
                        updater.rememberEvent(research, source, SyncEvent(state, trainingList = true, page = page))
                    }
                    try {
                        val page = when (val result = garmin.trainingPage(connection, first, last, checkpoint.offset)) {
                            is GarminTrainingResult.Data -> result.value
                            is GarminTrainingResult.Interrupted -> throw GarminFailure(result.failure)
                            is GarminTrainingResult.Unavailable -> {
                                record(SyncResult.GAPS)
                                return@exclusive "Список тренировок · ${trainingStatus(result.status)}. Позиция сохранена."
                            }
                            GarminTrainingResult.NotModified -> throw GarminFailure(SourceFailure.Transport)
                        }
                        // Do not advance on a server that ignored pagination. Existing records stay readable.
                        checkpoint = updater.coordinatedWrite { training.savePage(checkpoint, page, GARMIN_ACTIVITY_PAGE_SIZE) }
                        record(SyncResult.PAGE_SAVED, requestPage.copy(received = page.size, processed = page.size, rejected = 0))
                    } catch (failure: Exception) {
                        record(failure.result())
                        throw failure
                    }
                    pages++
                }
                val pending = training.work(source, first, last).filter { it.enrichedGeneration != checkpoint.generation }
                for ((index, work) in pending.take(ENRICHMENT_BUDGET).withIndex()) {
                    progress("Подробности и оригиналы · ${index + 1} / ${pending.size}")
                    enrich(connection, work.key, force = false)
                    updater.coordinatedWrite { training.markEnriched(checkpoint, work.key) }
                }
                if (!checkpoint.complete || pending.size > ENRICHMENT_BUDGET) {
                    return@exclusive "Промежуточные данные сохранены. Повторите синхронизацию, чтобы продолжить."
                }
                updater.coordinatedWrite { training.finish(checkpoint) }
                if (training.work(source, first, last).any {
                    it.detail != TrainingStatus.AVAILABLE ||
                        it.original != TrainingStatus.AVAILABLE || it.processed != TrainingStatus.AVAILABLE
                }) "История сохранена. Есть тренировки с неполными данными." else "История тренировок обновлена."
            } catch (failure: GarminFailure) {
                recordInterruption(connection, failure, checkpoint)
                throw failure
            }
        }

    suspend fun retry(connection: Connection, key: TrainingKey, force: Boolean): String = garminSync.exclusive {
        check(key.source == SourceId("garmin.${connection.id.value}"))
        garminSync.enforceRateLimit()
        try {
            enrich(connection, key, force)
            val work = checkNotNull(training.work(key))
            "Подробности · ${trainingStatus(work.detail)}. Оригинал · ${trainingStatus(work.original)}."
        } catch (failure: GarminFailure) {
            recordInterruption(connection, failure, null)
            throw failure
        }
    }

    suspend fun replay(key: TrainingKey): String = garminSync.exclusive {
        val originals = training.originals(key)
        if (originals.isEmpty()) return@exclusive "Пока нет сохранённых оригиналов."
        val result = updater.coordinatedWrite {
            training.reprocess(key, decoder.version, originals) { original ->
                training.verifiedOriginal(original)?.let { file -> decode(file) }
            }
        }
        if (result == TrainingStatus.AVAILABLE) "Оригиналы обработаны локально."
        else "Часть оригиналов не удалось обработать. Предыдущие данные сохранены."
    }

    suspend fun replayStale(progress: (String) -> Unit): String = garminSync.exclusive {
        val pending = training.staleOriginals(decoder.version)
        if (pending.isEmpty()) return@exclusive "Актуальные FIT уже обработаны этой версией."
        var success = 0
        var unavailable = 0
        var failed = 0
        for ((index, target) in pending.withIndex()) {
            currentCoroutineContext().ensureActive()
            progress("Локальная обработка FIT · ${index + 1} / ${pending.size}")
            val (key, original) = target
            val file = training.verifiedOriginal(original)
            if (file == null) {
                unavailable++
                continue
            }
            val document = decode(file)
            // Each committed revision is a checkpoint. Stopping leaves the unfinished files eligible.
            updater.coordinatedWrite { training.reprocess(key, decoder.version, mapOf(original to document)) }
            if (document != null) success++ else failed++
        }
        "Обработано FIT · $success. Недоступные файлы · $unavailable. Ошибки декодирования · $failed."
    }

    suspend fun replayProvider(key: TrainingKey): String = garminSync.exclusive {
        val originals = training.revisionHistory(key).filter {
            it.current && it.ref.origin != TrainingOrigin.ORIGINAL && it.cleanedOriginalDigest != null
        }
        if (originals.isEmpty()) return@exclusive "Нет сохранённых очищенных ответов Garmin."
        var processed = 0
        for (revision in originals) {
            val original = training.providerOriginal(key, revision.ref) ?: continue
            val record = try {
                replayGarminTrainingOriginal(original, revision.ref.origin)
            } catch (_: org.json.JSONException) {
                continue
            } catch (_: IllegalArgumentException) {
                continue
            }
            if (updater.coordinatedWrite { training.reprocessProvider(key, revision.ref, record) }) processed++
        }
        "Локально обработано ответов Garmin · $processed из ${originals.size}."
    }

    private suspend fun enrich(connection: Connection, key: TrainingKey, force: Boolean) {
        try {
            when (val detail = garmin.trainingDetail(connection, key.externalId)) {
                is GarminTrainingResult.Data -> updater.coordinatedWrite {
                    training.details(key, TrainingStatus.AVAILABLE, detail.value.data, detail.value)
                }
                is GarminTrainingResult.Unavailable -> updater.coordinatedWrite {
                    training.details(key, detail.status, null)
                }
                is GarminTrainingResult.Interrupted -> throw GarminFailure(detail.failure)
                GarminTrainingResult.NotModified -> Unit
            }
        } catch (failure: GarminFailure) {
            // HTTP errors are resource-specific. A network outage or a shared limit pauses new requests.
            if (failure.problem == SourceFailure.Transport) updater.coordinatedWrite {
                training.details(key, TrainingStatus.ERROR, null)
            }
            throw failure
        }
        val state = checkNotNull(training.work(key))
        val request = fitDownloadRequest(state, force) ?: return
        downloadFit(connection, key, request)
    }

    private suspend fun downloadFit(connection: Connection, key: TrainingKey, request: FitDownloadRequest) {
        var stage: File? = null
        var attempt = FitDownloadDiagnostic(FitDownloadStage.STORAGE)
        fun diagnostic(value: FitDownloadDiagnostic) { attempt = value }
        fun phase(value: FitDownloadStage) { attempt = attempt.copy(stage = value) }
        try {
            val directory = training.staging()
            stage = directory
            val download = File(directory, "download")
            phase(FitDownloadStage.REQUEST)
            var result = garmin.trainingFile(connection, key.externalId, download, TRAINING_DOWNLOAD_LIMIT,
                request.etag, ::diagnostic)
            if (result == GarminTrainingResult.NotModified && request.etag != null) {
                val stillPresent = updater.coordinatedWrite { training.confirmNotModified(key, request.etag) }
                if (stillPresent) return
                phase(FitDownloadStage.REQUEST)
                result = garmin.trainingFile(connection, key.externalId, download, TRAINING_DOWNLOAD_LIMIT,
                    null, ::diagnostic)
            }
            when (result) {
                is GarminTrainingResult.Data -> {
                    phase(FitDownloadStage.ARCHIVE)
                    val staged = training.unpack(download, directory)
                    var decoded = 0
                    phase(FitDownloadStage.STORAGE)
                    updater.coordinatedWrite {
                        training.storeOriginals(key, staged, decoder.version, result.value.etag) {
                            phase(FitDownloadStage.DECODER)
                            val document = decode(it.file)
                            if (document != null) decoded++
                            phase(FitDownloadStage.STORAGE)
                            document
                        }
                    }
                    phase(if (decoded == staged.size) FitDownloadStage.COMPLETE else FitDownloadStage.DECODER)
                }
                GarminTrainingResult.NotModified -> {
                    phase(FitDownloadStage.HTTP)
                    updateOriginalStatus(key, TrainingStatus.INVALID)
                }
                is GarminTrainingResult.Unavailable -> updateOriginalStatus(key, result.status)
                is GarminTrainingResult.Interrupted -> throw GarminFailure(result.failure)
            }
        } catch (_: TrainingStorageException) {
            phase(FitDownloadStage.STORAGE)
            updateOriginalStatus(key, TrainingStatus.ERROR)
        } catch (_: TrainingFileException) {
            updateOriginalStatus(key, TrainingStatus.INVALID)
        } catch (_: java.util.zip.ZipException) {
            updateOriginalStatus(key, TrainingStatus.INVALID)
        } catch (_: IOException) {
            updateOriginalStatus(key, TrainingStatus.ERROR)
        } catch (failure: GarminFailure) {
            if (failure.problem == SourceFailure.Transport) updateOriginalStatus(key, TrainingStatus.ERROR)
            throw failure
        } catch (cancelled: CancellationException) {
            phase(FitDownloadStage.CANCELLED)
            throw cancelled
        } finally {
            updater.rememberEvent(research, key.source, SyncEvent(SyncResult.FIT, status = attempt.status,
                bytes = attempt.receivedBytes, fit = attempt.stage))
            lastFitAttempts.update { previous ->
                val updated = (previous - key) + (key to attempt)
                if (updated.size > 200) updated - updated.keys.first() else updated
            }
            withContext(NonCancellable + Dispatchers.IO) { stage?.deleteRecursively() }
        }
    }

    private suspend fun decode(file: File): TrainingDocument? =
        runInterruptible(Dispatchers.IO) { decoder.decode(file) }

    private suspend fun updateOriginalStatus(key: TrainingKey, status: TrainingStatus) =
        updater.coordinatedWrite { training.originalStatus(key, status) }

    private suspend fun recordInterruption(connection: Connection, failure: GarminFailure, checkpoint: TrainingCheckpoint?) {
        when (val problem = failure.problem) {
            SourceFailure.AuthorizationRequired -> updater.coordinatedWrite {
                research.setConnectionState(connection.id, ConnectionState.AUTH_REQUIRED)
            }
            is SourceFailure.RateLimited -> {
                garminSync.saveRateLimit(problem)
                if (checkpoint != null) {
                    val retry = research.setting("garmin.personal.retryAt")?.let(Instant::parse) ?: Instant.now().plusSeconds(60)
                    updater.coordinatedWrite { training.retryAfter(checkpoint, retry) }
                }
            }
            else -> Unit
        }
    }

    private companion object {
        const val PAGE_BUDGET = 50
        const val ENRICHMENT_BUDGET = 100
    }
}

internal data class FitDownloadRequest(val etag: String?)

internal fun fitDownloadRequest(work: TrainingWork, force: Boolean): FitDownloadRequest? = when {
    force || work.localOriginals != OriginalStatus.AVAILABLE -> FitDownloadRequest(null)
    work.etag != null && work.detailRevision != work.lastCheckedDetail -> FitDownloadRequest(work.etag)
    else -> null
}

internal fun trainingStatus(status: TrainingStatus) = when (status) {
    TrainingStatus.PENDING -> "ожидает загрузки"
    TrainingStatus.AVAILABLE -> "доступно"
    TrainingStatus.PARTIAL -> "частично"
    TrainingStatus.MISSING -> "отсутствует у источника"
    TrainingStatus.DENIED -> "доступ запрещён"
    TrainingStatus.ERROR -> "ошибка запроса или записи"
    TrainingStatus.INVALID -> "формат повреждён или не поддерживается"
}
