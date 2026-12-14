package io.github.chartedkey.arete.research.connectors.garmin

import io.github.chartedkey.arete.research.core.*
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import org.json.JSONArray
import org.json.JSONObject

internal enum class GarminMetric(
    val endpoint: GarminEndpoint, label: String, unit: String, kind: ValueKind = ValueKind.SCALAR,
) {
    SLEEP(GarminEndpoint.SLEEP, "Продолжительность сна", "s"),
    DEEP_SLEEP(GarminEndpoint.SLEEP, "Глубокий сон", "s"),
    LIGHT_SLEEP(GarminEndpoint.SLEEP, "Лёгкий сон", "s"),
    REM_SLEEP(GarminEndpoint.SLEEP, "REM-сон", "s"),
    AWAKE(GarminEndpoint.SLEEP, "Бодрствование в окне сна", "s"),
    NAPS(GarminEndpoint.SLEEP, "Дневной сон", "s"),
    SLEEP_RESPIRATION(GarminEndpoint.SLEEP, "Дыхание во сне", "breaths/min"),
    NIGHT_HRV(GarminEndpoint.HRV_SUMMARY, "Ночная ВСР Garmin", "ms"),
    BASELINE_LOW_UPPER(GarminEndpoint.HRV_SUMMARY, "Верхняя граница низкой ВСР", "ms"),
    BASELINE_LOW(GarminEndpoint.HRV_SUMMARY, "Нижняя граница диапазона ВСР", "ms"),
    BASELINE_HIGH(GarminEndpoint.HRV_SUMMARY, "Верхняя граница диапазона ВСР", "ms"),
    HRV_SERIES(GarminEndpoint.HRV_SERIES, "Ночной ряд ВСР Garmin", "ms", ValueKind.SERIES),
    RESTING_HR(GarminEndpoint.HEART, "Пульс покоя", "bpm"),
    HEART_RATE(GarminEndpoint.HEART, "Суточный ряд пульса", "bpm", ValueKind.SERIES),
    STRESS(GarminEndpoint.DAILY, "Средний стресс Garmin", "score"),
    REST_DURATION(GarminEndpoint.DAILY, "Продолжительность покоя", "s"),
    LOW_STRESS(GarminEndpoint.DAILY, "Продолжительность низкого стресса", "s"),
    MEDIUM_STRESS(GarminEndpoint.DAILY, "Продолжительность среднего стресса", "s"),
    HIGH_STRESS(GarminEndpoint.DAILY, "Продолжительность высокого стресса", "s"),
    RESPIRATION(GarminEndpoint.DAILY, "Средняя частота дыхания", "breaths/min"),
    STEPS(GarminEndpoint.DAILY, "Шаги", "count"),
    ACTIVE_CALORIES(GarminEndpoint.DAILY, "Активные калории", "kcal"),
    TOTAL_CALORIES(GarminEndpoint.DAILY, "Общие калории", "kcal"),
    BATTERY_MIN(GarminEndpoint.DAILY, "Минимум Body Battery", "score"),
    BATTERY_MAX(GarminEndpoint.DAILY, "Максимум Body Battery", "score"),
    BATTERY_LATEST(GarminEndpoint.DAILY, "Последний уровень Body Battery", "score"),
    BATTERY_SERIES(GarminEndpoint.BATTERY, "Ряд Body Battery", "score", ValueKind.SERIES),
    SPO2_AVERAGE(GarminEndpoint.OXYGEN, "Средняя SpO₂", "%"),
    SPO2_MIN(GarminEndpoint.OXYGEN, "Минимальная SpO₂", "%"),
    SPO2_SERIES(GarminEndpoint.OXYGEN, "Ряд SpO₂", "%", ValueKind.SERIES);

    val definition = MetricDefinition(MetricId("garmin.${name.lowercase(java.util.Locale.ROOT)}"), label, UnitCode(unit), kind)
}

