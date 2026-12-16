package io.github.chartedkey.arete.research

import io.github.chartedkey.arete.research.connectors.googlehealth.GOOGLE_HEALTH
import io.github.chartedkey.arete.research.core.*
import io.github.chartedkey.arete.research.data.ComparisonPoint
import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class ComparisonTest {
    private val t = Instant.parse("2024-03-30T23:57:02Z")
    private fun point(m: DailyMeasure, at: Long = 0, seconds: Long = 60, amount: Double = 60.0) =
        ComparisonPoint("device", "2024-03-31", m.google!!, m.unit, "derived", amount,
            t.plusSeconds(at), t.plusSeconds(at + seconds), "FITBIT")
    private fun read(m: DailyMeasure, vararg points: ComparisonPoint) =
        m.reading(GOOGLE_HEALTH, points.groupBy { it.metricId }, null)

    @Test fun stepsExcludeExternalAndUnknownPlatforms() {
        val p = point(DailyMeasure.STEPS)
        val r = read(DailyMeasure.STEPS, p, p.copy(platform = "HEALTH_CONNECT"), p.copy(platform = null),
            p.copy(platform = "HEALTH_KIT"), point(DailyMeasure.STEPS, 60))
        assertEquals(3, r.excluded)
        assertEquals(listOf(120.0), r.values)
        val oxygen = read(DailyMeasure.OXYGEN, point(DailyMeasure.OXYGEN, amount = 97.0).copy(platform = "HEALTH_KIT"))
        assertTrue(oxygen.values.isEmpty())
        assertEquals(listOf(97.0), oxygen.otherSummaries["HealthKit"])
    }

    @Test fun overlappingAndMissingIntervalsAreNotTotals() {
        for (m in listOf(DailyMeasure.STEPS, DailyMeasure.ACTIVE)) {
            val p = point(m)
            assertNotNull(read(m, p, point(m, 30)).warning)
            assertNotNull(read(m, p.copy(end = null)).warning)
            assertNotNull(read(m, p.copy(unit = "m")).warning)
            assertTrue(read(m).values.isEmpty())
            assertEquals(listOf(0.0), read(m, p.copy(value = 0.0)).values)
        }
    }

    @Test fun sleepSegmentsRequireOneEpisodeAndNoOverlappingStages() {
        val s = point(DailyMeasure.SLEEP, seconds = 600)
        val first = point(DailyMeasure.REM)
        val second = point(DailyMeasure.REM, 240)
        val brief = first.copy(metricId = "google-health.sleep.stage.SHORT_AWAKENING")
        assertEquals(listOf(120.0), read(DailyMeasure.REM, s, second, first, brief).values)
        assertTrue(read(DailyMeasure.REM, s, first, point(DailyMeasure.DEEP, 30)).values.isEmpty())
        assertTrue(read(DailyMeasure.REM, s, first, point(DailyMeasure.SLEEP, 840)).values.isEmpty())
        assertTrue(read(DailyMeasure.REM, s, point(DailyMeasure.REM, 570)).values.isEmpty())
        assertTrue(read(DailyMeasure.REM, first).values.isEmpty())
    }

    @Test fun meanUsesOnlyUnambiguousSharedCompletedDays() {
        val dates = List(7) { LocalDate.parse("2024-02-26").plusDays(it.toLong()) }
        val single = Reading(listOf(40.0))
        val partial = DailyCoverage(dates[3], MetricId("pulse"), Availability.PARTIAL)
        val a = List(7) { single }
        val b = listOf(single, Reading(), Reading(listOf(1.0, 2.0)), single.copy(coverage = partial),
            single.copy(coverage = partial.copy(status = Availability.AVAILABLE, provisional = true)),
            single.copy(warning = "conflict"), single)
        assertEquals(listOf(0), sharedDays(listOf(a, b), dates, dates.last()))
    }

    @Test fun fiveMinuteBinsAreHalfOpenWithNoInterpolationOrPartialTail() {
        val span = SleepSpan(t, t.plusSeconds(980))
        val data = PulseBins(span)
        listOf(-1L, 0, 299, 600, 900, 980).forEachIndexed { i, at -> data.add(t.plusSeconds(at), 50.0 + i) }
        data.add(t.plusSeconds(310), Double.NaN)
        data.add(t.plusSeconds(330), 0.0)
        assertEquals(listOf(51.5, null, 53.0), data.averages())
    }

    @Test fun actualSleepIntersectionCrossesMidnight() {
        val a = SleepSpan(t, t.plusSeconds(3600))
        val b = SleepSpan(t.plusSeconds(60), t.plusSeconds(5400))
        assertEquals(SleepSpan(b.start, a.end), overlap(listOf(a, b)))
        assertNull(overlap(listOf(a, b.copy(start = a.end))))
        assertNull(overlap(emptyList()))
    }

    @Test fun favoritesAreStableAcrossRenamesAndEmptySelection() {
        assertEquals(defaultPins, pins(null))
        assertTrue(pins("").isEmpty())
        assertEquals(setOf(DailyMeasure.REM), pins("REM,REM,retired"))
    }
}
