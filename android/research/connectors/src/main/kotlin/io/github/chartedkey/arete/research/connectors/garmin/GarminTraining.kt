package io.github.chartedkey.arete.research.connectors.garmin

import io.github.chartedkey.arete.research.core.*
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.Duration

const val GARMIN_ACTIVITY_PAGE_SIZE = 100

sealed interface GarminTrainingResult<out T> {
    data class Data<T>(val value: T) : GarminTrainingResult<T>
    data class Unavailable(val status: TrainingStatus) : GarminTrainingResult<Nothing>
    data class Interrupted(val failure: SourceFailure) : GarminTrainingResult<Nothing>
    data object NotModified : GarminTrainingResult<Nothing>
}

data class GarminDownloaded(val etag: String?)

internal fun <T> GarminResponse.trainingResult(decode: (GarminResponse) -> T): GarminTrainingResult<T> = when (status) {
    200 -> try { GarminTrainingResult.Data(decode(this)) }
        catch (_: JSONException) { GarminTrainingResult.Unavailable(TrainingStatus.INVALID) }
        catch (_: IllegalArgumentException) { GarminTrainingResult.Unavailable(TrainingStatus.INVALID) }
    204, 404, 410 -> GarminTrainingResult.Unavailable(TrainingStatus.MISSING)
    304 -> GarminTrainingResult.NotModified
    403 -> GarminTrainingResult.Unavailable(TrainingStatus.DENIED)
    413 -> GarminTrainingResult.Unavailable(TrainingStatus.INVALID)
    429 -> GarminTrainingResult.Interrupted(SourceFailure.RateLimited(retryAt?.epochSecond))
    else -> GarminTrainingResult.Unavailable(TrainingStatus.ERROR)
}

const val GARMIN_TRAINING_JSON_MEDIA_TYPE = "application/vnd.arete.garmin.training+json"
private const val TRAINING_JSON_FORMAT = 1
private const val TRAINING_NORMALIZER = 1

internal fun GarminResponse.parseActivityPage(): List<TrainingSummary> {
    val items = JSONArray(requireNotNull(body))
    require(items.length() <= GARMIN_ACTIVITY_PAGE_SIZE)
    return (0 until items.length()).map { position ->
        val item = items.getJSONObject(position)
        val id = item.activityId()
        require(sensitiveValues.none(id::contains))
        val record = archiveActivity(item, TrainingOrigin.PROVIDER_SUMMARY, sensitiveValues)
        TrainingSummary(id, record.data, record)
    }
}

internal fun GarminResponse.parseActivityDetail(id: String): TrainingProviderRecord {
    val item = JSONObject(requireNotNull(body))
    if (item.has("activityId")) require(item.activityId() == id)
    return archiveActivity(item, TrainingOrigin.PROVIDER_DETAIL, sensitiveValues)
}

fun replayGarminTrainingOriginal(original: Original, origin: TrainingOrigin): TrainingProviderRecord {
    require(original.mediaType == GARMIN_TRAINING_JSON_MEDIA_TYPE)
    val envelope = JSONObject(original.bytes.decodeToString(throwOnInvalidSequence = true))
    require(envelope.getInt("formatVersion") == TRAINING_JSON_FORMAT &&
        envelope.getInt("normalizerVersion") in 1..TRAINING_NORMALIZER &&
        envelope.getString("provider") == GARMIN_PROVIDER.value &&
        envelope.getString("origin") == origin.name)
    val cleaned = cleanActivity(envelope.getJSONObject("response"), origin, emptyList())
    return TrainingProviderRecord(normalizeActivity(cleaned, origin), original, "garmin-activity/$TRAINING_NORMALIZER")
}

private fun archiveActivity(root: JSONObject, origin: TrainingOrigin, sensitive: List<String>): TrainingProviderRecord {
    val cleaned = cleanActivity(root, origin, sensitive)
    val envelope = JSONObject().put("formatVersion", TRAINING_JSON_FORMAT).put("normalizerVersion", TRAINING_NORMALIZER)
        .put("provider", GARMIN_PROVIDER.value).put("origin", origin.name).put("response", cleaned)
    val original = Original(origin.name, GARMIN_TRAINING_JSON_MEDIA_TYPE, envelope.toString().encodeToByteArray())
    return TrainingProviderRecord(normalizeActivity(cleaned, origin), original, "garmin-activity/$TRAINING_NORMALIZER")
}

private fun normalizeActivity(cleaned: JSONObject, origin: TrainingOrigin): TrainingDocument {
    val summary = if (origin == TrainingOrigin.PROVIDER_DETAIL) cleaned.getJSONObject("summaryDTO") else cleaned
    return summary.trainingDocument(cleaned, emptyList())
}

