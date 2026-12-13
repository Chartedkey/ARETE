package io.github.chartedkey.arete.research.core

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.Assert.*
import org.junit.Test

class TimeTest {
    private val berlin = ZoneId.of("Europe/Berlin")

    @Test fun springNightUsesLocalDates() {
        val window = NightWindow.endingOn(LocalDate.of(2026, 3, 29), berlin)
        assertEquals(Instant.parse("2026-03-28T17:00:00Z"), window.start)
        assertEquals(Instant.parse("2026-03-29T16:00:00Z"), window.endExclusive)
        assertEquals(23, Duration.between(window.start, window.endExclusive).toHours())
        assertTrue(window.start in window)
        assertFalse(window.endExclusive in window)
    }

    @Test fun autumnNightIncludesRepeatedHour() {
        val window = NightWindow.endingOn(LocalDate.of(2026, 10, 25), berlin)
        assertEquals(25, Duration.between(window.start, window.endExclusive).toHours())
        val first = Instant.parse("2026-10-25T00:30:00Z")
        val second = Instant.parse("2026-10-25T01:30:00Z")
        assertTrue(first in window)
        assertTrue(second in window)
        assertEquals(first.atZone(berlin).toLocalDateTime(), second.atZone(berlin).toLocalDateTime())
        assertEquals(ZoneOffset.ofHours(2), berlin.rules.getOffset(first))
        assertEquals(ZoneOffset.ofHours(1), berlin.rules.getOffset(second))
    }

    @Test fun utcAndNamedZoneAreDistinctEvenForSameWakeDate() {
        val day = LocalDate.of(2026, 1, 1)
        val utc = NightWindow.endingOn(day, ZoneOffset.UTC)
        assertEquals(Instant.parse("2025-12-31T18:00:00Z"), utc.start)
        assertNotEquals(utc.start, NightWindow.endingOn(day, berlin).start)
    }
}
