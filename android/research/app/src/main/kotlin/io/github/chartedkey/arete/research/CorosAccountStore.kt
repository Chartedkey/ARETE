package io.github.chartedkey.arete.research

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.github.chartedkey.arete.research.connectors.coros.*
import io.github.chartedkey.arete.research.core.*
import java.security.KeyStore
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject

internal class CorosAccountStore(private val app: ResearchApplication) : CorosStore {
    override val authorizationLock = Mutex()
    private val repo get() = app.repository
    private val pendingKey = "coros.pending.v1"
    private val activeKey = "coros.active.v1"

    private fun key(identity: Boolean, create: Boolean): SecretKey {
        val alias = if (identity) "arete.coros.owner" else "arete.coros.v1"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        if (!create) throw CorosFailure(CorosProblem.STORAGE)
        val algorithm = if (identity) KeyProperties.KEY_ALGORITHM_HMAC_SHA256 else KeyProperties.KEY_ALGORITHM_AES
        val spec = if (identity) KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN) else
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        return KeyGenerator.getInstance(algorithm, "AndroidKeyStore").apply { init(spec.setKeySize(256).build()) }.generateKey()
    }

    override suspend fun owner(issuer: String, subject: String) = withContext(Dispatchers.IO) {
        val mac = Mac.getInstance("HmacSHA256").apply { init(key(true, true)) }
        AccountRef(Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal("$issuer\u0000$subject".encodeToByteArray())))
    }

    private suspend fun seal(name: String, value: String?): String = withContext(Dispatchers.IO) {
        if (value == null) return@withContext ""
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(false, true))
        cipher.updateAAD(name.encodeToByteArray())
        val bytes = value.encodeToByteArray()
        try {
            Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(bytes))
        } finally {
            bytes.fill(0)
        }
    }

    private suspend fun open(name: String): String? = withContext(Dispatchers.IO) {
        val encoded = repo.setting(name)?.takeIf { it.isNotBlank() } ?: return@withContext null
        try {
            val bytes = Base64.getDecoder().decode(encoded)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(false, false), GCMParameterSpec(128, bytes, 0, 12))
            cipher.updateAAD(name.encodeToByteArray())
            val result = cipher.doFinal(bytes, 12, bytes.size - 12)
            try { result.decodeToString() } finally { result.fill(0) }
        } catch (_: Exception) {
            throw CorosFailure(CorosProblem.STORAGE)
        }
    }

    override suspend fun pending() = open(pendingKey)
    override suspend fun active() = open(activeKey)
    override suspend fun savePending(encoded: String?) = write { repo.putSetting(pendingKey, seal(pendingKey, encoded)) }

    private suspend fun write(block: suspend () -> Unit) = app.updateEngine.coordinatedWrite {
        repo.connectionTransaction(block)
    }

    private suspend fun connections() = repo.connections().filter { it.provider == COROS }
    private suspend fun selected() = connections().singleOrNull { it.state != ConnectionState.DISCONNECTED }

    override suspend fun verify(owner: AccountRef): ConnectionId {
        val connection = selected() ?: throw CorosFailure(CorosProblem.AUTH_REQUIRED)
        if (connection.account != owner) throw CorosFailure(CorosProblem.ACCOUNT_MISMATCH)
        return connection.id
    }

    override suspend fun bind(owner: AccountRef, grant: String): ConnectionId {
        val encrypted = seal(activeKey, grant)
        val known = connections()
        val existing = known.singleOrNull { it.account == owner }
        val id = existing?.id ?: ConnectionId(UUID.randomUUID().toString())
        write {
            for (previous in known.filter { it.id != id && it.state != ConnectionState.DISCONNECTED }) repo.disconnect(previous.id)
            if (existing == null) {
                val name = "COROS · ${known.size + 1}"
                repo.register(Connection(id, COROS, owner, name, ConnectionState.CONNECTED),
                    Source(SourceId("coros.${id.value}"), id, name, false), emptyList(), emptyList())
            } else repo.setConnectionState(id, ConnectionState.CONNECTED)
            repo.putSetting(activeKey, encrypted)
        }
        return id
    }

    override suspend fun devices(connection: ConnectionId, models: List<String?>) = write {
        check(selected()?.id == connection)
        repo.setConnectionState(connection, ConnectionState.CONNECTED)
        // Device names need not be unique or stable. Keep the returned snapshot separate from physical device IDs.
        val snapshot = JSONObject().put("models", org.json.JSONArray(models.map { it ?: JSONObject.NULL }))
        val name = "coros.devices.${connection.value}"
        repo.putSetting(name, seal(name, snapshot.toString()))
    }

    suspend fun models(connection: ConnectionId): List<String?>? {
        val row = open("coros.devices.${connection.value}") ?: return null
        val items = JSONObject(row).getJSONArray("models")
        return (0 until items.length()).map { items.opt(it) as? String }
    }

    override suspend fun requireAuthorization() = write {
        selected()?.let { repo.setConnectionState(it.id, ConnectionState.AUTH_REQUIRED) }
    }

    override suspend fun disconnect() = write {
        selected()?.let { repo.disconnect(it.id) }
        repo.putSetting(pendingKey, "")
        repo.putSetting(activeKey, "")
    }
}