// Field names are from Garmin Personal API SummarizedActivityDTO, SummaryDTO, and SplitSummaryDTO.
// Preserve validated source values even when there is no normalized unit or display mapping yet.
private val sportFields by lazy {
    val additional = """
    avgPower trainingEffect minHR bmrCalories averageMovingSpeed averageTemperature minTemperature maxTemperature
    minElevation maxElevation avgElevation averageRunCadence maxRunCadence maxLapAvgRunCadence
    averageRunningCadenceInStepsPerMinute maxRunningCadenceInStepsPerMinute averageBikeCadence maxBikeCadence
    averageBikingCadenceInRevPerMinute maxBikingCadenceInRevPerMinute
    averageSwimCadence maxSwimCadence averageSwimCadenceInStrokesPerMinute maxSwimCadenceInStrokesPerMinute
    averageSWOLF averageSwolf minSWOLF totalNumberOfStrokes strokes numberOfActiveLengths activeLengths poolLength
    averageStrokes avgStrokes minimumStrokes minStrokes strokeDistance avgStrokeDistance avgStrokeCadence
    maxStrokeCadence strokeCadence distancePerStroke steps lapCount minActivityLapDuration
    groundContactTime groundContactBalanceLeft strideLength verticalOscillation verticalRatio
    avgGroundContactTime avgGroundContactBalance avgStrideLength avgVerticalOscillation avgVerticalRatio
    avgFractionalCadence maxFractionalCadence avgDoubleCadence maxDoubleCadence avgStepFrequency maxStepFrequency
    avgStepLength maxStepLength avgStanceTime avgStanceTimePercent
    normalizedPower normPower maxPowerTwentyMinutes max20MinPower functionalThresholdPower totalWork
    minPower leftBalance rightBalance avgLeftBalance leftTorqueEffectiveness rightTorqueEffectiveness
    leftPedalSmoothness rightPedalSmoothness trainingStressScore intensityFactor vO2MaxValue
    lactateThresholdHeartRate lactateThresholdBpm lactateThresholdSpeed getlactateThresholdSpeed
    totalExerciseReps maxLapRepCount perceivedWorkoutEffort directWorkoutComplianceScore
    targetDuration targetDistance targetAverageSpeed noOfSplits
    caloriesConsumed caloriesEstimated waterConsumed minRespirationRate maxRespirationRate avgRespirationRate
    moderateIntensityMinutes vigorousIntensityMinutes avgStress startStress endStress differenceStress maxStress
    recoveryHeartRate beginPotentialStamina endPotentialStamina minAvailableStamina
    surfaceTypeUnpavedPercentage avgGradeAdjustedSpeed avgFlow avgGrit flow grit jumpCount
    hrTimeInZone_1 hrTimeInZone_2 hrTimeInZone_3 hrTimeInZone_4 hrTimeInZone_5
    powerTimeInZone_1 powerTimeInZone_2 powerTimeInZone_3 powerTimeInZone_4 powerTimeInZone_5
    powerTimeInZone_6 powerTimeInZone_7
""".trimIndent().split(Regex("""\s+"""))
    (fields.flatMap { listOfNotNull(it.wire, it.alias) } + additional).toSortedSet()
}

private val activityTimes = listOf("startTimeGMT", "startTimeLocal", "endTimeGMT", "endTimeLocal")
private val activityTypeCode = Regex("[a-z][a-z0-9_]{0,49}")
private val splitTypeCode = Regex("[A-Z][A-Z_0-9]{0,49}")

private fun cleanActivity(root: JSONObject, origin: TrainingOrigin, sensitive: List<String>): JSONObject {
    require(origin != TrainingOrigin.ORIGINAL)
    val result = cleanedMetrics(root, sportFields, sensitive)
    val type = (root.optJSONObject("activityTypeDTO") ?: root.optJSONObject("activityType"))?.opt("typeKey")
    if (type is String && activityTypeCode.matches(type) && sensitive.none(type::contains)) {
        result.put("activityType", JSONObject().put("typeKey", type))
    }
    if (origin == TrainingOrigin.PROVIDER_DETAIL) {
        val summary = requireNotNull(root.optJSONObject("summaryDTO")) { "Missing Garmin activity summary" }
        result.put("summaryDTO", cleanedMetrics(summary, sportFields, sensitive))
    }
    fun entries(key: String, clean: (JSONObject) -> JSONObject) {
        val array = root.optJSONArray(key) ?: return
        val filtered = (0 until array.length()).mapNotNull { array.optJSONObject(it)?.let(clean) }
            .filter { it.length() != 0 }
        if (filtered.isNotEmpty()) result.put(key, JSONArray(filtered))
    }
    entries("splitSummaries") { split ->
        cleanedMetrics(split, sportFields, sensitive).apply {
            val code = split.opt("splitType")
            if (code is String && splitTypeCode.matches(code) && sensitive.none(code::contains)) put("splitType", code)
        }
    }
    entries("summarizedExerciseSets") { cleanedMetrics(it, setOf("reps", "sets", "volume"), sensitive) }
    return result
}

