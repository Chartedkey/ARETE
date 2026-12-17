package io.github.chartedkey.arete.watchlab

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.ArrayDeque

internal enum class Source { SAMSUNG, HEALTH_SERVICES }
internal enum class SessionState { RECORDING, COMPLETED, INTERRUPTED }
internal enum class CapabilityState(val label: String) {
    SUPPORTED("Поддерживается"), UNSUPPORTED("Недоступно"), PERMISSION_DENIED("Нет разрешения"),
    NOT_TESTED("Не проверено"), FAILED("Ошибка")
}

internal data class Capability(
    val source: String, val name: String, val state: CapabilityState, val detail: String? = null
) {
    fun json() = JSONObject().put("source", source).put("name", name).put("state", state.name).put("detail", detail)
}

internal data class Point(
    val timestamp: Long,
    val clock: String,
    val hr: Number?,
    val hrStatus: Int?,
    val ibi: List<Int?>? = null,
    val ibiStatus: List<Int?>? = null
) {
    fun json(receipt: Receipt, sequence: Long, source: Source, batch: Long, index: Int) = JSONObject()
        .put("source", source.name).put("sequence", sequence).put("batch", batch).put("batchIndex", index)
        .put("measurementTimestampMs", timestamp).put("measurementClock", clock)
        .put("receivedUtc", receipt.utc.toString()).put("receivedElapsedMs", receipt.elapsed)
        .put("heartRateBpm", hr ?: JSONObject.NULL).put("heartRateStatus", hrStatus ?: JSONObject.NULL)
        .put("ibiMs", ibi?.let(::JSONArray) ?: JSONObject.NULL)
        .put("ibiStatus", ibiStatus?.let(::JSONArray) ?: JSONObject.NULL)

    companion object {
        fun read(row: JSONObject) = Point(
            row.getLong("measurementTimestampMs"), row.getString("measurementClock"),
            row.opt("heartRateBpm") as? Number, (row.opt("heartRateStatus") as? Number)?.toInt(),
            row.optJSONArray("ibiMs")?.numbers(), row.optJSONArray("ibiStatus")?.numbers()
        )

        private fun JSONArray.numbers() = List(length()) { (opt(it) as? Number)?.toInt() }
    }
}

internal data class Receipt(val utc: Instant, val elapsed: Long)
internal const val SAMSUNG_PERIOD_MS = 1_000L

internal class SessionStats(private val source: Source) {
    private val seen = LinkedHashSet<Point>()
    private var seenIbiEntries = 0
    private val latest = ArrayDeque<Long>()
    private var previous: Long? = null
    private var gaps = 0L
    private var longest = 0L
    var received = 0L
        private set
    var rows = 0L
        private set
    var duplicates = 0L
        private set
    var outOfOrder = 0L
        private set
    var validHr = 0L
        private set
    var validIbi = 0L
        private set
    var invalidIbi = 0L
        private set
    var nullIbiLists = 0L
        private set

    fun accept(point: Point): Boolean {
        received++
        if (!seen.add(point)) {
            duplicates++
            return false
        }
        seenIbiEntries += point.ibiEntries()
        val iterator = seen.iterator()
        while (seen.size > 4096 || seenIbiEntries > 32_768) {
            seenIbiEntries -= iterator.next().ibiEntries()
            iterator.remove()
        }
        rows++
        if ((point.hr?.toDouble() ?: 0.0) > 0 &&
            (source == Source.HEALTH_SERVICES || point.hrStatus == 1)) validHr++
        if (point.ibi == null) nullIbiLists++
        val length = maxOf(point.ibi?.size ?: 0, point.ibiStatus?.size ?: 0)
        repeat(length) { index ->
            val ibi = point.ibi?.getOrNull(index)
            if (ibi != null && ibi > 0 && point.ibiStatus?.getOrNull(index) == 0) validIbi++ else invalidIbi++
        }
        previous?.let { before ->
            val gap = point.timestamp - before
            if (gap < 0) outOfOrder++
            if (gap > 0) {
                longest = maxOf(longest, gap)
                if (source == Source.SAMSUNG && gap >= 3 * SAMSUNG_PERIOD_MS) gaps++
                latest.add(gap)
                if (latest.size > 4096) latest.removeFirst()
            }
        }
        previous = maxOf(previous ?: point.timestamp, point.timestamp)
        return true
    }

    private fun Point.ibiEntries() = (ibi?.size ?: 0) + (ibiStatus?.size ?: 0)

    fun json() = JSONObject().put("received", received).put("storedRows", rows)
        .put("exactDuplicates", duplicates).put("outOfOrder", outOfOrder)
        .put("validHr", validHr).put("invalidHr", rows - validHr)
        .put("validIbi", validIbi).put("invalidIbi", invalidIbi).put("nullIbiLists", nullIbiLists)
        .put("gapsAtLeast3s", if (source == Source.SAMSUNG) gaps else JSONObject.NULL)
        .put("maxGapMs", longest.takeIf { it > 0 } ?: JSONObject.NULL)
        .put("recentMedianIntervalMs", latest.sorted().getOrNull(latest.size / 2) ?: JSONObject.NULL)
}
