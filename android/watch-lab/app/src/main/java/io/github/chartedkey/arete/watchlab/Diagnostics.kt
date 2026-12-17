package io.github.chartedkey.arete.watchlab

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

internal fun sanitized(error: Throwable): JSONObject = JSONObject()
    .put("type", error.javaClass.simpleName)
    .put("frames", JSONArray(error.stackTrace.take(12).map { frame ->
        JSONObject().put("class", frame.className).put("method", frame.methodName).put("line", frame.lineNumber)
    }))
    .put("causeTypes", JSONArray(generateSequence(error.cause) { it.cause }.take(3).map {
        it.javaClass.simpleName
    }.toList()))

internal class RotatingEvents(private val directory: File, private val maxBytes: Int = 1024 * 1024) {
    private fun file(index: Int) = File(directory, "events.$index.jsonl")

    @Synchronized
    fun append(line: String) {
        val safe = (line + "\n").toByteArray(Charsets.UTF_8)
        if (safe.size > maxBytes) throw IOException("event_size")
        if (file(0).length() + safe.size > maxBytes) {
            file(4).delete()
            for (index in 3 downTo 0) {
                val previous = file(index)
                if (previous.exists() && !previous.renameTo(file(index + 1))) throw IOException("log_rotation")
            }
        }
        file(0).appendBytes(safe)
    }

    @Synchronized
    fun snapshot(): List<String> = (4 downTo 0).flatMap { index ->
        val item = file(index)
        if (!item.isFile) emptyList() else item.useLines { lines ->
            lines.filter { runCatching { JSONObject(it) }.isSuccess }.toList()
        }
    }

    @Synchronized
    fun clear() { (0..4).forEach { file(it).delete() } }
}

internal class Diagnostics(
    scope: CoroutineScope,
    private val directory: File,
    private val now: () -> Receipt
) {
    private val writer = RotatingEvents(directory)
    private sealed interface Operation {
        data class Write(val line: String) : Operation
        data class Barrier(val clear: Boolean, val done: CompletableDeferred<Unit>) : Operation
    }
    private val queue = Channel<Operation>(64)
    private val dropped = AtomicLong()
    private val verboseUntil = AtomicLong()

    init {
        scope.launch {
            for (operation in queue) when (operation) {
                is Operation.Write -> try {
                    writer.append(operation.line)
                } catch (_: IOException) { dropped.incrementAndGet() }
                is Operation.Barrier -> {
                    if (operation.clear) {
                        writer.clear()
                        File(directory, "crash.json").delete()
                    }
                    operation.done.complete(Unit)
                }
            }
        }
    }

    fun enableVerbose() { verboseUntil.set(now().elapsed + 5 * 60_000) }

    fun emit(code: String, module: String, session: String? = null, fields: JSONObject? = null,
        error: Throwable? = null, warning: Boolean = false, verbose: Boolean = false) {
        val time = now()
        if (verbose && time.elapsed >= verboseUntil.get()) return
        val row = JSONObject().put("utc", time.utc.toString()).put("elapsedMs", time.elapsed)
            .put("severity", if (error != null) "ERROR" else if (warning) "WARN" else if (verbose) "DEBUG" else "INFO")
            .put("code", code).put("module", module).put("sessionId", session ?: JSONObject.NULL)
            .put("version", BuildConfig.VERSION_NAME).put("build", BuildConfig.SOURCE_COMMIT)
            .put("fields", fields ?: JSONObject.NULL).put("error", error?.let(::sanitized) ?: JSONObject.NULL)
            .put("droppedLogCount", dropped.get())
        if (!queue.trySend(Operation.Write(row.toString())).isSuccess) dropped.incrementAndGet()
    }

    @Synchronized
    fun recordCrash(error: Throwable) {
        val fields = sanitized(error)
        val time = now()
        val snapshot = JSONObject().put("utc", time.utc.toString()).put("elapsedMs", time.elapsed)
            .put("code", "uncaught_exception").put("severity", "ERROR").put("module", "process")
            .put("error", fields).put("version", BuildConfig.VERSION_NAME).put("build", BuildConfig.SOURCE_COMMIT)
        runCatching { atomicText(File(directory, "crash.json"), snapshot.toString()) }
    }

    fun snapshot(): List<String> = writer.snapshot()
    fun droppedCount() = dropped.get()
    fun crash(): JSONObject? = runCatching { JSONObject(File(directory, "crash.json").readText()) }.getOrNull()
    suspend fun flush() = sync(clear = false)
    suspend fun clear() = sync(clear = true)

    private suspend fun sync(clear: Boolean) {
        val done = CompletableDeferred<Unit>()
        queue.send(Operation.Barrier(clear, done))
        done.await()
    }
}

internal data class Battery(
    val percent: Int?, val charging: Boolean?, val temperatureTenthsC: Int?,
    val currentMicroA: Int?, val chargeMicroAh: Int?, val screen: Boolean, val saver: Boolean,
    val thermal: Int?, val cpuMs: Long
) {
    fun csv(time: Receipt, active: Boolean, queue: Int, stage: String): String = listOf(
        time.utc, time.elapsed, stage, nullable(percent), nullable(charging), nullable(temperatureTenthsC),
        nullable(currentMicroA), nullable(chargeMicroAh), screen, saver, nullable(thermal), active, false, cpuMs, queue
    ).joinToString(",") + "\n"

    private fun nullable(value: Any?) = value ?: "null"

    companion object {
        const val HEADER = "utc,elapsedMs,event,percent,charging,temperatureTenthsC,currentMicroA,chargeMicroAh,screenOn,powerSaver,thermalStatus,sensorActive,appWakeLock,cpuMs,queueDepth\n"
    }
}

internal fun appendBattery(folder: File, battery: Battery, time: Receipt, active: Boolean, queue: Int, stage: String) {
    val path = File(folder, "battery.csv")
    FileOutputStream(path, true).use { stream ->
        if (path.length() == 0L) stream.write(Battery.HEADER.toByteArray())
        stream.write(battery.csv(time, active, queue, stage).toByteArray())
        stream.fd.sync()
    }
}
