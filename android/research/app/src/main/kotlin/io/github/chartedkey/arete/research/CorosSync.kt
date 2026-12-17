package io.github.chartedkey.arete.research

import io.github.chartedkey.arete.research.connectors.coros.*
import io.github.chartedkey.arete.research.core.*
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class CorosSync(
    private val app: ResearchApplication,
    private val reader: CorosReader = app.coros,
    private val currentDay: () -> LocalDate = { LocalDate.now() },
) {
    private val mutex = Mutex()
    private val repo = app.repository
    private val updater = app.updateEngine

    suspend fun collect(connection: Connection, progress: (String) -> Unit): String = mutex.withLock {
        require(connection.provider == COROS && connection.account != null && connection.state == ConnectionState.CONNECTED)
        val source = SourceId("coros.${connection.id.value}")
        val retryKey = "${source.value}.retryAfter"
        val retry = repo.setting(retryKey)?.let(Instant::parse)
        if (retry != null && retry > Instant.now()) return@withLock "Лимит COROS. Повтор после $retry."
        val today = currentDay()
        if (today < COROS_FIRST_DAY) return@withLock "Загрузка доступна с 12.12.2026."
        val (saved, encodedStats) = repo.checkpointWithSetting(source, statsKey(source))
        val cursor = saved?.nextCursor?.split('/')
        if (cursor != null) check(cursor.size == 3 && cursor[0] == "coros1")
        val through = cursor?.let { LocalDate.parse(it[1]) } ?: today
        check(through <= today)
        val windows = corosPlan(through)
        val start = cursor?.get(2)?.toInt() ?: 0
        check(start in windows.indices)
        var stats = if (cursor == null) SyncStats() else SyncStats.read(encodedStats?.let { org.json.JSONArray(it) })
        var checkpoint = saved
        suspend fun verify() {
            if (repo.connections().singleOrNull { it.id == connection.id } != connection)
                throw CorosFailure(CorosProblem.ACCOUNT_MISMATCH)
        }
        suspend fun commit(index: Int, batch: CorosBatch, event: SyncEvent, requests: Long?) {
            val next = if (index == windows.size) null else "coros1/$through/$index"
            updater.coordinatedWrite {
                verify()
                val settings = buildMap {
                    put(statsKey(source), stats.json().toString())
                    val (key, log) = repo.appendEvent(source, event)
                    put(key, log)
                    if (requests != null && (batch.size > 0 || batch.gap == null)) {
                        put("${source.value}.lastSuccess", Instant.now().toString())
                    }
                }
                val result = repo.savePageWithSettings(source, checkpoint, batch.page.copy(nextCursor = next), settings, requests) {
                    if (batch.workouts.isNotEmpty()) app.training.importProviderSummaries(source, batch.workouts)
                }
                check(result is WriteOutcome.Accepted)
                checkpoint = result.checkpoint
            }
        }
        val blank = ResearchPage(emptyList(), emptyList(), emptyMap(), null)
        updater.coordinatedWrite {
            verify()
            repo.registerMetrics(CorosMetric.entries.map { it.definition })
        }
        if (cursor == null) commit(0, CorosBatch(blank, emptyList()), SyncEvent(SyncResult.RUNNING,
            page = SyncPage(COROS_FIRST_DAY, through, 1)), null)
        val issues = linkedMapOf<CorosResource, String>()
        for (index in start until windows.size) {
            val window = windows[index]
            val page = SyncPage(window.first, window.last, index / CorosResource.entries.size + 1)
            val resource = window.resource
            progress("${resource.label} · ${window.first}…${window.last} · ${index + 1}/${windows.size}")
            try {
                currentCoroutineContext().ensureActive()
                verify()
                val batch = try {
                    val response = reader.read(connection.id, resource.tool, window.arguments())
                    withContext(Dispatchers.Default) { decodeHistory(window, today, response) }
                } catch (failure: CorosFailure) {
                    when (failure.problem) {
                        CorosProblem.TOOL_UNAVAILABLE -> CorosBatch(blank, emptyList(), CorosGap.TOOL)
                        CorosProblem.PERMISSION -> CorosBatch(blank, emptyList(), CorosGap.DENIED)
                        CorosProblem.PROTOCOL -> if (failure.toolError) CorosBatch(blank, emptyList(), CorosGap.TOOL)
                            else throw failure
                        else -> throw failure
                    }
                }
                batch.gap?.let { gap ->
                    issues[resource] = when (gap) {
                        CorosGap.TOOL -> "запрос недоступен или отклонён"
                        CorosGap.DENIED -> "нет доступа"
                        CorosGap.LIMIT -> "достигнут лимит ответа"
                        CorosGap.INCOMPLETE -> "часть дней отсутствует"
                        CorosGap.FORMAT -> "неизвестный формат · ${batch.format ?: gap}"
                    }
                }
                val coverage = batch.page.dailyCoverage
                val rejected = if (batch.gap == CorosGap.FORMAT || batch.gap == CorosGap.LIMIT) 1 else 0
                stats = stats.copy(pages = stats.pages + 1, received = stats.received + batch.size + rejected,
                    processed = stats.processed + batch.size, rejected = stats.rejected + rejected,
                    errors = stats.errors + if (batch.gap != null) 1 else 0,
                    empty = stats.empty + coverage.filter { it.status == Availability.EMPTY && !it.provisional }.distinctBy { it.date }.size,
                    provisional = stats.provisional + coverage.filter { it.provisional }.distinctBy { it.date }.size)
                val state = when {
                    index == windows.lastIndex -> if (stats.errors > 0) SyncResult.GAPS else SyncResult.DONE
                    batch.gap != null -> SyncResult.GAPS
                    else -> SyncResult.PAGE_SAVED
                }
                val event = SyncEvent(state, coros = resource, gap = batch.gap, corosFormat = batch.format,
                    page = page.copy(received = batch.size + rejected, processed = batch.size, rejected = rejected))
                currentCoroutineContext().ensureActive()
                commit(index + 1, batch, event, 1)
            } catch (failure: Exception) {
                val state = when ((failure as? CorosFailure)?.problem) {
                    CorosProblem.RATE_LIMIT -> SyncResult.LIMITED
                    CorosProblem.AUTH_REQUIRED, CorosProblem.ACCOUNT_MISMATCH -> SyncResult.AUTH
                    else -> failure.result()
                }
                if (failure is CorosFailure && state == SyncResult.LIMITED) {
                    val until = Instant.now().plusSeconds(failure.retryAfter?.toLongOrNull() ?: 60L)
                    updater.coordinatedWrite { repo.putSetting(retryKey, until.toString()) }
                }
                updater.rememberEvent(repo, source, SyncEvent(state, coros = resource, page = page))
                throw failure
            }
        }
        val outcome = when {
            stats.errors > 0 && stats.processed == 0L -> "Записи не загружены. См. безопасный отчёт."
            stats.errors > 0 -> "Есть пропуски. Подробности в безопасном отчёте."
            stats.processed == 0L -> "За период нет записей."
            else -> "Импорт завершён."
        }
        buildString {
            append("COROS · $COROS_FIRST_DAY…$through\n$outcome\n${stats.text()}")
            for ((resource, issue) in issues) append("\n${resource.label} · $issue")
        }
    }
}