private val scalarSleep = mapOf(
    GarminMetric.SLEEP to "sleepTimeSeconds", GarminMetric.DEEP_SLEEP to "deepSleepSeconds",
    GarminMetric.LIGHT_SLEEP to "lightSleepSeconds", GarminMetric.REM_SLEEP to "remSleepSeconds",
    GarminMetric.AWAKE to "awakeSleepSeconds", GarminMetric.NAPS to "napTimeSeconds",
)
private val stressDurations = mapOf(
    GarminMetric.REST_DURATION to "restDurationInMillis", GarminMetric.LOW_STRESS to "lowStressDurationInMillis",
    GarminMetric.MEDIUM_STRESS to "mediumStressDurationInMillis", GarminMetric.HIGH_STRESS to "highStressDurationInMillis",
)

const val GARMIN_CLEANED_MEDIA_TYPE = "application/vnd.arete.garmin.cleaned+json"
private const val NORMALIZER_VERSION = 2

internal fun normalizeGarmin(cursor: GarminCursor, response: Any?, sensitiveValues: List<String> = emptyList()): ResearchPage =
    normalizeGarminResponse(GarminRequest(cursor.endpoint, cursor.date, cursor.date), response, cursor.end,
        sensitiveValues, legacyPath = true).copy(nextCursor = cursor.next()?.encode())

internal fun normalizeGarminResponse(
    request: GarminRequest, response: Any?, asOf: LocalDate, sensitiveValues: List<String> = emptyList(),
    legacyPath: Boolean = false, httpStatus: Int = 200,
): ResearchPage {
    val body = cleanGarmin(response, sensitiveValues)
    val key = "${request.endpoint.name}/${request.first}/${request.last}"
    val units = JSONObject()
    GarminMetric.entries.filter { it.endpoint == request.endpoint }.forEach { units.put(it.definition.id.value, it.definition.canonicalUnit.value) }
    val raw = JSONObject().put("kind", "garmin.cleaned").put("normalizerVersion", NORMALIZER_VERSION)
        .put("provider", GARMIN_PROVIDER.value).put("endpoint", request.endpoint.name).put("httpStatus", httpStatus)
        .put("resource", if (legacyPath) request.endpoint.path(request.first) else request.path())
        .put("firstDate", request.first.toString()).put("lastDate", request.last.toString())
        .put("normalizedMetricUnits", units).put("response", body).toString().encodeToByteArray()
    return normalizeCleaned(request, body, asOf, Original(key, GARMIN_CLEANED_MEDIA_TYPE, raw), legacyPath)
}

/** Reapply normalization to the archived bytes without a network request or a coverage rewrite. */
fun replayGarminOriginal(original: Original): ResearchPage {
    require(original.bytes.size <= 2 * 1024 * 1024)
    val envelope = JSONObject(original.bytes.decodeToString(throwOnInvalidSequence = true))
    val legacy = original.mediaType == "application/json" && envelope.has("requestDate")
    require(legacy || (original.mediaType == GARMIN_CLEANED_MEDIA_TYPE &&
        envelope.getString("kind") == "garmin.cleaned" && envelope.getString("provider") == GARMIN_PROVIDER.value &&
        envelope.getInt("normalizerVersion") == NORMALIZER_VERSION))
    val endpoint = GarminEndpoint.valueOf(envelope.getString("endpoint"))
    val first = LocalDate.parse(envelope.getString(if (legacy) "requestDate" else "firstDate"))
    val last = if (legacy) first else LocalDate.parse(envelope.getString("lastDate"))
    val request = GarminRequest(endpoint, first, last)
    val directSleep = legacy || envelope.optString("resource").startsWith("/sleep-service/sleep/dailySleep?")
    val cleaned = cleanGarmin(envelope.opt("response"), emptyList())
    return normalizeCleaned(request, cleaned, last, original, directSleep).copy(availability = emptyMap(), dailyCoverage = emptyList())
}

