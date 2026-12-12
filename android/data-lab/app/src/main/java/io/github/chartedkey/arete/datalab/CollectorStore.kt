package io.github.chartedkey.arete.datalab

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FilterOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private const val SCHEMA_VERSION = 1
private const val CAPTURE_LIMIT = 192L * 1024 * 1024
private const val ARCHIVE_LIMIT = 256L * 1024 * 1024
private const val STORE_LIMIT = 768L * 1024 * 1024

internal data class CollectorRun(val id: String, val created: Instant, val window: NightWindow)
internal data class ReviewEntry(val channel: String, val id: String, val label: String, val unit: String, val report: JSONObject) {
    val status get() = Availability.valueOf(report.getString("status"))
}

internal data class ManualValue(
    val id: String = UUID.randomUUID().toString(),
    val label: String = "",
    val value: String = "",
    val unit: String = "",
    val method: String = "",
    val scale: String = "",
    val context: String = "",
    val notes: String = "",
    val comparison: Boolean = false,
    val screenshots: Set<String> = emptySet()
) {
    fun json(window: NightWindow) = obj("id" to id, "label" to label, "value" to value.takeIf(String::isNotBlank)?.toBigDecimal(),
        "unit" to unit, "method" to method.ifBlank { null }, "scale" to scale.ifBlank { null },
        "valueContext" to context.ifBlank { null }, "notes" to notes.ifBlank { null }, "role" to if (comparison) "vendor_ui_comparison" else "manual_supplement",
        "provenance" to "manual_vendor_ui", "enteredAt" to Instant.now(), "wakeDate" to window.wake,
        "intervalStart" to window.start, "intervalEnd" to window.end, "screenshots" to JSONArray(screenshots.sorted()))

    companion object {
        fun read(item: JSONObject) = ManualValue(item.getString("id"), item.getString("label"),
            item.string("value").orEmpty(), item.getString("unit"), item.string("method").orEmpty(), item.string("scale").orEmpty(),
            item.string("valueContext").orEmpty(), item.string("notes").orEmpty(),
            item.string("role") == "vendor_ui_comparison", item.getJSONArray("screenshots").let { array ->
                (0 until array.length()).mapTo(mutableSetOf(), array::getString)
            })
    }
}

internal class CollectorStore(root: File, private val version: String, private val versionCode: Int, private val build: String) {
    private val work = root.resolve("runs")
    private val exports = root.resolve("exports")
    private fun dir(run: CollectorRun) = work.resolve(run.id)
    private fun deviceDir(run: CollectorRun, device: CollectorDevice) = dir(run).resolve(device.name)
    private fun manualDir(run: CollectorRun, device: CollectorDevice) = deviceDir(run, device).resolve("manual")
    private fun exportDir(run: CollectorRun, device: CollectorDevice) = exports.resolve(run.id).resolve(device.name)

    private fun invalidateExport(run: CollectorRun, device: CollectorDevice) {
        val folder = exportDir(run, device)
        if (folder.exists()) check(folder.deleteRecursively())
        // Remove the shared URI location used by 0.2.0 without touching any exported user files.
        val legacy = exports.resolve(run.id).resolve("${device.filename}_${run.window.wake}.zip")
        if (legacy.exists()) check(legacy.delete())
    }
    private fun validKey(value: String) = value.matches(Regex("[a-zA-Z0-9_-]{1,80}"))
    private fun imageName(value: String) = value.matches(Regex("[a-f0-9-]{36}\\.(png|jpg|webp)"))

    fun create(window: NightWindow): CollectorRun {
        checkSpace(0)
        val run = CollectorRun(UUID.randomUUID().toString(), Instant.now(), window)
        atomic(dir(run).resolve("window.json"), obj("createdAt" to run.created, "window" to window.json()).toString())
        return run
    }

    fun history(): List<CollectorRun> = work.listFiles().orEmpty().filter { it.isDirectory && validKey(it.name) }
        .mapNotNull { folder ->
            runCatching {
                val record = JSONObject(folder.resolve("window.json").readText())
                val range = record.getJSONObject("window")
                CollectorRun(folder.name, Instant.parse(record.getString("createdAt")),
                    NightWindow.parse(range.getString("wakeDate"), range.getString("timezone"),
                        range.getString("requestedLocalStart"), range.getString("requestedLocalEnd"),
                        Instant.parse(range.getString("endUtc"))))
            }.getOrNull()
        }.sortedByDescending { it.created }

