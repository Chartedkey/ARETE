package io.github.chartedkey.arete.research

import io.github.chartedkey.arete.research.connectors.coros.*
import io.github.chartedkey.arete.research.connectors.garmin.*
import io.github.chartedkey.arete.research.connectors.googlehealth.*
import io.github.chartedkey.arete.research.core.*
import io.github.chartedkey.arete.research.data.RoomResearchRepository
import io.github.chartedkey.arete.research.update.ResearchUpdateEngine
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

internal enum class SyncResult { RUNNING, DONE, GAPS, STOPPED, FAILED, LIMITED, AUTH, FIT, PAGE_SAVED }

internal data class SyncStats(val pages: Long = 0, val received: Long = 0, val processed: Long = 0,
                             val rejected: Long = 0, val empty: Long = 0, val provisional: Long = 0,
                             val errors: Long = 0) {
    fun json() = JSONArray(listOf(pages, received, processed, rejected, empty, provisional, errors))
    fun text() = "Страниц $pages · получено $received · обработано $processed · отклонено $rejected" +
        "\nДней по ресурсам без данных $empty · предварительных $provisional · проблем $errors"

    companion object {
        fun read(row: JSONArray?) = if (row == null) SyncStats() else SyncStats(row.getLong(0), row.getLong(1),
            row.getLong(2), row.getLong(3), row.getLong(4), row.getLong(5), row.getLong(6))
    }
}

internal data class SyncPage(
    val first: LocalDate, val last: LocalDate, val number: Int,
    val received: Int? = null, val processed: Int? = null, val rejected: Int? = null,
) {
    fun json() = JSONObject().put("first", first.toString()).put("last", last.toString())
        .put("number", number).put("received", received).put("processed", processed).put("rejected", rejected)

    fun text() = "Запрос $first…$last · страница $number · получено ${received ?: "—"}" +
        " · обработано ${processed ?: "—"} · отклонено ${rejected ?: "—"}"

    companion object {
        fun read(row: JSONObject) = SyncPage(LocalDate.parse(row.getString("first")),
            LocalDate.parse(row.getString("last")), row.getInt("number"), row.number("received")?.toInt(),
            row.number("processed")?.toInt(), row.number("rejected")?.toInt())
    }
}

private fun JSONObject.number(key: String) = opt(key) as? Number

// Decode only closed enums, times and counters. Never render arbitrary stored strings.
internal data class SyncEvent(
    val state: SyncResult, val time: Instant = Instant.now(), val status: Int? = null,
    val bytes: Long? = null, val resource: HealthResource? = null, val stage: HealthSyncStage? = null,
    val reason: HealthReason? = null, val fit: FitDownloadStage? = null, val endpoint: GarminEndpoint? = null,
    val stats: SyncStats? = null, val page: SyncPage? = null, val trainingList: Boolean = false,
    val attempt: HealthAttempt? = null, val coros: CorosResource? = null, val gap: CorosGap? = null,
    val network: HealthNetworkIssue? = null, val corosFormat: CorosFormat? = null,
    val legacyPulse: Boolean = false,
) {
    fun json() = JSONObject().put("state", state.name).put("at", time.toString()).put("http", status)
        .put("bytes", bytes).put("resource", resource?.name).put("stage", stage?.name)
        .put("network", network?.name).put("reason", reason?.name).put("fit", fit?.name).put("endpoint", endpoint?.name).put("counts", stats?.json())
        .put("coros", coros?.name).put("gap", gap?.name).put("corosFormat", corosFormat?.name)
        .put("dailyPulse", true.takeIf { coros == CorosResource.PULSE && !legacyPulse })
        .put("page", page?.json()).put("trainingList", trainingList).put("attempt", attempt?.json())

    fun text() = listOfNotNull(time, state, if (legacyPulse) "queryAvgHeartRate" else coros?.tool, gap, corosFormat, resource?.path, endpoint, "Список тренировок Garmin".takeIf { trainingList }, stage?.label, reason, network, fit,
        status?.let { "HTTP $it" }, bytes?.let { "байт $it" }, page?.text(), stats?.text()).joinToString(" · ")

    companion object {
        fun read(row: JSONObject) = SyncEvent(SyncResult.valueOf(row.getString("state")), Instant.parse(row.getString("at")),
            (row.opt("http") as? Number)?.toInt(), (row.opt("bytes") as? Number)?.toLong(),
            (row.opt("resource") as? String)?.let(HealthResource::valueOf),
            (row.opt("stage") as? String)?.let(HealthSyncStage::valueOf),
            (row.opt("reason") as? String)?.let(HealthReason::valueOf),
            (row.opt("fit") as? String)?.let(FitDownloadStage::valueOf),
            (row.opt("endpoint") as? String)?.let(GarminEndpoint::valueOf),
            row.optJSONArray("counts")?.let(SyncStats::read), row.optJSONObject("page")?.let(SyncPage::read), row.optBoolean("trainingList"),
            row.optJSONObject("attempt")?.let(HealthAttempt::read),
            (row.opt("coros") as? String)?.let(CorosResource::valueOf),
            (row.opt("gap") as? String)?.let(CorosGap::valueOf),
            HealthNetworkIssue.entries.find { it.name == row.opt("network") },
            CorosFormat.entries.find { it.name == row.opt("corosFormat") },
            row.opt("coros") == CorosResource.PULSE.name && !row.optBoolean("dailyPulse"))
    }
}