private fun normalizeCleaned(
    request: GarminRequest, body: Any, asOf: LocalDate, original: Original, legacyPath: Boolean,
): ResearchPage {
    val points = mutableListOf<DailyCoverage>()
    val results = mutableListOf<Measurement>()
    val endpoint = request.endpoint
    val obj = body as? JSONObject
    val dateKeys = arrayOf("calendarDate", "date")
    val datedRows = when (endpoint) {
        GarminEndpoint.SLEEP -> body as? JSONArray
        GarminEndpoint.HRV_SUMMARY -> obj?.optJSONArray("hrvSummaries")
        GarminEndpoint.DAILY -> body as? JSONArray ?: obj?.optJSONArray("data") ?: obj?.optJSONArray("dailySummaries")
        GarminEndpoint.BATTERY -> body as? JSONArray
        else -> null
    }
    val indexed = datedRows.objects().groupBy { it.vendorDate(dateKeys) }
    val rangeShapeInvalid = endpoint.ranged && !legacyPath && datedRows == null &&
        body != JSONObject.NULL && (obj?.length() ?: 1) != 0
    val partialRange = datedRows != null && (datedRows.length() != indexed.values.sumOf { it.size } || null in indexed)
    for (date in request.dates()) {
        val matching = indexed[date.toString()].orEmpty()
        val dateBody = if (datedRows == null) obj else matching.singleOrNull()
        val measurements = if (rangeShapeInvalid || matching.size > 1) emptyList() else
            normalizeDay(endpoint, date, dateBody, original.key)
        val available = measurements.associateBy { it.metricId }
        for (metric in endpoint.metricIds) {
            val row = available[metric]
            val status = when {
                rangeShapeInvalid -> Availability.ERROR
                matching.size > 1 || (row == null && partialRange) -> Availability.PARTIAL
                row == null -> Availability.EMPTY
                row.samples.any { it.value == null } -> Availability.PARTIAL
                else -> Availability.AVAILABLE
            }
            points += DailyCoverage(date, metric, status, date >= asOf)
        }
        results += measurements
    }
    return ResearchPage(results, listOf(original), points.filter { it.date == request.last }.associate { it.metricId to it.status },
        null, retainOriginals = true, assignLocalRevisions = true, dailyCoverage = points)
}

