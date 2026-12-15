package io.github.chartedkey.arete.research

import io.github.chartedkey.arete.research.connectors.garmin.*
import io.github.chartedkey.arete.research.connectors.coros.COROS_ARCHIVE_MEDIA
import io.github.chartedkey.arete.research.connectors.googlehealth.*
import io.github.chartedkey.arete.research.core.*
import io.github.chartedkey.arete.research.data.*
import java.io.*
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

internal data class ExportSelection(
    val first: LocalDate, val last: LocalDate, val sources: Map<SourceId, String>,
    val metrics: Set<MetricId>, val workouts: List<TrainingEntry>,
    val fit: Boolean = false, val api: Boolean = false,
) {
    init {
        require(first <= last && sources.isNotEmpty())
        require(metrics.isNotEmpty() || workouts.isNotEmpty())
        require(workouts.all { it.key.source in sources && it.date?.let { date -> date in first..last } == true })
        require(!fit || workouts.isNotEmpty())
    }
}

internal class Csv(private val writer: Writer) {
    var count = 0L
        private set

    fun row(vararg fields: Any?) {
        fields.forEachIndexed { index, field ->
            if (index != 0) writer.write(",")
            val text = field?.toString().orEmpty()
            if (text.any { it == ',' || it == '"' || it == '\r' || it == '\n' }) {
                writer.write("\"" + text.replace("\"", "\"\"") + "\"")
            } else writer.write(text)
        }
        writer.write("\r\n")
        count++
    }
}

internal class ArchiveWriter(private val zip: ZipOutputStream) {
    private val files = JSONArray()
    suspend fun entry(path: String, write: suspend (OutputStream) -> Long) {
        val hash = MessageDigest.getInstance("SHA-256")
        zip.putNextEntry(ZipEntry(path))
        val records = write(DigestOutputStream(zip, hash))
        zip.closeEntry()
        files.put(JSONObject().put("path", path).put("records", records)
            .put("sha256", hash.digest().joinToString("") { "%02x".format(it) }))
    }

    suspend fun csv(path: String, write: suspend Csv.() -> Unit) = entry(path) { stream ->
        val buffer = stream.bufferedWriter(Charsets.UTF_8)
        val csv = Csv(buffer)
        csv.write()
        buffer.flush()
        csv.count - 1
    }

    fun finish(metadata: JSONObject) {
        zip.putNextEntry(ZipEntry("manifest.json"))
        zip.write(metadata.put("format", "arete-research").put("version", 1)
            .put("files", files).toString(2).encodeToByteArray())
        zip.closeEntry()
    }
}

internal data class WorkoutWindow(val id: Int, val start: Instant, val end: Instant)
// Only inspect windows which could contain the instant, even for years of activities.
internal class WorkoutIndex(windows: List<WorkoutWindow>) {
    private val byStart = windows.sortedBy { it.start }
    private val latestEnd = byStart.runningFold(Instant.MIN) { end, window -> maxOf(end, window.end) }

    fun related(time: Instant): String {
        var low = 0
        var high = byStart.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (byStart[middle].start <= time) low = middle + 1 else high = middle
        }
        val matches = mutableListOf<Int>()
        while (low > 0 && latestEnd[low] > time) {
            val candidate = byStart[--low]
            if (time < candidate.end) matches.add(candidate.id)
        }
        return matches.sorted().joinToString("|")
    }
}

private val civilResources = HealthResource.entries.filter { it.time == HealthTime.DAILY || it.time == HealthTime.ROLLUP }
    .map { "google-health.${it.path}." }

internal fun ExportPoint.observedTime(): String? = when {
    sample != null -> sample
    civilResources.any(metric::startsWith) -> null
    (metric.startsWith("garmin.") || metric.startsWith("coros.")) && end == null && startOffset == null && start == "${date}T00:00:00Z" -> null
    else -> start
}

