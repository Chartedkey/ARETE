package io.github.chartedkey.arete.research.connectors.googlehealth

import io.github.chartedkey.arete.research.core.*
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.time.Instant
import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import org.json.JSONObject

val GOOGLE_HEALTH = ProviderId("google-health")
private const val SCOPE_PREFIX = "https://www.googleapis.com/auth/googlehealth."

enum class HealthScope(private val category: String) {
    METRICS("health_metrics_and_measurements"), SLEEP("sleep"), ACTIVITY("activity_and_fitness"), SETTINGS("settings");
    val wire: String get() = "$SCOPE_PREFIX$category.readonly"
}

class HealthGrant(val bearer: String, val scopes: Set<HealthScope>, val diagnostic: Boolean = false) {
    init { require(bearer.length in 12..8192 && bearer.matches(Regex("[A-Za-z0-9._~+/-]+=*"))) }
    override fun toString() = "HealthGrant(scopes=$scopes)"
}

interface HealthCredentials {
    fun current(): HealthGrant?
    suspend fun refresh(rejected: HealthGrant): HealthGrant?
}

enum class HealthTime(val filter: String, val windowDays: Long, val pageSize: Int) {
    SAMPLE("sample_time.civil_time", 1, 350),
    DAILY("date", 7, 100),
    INTERVAL("interval.civil_start_time", 1, 250),
    SLEEP("interval.civil_end_time", 3, 25),
    EXERCISE("interval.civil_start_time", 3, 25),
    ROLLUP("", 7, 50)
}

enum class HealthResource(val path: String, val scope: HealthScope, val time: HealthTime) {
    HEART("heart-rate", HealthScope.METRICS, HealthTime.SAMPLE),
    RESTING("daily-resting-heart-rate", HealthScope.METRICS, HealthTime.DAILY),
    HRV("heart-rate-variability", HealthScope.METRICS, HealthTime.SAMPLE),
    DAILY_HRV("daily-heart-rate-variability", HealthScope.METRICS, HealthTime.DAILY),
    OXYGEN("oxygen-saturation", HealthScope.METRICS, HealthTime.SAMPLE),
    DAILY_OXYGEN("daily-oxygen-saturation", HealthScope.METRICS, HealthTime.DAILY),
    RESPIRATORY("daily-respiratory-rate", HealthScope.METRICS, HealthTime.DAILY),
    RESPIRATORY_SLEEP("respiratory-rate-sleep-summary", HealthScope.METRICS, HealthTime.SAMPLE),
    TEMPERATURE("daily-sleep-temperature-derivations", HealthScope.METRICS, HealthTime.DAILY),
    SLEEP("sleep", HealthScope.SLEEP, HealthTime.SLEEP),
    STEPS("steps", HealthScope.ACTIVITY, HealthTime.INTERVAL),
    DISTANCE("distance", HealthScope.ACTIVITY, HealthTime.INTERVAL),
    ACTIVE_ENERGY("active-energy-burned", HealthScope.ACTIVITY, HealthTime.INTERVAL),
    TOTAL_ENERGY("total-calories", HealthScope.ACTIVITY, HealthTime.ROLLUP),
    ACTIVE_MINUTES("active-minutes", HealthScope.ACTIVITY, HealthTime.INTERVAL),
    ZONE_MINUTES("active-zone-minutes", HealthScope.ACTIVITY, HealthTime.INTERVAL),
    ACTIVITY_LEVEL("activity-level", HealthScope.ACTIVITY, HealthTime.INTERVAL),
    SEDENTARY("sedentary-period", HealthScope.ACTIVITY, HealthTime.INTERVAL),
    ZONES("daily-heart-rate-zones", HealthScope.METRICS, HealthTime.DAILY),
    DAILY_VO2("daily-vo2-max", HealthScope.ACTIVITY, HealthTime.DAILY),
    VO2("vo2-max", HealthScope.ACTIVITY, HealthTime.SAMPLE),
    RUN_VO2("run-vo2-max", HealthScope.ACTIVITY, HealthTime.SAMPLE),
    EXERCISE("exercise", HealthScope.ACTIVITY, HealthTime.EXERCISE);

    val field get() = path.split('-').let { words -> words.first() + words.drop(1).joinToString("") { it.replaceFirstChar(Char::uppercaseChar) } }
}

data class HealthWindow(val resource: HealthResource, val first: LocalDate, val endExclusive: LocalDate) {
    init { require(endExclusive > first && endExclusive <= first.plusDays(resource.time.windowDays)) }

