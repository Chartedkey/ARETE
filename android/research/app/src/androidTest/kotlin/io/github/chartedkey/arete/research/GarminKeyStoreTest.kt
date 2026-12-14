package io.github.chartedkey.arete.research

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.chartedkey.arete.research.core.ConnectionId
import java.security.KeyStore
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GarminKeyStoreTest {
    @Test fun encryptedCredentialIsReopenableAndRemovedOnDisconnect() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val id = ConnectionId(UUID.randomUUID().toString())
        val vault = GarminKeyStore(context, id)
        val alias = "arete.research.garmin.${id.value}"
        val file = context.noBackupFilesDir.resolve("garmin/${id.value}.key")
        val key = "test-fixture-personal-key"
        val replacement = "replacement-fixture-key"
        try {
            assertNull(vault.read())
            vault.save(key)
            assertFalse(file.readText().contains(key))
            assertTrue(KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.containsAlias(alias))
            assertEquals(key, GarminKeyStore(context, id).read())
            vault.save(replacement)
            assertEquals(replacement, GarminKeyStore(context, id).read())
            assertFalse(file.readText().contains(replacement))
        } finally {
            vault.remove()
        }
        assertFalse(file.exists())
        assertFalse(KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.containsAlias(alias))
        assertNull(vault.read())
    }
}
