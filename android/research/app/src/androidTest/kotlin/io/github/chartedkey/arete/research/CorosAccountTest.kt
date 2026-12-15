package io.github.chartedkey.arete.research

import androidx.test.platform.app.InstrumentationRegistry
import io.github.chartedkey.arete.research.connectors.coros.*
import io.github.chartedkey.arete.research.core.*
import io.github.chartedkey.arete.research.data.RoomResearchRepository
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class CorosAccountTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as ResearchApplication
    private val phase = InstrumentationRegistry.getArguments().getString("account_reboot")
    // The seed can run against a published APK. Kotlin internal getters differ by build variant.
    private val repo = if (phase == "seed") RoomResearchRepository.open(app) else app.repository
    private val issuer = "https://mcpeu.coros.com"
    private val subject = "synthetic-coros-subject"
    private val grant = """{"access":"synthetic-access","refresh":"synthetic-refresh","subject":"$subject","issuer":"$issuer","nonce":"synthetic-coros-nonce","confirm":true}"""
    private val pending = "synthetic-verifier"
    private val model = "Synthetic model"
    private val key = "coros.active.v1"

    private suspend fun seed() {
        val store = CorosAccountStore(app)
        store.disconnect()
        val owner = store.owner(issuer, subject)
        val id = store.bind(owner, grant)
        store.savePending(pending)
        store.devices(id, listOf(model, null))
        val report = app.diagnosticReport()
        val names = listOf(key, "coros.pending.v1", "coros.devices.${id.value}")
        for (name in names) {
            val sealed = checkNotNull(repo.setting(name))
            assertTrue(sealed.isNotBlank())
            for (marker in listOf(subject, issuer, owner.value, pending, "synthetic-coros-nonce", "synthetic-access", "synthetic-refresh", model)) {
                assertFalse(sealed.contains(marker))
                assertFalse(report.contains(marker))
            }
        }
    }

    private suspend fun verify() {
        val store = CorosAccountStore(app)
        val owner = store.owner(issuer, subject)
        val id = store.verify(owner)
        assertEquals(grant, store.active())
        assertEquals(pending, store.pending())
        assertEquals(listOf(model, null), store.models(id))
        val other = store.owner("https://mcpus.coros.com", subject)
        assertNotEquals(owner, other)
        assertEquals(CorosProblem.ACCOUNT_MISMATCH, (runCatching { store.verify(other) }.exceptionOrNull() as CorosFailure).problem)
        val source = repo.measurementCatalog().sources.single { it.connectionId == id }.id
        val saved = repo.savePage(source, repo.checkpoint(source),
            ResearchPage(emptyList(), emptyList(), emptyMap(), "fixture-cursor-${repo.checkpoint(source)?.page}")) as WriteOutcome.Accepted
        assertNotEquals(id, store.bind(other, "other-grant"))
        assertEquals(id, store.bind(owner, grant))
        repo.putSetting(key, checkNotNull(repo.setting("coros.pending.v1")))
        assertEquals(CorosProblem.STORAGE, (runCatching { store.active() }.exceptionOrNull() as CorosFailure).problem)
        store.disconnect()
        assertNull(store.active())
        assertNull(store.pending())
        assertEquals(ConnectionState.DISCONNECTED, repo.connections().single { it.id == id }.state)
        assertEquals(saved.checkpoint, repo.checkpoint(source))
    }

    @Test fun encryptedBindingSurvivesRestart() = runBlocking {
        withTimeout(60_000) {
            if (phase != "verify") seed()
            if (phase != "seed") verify()
        }
    }
}
