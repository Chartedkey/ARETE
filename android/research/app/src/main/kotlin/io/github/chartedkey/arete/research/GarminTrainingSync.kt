package io.github.chartedkey.arete.research

import io.github.chartedkey.arete.research.connectors.fit.FitTrainingDecoder
import io.github.chartedkey.arete.research.connectors.garmin.*
import io.github.chartedkey.arete.research.core.*
import io.github.chartedkey.arete.research.data.*
import io.github.chartedkey.arete.research.update.ResearchUpdateEngine
import kotlinx.coroutines.Dispatchers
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
                    val result = garmin.trainingPage(connection, first, last, checkpoint.offset)
                    val page = when (result) {
                        is GarminTrainingResult.Data -> result.value
                        is GarminTrainingResult.Interrupted -> throw GarminFailure(result.failure)
                        is GarminTrainingResult.Unavailable -> {
                            return@exclusive "Список тренировок · ${trainingStatus(result.status)}. Позиция сохранена."
                        }
                        GarminTrainingResult.NotModified -> throw GarminFailure(SourceFailure.Transport)
                    }
                    // Do not advance on a server that ignored pagination. Existing records stay readable.
                    checkpoint = updater.coordinatedWrite { training.savePage(checkpoint, page, GARMIN_ACTIVITY_PAGE_SIZE) }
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
        val stage = training.staging()
        try {
            val download = File(stage, "download")
            var result = garmin.trainingFile(connection, key.externalId, download, TRAINING_DOWNLOAD_LIMIT, request.etag)
            if (result == GarminTrainingResult.NotModified && request.etag != null) {
                val stillPresent = updater.coordinatedWrite { training.confirmNotModified(key, request.etag) }
                if (stillPresent) return
                result = garmin.trainingFile(connection, key.externalId, download, TRAINING_DOWNLOAD_LIMIT, null)
            }
            when (result) {
                is GarminTrainingResult.Data -> {
                    val staged = training.unpack(download, stage)
                    updater.coordinatedWrite {
                        training.storeOriginals(key, staged, decoder.version, result.value.etag) { decode(it.file) }
                    }
                }
                GarminTrainingResult.NotModified -> updateOriginalStatus(key, TrainingStatus.INVALID)
                is GarminTrainingResult.Unavailable -> updateOriginalStatus(key, result.status)
                is GarminTrainingResult.Interrupted -> throw GarminFailure(result.failure)
            }
        } catch (_: TrainingFileException) {
            updateOriginalStatus(key, TrainingStatus.INVALID)
        } catch (_: java.util.zip.ZipException) {
            updateOriginalStatus(key, TrainingStatus.INVALID)
        } catch (_: IOException) {
            updateOriginalStatus(key, TrainingStatus.ERROR)
        } catch (failure: GarminFailure) {
            if (failure.problem == SourceFailure.Transport) updateOriginalStatus(key, TrainingStatus.ERROR)
            throw failure
        } finally {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { stage.deleteRecursively() }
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
