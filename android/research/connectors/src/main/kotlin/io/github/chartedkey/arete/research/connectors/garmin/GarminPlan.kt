package io.github.chartedkey.arete.research.connectors.garmin

import io.github.chartedkey.arete.research.core.Availability
import io.github.chartedkey.arete.research.core.DailyCoverage
import io.github.chartedkey.arete.research.core.MetricId
import java.time.LocalDate

/** Seven dates is an app batch size, not a claimed Garmin quota. */
internal const val BATCH_DAYS = 7L
enum class GarminSyncMode { INCREMENTAL, GAPS }

data class GarminRequest(val endpoint: GarminEndpoint, val first: LocalDate, val last: LocalDate) {
    init { require(first <= last && last.toEpochDay() - first.toEpochDay() < if (endpoint.ranged) BATCH_DAYS else 1) }
    fun dates(): Sequence<LocalDate> = generateSequence(first) { date -> if (date < last) date.plusDays(1) else null }
    val metrics: List<MetricId> get() = endpoint.metricIds

    internal fun path(): String = when (endpoint) {
        GarminEndpoint.SLEEP -> "/sleep-service/sleep/dailySleepSummariesByDate?startDate=$first&endDate=$last"
        GarminEndpoint.HRV_SUMMARY -> "/hrv-service/hrv/daily/$first/$last"
        GarminEndpoint.DAILY -> "/usersummary-service/v2/dailysummaries?startDate=$first&endDate=$last"
        GarminEndpoint.BATTERY -> "/wellness-service/wellness/bodyBattery/reports/daily?startDate=$first&endDate=$last"
        else -> endpoint.path(first)
    }

    fun coverage(status: Availability, asOf: LocalDate): List<DailyCoverage> =
        dates().flatMap { day -> metrics.asSequence().map { DailyCoverage(day, it, status, day >= asOf) } }.toList()
}

private data class GarminSpan(val endpoint: GarminEndpoint, val first: LocalDate, val last: LocalDate) {
    fun chunks(): Sequence<GarminRequest> {
        val batchSize = if (endpoint.ranged) BATCH_DAYS else 1L
        return generateSequence(last) { end -> end.minusDays(batchSize).takeIf { it >= first } }
            .map { end -> GarminRequest(endpoint, maxOf(first, end.minusDays(batchSize - 1)), end) }
    }
}

/** Persistent snapshot of the work. Success and failure do not reorder the remaining requests. */
class GarminPlan private constructor(
    val first: LocalDate, val last: LocalDate, val mode: GarminSyncMode, private val spans: List<GarminSpan>,
) {
    val requests: List<GarminRequest> by lazy {
        spans.asSequence().flatMap { it.chunks() }
            .sortedWith(compareByDescending<GarminRequest> { it.last }.thenBy { it.endpoint.ordinal }).toList()
    }

    fun encode(): String = buildString {
        append("v2,$first,$last,${mode.name}")
        for (span in spans) append(";${span.endpoint.name},${span.first},${span.last}")
    }

    companion object {
        fun create(first: LocalDate, today: LocalDate, mode: GarminSyncMode, coverage: List<DailyCoverage>): GarminPlan {
            require(first in GarminCursor.earliest..today)
            val index = coverage.groupBy { it.date }.mapValues { (_, rows) -> rows.associateBy { it.metricId } }
            val spans = buildList {
                for (endpoint in GarminEndpoint.entries) {
                    var start: LocalDate? = null
                    for (day in generateSequence(first) { it.plusDays(1).takeIf { d -> d <= today } }) {
                        val daily = index[day].orEmpty()
                        val wanted = when (mode) {
                            GarminSyncMode.INCREMENTAL -> endpoint.metricIds.any { id ->
                                val row = daily[id]
                                row == null || row.status == Availability.NOT_REQUESTED || row.status == Availability.NOT_SYNCED ||
                                    row.provisional || day >= today.minusDays(2)
                            }
                            GarminSyncMode.GAPS -> day < today && endpoint.metricIds.any { id ->
                                val row = daily[id]
                                row == null || row.provisional || row.status in gapStatuses
                            }
                        }
                        if (wanted && start == null) start = day
                        if (!wanted && start != null) {
                            add(GarminSpan(endpoint, start, day.minusDays(1)))
                            start = null
                        }
                    }
                    if (start != null) add(GarminSpan(endpoint, start, today))
                }
            }
            return GarminPlan(first, today, mode, spans)
        }

        fun restore(encoded: String?): GarminPlan? = runCatching {
            val parts = encoded?.split(';') ?: return null
            val header = parts.first().split(',')
            require(header.size == 4 && header[0] == "v2")
            val start = LocalDate.parse(header[1])
            val end = LocalDate.parse(header[2])
            require(start in GarminCursor.earliest..end)
            val spans = parts.drop(1).map { part ->
                val data = part.split(',')
                require(data.size == 3)
                val first = LocalDate.parse(data[1])
                val last = LocalDate.parse(data[2])
                require(first in start..last && last <= end)
                GarminSpan(GarminEndpoint.valueOf(data[0]), first, last)
            }
            GarminPlan(start, end, GarminSyncMode.valueOf(header[3]), spans)
        }.getOrNull()

        private val gapStatuses = setOf(Availability.NOT_REQUESTED, Availability.NOT_SYNCED, Availability.EMPTY,
            Availability.PARTIAL, Availability.ERROR)
    }
}

fun summarizeGarminCoverage(
    first: LocalDate, last: LocalDate, coverage: List<DailyCoverage>, pending: List<GarminRequest>,
): Map<MetricId, Map<Availability, Int>> {
    require(first <= last)
    val existing = coverage.filter { it.date in first..last }.associateBy { it.date to it.metricId }
    val queued = pending.asSequence().flatMap { request ->
        request.dates().filter { it in first..last }.flatMap { day ->
            request.metrics.asSequence().map { id -> day to id }
        }
    }.filterNot(existing::containsKey).groupingBy { it.second }.eachCount()
    val days = (last.toEpochDay() - first.toEpochDay() + 1).toInt()
    val counts = existing.values.groupBy { it.metricId }.mapValues { (_, rows) ->
        rows.groupingBy { if (it.provisional && it.status == Availability.AVAILABLE) Availability.PARTIAL else it.status }.eachCount()
    }
    return GarminMetric.entries.associate { metric ->
        val id = metric.definition.id
        val current = counts[id].orEmpty()
        val pendingDays = queued[id] ?: 0
        id to buildMap {
            putAll(current)
            put(Availability.NOT_SYNCED, (current[Availability.NOT_SYNCED] ?: 0) + pendingDays)
            put(Availability.NOT_REQUESTED, (current[Availability.NOT_REQUESTED] ?: 0) + days - current.values.sum() - pendingDays)
        }
    }
}
