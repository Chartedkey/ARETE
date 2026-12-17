package io.github.chartedkey.arete.watchlab

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import kotlin.math.abs

internal const val MINUTE_MS = 60_000L
internal const val MAX_RECORDING_MINUTES = 12 * 60L
internal val presetMinutes = listOf(15L, 60L, 120L, 480L)

internal class RecordingPlan private constructor(val durationMs: Long, val mode: String) {
    companion object {
        val measure = RecordingPlan(90_000, "measure")
        fun restore(json: JSONObject): RecordingPlan = RecordingPlan(
            json.getLong("durationMs").also { require(it in 1..MAX_RECORDING_MINUTES * MINUTE_MS) },
            json.getString("mode")
        )
        fun samsung(minutes: Long, untilStopped: Boolean = false): RecordingPlan {
            if (untilStopped) return RecordingPlan(MAX_RECORDING_MINUTES * MINUTE_MS, "until_stopped")
            require(minutes in 1..MAX_RECORDING_MINUTES)
            return RecordingPlan(minutes * MINUTE_MS, if (minutes in presetMinutes) "preset" else "custom")
        }
    }
}

internal enum class WindowPosition { WITHIN, BEFORE_START, AT_OR_AFTER_END, UNKNOWN_LATE, DELIVERY_ONLY }
internal enum class ScreenState { ON, OFF, UNKNOWN }

internal data class PointTiming(
    val measuredElapsed: Long?,
    val basis: String,
    val position: WindowPosition,
    val screen: ScreenState,
    val includeIbi: Boolean
) {
    val includeHr get() = position == WindowPosition.WITHIN || position == WindowPosition.DELIVERY_ONLY

    fun writeTo(row: JSONObject): JSONObject = row
        .put("measurementElapsedMs", measuredElapsed ?: JSONObject.NULL)
        .put("timingBasis", basis).put("windowPosition", position.name)
        .put("screenAtMeasurement", screen.name).put("ibiIncluded", includeIbi)

    companion object {
        fun read(row: JSONObject) = PointTiming(
            (row.opt("measurementElapsedMs") as? Number)?.toLong(),
            row.optString("timingBasis", "legacy"),
            WindowPosition.valueOf(row.getString("windowPosition")),
            ScreenState.valueOf(row.getString("screenAtMeasurement")),
            row.getBoolean("ibiIncluded")
        )
    }
}

internal class ScreenTimeline(startElapsed: Long, screenOn: Boolean) {
    private val transitions = ArrayDeque<Pair<Long, ScreenState>>().apply {
        add(startElapsed to if (screenOn) ScreenState.ON else ScreenState.OFF)
    }

    @Synchronized
    fun observe(elapsed: Long, screenOn: Boolean): Boolean {
        val state = if (screenOn) ScreenState.ON else ScreenState.OFF
        if (elapsed < transitions.last().first || transitions.last().second == state) return false
        if (transitions.size >= 2048) transitions.removeFirst()
        transitions.addLast(elapsed to state)
        return true
    }

    @Synchronized
    fun at(elapsed: Long?): ScreenState = elapsed?.let { time ->
        transitions.lastOrNull { it.first <= time }?.second
    } ?: ScreenState.UNKNOWN

    @Synchronized
    fun segments(start: Long, end: Long): JSONArray {
        val result = JSONArray()
        var left = start
        var state = at(start)
        for ((time, next) in transitions) {
            if (time <= start) continue
            if (time >= end) break
            result.put(segment(left, time, state))
            left = time
            state = next
        }
        if (end > left) result.put(segment(left, end, state))
        return result
    }

    private fun segment(start: Long, end: Long, screen: ScreenState) = JSONObject()
        .put("startElapsedMs", start).put("endElapsedMs", end).put("state", screen.name)

}

internal class RecordingWindow(val began: Receipt, val plan: RecordingPlan) {
    val plannedEnd = began.elapsed + plan.durationMs

    fun elapsedDeadlineReached(elapsed: Long) = elapsed >= plannedEnd

    fun classify(point: Point, receipt: Receipt, end: Long, screens: ScreenTimeline): PointTiming {
        val measured = when (point.clock) {
            "elapsed_since_boot_ms" -> point.timestamp.takeIf { it in 0..receipt.elapsed }
            // The SDK exposes milliseconds. Use an epoch interpretation only when plausible, and
            // reject it across detected wall-clock changes. The raw timestamp is always retained.
            "sdk_timestamp_ms" -> {
                val wallDelta = receipt.utc.toEpochMilli() - began.utc.toEpochMilli()
                val clockDrift = abs(wallDelta - (receipt.elapsed - began.elapsed))
                val distanceToReceipt = receipt.utc.toEpochMilli() - point.timestamp
                if (point.timestamp >= 946_684_800_000L && distanceToReceipt in 0..(24 * 60 * MINUTE_MS) &&
                    clockDrift <= 1_000L) (began.elapsed + point.timestamp - began.utc.toEpochMilli())
                        .takeIf { it in 0..receipt.elapsed }
                else null
            }
            else -> null
        }
        val position = when {
            measured != null && measured < began.elapsed -> WindowPosition.BEFORE_START
            measured != null && measured >= end -> WindowPosition.AT_OR_AFTER_END
            measured != null -> WindowPosition.WITHIN
            receipt.elapsed >= end -> WindowPosition.UNKNOWN_LATE
            else -> WindowPosition.DELIVERY_ONLY
        }
        // Samsung gives no individual timestamps for IBI lists. After the end of the session,
        // even a parent HR timestamp inside the window cannot place all of the list in it.
        val ibi = (position == WindowPosition.WITHIN || position == WindowPosition.DELIVERY_ONLY) &&
            receipt.elapsed < end
        val basis = when {
            measured == null -> "receipt_only"
            point.clock == "sdk_timestamp_ms" -> "sdk_epoch_inferred"
            else -> "boot_elapsed"
        }
        return PointTiming(measured, basis, position, screens.at(measured), ibi)
    }

    fun planMetadata(): JSONObject = JSONObject().put("mode", plan.mode).put("durationMs", plan.durationMs)
        .put("plannedEndElapsedMs", plannedEnd).put("plannedEndUtcFromStart", utcAt(plannedEnd).toString())

    fun utcAt(elapsed: Long): Instant = began.utc.plusMillis(elapsed - began.elapsed)
}
