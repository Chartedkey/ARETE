package io.github.chartedkey.arete.research.connectors.googlehealth

import java.security.MessageDigest
import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject

internal const val HEALTH_ARCHIVE_VERSION = 1
internal const val HEALTH_ARCHIVE_MEDIA = "application/vnd.arete.google-health+json"
internal val HEALTH_DATE_TIME = Regex("[0-9T:Z+.\\-]{10,40}")
internal val HEALTH_DURATION = Regex("-?[0-9]{1,14}(\\.[0-9]{1,9})?s")
private val modelText = Regex("[A-Za-z0-9][A-Za-z0-9 ._()+-]{0,47}")
private val applicationId = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*){1,8}")
private val likelySecret = Regex("(?i)(ya29[._-]|bearer|eyJ[a-z0-9_-]{8}|gh[pousr]_|token|password)")
private val resourceName = Regex("users/[A-Za-z0-9/_:.-]{1,1024}")
private val schemas by lazy {
    JSONObject(checkNotNull(HealthGrant::class.java.getResourceAsStream("/google-health/v4-fields.json"))
        .bufferedReader().use { it.readText() })
}

internal fun healthHash(value: String): String {
    val digits = "0123456789abcdef"
    val hash = MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray())
    return buildString(hash.size * 2) {
        for (byte in hash) {
            append(digits[(byte.toInt() ushr 4) and 15])
            append(digits[byte.toInt() and 15])
        }
    }
}

internal fun archiveObject(type: String, input: JSONObject, namespace: String, invalidField: () -> Unit = {}): JSONObject {
    fun clean(value: Any?, rule: Any): Any? {
        if (value == null || value == JSONObject.NULL) return null
        val cleaned = when (rule) {
            is JSONArray -> (value as? JSONArray)?.let { array -> JSONArray().apply {
                for (i in 0 until array.length()) clean(array.opt(i), rule.get(0))?.let(::put)
            } }
            is JSONObject -> (value as? String)?.takeIf { tag ->
                val allowed = rule.getJSONArray("enum")
                (0 until allowed.length()).any { allowed.optString(it) == tag }
            }
            is String -> when {
                rule.startsWith("@") -> (value as? JSONObject)?.let { archiveObject(rule.drop(1), it, namespace, invalidField) }
                rule == "opaque" -> (value as? String)?.takeIf(resourceName::matches)?.let { healthHash("$namespace/$it") }
                rule == "number" || rule == "integer" -> when (value) {
                    is Number -> value.takeIf { it.toDouble().isFinite() }
                    is String -> value.takeIf { it.length <= 32 && it.toDoubleOrNull()?.isFinite() == true }
                    else -> null
                }
                rule == "boolean" -> value as? Boolean
                rule == "google-datetime" -> (value as? String)?.takeIf(HEALTH_DATE_TIME::matches)
                    ?.takeIf { runCatching { Instant.parse(it) }.isSuccess }
                rule == "google-duration" -> (value as? String)?.takeIf(HEALTH_DURATION::matches)
                rule == "app" -> (value as? String)?.takeIf { it.length <= 100 && applicationId.matches(it) && !likelySecret.containsMatchIn(it) }
                rule == "device" -> (value as? String)?.takeIf { modelText.matches(it) && !likelySecret.containsMatchIn(it) && it.any(Char::isLetter) }
                else -> null
            }
            else -> null
        }
        // Untrusted free text and identifiers may be removed by policy, independently of record validity.
        if (cleaned == null && rule !in setOf("opaque", "app", "device")) invalidField()
        return cleaned
    }
    val shape = schemas.getJSONObject(type)
    return JSONObject().apply {
        for (key in shape.keys().asSequence().sorted()) clean(input.opt(key), shape.get(key))?.let { put(key, it) }
    }
}

internal fun JSONObject.obj(key: String) = optJSONObject(key)
internal fun JSONObject.text(key: String) = opt(key) as? String
internal fun JSONObject.number(key: String): Double? = when (val value = opt(key)) {
    is Number -> value.toDouble().takeIf(Double::isFinite)
    is String -> value.toDoubleOrNull()?.takeIf(Double::isFinite)
    else -> null
}
internal fun JSONObject.objects(key: String): List<JSONObject> = optJSONArray(key)?.let { array ->
    (0 until array.length()).mapNotNull(array::optJSONObject)
}.orEmpty()
private val firstHealthInstant = Instant.parse("0001-01-01T00:00:00Z")
private val lastHealthInstant = Instant.parse("9999-12-31T23:59:59.999999999Z")

internal fun JSONObject.instant(key: String) = text(key)?.let {
    runCatching { Instant.parse(it) }.getOrNull()?.takeIf { value -> value in firstHealthInstant..lastHealthInstant }
}

data class HealthDeviceDiagnostic(
    val version: String?,
    val type: String?,
    val batteryPercent: Int?,
    val batteryStatus: String?,
    val lastSync: Instant?,
    val features: List<String>,
)

fun parseHealthDevices(response: JSONObject): List<HealthDeviceDiagnostic> =
    response.objects("pairedDevices").take(100).map {
        val clean = archiveObject("PairedDevice", it, "diagnostic")
        val features = clean.optJSONArray("features") ?: JSONArray()
        HealthDeviceDiagnostic(clean.text("deviceVersion"), clean.text("deviceType"),
            clean.number("batteryLevel")?.toInt()?.takeIf { value -> value in 0..100 },
            clean.text("batteryStatus"), clean.instant("lastSyncTime"),
            (0 until features.length()).map(features::getString))
    }
