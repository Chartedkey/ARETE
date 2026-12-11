package io.github.chartedkey.arete.datalab

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.BitSet
import java.util.TreeMap

internal data class AuditWindow(val start: Instant, val end: Instant, val zone: ZoneId) {
    companion object {
        fun from(first: LocalDate, until: LocalDate, zone: ZoneId, now: Instant): AuditWindow {
            require(first < until && until <= first.plusYears(1).plusDays(1)) {
                "Укажите диапазон до одного года. Конечная дата исключается."
            }
            val start = first.atStartOfDay(zone).toInstant()
            val end = minOf(until.atStartOfDay(zone).toInstant(), now)
            require(start < end) { "В выбранном периоде ещё нет прошедшего времени." }
            return AuditWindow(start, end, zone)
        }
    }

    fun contains(time: Instant) = time >= start && time < end

    fun months(): List<YearMonth> {
        val first = YearMonth.from(start.atZone(zone))
        val last = YearMonth.from(end.minusNanos(1).atZone(zone))
        return generateSequence(first) { it.plusMonths(1) }.takeWhile { it <= last }.toList()
    }

    fun chunks(): List<ClosedOpenRange> {
        var next = start
        return months().map { month ->
            val upper = minOf(end, month.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant())
            ClosedOpenRange(next, upper).also { next = upper }
        }
    }
}

internal data class ClosedOpenRange(val start: Instant, val end: Instant)

internal enum class History(val label: String) {
    GRANTED("Разрешена история старше 30 дней"),
    DENIED("Доступ к полной истории не выдан"),
    UNAVAILABLE("Провайдер не поддерживает полную историю")
}

internal enum class Coverage(val label: String) {
    UNAVAILABLE("Недоступно"), DENIED("Нет разрешения"), EMPTY("Пусто"),
    PARTIAL("Частично"), SUCCESS("Прочитано"), ERROR("Ошибка")
}

internal enum class SourceCategory(val label: String) {
    SAMSUNG("Samsung Health"), FITBIT("Fitbit"), APPLE("Apple / импорт"),
    GOOGLE("Google"), OTHER("Другой источник")
}

internal enum class DeviceCategory(val label: String) {
    WATCH("Часы"), PHONE("Телефон"), OTHER("Другое устройство"), UNKNOWN("Устройство не указано")
}

internal data class Origin(
    val category: SourceCategory,
    val device: DeviceCategory,
    val localLabel: String,
    val model: String? = null,
    val watch8: Boolean = false
)

internal data class Observation(
    val id: String,
    val start: Instant,
    val end: Instant?,
    val startOffset: ZoneOffset?,
    val endOffset: ZoneOffset?,
    val origin: Origin,
    val samples: List<Instant> = emptyList(),
    val elements: Int = 0,
    val preview: String = "",
    val lastModified: Instant? = null,
    val recordingMethod: Int? = null
) {
    fun overlaps(window: AuditWindow) = if (end == null) window.contains(start)
    else start < end && start < window.end && end > window.start
}

internal data class Metric(val key: String, val label: String, val fields: String, val unit: String)
internal data class Access(val history: History, val metrics: Map<String, Coverage?>)
internal data class Page(val records: List<Observation>, val next: String?)

internal interface ReadAdapter {
    val channel: String
    val metrics: List<Metric>
    suspend fun access(): Access
    suspend fun read(metric: Metric, range: ClosedOpenRange, page: String?): Page
}

internal data class Cadence(val count: Long, val minSeconds: Long, val medianBucketUpperSeconds: Long, val maxSeconds: Long)

internal data class TechnicalSource(val app: SourceCategory, val device: DeviceCategory, val watch8: Boolean)
internal data class Totals(val records: Long, val samples: Long, val segments: Long, val days: Int)
internal data class MetricResult(
    val channel: String,
    val metric: Metric,
    val status: Coverage,
    val totals: Totals = Totals(0, 0, 0, 0),
    val months: Map<YearMonth, Totals> = emptyMap(),
    val origins: Map<Origin, Totals> = emptyMap(),
    val technicalSources: Map<TechnicalSource, Totals> = emptyMap(),
    val cadence: Cadence? = null,
    val history: History? = null,
    val error: String? = null,
    val preview: List<Observation> = emptyList(),
    val first: Instant? = null,
    val last: Instant? = null
)

