package io.github.chartedkey.arete.watchlab

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest
import java.util.zip.ZipOutputStream
import java.util.zip.ZipEntry

internal class DiagnosticArchive(private val journal: Journal, private val diagnostics: Diagnostics) {
    fun create(manifest: JSONObject, folder: File?, includeRaw: Boolean): File {
        val summary = folder?.let(journal::read) ?: JSONObject().put("status", "no_session")
        val raw = folder?.let { File(it, "measurements.jsonl") }
        val rawRequested = includeRaw && raw?.isFile == true
        if (includeRaw) require(rawRequested && summary.optString("status") != SessionState.RECORDING.name)
        require(journal.outbox.listFiles().orEmpty().filter { it.extension == "zip" }.sumOf(File::length) < 24 * 1024 * 1024) {
            "outbox_limit"
        }
        val records = diagnostics.snapshot()
        val errors = records.asSequence().map(::JSONObject)
            .filter { it.optString("severity") == "ERROR" }.toList().takeLast(100)
        val errorsJson = JSONObject().put("recentErrors", JSONArray(errors))
            .put("crash", diagnostics.crash() ?: JSONObject.NULL)
        val part = File.createTempFile("export-", ".part", journal.outbox)
        try {
            val checksums = linkedMapOf<String, String>()
            FileOutputStream(part).use { storage ->
                ZipOutputStream(storage.buffered()).use { zip ->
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
                    fun file(name: String, path: File) {
                        entry(name) { emit ->
                            path.inputStream().buffered().use { input ->
                                val buffer = ByteArray(32_768)
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    emit(buffer, count)
                                }
                            }
                        }
                    }
                    text("manifest.json", manifest.put("containsRaw", rawRequested).toString())
                    text("events.jsonl", records.joinToString("\n", postfix = "\n"))
                    text("session_summary.json", summary.toString())
                    val battery = folder?.let { File(it, "battery.csv") }
                    if (battery?.isFile == true) file("battery.csv", battery) else text("battery.csv", Battery.HEADER)
                    text("errors.json", errorsJson.toString())
                    if (rawRequested) file("measurements.jsonl", checkNotNull(raw))
                    text("checksums.sha256", checksums.entries.joinToString("\n", postfix = "\n") { (name, value) ->
                        "$value  $name"
                    })
                    zip.finish()
                    zip.flush()
                    storage.fd.sync()
                }
            }
            require(part.length() in 1..ZIP_LIMIT) { "zip_size" }
            val result = File(journal.outbox, part.sha256() + ".zip")
            if (!result.exists()) Files.move(part.toPath(), result.toPath(), ATOMIC_MOVE)
            return result
        } finally {
            part.delete()
        }
    }
}
