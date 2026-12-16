package io.github.chartedkey.arete.research

import io.github.chartedkey.arete.research.connectors.googlehealth.*
import io.github.chartedkey.arete.research.core.*
import io.github.chartedkey.arete.research.data.RoomResearchRepository
import io.github.chartedkey.arete.research.data.TrainingRepository
import io.github.chartedkey.arete.research.update.ResearchUpdateEngine
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

private class GoogleConnectionWriteFailure : IllegalStateException()

internal enum class HealthSyncMode { FULL, INCREMENTAL, MISSING }

internal data class HealthPeriod(val first: LocalDate, val last: LocalDate, val mode: HealthSyncMode)

internal enum class HealthSyncOutcome(val message: String) {
    CONTINUATION_REQUIRED("Полученные страницы сохранены. Повторите синхронизацию, чтобы продолжить."),
    COMPLETED_WITH_GAPS("Синхронизация завершена с пропусками. См. покрытие."),
    COMPLETED("Синхронизация завершена."),
}

internal class GoogleHealthSync(
    private val repo: RoomResearchRepository,
    private val training: TrainingRepository,
    private val updater: ResearchUpdateEngine,
    private val session: GoogleHealthSession,
    private val api: GoogleHealthApi,
    private val adapter: GoogleHealthAdapter,
    private val fetchPage: suspend (HealthWindow, String?) -> HealthPageResponse = api::page,
    private val activeOwner: () -> AccountRef? = { session.owner },
    private val currentDay: () -> LocalDate = { LocalDate.now() },
) {
    private val mutex = Mutex()
    private val pageDiagnostics = MutableStateFlow<Map<ConnectionId, HealthSyncDiagnostics>>(emptyMap())
    val diagnostics = pageDiagnostics.asStateFlow()

    private fun report(id: ConnectionId, value: HealthSyncDiagnostic) {
        pageDiagnostics.update { previous ->
            val problem = value.takeIf { it.reason != null && it.reason != HealthReason.CANCELLED } ?: previous[id]?.problem
            val updated = (previous - id) + (id to HealthSyncDiagnostics(value, problem))
            if (updated.size > 16) updated - updated.keys.first() else updated
        }
    }

    companion object {
        const val MAX_PAGES = 80
        fun source(id: ConnectionId) = SourceId("google-health.${id.value}")
        fun setting(id: ConnectionId, name: String) = "google-health.${id.value}.$name"
    }

    private val accountStore = GoogleHealthAccountStore()

    private suspend fun savedAccount() = accountStore.open(repo.setting(GoogleHealthAccountStore.SETTING))

    private suspend fun GoogleHealthAccount.connection() = repo.connections().singleOrNull {
        it.id == connection && it.provider == GOOGLE_HEALTH && it.account == owner &&
            it.state != ConnectionState.DISCONNECTED
    }

    @Volatile private var restoreGeneration = 0L

    /** A worker queued during a foreground restore shares its result, including temporary failure. */
    suspend fun restoreAccess(): GoogleAccess {
        val generation = restoreGeneration
        return mutex.withLock {
            if (session.owner != null || generation != restoreGeneration) return@withLock session.access.value
            restoreLocked().also { restoreGeneration++ }
        }
    }

    private suspend fun restoreLocked(): GoogleAccess {
        val binding = try {
            savedAccount()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return session.report(GoogleAccess.STORAGE_ERROR)
        } ?: return session.report(GoogleAccess.NO_SELECTION)

        if (binding.connection() == null) return session.report(GoogleAccess.NO_SELECTION)
        return try {
            session.restore(binding) {
                try {
                    updater.coordinatedWrite { repo.setConnectionState(binding.connection, ConnectionState.CONNECTED) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    throw GoogleConnectionWriteFailure()
                }
            }
        } catch (cancelled: CancellationException) {
            session.report(GoogleAccess.TEMPORARY_FAILURE)
            throw cancelled
        } catch (_: GoogleConnectionWriteFailure) {
            session.report(GoogleAccess.TEMPORARY_FAILURE, GoogleAccessIssue.STORAGE)
        } catch (_: Exception) {
            session.report(GoogleAccess.TEMPORARY_FAILURE, GoogleAccessIssue.UNKNOWN)
        }
    }

    suspend fun savedAuthorization(settings: Boolean): GoogleAuthorization? = mutex.withLock {
        val binding = savedAccount()?.takeIf { it.connection() != null } ?: return@withLock null
        GoogleAuthorization(binding.account, binding.scopes + if (settings) setOf(HealthScope.SETTINGS) else emptySet(), binding)
    }

    suspend fun connect(grant: HealthGrant, request: GoogleAuthorization? = null) = mutex.withLock {
        check(grant.diagnostic == (request == null))
        val owner = session.verify(grant)
        val all = repo.connections().filter { it.provider == GOOGLE_HEALTH }
        val existing = if (request?.expected != null) {
            val expected = request.expected
            val saved = savedAccount()
            if (owner != expected.owner || saved?.connection != expected.connection ||
                saved.owner != expected.owner || saved.account != expected.account) throw GoogleOwnerMismatch()
            expected.connection() ?: throw GoogleOwnerMismatch()
        } else {
            val matching = all.filter { it.account == owner }
            check(matching.size <= 1)
            matching.singleOrNull()
        }

        val id = existing?.id ?: ConnectionId(UUID.randomUUID().toString())
        val binding = request?.let { GoogleHealthAccount(it.account, owner, id, grant.scopes) }
        val encrypted = binding?.let { accountStore.seal(it) }
        updater.coordinatedWrite {
            repo.connectionTransaction {
                if (existing == null) {
                    val label = "Google Health · ${all.size + 1}"
                    repo.register(Connection(id, GOOGLE_HEALTH, owner, label, ConnectionState.CONNECTED),
                        Source(source(id), id, label, false), emptyList(), adapter.descriptor.metrics)
                } else repo.setConnectionState(id, ConnectionState.CONNECTED)
                if (encrypted != null) {
                    for (other in all.filter { it.id != id && it.state != ConnectionState.DISCONNECTED }) {
                        repo.disconnect(other.id)
                    }
                    repo.putSetting(GoogleHealthAccountStore.SETTING, encrypted)
                }
            }
        }
        session.activate(owner, grant, binding)
    }

    suspend fun disconnect(connection: Connection, revoke: Boolean) = mutex.withLock {
        require(connection.provider == GOOGLE_HEALTH)
        val binding = try {
            savedAccount()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (revoke) throw HealthFailure(409)
            null
        }
        val matches = binding?.connection == connection.id && binding.owner == connection.account
        if (revoke) session.revoke(binding?.takeIf { matches } ?: throw HealthFailure(409))
        updater.coordinatedWrite {
            repo.connectionTransaction {
                repo.disconnect(connection.id)
                if (matches) repo.putSetting(GoogleHealthAccountStore.SETTING, "")
            }
        }
        session.clear(connection.account)
        if (matches && session.owner == null) session.report(GoogleAccess.NO_SELECTION)
    }

    suspend fun pendingPlan(id: ConnectionId): HealthPeriod? {
        val (checkpoint, encodedPlan) = repo.checkpointWithSetting(source(id), setting(id, "plan"))
        if (checkpoint?.complete != false || encodedPlan == null) return null
        val plan = JSONObject(encodedPlan)
        return HealthPeriod(LocalDate.parse(plan.getString("first")), LocalDate.parse(plan.getString("last")),
            HealthSyncMode.valueOf(plan.getString("mode")))
    }

    suspend fun collect(connection: Connection, period: HealthPeriod, scheduled: Boolean = false,
                        recovery: GooglePageRecovery? = null, progress: (String) -> Unit): String = mutex.withLock {
        require(connection.provider == GOOGLE_HEALTH && connection.account != null && connection.account == activeOwner())
        check(repo.connections().any {
            it.id == connection.id && it.provider == GOOGLE_HEALTH && it.account == connection.account &&
                it.state == ConnectionState.CONNECTED
        })
        if (scheduled) {
            check(!session.diagnostic && session.access.value == GoogleAccess.ACTIVE)
            check(savedAccount()?.connection == connection.id)
            check(repo.checkpoint(source(connection.id))?.complete != false || pendingPlan(connection.id) == period)
        }
        val source = source(connection.id)
        val attempt = HealthAttempt(period, Instant.now())
        var attached = false
        pageDiagnostics.update { it - connection.id }
        try {
            val result = runPlan(connection, attempt, scheduled, recovery, progress) { attached = true }
            val totals = repo.stats(source)
            val state = when (result) {
                HealthSyncOutcome.COMPLETED -> SyncResult.DONE
                HealthSyncOutcome.COMPLETED_WITH_GAPS -> SyncResult.GAPS
                HealthSyncOutcome.CONTINUATION_REQUIRED -> SyncResult.RUNNING
            }
            updater.rememberEvent(repo, source, SyncEvent(state))
            result.message + "\n" + totals.text()
        } catch (failure: Exception) {
            val state = failure.result()
            val latest = diagnostics.value[connection.id]?.latest?.takeIf {
                state != SyncResult.STOPPED || it.reason == HealthReason.CANCELLED
            }
            val event = latest?.event(state) ?: SyncEvent(state, reason = (failure as? HealthFailure)?.reason)
            updater.rememberEvent(repo, source, if (attached) event else event.copy(attempt = attempt))
            throw failure
        }
    }

    private suspend fun runPlan(connection: Connection, attempt: HealthAttempt, scheduled: Boolean,
                                recovery: GooglePageRecovery?, progress: (String) -> Unit,
                                onPlanReady: () -> Unit): HealthSyncOutcome {
        val (first, last, mode) = attempt.period
        val today = currentDay()
        require(first >= LocalDate.of(2009, 1, 1) && first <= last && last <= today)
        val id = connection.id
        val source = source(id)
        fun key(name: String) = setting(id, name)
        val retryAt = repo.setting(key("retryAfter"))?.let(Instant::parse)
        if (retryAt != null && retryAt > Instant.now()) throw HealthFailure(429, retryAt)
        val (storedCheckpoint, storedPlan) = repo.checkpointWithSetting(source, key("plan"))
        val loaded = storedPlan?.let(::JSONObject)?.let(HealthPlan::decode)
        val plan = if (loaded != null && loaded.canResume(storedCheckpoint, first, last, mode)) loaded else {
            val coverage = if (mode == HealthSyncMode.MISSING) repo.dailyCoverage(source, first, last) else emptyList()
            val lower = if (mode == HealthSyncMode.INCREMENTAL && repo.setting(key("lastSuccess")) != null) {
                val lastCheck = repo.setting(key("through"))?.let(LocalDate::parse)
                // A background slice may have succeeded without covering the manual request.
                if (lastCheck == null) first else maxOf(first, minOf(last, lastCheck).minusDays(2))
            } else first
            val windows = runInterruptible(Dispatchers.Default) { planHealthWindows(lower, last, mode, coverage) }
            HealthPlan(first, last, mode, UUID.randomUUID().toString(), windows, attempt.started)
        }
        var stats = if (plan === loaded) repo.stats(source) else SyncStats()
        var checkpoint = storedCheckpoint
        var position = if (plan === loaded) {
            val encoded = JSONObject(checkNotNull(repo.setting(key("position"))))
            plan.restorePosition(encoded) { from, through -> repo.dailyCoverage(source, from, through) }
        } else HealthPosition()
        suspend fun commit(page: ResearchPage, next: HealthPosition, exercises: List<TrainingSummary> = emptyList(),
                           requests: Long? = 1, success: Boolean = false, event: SyncEvent? = null) {
            check(next.index in 0..plan.windows.size)
            val cursor = if (next.index == plan.windows.size) null else "${plan.id}/${next.index}/${next.page}/${next.restarted}"
            val settings = buildMap {
                if (requests == null) put(key("plan"), plan.encode())
                put(key("position"), if (cursor == null) next.copy(finishedAt = Instant.now()).encode() else next.encode())
                put(statsKey(source), stats.json().toString())
                if (success) put(key("lastSuccess"), Instant.now().toString())
                if (!scheduled && cursor == null && plan.windows.isNotEmpty() && mode != HealthSyncMode.MISSING) {
                    val previous = repo.setting(key("through"))?.let(LocalDate::parse)
                    put(key("through"), maxOf(previous ?: plan.last, plan.last).toString())
                }
            }
            val accepted = updater.coordinatedWrite {
                val withJournal = if (event != null) settings + repo.appendEvent(source, event) else settings
                repo.savePageWithSettings(source, checkpoint, page.copy(nextCursor = cursor), withJournal, requests) {
                    if (exercises.isNotEmpty()) training.importProviderSummaries(source, exercises)
                }
            }
            if (accepted !is WriteOutcome.Accepted) throw HealthStorageRejected()
            checkpoint = accepted.checkpoint
            position = next
        }
        if (plan === loaded) {
            check(position.index in plan.windows.indices)
        } else {
            commit(emptyHealthPage(), position, requests = null, event = SyncEvent(SyncResult.RUNNING))
        }
        onPlanReady()
        val budget = HealthPageBudget()
        while (position.index < plan.windows.size) {
            if (budget.begin(position)) delay(350)
            currentCoroutineContext().ensureActive()
            val windowNumber = position.index + 1
            val window = plan.windows[position.index]

            var diagnostic = HealthSyncDiagnostic(window.resource, window.first, window.endExclusive.minusDays(1), position.page + 1)
            fun publish(value: HealthSyncDiagnostic) {
                diagnostic = value
                report(id, value)
                progress("${value.stage.label} · ${window.resource.path} · ${window.first} · окно $windowNumber/${plan.windows.size}" +
                    "\nСтраниц ${stats.pages} · записей ${stats.received} · отклонено ${stats.rejected}")
            }
            publish(diagnostic)
            suspend fun save(page: ResearchPage, next: HealthPosition, exercises: List<TrainingSummary> = emptyList(),
                             success: Boolean = false, event: SyncEvent) {
                try {
                    commit(page, next, exercises, success = success, event = event)
                } catch (cancelled: CancellationException) {
                    publish(diagnostic.copy(stage = HealthSyncStage.STORAGE, reason = HealthReason.CANCELLED))
                    throw cancelled
                } catch (failure: Exception) {
                    val reason = if (failure is HealthStorageRejected) HealthReason.STORAGE_REJECTED else HealthReason.STORAGE_FAILURE
                    publish(diagnostic.copy(stage = HealthSyncStage.STORAGE, reason = reason))
                    throw failure
                }
            }
            val result = try {
                val token = position.token
                val response = if (recovery == null) fetchPage(window, token) else recovery.fetch(
                    waiting = { problem ->
                        publish(diagnostic.copy(reason = problem.reason, http = problem.http))
                        progress("Нет связи с Google Health. Ждём восстановления сети до минуты · ${window.resource.path} · страница ${diagnostic.page}")
                    },
                    request = {
                        if (diagnostic.reason != null) publish(HealthSyncDiagnostic(window.resource, window.first,
                            window.endExclusive.minusDays(1), position.page + 1))
                        fetchPage(window, token)
                    },
                )
                publish(diagnostic.copy(stage = HealthSyncStage.NORMALIZATION, http = response.http))
                runInterruptible(Dispatchers.Default) { adapter.normalize(window, response.json, source.value) }
            } catch (failure: HealthFailure) {
                val stage = when (failure.reason) {
                    HealthReason.BODY_READ, HealthReason.BODY_LIMIT, HealthReason.INVALID_JSON, HealthReason.INVALID_UTF8 -> HealthSyncStage.RESPONSE
                    else -> diagnostic.stage
                }
                publish(diagnostic.copy(stage = stage, reason = failure.reason,
                    http = if (failure.http.status == null && failure.http.responseBytes == null && failure.http.network == null) diagnostic.http else failure.http))
                // A temporary network loss must not turn every remaining resource into a failed day.
                if (scheduled && failure.reason == HealthReason.NETWORK && failure.status !in 500..599) throw failure
                val status = when (failure.status) {
                    401 -> {
                        session.requireConsent()
                        updater.coordinatedWrite { repo.setConnectionState(id, ConnectionState.AUTH_REQUIRED) }
                        throw failure
                    }
                    429 -> {
                        val until = failure.retryAt?.takeIf { it > Instant.now() } ?: Instant.now().plusSeconds(60)
                        updater.coordinatedWrite { repo.putSetting(key("retryAfter"), until.toString()) }
                        throw HealthFailure(429, until)
                    }
                    in 500..599 -> {
                        failure.retryAt?.takeIf { it > Instant.now() }?.let { until ->
                            updater.coordinatedWrite { repo.putSetting(key("retryAfter"), until.toString()) }
                        }
                        throw failure
                    }
                    403 -> Availability.DENIED
                    404, 405 -> Availability.UNSUPPORTED
                    else -> Availability.ERROR
                }
                if (failure.status == 400 && position.token != null && !position.restarted) {
                    save(emptyHealthPage(), position.restartWindow(), event = diagnostic.event(SyncResult.GAPS))
                } else {
                    stats = stats.copy(errors = stats.errors + 1)
                    val coverage = window.coverage(today, position.seen, status)
                    save(emptyHealthPage().copy(dailyCoverage = coverage), position.finishWindow(window, coverage),
                        event = diagnostic.event(SyncResult.GAPS))
                }
                continue
            } catch (cancelled: CancellationException) {
                publish(diagnostic.copy(reason = HealthReason.CANCELLED))
                throw cancelled
            } catch (failure: Exception) {
                publish(diagnostic.copy(reason = HealthReason.UNEXPECTED))
                throw failure
            }
            val seen = (position.seen + result.seenDates.map { "${window.resource.path}/$it" } +
                result.page.measurements.map { "${it.metricId.value}/${it.interval.localDate}" }).toSet()
            val nextToken = result.nextToken
            val cyclic = budget.cyclic(position, nextToken)
            val recordIssues = result.malformed != 0 || result.partialRecords != 0
            val paginationIssue = when {
                result.invalidCursor -> HealthReason.INVALID_CURSOR
                cyclic -> HealthReason.PAGINATION_LIMIT
                else -> null
            }
            val incomplete = recordIssues || position.partial || paginationIssue != null
            val finished = nextToken == null || cyclic
            val coverage = window.coverage(today, seen, if (finished && !incomplete) Availability.AVAILABLE else Availability.PARTIAL)
            val next = if (finished) position.finishWindow(window, coverage)
                else position.copy(token = nextToken, page = position.page + 1, seen = seen, partial = incomplete)
            val counts = diagnostic.copy(received = result.count, processed = result.count - result.malformed,
                rejected = result.malformed, partial = result.partialRecords)
            val days = coverage.filter { finished && it.metricId == window.marker }
            stats = stats.copy(pages = stats.pages + 1, received = stats.received + result.count,
                processed = stats.processed + result.count - result.malformed, rejected = stats.rejected + result.malformed,
                empty = stats.empty + days.count { it.status == Availability.EMPTY && !it.provisional },
                provisional = stats.provisional + days.count { it.provisional },
                errors = stats.errors + if (recordIssues || paginationIssue != null) 1 else 0)
            publish(counts.copy(stage = HealthSyncStage.STORAGE))
            val saved = counts.copy(
                stage = when {
                    paginationIssue != null -> HealthSyncStage.CURSOR
                    recordIssues -> HealthSyncStage.NORMALIZATION
                    else -> HealthSyncStage.SAVED
                },
                reason = when {
                    paginationIssue != null -> paginationIssue
                    recordIssues -> HealthReason.INVALID_RECORDS
                    else -> null
                },
            )
            val state = if (saved.reason == null) SyncResult.PAGE_SAVED else SyncResult.GAPS
            save(result.page.copy(dailyCoverage = coverage), next, result.exercises, success = finished && !incomplete,
                event = saved.event(state))
            publish(saved)
        }
        progress(stats.text())
        return if (checkpoint?.complete == true) position.outcome(plan.windows.size)
            else HealthSyncOutcome.CONTINUATION_REQUIRED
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
            val page = try {
                api.pairedDevices(token)
            } catch (failure: HealthFailure) {
                if (failure.status == 401) session.requireConsent()
                throw failure
            }
            val next = page.optString("nextPageToken").takeIf(String::isNotBlank)
            devices += parseHealthDevices(page)
            if (next == null) return@withLock devices
            if (next == token) throw HealthFailure(422)
            token = next
        }
        throw HealthFailure(422)
    }
}