private class Counts(private val window: AuditWindow) {
    private val firstDay = window.start.atZone(window.zone).toLocalDate().toEpochDay()
    private val days = BitSet()
    private var records = 0L
    private var samples = 0L
    private var segments = 0L

    fun add(row: Observation, sampleCount: Int, range: ClosedOpenRange) {
        records++
        samples += sampleCount
        segments += row.elements
        val from = maxOf(row.start, range.start).atZone(window.zone).toLocalDate().toEpochDay()
        val through = minOf(row.end?.minusNanos(1) ?: row.start, range.end.minusNanos(1))
            .atZone(window.zone).toLocalDate().toEpochDay()
        days.set((from - firstDay).toInt(), (through - firstDay + 1).toInt())
    }

    fun result() = Totals(records, samples, segments, days.cardinality())
}

private class Frequency {
    private val histogram = TreeMap<Long, Long>()
    private var count = 0L
    private var min = Long.MAX_VALUE
    private var max = 0L

    fun add(samples: List<Instant>) {
        samples.sorted().zipWithNext().forEach { (first, second) ->
            val seconds = Duration.between(first, second).seconds
            var bucket = 0L
            if (seconds > 0) {
                bucket = 1
                while (bucket < seconds) bucket *= 2
            }
            histogram.merge(bucket, 1, Long::plus)
            count++
            min = minOf(min, seconds)
            max = maxOf(max, seconds)
        }
    }

    fun result(): Cadence? {
        if (count == 0L) return null
        var accumulated = 0L
        val median = histogram.entries.first { (_, entries) ->
            accumulated += entries
            accumulated >= (count + 1) / 2
        }.key
        return Cadence(count, min, median, max)
    }
}

internal suspend fun scanMetric(
    adapter: ReadAdapter,
    metric: Metric,
    window: AuditWindow,
    filter: (Origin) -> Boolean = { true },
    progress: (Int, Int) -> Unit = { _, _ -> }
): MetricResult {
    val access = adapter.access()
    val decision = access.metrics[metric.key] ?: if (!access.metrics.containsKey(metric.key)) Coverage.UNAVAILABLE else null
    if (decision != null) return MetricResult(adapter.channel, metric, decision, history = access.history)

    val totals = Counts(window)
    val chunks = window.chunks()
    val months = window.months().zip(chunks)
    val monthCounts = months.associate { (month, _) -> month to Counts(window) }
    val origins = mutableMapOf<Origin, Counts>()
    val technicalSources = mutableMapOf<TechnicalSource, Counts>()
    val cadence = Frequency()
    val preview = mutableListOf<Observation>()
    val reportRange = ClosedOpenRange(window.start, window.end)
    var first: Instant? = null
    var last: Instant? = null
    var error: String? = null
    var successfulChunks = 0

    chunks.forEachIndexed { index, chunk ->
        currentCoroutineContext().ensureActive()
        progress(index + 1, chunks.size)
        val seen = hashSetOf<String>()
        val tokens = hashSetOf<String>()
        // The extra first query interval captures sessions starting before the audit boundary.
        val query = if (index == 0) chunk.copy(start = chunk.start.minus(Duration.ofDays(31))) else chunk
        try {
            var token: String? = null
            do {
                currentCoroutineContext().ensureActive()
                val page = adapter.read(metric, query, token)
                page.records.forEach record@{ row ->
                    if (!row.overlaps(window) || row.start >= chunk.end ||
                        (index != 0 && row.start < chunk.start) ||
                        !filter(row.origin) || !seen.add(row.id)
                    ) return@record
                    val samples = row.samples.filter(window::contains)
                    totals.add(row, samples.size, reportRange)
                    origins.getOrPut(row.origin) { Counts(window) }.add(row, samples.size, reportRange)
                    val source = TechnicalSource(row.origin.category, row.origin.device, row.origin.watch8)
                    technicalSources.getOrPut(source) { Counts(window) }.add(row, samples.size, reportRange)
                    cadence.add(samples)
                    val lower = maxOf(row.start, window.start)
                    val upper = minOf(row.end ?: row.start, window.end)
                    first = first?.let { minOf(it, lower) } ?: lower
                    last = last?.let { maxOf(it, upper) } ?: upper
                    if (preview.size < 8) preview += row.copy(samples = samples.take(20))
                    months.forEach { (month, range) ->
                        if (row.start < range.end && (row.end ?: row.start.plusNanos(1)) > range.start) {
                            monthCounts.getValue(month).add(
                                row, samples.count { it >= range.start && it < range.end }, range
                            )
                        }
                    }
                }
                token = page.next
                check(token == null || tokens.add(token))
            } while (token != null)
            successfulChunks++
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SecurityException) {
            error = "Доступ отозван либо история ограничена"
        } catch (_: Exception) {
            error = "Ошибка чтения страницы провайдера"
        }
    }
    val counts = totals.result()
    val status = when {
        error != null && successfulChunks == 0 && counts.records == 0L -> Coverage.ERROR
        error != null || access.history != History.GRANTED -> Coverage.PARTIAL
        counts.records == 0L -> Coverage.EMPTY
        else -> Coverage.SUCCESS
    }
    return MetricResult(
        adapter.channel, metric, status, counts, monthCounts.mapValues { it.value.result() },
        origins.mapValues { it.value.result() }, technicalSources.mapValues { it.value.result() },
        cadence.result(), access.history, error, preview, first, last
    )
}

