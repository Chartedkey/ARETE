package io.github.chartedkey.arete.research

import androidx.test.platform.app.InstrumentationRegistry
import io.github.chartedkey.arete.research.connectors.garmin.GARMIN_PROVIDER
import io.github.chartedkey.arete.research.connectors.googlehealth.GOOGLE_HEALTH
import io.github.chartedkey.arete.research.core.*
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DashboardTest {
    @Test fun onlyCurrentReadingsEnterTheComparison() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as ResearchApplication
        val repo = app.repository
        val today = LocalDate.now()
        val capture = InstrumentationRegistry.getArguments().getString("dashboard") == "capture"
        assertTrue(app.automaticSync.schedule().connections.isEmpty())
        for (google in listOf(false, true)) {
            val id = ConnectionId(UUID.randomUUID().toString())
            val provider = if (google) GOOGLE_HEALTH else GARMIN_PROVIDER
            val name = if (google) "Google Health" else "Garmin"
            val source = SourceId("${provider.value}.${id.value}")
            val metrics = if (google) app.googleAdapter.descriptor.metrics else app.garminAdapter.descriptor.metrics
            repo.register(Connection(id, provider, null, name, ConnectionState.CONNECTED),
                Source(source, id, name, false), emptyList(), metrics)
            try {
                val provenance = Provenance(null, "synthetic", null, Method.UNKNOWN,
                    if (google) OriginAttribution(platform = "FITBIT") else null)
                val midnight = today.atStartOfDay().toInstant(ZoneOffset.UTC)
                val epoch = midnight.minusSeconds(3600)
                val data = buildList {
                    for (i in 0..6) {
                        val date = today.minusDays(6L - i)
                        val time = date.atStartOfDay().toInstant(ZoneOffset.UTC)
                        val interval = ObservedInterval(time, localDate = date)
                        val sleep = ObservedInterval(time.minusSeconds(3600), time.plusSeconds(8 * 3600), localDate = date)
                        fun addValue(metric: DailyMeasure, amount: Double, record: String = "$metric-$i", rev: Long = 1) {
                            val definition = metrics.single { it.id.value == metric.field(provider) }
                            val series = definition.kind == ValueKind.SERIES
                            add(Measurement(record, rev, definition.id, definition.canonicalUnit,
                                if (metric == DailyMeasure.SLEEP) sleep else interval,
                                provenance, if (series) null else amount,
                                if (series) listOf(Sample(time, amount)) else emptyList()))
                        }
                        val minutes = if (google) listOf(407, 473, 439, 490, 437, 465, 459)
                            else listOf(421, 452, 436, 475, 449, 478, 444)
                        addValue(DailyMeasure.SLEEP, minutes[i] * 60.0)
                        if (i != 2 || !google) addValue(DailyMeasure.REST, 55.0 - i % 3 + if (google) 1 else 0)
                        addValue(DailyMeasure.BREATHING, 13.0 + i % 2)
                        if (i == 0 || i == 6) addValue(DailyMeasure.ENERGY, 1730.0 + i, "moving", if (i == 0) 1 else 2)
                    }
                    val pulse = MetricId(if (google) "google-health.heart-rate.beatsPerMinute" else "garmin.heart_rate")
                    val series = List(108) { Sample(epoch.plusSeconds(it * 300L), 51.0 + it % 8) }
                    val period = ObservedInterval(epoch, midnight.plusSeconds(8 * 3600), localDate = today)
                    add(Measurement("pulse", 1, pulse, UnitCode("bpm"), period, provenance,
                        value = null, samples = listOf(Sample(epoch, 99.0))))
                    add(Measurement("pulse", 2, pulse, UnitCode("bpm"), period, provenance, value = null, samples = series))
                    if (google) {
                        val external = provenance.copy(attribution = OriginAttribution(platform = "HEALTH_KIT"))
                        add(Measurement("other", 1, pulse, UnitCode("bpm"), period, external,
                            value = null, samples = listOf(Sample(epoch, 133.0))))
                        add(Measurement("step", 1, MetricId("google-health.steps.count"), UnitCode("count"),
                            period, provenance, value = null, samples = listOf(Sample(epoch, 42.0))))
                        add(Measurement("step-copy", 1, MetricId("google-health.steps.count"), UnitCode("count"),
                            period, external, value = null, samples = listOf(Sample(epoch, 42.0))))
                    }
                }
                assertTrue(repo.savePage(source, null, ResearchPage(data, emptyList(), emptyMap(), null)) is WriteOutcome.Accepted)
                val store = ComparisonStore(repo)
                val seriesSource = ComparisonSource(Connection(id, provider, null, name, ConnectionState.CONNECTED), source, name)
                val span = SleepSpan(epoch, midnight.plusSeconds(8 * 3600))
                val pulse = store.pulse(seriesSource, span)
                assertEquals(108, pulse.size)
                assertEquals(51.0, pulse.first()!!, 0.001)
                val col = store.load(listOf(seriesSource), listOf(today), setOf(DailyMeasure.SLEEP, DailyMeasure.STEPS)).single()
                assertEquals(epoch, col.sleep.single().start)
                if (google) {
                    val steps = col.cells.getValue(DailyMeasure.STEPS).single()
                    assertEquals(1, steps.excluded)
                    assertEquals(listOf(42.0), steps.values)
                }
                val rows = repo.comparison(today.minusDays(6), today, comparisonFields).filter { it.sourceId == source.value }
                assertEquals(7, DailyMeasure.BREATHING.values(rows, provider).size)
                assertEquals(7, DailyMeasure.SLEEP.values(rows, provider).size)
                assertEquals(listOf(1736.0), DailyMeasure.ENERGY.values(rows, provider))
                val earlier = repo.comparison(today.minusDays(6), today.minusDays(1), comparisonFields)
                assertTrue(earlier.none { it.sourceId == source.value && it.metricId == DailyMeasure.ENERGY.field(provider) })
            } finally {
                if (!capture) repo.disconnect(id)
            }
        }
    }
}
