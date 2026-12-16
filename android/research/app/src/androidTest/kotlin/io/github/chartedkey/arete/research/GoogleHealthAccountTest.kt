package io.github.chartedkey.arete.research

import android.accounts.Account
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.chartedkey.arete.research.connectors.googlehealth.*
import io.github.chartedkey.arete.research.core.*
import io.github.chartedkey.arete.research.data.RoomResearchRepository
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GoogleHealthAccountTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as ResearchApplication
    private val phase = InstrumentationRegistry.getArguments().getString("account_reboot")
    // The seed can run against a published APK. Kotlin internal getters differ by build variant.
    private val repo = if (phase == "seed") RoomResearchRepository.open(app) else app.repository
    private val player = FakeGoogle()
    private val account = Account("synthetic-one@example.invalid", "com.google")
    private val second = Account("synthetic-two@example.invalid", "com.google")
    private val owner = AccountRef("synthetic-owner-one")
    private val other = AccountRef("synthetic-owner-two")
    private val old = HealthGrant("fixture-token-0001", googleHealthDataScopes)
    private val fresh = HealthGrant("fixture-token-0002", googleHealthDataScopes)
    private val another = HealthGrant("fixture-token-0003", googleHealthDataScopes)
    private val diagnostic = HealthGrant("fixture-bearer-0001", emptySet(), diagnostic = true)
    private val key = GoogleHealthAccountStore.SETTING

    private class FakeGoogle : GoogleAuthorizationClient {
        override var available = true
        var issue: suspend (Account, Set<HealthScope>) -> HealthGrant? = { _, _ -> error("Unexpected authorization") }
        val cleared = mutableListOf<HealthGrant>()
        val revoked = mutableListOf<Account>()
        override suspend fun silent(account: Account, scopes: Set<HealthScope>) = issue(account, scopes)
        override suspend fun clear(grant: HealthGrant) { cleared += grant }
        override suspend fun revoke(binding: GoogleHealthAccount) { revoked += binding.account }
    }

    private fun session(rejectCached: Boolean = false) = GoogleHealthSession(app, player) {
        when {
            rejectCached && it === old -> throw HealthFailure(401)
            it === another || it === diagnostic -> other
            else -> owner
        }
    }

    private fun sync(session: GoogleHealthSession) =
        GoogleHealthSync(repo, repo.training(File(app.noBackupFilesDir, "training-originals")),
            app.updateEngine, session, GoogleHealthApi(session), GoogleHealthAdapter())

    private suspend fun connection(owner: AccountRef) =
        repo.connections().single { it.provider == GOOGLE_HEALTH && it.account == owner }

    private fun fixture(block: suspend () -> Unit) = runBlocking {
        repo.putSetting(key, "")
        try {
            withTimeout(60_000) { block() }
        } finally {
            clean()
        }
    }

    private suspend fun clean() {
        repo.putSetting(key, "")
        for (connection in repo.connections().filter { it.account in setOf(owner, other) }) repo.disconnect(connection.id)
    }

    private suspend fun select() {
        sync(session()).connect(old, GoogleAuthorization(account, old.scopes))
        val encrypted = checkNotNull(repo.setting(key))
        for (value in listOf(account.name, owner.value, old.bearer, connection(owner).id.value)) {
            assertFalse(encrypted.contains(value))
        }
    }

    private suspend fun restore() {
        val newSession = session()
        assertNull(newSession.current())
        val initial = connection(owner)
        player.issue = { requested, scopes ->
            assertEquals(account, requested)
            assertEquals(old.scopes, scopes)
            fresh
        }
        assertEquals(GoogleAccess.ACTIVE, sync(newSession).restoreAccess())
        assertSame(fresh, newSession.current())
        assertEquals(initial.id, connection(owner).id)
    }

    @Test fun selectedAccountSurvivesProcessRestartAndReboot() {
        when (phase) {
            "seed" -> runBlocking { withTimeout(60_000) { clean(); select() } }
            "verify" -> runBlocking { try { withTimeout(60_000) { restore() } } finally { clean() } }
            else -> fixture { select(); restore() }
        }
    }

    @Test fun offlineAndDeniedAccessKeepSelectionAndOnlyRestoreSameOwner() = fixture {
        select()
        val binding = repo.setting(key)
        val session = session()
        val sync = sync(session)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        player.issue = { _, _ ->
            calls++
            started.complete(Unit)
            release.await()
            throw IOException("Synthetic offline")
        }
        coroutineScope {
            val foreground = async { sync.restoreAccess() }
            started.await()
            val worker = async(start = CoroutineStart.UNDISPATCHED) { sync.restoreAccess() }
            release.complete(Unit)
            assertEquals(GoogleAccess.TEMPORARY_FAILURE, foreground.await())
            assertEquals(GoogleAccess.TEMPORARY_FAILURE, worker.await())
        }
        assertEquals(1, calls)
        assertEquals(GoogleAccessIssue.PLAY_NETWORK, session.issue)
        assertNull(session.current())
        assertEquals(binding, repo.setting(key))
        player.issue = { _, _ -> null }
        assertEquals(GoogleAccess.CONSENT_REQUIRED, sync.restoreAccess())
        val request = checkNotNull(sync.savedAuthorization(settings = false))
        assertEquals(account, request.account)
        player.issue = { _, _ -> another }
        assertEquals(GoogleAccess.ACCOUNT_CHANGED, sync.restoreAccess())
        assertTrue(runCatching { sync.connect(another, request) }.exceptionOrNull() is GoogleOwnerMismatch)
        assertNull(session.current())
        assertEquals(binding, repo.setting(key))
        player.issue = { _, _ -> fresh }
        assertEquals(GoogleAccess.ACTIVE, sync.restoreAccess())
        assertNull(session.issue)
        assertEquals(owner, session.owner)
        val profileOffline = GoogleHealthSession(app, player) { throw IOException("synthetic-secret") }
        assertEquals(GoogleAccess.TEMPORARY_FAILURE, sync(profileOffline).restoreAccess())
        assertEquals(GoogleAccessIssue.IDENTITY_NETWORK, profileOffline.issue)
        assertNull(profileOffline.owner)
        assertEquals(binding, repo.setting(key))
    }

    @Test fun expiredTokenIsClearedAndRenewedWithoutChangingAccount() = fixture {
        val session = session()
        val sync = sync(session)
        sync.connect(old, GoogleAuthorization(account, old.scopes))
        val before = repo.setting(key)
        player.issue = { requested, scopes ->
            assertEquals(account, requested)
            assertEquals(old.scopes, scopes)
            fresh
        }
        assertSame(fresh, session.refresh(old))
        assertSame(fresh, session.current())
        assertEquals(listOf(old), player.cleared)
        assertNull(session.refresh(old))
        assertEquals(before, repo.setting(key))
        player.issue = { _, _ -> another }
        assertNull(session.refresh(fresh))
        assertNull(session.current())
        assertEquals(GoogleAccess.ACCOUNT_CHANGED, session.access.value)
        assertEquals(before, repo.setting(key))

        // A restart can also receive a cached token that the identity endpoint rejects.
        val restarted = session(rejectCached = true)
        val offered = ArrayDeque(listOf(old, fresh))
        player.issue = { requested, _ ->
            assertEquals(account, requested)
            offered.removeFirst()
        }
        assertEquals(GoogleAccess.ACTIVE, sync(restarted).restoreAccess())
        assertSame(fresh, restarted.current())
        assertEquals(listOf(old, fresh, old), player.cleared)
        assertTrue(offered.isEmpty())
    }

    @Test fun changingAccountsReusesOnlyMatchingHistoryAndDisconnectForgetsSelection() = fixture {
        select()
        val previous = connection(owner)
        val source = GoogleHealthSync.source(previous.id)
        val cursor = repo.checkpoint(source)
        val page = ResearchPage(emptyList(), emptyList(), emptyMap(), "synthetic-pending")
        val saved = repo.savePage(source, cursor, page) as WriteOutcome.Accepted
        val original = repo.setting(SyncSchedule.KEY)
        try {
            val schedule = SyncSchedule(connections = setOf(previous.id))
            repo.putSetting(SyncSchedule.KEY, schedule.encode())
            val restored = session()
            player.issue = { _, _ -> fresh }
            val guarded = GoogleHealthSync(repo, app.training, app.updateEngine, restored, GoogleHealthApi(restored),
                GoogleHealthAdapter(), fetchPage = { _, _ -> throw AssertionError("Unexpected page request") })
            val background = AutomaticSync(app, guarded, restored)
            assertFalse(background.run(SyncQueue.FITBIT, true))
            assertEquals(AutoResult.MANUAL, background.status(previous.id, SyncStream.HEALTH)?.result)
            assertEquals(saved.checkpoint, repo.checkpoint(source))
        } finally {
            repo.putSetting(SyncSchedule.KEY, original ?: SyncSchedule().encode())
        }
        val sync = sync(session())
        sync.connect(another, GoogleAuthorization(second, another.scopes))
        val selected = connection(other)
        assertNotEquals(previous.id, selected.id)
        assertEquals(ConnectionState.DISCONNECTED, connection(owner).state)
        player.issue = { requested, _ ->
            assertEquals(second, requested)
            another
        }
        assertEquals(GoogleAccess.ACTIVE, sync(session()).restoreAccess())
        sync.connect(old, GoogleAuthorization(account, old.scopes))
        assertEquals(previous.id, connection(owner).id)
        assertEquals(saved.checkpoint, repo.checkpoint(source))

        val offline = sync(session())
        offline.disconnect(connection(owner), revoke = true)
        assertEquals(listOf(account), player.revoked)
        assertEquals(GoogleAccess.NO_SELECTION, offline.restoreAccess())
        assertEquals(ConnectionState.DISCONNECTED, connection(owner).state)
        assertEquals(saved.checkpoint, repo.checkpoint(source))
    }

    @Test fun diagnosticTokenNeverReplacesSavedAccount() = fixture {
        val live = session()
        sync(live).connect(diagnostic)
        assertTrue(live.diagnostic)
        assertEquals(GoogleAccess.DIAGNOSTIC, sync(live).restoreAccess())
        assertEquals(GoogleAccess.NO_SELECTION, sync(session()).restoreAccess())
        select()
        val before = repo.setting(key)
        sync(live).connect(diagnostic)
        assertEquals(before, repo.setting(key))
        assertNull(live.refresh(diagnostic))
        assertNull(live.current())
        restore()
    }

    @Test fun scheduledSyncRestoresAccountResumesOfflineAndRevisesPreviouslyEmptyDay() = fixture {
        // Account-switch tests deliberately leave an opaque unfinished cursor on their owner.
        // Use a distinct grant and a new session so this test is independent of execution order.
        val scheduledOwner = AccountRef("synthetic-schedule-" + java.util.UUID.randomUUID())
        fun scheduledSession() = GoogleHealthSession(app, player) { scheduledOwner }
        sync(scheduledSession()).connect(old, GoogleAuthorization(account, old.scopes))
        val connection = connection(scheduledOwner)
        val id = connection.id
        val source = GoogleHealthSync.source(id)
        val today = java.time.LocalDate.now()
        val first = today.minusDays(4)
        val oldSchedule = repo.setting(SyncSchedule.KEY)
        var offline = true
        var pulse: Int? = null
        var requests = 0
        val session = scheduledSession()
        player.issue = { _, _ -> fresh }
        val importer = GoogleHealthSync(repo, app.training, app.updateEngine, session, GoogleHealthApi(session),
            GoogleHealthAdapter(), fetchPage = { window, _ ->
                requests++
                if (offline) throw HealthFailure(503, reason = HealthReason.NETWORK)
                val response = if (window.resource == HealthResource.RESTING && window.first == first && pulse != null)
                    org.json.JSONObject("""{"dataPoints":[{"name":"users/synthetic/dataPoints/resting",
                      "dailyRestingHeartRate":{"beatsPerMinute":$pulse,
                      "date":{"year":${first.year},"month":${first.monthValue},"day":${first.dayOfMonth}}}}]}""")
                    else org.json.JSONObject()
                HealthPageResponse(response, HealthHttpInfo(200, 120))
            })
        val sync = AutomaticSync(app, importer, session)
        val key = "auto.${id.value}.HEALTH"
        try {
            repo.putSetting(SyncSchedule.KEY, SyncSchedule(first, setOf(id)).encode())
            player.issue = { _, _ -> throw IOException("synthetic-secret") }
            assertTrue(sync.run(SyncQueue.FITBIT, false))
            assertEquals(0, requests)
            assertNull(importer.pendingPlan(id))
            assertEquals(GoogleAccessIssue.PLAY_NETWORK, sync.status(id, SyncStream.HEALTH)?.accessIssue)
            assertFalse(checkNotNull(repo.setting("$key.result")).contains("synthetic-secret"))
            assertFalse(sync.run(SyncQueue.FITBIT, false, recovered = true))
            assertEquals(0, requests)
            player.issue = { _, _ -> fresh }
            assertEquals(GoogleAccess.ACTIVE, importer.restoreAccess())
            assertTrue(sync.run(SyncQueue.FITBIT, false, recovered = true))
            assertNull(sync.status(id, SyncStream.HEALTH)?.accessIssue)
            assertFalse(sync.run(SyncQueue.FITBIT, false, recovered = true))
            assertEquals(1, requests)
            assertNotNull(importer.pendingPlan(id))
            assertFalse(sync.run(SyncQueue.FITBIT, false))
            assertEquals(1, requests)
            offline = false
            assertFalse(sync.run(SyncQueue.FITBIT, false, retrying = true))
            assertNull(importer.pendingPlan(id))
            val field = checkNotNull(DailyMeasure.REST.google)
            assertEquals(Availability.EMPTY, repo.dailyCoverage(source, first, first)
                .single { it.metricId.value == field }.status)
            for (n in listOf(64, 63, 63)) {
                pulse = n
                repo.putSetting(key, SyncCalendar(first, today, first.plusDays(1)).encode())
                repo.putSetting("$key.result", "")
                assertFalse(sync.run(SyncQueue.FITBIT, false))
                assertFalse(sync.run(SyncQueue.FITBIT, true))
                val rows = repo.comparison(first, today, listOf(field)).filter { it.sourceId == source.value }
                assertEquals(listOf(n.toDouble()), rows.map { it.value })
            }
            assertEquals(2, repo.history(false).count { it.source.id == source && it.measurement.metricId.value == field })
            val count = requests
            session.activate(other, diagnostic, null)
            assertFalse(sync.run(SyncQueue.FITBIT, true))
            assertEquals(count, requests)
            assertEquals(AutoResult.ACCESS, sync.status(id, SyncStream.HEALTH)?.result)
        } finally {
            repo.putSetting(SyncSchedule.KEY, oldSchedule ?: SyncSchedule().encode())
            repo.disconnect(id)
        }
    }
}
