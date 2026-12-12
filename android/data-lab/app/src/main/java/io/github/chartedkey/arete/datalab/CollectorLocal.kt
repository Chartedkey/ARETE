package io.github.chartedkey.arete.datalab

import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration

internal const val SAMSUNG_COLLECTOR = "samsung_health_data_sdk_1_1_0"

private val samsungPackages = setOf("com.sec.android.app.shealth", "com.samsung.android.wear.shealth")
private val watchNames = setOf("Galaxy Watch8", "Galaxy Watch8 Classic")
private val samsungMetricsForNight = listOf(
    CollectorMetric("sleep", "Сон и стадии", "ISO duration, vendor stages, Samsung score"),
    CollectorMetric("heart_rate", "ЧСС", "bpm"),
    CollectorMetric("oxygen_saturation", "SpO₂", "%"),
    CollectorMetric("sleep_oxygen", "SpO₂ во сне", "%"),
    CollectorMetric("skin_temperature", "Температура кожи", "°C"),
    CollectorMetric("sleep_skin_temperature", "Температура кожи во сне", "°C"),
    CollectorMetric("energy_score", "Energy Score", "Samsung score"),
    CollectorMetric("hrv", "ВСР", "ms"),
    CollectorMetric("stress", "Стресс", "vendor score"),
    CollectorMetric("resting_heart_rate", "ЧСС в покое", "bpm"),
    CollectorMetric("respiratory_rate", "Дыхание", "breaths/min")
)

internal class SamsungCollector(
    private val reader: SamsungChannel,
    private val acceptedSamsungModel: String? = null,
    private val ownerUsedWatch: Boolean = false
) : CollectorSource {
    override val device = CollectorDevice.SAMSUNG
    override val channel = SAMSUNG_COLLECTOR
    override val metrics = samsungMetricsForNight
    private var access: Access? = null

    override suspend fun page(metric: CollectorMetric, window: NightWindow, cursor: String?): CollectorPage {
        val type = reader.metrics.find { it.key == metric.id && it.key !in setOf("hrv", "stress") }
            ?: throw CollectorFailure(Availability.UNSUPPORTED, "sdk_type_unavailable")
        val grants = access ?: reader.access().also { access = it }
        when (grants.metrics[type.key]) {
            Coverage.DENIED -> throw CollectorFailure(Availability.DENIED, "permission")
            Coverage.UNAVAILABLE -> throw CollectorFailure(Availability.UNSUPPORTED, "provider_unavailable")
            else -> Unit
        }
        val range = if (metric.id == "sleep" || metric.id.startsWith("sleep_"))
            ClosedOpenRange(window.start.minus(Duration.ofHours(36)), window.end.plus(Duration.ofHours(36)), window.zone)
        else ClosedOpenRange(window.start, window.end, window.zone)
        val data = reader.collectorRead(type, range, cursor)
        val records = data.records.mapNotNull { item ->
            val day = item.collectorFields?.string("vendorLocalDate").date().takeIf { metric.id == "energy_score" }
            val included = when {
                day != null -> day in window.firstDate..window.lastDate
                item.end != null -> window.overlaps(item.start, item.end)
                else -> window.contains(item.start)
            }
            if (!included) return@mapNotNull null
            val origin = item.origin
            obj("channel" to channel, "metric" to canonicalSamsungMetric(metric.id), "vendorType" to metric.id,
                "unit" to metric.unit, "scope" to if (day == null) "measurement" else "vendor_daily",
                "vendorDate" to day, "startUtc" to item.start, "endUtc" to item.end,
                "startOffset" to item.startOffset, "endOffset" to item.endOffset,
                "recordId" to digest(item.id.toByteArray()), "version" to item.lastModified,
                "parentRecordId" to item.collectorParentKey,
                "analysisClipStartUtc" to item.end?.let { maxOf(item.start, window.start) }.takeIf { day == null },
                "analysisClipEndUtc" to item.end?.let { minOf(it, window.end) }.takeIf { day == null },
                "source" to obj("package" to origin.localLabel, "deviceType" to origin.device.name,
                    "manufacturer" to origin.manufacturer, "model" to origin.model, "deviceIdHash" to origin.deviceKey,
                    "recordingMethodCode" to item.recordingMethod),
                "vendorFields" to item.collectorFields)
        }
        return normalizeSamsungPage(obj("representation" to "serialized_sdk_typed_records",
            "metric" to metric.id, "records" to JSONArray(records)), data.next, acceptedSamsungModel, ownerUsedWatch,
            data.records.size)
    }
}

internal fun canonicalSamsungMetric(metric: String) = when (metric) {
    "sleep_oxygen" -> "oxygen_saturation"
    "sleep_skin_temperature" -> "skin_temperature"
    else -> metric
}

internal fun normalizeSamsungPage(raw: JSONObject, next: String?, acceptedModel: String?, ownerUsedWatch: Boolean,
                                  observed: Int? = null): CollectorPage {
    val records = raw.getJSONArray("records")
    val rows = mutableListOf<JSONObject>()
    val mappings = sortedSetOf<String>()
    var confirmed = 0
    var summaries = 0
    var other = 0
    for (record in records.objects()) {
        val source = record.optJSONObject("source")
        val pkg = source?.string("package")
        val type = source?.string("deviceType")
        val model = source?.string("model")
        val metric = record.string("vendorType") ?: raw.string("metric")
        val firstParty = pkg in samsungPackages
        val watch = firstParty && type == "WATCH"
        val matched = when {
            watch && watchNames.any { it.equals(model, true) } -> "vendor_model_name"
            watch && model != null && model.equals(acceptedModel, true) -> "owner_confirmed_model"
            else -> null
        }
        if (watch && matched == null && model?.matches(Regex("[A-Za-z0-9 -]{1,60}")) == true) {
            mappings += "candidate:$model"
        }
        val summary = firstParty && (metric == "energy_score" || (metric == "sleep" && matched == null))
        val isConfirmed = matched != null && metric != "energy_score"
        if ((!isConfirmed && !summary) || record.optJSONObject("vendorFields") == null) {
            other++
            continue
        }
        if (isConfirmed) {
            confirmed++
            mappings += checkNotNull(matched)
        } else {
            summaries++
            mappings += "vendor_app_summary"
        }
        val normalized = JSONObject(record.toString()).apply {
            put("deviceMapping", if (isConfirmed) matched else "vendor_app_summary")
            put("provenance", obj("originApp" to pkg, "recordingOrProcessingDevice" to source,
                "measuredDevice" to source.takeIf { isConfirmed }, "modelEvidence" to matched.takeIf { isConfirmed },
                "measuredDeviceStatus" to if (isConfirmed) "watch8_source_metadata" else "unknown_or_mixed",
                "ownerPeriodAttribution" to if (ownerUsedWatch && !isConfirmed) "owner_reports_watch8_for_selected_period" else null,
                "linkedSleepRecordId" to record.string("parentRecordId")))
            if (summary) put("scope", if (metric == "energy_score") "vendor_daily" else "vendor_sleep_summary")
        }
        rows += normalized
    }
    return CollectorPage(raw, rows, next, observed ?: records.length(), mappings = mappings,
        excludedByProvenance = other, provenanceCounts = mapOf("confirmedWatch8" to confirmed,
            "vendorSummaries" to summaries, "unknownOrOther" to other))
}
