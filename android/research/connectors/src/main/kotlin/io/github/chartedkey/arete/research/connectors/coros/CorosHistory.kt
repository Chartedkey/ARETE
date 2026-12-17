package io.github.chartedkey.arete.research.connectors.coros

import io.github.chartedkey.arete.research.core.*
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import org.json.JSONArray
import org.json.JSONObject

val COROS_FIRST_DAY: LocalDate = LocalDate.of(2026, 12, 12)
const val COROS_ARCHIVE_MEDIA = "application/vnd.arete.coros.v1+json"

enum class CorosResource(val tool: String, val label: String) {
    SLEEP("querySleepOverview", "Сон"),
    PULSE("queryDailyHealthData", "Средний пульс"),
    HRV("querySleepHrv", "Ночная HRV"),
    SPORTS("querySportRecords", "Тренировки"),
}

enum class CorosMetric(val resource: CorosResource, key: String, label: String, unit: String) {
    SCORE(CorosResource.SLEEP, "sleep.score", "Оценка сна", "score"),
    TOTAL(CorosResource.SLEEP, "sleep.daily", "Весь сон за сутки", "s"),
    MAIN(CorosResource.SLEEP, "sleep.main", "Основной сон", "s"),
    PULSE(CorosResource.PULSE, "heart-rate.avg", "Средний пульс за сутки", "bpm"),
    HRV(CorosResource.HRV, "sleep.hrv", "Ночная HRV · метод не указан", "ms"),
    SPORTS(CorosResource.SPORTS, "activities", "Тренировки за сутки", "count");

    val definition = MetricDefinition(MetricId("coros.$key"), "COROS · $label", UnitCode(unit), ValueKind.SCALAR)
}

data class CorosWindow(val resource: CorosResource, val first: LocalDate, val last: LocalDate) {
    init { require(first >= COROS_FIRST_DAY && last in first..first.plusDays(6)) }
    fun arguments(): JSONObject = JSONObject().put("startDate", first.format(DateTimeFormatter.BASIC_ISO_DATE))
        .put("endDate", last.format(DateTimeFormatter.BASIC_ISO_DATE))
        .apply { if (resource == CorosResource.PULSE) put("metrics", "heartRate") }
}

fun corosPlan(through: LocalDate): List<CorosWindow> = buildList {
    require(through >= COROS_FIRST_DAY)
    var start = COROS_FIRST_DAY
    while (start <= through) {
        val end = minOf(start.plusDays(6), through)
        for (resource in CorosResource.entries) add(CorosWindow(resource, start, end))
        start = end.plusDays(1)
    }
}

enum class CorosGap { FORMAT, INCOMPLETE, LIMIT, TOOL, DENIED }

// Closed diagnostics only. Never persist response keys, free text or exception messages.
enum class CorosFormat { ENVELOPE, STRUCTURED, JSON_TEXT, DAILY_DATE, DAILY_FIELD, SPORTS_TEXT, VALIDATION }

class CorosBatch(val page: ResearchPage, val workouts: List<TrainingSummary>, val gap: CorosGap? = null,
                 val format: CorosFormat? = null) {
    val size get() = page.measurements.size + workouts.size
}

private val heading = Regex("""^#{1,6}\s+""")
private val isoDate = Regex("""\d{4}-\d{2}-\d{2}""")
private val dateLine = Regex("""^(\d{4}-\d{2}-\d{2})(?:\s*[:|—–-]?\s*(.*))?$""")
private val pulse = Regex("""(?i)(?:(?:(?:average|avg\.?) *(?:heart rate|HR)|(?:heart rate|HR)\s*[:|]\s*(?:average|avg\.?))\s*[:=]\s*)?(\d+(?:\.\d+)?)\s*bpm\b""")
private val hrv = Regex("""(?i)(?:(?:(?:average|avg\.?|sleep|nightly) +)?HRV\s*[:=]\s*)?(\d+(?:\.\d+)?)\s*ms\b""")
private val hours = Regex("""(?i)(?:(\d{1,2})h\s*)?(\d{1,3})\s*min\b""")
private val score = Regex("""(?i)Sleep Score:\s*(\d+(?:\.\d+)?)(?:/100)?""")
private val dailySleep = Regex("""(?i)Daily Sleep:\s*""")
private val mainSleep = Regex("""(?i)Main Sleep(?: \(asleep\))?:\s*""")

internal fun corosDate(value: String): LocalDate = if (isoDate.matches(value)) LocalDate.parse(value)
    else LocalDate.parse(value, DateTimeFormatter.BASIC_ISO_DATE)

