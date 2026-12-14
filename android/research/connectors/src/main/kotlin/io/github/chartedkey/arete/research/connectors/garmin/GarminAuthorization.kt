package io.github.chartedkey.arete.research.connectors.garmin

import io.github.chartedkey.arete.research.core.SourceFailure
import java.io.IOException
import java.io.File
import java.time.Instant
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

internal const val TOKEN_PATH = "/personalapitoken-service/personal-api/personal-api-key/token"
private val keyFormat = Regex("[A-Za-z0-9._~+/-]{16,8192}=*")
private val jwtFormat = Regex("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+")

fun validGarminKey(key: String) = key.length in 16..8192 && key.matches(keyFormat)

class GarminFailure(val problem: SourceFailure) : RuntimeException("Garmin request failed")

internal class GarminAccess(val token: String, val expiresAt: Instant) {
    override fun toString() = "GarminAccess(expiresAt=$expiresAt)"
}

internal fun parseGarminAccess(response: String, now: Instant): GarminAccess {
    val value = response.trim()
    val token = if (value.startsWith("{")) {
        val fields = runCatching { JSONObject(value) }.getOrNull()
        listOf("access_token", "accessToken", "token").firstNotNullOfOrNull { fields?.opt(it) as? String }
    } else value.removeSurrounding("\"")
    if (token == null || token.length > 8192 || !jwtFormat.matches(token)) {
        throw GarminFailure(SourceFailure.Transport)
    }
    // JWT claims only schedule renewal; Garmin validates the credential at the server.
    val exp = runCatching {
        val payload = Base64.getUrlDecoder().decode(token.split('.')[1])
        JSONObject(payload.decodeToString()).optLong("exp", 0).takeIf { it > 0 }?.let(Instant::ofEpochSecond)
    }.getOrNull()
    val expiry = minOf(exp ?: now.plusSeconds(86400), now.plusSeconds(86400))
    if (expiry <= now) throw GarminFailure(SourceFailure.AuthorizationRequired)
    return GarminAccess(token, expiry)
}

internal class GarminResponse(val status: Int, val body: String? = null, val retryAt: Instant? = null,
    val sensitiveValues: List<String> = emptyList(), val etag: String? = null)

internal fun interface GarminTransport {
    suspend fun request(path: String, authorization: String, tokenExchange: Boolean): GarminResponse

    suspend fun download(path: String, authorization: String, target: File, maxBytes: Long, etag: String?,
                         diagnostic: (FitDownloadDiagnostic) -> Unit): GarminResponse =
        throw GarminFailure(SourceFailure.Transport)
}

internal class GarminAuthorization(
    private val transport: GarminTransport,
    private val vault: GarminCredentials,
    private val now: () -> Instant = Instant::now,
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    private val mutex = Mutex()
    private var access: GarminAccess? = null
    private var activeKey: String? = null
    private val requests = AtomicLong()
    val requestCount: Long get() = requests.get()

    suspend fun connect(key: String) = mutex.withLock {
        if (!validGarminKey(key)) throw GarminFailure(SourceFailure.AuthorizationRequired)
        val checked = exchange(key)
        vault.save(key)
        access = checked
        activeKey = key
    }

    suspend fun disconnect() = mutex.withLock {
        access = null
        activeKey = null
        vault.remove()
    }

    suspend fun get(path: String): GarminResponse = authorized {
        transport.request(path, it, false)
    }

    suspend fun download(path: String, target: File, maxBytes: Long, etag: String?,
                         diagnostic: (FitDownloadDiagnostic) -> Unit): GarminResponse = authorized {
        transport.download(path, it, target, maxBytes, etag, diagnostic)
    }

    private suspend fun authorized(read: suspend (String) -> GarminResponse): GarminResponse = mutex.withLock {
        suspend fun attempt(): GarminResponse {
            val token = active().token
            val response = send { read("Bearer $token") }
            val secrets = listOfNotNull(token, activeKey)
            return GarminResponse(response.status, response.body, response.retryAt, secrets,
                response.etag?.takeIf { tag -> secrets.none(tag::contains) })
        }

        val first = attempt()
        if (first.status != 401) return@withLock first
        access = null
        val second = attempt()
        if (second.status == 401) {
            access = null
            activeKey = null
            throw GarminFailure(SourceFailure.AuthorizationRequired)
        }
        second
    }

    private suspend fun active(): GarminAccess {
        access?.takeIf { it.expiresAt > now().plusSeconds(30) }?.let { return it }
        activeKey = null
        val key = vault.read() ?: throw GarminFailure(SourceFailure.AuthorizationRequired)
        return exchange(key).also { access = it; activeKey = key }
    }

    private suspend fun exchange(key: String): GarminAccess {
        val response = send { transport.request(TOKEN_PATH, "ApiKey $key", true) }
        return when (response.status) {
            200 -> parseGarminAccess(response.body.orEmpty(), now())
            401, 403 -> throw GarminFailure(SourceFailure.AuthorizationRequired)
            429 -> throw GarminFailure(SourceFailure.RateLimited(response.retryAt?.epochSecond))
            else -> throw GarminFailure(SourceFailure.Transport)
        }
    }

    private suspend fun send(request: suspend () -> GarminResponse): GarminResponse {
        repeat(2) { attempt ->
            pause(if (attempt == 0) 250 else 1000)
            requests.incrementAndGet()
            try {
                val response = request()
                if (response.status !in 500..599 || response.status == 501 || attempt == 1) return response
            } catch (_: IOException) {
                if (attempt == 1) throw GarminFailure(SourceFailure.Transport)
            }
        }
        throw GarminFailure(SourceFailure.Transport)
    }
}

interface GarminCredentials {
    suspend fun read(): String?
    suspend fun save(key: String)
    suspend fun remove()
}
