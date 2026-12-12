package io.github.chartedkey.arete.datalab

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import javax.net.ssl.HttpsURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Instant
import java.time.LocalDate

internal const val MAX_COLLECTOR_PAGE_BYTES = 8 * 1024 * 1024

internal fun InputStream.readBounded(limit: Int): ByteArray = ByteArrayOutputStream().use { output ->
    val buffer = ByteArray(16 * 1024)
    while (true) {
        if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
        val count = read(buffer)
        if (count < 0) break
        if (output.size() + count > limit) throw CollectorFailure(Availability.ERROR, "payload_limit")
        output.write(buffer, 0, count)
    }
    output.toByteArray()
}

internal data class HttpPage(val status: Int, val json: Any? = null, val retrySeconds: Long? = null)
internal typealias CollectorGet = suspend (path: String, query: Map<String, String>) -> HttpPage

internal enum class CollectorEndpoint(val host: String) {
    GARMIN("personal.connectapi.garmin.com"), GOOGLE("health.googleapis.com");

    fun accepts(path: String, parameters: Set<String>): Boolean = when (this) {
        GARMIN -> path.matches(garminPath) && parameters.all { it in setOf("date", "startDate", "endDate") }
        GOOGLE -> (path == "/v4/users/me/pairedDevices" ||
            googleCollectorMetrics.any { it.id != "paired_devices" && path == "/v4/users/me/dataTypes/${it.id}/dataPoints" }) &&
            parameters.all { it in setOf("filter", "pageSize", "pageToken") }
    }
}

private val apiDay = """[0-9]{4}-[0-9]{2}-[0-9]{2}"""
private val garminPath = Regex("""/(hrv-service/hrv/(?:daily/$apiDay/$apiDay|$apiDay)|sleep-service/sleep/dailySleep|usersummary-service/v2/dailysummaries|wellness-service/wellness/(?:dailyHeartRate|bodyBattery/reports/daily|daily/spo2acclimation/$apiDay))""")

internal fun collectorGet(endpoint: CollectorEndpoint, token: String): CollectorGet {
    var denied = false
    return { path, query ->
        require(endpoint.accepts(path, query.keys))
        if (denied) HttpPage(401) else runInterruptible {
            val params = query.entries.joinToString("&") { (k, v) ->
                k + "=" + URLEncoder.encode(v, Charsets.UTF_8.name())
            }
            val url = URL("https://" + endpoint.host + path + if (params.isEmpty()) "" else "?$params")
            val connection = url.openConnection() as HttpsURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.connectTimeout = 8_000
                connection.readTimeout = 8_000
                connection.setRequestProperty("Authorization", "Bearer $token")
                connection.setRequestProperty("Accept", "application/json")
                val status = connection.responseCode
                if (status == 401) denied = true
                val body = if (status in 200..299) connection.inputStream.use { stream ->
                    val text = stream.readBounded(MAX_COLLECTOR_PAGE_BYTES).toString(Charsets.UTF_8)
                    if (text.isBlank()) JSONObject() else JSONTokener(text.replace(token, "[redacted]")).nextValue()
                } else null
                HttpPage(status, body, connection.getHeaderField("Retry-After")?.toLongOrNull())
            } finally {
                connection.disconnect()
            }
        }
    }
}

internal suspend fun readRemote(get: CollectorGet, path: String, query: Map<String, String>): Any {
    repeat(3) { attempt ->
        val response = try {
            get(path, query)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            HttpPage(503)
        }
        when (response.status) {
            in 200..299 -> return response.json ?: JSONObject()
            401 -> throw CollectorFailure(Availability.EXPIRED, "http_401")
            403 -> throw CollectorFailure(Availability.DENIED, "http_403")
            404, 405 -> throw CollectorFailure(Availability.UNSUPPORTED, "http_${response.status}")
            429, in 500..599 -> {
                val retrySeconds = response.retrySeconds
                if (attempt == 2 || (retrySeconds != null && retrySeconds > 8)) {
                    throw CollectorFailure(Availability.ERROR, "http_${response.status}")
                }
                delay(maxOf(350L * (1 shl attempt), (retrySeconds ?: 0L) * 1_000))
            }
            else -> throw CollectorFailure(Availability.ERROR, "http_${response.status}")
        }
    }
    error("Unreachable retry state")
}

private val sensitive = setOf("token", "accesstoken", "refreshtoken", "idtoken", "authorization", "cookie",
    "setcookie", "clientsecret", "apikey", "password", "pagetoken", "nextpagetoken", "cursor", "nextcursor",
    "macaddress", "serialnumber", "serial", "email", "firstname", "lastname", "fullname", "displayname",
    "userprofilepk", "userid", "healthuserid", "profileid", "username", "profile", "headers", "accountid",
    "dateofbirth", "birthdate", "birthyear", "location", "latitude", "longitude", "latitudeindegree", "longitudeindegree", "notes",
    "clientid", "request", "requesturi", "requesturl", "jwt", "oauthcode", "ownerid", "owner", "personid", "credential", "credentials", "secret", "bearer", "authorizationcode", "url")
