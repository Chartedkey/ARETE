package io.github.chartedkey.arete.research

import io.github.chartedkey.arete.research.connectors.garmin.*
import io.github.chartedkey.arete.research.connectors.googlehealth.*
import io.github.chartedkey.arete.research.core.*
import io.github.chartedkey.arete.research.data.RoomResearchRepository
import io.github.chartedkey.arete.research.update.ResearchUpdateEngine
import java.time.Instant
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

internal enum class SyncResult { RUNNING, DONE, GAPS, STOPPED, FAILED, LIMITED, AUTH, FIT }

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

// Decode only closed enums, times and counters. Never render arbitrary stored strings.
internal data class SyncEvent(
    val state: SyncResult, val time: Instant = Instant.now(), val status: Int? = null,
    val bytes: Long? = null, val resource: HealthResource? = null, val stage: HealthSyncStage? = null,
    val reason: HealthReason? = null, val fit: FitDownloadStage? = null, val endpoint: GarminEndpoint? = null,
    val stats: SyncStats? = null,
) {
    fun json() = JSONObject().put("state", state.name).put("at", time.toString()).put("http", status)
        .put("bytes", bytes).put("resource", resource?.name).put("stage", stage?.name)
        .put("reason", reason?.name).put("fit", fit?.name).put("endpoint", endpoint?.name).put("counts", stats?.json())

    fun text() = listOfNotNull(time, state, resource?.path, endpoint, stage?.label, reason, fit,
        status?.let { "HTTP $it" }, bytes?.let { "байт $it" }, stats?.text()).joinToString(" · ")

    companion object {
        fun read(row: JSONObject) = SyncEvent(SyncResult.valueOf(row.getString("state")), Instant.parse(row.getString("at")),
            (row.opt("http") as? Number)?.toInt(), (row.opt("bytes") as? Number)?.toLong(),
            (row.opt("resource") as? String)?.let(HealthResource::valueOf),
            (row.opt("stage") as? String)?.let(HealthSyncStage::valueOf),
            (row.opt("reason") as? String)?.let(HealthReason::valueOf),
            (row.opt("fit") as? String)?.let(FitDownloadStage::valueOf),
            (row.opt("endpoint") as? String)?.let(GarminEndpoint::valueOf),
            row.optJSONArray("counts")?.let(SyncStats::read))
    }
}

internal fun journal(raw: String?): List<SyncEvent> = runCatching {
    val rows = JSONArray(raw ?: "[]")
    (maxOf(0, rows.length() - 24) until rows.length()).map { SyncEvent.read(rows.getJSONObject(it)) }
}.getOrDefault(emptyList())

internal fun journalKey(source: SourceId) = "diagnostics.v1.${source.value}"
internal fun statsKey(source: SourceId) = "counts.v1.${source.value}"
internal suspend fun RoomResearchRepository.stats(source: SourceId) =
    SyncStats.read(setting(statsKey(source))?.let(::JSONArray))

internal suspend fun ResearchUpdateEngine.rememberEvent(repo: RoomResearchRepository, source: SourceId, event: SyncEvent) {
    withContext(NonCancellable) {
        try {
            coordinatedWrite {
                val key = journalKey(source)
                val entries = journal(repo.setting(key)).takeLast(23) + event
                repo.putSetting(key, JSONArray(entries.map { it.json() }).toString())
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