    private fun reportFile(run: CollectorRun, device: CollectorDevice, channel: String, metric: String): File {
        require(validKey(channel) && validKey(metric))
        return deviceDir(run, device).resolve("channels/$channel/$metric/report.json")
    }

    fun reviews(run: CollectorRun, device: CollectorDevice): List<ReviewEntry> =
        deviceDir(run, device).resolve("channels").listFiles().orEmpty().sortedBy { it.name }.flatMap { channel ->
            channel.listFiles().orEmpty().sortedBy { it.name }.mapNotNull { metric ->
                val data = metric.resolve("report.json")
                if (!data.isFile) return@mapNotNull null
                val report = JSONObject(data.readText())
                ReviewEntry(channel.name, metric.name, report.getString("label"), report.getString("unit"), report)
            }
        }

    suspend fun collect(
        run: CollectorRun, source: CollectorSource, retry: Boolean, progress: (String) -> Unit
    ) {
        invalidateExport(run, source.device)
        for (metric in source.metrics) {
            val report = reportFile(run, source.device, source.channel, metric.id)
            if (!report.isFile) atomic(report, MetricCapture(Availability.NOT_ATTEMPTED).json()
                .put("label", metric.label).put("unit", metric.unit).toString())
        }
        for (metric in source.metrics) {
            currentCoroutineContext().ensureActive()
            val report = reportFile(run, source.device, source.channel, metric.id)
            val previous = report.takeIf { it.isFile }?.readText()?.let(::JSONObject)
            if (retry && previous?.string("status") in setOf("READY", "EMPTY", "UNSUPPORTED", "STALE")) continue
            progress(metric.label)
            val folder = checkNotNull(report.parentFile)
            val attempt = folder.resolve("attempt-" + UUID.randomUUID())
            var written = 0L
            var committedRows = 0
            val result = captureMetric(source, metric, run.window) { page, raw, rows ->
                val rawText = raw.toString()
                val rawBytes = rawText.toByteArray().size
                val decodedSize = rows.sumOf { it.toString().toByteArray().size.toLong() + 1 }
                checkSpace(rawBytes + decodedSize)
                if (written + rawBytes + decodedSize > CAPTURE_LIMIT || rawBytes > 16 * 1024 * 1024) {
                    throw CollectorFailure(Availability.ERROR, "storage_limit")
                }
                check(attempt.mkdirs() || attempt.isDirectory)
                val pageName = "%04d".format(java.util.Locale.ROOT, page)
                atomic(attempt.resolve("$pageName.json"), rawText)
                atomic(attempt.resolve("$pageName.jsonl")) { output ->
                    output.bufferedWriter().use { writer ->
                        rows.forEach { row ->
                            writer.write(row.toString())
                            writer.newLine()
                        }
                    }
                }
                written += rawBytes + decodedSize
                committedRows += rows.size
                if (previous?.string("attempt") == null) {
                    atomic(report, MetricCapture(Availability.PARTIAL, page, committedRows,
                        reason = "collection_interrupted_or_running").json()
                        .put("attempt", attempt.name).put("label", metric.label).put("unit", metric.unit).toString())
                }
            }
            val saved = result.json().put("label", metric.label).put("unit", metric.unit)
                .put("capturedAt", Instant.now().toString())
            // Keep the earlier usable capture if retry produced fewer pages or failed before any usable data.
            val keepPrevious = previous != null && result.status !in setOf(Availability.READY, Availability.EMPTY, Availability.STALE) &&
                (previous.optInt("pages") > result.pages || previous.optInt("records") > result.rows)
            if (keepPrevious) {
                atomic(report, previous!!.put("lastAttempt", saved).toString())
            } else {
                if (result.pages > 0) saved.put("attempt", attempt.name)
                atomic(report, saved.toString())
            }
            val retained = if (keepPrevious) previous?.string("attempt") else saved.string("attempt")
            folder.listFiles().orEmpty().filter { it.isDirectory && it.name.startsWith("attempt-") && it.name != retained }
                .forEach { it.deleteRecursively() }
            if (result.status == Availability.CANCELLED) currentCoroutineContext().ensureActive()
        }
    }