private class HealthStorageRejected : IllegalStateException("Google Health page was not committed")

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

internal fun healthDays(first: LocalDate, end: LocalDate): Sequence<LocalDate> =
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

internal data class HealthPlan(val first: LocalDate, val last: LocalDate, val mode: HealthSyncMode, val id: String,
                              val windows: List<HealthWindow>, val startedAt: Instant? = null) {
    fun canResume(checkpoint: Checkpoint?, from: LocalDate, through: LocalDate, requestedMode: HealthSyncMode): Boolean =
        checkpoint?.complete == false && first == from && last == through && mode == requestedMode

    suspend fun restorePosition(json: JSONObject, readCoverage: suspend (LocalDate, LocalDate) -> List<DailyCoverage>): HealthPosition {
        val saved = HealthPosition.decode(json)
        if (json.has("hasGaps") || saved.index == 0) return saved

        // Older checkpoints already committed per-day coverage. Recover completed windows only.
        val completed = windows.take(saved.index)
        val rows = readCoverage(completed.minOf { it.first }, completed.maxOf { it.endExclusive }.minusDays(1))
            .groupBy { it.metricId }
        return saved.copy(hasGaps = completed.any { window ->
            window.hasGaps(rows[window.marker].orEmpty())
        })
    }

    fun encode() = JSONObject().put("first", first.toString()).put("last", last.toString())
        .put("startedAt", startedAt?.toString()).put("mode", mode.name).put("id", id).put("windows", JSONArray(windows.map {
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
                HealthSyncMode.valueOf(json.getString("mode")), json.getString("id"), windows, (json.opt("startedAt") as? String)?.let(Instant::parse))
        }
    }
}

