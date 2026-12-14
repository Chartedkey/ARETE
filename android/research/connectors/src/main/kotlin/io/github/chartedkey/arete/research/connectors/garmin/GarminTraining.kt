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

internal fun GarminResponse.parseActivityPage(): List<TrainingSummary> {
    val items = JSONArray(requireNotNull(body))
    require(items.length() <= GARMIN_ACTIVITY_PAGE_SIZE)
    return (0 until items.length()).map { position ->
        val item = items.getJSONObject(position)
        val id = item.activityId()
        require(sensitiveValues.none(id::contains))
        TrainingSummary(id, item.trainingDocument(item, sensitiveValues))
    }
}

internal fun GarminResponse.parseActivityDetail(id: String): TrainingDocument {
    val item = JSONObject(requireNotNull(body))
    if (item.has("activityId")) require(item.activityId() == id)
    return requireNotNull(item.optJSONObject("summaryDTO")) { "Missing Garmin activity summary" }
        .trainingDocument(item, sensitiveValues)
}

private fun JSONObject.activityId(): String = opt("activityId").toString().also(::requireActivityId)

internal fun requireActivityId(id: String) { require(id.matches(Regex("[1-9][0-9]{0,18}")) && id.toLongOrNull() != null) }

private data class GarminValue(val wire: String, val metric: String, val unit: String,
                               val method: TrainingMethod = TrainingMethod.RECORDED)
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
    GarminValue("aerobicTrainingEffect", "training_effect_aerobic", "score", TrainingMethod.DEVICE_ESTIMATE),
    GarminValue("anaerobicTrainingEffect", "training_effect_anaerobic", "score", TrainingMethod.DEVICE_ESTIMATE),
    GarminValue("activityTrainingLoad", "training_load", "score", TrainingMethod.DEVICE_ESTIMATE),
    GarminValue("elevationGain", "ascent", "m"),
    GarminValue("elevationLoss", "descent", "m"),
    GarminValue("averagePower", "power_avg", "W"),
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
        ((opt(field.wire) ?: root.opt(field.wire)) as? Number)?.toDouble()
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