    suspend fun rederiveSamsung(original: CollectorRun, acceptedModel: String?, ownerUsedWatch: Boolean): CollectorRun {
        val records = reviews(original, CollectorDevice.SAMSUNG).filter {
            it.channel == SAMSUNG_COLLECTOR && it.report.string("attempt") != null
        }
        if (records.isEmpty()) throw CollectorFailure(Availability.UNSUPPORTED, "saved_samsung_fields_missing")
        val bytes = dir(original).walkTopDown().filter(File::isFile).sumOf(File::length)
        checkSpace(bytes)
        val rebuilt = create(original.window)
        try {
            check(dir(original).copyRecursively(dir(rebuilt), overwrite = true))
            atomic(dir(rebuilt).resolve("window.json"), obj("createdAt" to rebuilt.created,
                "window" to rebuilt.window.json(), "derivedFrom" to original.id).toString())
            for (record in records) {
                currentCoroutineContext().ensureActive()
                val report = reportFile(rebuilt, CollectorDevice.SAMSUNG, record.channel, record.id)
                val attempt = checkNotNull(report.parentFile).resolve(checkNotNull(record.report.string("attempt")))
                val files = attempt.listFiles().orEmpty().filter {
                    it.extension == "json" && it.nameWithoutExtension.toIntOrNull()?.let { n -> n in 1..record.report.optInt("pages") } == true
                }.sorted()
                if (files.isEmpty()) continue
                var rows = 0
                var excluded = 0
                val counts = mutableMapOf<String, Int>()
                val mappings = mutableSetOf<String>()
                files.forEach { page ->
                    currentCoroutineContext().ensureActive()
                    val data = JSONObject(page.readText())
                    require(data.string("representation") == "serialized_sdk_typed_records")
                    val normalized = normalizeSamsungPage(data, null, acceptedModel, ownerUsedWatch)
                    rows += normalized.rows.size
                    excluded += normalized.excludedByProvenance
                    mappings += normalized.mappings
                    normalized.provenanceCounts.forEach { (key, count) -> counts[key] = (counts[key] ?: 0) + count }
                    atomic(attempt.resolve(page.nameWithoutExtension + ".jsonl")) { sink ->
                        sink.bufferedWriter().use { writer -> normalized.rows.forEach { writer.appendLine(it.toString()) } }
                    }
                }
                val status = when (record.status) {
                    Availability.READY, Availability.EMPTY -> if (rows > 0) Availability.READY else Availability.EMPTY
                    else -> record.status
                }
                val updated = JSONObject(record.report.toString())
                    .put("status", status.name).put("records", rows).put("excludedByProvenance", excluded)
                    .put("mappings", JSONArray(mappings.sorted())).put("provenanceCounts", JSONObject(counts))
                    .put("rederivedFromSavedRaw", true)
                if (status == Availability.READY) updated.put("reason", JSONObject.NULL)
                atomic(report, updated.toString())
            }
            return rebuilt
        } catch (error: Exception) {
            dir(rebuilt).deleteRecursively()
            throw error
        }
    }

    fun delete(run: CollectorRun) {
        check(dir(run).deleteRecursively())
        check(exports.resolve(run.id).deleteRecursively())
    }

    fun manual(run: CollectorRun, device: CollectorDevice): List<ManualValue> =
        manualDir(run, device).resolve("values.json").takeIf(File::isFile)?.let {
            JSONArray(it.readText()).objects().map(ManualValue::read).toList()
        }.orEmpty()

    fun saveManual(run: CollectorRun, device: CollectorDevice, edit: ManualValue, remove: Boolean = false) {
        require(validKey(edit.id))
        val valuesFile = manualDir(run, device).resolve("values.json")
        val rows = if (valuesFile.isFile) JSONArray(valuesFile.readText()).objects().toList() else emptyList()
        require(rows.size < 100 || rows.any { it.string("id") == edit.id })
        val kept = rows.filter { it.string("id") != edit.id }
        val value = if (remove) null else {
            require(edit.label.isNotBlank())
            val numericValue = edit.value.takeIf(String::isNotBlank)?.toBigDecimal()
            require(numericValue == null || (numericValue.precision() <= 20 && numericValue.scale() in -12..12))
            require(edit.screenshots.all { imageName(it) && manualDir(run, device).resolve("screenshots/$it").isFile })
            edit.json(run.window)
        }
        invalidateExport(run, device)
        atomic(valuesFile, JSONArray(kept + listOfNotNull(value)).toString())
    }

