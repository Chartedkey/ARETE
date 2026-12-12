package io.github.chartedkey.arete.datalab

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit

internal enum class CollectorDevice(val label: String, val filename: String) {
    GARMIN("Garmin 970", "Garmin_970"), SAMSUNG("Samsung Watch8", "Samsung_Watch8"), FITBIT("Fitbit Air", "Fitbit_Air")
}

internal data class NightWindow(
    val wake: LocalDate, val zone: ZoneId, val from: LocalDateTime, val until: LocalDateTime,
    val start: Instant, val requestedEnd: Instant, val end: Instant
) {
    val firstDate: LocalDate get() = start.atZone(zone).toLocalDate()
    val lastDate: LocalDate get() = end.minusNanos(1).atZone(zone).toLocalDate()
    val days: List<LocalDate> get() = (0..ChronoUnit.DAYS.between(firstDate, lastDate)).map(firstDate::plusDays)

    fun contains(time: Instant) = time >= start && time < end
    fun overlaps(begin: Instant, finish: Instant) = begin < finish && begin < end && finish > start

    fun json() = obj("wakeDate" to wake, "timezone" to zone.id, "requestedLocalStart" to from,
        "requestedLocalEnd" to until, "startUtc" to start, "requestedEndUtc" to requestedEnd, "endUtc" to end,
        "startOffset" to start.atZone(zone).offset, "requestedEndOffset" to requestedEnd.atZone(zone).offset,
        "endOffset" to end.atZone(zone).offset, "actualLocalEnd" to end.atZone(zone).toLocalDateTime(),
        "cappedAtNow" to (requestedEnd != end), "vendorCalendarDates" to JSONArray(days.map { it.toString() }))

    companion object {
        fun from(wake: LocalDate) = wake.minusDays(1).atTime(LocalTime.of(18, 0))
        fun until(wake: LocalDate) = wake.atTime(LocalTime.of(18, 0))

        fun parse(wake: String, timezone: String, from: String, until: String, now: Instant): NightWindow {
            val zone = ZoneId.of(timezone)
            val actualFrom = LocalDateTime.parse(from)
            val actualUntil = LocalDateTime.parse(until)
            // Reject gaps instead of silently shifting a user-entered boundary. In overlaps use the earlier offset.
            require(zone.rules.getValidOffsets(actualFrom).isNotEmpty() && zone.rules.getValidOffsets(actualUntil).isNotEmpty())
            val start = actualFrom.atZone(zone).toInstant()
            val requestedEnd = actualUntil.atZone(zone).toInstant()
            val end = minOf(now, requestedEnd)
            require(end > start && actualUntil <= actualFrom.plusDays(31))
            return NightWindow(LocalDate.parse(wake), zone, actualFrom, actualUntil, start, requestedEnd, end)
        }
    }
}

internal fun obj(vararg pairs: Pair<String, Any?>): JSONObject = JSONObject().apply {
    pairs.forEach { (key, value) ->
        put(key, when (value) {
            null -> JSONObject.NULL
            is Number, is String, is Boolean, is JSONObject, is JSONArray -> value
            else -> value.toString()
        })
    }
}

internal fun JSONArray.objects(): Sequence<JSONObject> = (0 until length()).asSequence().mapNotNull(::optJSONObject)
internal fun JSONObject.string(key: String) = optString(key, "").takeUnless { it.isBlank() || it == "null" }
internal fun String?.instant() = this?.let { runCatching { Instant.parse(it) }.getOrNull() }
internal fun String?.date() = this?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
internal fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).collectorHex()
internal fun ByteArray.collectorHex() = joinToString("") { "%02x".format(it) }

internal enum class Availability(val label: String) {
    NOT_ATTEMPTED("Не запрошено"), DENIED("Нет доступа"), EXPIRED("Токен истёк"),
    EMPTY("Нет данных"), UNSUPPORTED("Недоступно"), ERROR("Ошибка"), STALE("Данные до окна"),
    PARTIAL("Частично"), READY("Получено"), CANCELLED("Отменено")
}

