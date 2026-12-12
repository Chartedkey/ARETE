package io.github.chartedkey.arete.datalab

import org.json.JSONArray
import java.time.Duration

private val samsungUnits = mapOf(
    "sleep" to "ISO duration, vendor stages, Samsung score",
    "heart_rate" to "bpm",
    "oxygen_saturation" to "%",
    "sleep_oxygen" to "%",
    "skin_temperature" to "°C",
    "sleep_skin_temperature" to "°C",
    "energy_score" to "Samsung score"
)
private val healthUnits = mapOf("sleep" to "vendor stages", "heart_rate" to "bpm",
    "oxygen_saturation" to "%", "skin_temperature" to "°C, Δ°C",
    "resting_heart_rate" to "bpm", "hrv_rmssd" to "ms", "respiratory_rate" to "breaths/min")

internal class LocalCollector(
    override val device: CollectorDevice,
    private val reader: ReadAdapter,
    private val acceptedSamsungModel: String? = null
) : CollectorSource {
    private val direct = reader is SamsungChannel
    override val channel = if (direct) "samsung_health_data_sdk_1_1_0" else "android_health_connect"
    private val units = if (direct) samsungUnits else healthUnits
    override val metrics = reader.metrics.filter { it.key in units }.map { CollectorMetric(it.key, it.label, units.getValue(it.key)) } +
        if (direct) listOf(CollectorMetric("hrv", "ВСР", "ms"), CollectorMetric("stress", "Стресс", "vendor score"),
            CollectorMetric("resting_heart_rate", "ЧСС в покое", "bpm"), CollectorMetric("respiratory_rate", "Дыхание", "breaths/min"))
        else emptyList()

    private var access: Access? = null

    override suspend fun page(metric: CollectorMetric, window: NightWindow, cursor: String?): CollectorPage {
        if (metric.id !in units) throw CollectorFailure(Availability.UNSUPPORTED, "sdk_type_unavailable")
        val type = reader.metrics.firstOrNull { it.key == metric.id }
            ?: throw CollectorFailure(Availability.UNSUPPORTED, "sdk_type_unavailable")
        val grants = access ?: reader.access().also { access = it }
        when (grants.metrics[type.key]) {
            Coverage.DENIED -> throw CollectorFailure(Availability.DENIED, "permission")
            Coverage.UNAVAILABLE -> throw CollectorFailure(Availability.UNSUPPORTED, "provider_unavailable")
            else -> Unit
        }
        // SDK time filtering is by range. Read an extra day on each side for whole sleep records.
        val range = when {
            metric.id == "energy_score" -> ClosedOpenRange(window.start, window.end, window.zone)
            metric.id == "sleep" || metric.id.startsWith("sleep_") -> ClosedOpenRange(
                window.start.minus(Duration.ofHours(36)), window.end.plus(Duration.ofHours(36)), window.zone)
            else -> ClosedOpenRange(window.start, window.end, window.zone)
        }
        val page = when (reader) {
            is SamsungChannel -> reader.collectorRead(type, range, cursor)
            is HealthAudit -> reader.collectorRead(type, range, cursor)
            else -> reader.read(type, range, cursor)
        }
        val candidates = sortedSetOf<String>()
        val target = mutableListOf<org.json.JSONObject>()
        var excluded = 0
        val records = page.records.mapNotNull { item ->
            val day = item.collectorFields?.string("vendorLocalDate").date().takeIf { metric.id == "energy_score" }
            val included = when {
                day != null -> day in window.firstDate..window.lastDate
                item.end != null -> window.overlaps(item.start, item.end)
                else -> window.contains(item.start)
            }
            if (!included) return@mapNotNull null
            val origin = item.origin
            val mapping = when (device) {
                CollectorDevice.SAMSUNG -> {
                    if (origin.category != SourceCategory.SAMSUNG || origin.device != DeviceCategory.WATCH) null
                    else if (origin.watch8) "vendor_model_name"
                    else if (origin.model != null && origin.model.equals(acceptedSamsungModel, true)) "owner_confirmed_model"
                    else {
                        origin.model?.takeIf { it.matches(Regex("[A-Za-z0-9 -]{1,60}")) }?.let { candidates += "candidate:$it" }
                        null
                    }
                }
                CollectorDevice.FITBIT -> if (origin.category == SourceCategory.FITBIT &&
                    origin.device != DeviceCategory.PHONE && origin.model.equals("Fitbit Air", true)) "vendor_model_name" else null
                CollectorDevice.GARMIN -> null
            }
            val canonical = when (metric.id) {
                "sleep_oxygen" -> "oxygen_saturation"
                "sleep_skin_temperature" -> "skin_temperature"
                else -> metric.id
            }
            val record = obj("channel" to channel, "metric" to canonical, "vendorType" to metric.id,
                "unit" to metric.unit, "scope" to if (day == null) "measurement" else "vendor_daily",
                "vendorDate" to day, "startUtc" to item.start, "endUtc" to item.end,
                "startOffset" to item.startOffset, "endOffset" to item.endOffset,
                "recordId" to digest(item.id.toByteArray()), "version" to item.lastModified,
                "parentRecordId" to item.collectorParentKey, "deviceMapping" to mapping,
                "analysisClipStartUtc" to item.end?.let { maxOf(item.start, window.start) }.takeIf { day == null },
                "analysisClipEndUtc" to item.end?.let { minOf(it, window.end) }.takeIf { day == null },
                "source" to obj("package" to origin.localLabel, "deviceType" to origin.device.name,
                    "manufacturer" to origin.manufacturer, "model" to origin.model, "deviceIdHash" to origin.deviceKey,
                    "recordingMethodCode" to item.recordingMethod),
                "vendorFields" to item.collectorFields)
            if (mapping != null && item.collectorFields != null) {
                target += record
                candidates += mapping
            } else {
                excluded++
            }
            record
        }
        return CollectorPage(obj("representation" to "serialized_sdk_typed_records",
            "metric" to metric.id, "records" to JSONArray(records)), target, page.next, page.records.size,
            mappings = candidates, excludedByProvenance = excluded)
    }
}
