package io.github.chartedkey.arete.research

import io.github.chartedkey.arete.research.core.Checkpoint
import java.time.Instant
import java.time.LocalDate
import org.json.JSONObject

/** A rejected attempt must not relabel an earlier plan or its counters. */
internal data class HealthAttempt(val period: HealthPeriod, val started: Instant) {
    fun json() = JSONObject().put("mode", period.mode.name).put("first", period.first.toString())
        .put("last", period.last.toString()).put("started", started.toString())

    companion object {
        fun read(row: JSONObject) = HealthAttempt(HealthPeriod(LocalDate.parse(row.getString("first")),
            LocalDate.parse(row.getString("last")), HealthSyncMode.valueOf(row.getString("mode"))),
            Instant.parse(row.getString("started")))
    }
}

private fun Iterable<LocalDate>.intervals(): String {
    val dates = sorted()
    if (dates.isEmpty()) return "нет"
    val ranges = mutableListOf<String>()
    var first = dates.first()
    var last = first
    fun finish() { ranges += if (first == last) first.toString() else "$first…$last" }
    for (date in dates.drop(1)) {
        if (date != last.plusDays(1)) {
            finish()
            first = date
        }
        last = date
    }
    finish()
    return ranges.joinToString()
}

internal fun HealthPlan.report(position: HealthPosition, checkpoint: Checkpoint?, latest: SyncEvent?): String = buildString {
    // Historical coverage and the rolling page journal can both include other operations.
    // Only the prefix committed with this plan's position counts, including empty responses.
    require(position.index in 0..windows.size)
    val processed = mutableSetOf<LocalDate>()
    val pending = mutableSetOf<LocalDate>()
    windows.forEachIndexed { index, window ->
        val days = if (index < position.index) processed else pending
        days.addAll(healthDays(window.first, window.endExclusive))
    }
    val outside = healthDays(first, last.plusDays(1)).filter { it !in processed && it !in pending }.toList()
    val complete = position.index == windows.size && checkpoint?.complete == true
    val interruption = latest?.takeIf { it.attempt == null && it.state in setOf(
        SyncResult.STOPPED, SyncResult.FAILED, SyncResult.AUTH, SyncResult.LIMITED) }
    val status = when {
        !complete -> interruption?.state?.name ?: "PENDING"
        position.hasGaps -> "GAPS"
        else -> "DONE"
    }
    appendLine("Режим последнего плана · $mode")
    appendLine("Запрошено · $first…$last")
    appendLine("Обработано по всем окнам дня · ${(processed - pending).intervals()}")
    appendLine("Не обработано полностью · ${(pending + outside).intervals()}")
    appendLine("Остались окна · ${pending.intervals()}")
    appendLine("Вне плана режима · ${outside.intervals()}")
    appendLine("Закрыто окон · ${position.index}/${windows.size}")
    appendLine("Начало плана · ${startedAt ?: "—"}")
    appendLine("Завершение плана · ${position.finishedAt?.takeIf { complete } ?: "—"}")
    if (!complete && interruption != null) appendLine("Прерывание · ${interruption.time}")
    appendLine("Статус плана · $status")
}

internal fun healthPlanReport(checkpoint: Checkpoint?, json: String?, saved: String?, latest: SyncEvent?): String = buildString {
    latest?.attempt?.let { attempt ->
        val period = attempt.period
        appendLine("Последняя попытка до запуска плана · ${period.mode} · ${period.first}…${period.last}")
        appendLine("Начало · ${attempt.started} · конец · ${latest.time} · ${latest.state}")
        appendLine("Обработано окон · 0 · необработанные дни · ${period.first}…${period.last}")
    }
    if (json == null) return@buildString
    val report = runCatching {
        val plan = HealthPlan.decode(JSONObject(json))
        plan.report(HealthPosition.decode(JSONObject(checkNotNull(saved))), checkpoint, latest)
    }.getOrElse { "Состояние плана недоступно\n" }
    append(report)
}
