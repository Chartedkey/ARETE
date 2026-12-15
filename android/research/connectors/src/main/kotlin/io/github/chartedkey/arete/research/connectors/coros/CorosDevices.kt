package io.github.chartedkey.arete.research.connectors.coros

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/** Only these fixed labels can leave the decoder in a diagnostic report. */
enum class DeviceFormat { STRUCTURED, JSON_OBJECT, JSON_ARRAY, STRING_ARRAY, TEXT, MALFORMED, MIXED, LIMIT, NO_CONTENT }

internal class DeviceResult(val models: List<String?>?, val format: DeviceFormat)

private const val MAX_DEVICES = 128
private val modelFields = listOf("model", "deviceModel", "modelName", "deviceName", "name")
private val containers = listOf("devices", "deviceList", "deviceInfoList", "device", "deviceInfo", "data", "list", "result")

private fun model(row: JSONObject): String? = modelFields.firstNotNullOfOrNull { field ->
    (row.opt(field) as? String)?.trim()?.takeIf { it.length in 1..100 && it.none(Char::isISOControl) }
}

// Never treat prose or an arbitrary string (possibly an identifier) as a device name.
private fun parseBlock(raw: String): Any? {
    val text = raw.trim().removePrefix("\uFEFF").trim()
    val body = if (text.startsWith("```")) {
        if (text.substringBefore('\n').trim().lowercase() !in setOf("```json", "```") ||
            text.substringAfterLast('\n').trim() != "```") return null
        text.substringAfter('\n').substringBeforeLast('\n').trim()
    } else text
    if (!body.startsWith("[") && !body.startsWith("{")) return null
    val parser = JSONTokener(body)
    val value = parser.nextValue()
    return value.takeIf { parser.nextClean() == '\u0000' }
}

private fun decodeValue(value: Any?, depth: Int = 0, device: Boolean = false): DeviceResult? {
    if (depth > 5) return DeviceResult(null, DeviceFormat.LIMIT)
    when (value) {
        is String -> return decodeValue(parseBlock(value), depth + 1, device)
        is JSONArray -> {
            if (value.length() > MAX_DEVICES) return DeviceResult(null, DeviceFormat.LIMIT)
            val models = (0 until value.length()).map { index ->
                val row = value.optJSONObject(index) ?: return DeviceResult(null,
                    if (value.opt(index) is String) DeviceFormat.STRING_ARRAY else DeviceFormat.MIXED)
                model(row)
            }
            return DeviceResult(models, DeviceFormat.JSON_ARRAY)
        }
        is JSONObject -> {
            if (!value.isNull("error") || value.opt("success") == false) return DeviceResult(null, DeviceFormat.JSON_OBJECT)
            for (key in containers) {
                if (!value.isNull(key)) {
                    decodeValue(value.opt(key), depth + 1, key.startsWith("device"))?.let { return it }
                }
            }
            // A bare name on a wrapper or profile is not evidence of a single device.
            if (modelFields.any { (device || it != "name") && value.opt(it) is String }) {
                return DeviceResult(listOf(model(value)), DeviceFormat.JSON_OBJECT)
            }
        }
    }
    return null
}

internal fun decodeDevices(result: JSONObject): DeviceResult {
    try {
        val structured = result.opt("structuredContent")
        decodeValue(structured)?.let { return it }
        val content = result.optJSONArray("content")
        val missing = if (result.isNull("structuredContent")) DeviceFormat.NO_CONTENT else DeviceFormat.STRUCTURED
        if (content == null || content.length() == 0) return DeviceResult(null, missing)
        if (content.length() > MAX_DEVICES) return DeviceResult(null, DeviceFormat.LIMIT)
        val models = mutableListOf<String?>()
        for (i in 0 until content.length()) {
            val item = content.optJSONObject(i)
            if (item?.opt("type") != "text") return DeviceResult(null, DeviceFormat.MIXED)
            val raw = item.opt("text") as? String ?: return DeviceResult(null, DeviceFormat.MALFORMED)
            val block = parseBlock(raw) ?: return DeviceResult(null, DeviceFormat.TEXT)
            val decoded = decodeValue(block) ?: return DeviceResult(null, DeviceFormat.JSON_OBJECT)
            val rows = decoded.models ?: return decoded
            if (models.size + rows.size > MAX_DEVICES) return DeviceResult(null, DeviceFormat.LIMIT)
            models.addAll(rows)
        }
        return DeviceResult(models, DeviceFormat.TEXT)
    } catch (_: JSONException) {
        // JSON exception messages may embed the entire private response.
        return DeviceResult(null, DeviceFormat.MALFORMED)
    }
}