private fun cleanedMetrics(item: JSONObject, allowed: Set<String>, sensitive: List<String>) = JSONObject().apply {
    for (field in allowed) {
        val value = item.opt(field) as? Number ?: continue
        if (value.toDouble().isFinite() && sensitive.none(value.toString()::contains)) put(field, value)
    }
    for (field in activityTimes) {
        val value = item.opt(field) as? String ?: continue
        if (value.length <= 40 && sensitive.none(value::contains) &&
            parseActivityTime(value, field.endsWith("GMT"))) put(field, value)
    }
}

private fun parseActivityTime(text: String, utc: Boolean): Boolean {
    val iso = text.trim().replace(' ', 'T')
    return runCatching { LocalDateTime.parse(iso) }.isSuccess || utc && runCatching { Instant.parse(iso) }.isSuccess
}

private fun JSONObject.activityId(): String = opt("activityId").toString().also(::requireActivityId)

internal fun requireActivityId(id: String) { require(id.matches(Regex("[1-9][0-9]{0,18}")) && id.toLongOrNull() != null) }

private data class GarminValue(val wire: String, val metric: String, val unit: String,
                               val method: TrainingMethod = TrainingMethod.RECORDED, val alias: String? = null)
private val fields = listOf(
    GarminValue("duration", "duration", "s"),
    GarminValue("movingDuration", "moving_time", "s"),
    GarminValue("elapsedDuration", "elapsed_time", "s"),
    GarminValue("distance", "distance", "m"),
    GarminValue("averageHR", "heart_rate_avg", "bpm"),
    GarminValue("maxHR", "heart_rate_max", "bpm"),
    GarminValue("averageSpeed", "speed_avg", "m/s"),
    GarminValue("maxSpeed", "speed_max", "m/s"),
    GarminValue("calories", "energy", "kcal", TrainingMethod.DEVICE_ESTIMATE),
    GarminValue("aerobicTrainingEffect", "training_effect_aerobic", "score", TrainingMethod.DEVICE_ESTIMATE, "trainingEffect"),
    GarminValue("anaerobicTrainingEffect", "training_effect_anaerobic", "score", TrainingMethod.DEVICE_ESTIMATE),
    GarminValue("activityTrainingLoad", "training_load", "score", TrainingMethod.DEVICE_ESTIMATE),
    GarminValue("elevationGain", "ascent", "m"),
    GarminValue("elevationLoss", "descent", "m"),
    GarminValue("averagePower", "power_avg", "W", alias = "avgPower"),
    GarminValue("maxPower", "power_max", "W"),
    GarminValue("totalReps", "repetitions_total", "count"),
    GarminValue("totalSets", "sets_total", "count"),
    GarminValue("activeSets", "sets_active", "count"),
    GarminValue("waterEstimated", "water_estimated", "mL", TrainingMethod.DEVICE_ESTIMATE),
    GarminValue("differenceBodyBattery", "body_battery_change", "score", TrainingMethod.DEVICE_ESTIMATE),
    GarminValue("directWorkoutRpe", "rpe", "garmin_code", TrainingMethod.USER_REPORTED),
    GarminValue("directWorkoutFeel", "feel", "garmin_code", TrainingMethod.USER_REPORTED),
)

private fun JSONObject.trainingDocument(root: JSONObject, sensitive: List<String>): TrainingDocument {
    val type = (root.optJSONObject("activityTypeDTO") ?: root.optJSONObject("activityType"))?.opt("typeKey")
        ?.let { it as? String }?.takeIf { it.matches(Regex("[a-z][a-z0-9_]{0,49}")) && sensitive.none(it::contains) }
    val start = time("startTimeGMT", "startTimeLocal")
    val values = fields.mapNotNull { field ->
        (sequenceOf(this, root).firstNotNullOfOrNull { summary ->
            (summary.opt(field.wire) as? Number) ?: field.alias?.let { summary.opt(it) as? Number }
        })?.toDouble()
            ?.takeIf { it.isFinite() && (it >= 0 || field.metric == "body_battery_change") }
            ?.let { TrainingValue(field.metric, it, field.unit, field.method) }
    }
    return TrainingDocument(type, start, time("endTimeGMT", "endTimeLocal"), values = values)
}

private fun JSONObject.time(utcField: String, localField: String): TrainingTime? {
    fun local(key: String) = (opt(key) as? String)?.let { text ->
        runCatching { LocalDateTime.parse(text.trim().replace(' ', 'T')) }.getOrNull()
    }
    val utc = (opt(utcField) as? String)?.let { text ->
        runCatching { Instant.parse(text.trim().replace(' ', 'T')) }.getOrNull()
    } ?: local(utcField)?.toInstant(ZoneOffset.UTC)
    val wall = local(localField)
    if (utc == null && wall == null) return null
    val offset = if (utc == null || wall == null) null else {
        val delta = Duration.between(utc, wall.toInstant(ZoneOffset.UTC))
        delta.seconds.takeIf { delta.nano == 0 && it in -64800..64800 && it % 60 == 0L }
            ?.let { ZoneOffset.ofTotalSeconds(it.toInt()) }
    }
    return TrainingTime(utc, wall, offset)
}
