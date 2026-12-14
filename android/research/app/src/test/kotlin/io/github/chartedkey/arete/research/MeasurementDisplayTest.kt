package io.github.chartedkey.arete.research

import io.github.chartedkey.arete.research.core.Availability
import io.github.chartedkey.arete.research.core.DailyCoverage
import io.github.chartedkey.arete.research.core.MetricId
import io.github.chartedkey.arete.research.core.UnitCode
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class MeasurementDisplayTest {
    @Test fun durationAndPhysiologicalUnitsLeaveZeroDistinctFromMissing() {
        assertEquals("7 ч 35 мин", formatMeasurement(27317.0, UnitCode("s")))
        assertEquals("0 ч 0 мин", formatMeasurement(0.0, UnitCode("s")))
        assertEquals("48 уд/мин", formatMeasurement(48.0, UnitCode("bpm")))
        assertEquals("41 мс", formatMeasurement(41.0, UnitCode("ms")))
        assertEquals("Значение отсутствует", formatMeasurement(null, UnitCode("ms")))
    }

    @Test fun provisionalCoverageIsIndependentOfPartialAndMissingStatuses() {
        val today = DailyCoverage(LocalDate.of(2026, 12, 14), MetricId("pulse"), Availability.PARTIAL, provisional = true)
        assertEquals(listOf("Данные получены частично", "Предварительные данные"), coverageStatusLabels(today))
        assertEquals(listOf("Измерения отсутствуют", "Предварительные данные"),
            coverageStatusLabels(today.copy(status = Availability.EMPTY)))
        assertEquals(listOf("Данные получены"), coverageStatusLabels(today.copy(status = Availability.AVAILABLE, provisional = false)))
    }

    @Test fun twoSamplesWithTheSameLocalTimeKeepTheirOffsetsAndUtcTimes() {
        val zone = ZoneId.of("Europe/Berlin")
        val first = Instant.parse("2026-10-25T00:30:00Z")
        val second = Instant.parse("2026-10-25T01:30:00Z")
        assertEquals("2026-10-25 02:30:00+02:00", localTime(first, zone))
        assertEquals("2026-10-25 02:30:00+01:00", localTime(second, zone))
        assertEquals("2026-10-25 00:30:00", utcTime(first))
        assertEquals("2026-10-25 01:30:00", utcTime(second))
    }
}
