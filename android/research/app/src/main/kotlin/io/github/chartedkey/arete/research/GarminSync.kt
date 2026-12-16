package io.github.chartedkey.arete.research

import io.github.chartedkey.arete.research.connectors.garmin.*
import io.github.chartedkey.arete.research.core.*
import io.github.chartedkey.arete.research.data.RoomResearchRepository
import io.github.chartedkey.arete.research.update.ResearchUpdateEngine
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

internal data class GarminStatus(val start: LocalDate?, val lastSuccess: Instant?, val retryAt: Instant?,
    val resumeMode: GarminSyncMode?, val totals: SyncTotals, val metrics: List<MetricId>)
internal class GarminSyncBusy : IllegalStateException()
internal data class GarminCoverageReport(val first: LocalDate, val last: LocalDate,
    val metrics: Map<MetricId, Map<Availability, Int>>)
internal data class GarminProgress(val date: LocalDate, val completed: Long, val total: Long)
private const val REQUESTS_PER_RUN = 210

private data class GarminPosition(val planPage: Long?, val index: Int) {
    fun encode(): String = if (planPage == null) "garmin2/$index" else "garmin3/$planPage/$index"

    companion object {
        fun decode(cursor: String?): GarminPosition? {
            val parts = cursor?.split('/') ?: return null
            val index = parts.last().toIntOrNull()?.takeIf { it >= 0 } ?: return null
            return when {
                parts.size == 2 && parts[0] == "garmin2" -> GarminPosition(null, index)
                parts.size == 3 && parts[0] == "garmin3" ->
                    parts[1].toLongOrNull()?.takeIf { it > 0 }?.let { GarminPosition(it, index) }
                else -> null
            }
        }
    }
}