private const val JOURNAL_LIMIT = 24
private const val PROBLEM_RESERVE = 8

internal fun journal(raw: String?): List<SyncEvent> = runCatching {
    val rows = JSONArray(raw ?: "[]")
    (maxOf(0, rows.length() - JOURNAL_LIMIT) until rows.length()).map { SyncEvent.read(rows.getJSONObject(it)) }
}.getOrDefault(emptyList())

internal fun journalKey(source: SourceId) = "diagnostics.v1.${source.value}"
internal fun statsKey(source: SourceId) = "counts.v1.${source.value}"
internal suspend fun RoomResearchRepository.stats(source: SourceId) =
    SyncStats.read(setting(statsKey(source))?.let(::JSONArray))

internal fun keepRecentEvents(events: List<SyncEvent>): List<SyncEvent> {
    val problems = events.indices.filter { index ->
        val event = events[index]
        event.state in setOf(SyncResult.FAILED, SyncResult.LIMITED, SyncResult.AUTH) ||
            event.state == SyncResult.GAPS && event.page != null
    }.takeLast(PROBLEM_RESERVE).toSet()
    val recent = events.indices.filterNot { it in problems }.takeLast(JOURNAL_LIMIT - problems.size)
    return (problems + recent).sorted().map(events::get)
}

// Read and append under the update engine write lock, including when saved with a data page.
internal suspend fun RoomResearchRepository.appendEvent(source: SourceId, event: SyncEvent): Pair<String, String> {
    val key = journalKey(source)
    val entries = keepRecentEvents(journal(setting(key)) + event)
    return key to JSONArray(entries.map { it.json() }).toString()
}

internal suspend fun ResearchUpdateEngine.rememberEvent(repo: RoomResearchRepository, source: SourceId, event: SyncEvent) {
    withContext(NonCancellable) {
        try {
            coordinatedWrite {
                val (key, value) = repo.appendEvent(source, event)
                repo.putSetting(key, value)
            }
        } catch (_: Exception) {
            // Diagnostics must not invalidate an accepted page or bypass the update lock.
        }
    }
}

internal fun Exception.result() = when {
    this is CancellationException -> SyncResult.STOPPED
    this is HealthFailure && status == 429 || this is GarminFailure && problem is SourceFailure.RateLimited -> SyncResult.LIMITED
    this is HealthFailure && status == 401 || this is GarminFailure && problem == SourceFailure.AuthorizationRequired -> SyncResult.AUTH
    else -> SyncResult.FAILED
}
