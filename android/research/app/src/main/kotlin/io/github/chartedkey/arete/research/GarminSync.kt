package io.github.chartedkey.arete.research

import io.github.chartedkey.arete.research.connectors.garmin.*
import io.github.chartedkey.arete.research.core.*
import io.github.chartedkey.arete.research.data.RoomResearchRepository
import io.github.chartedkey.arete.research.update.ResearchUpdateEngine
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal data class GarminStatus(val start: LocalDate?, val lastSuccess: Instant?, val retryAt: Instant?, val inProgress: Boolean)
internal data class GarminProgress(val date: LocalDate, val completed: Long, val total: Long)
private const val REQUESTS_PER_RUN = 210

internal class GarminSync(
    private val repository: RoomResearchRepository,
    private val adapter: GarminAdapter,
    private val updater: ResearchUpdateEngine,
) {
    private fun key(id: ConnectionId, suffix: String) = "garmin.${id.value}.$suffix"
    private fun source(id: ConnectionId) = SourceId("garmin.${id.value}")

    suspend fun status(id: ConnectionId) = GarminStatus(
        repository.setting(key(id, "start"))?.let(LocalDate::parse),
        repository.setting(key(id, "lastSuccess"))?.let(Instant::parse),
        retryAt(),
        GarminCursor.decode(repository.checkpoint(source(id))?.nextCursor) != null,
    )

    suspend fun connect(existing: Connection?, key: String, start: LocalDate): Connection {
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
        return connection
    }

    suspend fun disconnect(connection: Connection) {
        updater.coordinatedWrite {
            adapter.forget(connection.id)
            repository.disconnect(connection.id)
        }
    }

    suspend fun collect(
        connection: Connection,
        start: LocalDate,
        progress: (GarminProgress) -> Unit,
    ): String {
        val id = connection.id
        val sourceId = source(id)
        val today = LocalDate.now()
        require(start in GarminCursor.earliest..today)
        enforceRateLimit()
        var checkpoint = repository.checkpoint(sourceId)
        var cursor = GarminCursor.decode(checkpoint?.nextCursor)
        if (cursor?.start != start) {
            val first = GarminCursor.start(start, today)
            checkpoint = updater.coordinatedWrite {
                repository.savePageWithSettings(sourceId, checkpoint, ResearchPage(emptyList(), emptyList(), emptyMap(), first.encode()),
                    mapOf(key(id, "start") to start.toString(), key(id, "partial") to "false", key(id, "didRead") to "false")).accepted()
            }
            cursor = first
        }
        var partial = repository.setting(key(id, "partial")) == "true"
        var didRead = repository.setting(key(id, "didRead")) == "true"
        repeat(REQUESTS_PER_RUN) {
            val position = checkNotNull(cursor)
            progress(GarminProgress(position.date, position.completedRequests, position.totalRequests))
            when (val result = adapter.read(connection, position.encode())) {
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
                    val page = result.page
                    partial = partial || page.availability.values.any { it == Availability.ERROR || it == Availability.DENIED }
                    didRead = didRead || page.originals.isNotEmpty() || page.availability.values.all { it == Availability.EMPTY }
                    checkpoint = updater.coordinatedWrite {
                        val settings = buildMap {
                            put(key(id, "partial"), partial.toString())
                            put(key(id, "didRead"), didRead.toString())
                            if (page.nextCursor == null && didRead && !partial) put(key(id, "lastSuccess"), Instant.now().toString())
                        }
                        repository.savePageWithSettings(sourceId, checkpoint, page, settings).accepted()
                    }
                    cursor = GarminCursor.decode(checkpoint?.nextCursor)
                    if (cursor == null) return when {
                        partial -> "Часть запросов завершилась ошибкой или была отклонена. Повторите синхронизацию за тот же период."
                        else -> "Синхронизация завершена."
                    }
                }
            }
        }
        return "Часть истории сохранена. Нажмите «Продолжить синхронизацию», чтобы загрузить оставшийся период."
    }

    private suspend fun retryAt(): Instant? =
        repository.setting("garmin.personal.retryAt")?.let(Instant::parse)?.takeIf { it > Instant.now() }

    private suspend fun enforceRateLimit() {
        retryAt()?.let { throw GarminFailure(SourceFailure.RateLimited(it.epochSecond)) }
    }

    private suspend fun saveRateLimit(failure: SourceFailure.RateLimited) {
        val now = Instant.now()
        val retry = failure.retryAtEpochSeconds?.let(Instant::ofEpochSecond)?.takeIf { it > now } ?: now.plusSeconds(60)
        updater.coordinatedWrite { repository.putSetting("garmin.personal.retryAt", retry.toString()) }
    }

    private fun WriteOutcome.accepted(): Checkpoint = (this as? WriteOutcome.Accepted)?.checkpoint
        ?: throw GarminFailure(SourceFailure.Transport)
}
