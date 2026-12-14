package io.github.chartedkey.arete.research

import io.github.chartedkey.arete.research.connectors.googlehealth.*
import io.github.chartedkey.arete.research.core.*
import io.github.chartedkey.arete.research.data.RoomResearchRepository
import io.github.chartedkey.arete.research.data.TrainingRepository
import io.github.chartedkey.arete.research.update.ResearchUpdateEngine
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

internal enum class HealthSyncMode { FULL, INCREMENTAL, MISSING }

internal class GoogleHealthSync(
    private val repo: RoomResearchRepository,
    private val training: TrainingRepository,
    private val updater: ResearchUpdateEngine,
    private val session: GoogleHealthSession,
    private val api: GoogleHealthApi,
    private val adapter: GoogleHealthAdapter,
) {
    private val mutex = Mutex()

    companion object {
        const val MAX_PAGES = 80
        fun source(id: ConnectionId) = SourceId("google-health.${id.value}")
        fun setting(id: ConnectionId, name: String) = "google-health.${id.value}.$name"
    }

    suspend fun connect(owner: AccountRef) = mutex.withLock {
        val existing = repo.connections().firstOrNull { it.provider == GOOGLE_HEALTH && it.account == owner }
        updater.coordinatedWrite {
            for (other in repo.connections().filter { it.provider == GOOGLE_HEALTH && it.account != owner }) {
                if (other.state == ConnectionState.CONNECTED) repo.disconnect(other.id)
            }
            if (existing != null) {
                repo.setConnectionState(existing.id, ConnectionState.CONNECTED)
            } else {
                val id = ConnectionId(UUID.randomUUID().toString())
                val ordinal = repo.connections().count { it.provider == GOOGLE_HEALTH } + 1
                val label = "Google Health · $ordinal"
                repo.register(Connection(id, GOOGLE_HEALTH, owner, label, ConnectionState.CONNECTED),
                    Source(source(id), id, label, false), emptyList(), adapter.descriptor.metrics)
            }
        }
    }

    suspend fun disconnect(connection: Connection, revoke: Boolean) = mutex.withLock {
        if (revoke) session.revoke(connection.account) else session.clear(connection.account)
        updater.coordinatedWrite { repo.disconnect(connection.id) }
    }

    suspend fun collect(connection: Connection, first: LocalDate, last: LocalDate, mode: HealthSyncMode,
                        progress: (String) -> Unit): String = mutex.withLock {
        require(connection.provider == GOOGLE_HEALTH && connection.account != null && connection.account == session.owner)
        val today = LocalDate.now()
        require(first >= LocalDate.of(2009, 1, 1) && first <= last && last <= today)
        val id = connection.id
        val source = source(id)
        fun key(name: String) = setting(id, name)
        val retryAt = repo.setting(key("retryAfter"))?.let(Instant::parse)
        if (retryAt != null && retryAt > Instant.now()) throw HealthFailure(429, retryAt)
        val (storedCheckpoint, storedPlan) = repo.checkpointWithSetting(source, key("plan"))
        val loaded = storedPlan?.let(::JSONObject)?.let(HealthPlan::decode)
        val plan = if (loaded != null && !checkNotNull(storedCheckpoint).complete &&
            loaded.first == first && loaded.last == last && loaded.mode == mode) loaded else {
            val coverage = if (mode == HealthSyncMode.MISSING) repo.dailyCoverage(source, first, last) else emptyList()
            val lower = if (mode == HealthSyncMode.INCREMENTAL && repo.setting(key("lastSuccess")) != null) {
                val lastCheck = repo.setting(key("through"))?.let(LocalDate::parse)
                maxOf(first, minOf(last, lastCheck ?: last).minusDays(2))
            } else first
            val windows = runInterruptible(Dispatchers.Default) { planHealthWindows(lower, last, mode, coverage) }
            HealthPlan(first, last, mode, UUID.randomUUID().toString(), windows)
        }
        var checkpoint = storedCheckpoint
        var position = if (plan === loaded) HealthPosition.decode(checkNotNull(repo.setting(key("position")))) else HealthPosition()
        suspend fun commit(page: ResearchPage, next: HealthPosition, exercises: List<TrainingSummary> = emptyList(),
                           requests: Long? = 1, success: Boolean = false) {
            val cursor = if (next.index >= plan.windows.size) null else "${plan.id}/${next.index}/${next.page}/${next.restarted}"
            val settings = buildMap {
                if (requests == null) put(key("plan"), plan.encode())
                put(key("position"), next.encode())
                if (success) put(key("lastSuccess"), Instant.now().toString())
                if (cursor == null && plan.windows.isNotEmpty() && mode != HealthSyncMode.MISSING) {
                    val previous = repo.setting(key("through"))?.let(LocalDate::parse)
                    put(key("through"), maxOf(previous ?: last, last).toString())
                }
            }
            val accepted = updater.coordinatedWrite {
                repo.savePageWithSettings(source, checkpoint, page.copy(nextCursor = cursor), settings, requests) {
                    if (exercises.isNotEmpty()) training.importProviderSummaries(source, exercises)
                }
            } as? WriteOutcome.Accepted ?: error("Google Health page was not committed")
            checkpoint = accepted.checkpoint
            position = next
        }
        if (plan !== loaded) commit(emptyHealthPage(), position, requests = null)
        var problems = 0
        repeat(MAX_PAGES) {
            currentCoroutineContext().ensureActive()
            if (position.index >= plan.windows.size) return@withLock if (problems == 0) "Синхронизация завершена."
                else "Синхронизация завершена с пропусками. См. покрытие."
            val window = plan.windows[position.index]
            progress("${window.resource.path} · ${window.first} · ${position.index + 1} / ${plan.windows.size}")
            val result = try {
                val response = api.page(window, position.token)
                runInterruptible(Dispatchers.Default) { adapter.normalize(window, response, source.value) }
            } catch (failure: HealthFailure) {
                val status = when (failure.status) {
                    401 -> {
                        updater.coordinatedWrite { repo.setConnectionState(id, ConnectionState.AUTH_REQUIRED) }
                        throw failure
                    }
                    429 -> {
                        val until = failure.retryAt?.takeIf { it > Instant.now() } ?: Instant.now().plusSeconds(60)
                        updater.coordinatedWrite { repo.putSetting(key("retryAfter"), until.toString()) }
                        throw HealthFailure(429, until)
                    }
                    in 500..599 -> throw failure
                    403 -> Availability.DENIED
                    404, 405 -> Availability.UNSUPPORTED
                    else -> Availability.ERROR
                }
                if (failure.status == 400 && position.token != null && !position.restarted) {
                    commit(emptyHealthPage(), HealthPosition(index = position.index, restarted = true))
                } else {
                    val coverage = window.coverage(today, position.seen, status)
                    commit(emptyHealthPage().copy(dailyCoverage = coverage), HealthPosition(index = position.index + 1))
                    problems++
                }
                return@repeat
            }
            val seen = (position.seen + result.seenDates.map { "${window.resource.path}/$it" } +
                result.page.measurements.map { "${it.metricId.value}/${it.interval.localDate}" }).toSet()
            val nextToken = result.nextToken
            val cyclic = nextToken != null && (nextToken == position.token || position.page >= 499)
            val incomplete = result.malformed != 0 || position.partial || cyclic
            val finished = nextToken == null || cyclic
            val coverage = window.coverage(today, seen, if (finished && !incomplete) Availability.AVAILABLE else Availability.PARTIAL)
            val next = if (finished) HealthPosition(index = position.index + 1)
                else position.copy(token = nextToken, page = position.page + 1, seen = seen, partial = incomplete)
            commit(result.page.copy(dailyCoverage = coverage), next, result.exercises, success = finished && !incomplete)
            if (incomplete) problems++
        }
        if (position.index >= plan.windows.size && problems == 0) "Синхронизация завершена."
        else "Полученные страницы сохранены. Повторите синхронизацию, чтобы продолжить."
    }

    suspend fun replay(connection: Connection, progress: (String) -> Unit): String = mutex.withLock {
        val source = source(connection.id)
        val digests = repo.sourceOriginalDigests(source)
        var count = 0
        for ((index, digest) in digests.withIndex()) {
            currentCoroutineContext().ensureActive()
            progress("Локальная нормализация · ${index + 1} / ${digests.size}")
            val original = repo.readSourceOriginal(source, digest) ?: continue
            val result = runInterruptible(Dispatchers.Default) { adapter.replay(original) }
            updater.coordinatedWrite {
                check(repo.replayPage(source, result.page) {
                    if (result.exercises.isNotEmpty()) training.importProviderSummaries(source, result.exercises, allowDisconnected = true)
                })
            }
            count++
        }
        "Обработано очищенных страниц · $count."
    }

    suspend fun devices(): List<HealthDeviceDiagnostic> = mutex.withLock {
        val devices = mutableListOf<HealthDeviceDiagnostic>()
        var token: String? = null
        repeat(10) {
            val page = api.pairedDevices(token)
            val next = page.optString("nextPageToken").takeIf(String::isNotBlank)
            devices += parseHealthDevices(page)
            if (next == null) return@withLock devices
            if (next == token) throw HealthFailure(422)
            token = next
        }
        throw HealthFailure(422)
    }
}