internal class CollectorFailure(val status: Availability, val reason: String) : Exception()
internal data class CollectorMetric(val id: String, val label: String, val unit: String)
internal data class CollectorPage(
    val raw: Any,
    val rows: List<JSONObject>,
    val next: String? = null,
    val observed: Int = rows.size,
    val freshness: Instant? = null,
    val mappings: Set<String> = emptySet(),
    val excludedByProvenance: Int = 0,
    val failure: CollectorFailure? = null,
    val provenanceCounts: Map<String, Int> = emptyMap()
)

internal interface CollectorSource {
    val channel: String
    val device: CollectorDevice
    val metrics: List<CollectorMetric>
    suspend fun page(metric: CollectorMetric, window: NightWindow, cursor: String?): CollectorPage
}

internal data class MetricCapture(
    val status: Availability, val pages: Int = 0, val rows: Int = 0, val observed: Int = 0,
    val reason: String? = null, val freshness: Instant? = null, val mappings: Set<String> = emptySet(),
    val excludedByProvenance: Int = 0, val provenanceCounts: Map<String, Int> = emptyMap()
) {
    fun json() = obj("status" to status.name, "pages" to pages, "records" to rows, "recordsObserved" to observed,
        "reason" to reason, "freshnessUtc" to freshness, "mappings" to JSONArray(mappings.sorted()),
        "excludedByProvenance" to excludedByProvenance, "provenanceCounts" to JSONObject(provenanceCounts))
}

internal suspend fun captureMetric(
    source: CollectorSource, metric: CollectorMetric, window: NightWindow,
    save: (Int, Any, List<JSONObject>) -> Unit
): MetricCapture {
    var pageCount = 0
    var rows = 0
    var observed = 0
    var excluded = 0
    var freshness: Instant? = null
    val mappings = mutableSetOf<String>()
    val provenanceCounts = mutableMapOf<String, Int>()
    var cursor: String? = null
    var failedSlice: CollectorFailure? = null
    val visited = hashSetOf<String>()
    fun report(status: Availability, reason: String? = null) =
        MetricCapture(status, pageCount, rows, observed, reason, freshness, mappings.toSet(), excluded, provenanceCounts.toMap())
    try {
        do {
            currentCoroutineContext().ensureActive()
            val page = withTimeoutOrNull(45_000) { source.page(metric, window, cursor) }
                ?: throw CollectorFailure(Availability.ERROR, "page_timeout")
            save(pageCount + 1, page.raw, page.rows)
            if (page.failure != null) failedSlice = page.failure
            pageCount++
            observed += page.observed
            excluded += page.excludedByProvenance
            rows += page.rows.size
            page.freshness?.let { freshness = maxOf(freshness ?: it, it) }
            mappings += page.mappings
            page.provenanceCounts.forEach { (key, count) -> provenanceCounts[key] = (provenanceCounts[key] ?: 0) + count }
            cursor = page.next
            if (cursor != null && (!visited.add(cursor) || pageCount >= 160)) {
                return report(Availability.PARTIAL, "pagination_limit_or_cycle")
            }
        } while (cursor != null)
    } catch (_: CancellationException) {
        return report(Availability.CANCELLED, "cancelled")
    } catch (failure: CollectorFailure) {
        return report(if (pageCount > 0) Availability.PARTIAL else failure.status, failure.reason)
    } catch (_: SecurityException) {
        return report(if (pageCount > 0) Availability.PARTIAL else Availability.DENIED, "permission")
    } catch (_: Exception) {
        return report(if (pageCount > 0) Availability.PARTIAL else Availability.ERROR, "read_or_storage_failed")
    }
    val failure = failedSlice
    if (failure != null) return report(if (pageCount > 1 || rows > 0) Availability.PARTIAL else failure.status, failure.reason)
    return when {
        rows > 0 && freshness?.let { it < window.start } == true && metric.id == "paired_devices" -> report(Availability.STALE)
        rows > 0 -> report(Availability.READY)
        else -> report(Availability.EMPTY, if (excluded > 0) "target_device_unconfirmed" else null)
    }
}