private fun seconds(text: String): Double? {
    val match = hours.matchAt(text, 0) ?: return null
    val h = match.groups[1]?.value?.toInt()
    val m = match.groupValues[2].toInt()
    require(h == null || m < 60)
    return ((h ?: 0) * 3600 + m * 60).toDouble()
}

private fun dailyValue(resource: CorosResource, line: String): Pair<CorosMetric, Double>? {
    fun reading(pattern: Regex, metric: CorosMetric): Pair<CorosMetric, Double>? {
        val match = pattern.matchAt(line, 0) ?: return null
        if (line.drop(match.value.length).trimStart().firstOrNull()?.let { it !in "(|," } == true) return null
        return metric to match.groupValues[1].toDouble()
    }
    return when (resource) {
        CorosResource.PULSE -> reading(pulse, CorosMetric.PULSE)
        CorosResource.HRV -> reading(hrv, CorosMetric.HRV)
        CorosResource.SLEEP -> when {
            dailySleep.matchesAt(line, 0) -> seconds(line.replaceFirst(dailySleep, ""))?.let { CorosMetric.TOTAL to it }
            mainSleep.matchesAt(line, 0) -> seconds(line.replaceFirst(mainSleep, ""))?.let { CorosMetric.MAIN to it }
            else -> reading(score, CorosMetric.SCORE)
        }
        else -> null
    }
}

internal fun cleanRecord(key: String, row: JSONObject) = Original(key, COROS_ARCHIVE_MEDIA,
    row.put("schema", "coros/1").toString().encodeToByteArray())

// A day is a civil date in the account calendar. Midnight UTC is only the repository index.
private class HistoryPage(val window: CorosWindow, val today: LocalDate) {
    val facts = linkedMapOf<Pair<LocalDate, CorosMetric>, Double>()
    val workouts = linkedMapOf<String, TrainingSummary>()
    var empty = false
    var format = CorosFormat.ENVELOPE

    fun record(day: LocalDate, metric: CorosMetric, value: Double) {
        require(day in window.first..window.last && metric.resource == window.resource && value.isFinite())
        require(when (metric) {
            CorosMetric.SCORE -> value in 0.0..100.0
            CorosMetric.MAIN, CorosMetric.TOTAL -> value in 0.0..86400.0
            CorosMetric.PULSE, CorosMetric.HRV -> value > 0
            CorosMetric.SPORTS -> value >= 0
        })
        val previous = facts.put(day to metric, value)
        require(previous == null || previous == value)
    }

    fun text(block: String) {
        if (block.matches(Regex("""(?i)No (?:sleep |heart rate |HRV |sport |activity )?(?:data|records|activities)(?: found| available)?\.?"""))) {
            empty = true
            return
        }
        if (window.resource == CorosResource.SPORTS) {
            format = CorosFormat.SPORTS_TEXT
            val activities = sportText(block)
            if (activities.isEmpty()) empty = true
            activities.forEach(::workout)
            return
        }
        format = CorosFormat.DAILY_DATE
        var date: LocalDate? = null
        val before = facts.size
        for (row in block.lineSequence()) {
            val line = row.trim().replaceFirst(heading, "").removePrefix("- ").replace("**", "")
            val match = dateLine.matchEntire(line)
            if (match != null) {
                date = corosDate(match.groupValues[1])
                format = CorosFormat.DAILY_FIELD
            }
            val field = match?.groupValues?.get(2) ?: line
            dailyValue(window.resource, field)?.let { (metric, value) -> record(requireNotNull(date), metric, value) }
        }
        require(facts.size > before)
    }

    fun workout(summary: TrainingSummary) {
        require(requireNotNull(summary.data.calendarDate) in window.first..window.last && workouts.put(summary.id, summary) == null)
    }

    fun jsonRows(value: Any, depth: Int = 0) {
        require(depth < 5)
        if (value is JSONArray) {
            require(value.length() <= 256)
            if (value.length() == 0) empty = true
            for (i in 0 until value.length()) jsonRows(value.getJSONObject(i), depth + 1)
            return
        }
        require(value is JSONObject && value.isNull("error") && value.opt("success") != false)
        val nested = listOf("data", "result", "records", "list", "days", "activities")
            .firstNotNullOfOrNull { value.opt(it)?.takeIf { item -> item is JSONObject || item is JSONArray } }
        if (nested != null) {
            jsonRows(nested, depth + 1)
            return
        }
        val day = corosDate(value.get("date").toString())
        if (window.resource == CorosResource.SPORTS) return workout(sportJson(day, value))
        fun number(key: String, metric: CorosMetric): Boolean {
            val amount = value.opt(key) as? Number ?: return false
            record(day, metric, amount.toDouble())
            return true
        }
        require(when (window.resource) {
            CorosResource.PULSE -> number("avgHeartRate", CorosMetric.PULSE) || number("avgHr", CorosMetric.PULSE)
            CorosResource.HRV -> number("avgHrv", CorosMetric.HRV)
            CorosResource.SLEEP -> number("sleepScore", CorosMetric.SCORE) or
                number("dailySleepSeconds", CorosMetric.TOTAL) or number("mainSleepSeconds", CorosMetric.MAIN)
            else -> false
        })
    }

