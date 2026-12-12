package io.github.chartedkey.arete.datalab

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset

internal val garminCollectorMetrics = listOf(
    CollectorMetric("hrv_daily", "ВСР · дневная сводка", "ms"),
    CollectorMetric("hrv_readings", "ВСР · точки Garmin", "ms"),
    CollectorMetric("sleep", "Сон · сводка", "vendor fields"),
    CollectorMetric("heart_rate", "ЧСС", "bpm"),
    CollectorMetric("daily_summaries", "Дневные сводки · ЧСС в покое и др.", "vendor fields"),
    CollectorMetric("body_battery", "Body Battery", "Garmin score"),
    CollectorMetric("spo2", "SpO₂", "%")
)

internal class GarminCollector(private val get: CollectorGet?, private val ownerConfirmed: Boolean) : CollectorSource {
    override val channel = "garmin_personal_api"
    override val device = CollectorDevice.GARMIN
    override val metrics = garminCollectorMetrics

    override suspend fun page(metric: CollectorMetric, window: NightWindow, cursor: String?): CollectorPage {
        val client = get ?: throw CollectorFailure(Availability.NOT_ATTEMPTED, "bearer_required")
        val dates = window.days
        val index = cursor?.toIntOrNull() ?: 0
        val day = dates[index].toString()
        val first = dates.first().toString()
        val last = dates.last().toString()
        val range = mapOf("startDate" to first, "endDate" to last)
        val byDate = mapOf("date" to day)
        val (path, query) = when (metric.id) {
            "hrv_daily" -> "/hrv-service/hrv/daily/$first/$last" to emptyMap()
            "hrv_readings" -> "/hrv-service/hrv/$day" to emptyMap()
            "sleep" -> "/sleep-service/sleep/dailySleep" to byDate
            "heart_rate" -> "/wellness-service/wellness/dailyHeartRate" to byDate
            "daily_summaries" -> "/usersummary-service/v2/dailysummaries" to range
            "body_battery" -> "/wellness-service/wellness/bodyBattery/reports/daily" to range
            "spo2" -> "/wellness-service/wellness/daily/spo2acclimation/$day" to emptyMap()
            else -> error("Unknown Garmin metric")
        }
        val singleDay = metric.id in setOf("hrv_readings", "sleep", "heart_rate", "spo2")
        val next = (index + 1).takeIf { singleDay && it < dates.size }?.toString()
        val body = try {
            readRemote(client, path, query)
        } catch (failure: CollectorFailure) {
            if (!singleDay || failure.status in setOf(Availability.EXPIRED, Availability.DENIED) ||
                failure.reason == "http_429") throw failure
            return CollectorPage(obj("requestVendorDate" to day, "status" to failure.reason),
                emptyList(), next, failure = failure)
        }
        val original = body as? JSONObject ?: JSONObject()
        val rows = mutableListOf<JSONObject>()

        fun row(scope: String, date: LocalDate?, fields: Any?, start: Instant? = null,
                end: Instant? = null, value: Any? = null, method: String? = null) {
            rows += obj("metric" to metric.id, "channel" to channel, "unit" to metric.unit,
                "scope" to scope, "vendorDate" to date, "startUtc" to start, "endUtc" to end, "value" to value,
                "method" to method, "targetDeviceConfirmed" to false,
                "deviceMapping" to if (ownerConfirmed) "owner_confirmed_account_context" else "unconfirmed_account_context",
                "vendorFields" to cleanResponse(fields))
        }

        fun separateDaily(block: JSONObject, fallback: String? = null) {
            val date = (block.string("calendarDate") ?: block.string("date") ?: fallback).date()
            if (date != null && date in window.firstDate..window.lastDate && block.length() > 0) {
                row("vendor_daily", date, block)
            }
        }

        when (metric.id) {
            "hrv_daily" -> original.optJSONArray("hrvSummaries")?.objects()?.forEach { separateDaily(it) }
            "hrv_readings" -> {
                original.optJSONObject("hrvSummary")?.let { separateDaily(it, day) }
                original.optJSONArray("hrvReadings")?.objects()?.forEach {
                    val time = garminTime(it.opt("readingTimeGMT") ?: it.opt("hrvReadingTimeGMT"))
                    if (time != null && window.contains(time)) row("sample", null, it, time,
                        value = it.opt("hrvValue"), method = "vendor_unknown")
                }
            }
            "sleep" -> {
                val sleep = original.optJSONObject("dailySleepDTO") ?: original
                val start = garminTime(sleep.opt("sleepStartTimestampGMT"))
                val end = garminTime(sleep.opt("sleepEndTimestampGMT"))
                if (start != null && end != null && window.overlaps(start, end)) {
                    row("session", (sleep.string("calendarDate") ?: day).date(), sleep, start, end)
                }
            }
            "heart_rate" -> {
                val summary = obj("restingHeartRate" to original.opt("restingHeartRate"),
                    "lastSevenDaysAvgRestingHeartRate" to original.opt("lastSevenDaysAvgRestingHeartRate"))
                if (!summary.isNull("restingHeartRate") || !summary.isNull("lastSevenDaysAvgRestingHeartRate")) separateDaily(summary, day)
                original.optJSONArray("heartRateValues")?.let { values ->
                    for (i in 0 until values.length()) {
                        val sample = values.optJSONArray(i) ?: continue
                        val time = garminTime(sample.opt(0)) ?: continue
                        if (window.contains(time)) row("sample", null, sample, time, value = sample.opt(1))
                    }
                }
            }
            "daily_summaries" -> {
                val values = body as? JSONArray ?: original.optJSONArray("dailySummaries")
                values?.objects()?.forEach { separateDaily(it) }
                if (values == null) separateDaily(original)
            }
            "body_battery" -> {
                val days = (body as? JSONArray)?.objects() ?: sequenceOf(original)
                days.forEach { block ->
                    val date = block.string("calendarDate").date()
                    val values = block.optJSONArray("bodyBatteryValuesArray")
                    if (values != null) {
                        for (i in 0 until values.length()) {
                            val sample = values.optJSONArray(i) ?: continue
                            val time = garminTime(sample.opt(0)) ?: continue
                            if (window.contains(time)) row("sample", date, sample, time, value = sample.opt(2))
                        }
                    }
                    val summary = JSONObject(block.toString()).apply { remove("bodyBatteryValuesArray") }
                    if (summary.keys().asSequence().any { it.contains("charged", true) || it.contains("drained", true) }) {
                        separateDaily(summary)
                    }
                }
            }
            "spo2" -> {
                val summary = listOf("averageSpO2", "minSpO2", "latestSpO2", "avgSpo2", "lowestSpo2")
                if (summary.any { original.opt(it) is Number }) separateDaily(original, day)
            }
        }
        return CollectorPage(obj("requestVendorDate" to day.takeIf { singleDay },
            "requestVendorDates" to JSONArray(listOf(first, last)).takeUnless { singleDay },
            "response" to cleanResponse(body)), rows, next,
            mappings = if (ownerConfirmed) setOf("owner_confirmed_account_context") else emptySet())
    }
}

private fun garminTime(value: Any?): Instant? = when (value) {
    is Number -> value.toLong().takeIf { it > 0 }?.let(Instant::ofEpochMilli)
    is String -> value.toLongOrNull()?.let { garminTime(it) } ?: value.instant() ?: runCatching { LocalDateTime.parse(value.replace(' ', 'T')).toInstant(ZoneOffset.UTC) }.getOrNull()
    else -> null
}