private fun normalizeDay(endpoint: GarminEndpoint, date: LocalDate, obj: JSONObject?, key: String): List<Measurement> {
    val result = mutableListOf<Measurement>()
    // UTC midnight is a storage anchor for a calendar-only record, not a sensor timestamp.
    val calendar = ObservedInterval(date.atStartOfDay().toInstant(ZoneOffset.UTC), localDate = date)
    fun measurement(metric: GarminMetric, interval: ObservedInterval, method: String, value: Double?, samples: List<Sample>) =
        Measurement("${metric.definition.id.value}/$date", 1, metric.definition.id, metric.definition.canonicalUnit,
            interval, Provenance(null, "Garmin Connect Personal API", null, Method(method)), value, samples, key)
    fun scalar(metric: GarminMetric, value: Double?, interval: ObservedInterval = calendar, method: String = "garmin_daily_summary") {
        if (value != null) result += measurement(metric, interval, method, value, emptyList())
    }
    fun series(metric: GarminMetric, values: List<Sample>, interval: ObservedInterval?, method: String) {
        val samples = values.groupBy { it.time }.map { (time, sameTime) ->
            Sample(time, sameTime.mapNotNull { it.value }.distinct().singleOrNull())
        }.sortedBy { it.time }
        if (samples.none { it.value != null }) return
        val first = samples.first().time
        val end = interval?.endExclusive
        val span = interval?.takeIf { it.start <= first && (end == null || end > samples.last().time) }
            ?: ObservedInterval(first, localDate = date)
        result += measurement(metric, span, method, null, samples)
    }

    fun block(vararg keys: String): JSONObject? = obj?.takeIf { it.matchesDate(date, fallback = true, keys = keys) }

    when (endpoint) {
        GarminEndpoint.SLEEP -> {
            val sleep = (obj?.optJSONObject("dailySleepDTO") ?: obj)
                ?.takeIf { it.matchesDate(date, fallback = true, keys = arrayOf("calendarDate")) }
            if (sleep != null) {
                val window = sleep.interval("sleep", date) ?: calendar
                for ((metric, field) in scalarSleep) {
                    scalar(metric, sleep.number(field, 0.0..86400.0), if (metric == GarminMetric.NAPS) calendar else window,
                        "garmin_sleep_summary")
                }
                scalar(GarminMetric.SLEEP_RESPIRATION, sleep.number("averageRespirationValue", 0.1..120.0),
                    window, "garmin_sleep_respiration_average")
            }
        }
        GarminEndpoint.HRV_SUMMARY -> {
            val summary = block("calendarDate")
            scalar(GarminMetric.NIGHT_HRV, summary.number("lastNightAvg", 0.1..10000.0), method = "garmin_nightly_hrv")
            val baseline = summary?.optJSONObject("baseline")
            for ((metric, field) in mapOf(GarminMetric.BASELINE_LOW_UPPER to "lowUpper",
                GarminMetric.BASELINE_LOW to "balancedLow", GarminMetric.BASELINE_HIGH to "balancedUpper")) {
                scalar(metric, baseline.number(field, 0.1..10000.0), method = "garmin_hrv_baseline")
            }
        }
        GarminEndpoint.HRV_SERIES -> {
            if (obj?.optJSONObject("hrvSummary")?.matchesDate(date, fallback = true, keys = arrayOf("calendarDate")) != false) {
                val samples = obj?.optJSONArray("hrvReadings").objects().mapNotNull { reading ->
                    val time = garminTime(reading.opt("readingTimeGMT") ?: reading.opt("hrvReadingTimeGMT"))
                    time?.let { Sample(it, reading.number("hrvValue", 0.1..10000.0)) }
                }.toList()
                series(GarminMetric.HRV_SERIES, samples, obj?.interval("", date), "garmin_hrv_readings")
            }
        }
        GarminEndpoint.HEART -> {
            val heart = block("calendarDate")
            scalar(GarminMetric.RESTING_HR, heart.number("restingHeartRate", 1.0..300.0), method = "garmin_resting_heart_rate")
            val samples = heart?.columns("heartRateValues", "heartRateValueDescriptors", "index", "key", setOf("heartrate"),
                fallback = 0 to 1, range = 1.0..300.0).orEmpty()
            series(GarminMetric.HEART_RATE, samples, heart?.interval("", date), "garmin_daily_heart_rate_samples")
        }
        GarminEndpoint.DAILY -> {
            val row = block("calendarDate", "date")
            val window = row?.optJSONObject("wellnessChronology")?.interval("", date) ?: calendar
            val calories = row?.optJSONObject("calories")
            val stress = row?.optJSONObject("stress")
            val battery = row?.optJSONObject("bodyBattery")
            scalar(GarminMetric.STEPS, row?.optJSONObject("movement")?.optJSONObject("steps").number("value", 0.0..1e6), window)
            scalar(GarminMetric.ACTIVE_CALORIES, calories.number("burnedActive", 0.0..1e6), window)
            scalar(GarminMetric.TOTAL_CALORIES, calories.number("burnedTotal", 0.0..1e6), window)
            scalar(GarminMetric.STRESS, stress.number("avgLevel", 0.0..100.0), window, "garmin_stress_score")
            for ((metric, field) in stressDurations) {
                scalar(metric, stress.number(field, 0.0..172800000.0)?.div(1000), window, "garmin_stress_category_duration")
            }
            scalar(GarminMetric.RESPIRATION, row?.optJSONObject("respiration").number("avgValue", 0.1..120.0), window)
            scalar(GarminMetric.BATTERY_MIN, battery.number("minValue", 0.0..100.0), window, "garmin_body_battery")
            scalar(GarminMetric.BATTERY_MAX, battery.number("maxValue", 0.0..100.0), window, "garmin_body_battery")
            scalar(GarminMetric.BATTERY_LATEST, battery.number("latestValue", 0.0..100.0), window, "garmin_body_battery")
        }
        GarminEndpoint.BATTERY -> {
            val battery = block("date", "calendarDate")
            val samples = battery?.columns("bodyBatteryValuesArray", "bodyBatteryValueDescriptorDTOList",
                "bodyBatteryValueDescriptorIndex", "bodyBatteryValueDescriptorKey", setOf("bodybatterylevel"),
                fallback = 0 to 2, range = 0.0..100.0).orEmpty()
            series(GarminMetric.BATTERY_SERIES, samples, battery?.interval("", date), "garmin_body_battery_samples")
        }
        GarminEndpoint.OXYGEN -> {
            val oxygen = block("calendarDate")
            val window = oxygen?.interval("", date) ?: calendar
            scalar(GarminMetric.SPO2_AVERAGE, oxygen.number("averageSpO2", 1.0..100.0), window, "garmin_pulse_ox_summary")
            scalar(GarminMetric.SPO2_MIN, oxygen.number("lowestSpO2", 1.0..100.0), window, "garmin_pulse_ox_summary")
            val samples = oxygen?.columns("spO2SingleValues", "spO2SingleValuesDescriptorList",
                "spo2ValueDescriptorIndex", "spo2ValueDescriptorKey", setOf("spo2level", "spo2"), null, 1.0..100.0).orEmpty()
            series(GarminMetric.SPO2_SERIES, samples, oxygen?.interval("", date), "garmin_pulse_ox_samples")
        }
    }

    return result
}