    fun screenshots(run: CollectorRun, device: CollectorDevice): List<String> =
        manualDir(run, device).resolve("screenshots").listFiles().orEmpty().filter { it.isFile && imageName(it.name) }
            .sortedBy { it.lastModified() }.map { it.name }

    fun addScreenshot(run: CollectorRun, device: CollectorDevice, bytes: ByteArray): String {
        checkSpace(bytes.size.toLong())
        require(screenshots(run, device).size < 20)
        val extension = when {
            bytes.size > 8 && bytes.copyOfRange(0, 8).collectorHex() == "89504e470d0a1a0a" -> "png"
            bytes.size > 3 && bytes.copyOfRange(0, 3).collectorHex() == "ffd8ff" -> "jpg"
            bytes.size > 12 && bytes.copyOfRange(0, 4).decodeToString() == "RIFF" &&
                bytes.copyOfRange(8, 12).decodeToString() == "WEBP" -> "webp"
            else -> throw IllegalArgumentException()
        }
        val name = "${UUID.randomUUID()}.$extension"
        invalidateExport(run, device)
        atomic(manualDir(run, device).resolve("screenshots/$name")) { it.write(bytes) }
        return name
    }

    fun removeScreenshot(run: CollectorRun, device: CollectorDevice, name: String) {
        require(imageName(name))
        manual(run, device).filter { name in it.screenshots }.forEach {
            saveManual(run, device, it.copy(screenshots = it.screenshots - name))
        }
        invalidateExport(run, device)
        manualDir(run, device).resolve("screenshots/$name").delete()
    }

    fun context(run: CollectorRun): JSONObject = dir(run).resolve("context.json").takeIf(File::isFile)
        ?.let { JSONObject(it.readText()) } ?: JSONObject()

    fun saveContext(run: CollectorRun, fields: JSONObject, consent: Boolean) {
        CollectorDevice.entries.forEach { invalidateExport(run, it) }
        atomic(dir(run).resolve("context.json"), obj("consent" to consent,
            "fields" to fields, "enteredAt" to Instant.now(), "provenance" to "manual_owner_context").toString())
    }

