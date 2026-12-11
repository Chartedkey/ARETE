package io.github.chartedkey.arete.watchlab

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.time.Instant
import java.util.UUID

internal fun atomicText(destination: File, text: String) {
    val part = File(destination.parentFile, destination.name + ".part")
    FileOutputStream(part).use { output ->
        output.write(text.toByteArray(Charsets.UTF_8))
        output.fd.sync()
    }
    Files.move(part.toPath(), destination.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
}

internal class StorageLimit : java.io.IOException()

internal class Journal(private val root: File) {
    val sessions = File(root, "sessions").apply { mkdirs() }
    val outbox = File(root, "outbox").apply { mkdirs() }
    val diagnostics = File(root, "diagnostics").apply { mkdirs() }

    fun start(source: Source, time: Receipt, plan: JSONObject? = null): File {
        requireSpace()
        val folder = File(sessions, UUID.randomUUID().toString())
        check(folder.mkdir())
        save(folder, JSONObject().put("schemaVersion", if (plan == null) 1 else 2).put("plan", plan).put("sessionId", folder.name)
            .put("source", source.name).put("status", SessionState.RECORDING.name)
            .put("startedUtc", time.utc.toString()).put("startedElapsedMs", time.elapsed))
        return folder
    }

    fun requireSpace() {
        checkpointSpace()
        if (totalSessionBytes() >= 64L * 1024 * 1024) throw StorageLimit()
    }

    fun checkpointSpace() {
        if (root.usableSpace < 16L * 1024 * 1024) throw StorageLimit()
    }

    private fun totalSessionBytes() = sessions.walkTopDown().filter(File::isFile).sumOf(File::length)

    fun save(folder: File, metadata: JSONObject) = atomicText(File(folder, "session.json"), metadata.toString())
    fun saveQuality(folder: File, quality: JSONObject) = atomicText(File(folder, "quality_5m.json"), quality.toString())
    fun read(folder: File) = JSONObject(File(folder, "session.json").readText())

    fun recent(): File? = sessions.listFiles()?.filter { File(it, "session.json").isFile }
        ?.maxByOrNull { File(it, "session.json").lastModified() }

    fun append(folder: File, rows: List<JSONObject>) {
        if (rows.isEmpty()) return
        FileOutputStream(File(folder, "measurements.jsonl"), true).use { file ->
            val buffer = file.buffered()
            for (row in rows) {
                buffer.write(row.toString().toByteArray(Charsets.UTF_8))
                buffer.write('\n'.code)
            }
            buffer.flush()
            file.fd.sync()
        }
    }

    fun outboundArchives(): List<File> = outbox.listFiles().orEmpty().flatMap { item ->
        if (item.isDirectory && item.name.startsWith("group-")) item.listFiles().orEmpty().asList() else listOf(item)
    }.filter { it.isFile && it.extension == "zip" && digestPattern.matches(it.nameWithoutExtension) }

    fun clearAbandonedExports() {
        outbox.listFiles().orEmpty().filter { it.isDirectory && it.name.startsWith(".export-") }
            .forEach { it.deleteRecursively() }
    }

    fun recover(): List<String> = sessions.listFiles().orEmpty().filter {
        File(it, "session.json").isFile
    }.mapNotNull { folder ->
        val meta = read(folder)
        if (meta.getString("status") != SessionState.RECORDING.name) return@mapNotNull null
        val raw = File(folder, "measurements.jsonl")
        val source = Source.valueOf(meta.getString("source"))
        val stats = SessionStats(source)
        val quality = meta.optJSONObject("plan")?.let { plan ->
            Quality(RecordingWindow(Receipt(Instant.parse(meta.getString("startedUtc")), meta.getLong("startedElapsedMs")),
                RecordingPlan.restore(plan)), source)
        }
        var lastElapsed: Long? = null
        if (raw.isFile) {
            trimIncompleteLine(raw)
            raw.useLines { lines ->
                for (line in lines) {
                    val row = JSONObject(line)
                    val point = Point.read(row)
                    stats.accept(point)
                    lastElapsed = row.getLong("receivedElapsedMs")
                    if (quality != null) {
                        val receipt = Receipt(Instant.parse(row.getString("receivedUtc")), row.getLong("receivedElapsedMs"))
                        quality.add(point, PointTiming.read(row), receipt, row.getLong("batch"),
                            row.getInt("batchSize"), row.getBoolean("exactDuplicate"))
                    }
                }
            }
        }
        if (quality != null) saveQuality(folder, quality.json()
            .put("screenSegmentsBasis", "timeline unavailable after interruption; per-sample screen observations preserved")
            .put("screenSegments", JSONObject.NULL))
        val rowsInFile = if (quality == null) stats.rows else stats.received
        val persisted = meta.optJSONObject("counts")
        val counts = if (persisted?.optLong("storedRows") == rowsInFile) persisted else stats.json()
            .put("storedRows", rowsInFile)
        quality?.let {
            val (hr, ibi) = it.validCounts()
            counts.put("validWithinWindowHr", hr).put("validWithinWindowIbi", ibi)
        }
        save(folder, meta.put("status", SessionState.INTERRUPTED.name).put("reason", "process_interrupted")
            .put("recoveredUtc", Instant.now().toString()).put("counts", counts)
            .put("finalizationState", if (meta.has("finalizationState")) "INTERRUPTED" else null)
            .put("durationMs", lastElapsed?.minus(meta.getLong("startedElapsedMs"))?.coerceAtLeast(0)
                ?: JSONObject.NULL).put("countsMayExcludeUnflushed", true))
        folder.name
    }
}

internal fun trimIncompleteLine(file: File) {
    RandomAccessFile(file, "rw").use { reader ->
        var position = reader.length()
        val block = ByteArray(4096)
        while (position > 0) {
            val count = minOf(position, block.size.toLong()).toInt()
            position -= count
            reader.seek(position)
            reader.readFully(block, 0, count)
            for (index in count - 1 downTo 0) {
                if (block[index] == '\n'.code.toByte()) {
                    reader.setLength(position + index + 1)
                    reader.fd.sync()
                    return
                }
            }
        }
        reader.setLength(0)
        reader.fd.sync()
    }
}