private val resourcePath = Regex("""(?:users|profiles)/[^\s]+""", RegexOption.IGNORE_CASE)

private val credentialText = Regex("""(?i)\b(?:Bearer|Basic)\s+[a-z0-9._~+/=-]{8,}|\bya29\.[a-z0-9._~+/=-]{8,}|\beyJ[a-z0-9_-]+\.[a-z0-9_-]+\.[a-z0-9_-]+""")

internal fun cleanResponse(value: Any?): Any? = cleanResponse(value, 0)

private fun cleanResponse(value: Any?, depth: Int): Any? {
    if (depth > 48) throw CollectorFailure(Availability.ERROR, "payload_nesting")
    return when (value) {
        is JSONObject -> JSONObject().apply {
            for (key in value.keys()) {
                val canonical = key.lowercase().filter(Char::isLetterOrDigit)
                if (canonical == "displayname" && value.string(key).equals("Fitbit Air", true)) {
                    put(key, "Fitbit Air")
                    continue
                }
                if (canonical in sensitive || canonical.endsWith("token") || canonical.endsWith("secret")) continue
                val field = value.opt(key)
                if ((canonical == "name" || canonical.endsWith("id") || canonical == "dailySleepDtoId".lowercase()) && field !is JSONObject && field !is JSONArray && field != null && field != JSONObject.NULL) {
                    put(key, "sha256:" + digest(field.toString().toByteArray()))
                } else put(key, cleanResponse(field, depth + 1))
            }
        }
        is JSONArray -> JSONArray().apply {
            for (i in 0 until value.length()) put(cleanResponse(value.opt(i), depth + 1))
        }
        is String -> resourcePath.replace(credentialText.replace(value, "[redacted]")) {
            "sha256:" + digest(it.value.toByteArray())
        }
        else -> value
    }
}

private data class GoogleMetric(val id: String, val label: String, val unit: String, val time: String, val method: String? = null) {
    val metric = CollectorMetric(id, label, unit)
    val field = id.split('-').let { parts -> parts.first() + parts.drop(1).joinToString("") { it.replaceFirstChar(Char::uppercaseChar) } }

    fun filter(window: NightWindow): String {
        val prefix = id.replace('-', '_') + "." + when (time) {
            "date" -> "date"
            "sleep" -> "interval.end_time"
            else -> "sample_time.physical_time"
        }
        val (from, to) = when (time) {
            "date" -> window.firstDate.toString() to window.lastDate.plusDays(1).toString()
            "sleep" -> window.start.toString() to minOf(Instant.now(), window.end.plusSeconds(36 * 3600)).toString()
            else -> window.start.toString() to window.end.toString()
        }
        return "$prefix >= \"$from\" AND $prefix < \"$to\""
    }
}

private val googleMetrics = listOf(
    GoogleMetric("sleep", "Сон и стадии", "UTC, категории", "sleep"),
    GoogleMetric("heart-rate", "ЧСС", "bpm", "sample"),
    GoogleMetric("daily-heart-rate-variability", "ВСР · сводка", "ms", "date", "vendor_unknown"),
    GoogleMetric("heart-rate-variability", "ВСР · RMSSD", "ms", "sample", "RMSSD"),
    GoogleMetric("daily-resting-heart-rate", "ЧСС в покое", "bpm", "date", "vendor_daily"),
    GoogleMetric("daily-respiratory-rate", "Дыхание · сводка", "breaths/min", "date"),
    GoogleMetric("respiratory-rate-sleep-summary", "Дыхание во сне", "breaths/min", "sample"),
    GoogleMetric("oxygen-saturation", "SpO₂ · ряд", "%", "sample"),
    GoogleMetric("daily-oxygen-saturation", "SpO₂ · сводка", "%", "date"),
    GoogleMetric("daily-sleep-temperature-derivations", "Температура кожи · сводка", "°C", "date"),
    GoogleMetric("paired_devices", "Синхронизация Fitbit Air", "UTC", "metadata")
)
internal val googleCollectorMetrics = googleMetrics.map { it.metric }