    internal fun request(cursor: String?): HealthRequest {
        require(cursor == null || cursor.length in 1..8192)
        val path = "dataTypes/${resource.path}/dataPoints"
        val token = cursor?.let { mapOf("pageToken" to it) }.orEmpty()
        if (resource.time == HealthTime.ROLLUP) {
            fun civil(date: LocalDate) = JSONObject().put("date", JSONObject()
                .put("year", date.year).put("month", date.monthValue).put("day", date.dayOfMonth)).put("time", JSONObject())
            val body = JSONObject().put("range", JSONObject().put("start", civil(first)).put("end", civil(endExclusive)))
                .put("windowSizeDays", 1).put("dataSourceFamily", "users/me/dataSourceFamilies/google-wearables")
                .put("pageSize", resource.time.pageSize).put("pageToken", cursor)
            return HealthRequest("$path:dailyRollUp", emptyMap(), body)
        }
        val field = "${resource.path.replace('-', '_')}.${resource.time.filter}"
        return HealthRequest(path, token + mapOf("pageSize" to resource.time.pageSize.toString(),
            "filter" to "$field >= \"$first\" AND $field < \"$endExclusive\""))
    }
}

internal class HealthRequest(val path: String, val query: Map<String, String> = emptyMap(), val body: JSONObject? = null)
enum class HealthNetworkIssue { DNS, TIMEOUT, TLS, CONNECT, INTERRUPTED, IO }

internal fun IOException.networkIssue(): HealthNetworkIssue = when (this) {
    is java.net.UnknownHostException -> HealthNetworkIssue.DNS
    is java.net.SocketTimeoutException -> HealthNetworkIssue.TIMEOUT
    is javax.net.ssl.SSLException -> HealthNetworkIssue.TLS
    is java.net.ConnectException, is java.net.NoRouteToHostException -> HealthNetworkIssue.CONNECT
    is java.io.EOFException, is java.io.InterruptedIOException, is java.net.SocketException -> HealthNetworkIssue.INTERRUPTED
    else -> HealthNetworkIssue.IO
}

data class HealthHttpInfo(val status: Int? = null, val responseBytes: Int? = null, val declaredSize: Boolean = false,
                          val network: HealthNetworkIssue? = null)

enum class HealthReason {
    HTTP_STATUS, AUTH_REQUIRED, SCOPE_DENIED, NETWORK, BODY_READ, BODY_LIMIT, INVALID_UTF8, INVALID_JSON,
    INVALID_PAGE, INVALID_RECORDS, INVALID_CURSOR, PAGINATION_LIMIT, STORAGE_REJECTED, STORAGE_FAILURE, UNEXPECTED, CANCELLED
}

internal class HealthResponse(val status: Int, val json: JSONObject? = null, val retryAt: Instant? = null,
                              val http: HealthHttpInfo = HealthHttpInfo(status))

internal fun interface HealthTransport {
    suspend fun send(request: HealthRequest, bearer: String): HealthResponse
}

class HealthFailure(
    val status: Int,
    val retryAt: Instant? = null,
    val reason: HealthReason = HealthReason.HTTP_STATUS,
    val http: HealthHttpInfo = HealthHttpInfo(),
) : IOException("Google Health request failed ($status, $reason)")

class HealthPageResponse(val json: JSONObject, val http: HealthHttpInfo)

internal class HealthHttpsTransport : HealthTransport {
    override suspend fun send(request: HealthRequest, bearer: String): HealthResponse = runInterruptible(Dispatchers.IO) {
        val parameters = request.query.entries.joinToString("&") { (key, value) ->
            "$key=${URLEncoder.encode(value, Charsets.UTF_8.name())}"
        }
        val suffix = if (parameters.isEmpty()) "" else "?$parameters"
        val connection = URI("https://health.googleapis.com/v4/users/me/${request.path}$suffix")
            .toURL().openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 8000
            connection.readTimeout = 12000
            connection.setRequestProperty("Authorization", "Bearer $bearer")
            connection.setRequestProperty("Accept", "application/json")
            request.body?.let {
                val bytes = it.toString().encodeToByteArray()
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { out -> out.write(bytes) }
            }
            val status = connection.responseCode
            val retry = connection.getHeaderField("Retry-After")?.let(::healthRetryAfter)
            if (status != 200) {
                val size = connection.getHeaderField("Content-Length")?.toIntOrNull()?.takeIf { it >= 0 }
                return@runInterruptible HealthResponse(status, retryAt = retry, http = HealthHttpInfo(status, size, declaredSize = size != null))
            }

            val data = ByteArrayOutputStream()
            try {
                connection.inputStream.use { input ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (data.size() + count > 4 * 1024 * 1024) {
                            throw HealthFailure(413, reason = HealthReason.BODY_LIMIT, http = HealthHttpInfo(status, data.size() + count))
                        }
                        data.write(buffer, 0, count)
                    }
                }
            } catch (failure: HealthFailure) {
                throw failure
            } catch (failure: IOException) {
                throw HealthFailure(503, reason = HealthReason.BODY_READ,
                    http = HealthHttpInfo(status, data.size(), network = failure.networkIssue()))
            }
            val info = HealthHttpInfo(status, data.size())
            val text = try {
                data.toByteArray().decodeToString(throwOnInvalidSequence = true)
            } catch (_: java.nio.charset.CharacterCodingException) {
                throw HealthFailure(422, reason = HealthReason.INVALID_UTF8, http = info)
            }
            val result = try {
                JSONObject(text.ifBlank { "{}" }.replace(bearer, "[redacted]"))
            } catch (_: org.json.JSONException) {
                throw HealthFailure(422, reason = HealthReason.INVALID_JSON, http = info)
            }
            HealthResponse(status, result, retry, info)
        } finally {
            connection.disconnect()
        }
    }
}

