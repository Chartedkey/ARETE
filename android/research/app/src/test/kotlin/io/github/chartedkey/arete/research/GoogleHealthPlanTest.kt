package io.github.chartedkey.arete.research

import io.github.chartedkey.arete.research.connectors.googlehealth.HealthResource
import io.github.chartedkey.arete.research.core.Availability
import io.github.chartedkey.arete.research.core.DailyCoverage
import io.github.chartedkey.arete.research.core.MetricId
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class GoogleHealthPlanTest {
    @Test fun planningUsesResourceSpecificWindowsAndStartsWithExerciseOnLatestDay() {
        val first = LocalDate.parse("2025-03-01")
        val last = first.plusDays(29)
        val windows = planHealthWindows(first, last, HealthSyncMode.FULL, emptyList())
        assertEquals(HealthResource.EXERCISE, windows.first().resource)
        val heart = windows.filter { it.resource == HealthResource.HEART }
        val total = windows.filter { it.resource == HealthResource.TOTAL_ENERGY }
        assertEquals(30, heart.size)
        assertEquals(5, total.size)
        assertTrue(windows.all { it.first >= first && it.endExclusive <= last.plusDays(1) })
    }

    @Test fun gapCollectionSkipsOnlyFinalCoverage() {
        val day = LocalDate.parse("2025-03-01")
        val id = MetricId("google-health.heart-rate")
        val previous = listOf(
            DailyCoverage(day, id, Availability.AVAILABLE),
            DailyCoverage(day.plusDays(1), id, Availability.AVAILABLE, provisional = true),
            DailyCoverage(day.plusDays(2), id, Availability.EMPTY),
        )
        val windows = planHealthWindows(day, day.plusDays(2), HealthSyncMode.MISSING, previous)
            .filter { it.resource == HealthResource.HEART }
        assertEquals(listOf(day.plusDays(2), day.plusDays(1)), windows.map { it.first })
    }
}
