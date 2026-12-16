package io.github.chartedkey.arete.research

import io.github.chartedkey.arete.research.connectors.garmin.GARMIN_PROVIDER
import io.github.chartedkey.arete.research.connectors.googlehealth.GOOGLE_HEALTH
import io.github.chartedkey.arete.research.core.*
import io.github.chartedkey.arete.research.data.ComparisonPoint
import io.github.chartedkey.arete.research.data.RoomResearchRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate

internal data class ComparisonSource(val connection: Connection, val source: SourceId, val name: String)
internal data class ColumnData(
    val source: ComparisonSource,
    val cells: Map<DailyMeasure, List<Reading>>,
    val sleep: List<ComparisonPoint>,
    val stages: List<ComparisonPoint>,
)

/** Keep the screen model small. Load dense activity intervals for the displayed day only,
 * then in bounded batches if the user opens a historical activity chart. */
internal class ComparisonStore(private val repository: RoomResearchRepository, private val apple: AppleStore? = null) {
    suspend fun load(sources: List<ComparisonSource>, dates: List<LocalDate>, measures: Set<DailyMeasure>,
                     history: Boolean = false) = withContext(Dispatchers.Default) {
        sources.map { source ->
            val provider = source.connection.provider
            val wanted = measures.filter { it.field(provider) != null }
            if (provider == APPLE) return@map checkNotNull(apple).column(source, dates, wanted)
            val scope = if (wanted.any { it.stage }) wanted + DailyMeasure.SLEEP else wanted
            val fields = scope.mapNotNull { it.field(provider) }.toMutableSet()
            if (provider == GOOGLE_HEALTH && scope.any { it.stage }) fields.addAll(stageFields)
            val coverage = repository.dailyCoverage(source.source, dates.first(), dates.last())
                .associateBy { it.date to it.metricId.value }
            val cells = wanted.associateWith { mutableListOf<Reading>() }
            val intervals = wanted.filter { it.intervals && provider == GOOGLE_HEALTH }.mapNotNull { it.google }
            val days = if (history && intervals.isNotEmpty()) dates.chunked(5) else listOf(dates)
            var sleep = emptyList<ComparisonPoint>()
            var stages = emptyList<ComparisonPoint>()
            for (batch in days) {
                val summaries = if (history || dates.size == 1) fields else fields - intervals.toSet()
                val rows = if (summaries.isEmpty()) emptyList() else
                    repository.comparison(batch.first(), batch.last(), summaries.toList(), source.source)
                val daily = rows.groupBy { it.localDate }
                for (day in batch) {
                    val extra = if (day == dates.last() && summaries.size < fields.size)
                        repository.comparison(day, day, intervals, source.source) else emptyList()
                    val points = (daily[day.toString()].orEmpty() + extra).groupBy { it.metricId }
                    for ((metric, list) in cells) {
                        val field = checkNotNull(metric.field(provider))
                        list += metric.reading(provider, points, coverage[day to field])
                    }
                    if (day == dates.last()) {
                        sleep = points[DailyMeasure.SLEEP.field(provider)].orEmpty().filter {
                            it.unit == "s" && (provider == GARMIN_PROVIDER || it.platform == "FITBIT")
                        }
                        stages = stageFields.flatMap { points[it].orEmpty() }.filter { it.platform == "FITBIT" }
                    }
                }
            }
            ColumnData(source, cells, sleep, stages)
        }
    }

    suspend fun pulse(source: ComparisonSource, span: SleepSpan): List<Double?> {
        if (source.connection.provider == APPLE) return checkNotNull(apple).pulse(span)
        val bins = PulseBins(span)
        val google = source.connection.provider == GOOGLE_HEALTH
        repository.episodePulse(source.source, if (google) "google-health.heart-rate.beatsPerMinute" else "garmin.heart_rate",
            span.start, span.end, if (google) "FITBIT" else null, bins::add)
        return bins.averages()
    }
}