private fun emptyHealthPage() = ResearchPage(emptyList(), emptyList(), emptyMap(), null)

internal fun planHealthWindows(first: LocalDate, last: LocalDate, mode: HealthSyncMode,
                               coverage: List<DailyCoverage>): List<HealthWindow> {
    val known = coverage.associateBy { it.date to it.metricId }
    val windows = mutableListOf<HealthWindow>()
    for (resource in HealthResource.entries) {
        val marker = MetricId("google-health.${resource.path}")
        var end = last.plusDays(1)
        while (end > first) {
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
            val from = maxOf(first, end.minusDays(resource.time.windowDays))
            if (mode != HealthSyncMode.MISSING || healthDays(from, end).any { day ->
                known[day to marker]?.let { it.status == Availability.AVAILABLE && !it.provisional } != true
            }) windows += HealthWindow(resource, from, end)
            end = from
        }
    }
    return windows.sortedWith(compareByDescending<HealthWindow> { it.endExclusive }.thenBy {
        if (it.resource == HealthResource.EXERCISE) -1 else it.resource.ordinal
    })
}

private fun healthDays(first: LocalDate, end: LocalDate): Sequence<LocalDate> =
    generateSequence(first) { it.plusDays(1) }.takeWhile { it < end }

private fun HealthWindow.coverage(today: LocalDate, seen: Set<String>, status: Availability): List<DailyCoverage> =
    healthDays(first, endExclusive).flatMap { day ->
        resource.healthMetricIds().map { metric ->
            val lookup = if (metric.value == "google-health.${resource.path}") "${resource.path}/$day" else "${metric.value}/$day"
            val actual = when {
                status != Availability.AVAILABLE -> status
                lookup in seen -> Availability.AVAILABLE
                else -> Availability.EMPTY
            }
            DailyCoverage(day, metric, actual, day == today)
        }
    }.toList()

