package io.github.chartedkey.arete.research

import io.github.chartedkey.arete.research.connectors.garmin.GARMIN_PROVIDER
import io.github.chartedkey.arete.research.connectors.googlehealth.GOOGLE_HEALTH
import io.github.chartedkey.arete.research.connectors.googlehealth.healthMetrics
import io.github.chartedkey.arete.research.core.ConnectionId
import io.github.chartedkey.arete.research.data.ComparisonPoint
import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class SyncCalendarTest {
    private val today = LocalDate.of(2025, 1, 5)
    private val start = today.minusDays(9)

    @Test fun firstSweepMovesBackwardThenRotatesDailyAndReloadsCurrentDay() {
        var calendar = SyncCalendar(start)
        assertEquals(SyncRange(today.minusDays(2), today), calendar.fresh(today))
        calendar = calendar.afterFresh(today)
        for (offset in listOf(3L, 6L, 9L)) {
            assertEquals(SyncRange(today, today), calendar.fresh(today))
            val older = checkNotNull(calendar.older(today))
            assertEquals(SyncRange(maxOf(start, today.minusDays(offset + 2)), today.minusDays(offset)), older)
            calendar = SyncCalendar.read(calendar.afterOlder(older, today).encode(), start)
        }
        assertNull(calendar.older(today))
        val tomorrow = today.plusDays(1)
        assertEquals(SyncRange(today.minusDays(1), tomorrow), calendar.fresh(tomorrow))
        val review = checkNotNull(calendar.older(tomorrow))
        assertEquals(today.minusDays(2), review.last)
        calendar = calendar.afterFresh(tomorrow).afterOlder(review, tomorrow)
        assertNull(calendar.older(tomorrow))
        assertEquals(review.first.minusDays(1), calendar.older(tomorrow.plusDays(1))!!.last)
    }

    @Test fun changedStartAndMissedWeeksDoNotLeaveAHole() {
        val saved = SyncCalendar(start, today, start.minusDays(1), today)
        val later = today.plusDays(18)
        val restarted = saved.afterFresh(later)
        assertEquals(later.minusDays(3), restarted.older(later)!!.last)
        assertNull(restarted.reviewed)
        assertEquals(SyncCalendar(today), SyncCalendar.read(saved.encode(), today))
        assertNull(SyncCalendar(today).afterFresh(today).older(today))
        assertEquals(SyncRange(today, today), SyncCalendar(today).fresh(today))
    }

    @Test fun noImplicitConsentAndNoRepeatOnQuickReopen() {
        assertTrue(SyncSchedule.read(null).connections.isEmpty())
        val selected = SyncSchedule(start, setOf(ConnectionId("synthetic-a")), 180, true)
        assertEquals(selected, SyncSchedule.read(selected.encode()))
        val now = Instant.parse("2025-01-02T00:00:00Z")
        assertTrue(syncDue(null, now, 60))
        assertFalse(syncDue(now, now.plusSeconds(3599), 60))
        assertTrue(syncDue(now, now.plusSeconds(3600), 60))
        assertTrue(syncDue(now, now.minusSeconds(1), 60))
    }

    @Test fun unitsAndMethodsDoNotMixAndSeveralSleepEpisodesArePreserved() {
        for (metric in DailyMeasure.entries) {
            val id = metric.google ?: continue
            assertEquals(metric.unit, healthMetrics.single { it.id.value == id }.canonicalUnit.value)
        }
        val hrv = ComparisonPoint("synthetic", today.toString(), DailyMeasure.RMSSD.google!!, "ms", "rmssd", 24.0)
        val points = listOf(hrv, hrv.copy(method = "sdnn"), hrv.copy(unit = "s"), hrv.copy(metricId = "garmin.night_hrv", value = 51.0))
        assertEquals(listOf(24.0), DailyMeasure.RMSSD.values(points, GOOGLE_HEALTH))
        assertTrue(DailyMeasure.RMSSD.values(points, GARMIN_PROVIDER).isEmpty())
        assertTrue(DailyMeasure.GARMIN_HRV.values(points, GOOGLE_HEALTH).isEmpty())
        val sleep = hrv.copy(metricId = "google-health.sleep.summary.minutesAsleep", unit = "s", value = 23100.0)
        assertEquals(listOf(23100.0, 600.0), DailyMeasure.SLEEP.values(listOf(sleep, sleep.copy(value = 600.0)), GOOGLE_HEALTH))
        assertTrue(DailyMeasure.SLEEP.values(listOf(hrv), GOOGLE_HEALTH).isEmpty())
    }
}
