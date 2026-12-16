package io.github.chartedkey.arete.research

import android.content.Context
import androidx.work.*
import io.github.chartedkey.arete.research.connectors.garmin.*
import io.github.chartedkey.arete.research.connectors.googlehealth.*
import io.github.chartedkey.arete.research.core.*
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal enum class SyncQueue(val provider: ProviderId) { GARMIN(GARMIN_PROVIDER), FITBIT(GOOGLE_HEALTH) }
internal enum class SyncStream { HEALTH, TRAINING }
internal data class AutoStatus(val at: Instant, val result: AutoResult, val accessIssue: GoogleAccessIssue? = null) {
    // Keep the first and last fields compatible with 0.4.5.
    fun encode() = listOfNotNull(at.toString(), accessIssue?.name, result.name).joinToString("|")

    companion object {
        fun read(raw: String): AutoStatus {
            val fields = raw.split('|')
            val issue = if (fields.size == 3) GoogleAccessIssue.entries.find { it.name == fields[1] } else null
            return AutoStatus(Instant.parse(fields.first()), AutoResult.valueOf(fields.last()), issue)
        }
    }
}

private class AccessUnavailable(val issue: GoogleAccessIssue) : IllegalStateException()

internal data class SyncActivity(val progress: Map<ConnectionId, String> = emptyMap(), val revision: Long = 0)

