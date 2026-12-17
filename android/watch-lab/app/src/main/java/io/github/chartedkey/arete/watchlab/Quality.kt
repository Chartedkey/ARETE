package io.github.chartedkey.arete.watchlab

import org.json.JSONArray
import org.json.JSONObject

internal fun Point.hasValidHr(source: Source) = (hr?.toDouble() ?: 0.0) > 0 &&
    (source == Source.HEALTH_SERVICES || hrStatus == 1)

internal fun Point.ibiSlots() = maxOf(ibi?.size ?: 0, ibiStatus?.size ?: 0)
internal fun Point.hasValidIbi(index: Int) = (ibi?.getOrNull(index) ?: 0) > 0 && ibiStatus?.getOrNull(index) == 0

private val HR_STATUS = setOf(-999, -10, -8, -3, -2, 0, 1)
private val IBI_STATUS = setOf(-1, 0)

internal class Quality(private val window: RecordingWindow, private val source: Source) {
    private val buckets = sortedMapOf<Long, Bucket>()
    private val lastHrByBasis = mutableMapOf<String, Long>()
    private var validHr = 0L
    private var validIbi = 0L
    private var lastBatch = -1L
    private val windowPositions = mutableMapOf<String, Long>()

    fun add(point: Point, timing: PointTiming, receipt: Receipt, batch: Long, batchSize: Int, duplicate: Boolean) {
        windowPositions.merge(timing.position.name, 1, Long::plus)
        val anchor = timing.measuredElapsed ?: receipt.elapsed
        val index = ((anchor - window.began.elapsed).coerceIn(-1L, window.plan.durationMs + 60 * MINUTE_MS))
            .floorDiv(5 * MINUTE_MS)
        val bucket = buckets.getOrPut(index) { Bucket() }
        bucket.samples++
        bucket.screen.merge(timing.screen.name, 1, Long::plus)
        bucket.basis.merge(timing.basis, 1, Long::plus)
        if (batch != lastBatch) {
            // Batch stats use receipt time and count a delivery only once, regardless of split HR buckets.
            lastBatch = batch
            val deliveryIndex = (receipt.elapsed - window.began.elapsed)
                .coerceIn(0, window.plan.durationMs + 60 * MINUTE_MS).floorDiv(5 * MINUTE_MS)
            val delivery = buckets.getOrPut(deliveryIndex) { Bucket() }
            delivery.batches++
            delivery.delivered += batchSize
            delivery.largestBatch = maxOf(delivery.largestBatch, batchSize)
        }
        if (duplicate) {
            bucket.duplicates++
            return
        }
        if (timing.includeHr) {
            bucket.hrTotal++
            bucket.hrStatuses.merge(statusLabel(point.hrStatus, HR_STATUS), 1, Long::plus)
            if (point.hasValidHr(source)) {
                bucket.hrValid++
                validHr++
            }
            if (timing.position == WindowPosition.WITHIN && source == Source.SAMSUNG) {
                val previous = lastHrByBasis[timing.basis]
                if (previous != null && point.timestamp - previous >= 3 * SAMSUNG_PERIOD_MS) bucket.gaps++
                if (previous == null || point.timestamp > previous) lastHrByBasis[timing.basis] = point.timestamp
            }
        } else bucket.excludedHr++
        if (!timing.includeIbi) {
            bucket.excludedIbi += point.ibiSlots()
            return
        }
        var run = 0
        fun endRun() {
            if (run > 0) {
                bucket.runs.merge(run, 1, Long::plus)
                run = 0
            }
        }
        repeat(point.ibiSlots()) { indexInList ->
            bucket.ibiTotal++
            bucket.ibiStatuses.merge(statusLabel(point.ibiStatus?.getOrNull(indexInList), IBI_STATUS), 1, Long::plus)
            if (point.hasValidIbi(indexInList)) {
                bucket.ibiValid++
                validIbi++
                run++
            } else endRun()
        }
        endRun()
    }

    private fun statusLabel(status: Int?, known: Set<Int>) = when (status) {
        null -> "unknown"
        in known -> status.toString()
        else -> "other"
    }

    fun validCounts() = validHr to validIbi

    fun json() = JSONObject()
        .put("bucketDurationMs", 5 * MINUTE_MS)
        .put("clockPolicy", "Known HR uses measurement time; unknown HR uses receipt time with unknown screen; UTC projected from session start.")
        .put("ibiPolicy", "Lists have no per-beat timestamps; attributed to parent bucket only. Screen is unknown for IBI. Runs are counted within each list, never across lists; lengths are beats.")
        .put("outOfRangeBucketPolicy", "All pre-start times share bucket -1; implausibly late times are clamped to 60 minutes after the plan.")
        .put("windowPositions", JSONObject(windowPositions))
        .put("buckets", JSONArray(buckets.map { (index, bucket) ->
            val start = window.began.elapsed + index * 5 * MINUTE_MS
            bucket.json().put("relativeStartMs", start - window.began.elapsed).put("elapsedStartMs", start)
                .put("utcStartFromSessionAnchor", window.utcAt(start).toString())
        }))

    private class Bucket {
        var samples = 0L
        var hrTotal = 0L
        var hrValid = 0L
        var ibiTotal = 0L
        var ibiValid = 0L
        var duplicates = 0L
        var gaps = 0L
        var batches = 0L
        var delivered = 0L
        var largestBatch = 0
        var excludedHr = 0L
        var excludedIbi = 0L
        val screen = ScreenState.entries.associate { it.name to 0L }.toMutableMap()
        val basis = mutableMapOf<String, Long>()
        val hrStatuses = mutableMapOf<String, Long>()
        val ibiStatuses = mutableMapOf<String, Long>()
        val runs = mutableMapOf<Int, Long>()

        fun json() = JSONObject().put("samples", samples).put("hrTotal", hrTotal).put("hrValid", hrValid)
            .put("ibiTotal", ibiTotal).put("ibiValid", ibiValid).put("duplicates", duplicates)
            .put("gapsAtLeast3s", gaps).put("batches", batches).put("deliveredSamples", delivered)
            .put("maxBatchSize", largestBatch).put("excludedHr", excludedHr).put("excludedIbiSlots", excludedIbi)
            .put("screenSamples", JSONObject(screen)).put("timingBasis", JSONObject(basis))
            .put("hrStatus", JSONObject(hrStatuses)).put("ibiStatus", JSONObject(ibiStatuses))
            .put("validIbiRunCount", runs.values.sum()).put("validIbiRunLengthsBeats",
                JSONObject(runs.mapKeys { it.key.toString() }))
    }
}