private fun JSONArray?.objects(): Sequence<JSONObject> =
    if (this == null) emptySequence() else (0 until length()).asSequence().mapNotNull(::optJSONObject)

private fun JSONObject.matchesDate(date: LocalDate, fallback: Boolean, keys: Array<out String>): Boolean {
    return vendorDate(keys)?.let { it == date.toString() } ?: fallback
}

private fun JSONObject.vendorDate(keys: Array<out String>): String? {
    val value = keys.firstNotNullOfOrNull { key -> opt(key)?.takeUnless { it == JSONObject.NULL } }
    return if (value is JSONObject) value.opt("localDate") as? String else value as? String
}

private fun JSONObject?.number(key: String, range: ClosedFloatingPointRange<Double>): Double? =
    (this?.opt(key) as? Number)?.toDouble()?.takeIf { it.isFinite() && it in range }

private fun JSONObject.interval(prefix: String, date: LocalDate): ObservedInterval? {
    fun field(suffix: String) = if (prefix.isEmpty()) suffix.replaceFirstChar { it.lowercaseChar() } else prefix + suffix
    fun get(suffix: String): Any? = opt(field(suffix)) ?: opt(field(suffix.replace("GMT", "Gmt")))
    val start = garminTime(get("StartTimestampGMT")) ?: return null
    val end = garminTime(get("EndTimestampGMT"))?.takeIf { it > start }
    fun offset(local: Any?, utc: Instant): ZoneOffset? {
        if (local is String) {
            runCatching { OffsetDateTime.parse(local) }.getOrNull()?.let { zoned ->
                return zoned.offset.takeIf { zoned.toInstant() == utc }
            }
        }
        val wallTime = garminTime(local) ?: return null
        val seconds = Duration.between(utc, wallTime).seconds
        return seconds.takeIf { it in -64800..64800 && it % 60 == 0L }?.toInt()?.let(ZoneOffset::ofTotalSeconds)
    }
    return ObservedInterval(start, end, offset(get("StartTimestampLocal"), start),
        end?.let { offset(get("EndTimestampLocal"), it) }, localDate = date)
}

private fun garminTime(value: Any?): Instant? = when (value) {
    is Number -> value.toLong().takeIf { it in 631_152_000_000L..4_102_444_800_000L }?.let(Instant::ofEpochMilli)
    is JSONObject -> garminTime(value.opt("date"))
    is String -> value.toLongOrNull()?.let(::garminTime) ?: runCatching { OffsetDateTime.parse(value).toInstant() }.getOrNull()
        ?: runCatching { LocalDateTime.parse(value.replace(' ', 'T')).toInstant(ZoneOffset.UTC) }.getOrNull()
    else -> null
}