internal fun Csv.measurement(source: String, point: ExportPoint, related: String, api: Boolean) = with(point) {
    row(source, record, revision, current, metric, unit, value, observedTime(), start, end, startOffset, endOffset,
        date, zone, ordinal, method, app, sensor, device, attribution?.platform, attribution?.manufacturer,
        attribution?.model, attribution?.recordingMethod, attribution?.family, attribution?.classification,
        related, digest.takeIf { api })
}

internal class ResearchArchive(private val reads: ResearchReads, private val training: TrainingRepository) {
    suspend fun write(selection: ExportSelection, output: OutputStream) = withContext(Dispatchers.IO) {
        ZipOutputStream(output.buffered()).use { zip ->
            writeFiles(selection, ArchiveWriter(zip))
        }
    }

    private suspend fun writeFiles(s: ExportSelection, archive: ArchiveWriter) {
        val windows = mutableMapOf<SourceId, MutableList<WorkoutWindow>>()
        val originals = linkedMapOf<String, TrainingOriginal>()
        val responses = linkedMapOf<String, Pair<TrainingKey, TrainingRevisionRef>>()
        val pages = linkedMapOf<String, SourceId>()
        if (s.workouts.isNotEmpty()) archive.csv("training.csv") {
            row("workout", "source", "origin", "revision", "current", "decoder", "type", "kind", "utc", "end_utc",
                "offset", "end_offset", "local", "end_local", "metric", "value", "unit", "method", "platform",
                "manufacturer", "model", "recording_method", "part", "api_sha256", "segment_code", "device")
            for ((index, workout) in s.workouts.withIndex()) {
                val key = workout.key
                val id = index + 1
                for (metadata in training.revisionHistory(key)) {
                    currentCoroutineContext().ensureActive()
                    val ref = metadata.ref
                    val doc = checkNotNull(training.readRevision(key, ref)).data
                    val cleaned = metadata.cleanedOriginalDigest.takeIf { s.api }
                    if (cleaned != null) responses[cleaned] = key to ref
                    if (s.fit) metadata.original?.let { originals[it.digest] = it }
                    val start = doc?.start
                    val end = doc?.end
                    val from = start?.instant
                    val until = end?.instant
                    if (metadata.current && ref.origin == TrainingOrigin.PROVIDER_SUMMARY && from != null && until != null) {
                        windows.getOrPut(key.source) { mutableListOf() }.add(WorkoutWindow(id, from, until))
                    }
                    val attribution = doc?.sourceAttribution
                    fun emit(kind: String, value: TrainingValue?, time: Instant?, through: Instant?, code: String? = null) {
                        val summary = kind == "summary"
                        row(id, s.sources.getValue(key.source), ref.origin, ref.revision, metadata.current, metadata.decoder,
                            doc?.type ?: workout.type, kind, time, through,
                            if (summary) start?.offset else if (time != null) doc?.activityClocks?.fitOffsetAt(time) else null,
                            end?.offset.takeIf { summary }, (start?.local ?: doc?.calendarDate).takeIf { summary }, end?.local.takeIf { summary },
                            value?.metric, value?.value, value?.unit, value?.method, attribution?.platform,
                            attribution?.manufacturer, attribution?.model, attribution?.recordingMethod, ref.part, cleaned,
                            code, doc?.device?.value)
                    }
                    if (doc == null) {
                        emit("unavailable", null, null, null)
                        continue
                    }
                    if (doc.values.isEmpty()) emit("summary", null, from, until)
                    doc.values.forEach { emit("summary", it, from, until) }
                    for (point in doc.points) {
                        currentCoroutineContext().ensureActive()
                        point.values.forEach { emit("point", it, point.time, null) }
                    }
                    for (segment in doc.segments) {
                        if (segment.values.isEmpty()) emit("segment/${segment.kind}", null, segment.start, segment.end, segment.code)
                        segment.values.forEach { emit("segment/${segment.kind}", it, segment.start, segment.end, segment.code) }
                    }
                }
            }
        }
        if (s.metrics.isNotEmpty()) archive.csv("measurements.csv") {
            row("source", "record", "revision", "current", "metric", "unit", "value", "utc", "interval_start_index_utc",
                "end_exclusive_utc", "start_offset", "end_offset", "local_date", "zone", "ordinal", "method",
                "app", "sensor", "device", "platform", "manufacturer", "model", "recording_method", "family",
                "classification", "overlapping_workouts", "api_sha256")
            for ((source, alias) in s.sources) {
                val spans = windows[source]?.let(::WorkoutIndex)
                reads.points(source, s.metrics, s.first, s.last) { point ->
                    if (s.api) point.digest?.let { pages[it] = source }
                    val related = spans?.let { index -> point.observedTime()?.let { index.related(Instant.parse(it)) } }.orEmpty()
                    measurement(alias, point, related, s.api)
                }
            }
        }
        for ((digest, original) in originals) {
            currentCoroutineContext().ensureActive()
            require(original.mediaType == "application/fit")
            val file = checkNotNull(training.verifiedOriginal(original))
            archive.entry("fit/$digest.fit") { out -> file.inputStream().use { it.copyTo(out) }; 1L }
        }
        for ((digest, source) in pages) {
            currentCoroutineContext().ensureActive()
            val original = checkNotNull(reads.cleaned(source, digest))
            require(original.mediaType in setOf(GARMIN_CLEANED_MEDIA_TYPE, HEALTH_ARCHIVE_MEDIA, COROS_ARCHIVE_MEDIA))
            archive.entry("api/$digest.json") { it.write(original.bytes); 1L }
        }
        for ((digest, key) in responses) {
            currentCoroutineContext().ensureActive()
            if (digest in pages) continue
            val original = checkNotNull(training.providerOriginal(key.first, key.second))
            require(original.mediaType in setOf(GARMIN_TRAINING_JSON_MEDIA_TYPE, HEALTH_ARCHIVE_MEDIA, COROS_ARCHIVE_MEDIA))
            archive.entry("api/$digest.json") { it.write(original.bytes); 1L }
        }
        archive.entry("README.txt") { it.write(FORMAT.encodeToByteArray()); 1L }
        archive.finish(JSONObject().put("application", BuildConfig.VERSION_NAME)
            .put("first", s.first.toString()).put("last", s.last.toString())
            .put("sources", JSONArray(s.sources.values.toList())).put("metrics", JSONArray(s.metrics.map { it.value }))
            .put("workouts", s.workouts.size).put("fit", s.fit).put("api", s.api))
    }
}

