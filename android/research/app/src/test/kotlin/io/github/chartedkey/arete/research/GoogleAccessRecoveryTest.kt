package io.github.chartedkey.arete.research

import io.github.chartedkey.arete.research.connectors.garmin.GARMIN_PROVIDER
import io.github.chartedkey.arete.research.connectors.googlehealth.GOOGLE_HEALTH
import io.github.chartedkey.arete.research.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class GoogleAccessRecoveryTest {
    private val owner = AccountRef("synthetic-owner")
    private val google = Connection(ConnectionId("google"), GOOGLE_HEALTH, owner, "Test", ConnectionState.AUTH_REQUIRED)
    private val garmin = google.copy(id = ConnectionId("garmin"), provider = GARMIN_PROVIDER)
    private val screen = ScreenState(connections = listOf(google, garmin), busy = false)

    @Test fun delayedRestoreDoesNotBlockOrRevertSettingsAndAcceptsOnlyOneRequest() = runBlocking {
        val response = CompletableDeferred<GoogleAccess>()
        var calls = 0
        val recovery = GoogleAccessRecovery({ GoogleAccess.TEMPORARY_FAILURE }, { calls++; response.await() }, { 0L })
        var current = screen
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            if (recovery.recover(false) == GoogleAccess.ACTIVE) current = current.withRestoredGoogle(owner)
        }
        assertFalse(current.busy)
        assertNull(recovery.recover(false))
        assertNull(recovery.recover(true))
        val saved = SyncSchedule(connections = setOf(google.id, garmin.id))
        current = current.copy(schedule = saved, appearance = Appearance.DARK)
        response.complete(GoogleAccess.ACTIVE)
        job.join()
        assertEquals(1, calls)
        assertEquals(screen.copy(schedule = saved, appearance = Appearance.DARK,
            connections = listOf(google.copy(state = ConnectionState.CONNECTED), garmin)), current)
    }

    @Test fun repeatedReturnsAfterFailureAreLimitedButManualRetryIsImmediate() = runBlocking {
        var now = 0L
        var calls = 0
        val recovery = GoogleAccessRecovery({ GoogleAccess.TEMPORARY_FAILURE },
            { calls++; GoogleAccess.TEMPORARY_FAILURE }, { now })
        assertEquals(GoogleAccess.TEMPORARY_FAILURE, recovery.recover(false))
        now = 29_999L
        repeat(5) { assertNull(recovery.recover(false)) }
        now++
        assertEquals(GoogleAccess.TEMPORARY_FAILURE, recovery.recover(false))
        assertEquals(GoogleAccess.TEMPORARY_FAILURE, recovery.recover(true))
        assertEquals(GoogleAccess.TEMPORARY_FAILURE, recovery.recover(false, networkChanged = true))
        assertEquals(4, calls)
    }

    @Test fun autoStatusReadsOldAndNewRecordsWithoutEchoingUnknownDetails() {
        val at = java.time.Instant.parse("2025-01-01T00:00:00Z")
        val legacy = AutoStatus(at, AutoResult.FAILED)
        assertEquals(legacy, AutoStatus.read("$at|FAILED"))
        assertEquals(legacy, AutoStatus.read("$at|fixture-secret|FAILED"))
        for (issue in GoogleAccessIssue.entries) {
            val failure = AutoStatus(at, AutoResult.FAILED, issue)
            assertEquals(failure, AutoStatus.read(failure.encode()))
            assertTrue(failure.encode().endsWith("|FAILED"))
        }
    }

    @Test fun onlyTemporaryFailuresTriggerAutomaticRecovery() = runBlocking {
        for (status in GoogleAccess.entries) {
            val retry = status == GoogleAccess.TEMPORARY_FAILURE || status == GoogleAccess.PLAY_SERVICES_UNAVAILABLE
            val recovery = GoogleAccessRecovery({ status }, { GoogleAccess.ACTIVE }, { 1L })
            assertEquals(if (retry) GoogleAccess.ACTIVE else null, recovery.recover(false))
        }
    }

    @Test fun cancellationReleasesGateAndNeverRestoresADifferentOrDisconnectedAccount() = runBlocking {
        var waiting = true
        val recovery = GoogleAccessRecovery({ GoogleAccess.TEMPORARY_FAILURE },
            { if (waiting) awaitCancellation() else GoogleAccess.ACTIVE }, { 0L })
        val job = launch(start = CoroutineStart.UNDISPATCHED) { recovery.recover(false) }
        job.cancelAndJoin()
        waiting = false
        assertEquals(GoogleAccess.ACTIVE, recovery.recover(false))
        assertEquals(screen, screen.withRestoredGoogle(AccountRef("other")))
        assertEquals(screen, screen.withRestoredGoogle(null))
        val offline = screen.copy(connections = listOf(google.copy(state = ConnectionState.DISCONNECTED)))
        assertEquals(offline, offline.withRestoredGoogle(owner))
    }
}