private fun JSONObject.columns(
    rowsKey: String, descriptorsKey: String, indexKey: String, keyName: String, values: Set<String>,
    fallback: Pair<Int, Int>?, range: ClosedFloatingPointRange<Double>,
): List<Sample> {
    val descriptors = optJSONArray(descriptorsKey)
    val (timeIndex, valueIndex) = if (descriptors != null && descriptors.length() > 0) {
        fun index(names: Set<String>): Int? = descriptors.objects().filter { it.optString(keyName).lowercase(java.util.Locale.ROOT) in names }
            .mapNotNull { (it.opt(indexKey) as? Number)?.toInt()?.takeIf { n -> n in 0..31 } }.singleOrNull()
        val timestamp = index(setOf("timestamp")) ?: return emptyList()
        val value = index(values) ?: return emptyList()
        timestamp to value
    } else fallback ?: return emptyList()
    if (timeIndex == valueIndex) return emptyList()
    val rows = optJSONArray(rowsKey) ?: return emptyList()
    return (0 until rows.length()).mapNotNull { i ->
        val row = rows.optJSONArray(i) ?: return@mapNotNull null
        val time = garminTime(row.opt(timeIndex)) ?: return@mapNotNull null
        Sample(time, (row.opt(valueIndex) as? Number)?.toDouble()?.takeIf { it.isFinite() && it in range })
    }
}