    fun block(raw: String) {
        val trimmed = raw.trim().removePrefix("\uFEFF").trim()
        val body = if (trimmed.startsWith("```")) {
            require(trimmed.substringBefore('\n').trim().lowercase() in setOf("```", "```text", "```json"))
            require(trimmed.substringAfterLast('\n').trim() == "```" && trimmed.count { it == '\n' } >= 2)
            trimmed.substringAfter('\n').substringBeforeLast('\n').trim()
        } else trimmed
        if (body.startsWith("{") || body.startsWith("[")) {
            format = CorosFormat.JSON_TEXT
            val parser = org.json.JSONTokener(body)
            val parsed = parser.nextValue()
            require(parser.nextClean() == 0.toChar())
            jsonRows(parsed)
        } else text(body)
    }

    fun finish(): CorosBatch {
        require(!empty || (facts.isEmpty() && workouts.isEmpty()))
        val days = generateSequence(window.first) { it.plusDays(1) }.takeWhile { it <= window.last }.toList()
        if (window.resource == CorosResource.SPORTS && workouts.isNotEmpty()) {
            if (workouts.size >= 20) return gap(CorosGap.LIMIT)
            workouts.values.groupingBy { requireNotNull(it.data.calendarDate) }.eachCount().forEach { (day, count) ->
                record(day, CorosMetric.SPORTS, count.toDouble())
            }
        }
        require(empty || facts.isNotEmpty())
        val metrics = CorosMetric.entries.filter { it.resource == window.resource }
        val coverage = days.flatMap { day -> metrics.map { metric ->
            val status = when {
                day to metric in facts -> Availability.AVAILABLE
                empty || window.resource == CorosResource.SPORTS -> Availability.EMPTY
                else -> Availability.PARTIAL
            }
            DailyCoverage(day, metric.definition.id, status, day == today)
        } }
        val originals = mutableListOf<Original>()
        val measurements = facts.map { (key, value) ->
            val (day, metric) = key
            val def = metric.definition
            val id = "${def.id.value}/$day"
            originals += cleanRecord(id, JSONObject().put("date", day.toString()).put("metric", def.id.value)
                .put("value", value).put("unit", def.canonicalUnit.value).put("tool", window.resource.tool))
            Measurement(id, 1, def.id, def.canonicalUnit,
                ObservedInterval(day.atStartOfDay().toInstant(ZoneOffset.UTC), localDate = day),
                Provenance(null, "COROS", null, Method.UNKNOWN, OriginAttribution(platform = "COROS MCP",
                    family = window.resource.tool)), value, originalKey = id)
        }
        val partial = coverage.any { it.status == Availability.PARTIAL && !it.provisional }
        return CorosBatch(ResearchPage(measurements, originals, emptyMap(), null, assignLocalRevisions = true,
            dailyCoverage = coverage), workouts.values.toList(), if (partial) CorosGap.INCOMPLETE else null)
    }
}

private fun gap(reason: CorosGap, format: CorosFormat? = null) =
    CorosBatch(ResearchPage(emptyList(), emptyList(), emptyMap(), null), emptyList(), reason, format)

fun decodeHistory(window: CorosWindow, today: LocalDate, result: JSONObject): CorosBatch {
    val page = HistoryPage(window, today)
    try {
        require(!result.optBoolean("isError"))
        val structured = result.optJSONObject("structuredContent")
        if (structured != null && structured.length() > 0) {
            page.format = CorosFormat.STRUCTURED
            val wrapped = structured.opt("result") as? String
            if (structured.length() == 1 && wrapped != null) {
                if (wrapped.length > 256 * 1024) return gap(CorosGap.LIMIT)
                page.block(wrapped)
            } else page.jsonRows(structured)
        } else {
            val content = result.getJSONArray("content")
            require(content.length() in 1..64)
            for (i in 0 until content.length()) {
                page.format = CorosFormat.ENVELOPE
                val item = content.getJSONObject(i)
                require(item.getString("type") == "text")
                val block = (item.get("text") as String).trim()
                if (block.length > 256 * 1024) return gap(CorosGap.LIMIT)
                page.block(block)
            }
        }
        page.format = CorosFormat.VALIDATION
        return page.finish()
    } catch (_: Exception) {
        // Never propagate parser exceptions containing the MCP response.
        return gap(CorosGap.FORMAT, page.format)
    }
}