internal class AutomaticSync(
    private val app: ResearchApplication,
    private val googleSync: GoogleHealthSync = app.googleSync,
    private val session: GoogleHealthSession = app.googleSession,
) {
    private val repo get() = app.repository
    private val manager get() = WorkManager.getInstance(app)
    private val scheduling = Mutex()
    private val locks = SyncQueue.entries.associateWith { Mutex() }
    val activity = MutableStateFlow(SyncActivity())

    suspend fun <T> manual(queue: SyncQueue, operation: suspend () -> T): T {
        val gate = locks.getValue(queue)
        if (!gate.tryLock()) throw SyncInProgress()
        try {
            return operation()
        } finally {
            gate.unlock()
            if (queue == SyncQueue.FITBIT) activity.update { it.copy(revision = it.revision + 1) }
        }
    }

    suspend fun schedule() = SyncSchedule.read(repo.setting(SyncSchedule.KEY))

    suspend fun configure(options: SyncSchedule) = scheduling.withLock {
        require(options.start <= LocalDate.now())
        app.updateEngine.coordinatedWrite {
            repo.connectionTransaction {
                val previous = schedule()
                repo.putSetting(SyncSchedule.KEY, options.encode())
                // A newly selected connection or a new lower bound needs an immediate first pass.
                for (id in options.connections) {
                    if (id !in previous.connections || options.start != previous.start) {
                        for (stream in SyncStream.entries) repo.putSetting(key(id, stream) + ".result", "")
                    }
                }
            }
        }
        scheduleWork(options, reset = true)
    }

    suspend fun onOpen(force: Boolean = false) = scheduling.withLock {
        val options = schedule()
        if (options.connections.isNotEmpty()) scheduleWork(options, reset = false, force = force)
    }

    private val recoveryWork = "research.sync.FITBIT.recovered"

    private fun constraints(options: SyncSchedule) = Constraints.Builder().setRequiredNetworkType(
        if (options.unmetered) NetworkType.UNMETERED else NetworkType.CONNECTED
    ).build()

    // Do not replace an active download, bypass network constraints or change the periodic cadence.
    suspend fun onGoogleRestored() = scheduling.withLock {
        val options = schedule()
        if (options.connections.isEmpty()) return@withLock
        val connection = repo.connections().singleOrNull {
            it.provider == GOOGLE_HEALTH && it.id in options.connections && it.state == ConnectionState.CONNECTED &&
                it.account != null && it.account == session.owner
        } ?: return@withLock
        if (status(connection.id, SyncStream.HEALTH)?.accessIssue == null) return@withLock
        manager.enqueueUniqueWork(recoveryWork, ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<ResearchSyncWorker>().setConstraints(constraints(options))
                .setInputData(workDataOf("queue" to SyncQueue.FITBIT.name, "recovered" to true))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES).build())
        Unit
    }

    private suspend fun scheduleWork(options: SyncSchedule, reset: Boolean, force: Boolean = false) {
        val connections = repo.connections()
        val constraints = constraints(options)
        if (reset) manager.cancelUniqueWork(recoveryWork)
        for (queue in SyncQueue.entries) {
            val name = "research.sync.${queue.name}"
            val now = "$name.now"
            val enabled = connections.any {
                it.provider == queue.provider && it.id in options.connections && it.state != ConnectionState.DISCONNECTED
            }
            if (!enabled || reset) manager.cancelUniqueWork(now)
            if (!enabled) {
                manager.cancelUniqueWork(name)
                continue
            }
            val input = workDataOf("queue" to queue.name)
            val periodic = PeriodicWorkRequestBuilder<ResearchSyncWorker>(options.minutes.toLong(), TimeUnit.MINUTES)
                .setConstraints(constraints).setInputData(input)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES).build()
            val policy = if (reset) ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE else ExistingPeriodicWorkPolicy.KEEP
            manager.enqueueUniquePeriodicWork(name, policy, periodic)
            // A newly configured periodic request already runs immediately.
            if (!reset) manager.enqueueUniqueWork(now, if (force) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<ResearchSyncWorker>().setConstraints(constraints)
                    .setInputData(workDataOf("queue" to queue.name, "force" to force))
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES).build())
        }
    }

    private fun key(id: ConnectionId, stream: SyncStream) = "auto.${id.value}.${stream.name}"

    suspend fun status(id: ConnectionId, stream: SyncStream): AutoStatus? {
        return repo.setting(key(id, stream) + ".result")?.takeIf { it.isNotBlank() }?.let(AutoStatus::read)
    }

    private suspend fun put(key: String, value: String) =
        app.updateEngine.coordinatedWrite { repo.putSetting(key, value) }

    private fun publish(id: ConnectionId, text: String) {
        activity.update { it.copy(progress = it.progress + (id to text)) }
    }

    suspend fun run(queue: SyncQueue, force: Boolean, retrying: Boolean = false, recovered: Boolean = false): Boolean {
        val lock = locks.getValue(queue)
        if (!lock.tryLock()) return false
        try {
            val options = schedule()
            val today = LocalDate.now()
            if (options.start > today) return false
            var retry = false
            for (connection in repo.connections().filter {
                it.provider == queue.provider && it.id in options.connections && it.state == ConnectionState.CONNECTED
            }) {
                val id = connection.id
                val streams = if (queue == SyncQueue.GARMIN) SyncStream.entries else listOf(SyncStream.HEALTH)
                for (stream in streams) {
                    currentCoroutineContext().ensureActive()
                    if (schedule() != options) return false
                    val previous = status(id, stream)
                    val resume = retrying && previous?.result in setOf(AutoResult.PENDING, AutoResult.FAILED)
                    if (recovered && !retrying) {
                        if (queue != SyncQueue.FITBIT || previous?.accessIssue == null || previous.result != AutoResult.FAILED ||
                            session.access.value != GoogleAccess.ACTIVE || session.owner == null || session.owner != connection.account) continue
                    } else if (!force && !resume && !syncDue(previous?.at, Instant.now(), options.minutes)) continue
                    publish(id, "Подготовка")
                    try {
                        var issue: GoogleAccessIssue? = null
                        val result = try {
                            collect(connection, stream, options, today, force)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (e: Exception) {
                            when (e) {
                                is AccessUnavailable -> {
                                    issue = e.issue
                                    AutoResult.FAILED
                                }
                                is GarminFailure -> when (e.problem) {
                                    SourceFailure.AuthorizationRequired -> AutoResult.ACCESS
                                    is SourceFailure.RateLimited -> AutoResult.LIMITED
                                    else -> AutoResult.FAILED
                                }
                                is HealthFailure -> when (e.status) {
                                    401, 403 -> AutoResult.ACCESS
                                    429 -> AutoResult.LIMITED
                                    else -> AutoResult.FAILED
                                }
                                else -> AutoResult.FAILED
                            }
                        }
                        if (schedule() != options) return false
                        put(key(id, stream) + ".result", AutoStatus(Instant.now(), result, issue).encode())
                        if (result in setOf(AutoResult.FAILED, AutoResult.PENDING)) retry = true
                        if (result == AutoResult.ACCESS || result == AutoResult.LIMITED) break
                    } finally {
                        activity.update { it.copy(progress = it.progress - id, revision = it.revision + 1) }
                    }
                }
            }
            return retry
        } finally {
            lock.unlock()
        }
    }

    private suspend fun collect(connection: Connection, stream: SyncStream, options: SyncSchedule, today: LocalDate, force: Boolean): AutoResult {
        val id = connection.id
        val training = stream == SyncStream.TRAINING
        val google = connection.provider == GOOGLE_HEALTH
        val source = if (google) GoogleHealthSync.source(id) else SourceId("garmin.${id.value}")
        val key = key(id, stream)
        var calendar = SyncCalendar.read(repo.setting(key), options.start)
        if (google) {
            when (googleSync.restoreAccess()) {
                GoogleAccess.ACTIVE -> if (session.owner != connection.account) return AutoResult.ACCESS
                GoogleAccess.TEMPORARY_FAILURE, GoogleAccess.PLAY_SERVICES_UNAVAILABLE ->
                    throw AccessUnavailable(session.issue ?: GoogleAccessIssue.UNKNOWN)
                else -> return AutoResult.ACCESS
            }
        }
        val pending = when {
            training -> repo.reports.trainingProgress(source)?.takeUnless { it.settled }?.let { SyncRange(it.first, it.last) }
            google -> if (repo.checkpoint(source)?.complete == false) {
                val plan = googleSync.pendingPlan(id) ?: return AutoResult.MANUAL
                if (plan.mode != HealthSyncMode.FULL) return AutoResult.MANUAL
                SyncRange(plan.first, plan.last)
            } else null
            else -> app.garminSync.pending(id)?.let {
                if (it.mode != GarminSyncMode.INCREMENTAL) return AutoResult.MANUAL
                SyncRange(it.first, it.last)
            }
        }
        if (pending != null && (pending.first < options.start || pending.last > today)) return AutoResult.MANUAL
        var partial = false
        suspend fun request(range: SyncRange, phase: String): Boolean {
            currentCoroutineContext().ensureActive()
            check(schedule() == options)
            val title = if (training) "Тренировки" else "Измерения"
            fun progress(message: String) = publish(id, "$title · $phase · ${range.first}…${range.last}\n$message")
            when {
                training -> {
                    app.trainingSync.collect(connection, range.first, range.last, ::progress)
                    if (repo.reports.trainingProgress(source)?.settled != true) return false
                    partial = partial || app.training.work(source, range.first, range.last).any {
                        it.detail != TrainingStatus.AVAILABLE || it.original != TrainingStatus.AVAILABLE ||
                            it.processed != TrainingStatus.AVAILABLE
                    }
                    return true
                }
                google -> googleSync.collect(connection, HealthPeriod(range.first, range.last, HealthSyncMode.FULL),
                    scheduled = true, progress = ::progress)
                else -> app.garminSync.collect(connection, range.first, scheduledEnd = range.last) {
                    progress("Запрос ${it.completed + 1} из ${it.total}")
                }
            }
            partial = partial || repo.stats(source).errors > 0
            return repo.checkpoint(source)?.complete == true
        }
        // Never replace an unfinished page cursor with the next calendar window.
        val fresh = calendar.fresh(today, google)
        if (pending != null && pending != fresh) {
            if (!request(pending, "продолжение страницы")) return AutoResult.PENDING
            if (pending == calendar.older(today, google)) {
                calendar = calendar.afterOlder(pending, today)
                put(key, calendar.encode())
            }
        }
        if (!request(fresh, if (pending == fresh) "продолжение" else "свежие данные")) return AutoResult.PENDING
        calendar = calendar.afterFresh(today, google)
        put(key, calendar.encode())
        activity.update { it.copy(revision = it.revision + 1) }
        // A user refresh should not start a new historical scan. Keep any existing cursor.
        if (!(google && force) && (pending == null || pending == fresh)) calendar.older(today, google)?.let { older ->
            if (!request(older, if (calendar.reviewed == null) "загрузка истории" else "перепроверка истории")) return AutoResult.PENDING
            calendar = calendar.afterOlder(older, today)
            put(key, calendar.encode())
        }
        return if (partial) AutoResult.PARTIAL else AutoResult.SAVED
    }
}

internal class SyncInProgress : IllegalStateException()

class ResearchSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val queue = SyncQueue.entries.firstOrNull { it.name == inputData.getString("queue") } ?: return Result.failure()
        val sync = (applicationContext as ResearchApplication).automaticSync
        val retry = try {
            withTimeoutOrNull(8 * 60_000L) {
                sync.run(queue, inputData.getBoolean("force", false) && runAttemptCount == 0, retrying = runAttemptCount > 0,
                    recovered = inputData.getBoolean("recovered", false))
            } ?: true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            true
        }
        return if (retry && runAttemptCount < 2) Result.retry() else Result.success()
    }
}
