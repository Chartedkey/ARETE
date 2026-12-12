package io.github.chartedkey.arete.datalab

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.net.URL
import java.security.KeyStore
import java.time.Instant
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.HttpsURLConnection

private const val KEY_ALIAS = "arete.collector.garmin.v1"
private const val GARMIN_TOKEN_PATH = "/personalapitoken-service/personal-api/personal-api-key/token"
private const val MAX_TOKEN_BYTES = 16 * 1024
internal val credentialFormat = Regex("[A-Za-z0-9._~+/-]{16,8192}=*")
private val jwtFormat = Regex("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+")

internal class GarminKeyStore(context: Context) {
    private val file = context.noBackupFilesDir.resolve("collector-credentials/garmin.key")
    val hasKey: Boolean get() = file.isFile
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    fun save(key: String) {
        require(key.length in 16..8_192 && key.matches(credentialFormat))
        val repository = store()
        val handle = repository.getKey(KEY_ALIAS, null) as? SecretKey ?: KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build())
            }.generateKey()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, handle) }
        val value = key.toByteArray()
        try {
            val encoded = Base64.getEncoder()
            atomic(file, obj("version" to 1, "iv" to encoded.encodeToString(cipher.iv),
                "ciphertext" to encoded.encodeToString(cipher.doFinal(value))).toString())
        } finally {
            value.fill(0)
        }
    }

    fun read(): String {
        if (!hasKey) throw CollectorFailure(Availability.NOT_ATTEMPTED, "garmin_key_required")
        try {
            val envelope = JSONObject(file.inputStream().use { it.readBounded(24 * 1024).decodeToString() })
            check(envelope.getInt("version") == 1)
            val handle = store().getKey(KEY_ALIAS, null) as SecretKey
            val decoder = Base64.getDecoder()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, handle, GCMParameterSpec(128, decoder.decode(envelope.getString("iv"))))
            val plaintext = cipher.doFinal(decoder.decode(envelope.getString("ciphertext")))
            return try { plaintext.decodeToString() } finally { plaintext.fill(0) }
        } catch (_: Exception) {
            throw CollectorFailure(Availability.ERROR, "garmin_keystore_unavailable")
        }
    }

    fun remove() {
        store().deleteEntry(KEY_ALIAS)
        check(!file.exists() || file.delete())
    }
}

internal data class GarminAccess(val token: String, val expiresAt: Instant) {
    override fun toString() = "GarminAccess(expiresAt=$expiresAt)"
}

internal fun parseGarminAccess(response: String, now: Instant): GarminAccess {
    val value = response.trim()
    // The documented HTTP body can be the JWT itself. Also handle JSON wrappers used by clients.
    val token = if (value.startsWith("{")) {
        val fields = runCatching { JSONObject(value) }.getOrNull()
        fields?.string("access_token") ?: fields?.string("accessToken") ?: fields?.string("token")
    } else value.removeSurrounding("\"")
    if (token == null || token.length > 8_192 || !jwtFormat.matches(token)) {
        throw CollectorFailure(Availability.ERROR, "garmin_token_response_invalid")
    }
    val exp = runCatching {
        val payload = Base64.getUrlDecoder().decode(token.split('.')[1])
        JSONObject(payload.decodeToString()).optLong("exp", 0).takeIf { it > 0 }?.let(Instant::ofEpochSecond)
    }.getOrNull()
    val expiresAt = minOf(exp ?: now.plusSeconds(86_400), now.plusSeconds(86_400))
    if (expiresAt <= now) throw CollectorFailure(Availability.EXPIRED, "garmin_token_expired")
    // Local JWT metadata only schedules renewal. Authentication is verified by Garmin when using the token.
    return GarminAccess(token, expiresAt)
}

internal suspend fun exchangeGarminKey(key: String, now: Instant): GarminAccess {
    val fetch: CollectorGet = { _, _ ->
        runInterruptible {
            val url = URL("https://${CollectorEndpoint.GARMIN.host}$GARMIN_TOKEN_PATH")
            val connection = url.openConnection() as HttpsURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.connectTimeout = 8_000
                connection.readTimeout = 8_000
                connection.requestMethod = "POST"
                connection.setRequestProperty("Authorization", "ApiKey $key")
                connection.setRequestProperty("Accept", "*/*")
                connection.setFixedLengthStreamingMode(0)
                connection.doOutput = true
                connection.outputStream.close()
                val status = connection.responseCode
                HttpPage(status, if (status == 200) connection.inputStream.use {
                    it.readBounded(MAX_TOKEN_BYTES).decodeToString()
                } else null, connection.getHeaderField("Retry-After")?.toLongOrNull())
            } finally {
                connection.disconnect()
            }
        }
    }
    return try {
        val response = readRemote(fetch, GARMIN_TOKEN_PATH, emptyMap())
        parseGarminAccess(response.toString(), now)
    } catch (failure: CollectorFailure) {
        if (failure.reason in setOf("http_401", "http_403"))
            throw CollectorFailure(Availability.DENIED, "garmin_key_rejected")
        throw failure
    }
}

internal class GarminAuthorization(
    private val exchange: suspend () -> GarminAccess,
    private val client: (String) -> CollectorGet,
    private val now: () -> Instant = Instant::now
) {
    private var access: GarminAccess? = null
    private var requests: CollectorGet? = null
    private val mutex = Mutex()

    fun clear() {
        access = null
        requests = null
    }

    fun forCollection(): CollectorGet {
        var failure: CollectorFailure? = null
        return { path, params ->
            mutex.withLock {
                failure?.let { throw it }
                try {
                    var response = active()(path, params)
                    if (response.status == 401) {
                        clear()
                        response = active()(path, params)
                        if (response.status == 401) {
                            clear()
                            failure = CollectorFailure(Availability.EXPIRED, "garmin_renewed_token_rejected")
                        }
                    }
                    response
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (problem: CollectorFailure) {
                    failure = problem
                    throw problem
                }
            }
        }
    }

    private suspend fun active(): CollectorGet {
        val current = access
        if (current != null && current.expiresAt > now().plusSeconds(30)) return checkNotNull(requests)
        val new = exchange()
        access = new
        return client(new.token).also { requests = it }
    }
}
