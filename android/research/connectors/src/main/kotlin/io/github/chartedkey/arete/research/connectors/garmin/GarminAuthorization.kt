package io.github.chartedkey.arete.research.connectors.garmin

import io.github.chartedkey.arete.research.core.SourceFailure
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

private const val HOST = "personal.connectapi.garmin.com"
internal const val TOKEN_PATH = "/personalapitoken-service/personal-api/personal-api-key/token"
private const val TOKEN_LIMIT = 16 * 1024
private const val DATA_LIMIT = 1024 * 1024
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
    val sensitiveValues: List<String> = emptyList())

internal fun interface GarminTransport {
    suspend fun request(path: String, authorization: String, tokenExchange: Boolean): GarminResponse
}

internal class GarminHttpsTransport : GarminTransport {
    override suspend fun request(path: String, authorization: String, tokenExchange: Boolean): GarminResponse =
        runInterruptible(Dispatchers.IO) {
            require(path.startsWith('/') && !path.startsWith("//") && (path == TOKEN_PATH) == tokenExchange)
            val url = URI("https://$HOST$path").toURL()
            val connection = url.openConnection() as HttpsURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.connectTimeout = 8000
                connection.readTimeout = 8000
                connection.requestMethod = if (tokenExchange) "POST" else "GET"
                connection.setRequestProperty("Authorization", authorization)
                connection.setRequestProperty("Accept", if (tokenExchange) "*/*" else "application/json")
                if (tokenExchange) {
                    connection.setFixedLengthStreamingMode(0)
                    connection.doOutput = true
                    connection.outputStream.close()
                }
                val status = connection.responseCode
                val body = if (status == 200) connection.inputStream.use { input ->
                    val limit = if (tokenExchange) TOKEN_LIMIT else DATA_LIMIT
                    val buffer = ByteArray(8192)
                    val output = ByteArrayOutputStream()
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (output.size() + count > limit) return@runInterruptible GarminResponse(413)
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray().decodeToString(throwOnInvalidSequence = true)
                } else null
                val retry = connection.getHeaderField("Retry-After")?.trim()?.let { header ->
                    header.toLongOrNull()?.takeIf { it >= 0 }?.let { runCatching { Instant.now().plusSeconds(it) }.getOrNull() }
                        ?: runCatching { ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant() }.getOrNull()
                }
                GarminResponse(status, body, retry)
            } finally {
                connection.disconnect()
            }
        }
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

    suspend fun get(path: String): GarminResponse = mutex.withLock {
        val first = readWithActiveToken(path)
        if (first.status != 401) return@withLock first
        access = null
        val second = readWithActiveToken(path)
        if (second.status == 401) {
            access = null
            activeKey = null
            throw GarminFailure(SourceFailure.AuthorizationRequired)
        }
        second
    }

    private suspend fun readWithActiveToken(path: String): GarminResponse {
        val token = active().token
        val response = send(path, "Bearer $token", false)
        return GarminResponse(response.status, response.body, response.retryAt, listOfNotNull(token, activeKey))
    }

    private suspend fun active(): GarminAccess {
        access?.takeIf { it.expiresAt > now().plusSeconds(30) }?.let { return it }
        activeKey = null
        val key = vault.read() ?: throw GarminFailure(SourceFailure.AuthorizationRequired)
        return exchange(key).also { access = it; activeKey = key }
    }

    private suspend fun exchange(key: String): GarminAccess {
        val response = send(TOKEN_PATH, "ApiKey $key", true)
        return when (response.status) {
            200 -> parseGarminAccess(response.body.orEmpty(), now())
            401, 403 -> throw GarminFailure(SourceFailure.AuthorizationRequired)
            429 -> throw GarminFailure(SourceFailure.RateLimited(response.retryAt?.epochSecond))
            else -> throw GarminFailure(SourceFailure.Transport)
        }
    }

    private suspend fun send(path: String, authorization: String, exchange: Boolean): GarminResponse {
        repeat(2) { attempt ->
            pause(if (attempt == 0) 250 else 1000)
            requests.incrementAndGet()
            try {
                val response = transport.request(path, authorization, exchange)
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