internal class GarminSync(
    private val repository: RoomResearchRepository,
    private val adapter: GarminAdapter,
    private val updater: ResearchUpdateEngine,
    private val now: () -> Instant = Instant::now,
    private val fetchPage: suspend (Connection, GarminRequest, LocalDate) -> PageResult = adapter::fetch,
) {
    private fun key(id: ConnectionId, suffix: String) = "garmin.${id.value}.$suffix"
    private fun source(id: ConnectionId) = SourceId("garmin.${id.value}")

    private val lock = Mutex()

    suspend fun <T> exclusive(run: suspend () -> T): T {
        if (!lock.tryLock()) throw GarminSyncBusy()
        try { return run() } finally { lock.unlock() }
    }

    suspend fun status(id: ConnectionId): GarminStatus {
        val (checkpoint, encodedPlan) = repository.checkpointWithSetting(source(id), key(id, "plan"))
        return GarminStatus(
            repository.setting(key(id, "start"))?.let(LocalDate::parse),
            repository.setting(key(id, "lastSuccess"))?.let(Instant::parse),
            retryAt(),
            GarminPosition.decode(checkpoint?.nextCursor)?.let { GarminPlan.restore(encodedPlan)?.mode },
            repository.syncTotals(source(id)),
            repository.reports.metrics(source(id)),
        )
    }

    suspend fun coverage(id: ConnectionId, first: LocalDate, last: LocalDate): GarminCoverageReport {
        require(first in GarminCursor.earliest..last && last <= LocalDate.now())
        val source = source(id)
        val rows = repository.dailyCoverage(source, first, last)
        val (checkpoint, encoded) = repository.checkpointWithSetting(source, key(id, "plan"))
        val position = GarminPosition.decode(checkpoint?.nextCursor)
        return withContext(Dispatchers.Default) {
            val pending = if (position == null) emptyList() else GarminPlan.restore(encoded)?.requests.orEmpty().drop(position.index)
            GarminCoverageReport(first, last, summarizeGarminCoverage(first, last, rows, pending))
        }
    }

    suspend fun connect(existing: Connection?, key: String, start: LocalDate): Connection = exclusive {
        val today = LocalDate.now()
        require(start in GarminCursor.earliest..today)
        enforceRateLimit()
        val id = existing?.id ?: ConnectionId(UUID.randomUUID().toString())
        try {
            adapter.authorize(id, key)
        } catch (failure: GarminFailure) {
            val issue = failure.problem
            if (issue is SourceFailure.RateLimited) saveRateLimit(issue)
            throw failure
        }
        val connection = existing?.copy(state = ConnectionState.CONNECTED)
            ?: Connection(id, GARMIN_PROVIDER, null, "Garmin · ${id.value.take(5)}", ConnectionState.CONNECTED)
        try {
            updater.coordinatedWrite {
                if (existing == null) {
                    repository.register(connection, Source(source(id), id, connection.label, false), emptyList(), adapter.descriptor.metrics)
                } else {
                    repository.setConnectionState(id, ConnectionState.CONNECTED)
                }
                repository.putSetting(key(id, "start"), start.toString())
            }
        } catch (failure: Exception) {
            if (existing == null) withContext(NonCancellable) {
                // A failed new registration must not leave a key for an unreachable connection.
                if (repository.connections().none { it.id == id }) adapter.forget(id)
            }
            throw failure
        }
        connection
    }

    suspend fun disconnect(connection: Connection) = exclusive {
        updater.coordinatedWrite {
            adapter.forget(connection.id)
            repository.disconnect(connection.id)
        }
    }

    suspend fun pending(id: ConnectionId): GarminPlan? {
        val (checkpoint, encoded) = repository.checkpointWithSetting(source(id), key(id, "plan"))
        if (checkpoint?.complete != false) return null
        checkNotNull(GarminPosition.decode(checkpoint.nextCursor))
        return checkNotNull(GarminPlan.restore(encoded))
    }

    suspend fun collect(
        connection: Connection,
        start: LocalDate,
        mode: GarminSyncMode = GarminSyncMode.INCREMENTAL,
        scheduledEnd: LocalDate? = null,
        progress: (GarminProgress) -> Unit,
    ): String = exclusive {
        val source = source(connection.id)
        try {
            val message = collectExclusive(connection, start, mode, scheduledEnd, progress)
            val state = when {
                repository.checkpoint(source)?.complete == false -> SyncResult.RUNNING
                repository.setting(key(connection.id, "partial")) == "true" -> SyncResult.GAPS
                else -> SyncResult.DONE
            }
            updater.rememberEvent(repository, source, SyncEvent(state, stats = repository.stats(source)))
            message
        } catch (failure: Exception) {
            updater.rememberEvent(repository, source, SyncEvent(failure.result()))
            throw failure
        }
    }

    private suspend fun collectExclusive(
        connection: Connection,
        start: LocalDate,
        mode: GarminSyncMode,
        scheduledEnd: LocalDate?,
        progress: (GarminProgress) -> Unit,
    ): String {
        val id = connection.id
        val sourceId = source(id)
        val today = LocalDate.now()
        require(start in GarminCursor.earliest..today)
        enforceRateLimit()
        val (currentCheckpoint, encodedPlan) = repository.checkpointWithSetting(sourceId, key(id, "plan"))
        var checkpoint = currentCheckpoint
        val storedPosition = GarminPosition.decode(checkpoint?.nextCursor)
        val storedPlan = storedPosition?.let { GarminPlan.restore(encodedPlan) }
        val resume = storedPlan != null && storedPlan.first == start && storedPlan.mode == mode
        if (scheduledEnd != null) {
            require(scheduledEnd in start..today)
            check(currentCheckpoint?.complete != false || (resume && storedPlan?.last == scheduledEnd))
        }
        val plan = if (resume) checkNotNull(storedPlan) else if (scheduledEnd != null) {
            // Re-read just this bounded slice, including dates previously AVAILABLE or EMPTY.
            GarminPlan.create(start, scheduledEnd, GarminSyncMode.INCREMENTAL, emptyList())
        } else {
            val coverage = repository.dailyCoverage(sourceId, start, today)
            withContext(Dispatchers.Default) { GarminPlan.create(start, today, mode, coverage) }
        }
        val requests = withContext(Dispatchers.Default) { plan.requests }
        // The starting checkpoint page is unique within this source, even when both plans start at index zero.
        val position = if (resume) checkNotNull(storedPosition) else GarminPosition((checkpoint?.page ?: 0) + 1, 0)
        var stats = if (resume) repository.stats(sourceId) else SyncStats()
        if (!resume) {
            checkpoint = updater.coordinatedWrite {
                val nextCursor = if (requests.isEmpty()) null else position.encode()
                repository.savePageWithSettings(sourceId, checkpoint, ResearchPage(emptyList(), emptyList(), emptyMap(), nextCursor),
                    buildMap {
                        if (scheduledEnd == null) put(key(id, "start"), start.toString())
                        put(key(id, "partial"), "false")
                        put(key(id, "plan"), plan.encode())
                        put(statsKey(sourceId), stats.json().toString())
                    }).accepted()
            }
        }
        if (requests.isEmpty()) return "За выбранный период пропусков для догрузки нет."
        val initial = position.index
        check(initial in requests.indices)
        var partial = repository.setting(key(id, "partial")) == "true"
        val resourcePages = requests.subList(0, initial).groupingBy { it.endpoint }.eachCount().toMutableMap()
        for (pageIndex in initial until minOf(initial + REQUESTS_PER_RUN, requests.size)) {
            val request = requests[pageIndex]
            val number = (resourcePages[request.endpoint] ?: 0) + 1
            resourcePages[request.endpoint] = number
            val requestPage = SyncPage(request.first, request.last, number)
            progress(GarminProgress(request.last, pageIndex.toLong(), requests.size.toLong()))
            val before = adapter.requestCount(id)
            var committed = false
            var cancelled = false
            var httpStatus: Int? = null
            try {
                when (val result = fetchPage(connection, request, LocalDate.now())) {
                    is PageResult.Failed -> {
                        when (val failure = result.failure) {
                            SourceFailure.AuthorizationRequired -> updater.coordinatedWrite {
                                repository.setConnectionState(id, ConnectionState.AUTH_REQUIRED)
                            }
                            is SourceFailure.RateLimited -> saveRateLimit(failure)
                            else -> Unit
                        }
                        throw GarminFailure(result.failure)
                    }
                    is PageResult.Received -> {
                        httpStatus = result.httpStatus
                        val page = result.page
                        val error = page.dailyCoverage.any { it.status == Availability.ERROR || it.status == Availability.DENIED }
                        partial = partial || error
                        val done = pageIndex == requests.lastIndex
                        val next = if (done) null else position.copy(index = pageIndex + 1).encode()
                        val count = page.measurements.size
                        stats = stats.copy(pages = stats.pages + 1, received = stats.received + count,
                            processed = stats.processed + count, errors = stats.errors + if (error) 1 else 0,
                            empty = stats.empty + page.dailyCoverage.count { it.status == Availability.EMPTY && !it.provisional },
                            provisional = stats.provisional + page.dailyCoverage.count { it.provisional })
                        val event = SyncEvent(if (error) SyncResult.GAPS else SyncResult.PAGE_SAVED,
                            endpoint = request.endpoint, status = httpStatus, page = if (error) requestPage else
                                requestPage.copy(received = count, processed = count, rejected = 0))
                        val settings = buildMap {
                            put(statsKey(sourceId), stats.json().toString())
                            put(key(id, "partial"), partial.toString())
                            if (!error && page.dailyCoverage.any { it.status in setOf(Availability.AVAILABLE, Availability.PARTIAL, Availability.EMPTY) }) {
                                put(key(id, "lastSuccess"), now().toString())
                            }
                        }
                        val attempts = adapter.requestCount(id) - before
                        updater.coordinatedWrite {
                            // Persist a received page and its checkpoint together, even if cancellation arrives here.
                            withContext(NonCancellable) {
                                checkpoint = repository.savePageWithSettings(sourceId, checkpoint, page.copy(nextCursor = next),
                                    settings + repository.appendEvent(sourceId, event), requests = attempts).accepted()
                                committed = true
                            }
                        }
                        if (done) return if (partial) "Часть запросов завершилась ошибкой или была отклонена. Подробности в покрытии."
                            else "Синхронизация завершена."
                    }
                }
            } catch (failure: Exception) {
                cancelled = failure is CancellationException
                if (!committed) updater.rememberEvent(repository, sourceId, SyncEvent(failure.result(),
                    endpoint = request.endpoint, status = httpStatus, page = requestPage))
                throw failure
            } finally {
                if (!committed) withContext(NonCancellable) {
                    val attempts = adapter.requestCount(id) - before
                    if (attempts > 0) {
                        // Pause at this request; failed attempts have no authority over the day's coverage.
                        runCatching { updater.coordinatedWrite {
                            repository.recordSyncAttempts(sourceId, attempts, if (cancelled) 0 else 1)
                        } }
                    }
                }
            }
        }
        return "Часть истории сохранена. Продолжите выбранный режим, чтобы загрузить оставшийся период."
    }

    private suspend fun retryAt(): Instant? =
        repository.setting("garmin.personal.retryAt")?.let(Instant::parse)?.takeIf { it > now() }

    suspend fun enforceRateLimit() {
        retryAt()?.let { throw GarminFailure(SourceFailure.RateLimited(it.epochSecond)) }
    }

    suspend fun saveRateLimit(failure: SourceFailure.RateLimited) {
        val now = now()
        val retry = failure.retryAtEpochSeconds?.let(Instant::ofEpochSecond)?.takeIf { it > now } ?: now.plusSeconds(60)
        updater.coordinatedWrite { repository.putSetting("garmin.personal.retryAt", retry.toString()) }
    }

    private fun WriteOutcome.accepted(): Checkpoint = (this as? WriteOutcome.Accepted)?.checkpoint
        ?: throw GarminFailure(SourceFailure.Transport)
}
