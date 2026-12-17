package io.github.chartedkey.arete.research

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.net.URLEncoder

internal const val HOME_NAME = "arete.local"
internal const val SIMPLE_URL = "http://$HOME_NAME:$HOME_PORT"

/** Paths identify the automation before payload parsing. Old clients can still POST to /apple. */
internal enum class AppleFeed(
    val field: String, val title: String, val path: String, val type: String?, vararg val groups: AppleGroup,
) {
    METRICS("metrics", "Показатели здоровья", "health", "healthmetrics",
        AppleGroup.HEALTH, AppleGroup.FOOD, AppleGroup.WATER),
    TRAINING("workouts", "Тренировки", "workouts", "workouts", AppleGroup.WORKOUT),
    TRACE(ECG, "ЭКГ", "ecg", null, AppleGroup.ECG),
    NOTIFICATIONS(ALERTS, "Уведомления о пульсе", "alerts", null, AppleGroup.ALERTS);

    fun accepts(allowed: Set<AppleGroup>) = groups.any { it in allowed }
    fun endpoint(base: String) = "$base$HOME_PATH/$path"

    // No authorization data in URLs. Unknown HAE datatype values must be picked in the app.
    fun link(base: String): String {
        require(base.matches(Regex("https?://[a-zA-Z0-9.-]+:$HOME_PORT")))
        val parameters = linkedMapOf("url" to endpoint(base), "name" to "ARETE $path",
            "format" to "json", "period" to "none", "interval" to "none",
            "aggregatedata" to "false", "syncinterval" to "minutes", "syncquantity" to "30",
            "enabled" to "false")
        if (type != null) parameters["datatype"] = type
        return parameters.entries.joinToString("&", "com.HealthExport://automation?") {
            it.key + "=" + URLEncoder.encode(it.value, "UTF-8").replace("+", "%20")
        }
    }

    fun qr(base: String) = QRCodeWriter().encode(link(base), BarcodeFormat.QR_CODE, 1, 1,
        mapOf(EncodeHintType.MARGIN to 4))
}

internal fun sameHome(expected: String?, actual: String?) = !expected.isNullOrBlank() && expected == actual

internal fun accessPointKey(address: String?): String? {
    val bssid = address?.lowercase() ?: return null
    if (!bssid.matches(Regex("([0-9a-f]{2}:){5}[0-9a-f]{2}")) ||
        bssid in setOf("00:00:00:00:00:00", "02:00:00:00:00:00", "ff:ff:ff:ff:ff:ff")) return null
    return sha256().digest(bssid.toByteArray()).b64()
}