private data class HealthPlan(val first: LocalDate, val last: LocalDate, val mode: HealthSyncMode, val id: String,
                              val windows: List<HealthWindow>) {
    fun encode() = JSONObject().put("first", first.toString()).put("last", last.toString())
        .put("mode", mode.name).put("id", id).put("windows", JSONArray(windows.map {
            JSONArray().put(it.resource.name).put(it.first.toString()).put(it.endExclusive.toString())
        })).toString()

    companion object {
        fun decode(json: JSONObject): HealthPlan {
            val rows = json.getJSONArray("windows")
            val windows = (0 until rows.length()).map {
                val row = rows.getJSONArray(it)
                HealthWindow(HealthResource.valueOf(row.getString(0)), LocalDate.parse(row.getString(1)), LocalDate.parse(row.getString(2)))
            }
            return HealthPlan(LocalDate.parse(json.getString("first")), LocalDate.parse(json.getString("last")),
                HealthSyncMode.valueOf(json.getString("mode")), json.getString("id"), windows)
        }
    }
}

private data class HealthPosition(val index: Int = 0, val page: Int = 0, val token: String? = null,
                                  val seen: Set<String> = emptySet(), val partial: Boolean = false, val restarted: Boolean = false) {
    fun encode() = JSONObject().put("i", index).put("p", page).put("token", token).put("seen", JSONArray(seen.toList()))
        .put("partial", partial).put("restarted", restarted).toString()

    companion object {
        fun decode(value: String): HealthPosition {
            val json = JSONObject(value)
            val seen = json.getJSONArray("seen")
            return HealthPosition(json.getInt("i"), json.getInt("p"), json.optString("token").takeIf(String::isNotBlank),
                (0 until seen.length()).map(seen::getString).toSet(), json.getBoolean("partial"), json.getBoolean("restarted"))
        }
    }
}
