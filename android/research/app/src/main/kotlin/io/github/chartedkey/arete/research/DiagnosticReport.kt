package io.github.chartedkey.arete.research

import io.github.chartedkey.arete.research.connectors.fit.FitTrainingDecoder
import io.github.chartedkey.arete.research.connectors.garmin.GARMIN_PROVIDER
import io.github.chartedkey.arete.research.connectors.googlehealth.*
import io.github.chartedkey.arete.research.core.*
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun sourceAlias(connection: Connection, ordinal: Int): String = when (connection.provider) {
    GOOGLE_HEALTH -> "Google Health #$ordinal"
    GARMIN_PROVIDER -> "Garmin #$ordinal"
    else -> "Демо #$ordinal"
}

internal fun safeCursor(checkpoint: Checkpoint?) = when {
    checkpoint == null -> "нет"
    checkpoint.complete -> "завершено"
    else -> "ожидает продолжения · шаг ${checkpoint.page}"
}

internal fun diagnosticSource(alias: String, state: ConnectionState, checkpoint: Checkpoint?,
                              totals: SyncTotals, stats: SyncStats?, events: List<SyncEvent>) = buildString {
    appendLine("$alias · $state · курсор: ${safeCursor(checkpoint)}")
    appendLine("Всего запросов по журналу ${totals.requests}, записей ${totals.records}, исправлений ${totals.corrections}, ошибок ${totals.errors}")
    stats?.let { appendLine("Последний план · ${it.text()}") }
    for (event in events.asReversed()) appendLine(event.text())
}

internal suspend fun ResearchApplication.diagnosticReport(): String = withContext(Dispatchers.IO) {
    val repo = repository
    val known = (googleAdapter.descriptor.metrics + garminAdapter.descriptor.metrics).map { it.id }.toSet()
    val connections = repo.connections().associateBy { it.id }
    val sources = repo.measurementCatalog().sources
    buildString {
        appendLine("ARETE Research ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · ${Instant.now()}")
        appendLine("${FitTrainingDecoder().version} · Garmin/2 · Garmin Activity/1 · Google Health v4/1")
        appendLine("Google Play Services · ${googleSession.available}")
        appendLine("Garmin: счётчики записей относятся к нормализованным измерениям. Google Health: к записям API.")
        appendLine("EMPTY — нет измерений, PARTIAL — неполно, ERROR — ошибка загрузки, DENIED — отказ доступа.")
        if (sources.isEmpty()) appendLine("Нет подключений")
        for ((i, source) in sources.withIndex()) {
            val connection = connections.getValue(source.connectionId)
            val id = source.id
            appendLine()
            append(diagnosticSource(sourceAlias(connection, i + 1), connection.state, repo.checkpoint(id),
                repo.syncTotals(id), repo.setting(statsKey(id))?.let { SyncStats.read(org.json.JSONArray(it)) },
                journal(repo.setting(journalKey(id)))))
            repo.latestMeasurement(id)?.let { appendLine("Последнее измерение с подтверждённым временем · $it") }
            if (source.synthetic) continue
            if (connection.provider == GOOGLE_HEALTH) {
                appendLine(when {
                    googleSession.owner == null || connection.account != googleSession.owner -> "Нет активной сессии Google"
                    googleSession.diagnostic -> "Временная сессия · разрешения проверяются при запросе"
                    else -> "Разрешения Google · " + googleSession.scopes.joinToString { it.name }
                })
                val pending = googleSync.pendingPlan(connection.id)
                if (pending != null) appendLine("Незавершённый план · ${pending.mode} с ${pending.first}")
            } else if (connection.provider == GARMIN_PROVIDER) {
                appendLine("Доступ Garmin · ${connection.state}, разрешения ресурсов по ответам API")
            }
            repo.setting("${id.value}.lastSuccess")?.let { appendLine("Последний успех · ${Instant.parse(it)}") }
            val retry = if (connection.provider == GARMIN_PROVIDER) "garmin.personal.retryAt" else "${id.value}.retryAfter"
            repo.setting(retry)?.let(Instant::parse)?.takeIf { it > Instant.now() }?.let { appendLine("Повтор после $it") }
            repo.reports.trainingProgress(id)?.let {
                appendLine("Тренировки ${it.first}…${it.last} · позиция ${it.offset} · список завершён ${it.complete} · обработка завершена ${it.settled}")
                it.retryAt?.let { until -> appendLine("Повтор тренировок после $until") }
            }
            appendLine("Покрытие · непрерывные интервалы по статусу")
            for (row in repo.reports.coverage(id)) {
                if (row.metric !in known) continue
                val dates = if (row.first == row.last) row.first.toString() else "${row.first}…${row.last}"
                append("${row.metric.value} $dates ${row.status}")
                appendLine(if (row.provisional) " · предварительно" else "")
            }
        }
    }
}
