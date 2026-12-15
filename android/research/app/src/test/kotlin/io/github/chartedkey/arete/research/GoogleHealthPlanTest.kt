package io.github.chartedkey.arete.research

import io.github.chartedkey.arete.research.connectors.googlehealth.HealthResource
import io.github.chartedkey.arete.research.connectors.googlehealth.HealthWindow
import io.github.chartedkey.arete.research.core.Availability
import io.github.chartedkey.arete.research.core.Checkpoint
import io.github.chartedkey.arete.research.core.DailyCoverage
import io.github.chartedkey.arete.research.core.MetricId
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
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

    @Test fun previousErrorsAndCoverageGapsSurviveAProcessRestartAndCleanFinalWindow() {
        for (status in listOf(Availability.ERROR, Availability.DENIED, Availability.UNSUPPORTED,
            Availability.PARTIAL, Availability.EMPTY)) {
            val first = HealthPosition().finishWindow(window, listOf(marker(status)))
            val restored = HealthPosition.decode(JSONObject(first.encode()))
            assertEquals(HealthSyncOutcome.CONTINUATION_REQUIRED, restored.outcome(2))
            val final = restored.finishWindow(window, listOf(marker(Availability.AVAILABLE)))
            assertEquals(HealthSyncOutcome.COMPLETED_WITH_GAPS, final.outcome(2))
            assertEquals(final, HealthPosition.decode(JSONObject(final.encode())))
        }
    }

    @Test fun completingAtThePageBudgetIsDifferentFromNeedingAnotherPass() {
        var position = HealthPosition()
        repeat(GoogleHealthSync.MAX_PAGES - 1) {
            position = position.finishWindow(window, listOf(marker(Availability.AVAILABLE)))
        }
        assertEquals(HealthSyncOutcome.CONTINUATION_REQUIRED, position.outcome(GoogleHealthSync.MAX_PAGES))
        assertEquals(HealthSyncOutcome.COMPLETED, position.finishWindow(window, listOf(marker(Availability.AVAILABLE)))
            .outcome(GoogleHealthSync.MAX_PAGES))
        assertEquals(HealthSyncOutcome.COMPLETED_WITH_GAPS, position.finishWindow(window, listOf(marker(Availability.EMPTY)))
            .outcome(GoogleHealthSync.MAX_PAGES))
    }

    @Test fun aRetriedWindowClearsItsUnfinishedStateButPreservesEarlierGaps() {
        val prior = HealthPosition(index = 1, page = 5, token = "opaque", seen = setOf("present"), partial = true,
            hasGaps = true)
        val restarted = HealthPosition.decode(JSONObject(prior.encode())).restartWindow()
        assertEquals(HealthPosition(index = 1, restarted = true, hasGaps = true), restarted)
        assertEquals(HealthSyncOutcome.COMPLETED_WITH_GAPS,
            restarted.finishWindow(window, listOf(marker(Availability.AVAILABLE))).outcome(2))
        val recovered = prior.copy(hasGaps = false).restartWindow()
        assertEquals(HealthSyncOutcome.COMPLETED,
            recovered.finishWindow(window, listOf(marker(Availability.AVAILABLE))).outcome(2))
    }

    @Test fun resumeUsesBothSavedBoundsEvenAfterMidnight() {
        val plan = HealthPlan(window.first, window.first, HealthSyncMode.FULL, "plan", listOf(window))
        val saved = HealthPlan.decode(JSONObject(plan.encode()))
        val checkpoint = Checkpoint(2, "plan/0/1/false")
        val nextDay = plan.last.plusDays(1)
        assertTrue(saved.canResume(checkpoint, plan.first, plan.last, HealthSyncMode.FULL))
        assertEquals(nextDay, saved.windows.single().endExclusive)
        assertFalse(saved.canResume(Checkpoint(2, null), plan.first, plan.last, HealthSyncMode.FULL))
        assertFalse(saved.canResume(checkpoint, plan.first.plusDays(1), nextDay, HealthSyncMode.FULL))
        assertFalse(saved.canResume(checkpoint, plan.first, plan.last, HealthSyncMode.MISSING))
    }

    @Test fun explicitFullWeekMustIncludeTheNewLastDay() {
        val first = window.first
        val last = first.plusDays(6)
        val mode = HealthSyncMode.FULL
        val saved = HealthPlan(first, last.minusDays(1), mode, "prior",
            planHealthWindows(first, last.minusDays(1), mode, emptyList()))
        val checkpoint = Checkpoint(2, "prior/1/0/false")
        assertFalse(saved.canResume(checkpoint, first, last, mode))
    }

    @Test fun overlappingAndNonAdjacentWindowsCountOnlyDaysClosedForAllResources() {
        val first = window.first
        val last = first.plusDays(3)
        val middle = first.plusDays(1)
        val plan = HealthPlan(first, last, HealthSyncMode.MISSING, "private-plan", listOf(
            HealthWindow(HealthResource.RESTING, first, last.plusDays(1)),
            HealthWindow(HealthResource.HEART, middle, middle.plusDays(1)),
            HealthWindow(HealthResource.HEART, last, last.plusDays(1))))
        val saved = HealthPosition(index = 1, page = 2, token = "private-token")
        val report = healthPlanReport(Checkpoint(4, null), plan.encode(), saved.encode(), SyncEvent(SyncResult.DONE))
        assertTrue("Обработано по всем окнам дня · $first, ${last.minusDays(1)}" in report)
        assertTrue("Не обработано полностью · $middle, $last" in report)
        assertTrue("Статус плана · PENDING" in report)
        assertTrue("Начало плана · —" in report)
        assertFalse("private" in report)
        val open = plan.report(HealthPosition(index = 3), Checkpoint(5, "private"), null)
        assertTrue("Статус плана · PENDING" in open)
        assertFalse("private" in open)
    }

    @Test fun emptyMissingPlanDoesNotClaimHistoricalDaysWereDownloaded() {
        val day = window.first
        val plan = HealthPlan(day, day, HealthSyncMode.MISSING, "fixture", emptyList())
        val report = plan.report(HealthPosition(), Checkpoint(1, null), null)
        assertTrue("Вне плана режима · $day" in report)
        assertTrue("Обработано по всем окнам дня · нет" in report)
        assertTrue("Остались окна · нет" in report)
        assertTrue("Статус плана · DONE" in report)
    }

    @Test fun oldCheckpointRestoresGapsOnlyFromCompletedWindows() = runBlocking {
        val tomorrow = window.first.plusDays(1)
        val plan = HealthPlan(window.first, tomorrow, HealthSyncMode.INCREMENTAL, "legacy",
            listOf(window, HealthWindow(window.resource, tomorrow, tomorrow.plusDays(1))))
        val encoded = JSONObject(HealthPosition(index = 1, page = 2, token = "opaque").encode()).apply { remove("hasGaps") }
        val clean = plan.restorePosition(encoded) { from, through ->
            assertEquals(window.first, from)
            assertEquals(window.first, through)
            listOf(marker(Availability.AVAILABLE), marker(Availability.PARTIAL).copy(date = tomorrow))
        }
        assertFalse(clean.hasGaps)
        assertEquals("opaque", clean.token)
        val incomplete = plan.restorePosition(encoded) { _, _ -> listOf(marker(Availability.ERROR)) }
        assertTrue(incomplete.hasGaps)
    }

    private val window = LocalDate.parse("2025-03-01").let { HealthWindow(HealthResource.HEART, it, it.plusDays(1)) }
    private fun marker(status: Availability) = DailyCoverage(window.first, MetricId("google-health.heart-rate"), status)

}
