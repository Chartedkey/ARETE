package io.github.chartedkey.arete.watchlab

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipOutputStream
import java.util.zip.ZipEntry

private const val OUTBOX_LIMIT = 96L * 1024 * 1024
internal const val RAW_PART_BYTES = 8L * 1024 * 1024

internal class DiagnosticArchive(private val journal: Journal, private val diagnostics: Diagnostics) {
    fun create(manifest: JSONObject, folder: File?, includeRaw: Boolean): List<File> {
        val summary = folder?.let(journal::read) ?: JSONObject().put("status", "no_session")
        val staging = Files.createTempDirectory(journal.outbox.toPath(), ".export-").toFile()
        val outboxGroup = File(journal.outbox, "group-" + UUID.randomUUID())
        try {
            val archives = if (includeRaw) {
                val raw = File(checkNotNull(folder), "measurements.jsonl")
                require(raw.isFile && raw.length() > 0 && summary.optString("status") != SessionState.RECORDING.name)
                rawParts(staging, manifest, summary, raw)
            } else listOf(diagnostic(staging, manifest, summary, folder))
            check(journal.outboundArchives().sumOf(File::length) + archives.sumOf(File::length) <= OUTBOX_LIMIT) {
                "outbox_limit"
            }
            Files.move(staging.toPath(), outboxGroup.toPath(), ATOMIC_MOVE)
            return archives.map { File(outboxGroup, it.name) }
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun diagnostic(directory: File, manifest: JSONObject, summary: JSONObject, folder: File?): File {
        val sessionId = folder?.name
        val records = diagnostics.snapshot().filter { line ->
            sessionId == null || JSONObject(line).optString("sessionId") == sessionId
        }
        val errors = records.asReversed().asSequence().map(::JSONObject)
            .filter { it.optString("severity") == "ERROR" }.take(100).toList().asReversed()
        val errorsJson = JSONObject().put("recentErrors", JSONArray(errors))
            .put("crash", diagnostics.crash() ?: JSONObject.NULL)
        return zip(directory) {
            text("manifest.json", manifest.put("containsRaw", false).toString())
            entry("events.jsonl") { emit ->
                for (line in records) {
                    val bytes = (line + "\n").toByteArray()
                    emit(bytes, bytes.size)
                }
            }
            text("session_summary.json", summary.toString())
            val battery = folder?.let { File(it, "battery.csv") }
            if (battery?.isFile == true) file("battery.csv", battery) else text("battery.csv", Battery.HEADER)
            text("errors.json", errorsJson.toString())
            val quality = folder?.let { File(it, "quality_5m.json") }
            if (quality?.isFile == true) file("quality_5m.json", quality)
        }
    }

    private fun rawParts(directory: File, manifest: JSONObject, summary: JSONObject, raw: File): List<File> {
        val total = raw.length()
        val count = ((total + RAW_PART_BYTES - 1) / RAW_PART_BYTES).toInt()
        val wholeHash = raw.sha256()
        val session = summary.getString("sessionId")
        return raw.inputStream().buffered().use { input ->
            (0 until count).map { index ->
                val offset = index * RAW_PART_BYTES
                val length = minOf(RAW_PART_BYTES, total - offset)
                val entryName = if (count == 1) "measurements.jsonl" else "measurements.part-${index + 1}"
                val details = JSONObject().put("sessionId", session).put("part", index + 1).put("parts", count)
                    .put("entry", entryName).put("offsetBytes", offset).put("partBytes", length)
                    .put("totalBytes", total).put("measurementsSha256", wholeHash)
                zip(directory) {
                    text("manifest.json", JSONObject(manifest.toString()).put("containsRaw", true)
                        .put("rawArchive", details).toString())
                    text("session_summary.json", summary.toString())
                    entry(entryName) { emit -> copy(input, length, emit) }
                }
            }
        }
    }

    private fun zip(directory: File, write: ArchiveEntries.() -> Unit): File {
        val part = File.createTempFile("archive-", ".part", directory)
        try {
            FileOutputStream(part).use { storage ->
                ZipOutputStream(storage.buffered()).use { zip ->
                    ArchiveEntries(zip).apply(write).finish()
                    zip.finish()
                    zip.flush()
                    storage.fd.sync()
                }
            }
            require(part.length() in 1..ZIP_LIMIT) { "zip_size" }
            val file = File(directory, part.sha256() + ".zip")
            Files.move(part.toPath(), file.toPath(), ATOMIC_MOVE)
            return file
        } finally {
            part.delete()
        }
    }
}

private class ArchiveEntries(private val zip: ZipOutputStream) {
    private val checksums = linkedMapOf<String, String>()

    fun entry(name: String, write: ((ByteArray, Int) -> Unit) -> Unit) {
        val checksum = MessageDigest.getInstance("SHA-256")
        zip.putNextEntry(ZipEntry(name))
        write { bytes, count ->
            zip.write(bytes, 0, count)
            checksum.update(bytes, 0, count)
        }
        zip.closeEntry()
        checksums[name] = checksum.digest().joinToString("") { "%02x".format(it) }
    }

    fun text(name: String, value: String) {
        val bytes = value.toByteArray()
        entry(name) { emit -> emit(bytes, bytes.size) }
    }

    fun file(name: String, file: File) {
        entry(name) { emit -> file.inputStream().buffered().use { copy(it, file.length(), emit) } }
    }

    fun finish() = text("checksums.sha256", checksums.entries.joinToString("\n", postfix = "\n") { (name, value) ->
        "$value  $name"
    })
}

private fun copy(input: InputStream, length: Long, emit: (ByteArray, Int) -> Unit) {
    val buffer = ByteArray(32_768)
    var remaining = length
    while (remaining > 0) {
        val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
        check(count > 0) { "file_ended_during_export" }
        emit(buffer, count)
        remaining -= count
    }
}
