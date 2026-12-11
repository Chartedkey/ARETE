package io.github.chartedkey.arete.watchlab

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal data class RecordingStatus(
    val active: Boolean = false,
    val source: Source? = null,
    val elapsedMs: Long = 0,
    val received: Long = 0,
    val validHr: Long = 0,
    val validIbi: Long = 0,
    val dropped: Long = 0,
    val message: String = "Готов к тесту",
    val battery: Int? = null
)

internal class Recorder(
    private val source: SensorSource,
    private val journal: Journal,
    private val diagnostics: Diagnostics,
    private val clock: () -> Receipt,
    private val power: () -> Battery,
    private val permissionGranted: () -> Boolean,
    private val report: (RecordingStatus) -> Unit
) {
    private data class Batch(val points: List<Point>, val receipt: Receipt)
    private data class Stop(val code: String, val error: Throwable? = null)
    private val queue = Channel<Batch>(16)
    private val highWater = AtomicInteger()
    private val pending = AtomicInteger()
    private val dropped = AtomicLong()
    private val stops = CompletableDeferred<Stop>()

    fun stop(code: String = "user_stop") { stops.complete(Stop(code)) }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    suspend fun record(selected: Source, durationMs: Long): Unit = withContext(Dispatchers.IO) {
        val began = clock()
        val folder = journal.start(selected, began)
        val meta = journal.read(folder)
        val stats = SessionStats(selected)
        val rows = ArrayList<JSONObject>()
        var handle: SensorHandle? = null
        var batchNo = 0L
        var lastSaved = began.elapsed
        var lastBattery = began.elapsed
        var lastReport = began.elapsed - 1_000
        var lastStats = began.elapsed
        var reason = Stop("process_interrupted")
        var battery = power()
        val lastOffBody = AtomicInteger(-1)
        var storageHealthy = true
        var flushes = 0L
        var maxFlushMs = 0L
        var durableRows = 0L

        fun counters() = stats.json().put("droppedBeforeWrite", dropped.get())
            .put("queueHighWaterBatches", highWater.get()).put("checkpointElapsedMs", lastSaved)
            .put("durableRows", durableRows).put("flushes", flushes).put("maxFlushLatencyMs", maxFlushMs)
        fun event(code: String, fields: JSONObject? = null, error: Throwable? = null, warning: Boolean = false) =
            diagnostics.emit(code, "recorder", folder.name, fields, error, warning)

        fun checkpoint() {
            if (rows.isEmpty()) return
            val start = clock().elapsed
            journal.requireSpace()
            journal.append(folder, rows)
            durableRows += rows.size
            rows.clear()
            lastSaved = clock().elapsed
            val latency = lastSaved - start
            flushes++
            maxFlushMs = maxOf(maxFlushMs, latency)
            journal.save(folder, meta.put("counts", counters()))
            diagnostics.emit("checkpoint", "storage", folder.name,
                JSONObject().put("flushLatencyMs", latency), verbose = latency < 750,
                warning = latency >= 750)
        }

        fun consume(batch: Batch) {
            pending.decrementAndGet()
            val index = ++batchNo
            batch.points.forEachIndexed { pointIndex, point ->
                if (selected == Source.SAMSUNG) {
                    if (point.hrStatus == -3 && lastOffBody.getAndSet(1) != 1) event("off_body")
                    if (point.hrStatus == 1 && lastOffBody.getAndSet(0) == 1) event("on_body")
                }
                if (stats.accept(point)) rows += point.json(batch.receipt, stats.rows, selected, index, pointIndex)
            }
        }

        fun publish(active: Boolean, label: String) {
            report(RecordingStatus(active, selected, clock().elapsed - began.elapsed,
                stats.received + dropped.get(), stats.validHr, stats.validIbi, dropped.get(), label, battery.percent))
        }

        val observer = object : SensorObserver {
            override fun points(points: List<Point>, receipt: Receipt) {
                if (points.isEmpty()) return
                if (points.size > 2_048 || points.sumOf { (it.ibi?.size ?: 0).toLong() + (it.ibiStatus?.size ?: 0) } > 8_192) {
                    dropped.addAndGet(points.size.toLong())
                    return
                }
                val depth = pending.incrementAndGet()
                if (queue.trySend(Batch(points, receipt)).isSuccess) {
                    highWater.accumulateAndGet(depth, ::maxOf)
                } else {
                    pending.decrementAndGet()
                    dropped.addAndGet(points.size.toLong())
                }
            }

            override fun event(code: String) {
                if (code == "off_body") lastOffBody.set(1)
                if (code == "sensor_available") lastOffBody.set(0)
                diagnostics.emit(code, "sensor", folder.name)
            }
            override fun failure(code: String, error: Throwable?) {
                stops.complete(Stop(code, error ?: SensorFailure(code)))
            }
        }

        try {
            event("recording_requested", JSONObject().put("source", selected.name))
            appendBattery(folder, battery, began, false, 0, "start")
            val initialReason = when {
                !permissionGranted() -> "body_permission_denied"
                battery.percent?.let { it <= 15 } == true && battery.charging != true -> "battery_limit"
                battery.thermal?.let { it >= 4 } == true -> "thermal_limit"
                else -> null
            }
            if (initialReason != null) {
                reason = Stop(initialReason)
            } else {
                publish(true, "Подключение датчика")
                withContext(Dispatchers.Main.immediate) { handle = source.start(observer) }
                event("sensor_connected")
                var lastScreen = battery.screen
                while (true) {
                    val time = clock()
                    val age = time.elapsed - began.elapsed
                    if (age >= durationMs) { reason = Stop("duration_reached"); break }
                    if (!permissionGranted()) { reason = Stop("permission_revoked"); break }
                    val result = select<Stop?> {
                        stops.onAwait { it }
                        queue.onReceive { consume(it); null }
                        onTimeout(minOf(15_000L, durationMs - age)) { null }
                    }
                    if (result != null) { reason = result; break }
                    val elapsed = clock().elapsed
                    if (rows.size >= 64 || elapsed - lastSaved >= 15_000) {
                        try { checkpoint() } catch (error: Exception) {
                            storageHealthy = false
                            throw SensorFailure(if (error is StorageLimit) "storage_limit" else "checkpoint_error", error)
                        }
                    }
                    if (elapsed - lastReport >= 1_000) {
                        lastReport = elapsed
                        if (isWatchVisible.get()) publish(true, if (lastOffBody.get() == 1) "Часы сняты · запись продолжается" else "Запись активна")
                    }
                    if (elapsed - lastStats >= 60_000) {
                        journal.requireSpace()
                        event("callback_stats", counters())
                        lastStats = elapsed
                        val current = power()
                        if (current.screen != lastScreen) {
                            event("screen_changed", JSONObject().put("screenOn", current.screen))
                            lastScreen = current.screen
                        }
                        if (current.percent?.let { it <= 15 } == true && current.charging != true) {
                            reason = Stop("battery_limit"); break
                        }
                        if (current.thermal?.let { it >= 4 } == true) { reason = Stop("thermal_limit"); break }
                        battery = current
                    }
                    if (elapsed - lastBattery >= 5 * 60_000) {
                        appendBattery(folder, battery, clock(), true, pending.get(), "periodic")
                        lastBattery = elapsed
                    }
                }
            }
        } catch (_: CancellationException) {
            reason = Stop("service_interrupted")
        } catch (failure: SecurityException) {
            reason = Stop("permission_error", failure)
        } catch (failure: StorageLimit) {
            reason = Stop("storage_limit", failure)
        } catch (failure: Exception) {
            reason = Stop((failure as? SensorFailure)?.code ?: "recording_error", failure)
        } finally {
            withContext(NonCancellable) {
                val completed = reason.code in setOf("user_stop", "duration_reached")
                var finalError = false
                handle?.let { active ->
                    try {
                        withContext(Dispatchers.Main.immediate) {
                            if (completed) {
                                try { withTimeoutOrNull(5_000) { active.flush() } }
                                finally { releaseSensor(active, diagnostics, folder.name) }
                            } else releaseSensor(active, diagnostics, folder.name)
                        }
                    } catch (error: Exception) {
                        finalError = true
                        event("sensor_release_failed", error = error)
                    }
                }
                queue.close()
                while (true) consume(queue.tryReceive().getOrNull() ?: break)
                try {
                    if (storageHealthy) checkpoint() else finalError = true
                } catch (error: Exception) {
                    finalError = true
                    event("final_checkpoint_failed", error = error)
                }
                if (rows.isNotEmpty()) {
                    meta.put("uncommittedRows", rows.size).put("countsMayExcludeUnflushed", true)
                    try {
                        val raw = java.io.File(folder, "measurements.jsonl")
                        if (raw.isFile) trimIncompleteLine(raw)
                    } catch (error: Exception) {
                        event("journal_tail_repair_failed", error = error)
                    }
                }
                val ended = clock()
                try {
                    battery = power()
                    appendBattery(folder, battery, ended, false, 0, "stop")
                } catch (error: Exception) {
                    event("battery_log_failed", error = error)
                }
                try {
                    journal.save(folder, meta.put("counts", counters())
                        .put("status", if (completed && !finalError) SessionState.COMPLETED.name else SessionState.INTERRUPTED.name)
                        .put("reason", if (finalError && completed) "finalization_error" else reason.code)
                        .put("endedUtc", ended.utc.toString()).put("durationMs", ended.elapsed - began.elapsed))
                } catch (error: Exception) {
                    finalError = true
                    event("final_metadata_failed", error = error)
                }
                event(reason.code, counters(), reason.error, !completed || finalError)
                publish(false, if (finalError && reason.code != "storage_limit") "Ошибка сохранения · откройте диагностику"
                    else stopMessage(reason.code))
            }
        }
    }

    private suspend fun releaseSensor(handle: SensorHandle, log: Diagnostics, session: String) {
        if (withTimeoutOrNull(5_000) { handle.close(); true } != true) throw SensorFailure("sensor_release_timeout")
        log.emit("sensor_disconnected", "sensor", session)
    }
}

internal fun stopMessage(code: String) = when (code) {
    "user_stop", "duration_reached" -> "Запись сохранена"
    "storage_limit" -> "Остановка: предел хранилища. Записанные точки сохранены."
    "battery_limit" -> "Остановка: заряд 15% или ниже"
    "thermal_limit" -> "Остановка: перегрев"
    "samsung_sdk_policy" -> "SDK_POLICY · проверьте Developer Mode"
    "permission_revoked", "permission_error", "body_permission_denied", "samsung_permission_error" -> "Проверьте разрешение на датчики"
    "hr_ibi_unsupported" -> "Samsung HR + IBI недоступен"
    "service_not_installed", "service_upgrade_required" -> "Проверьте Health Sensor Service"
    "sdk_not_in_build" -> "Samsung SDK отсутствует в сборке"
    else -> "Запись прервана · $code"
}