internal fun technicalJson(results: List<MetricResult>): String {
    fun Totals.json() = JSONObject().put("records", records).put("samples", samples)
        .put("segments", segments).put("days", days)
    val metrics = JSONArray()
    results.forEach { row ->
        val months = JSONObject()
        row.months.forEach { (month, counts) -> months.put(month.toString(), counts.json()) }
        val sources = JSONArray()
        row.technicalSources.forEach { (source, counts) ->
            sources.put(counts.json().put("appCategory", source.app.name).put("deviceCategory", source.device.name)
                .put("watch8Reported", source.watch8))
        }
        val item = JSONObject().put("channel", row.channel).put("type", row.metric.key)
            .put("fields", row.metric.fields).put("unit", row.metric.unit)
            .put("status", row.status.name).put("totals", row.totals.json()).put("months", months)
            .put("sources", sources).put("history", row.history?.name).put("error", row.error)
        row.cadence?.let {
            item.put("cadence", JSONObject().put("pairs", it.count).put("minSeconds", it.minSeconds)
                .put("medianBucketUpperSeconds", it.medianBucketUpperSeconds).put("maxSeconds", it.maxSeconds))
        }
        metrics.put(item)
    }
    return JSONObject().put("schemaVersion", 1).put("metrics", metrics).toString(2)
}

internal fun technicalMarkdown(results: List<MetricResult>): String = buildString {
    appendLine("# ARETE Data Lab — технический отчёт")
    appendLine()
    appendLine("Помесячные числа записей означают пересечения месяца; одна сессия может относиться к двум месяцам.")
    appendLine("Частота оценивается по соседним точкам внутри одной записи; медиана — верхняя граница корзины.")
    appendLine("Охват отражает доступные записи провайдера. Пустые месяцы не доказывают отсутствие измерений.")
    results.forEach { row ->
        appendLine()
        appendLine("## ${row.channel} — ${row.metric.label}")
        appendLine("${row.status.label}. ${row.history?.label.orEmpty()} ${row.error.orEmpty()}")
        appendLine("Поля: ${row.metric.fields}. Единицы: ${row.metric.unit}.")
        appendLine("Записей: ${row.totals.records}, точек: ${row.totals.samples}, сегментов: ${row.totals.segments}, дней: ${row.totals.days}.")
        row.cadence?.let {
            appendLine("Интервалы, с: ${it.minSeconds} / ≤${it.medianBucketUpperSeconds} / ${it.maxSeconds}. Пар: ${it.count}.")
        }
        row.months.forEach { (month, counts) ->
            appendLine("- $month: ${counts.records} записей, ${counts.samples} точек, ${counts.days} дней")
        }
        row.technicalSources.forEach { (origin, counts) ->
            appendLine("- ${origin.app.label} / ${origin.device.label}${if (origin.watch8) " / Galaxy Watch8" else ""}: ${counts.records} записей, ${counts.samples} точек, ${counts.days} дней")
        }
    }
}
