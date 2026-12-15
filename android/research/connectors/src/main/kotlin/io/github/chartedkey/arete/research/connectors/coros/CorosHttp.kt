package io.github.chartedkey.arete.research.connectors.coros

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

enum class CorosProblem {
    NETWORK, METADATA, REGISTRATION, CONSENT_DENIED, CALLBACK, AUTH_REQUIRED, ACCOUNT_MISMATCH,
    LOOPBACK_UNAVAILABLE, CALLBACK_LIMIT, CALLBACK_TIMEOUT, IDENTITY_UNCONFIRMED, PERMISSION, RATE_LIMIT, SERVER, RESPONSE_SIZE, PROTOCOL, TOOL_UNAVAILABLE, STORAGE
}

class CorosFailure(val problem: CorosProblem, val retryAfter: String? = null,
                   internal val bodyStarted: Boolean = false, val toolError: Boolean = false) : Exception(problem.name)

internal fun expect(valid: Boolean, problem: CorosProblem = CorosProblem.PROTOCOL) {
    if (!valid) throw CorosFailure(problem)
}

internal fun JSONObject.string(key: String): String =
    (opt(key) as? String)?.takeIf { it.isNotBlank() } ?: throw CorosFailure(CorosProblem.PROTOCOL)

internal fun json(text: String): JSONObject = try {
    JSONObject(text)
} catch (_: Exception) {
    throw CorosFailure(CorosProblem.PROTOCOL)
}

internal class Request(
    val url: String, val body: String? = null, val contentType: String = "application/json",
    val bearer: String? = null, val protocol: String? = null, val session: String? = null,
    val responseId: Int? = null, val probe: Boolean = false, val method: String = if (body == null) "GET" else "POST",
)

internal class Reply(
    val status: Int, val body: String = "", val session: String? = null, val sse: Boolean = false,
    val location: String? = null, val retryAfter: String? = null, val challenges: List<String> = emptyList(),
) {
    fun checked(): Reply {
        if (status in 200..299) return this
        val reason = when (status) {
            401 -> CorosProblem.AUTH_REQUIRED
            403 -> CorosProblem.PERMISSION
            429 -> CorosProblem.RATE_LIMIT
            in 500..599 -> CorosProblem.SERVER
            else -> CorosProblem.PROTOCOL
        }
        throw CorosFailure(reason, retryAfter?.takeIf { it.matches(Regex("[0-9]{1,8}")) })
    }
}

internal fun interface CorosTransport {
    suspend fun send(request: Request): Reply
}

internal object CorosHttps : CorosTransport {
    private val workers = Executors.newFixedThreadPool(2)

    override suspend fun send(request: Request): Reply = withTimeoutOrNull(35_000) {
        suspendCancellableCoroutine { continuation ->
            val active = AtomicReference<HttpsURLConnection?>()
            val job = workers.submit {
                var bodyStarted = false
                try {
                    val connection = URL(request.url).openConnection() as HttpsURLConnection
                    active.set(connection)
                    if (continuation.isActive) continuation.resume(exchange(connection, request) { bodyStarted = true })
                } catch (failure: Exception) {
                    continuation.resumeWithException(failure as? CorosFailure ?:
                        CorosFailure(CorosProblem.NETWORK, bodyStarted = bodyStarted))
                } finally {
                    active.getAndSet(null)?.disconnect()
                }
            }
            continuation.invokeOnCancellation {
                job.cancel(true)
                active.getAndSet(null)?.disconnect()
            }
        }
    } ?: throw CorosFailure(CorosProblem.NETWORK, bodyStarted = request.body != null)

    private fun exchange(http: HttpsURLConnection, request: Request, beforeWrite: () -> Unit): Reply {
        http.instanceFollowRedirects = false
        http.useCaches = false
        http.connectTimeout = 10_000
        http.readTimeout = 20_000
        http.requestMethod = request.method
        http.setRequestProperty("Accept", if (request.probe || request.bearer != null && request.url.endsWith("/mcp")) "application/json, text/event-stream" else "application/json")
        request.bearer?.let { http.setRequestProperty("Authorization", "Bearer $it") }
        request.protocol?.let { http.setRequestProperty("MCP-Protocol-Version", it) }
        request.session?.let { http.setRequestProperty("Mcp-Session-Id", it) }
        request.body?.let {
            val bytes = it.encodeToByteArray()
            http.doOutput = true
            http.setFixedLengthStreamingMode(bytes.size)
            http.setRequestProperty("Content-Type", request.contentType)
            http.outputStream.use { stream ->
                beforeWrite()
                stream.write(bytes)
            }
        }
        val status = http.responseCode
        val sse = http.contentType?.substringBefore(';')?.trim() == "text/event-stream"
        val stream = if (status >= 400) http.errorStream else http.inputStream
        val text = stream?.use {
            if (status !in 200..299 || request.probe) "" else readResponse(it, if (sse) request.responseId else null)
        }.orEmpty()
        return Reply(status, text, http.getHeaderField("Mcp-Session-Id"), sse,
            http.getHeaderField("Location"), http.getHeaderField("Retry-After"),
            http.headerFields.filterKeys { it.equals("WWW-Authenticate", ignoreCase = true) }.values.flatten())
    }
}

// Streamable HTTP may keep an event stream open after the addressed response.
internal fun readResponse(stream: InputStream, eventId: Int?, maxBytes: Int = 4 * 1024 * 1024): String {
    val buffer = ByteArray(8192)
    val bytes = ByteArrayOutputStream()
    var total = 0
    var blank = true
    while (true) {
        val count = stream.read(buffer)
        if (count < 0) break
        if (eventId == null) {
            expect(count <= maxBytes - total, CorosProblem.RESPONSE_SIZE)
            bytes.write(buffer, 0, count)
            total += count
            continue
        }
        for (i in 0 until count) {
            expect(++total <= maxBytes, CorosProblem.RESPONSE_SIZE)
            val byte = buffer[i].toInt()
            bytes.write(byte)
            if (byte == 13) continue
            if (byte == 10 && blank) {
                val event = bytes.toByteArray().decodeToString(throwOnInvalidSequence = true)
                bytes.reset()
                if (sseResult(event, eventId) != null) return event
            }
            blank = byte == 10
        }
    }
    return bytes.toByteArray().decodeToString(throwOnInvalidSequence = true)
}
