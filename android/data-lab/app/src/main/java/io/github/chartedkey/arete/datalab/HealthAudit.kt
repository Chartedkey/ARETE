package io.github.chartedkey.arete.datalab

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.*
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneOffset
import kotlin.reflect.KClass

internal class HealthAudit(context: Context) : ReadAdapter {
    override val channel = "Health Connect"
    val providerStatus = HealthConnectClient.getSdkStatus(context)
    private val client = if (providerStatus == HealthConnectClient.SDK_AVAILABLE) {
        HealthConnectClient.getOrCreate(context)
    } else null

    override val metrics = healthTypes.map { it.metric }

    private fun supports(feature: Int): Boolean =
        client?.features?.getFeatureStatus(feature) == HealthConnectFeatures.FEATURE_STATUS_AVAILABLE

    suspend fun missingPermissions(): Set<String> {
        val provider = client ?: return emptySet()
        val wanted = healthTypes.filter { it.feature == null || supports(it.feature) }
            .mapTo(mutableSetOf()) { it.permission }
        if (supports(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_HISTORY)) {
            wanted += HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY
        }
        return wanted - provider.permissionController.getGrantedPermissions()
    }

    override suspend fun access(): Access {
        val granted = client?.permissionController?.getGrantedPermissions().orEmpty()
        val history = when {
            !supports(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_HISTORY) -> History.UNAVAILABLE
            HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY !in granted -> History.DENIED
            else -> History.GRANTED
        }
        return Access(history, healthTypes.associate { type ->
            type.metric.key to when {
                client == null || (type.feature != null && !supports(type.feature)) -> Coverage.UNAVAILABLE
                type.permission !in granted -> Coverage.DENIED
                else -> null
            }
        })
    }

    override suspend fun read(metric: Metric, range: ClosedOpenRange, page: String?): Page = read(metric, range, page, false)

    suspend fun collectorRead(metric: Metric, range: ClosedOpenRange, page: String?): Page = read(metric, range, page, true)

    private suspend fun read(metric: Metric, range: ClosedOpenRange, page: String?, capture: Boolean): Page {
        val type = healthTypes.first { it.metric == metric }
        return type.page(checkNotNull(client), range, page, capture)
    }
}

private class HealthType<R : Record>(
    val metric: Metric,
    private val recordClass: KClass<R>,
    val feature: Int?,
    private val convert: (R) -> Observation
) {
    val permission = HealthPermission.getReadPermission(recordClass)

    suspend fun page(client: HealthConnectClient, range: ClosedOpenRange, token: String?, capture: Boolean): Page {
        val response = client.readRecords(
            ReadRecordsRequest(recordClass, TimeRangeFilter.between(range.start, range.end),
                pageSize = 100, pageToken = token)
        )
        return Page(response.records.map { record ->
            val item = convert(record)
            if (capture) item.copy(collectorFields = record.collectorFields(),
                origin = item.origin.copy(manufacturer = record.metadata.device?.manufacturer)) else item
        }, response.pageToken)
    }
}

private inline fun <reified R : Record> type(
    key: String, label: String, fields: String, unit: String, feature: Int? = null,
    noinline convert: (R) -> Observation
) = HealthType(Metric(key, label, fields, unit), R::class, feature, convert)

private fun Record.observation(
    start: Instant, offset: ZoneOffset?, end: Instant? = null, endOffset: ZoneOffset? = null,
    samples: List<Instant> = emptyList(), elements: Int = 0, preview: String = ""
): Observation {
    val pkg = metadata.dataOrigin.packageName
    val device = metadata.device
    val app = when {
        pkg == "com.sec.android.app.shealth" -> SourceCategory.SAMSUNG
        pkg.startsWith("com.fitbit.") -> SourceCategory.FITBIT
        pkg.startsWith("com.apple.") -> SourceCategory.APPLE
        pkg.startsWith("com.google.") -> SourceCategory.GOOGLE
        else -> SourceCategory.OTHER
    }
    val category = when (device?.type) {
        null, Device.TYPE_UNKNOWN -> DeviceCategory.UNKNOWN
        Device.TYPE_WATCH -> DeviceCategory.WATCH
        Device.TYPE_PHONE -> DeviceCategory.PHONE
        else -> DeviceCategory.OTHER
    }
    val model = device?.model?.take(80)
    val watch8 = category == DeviceCategory.WATCH &&
        (model.equals("Galaxy Watch8", true) || model.equals("Galaxy Watch8 Classic", true))
    return Observation(metadata.id, start, end, offset, endOffset,
        Origin(app, category, pkg, model, watch8), samples, elements, preview,
        metadata.lastModifiedTime, metadata.recordingMethod)
}