private val HealthWindow.marker get() = MetricId("google-health.${resource.path}")

private fun HealthWindow.hasGaps(coverage: List<DailyCoverage>): Boolean {
    val dates = coverage.filter { it.metricId == marker && it.status == Availability.AVAILABLE }
        .mapTo(hashSetOf()) { it.date }
    return healthDays(first, endExclusive).any { it !in dates }
}

internal data class HealthPosition(val index: Int = 0, val page: Int = 0, val token: String? = null,
                                  val seen: Set<String> = emptySet(), val partial: Boolean = false, val restarted: Boolean = false,
                                  val hasGaps: Boolean = false, val finishedAt: Instant? = null) {
    fun restartWindow() = HealthPosition(index = index, restarted = true, hasGaps = hasGaps)

    fun finishWindow(window: HealthWindow, coverage: List<DailyCoverage>) =
        HealthPosition(index = index + 1, hasGaps = hasGaps || window.hasGaps(coverage))

    fun outcome(windowCount: Int): HealthSyncOutcome = when {
        index < windowCount -> HealthSyncOutcome.CONTINUATION_REQUIRED
        hasGaps -> HealthSyncOutcome.COMPLETED_WITH_GAPS
        else -> HealthSyncOutcome.COMPLETED
    }

    fun encode() = JSONObject().put("i", index).put("p", page).put("token", token).put("seen", JSONArray(seen.toList()))
        .put("partial", partial).put("restarted", restarted).put("hasGaps", hasGaps)
        .put("finishedAt", finishedAt?.toString()).toString()

    companion object {
        fun decode(json: JSONObject): HealthPosition {
            val seen = json.getJSONArray("seen")
            return HealthPosition(json.getInt("i"), json.getInt("p"), json.optString("token").takeIf(String::isNotBlank),
                (0 until seen.length()).map(seen::getString).toSet(), json.getBoolean("partial"), json.getBoolean("restarted"), json.optBoolean("hasGaps"),
                (json.opt("finishedAt") as? String)?.let(Instant::parse))
        }
    }
}


private fun HealthSyncDiagnostic.event(state: SyncResult) = SyncEvent(state, status = http.status,
    bytes = http.responseBytes?.toLong(), resource = resource, stage = stage, reason = reason, network = http.network,
    page = SyncPage(first, last, page, received, processed, rejected))

/** Keep the token set only for this window. Persisted page count also limits cycles across restarts. */
internal class HealthPageBudget {
    private val tokens = mutableSetOf<String>()
    private var pages = 0

    fun begin(position: HealthPosition): Boolean {
        if (position.page == 0) tokens.clear()
        position.token?.let(tokens::add)
        val pause = pages > 0 && pages % GoogleHealthSync.MAX_PAGES == 0
        pages++
        return pause
    }

    fun cyclic(position: HealthPosition, next: String?) =
        next != null && (next in tokens || position.page >= 499)
}