// Allowlist physiological fields and timestamp/descriptor strings from the audited public schemas.
// Account IDs, arbitrary text, headers and unknown fields are excluded even when nested.
private val physiologyFields = ("""
    dailySleepDTO calendarDate date localDate sleepTimeSeconds napTimeSeconds deepSleepSeconds lightSleepSeconds remSleepSeconds
    awakeSleepSeconds unmeasurableSleepSeconds awakeCount sleepWindowConfirmed averageRespirationValue lowestRespirationValue
    highestRespirationValue avgHeartRate avgSleepStress averageSpO2Value lowestSpO2Value highestSpO2Value
    hrvSummaries hrvSummary hrvReadings hrvValue readingTimeGMT readingTimeLocal hrvReadingTimeGMT weeklyAvg lastNightAvg
    lastNight5MinHigh baseline lowUpper balancedLow balancedUpper markerValue createTimeStamp
    data dailySummaries includesWellnessData includesActivityData wellnessChronology totalDurationInMillis
    movement steps value goal distanceInMeters calories burnedActive burnedTotal burnedResting heartRate restingValue
    restingHeartRate maxHeartRate minHeartRate lastSevenDaysAvgRestingHeartRate heartRateValues heartRateValueDescriptors index key
    stress avgLevel maxLevel restProportion activityProportion lowStressProportion mediumStressProportion highStressProportion
    uncategorizedProportion restDurationInMillis activityDurationInMillis lowStressDurationInMillis mediumStressDurationInMillis
    highStressDurationInMillis uncategorizedDurationInMillis bodyBattery minValue maxValue latestValue chargedValue
    drainedValue endOfDayValue respiration avgValue pulseOx latestTimestampGmt latestTimestampLocal
    bodyBatteryValuesArray bodyBatteryValueDescriptorDTOList bodyBatteryValueDescriptorIndex bodyBatteryValueDescriptorKey charged drained
    averageSpO2 lowestSpO2 latestSpO2 avgSleepSpO2 latestSpO2TimestampGMT latestSpO2TimestampLocal
    spO2SingleValuesDescriptorList spO2SingleValues spo2ValueDescriptorIndex spo2ValueDescriptorKey
    startTimestampGMT endTimestampGMT startTimestampGmt endTimestampGmt startTimestampLocal endTimestampLocal
    sleepStartTimestampGMT sleepEndTimestampGMT sleepStartTimestampLocal sleepEndTimestampLocal
    autoSleepStartTimestampGMT autoSleepEndTimestampGMT sleepFromDevice deviceRemCapable sleepVersion
    sleepWindowConfirmationType sleepScores overall totalDuration stress awake awakeTime interruptions restlessness
    remPercentage lightPercentage deepPercentage qualifierKey optimalStart optimalEnd idealStartInSeconds idealEndInSeconds
    sleepNeed nextSleepNeed sleepAlignment dailyNapDTOS napTimeSec napStartTimestampGMT napEndTimestampGMT napSource
    napStartTimeOffset napEndTimeOffset createTimestampGMT updateTimestampGMT timestampGmt actual trainingFeedback
    sleepHistoryAdjustment hrvAdjustment napAdjustment displayedForTheDay preferredActivityTracker isPreferredActivityTracker
    recommendedBedtimeStartMins recommendedBedtimeEndMins sleepNeedBaselineMins optimalSleepWindowStartMins
    optimalSleepWindowEndMins optimalSleepWindowMidpointMins lastSleepMidpointMins sleepScoreFeedback sleepScoreInsight
    sleepScorePersonalizedInsight numberOfEventsBelowThreshold averageSpO2HRSleep spo2Threshold breathingDisruptionSeverity
    startTimestampGMT endTimestampGMT startTimestampLocal endTimestampLocal status feedbackPhrase
    minValue maxValue latestValue alertCount intensityMinutes moderate vigorous pushes floorsAscended floorsDescended
    distanceInMeters consumedGoal consumedValue consumedRemaining qualifier hydration goalInMl goalInFractionalMl consumedInFractionalMl
    pulseOx avgAltitudeInMeters featureVersion algorithmVersion bodyBatteryLevel
    dynamicFeedbackEvent endOfDayDynamicFeedbackEvent activityEvents bodyBatteryDynamicFeedbackEvent
    endOfDayBodyBatteryDynamicFeedbackEvent bodyBatteryActivityEvent eventType eventTimestampGmt eventStartTimeGmt
    eventStartTimeLocal bodyBatteryImpact feedbackType shortFeedback feedbackShortType feedbackLongType timezoneOffset
    durationInMillis durationInMilliseconds source endOfDayValue unit unitKey
    abnormalHrThresholdValue lowAbnormalHrThresholdValue abnormalHRValuesArray
    lastSevenDaysAvgSpO2 avgTomorrowSleepSpO2 tomorrowSleepStartTimestampGMT tomorrowSleepEndTimestampGMT
    tomorrowSleepStartTimestampLocal tomorrowSleepEndTimestampLocal spO2HourlyAveragesDescriptorList spO2HourlyAverages
    spo2ValueDescIndex spo2ValueDescKey monitoringEnvironmentValuesDescriptorList monitoringEnvironmentValues
    monEnvValueDescIndex monEnvValueDescKey
""").trim().split(Regex("\\s+")).toSet()
private val descriptorStrings = setOf("timestamp", "heartrate", "bodybatterylevel", "bodybatterystatus", "bodybatteryversion", "spo2", "spo2level", "monitoringenvironmentlevel")
private val dateText = Regex("\\d{4}-\\d{2}-\\d{2}(?:[T ]\\d{2}:\\d{2}:\\d{2}(?:\\.\\d{1,9})?(?:Z|[+-]\\d{2}:\\d{2})?)?")
private val millisText = Regex("\\d{12,13}")

private fun cleanGarmin(value: Any?, sensitiveValues: List<String>, depth: Int = 0, field: String? = null): Any {
    if (depth > 20) return JSONObject.NULL
    return when (value) {
        is JSONObject -> JSONObject().apply {
            for (key in value.keys().asSequence().filter { it in physiologyFields }.sorted()) {
                put(key, cleanGarmin(value.opt(key), sensitiveValues, depth + 1, key))
            }
        }
        is JSONArray -> JSONArray().apply {
            for (index in 0 until value.length()) put(cleanGarmin(value.opt(index), sensitiveValues, depth + 1, field))
        }
        is Number -> value.takeIf { it.toDouble().isFinite() && sensitiveValues.none(it.toString()::contains) } ?: JSONObject.NULL
        is Boolean -> value
        is String -> value.takeIf {
            val code = it.lowercase(java.util.Locale.ROOT)
            (code in descriptorStrings || garminDocumentedCodes[field]?.contains(code) == true ||
                dateText.matches(it) || millisText.matches(it)) && sensitiveValues.none(it::contains)
        } ?: JSONObject.NULL
        else -> JSONObject.NULL
    }
}