private val healthTypes = listOf(
    type<SleepSessionRecord>("sleep", "Сон", "start, end, stages", "интервал, категория") {
        it.observation(it.startTime, it.startZoneOffset, it.endTime, it.endZoneOffset,
            elements = it.stages.size, preview = "Стадии: " + it.stages.take(8).joinToString { stage -> stage.stage.toString() })
    },
    type<HeartRateRecord>("heart_rate", "ЧСС", "start, end, samples(time, bpm)", "уд/мин") {
        it.observation(it.startTime, it.startZoneOffset, it.endTime, it.endZoneOffset,
            it.samples.map { sample -> sample.time },
            preview = it.samples.take(8).joinToString { sample -> "${sample.beatsPerMinute} уд/мин" })
    },
    type<SkinTemperatureRecord>("skin_temperature", "Температура кожи", "baseline, deltas(time, delta), measurementLocation", "°C, Δ°C",
        HealthConnectFeatures.FEATURE_SKIN_TEMPERATURE) {
        it.observation(it.startTime, it.startZoneOffset, it.endTime, it.endZoneOffset,
            it.deltas.map { sample -> sample.time }, preview = "Дельты: " +
                it.deltas.take(8).joinToString { sample -> "${sample.delta.inCelsius} °C" })
    },
    type<ExerciseSessionRecord>("exercise", "Тренировка", "exerciseType, laps, segments, start, end", "интервал, категория") {
        it.observation(it.startTime, it.startZoneOffset, it.endTime, it.endZoneOffset,
            elements = it.laps.size + it.segments.size,
            preview = "Тип ${it.exerciseType}, кругов ${it.laps.size}, сегментов ${it.segments.size}")
    },
    type<SpeedRecord>("speed", "Скорость", "start, end, samples(time, speed)", "м/с") {
        it.observation(it.startTime, it.startZoneOffset, it.endTime, it.endZoneOffset,
            it.samples.map { sample -> sample.time },
            preview = it.samples.take(8).joinToString { sample -> "${sample.speed.inMetersPerSecond} м/с" })
    },
    type<RestingHeartRateRecord>("resting_heart_rate", "ЧСС в покое", "beatsPerMinute", "уд/мин") {
        it.observation(it.time, it.zoneOffset, preview = "${it.beatsPerMinute} уд/мин")
    },
    type<HeartRateVariabilityRmssdRecord>("hrv_rmssd", "ВСР RMSSD", "heartRateVariabilityMillis", "мс") {
        it.observation(it.time, it.zoneOffset, preview = "${it.heartRateVariabilityMillis} мс")
    },
    type<RespiratoryRateRecord>("respiratory_rate", "Частота дыхания", "rate", "дых/мин") {
        it.observation(it.time, it.zoneOffset, preview = "${it.rate} дых/мин")
    },
    type<OxygenSaturationRecord>("oxygen_saturation", "SpO₂", "percentage", "%") {
        it.observation(it.time, it.zoneOffset, preview = "${it.percentage.value} %")
    },
    type<BodyTemperatureRecord>("body_temperature", "Температура тела", "temperature, measurementLocation", "°C") {
        it.observation(it.time, it.zoneOffset, preview = "${it.temperature.inCelsius} °C")
    },
    type<BloodPressureRecord>("blood_pressure", "Давление", "systolic, diastolic, bodyPosition, measurementLocation", "мм рт. ст.") {
        it.observation(it.time, it.zoneOffset, preview = "${it.systolic.inMillimetersOfMercury}/${it.diastolic.inMillimetersOfMercury} мм рт. ст.")
    },
    type<BloodGlucoseRecord>("blood_glucose", "Глюкоза", "level, specimenSource, mealType, relationToMeal", "ммоль/л") {
        it.observation(it.time, it.zoneOffset, preview = "${it.level.inMillimolesPerLiter} ммоль/л")
    },
    type<WeightRecord>("weight", "Масса тела", "weight", "кг") {
        it.observation(it.time, it.zoneOffset, preview = "${it.weight.inKilograms} кг")
    },
    type<BodyFatRecord>("body_fat", "Доля жира", "percentage", "%") {
        it.observation(it.time, it.zoneOffset, preview = "${it.percentage.value} %")
    },
    type<LeanBodyMassRecord>("lean_body_mass", "Безжировая масса", "mass", "кг") {
        it.observation(it.time, it.zoneOffset, preview = "${it.mass.inKilograms} кг")
    },
    type<BoneMassRecord>("bone_mass", "Костная масса", "mass", "кг") {
        it.observation(it.time, it.zoneOffset, preview = "${it.mass.inKilograms} кг")
    },
    type<BodyWaterMassRecord>("body_water_mass", "Вода в организме", "mass", "кг") {
        it.observation(it.time, it.zoneOffset, preview = "${it.mass.inKilograms} кг")
    },
    type<Vo2MaxRecord>("vo2_max", "VO₂max", "vo2MillilitersPerMinuteKilogram, measurementMethod", "мл/мин/кг") {
        it.observation(it.time, it.zoneOffset, preview = "${it.vo2MillilitersPerMinuteKilogram} мл/мин/кг")
    },
    type<StepsRecord>("steps", "Шаги", "count", "шаги") {
        it.observation(it.startTime, it.startZoneOffset, it.endTime, it.endZoneOffset, preview = "${it.count} шаги")
    },
    type<FloorsClimbedRecord>("floors", "Этажи", "floors", "этажи") {
        it.observation(it.startTime, it.startZoneOffset, it.endTime, it.endZoneOffset, preview = "${it.floors} этажи")
    },
    type<ActiveCaloriesBurnedRecord>("active_calories", "Активная энергия", "energy", "ккал") {
        it.observation(it.startTime, it.startZoneOffset, it.endTime, it.endZoneOffset, preview = "${it.energy.inKilocalories} ккал")
    },
    type<TotalCaloriesBurnedRecord>("total_calories", "Полная энергия", "energy", "ккал") {
        it.observation(it.startTime, it.startZoneOffset, it.endTime, it.endZoneOffset, preview = "${it.energy.inKilocalories} ккал")
    },
    type<DistanceRecord>("distance", "Дистанция", "distance", "м") {
        it.observation(it.startTime, it.startZoneOffset, it.endTime, it.endZoneOffset, preview = "${it.distance.inMeters} м")
    },
)

private fun Record.collectorFields(): JSONObject = when (this) {
    is SleepSessionRecord -> obj("stages" to JSONArray(stages.map {
        obj("startTime" to it.startTime, "endTime" to it.endTime, "stage" to it.stage)
    }))
    is HeartRateRecord -> obj("samples" to JSONArray(samples.map { obj("time" to it.time, "value" to it.beatsPerMinute) }))
    is SkinTemperatureRecord -> obj("baselineCelsius" to baseline?.inCelsius, "measurementLocation" to measurementLocation,
        "deltas" to JSONArray(deltas.map { obj("time" to it.time, "deltaCelsius" to it.delta.inCelsius) }))
    is RestingHeartRateRecord -> obj("value" to beatsPerMinute)
    is HeartRateVariabilityRmssdRecord -> obj("value" to heartRateVariabilityMillis, "method" to "RMSSD")
    is RespiratoryRateRecord -> obj("value" to rate)
    is OxygenSaturationRecord -> obj("value" to percentage.value)
    else -> JSONObject()
}
