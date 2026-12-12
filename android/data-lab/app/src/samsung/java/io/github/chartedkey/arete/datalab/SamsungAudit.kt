package io.github.chartedkey.arete.datalab

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.util.LruCache
import com.samsung.android.sdk.health.data.HealthDataService
import com.samsung.android.sdk.health.data.HealthDataStore
import com.samsung.android.sdk.health.data.data.AggregateOperation
import com.samsung.android.sdk.health.data.data.Field
import com.samsung.android.sdk.health.data.data.HealthDataPoint
import com.samsung.android.sdk.health.data.device.DeviceGroup
import com.samsung.android.sdk.health.data.error.AuthorizationException
import com.samsung.android.sdk.health.data.error.ResolvablePlatformException
import com.samsung.android.sdk.health.data.permission.AccessType
import com.samsung.android.sdk.health.data.permission.Permission
import com.samsung.android.sdk.health.data.request.AggregateRequest
import com.samsung.android.sdk.health.data.request.DataType
import com.samsung.android.sdk.health.data.request.DataTypes
import com.samsung.android.sdk.health.data.request.IdFilter
import com.samsung.android.sdk.health.data.request.InstantTimeFilter
import com.samsung.android.sdk.health.data.request.LocalDateFilter
import com.samsung.android.sdk.health.data.request.LocalTimeFilter
import com.samsung.android.sdk.health.data.request.LocalTimeGroup
import com.samsung.android.sdk.health.data.request.LocalTimeGroupUnit
import com.samsung.android.sdk.health.data.request.ReadDataRequest
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.time.Instant

private const val SHEALTH = "com.sec.android.app.shealth"
private const val PAGE_SIZE = 50
private typealias InstantType = DataType.Readable<HealthDataPoint, ReadDataRequest.DualTimeBuilder<HealthDataPoint>>

internal class SamsungAudit(private val context: Context) : SamsungChannel {
    override val channel = "Samsung Health Data SDK"
    private val store by lazy { HealthDataService.getStore(context) }
    private val devices = LruCache<String, SamsungDevice>(128)