internal class FitbitCollector(
    private val get: CollectorGet?,
    private val imported: ((String) -> List<java.io.File>)? = null
) : CollectorSource {
    override val device = CollectorDevice.FITBIT
    override val channel = if (imported == null) "google_health_api_v4" else "google_health_api_v4_local_json_import"
    override val metrics = googleCollectorMetrics

    override suspend fun page(metric: CollectorMetric, window: NightWindow, cursor: String?): CollectorPage {
        val descriptor = googleMetrics.first { it.metric == metric }
        val files = imported?.invoke(metric.id)
        if (cursor == "missing_import_page") throw CollectorFailure(Availability.PARTIAL, "remaining_json_pages_not_imported")
        val index = cursor?.toIntOrNull() ?: 0
        val body = if (files != null) {
            val file = files.getOrNull(index) ?: throw CollectorFailure(Availability.NOT_ATTEMPTED, "json_not_selected")
            JSONObject(file.inputStream().use { it.readBounded(MAX_COLLECTOR_PAGE_BYTES).toString(Charsets.UTF_8) })
        } else {
            val client = get ?: throw CollectorFailure(Availability.NOT_ATTEMPTED, "bearer_required")
            val parameters = mutableMapOf<String, String>()
            cursor?.let { parameters["pageToken"] = it }
            val path = if (metric.id == "paired_devices") {
                "/v4/users/me/pairedDevices"
            } else {
                parameters["pageSize"] = if (metric.id == "sleep") "25" else "1440"
                parameters["filter"] = descriptor.filter(window)
                "/v4/users/me/dataTypes/${metric.id}/dataPoints"
            }
            readRemote(client, path, parameters) as? JSONObject ?: throw CollectorFailure(Availability.ERROR, "unexpected_response")
        }
        if (body.has("error")) throw CollectorFailure(Availability.ERROR, "imported_api_error")
        val vendorNext = body.string("nextPageToken")
        val missingImport = files != null && body.optBoolean("areteImportOmittedCursor")
        val next = if (files == null) vendorNext else (index + 1).takeIf { it < files.size }?.toString()
        if (metric.id == "paired_devices") {
            val devices = body.optJSONArray("pairedDevices") ?: JSONArray()
            val records = devices.objects().filter { it.string("deviceVersion").equals("Fitbit Air", true) }.toList()
            return CollectorPage(cleanResponse(body)!!, records.map { item ->
                obj("channel" to channel, "metric" to metric.id, "source" to "FITBIT", "model" to "Fitbit Air",
                    "lastSyncTimeUtc" to item.string("lastSyncTime"), "vendorFields" to cleanResponse(item))
            }, next ?: "missing_import_page".takeIf { missingImport }, devices.length(), records.mapNotNull { it.string("lastSyncTime").instant() }.maxOrNull(),
                excludedByProvenance = devices.length() - records.size)
        }
        val points = body.optJSONArray("dataPoints") ?: JSONArray()
        var excluded = 0
        val rows = points.objects().mapNotNull { point ->
            val value = point.optJSONObject(descriptor.field)
                ?: throw CollectorFailure(Availability.ERROR, "unexpected_data_type")
            val interval = value.optJSONObject("interval")
            val sample = value.optJSONObject("sampleTime")
            val start = interval?.string("startTime").instant() ?: sample?.string("physicalTime").instant()
            val end = interval?.string("endTime").instant()
            val dateObject = value.optJSONObject("date")
            val day = dateObject?.let {
                runCatching { LocalDate.of(it.getInt("year"), it.getInt("month"), it.getInt("day")) }.getOrNull()
            } ?: value.string("date").date()
            val included = when {
                day != null -> day in window.firstDate..window.lastDate
                start != null && end != null -> window.overlaps(start, end)
                start != null -> window.contains(start)
                else -> false
            }
            if (!included) return@mapNotNull null
            val source = point.optJSONObject("dataSource") ?: point.optJSONObject("source")
            val device = source?.optJSONObject("device")
            val platform = source?.string("platform")
            val model = device?.string("displayName") ?: device?.string("model")
            val cleanSource = source?.let {
                val meta = cleanResponse(it) as JSONObject
                meta.optJSONObject("device")?.put("productModel", model?.takeIf { text -> text.equals("Fitbit Air", true) })
                meta
            }
            val belongs = platform == "FITBIT" && model.equals("Fitbit Air", true)
            if (!belongs) excluded++
            obj("channel" to channel, "metric" to metric.id, "unit" to metric.unit, "method" to descriptor.method,
                "scope" to when { day != null -> "vendor_daily"; end != null -> "session"; else -> "sample" },
                "vendorDate" to day, "startUtc" to start, "endUtc" to end,
                "analysisClipStartUtc" to start?.let { maxOf(it, window.start) }.takeIf { end != null },
                "analysisClipEndUtc" to end?.let { minOf(it, window.end) }, "source" to cleanSource,
                "targetDeviceConfirmed" to belongs, "version" to (value.string("updateTime") ?: point.string("updateTime")),
                "recordId" to point.string("name")?.let { digest(it.toByteArray()) }, "vendorFields" to cleanResponse(value))
        }.toList()
        val targetRows = rows.filter { it.optBoolean("targetDeviceConfirmed") }
        val raw = obj("originalResponse" to cleanResponse(body), "otherOrUnconfirmedDeviceRecords" to JSONArray(rows - targetRows.toSet()),
            "importMorePagesAvailable" to (missingImport && next == null))
        if (missingImport && next == null) {
            // Keep the last supplied page and mark incomplete import, without storing the cursor.
            return CollectorPage(raw, targetRows, "missing_import_page", points.length(), excludedByProvenance = excluded)
        }
        return CollectorPage(raw, targetRows, next, points.length(), excludedByProvenance = excluded)
    }
}