    suspend fun archive(run: CollectorRun, device: CollectorDevice): File {
        val status = reviews(run, device)
        val filename = "${device.filename}_${run.window.wake}.zip"
        invalidateExport(run, device)
        val output = exportDir(run, device).resolve(UUID.randomUUID().toString()).resolve(filename)
        val budget = minOf(checkSpace(0), ARCHIVE_LIMIT)
        val coroutine = currentCoroutineContext()
        atomic(output) { fileStream ->
            ZipOutputStream(LimitedZipOutput(fileStream, budget).buffered()).use { zip ->
                val checksums = linkedMapOf<String, String>()
                fun entry(name: String, write: (OutputStream) -> Unit) {
                    coroutine.ensureActive()
                    zip.putNextEntry(ZipEntry(name))
                    val hash = MessageDigest.getInstance("SHA-256")
                    write(DigestOutputStream(zip, hash))
                    zip.closeEntry()
                    checksums[name] = hash.digest().collectorHex()
                }
                fun json(name: String, value: Any) = entry(name) { it.write(value.toString().toByteArray()) }
                val listed = status.map { entry ->
                    JSONObject(entry.report.toString()).apply { remove("attempt") }
                        .put("channel", entry.channel).put("metric", entry.id)
                }.ifEmpty {
                    listOf(MetricCapture(Availability.NOT_ATTEMPTED).json().put("channel", "none").put("metric", "all"))
                }
                json("manifest.json", obj("schemaVersion" to SCHEMA_VERSION, "appVersion" to version,
                    "versionCode" to versionCode, "sourceCommit" to build, "captureTimeUtc" to run.created,
                    "exportTimeUtc" to Instant.now(), "captureId" to run.id,
                    "derivedFrom" to JSONObject(dir(run).resolve("window.json").readText()).string("derivedFrom"),
                    "window" to run.window.json(),
                    "requestedDevice" to device.label, "provider" to device.name.lowercase(),
                    "metricAvailability" to JSONArray(listed), "timeSelection" to "selected UTC window; whole overlapping sleep sessions; vendor daily summaries labelled",
                    "sourcePolicy" to "channels separate; Samsung app summaries may have unknown measured device; other measurements retained only in raw; Garmin account scope is not device proof"))
                json("diagnostics.json", obj("schemaVersion" to SCHEMA_VERSION, "metrics" to JSONArray(listed),
                    "rawRepresentations" to JSONArray(listOf("redacted_vendor_response", "serialized_sdk_typed_records"))))
                // Group aliases for Samsung's linked SpO2 and cutaneous temperature before deduplication.
                status.groupBy { it.channel to canonicalSamsungMetric(it.id) }.forEach { (key, metrics) ->
                    val (channel, metric) = key
                    val seen = hashSetOf<String>()
                    val pages = metrics.flatMap { item ->
                        val attempt = item.report.string("attempt")?.takeIf(::validKey)
                        val path = reportFile(run, device, channel, item.id).parentFile
                        val files = attempt?.let { path?.resolve(it)?.listFiles() }.orEmpty().filter {
                            val page = it.nameWithoutExtension.toIntOrNull()
                            page != null && page in 1..item.report.optInt("pages")
                        }
                        files.filter { it.extension == "json" }.sorted().forEach { raw ->
                            entry("raw/$channel/${item.id}/${raw.name}") { sink -> raw.inputStream().use { it.copyTo(sink) } }
                        }
                        files.filter { it.extension == "jsonl" }.sorted()
                    }
                    if (pages.isNotEmpty()) entry("normalized/$channel/$metric.jsonl") { sink ->
                        pages.forEach { page ->
                            page.forEachLine { line ->
                                coroutine.ensureActive()
                                val row = JSONObject(line)
                                val identity = rowIdentity(row)
                                if (seen.add(identity)) {
                                    sink.write(line.toByteArray())
                                    sink.write(10)
                                }
                            }
                        }
                    }
                }
                val manual = manualDir(run, device)
                val values = manual.resolve("values.json")
                if (values.isFile) entry("manual/values.json") { out -> values.inputStream().use { it.copyTo(out) } }
                screenshots(run, device).forEach { image ->
                    entry("manual/screenshots/$image") { out ->
                        manual.resolve("screenshots/$image").inputStream().use { it.copyTo(out) }
                    }
                }
                val context = context(run)
                if (context.optBoolean("consent")) json("manual/common_context.json", context)
                val checksumText = checksums.entries.joinToString("\n", postfix = "\n") { (name, sha) -> "$sha  $name" }
                entry("checksums.sha256") { it.write(checksumText.toByteArray()) }
            }
        }
        return output
    }

    private fun checkSpace(additional: Long): Long {
        val existing = work.walkTopDown().filter(File::isFile).sumOf(File::length) +
            exports.walkTopDown().filter(File::isFile).sumOf(File::length)
        val volume = checkNotNull(work.parentFile)
        check(volume.mkdirs() || volume.isDirectory)
        val remaining = minOf(STORE_LIMIT - existing, volume.usableSpace - 48L * 1024 * 1024)
        if (additional > remaining) throw CollectorFailure(Availability.ERROR, "storage_limit")
        return remaining
    }
}

private class LimitedZipOutput(output: OutputStream, private var remaining: Long) : FilterOutputStream(output) {
    override fun write(value: Int) {
        reserve(1)
        out.write(value)
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        reserve(length)
        out.write(bytes, offset, length)
    }

    private fun reserve(length: Int) {
        if (length > remaining) throw CollectorFailure(Availability.ERROR, "storage_limit")
        remaining -= length
    }
}

private fun rowIdentity(row: JSONObject): String {
    val origin = row.opt("source")?.toString()
    val key = row.string("recordId")
    val version = row.string("version")
    val fields = row.opt("vendorFields")
    return digest(obj("origin" to origin, "id" to key, "version" to version,
        "start" to row.opt("startUtc"), "end" to row.opt("endUtc"), "date" to row.opt("vendorDate"),
        "method" to row.opt("method"), "value" to row.opt("value"),
        "content" to fields.takeIf { key == null || version == null }).toString().toByteArray())
}

internal fun atomic(path: File, text: String) = atomic(path) { it.write(text.toByteArray()) }

internal fun atomic(path: File, write: (OutputStream) -> Unit) {
    val parent = checkNotNull(path.parentFile)
    check(parent.mkdirs() || parent.isDirectory)
    val temporary = File.createTempFile(".write-", ".tmp", parent)
    try {
        temporary.outputStream().use(write)
        Files.move(temporary.toPath(), path.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        temporary.delete()
    }
}