    @Suppress("DEPRECATION")
    private fun appVersion(): String? = try {
        context.packageManager.getPackageInfo(SHEALTH, 0).versionName ?: "неизвестна"
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    override val canRequestPermissions get() = appVersion() != null
    override val description get() = appVersion()?.let {
        "Data SDK 1.1.0 · Samsung Health $it. Для локальной проверки включите Developer Mode for Data Read."
    } ?: "Установите Samsung Health для прямого чтения через Data SDK 1.1.0."

    override val metrics = samsungMetrics.map(SamsungMetric::metric) + samsungUnexposed
    private val permissions by lazy { samsungMetrics.flatMapTo(mutableSetOf()) { it.permissions } }

    override suspend fun requestPermissions(activity: Activity) {
        val missing = permissions - store.getGrantedPermissions(permissions)
        if (missing.isNotEmpty()) {
            store.requestPermissions(missing, activity)
            devices.evictAll()
        }
    }

    override suspend fun access(): Access {
        if (!canRequestPermissions) {
            return Access(History.PROVIDER, metrics.associate { it.key to Coverage.UNAVAILABLE }, description)
        }
        val granted = try {
            store.getGrantedPermissions(permissions)
        } catch (_: AuthorizationException) {
            return unavailable(Coverage.DENIED, "Samsung Health не авторизовал приложение. Проверьте Developer Mode for Data Read.")
        } catch (_: ResolvablePlatformException) {
            return unavailable(Coverage.UNAVAILABLE, "Проверьте версию и настройку Samsung Health.")
        }
        val grants = samsungMetrics.associate { entry ->
            entry.metric.key to if (granted.containsAll(entry.permissions)) null else Coverage.DENIED
        }
        return Access(History.PROVIDER, grants + samsungUnexposed.associate { it.key to Coverage.UNAVAILABLE })
    }

    private fun unavailable(status: Coverage, message: String) = Access(
        History.PROVIDER,
        samsungMetrics.associate { it.metric.key to status } +
            samsungUnexposed.associate { it.key to Coverage.UNAVAILABLE },
        message
    )

    override suspend fun read(metric: Metric, range: ClosedOpenRange, page: String?): Page =
        read(metric, range, page, false)

    override suspend fun collectorRead(metric: Metric, range: ClosedOpenRange, page: String?): Page =
        read(metric, range, page, true)

    private suspend fun read(metric: Metric, range: ClosedOpenRange, page: String?, capture: Boolean): Page {
        val entry = samsungMetrics.first { it.metric == metric }
        return try {
            entry.fetch(store, range, page, { origin(it, capture) }, capture)
        } catch (_: AuthorizationException) {
            throw SecurityException()
        }
    }

    private suspend fun origin(point: HealthDataPoint, capture: Boolean): Origin {
        val source = point.dataSource
        val pkg = source?.appId.orEmpty()
        val category = when {
            pkg == SHEALTH || pkg == "com.samsung.android.wear.shealth" -> SourceCategory.SAMSUNG
            pkg.startsWith("com.fitbit.") -> SourceCategory.FITBIT
            pkg.startsWith("com.apple.") -> SourceCategory.APPLE
            pkg.startsWith("com.google.") -> SourceCategory.GOOGLE
            else -> SourceCategory.OTHER
        }
        val device = source?.deviceId?.takeIf(String::isNotBlank)?.let { id ->
            devices.get(id) ?: (findDevice(id) ?: SamsungDevice(DeviceCategory.UNKNOWN, null))
                .also { devices.put(id, it) }
        }
        val model = device?.model
        val watch8 = device?.category == DeviceCategory.WATCH &&
            (model.equals("Galaxy Watch8", true) || model.equals("Galaxy Watch8 Classic", true))
        return Origin(category, device?.category ?: DeviceCategory.UNKNOWN,
            pkg.ifBlank { "Источник не указан" }, model, watch8,
            manufacturer = device?.manufacturer.takeIf { capture },
            deviceKey = source?.deviceId?.takeIf { capture && it.isNotBlank() }?.let { digest(it.toByteArray()) })
    }

    private suspend fun findDevice(id: String): SamsungDevice? = try {
        store.getDeviceManager().getDevice(id)?.let { device ->
            val category = when (device.deviceType) {
                DeviceGroup.WATCH -> DeviceCategory.WATCH
                DeviceGroup.MOBILE -> DeviceCategory.PHONE
                else -> DeviceCategory.OTHER
            }
            SamsungDevice(category, device.model?.take(80), device.manufacturer?.take(80))
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
}

private data class SamsungDevice(val category: DeviceCategory, val model: String?, val manufacturer: String? = null)

private class SamsungMetric(
    val metric: Metric,
    vararg types: DataType,
    val fetch: suspend (HealthDataStore, ClosedOpenRange, String?, suspend (HealthDataPoint) -> Origin, Boolean) -> Page
) {
    val permissions = types.map { Permission.of(it, AccessType.READ) }
}

private data class PointDetails(
    val text: String = "",
    val samples: List<Instant> = emptyList(),
    val segments: Int = 0
)

private fun HealthDataPoint.observation(origin: Origin, details: PointDetails): Observation? {
    val start = startTime
    val id = uid?.takeIf(String::isNotBlank) ?: return null
    return Observation(id, start, endTime?.takeIf { it > start }, zoneOffset, zoneOffset, origin,
        samples = details.samples, elements = details.segments, preview = details.text, lastModified = updateTime)
}

private fun details(vararg fields: Pair<String, Any?>): PointDetails =
    PointDetails(fields.mapNotNull { (label, value) -> value?.let { "$label: $it" } }.joinToString(" · "))

private fun <T> HealthDataPoint.field(label: String, field: Field<T>): Pair<String, T?> = label to getValue(field)

private fun <T> instantMetric(
    metric: Metric,
    type: T,
    describe: (HealthDataPoint) -> PointDetails
): SamsungMetric where T : DataType, T : InstantType = SamsungMetric(metric, type) { store, range, token, origin, capture ->
    val response = store.readData(type.readDataRequestBuilder.apply {
        setInstantTimeFilter(InstantTimeFilter.of(range.start, range.end, true, false))
        setPageSize(PAGE_SIZE)
        if (token != null) setPageToken(token)
    }.build())
    Page(response.dataList.mapNotNull { point -> point.observation(origin(point), describe(point))
        ?.let { if (capture) it.copy(collectorFields = sdkFields(metric.key, point)) else it } },
        response.pageToken?.takeIf(String::isNotBlank))
}

private fun localEnergyScore() = SamsungMetric(
    Metric("energy_score", "Energy Score", "ENERGY_SCORE", "баллы"), DataTypes.ENERGY_SCORE
) { store, range, token, origin, capture ->
    val first = range.start.atZone(range.zone).toLocalDate()
    val last = range.end.minusNanos(1).atZone(range.zone).toLocalDate()
    val response = store.readData(DataTypes.ENERGY_SCORE.readDataRequestBuilder.apply {
        setLocalDateFilter(LocalDateFilter.of(first, last, true, true))
        setPageSize(PAGE_SIZE)
        if (token != null) setPageToken(token)
    }.build())
    Page(response.dataList.mapNotNull {
        it.observation(origin(it), details(it.field("Energy Score", DataType.EnergyScoreType.ENERGY_SCORE)))
            ?.let { row -> if (capture) row.copy(collectorFields = sdkFields("energy_score", it)) else row }
    }, response.pageToken?.takeIf(String::isNotBlank))
}

private fun <T : Any> daily(
    metric: Metric,
    type: DataType,
    operation: AggregateOperation<T, AggregateRequest.LocalTimeBuilder<T>>
) = SamsungMetric(metric.copy(aggregate = true), type) { store, range, token, _, _ ->
    val start = range.start.atZone(range.zone).toLocalDateTime()
    val end = range.end.atZone(range.zone).toLocalDateTime()
    val response = store.aggregateData(operation.requestBuilder.apply {
        setLocalTimeFilterWithGroup(LocalTimeFilter.of(start, end, true, false),
            LocalTimeGroup.of(LocalTimeGroupUnit.DAILY, 1))
        setPageSize(PAGE_SIZE)
        if (token != null) setPageToken(token)
    }.build())
    val aggregate = Origin(SourceCategory.SAMSUNG, DeviceCategory.UNKNOWN, "Агрегат Samsung Health · смешанное происхождение")
    Page(response.dataList.mapNotNull { bucket ->
        val value = bucket.value ?: return@mapNotNull null
        // LocalTime buckets carry calendar labels, not the source device's offset.
        val from = bucket.getStartLocalDateTime().atZone(range.zone).toInstant()
        val until = bucket.getEndLocalDateTime().atZone(range.zone).toInstant()
        if (until <= from) return@mapNotNull null
        Observation(from.toString(), from, until, null, null, aggregate, preview = value.toString())
    }, response.pageToken?.takeIf(String::isNotBlank))
}

private fun associatedSleep(
    metric: Metric,
    associate: DataType.SleepType.Associates,
    childType: DataType,
    describe: (HealthDataPoint) -> PointDetails
) = SamsungMetric(metric, DataTypes.SLEEP, childType) { store, range, token, origin, capture ->
    val parents = store.readData(DataTypes.SLEEP.readDataRequestBuilder.apply {
        setInstantTimeFilter(InstantTimeFilter.of(range.start, range.end, true, false))
        // Bound child data retained at once. The result uses the parent's page token.
        setPageSize(8)
        if (token != null) setPageToken(token)
    }.build())
    val parentStarts = parents.dataList.mapNotNull { parent ->
        parent.uid?.takeIf(String::isNotBlank)?.let { it to parent.startTime }
    }.toMap()
    val points = mutableListOf<Observation>()
    if (parentStarts.isNotEmpty()) {
        val filter = IdFilter.builder().apply { parentStarts.keys.forEach { addDataUid(it) } }.build()
        val seen = hashSetOf<String>()
        var next: String? = null
        do {
            currentCoroutineContext().ensureActive()
            val response = store.readAssociatedData(DataTypes.SLEEP.associatedReadRequestBuilder.apply {
                setIdFilter(filter)
                addAssociatedDataType(associate)
                setPageSize(8)
                next?.let { setPageToken(it) }
            }.build())
            response.dataList.forEach { parent ->
                val anchor = parentStarts[parent.uid] ?: return@forEach
                parent.getDataPointOf(childType).orEmpty().forEach { child ->
                    child.observation(origin(child), describe(child))?.let {
                        points += it.copy(queryAnchor = anchor,
                            collectorFields = if (capture) sdkFields(metric.key, child) else null,
                            collectorParentKey = if (capture) parent.uid?.let { uid -> digest(uid.toByteArray()) } else null)
                    }
                }
            }
            next = response.pageToken?.takeIf(String::isNotBlank)
            check(next == null || seen.add(next))
            if (capture) check(seen.size <= 64)
        } while (next != null)
    }
    Page(points, parents.pageToken?.takeIf(String::isNotBlank))
}

private fun oxygen(point: HealthDataPoint): PointDetails =
    details(point.field("SpO₂", DataType.BloodOxygenType.OXYGEN_SATURATION))
        .copy(samples = point.getValue(DataType.BloodOxygenType.SERIES_DATA).orEmpty().map { it.startTime })

private fun skinTemperature(point: HealthDataPoint): PointDetails =
    details(point.field("Температура кожи", DataType.SkinTemperatureType.SKIN_TEMPERATURE))
        .copy(samples = point.getValue(DataType.SkinTemperatureType.SERIES_DATA).orEmpty().map { it.startTime })

private val samsungMetrics = listOf(
    instantMetric(Metric("sleep", "Сон", "DURATION, SLEEP_SCORE, SESSIONS(stages)", "длительность, баллы, стадии"), DataTypes.SLEEP) { point ->
        val stages = point.getValue(DataType.SleepType.SESSIONS).orEmpty().flatMap { it.stages.orEmpty() }
        details(point.field("Длительность", DataType.SleepType.DURATION),
            point.field("Оценка", DataType.SleepType.SLEEP_SCORE),
            "Стадии" to stages.take(8).joinToString { it.stage.name }).copy(segments = stages.size)
    },
    associatedSleep(Metric("sleep_oxygen", "SpO₂, связанная со сном", "SLEEP → BLOOD_OXYGEN(SERIES_DATA)", "%"),
        DataType.SleepType.Associates.BLOOD_OXYGEN, DataTypes.BLOOD_OXYGEN, ::oxygen),
    associatedSleep(Metric("sleep_skin_temperature", "Температура кожи, связанная со сном", "SLEEP → SKIN_TEMPERATURE(SERIES_DATA)", "°C"),
        DataType.SleepType.Associates.SKIN_TEMPERATURE, DataTypes.SKIN_TEMPERATURE, ::skinTemperature),
    localEnergyScore(),
    instantMetric(Metric("heart_rate", "ЧСС", "HEART_RATE, MIN_HEART_RATE, MAX_HEART_RATE, SERIES_DATA", "уд/мин"), DataTypes.HEART_RATE) { point ->
        details(point.field("ЧСС", DataType.HeartRateType.HEART_RATE),
            point.field("Мин.", DataType.HeartRateType.MIN_HEART_RATE),
            point.field("Макс.", DataType.HeartRateType.MAX_HEART_RATE))
            .copy(samples = point.getValue(DataType.HeartRateType.SERIES_DATA).orEmpty().map { it.startTime })
    },
    instantMetric(Metric("oxygen_saturation", "SpO₂", "OXYGEN_SATURATION, SERIES_DATA", "%"), DataTypes.BLOOD_OXYGEN, ::oxygen),
    instantMetric(Metric("skin_temperature", "Температура кожи", "SKIN_TEMPERATURE, SERIES_DATA", "°C"), DataTypes.SKIN_TEMPERATURE, ::skinTemperature),
    instantMetric(Metric("body_temperature", "Температура тела", "BODY_TEMPERATURE", "°C"), DataTypes.BODY_TEMPERATURE) {
        details(it.field("Температура тела", DataType.BodyTemperatureType.BODY_TEMPERATURE))
    },
    instantMetric(Metric("blood_pressure", "Давление", "SYSTOLIC, DIASTOLIC, MEAN, PULSE_RATE", "мм рт. ст., уд/мин"), DataTypes.BLOOD_PRESSURE) {
        details(it.field("Систолическое", DataType.BloodPressureType.SYSTOLIC),
            it.field("Диастолическое", DataType.BloodPressureType.DIASTOLIC),
            it.field("Среднее", DataType.BloodPressureType.MEAN),
            it.field("Пульс", DataType.BloodPressureType.PULSE_RATE))
    },
    instantMetric(Metric("blood_glucose", "Глюкоза", "GLUCOSE_LEVEL, SERIES_DATA, MEASUREMENT_TYPE", "единицы SDK, без пересчёта"), DataTypes.BLOOD_GLUCOSE) {
        details(it.field("Глюкоза", DataType.BloodGlucoseType.GLUCOSE_LEVEL),
            it.field("Тип измерения", DataType.BloodGlucoseType.MEASUREMENT_TYPE))
            .copy(samples = it.getValue(DataType.BloodGlucoseType.SERIES_DATA).orEmpty().map { point -> point.timestamp })
    },
    instantMetric(Metric("body_composition", "Состав тела", "WEIGHT, BODY_FAT, BODY_FAT_MASS, MUSCLE_MASS, SKELETAL_MUSCLE_MASS, FAT_FREE_MASS, TOTAL_BODY_WATER, BODY_MASS_INDEX", "единицы SDK, без пересчёта"), DataTypes.BODY_COMPOSITION) {
        details(it.field("Масса тела", DataType.BodyCompositionType.WEIGHT),
            it.field("Доля жира", DataType.BodyCompositionType.BODY_FAT),
            it.field("Масса жира", DataType.BodyCompositionType.BODY_FAT_MASS),
            it.field("Масса мышц", DataType.BodyCompositionType.MUSCLE_MASS),
            it.field("Масса скелетных мышц", DataType.BodyCompositionType.SKELETAL_MUSCLE_MASS),
            it.field("Безжировая масса", DataType.BodyCompositionType.FAT_FREE_MASS),
            it.field("Вода", DataType.BodyCompositionType.TOTAL_BODY_WATER),
            it.field("ИМТ", DataType.BodyCompositionType.BODY_MASS_INDEX))
    },
    instantMetric(Metric("exercise", "Тренировка", "SESSIONS(type,duration,distance,calories,count,countType,VO2Max,HR/speed/cadence/power/altitude summaries,log,swimmingIntervals)", "единицы SDK, без пересчёта"), DataTypes.EXERCISE) { point ->
        val sessions = point.getValue(DataType.ExerciseType.SESSIONS).orEmpty()
        val preview = sessions.take(3).joinToString("\n") { session ->
            details("Тип" to session.exerciseType, "Длительность" to session.duration,
                "Дистанция" to session.distance, "Энергия" to session.calories,
                "Количество" to session.count, "Тип счётчика" to session.countType,
                "VO₂max" to session.vo2Max, "Ср. ЧСС" to session.meanHeartRate, "Макс. ЧСС" to session.maxHeartRate,
                "Ср. скорость" to session.meanSpeed, "Ср. каденс" to session.meanCadence,
                "Ср. мощность" to session.meanPower, "Набор высоты" to session.altitudeGain).text
        }
        PointDetails(preview, samples = sessions.flatMap { it.log.orEmpty().map { sample -> sample.timestamp } },
            segments = sessions.sumOf { it.swimmingLog?.swimmingIntervals.orEmpty().size })
    },
    daily(Metric("steps", "Шаги", "TOTAL", "шаги"), DataTypes.STEPS, DataType.StepsType.TOTAL),
    daily(Metric("activity_active_calories", "Сводка активности: активная энергия", "TOTAL_ACTIVE_CALORIES_BURNED", "ккал"),
        DataTypes.ACTIVITY_SUMMARY, DataType.ActivitySummaryType.TOTAL_ACTIVE_CALORIES_BURNED),
    daily(Metric("activity_total_calories", "Сводка активности: полная энергия", "TOTAL_CALORIES_BURNED", "ккал"),
        DataTypes.ACTIVITY_SUMMARY, DataType.ActivitySummaryType.TOTAL_CALORIES_BURNED),
    daily(Metric("activity_time", "Сводка активности: активное время", "TOTAL_ACTIVE_TIME", "длительность"),
        DataTypes.ACTIVITY_SUMMARY, DataType.ActivitySummaryType.TOTAL_ACTIVE_TIME),
    daily(Metric("activity_distance", "Сводка активности: дистанция", "TOTAL_DISTANCE", "единицы SDK, без пересчёта"),
        DataTypes.ACTIVITY_SUMMARY, DataType.ActivitySummaryType.TOTAL_DISTANCE),
    instantMetric(Metric("floors", "Этажи", "FLOOR", "этажи"), DataTypes.FLOORS_CLIMBED) {
        details(it.field("Этажи", DataType.FloorsClimbedType.FLOOR))
    },
    instantMetric(Metric("sleep_apnea", "Уведомления об апноэ", "DETECTED_SIGN", "категория"), DataTypes.SLEEP_APNEA) {
        details(it.field("Признак", DataType.SleepApneaType.DETECTED_SIGN))
    },
    instantMetric(Metric("irregular_rhythm", "Уведомления о нерегулярном ритме", "STATUS", "категория"), DataTypes.IRREGULAR_HEART_RHYTHM_NOTIFICATION) {
        details(it.field("Статус", DataType.IrregularHeartRhythmNotificationType.STATUS))
    }
)

private fun sdkFields(metric: String, point: HealthDataPoint): JSONObject = with(point) {
    when (metric) {
        "sleep" -> obj("duration" to getValue(DataType.SleepType.DURATION), "score" to getValue(DataType.SleepType.SLEEP_SCORE),
            "sessions" to getValue(DataType.SleepType.SESSIONS)?.map { session ->
                obj("startTime" to session.startTime, "endTime" to session.endTime, "duration" to session.duration,
                    "stages" to session.stages?.map { stage ->
                        obj("startTime" to stage.startTime, "endTime" to stage.endTime, "stage" to stage.stage.name)
                    }?.let(::JSONArray))
            }?.let(::JSONArray))
        "heart_rate" -> obj("heartRate" to getValue(DataType.HeartRateType.HEART_RATE),
            "min" to getValue(DataType.HeartRateType.MIN_HEART_RATE), "max" to getValue(DataType.HeartRateType.MAX_HEART_RATE),
            "samples" to getValue(DataType.HeartRateType.SERIES_DATA)?.map {
                obj("startTime" to it.startTime, "endTime" to it.endTime, "value" to it.heartRate,
                    "min" to it.min, "max" to it.max)
            }?.let(::JSONArray))
        "oxygen_saturation", "sleep_oxygen" -> obj("oxygenSaturation" to getValue(DataType.BloodOxygenType.OXYGEN_SATURATION),
            "samples" to getValue(DataType.BloodOxygenType.SERIES_DATA)?.map {
                obj("startTime" to it.startTime, "endTime" to it.endTime, "value" to it.oxygenSaturation,
                    "min" to it.min, "max" to it.max)
            }?.let(::JSONArray))
        "skin_temperature", "sleep_skin_temperature" -> obj("skinTemperature" to getValue(DataType.SkinTemperatureType.SKIN_TEMPERATURE),
            "samples" to getValue(DataType.SkinTemperatureType.SERIES_DATA)?.map {
                obj("startTime" to it.startTime, "endTime" to it.endTime, "value" to it.skinTemperature,
                    "min" to it.min, "max" to it.max)
            }?.let(::JSONArray))
        "energy_score" -> obj("energyScore" to getValue(DataType.EnergyScoreType.ENERGY_SCORE),
            "vendorLocalDate" to getStartLocalDateTime().toLocalDate())
        else -> JSONObject()
    }
}