private const val FORMAT = """ARETE Research 1 · CSV UTF-8, запятая, CRLF, кавычки RFC 4180. Импортируйте как текст.
Пусто = неизвестно. Время ISO 8601 UTC, смещения только из источника. Даты включительно по календарю
записи (без даты — UTC). Для тренировок отбор по дате начала, включены целые документы всех ревизий.
measurements.csv: скаляр или отсчёт ряда; source + record + revision + ordinal.
current — последняя ревизия записи по всей базе, включая ревизии за пределами выбранного периода.
interval_start_index_utc
может быть технической полуночью календарных суток. start_offset/end_offset относятся к границам интервала.
Для COROS local может содержать только дату. UTC и смещение тогда неизвестны.
training.csv: workout + origin + part + revision. summary, point, segment/* или unavailable.
PROVIDER_SUMMARY и PROVIDER_DETAIL — API, ORIGINAL — декодированный FIT. current — актуальная ревизия.
overlapping_workouts: номера через |, только совпадение времени [начало, конец) в том же источнике с
актуальной сводкой; эти измерения не приписываются устройству тренировки. Выбор показателей относится
к measurements.csv. api_sha256 указывает на целую очищенную страницу/запись, part — на FIT, если включены.
manifest.json: SHA-256 по несжатым байтам каждого вложения, records без заголовка CSV, иначе один документ.
"""