internal fun healthRetryAfter(header: String, now: Instant = Instant.now()): Instant? =
    header.trim().toLongOrNull()?.takeIf { it >= 0 }?.let { runCatching { now.plusSeconds(it) }.getOrNull() }
        ?: runCatching { ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant() }.getOrNull()

class GoogleHealthApi internal constructor(
    private val credentials: HealthCredentials,
    private val transport: HealthTransport,
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    constructor(credentials: HealthCredentials) : this(credentials, HealthHttpsTransport())

    suspend fun identity(grant: HealthGrant): String {
        val id = checked(transport.send(HealthRequest("identity"), grant.bearer)).optString("healthUserId")
        if (!id.matches(Regex("[A-Za-z0-9-]{1,63}"))) throw HealthFailure(422)
        return id
    }

    suspend fun page(window: HealthWindow, cursor: String?): HealthPageResponse = read(window.request(cursor), window.resource.scope)
        .let { HealthPageResponse(checked(it), it.http) }

    suspend fun pairedDevices(cursor: String?): JSONObject {
        require(cursor == null || cursor.length in 1..8192)
        val query = mapOf("pageSize" to "50") + cursor?.let { mapOf("pageToken" to it) }.orEmpty()
        return checked(read(HealthRequest("pairedDevices", query), HealthScope.SETTINGS))
    }

    private suspend fun read(request: HealthRequest, scope: HealthScope): HealthResponse {
        var refreshed = false
        var grant = credentials.current() ?: throw HealthFailure(401, reason = HealthReason.AUTH_REQUIRED)
        repeat(3) { attempt ->
            if (!grant.diagnostic && scope !in grant.scopes) throw HealthFailure(403, reason = HealthReason.SCOPE_DENIED)
            var transportFailure: HealthFailure? = null
            val response = try {
                transport.send(request, grant.bearer)
            } catch (failure: HealthFailure) {
                if (failure.status !in 500..599) throw failure
                transportFailure = failure
                HealthResponse(failure.status, retryAt = failure.retryAt, http = failure.http)
            } catch (failure: IOException) {
                val info = HealthHttpInfo(network = failure.networkIssue())
                transportFailure = HealthFailure(503, reason = HealthReason.NETWORK, http = info)
                HealthResponse(503, http = info)
            }
            if (transportFailure != null && response.http.network == HealthNetworkIssue.TLS) throw transportFailure
            if (response.status == 401 && !refreshed && attempt < 2) {
                refreshed = true
                grant = credentials.refresh(grant) ?: throw HealthFailure(401, reason = HealthReason.AUTH_REQUIRED, http = response.http)
            } else if (response.status in 500..599 && attempt < 2) {
                val now = Instant.now()
                val retryAt = response.retryAt
                if (retryAt != null && retryAt > now.plusSeconds(8)) throw HealthFailure(response.status, retryAt, http = response.http)
                val delayMillis = retryAt?.takeIf { it > now }?.let { java.time.Duration.between(now, it).toMillis() } ?: 0L
                pause(maxOf(350L shl attempt, delayMillis))
            } else return response.also { transportFailure?.let { throw it } }
        }
        throw HealthFailure(503, reason = HealthReason.NETWORK)
    }

    private fun checked(response: HealthResponse): JSONObject =
        response.json?.takeIf { response.status == 200 && !it.has("error") }
            ?: throw HealthFailure(if (response.status == 200) 422 else response.status, response.retryAt,
                if (response.status == 200) HealthReason.INVALID_PAGE else HealthReason.HTTP_STATUS, response.http)
}
