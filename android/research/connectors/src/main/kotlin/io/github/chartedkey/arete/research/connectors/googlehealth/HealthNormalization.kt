package io.github.chartedkey.arete.research.connectors.googlehealth

import io.github.chartedkey.arete.research.core.*
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

private data class Field(
    val key: String, val label: String, val unit: String, val factor: Double = 1.0, val method: Method? = null,
)
private fun f(key: String, label: String, unit: String, factor: Double = 1.0, method: Method? = null) =
    Field(key, label, unit, factor, method)
private val fields = mapOf(
    HealthResource.HEART to listOf(f("beatsPerMinute", "Пульс", "bpm")),
    HealthResource.RESTING to listOf(f("beatsPerMinute", "Пульс в покое", "bpm")),
    HealthResource.HRV to listOf(f("rootMeanSquareOfSuccessiveDifferencesMilliseconds", "ВСР · RMSSD", "ms", method = Method.RMSSD),
        f("metadata.highFrequencyPower", "ВСР · мощность HF", "source-unit"),
        f("metadata.lowFrequencyPower", "ВСР · мощность LF", "source-unit")),
    HealthResource.DAILY_HRV to listOf(f("averageHeartRateVariabilityMilliseconds", "Суточная ВСР · RMSSD", "ms", method = Method.RMSSD),
        f("deepSleepRootMeanSquareOfSuccessiveDifferencesMilliseconds", "ВСР глубокого сна · RMSSD", "ms", method = Method.RMSSD),
        f("nonRemHeartRateBeatsPerMinute", "Пульс в NREM", "bpm"), f("entropy", "Энтропия ВСР · Google", "source-unit")),
    HealthResource.OXYGEN to listOf(f("percentage", "SpO₂", "%")),
    HealthResource.DAILY_OXYGEN to listOf(f("averagePercentage", "Средняя SpO₂", "%"),
        f("upperBoundPercentage", "Верхняя статистическая граница SpO₂", "%"),
        f("lowerBoundPercentage", "Нижняя статистическая граница SpO₂", "%"), f("standardDeviationPercentage", "Стандартное отклонение SpO₂", "%")),
    HealthResource.RESPIRATORY to listOf(f("breathsPerMinute", "Частота дыхания", "breaths/min")),
    HealthResource.RESPIRATORY_SLEEP to listOf("full", "light", "deep", "rem").map { level ->
        f("${level}SleepStats.breathsPerMinute", "Дыхание во сне · ${mapOf("full" to "весь сон", "light" to "лёгкий", "deep" to "глубокий", "rem" to "REM").getValue(level)}", "breaths/min")
    },
    HealthResource.TEMPERATURE to listOf(f("nightlyTemperatureCelsius", "Ночная температура кожи · оценка", "°C"),
        f("baselineTemperatureCelsius", "Базовая температура кожи · оценка", "°C"),
        f("relativeNightlyStddev30dCelsius", "Отклонение ночной температуры · 30 дней", "°C")),
    HealthResource.SLEEP to listOf(f("summary.minutesAsleep", "Сон", "s", 60.0),
        f("summary.minutesAwake", "Бодрствование во сне", "s", 60.0),
        f("summary.minutesToFallAsleep", "Время засыпания", "s", 60.0),
        f("summary.minutesAfterWakeUp", "После пробуждения", "s", 60.0),
        f("summary.minutesInSleepPeriod", "Период сна", "s", 60.0)),
    HealthResource.STEPS to listOf(f("count", "Шаги · интервалы", "count")),
    HealthResource.DISTANCE to listOf(f("millimeters", "Дистанция · интервалы", "m", .001)),
    HealthResource.ACTIVE_ENERGY to listOf(f("kcal", "Активные калории · интервалы", "kcal")),
    HealthResource.TOTAL_ENERGY to listOf(f("totalCalories.kcalSum", "Общие калории · Google Wearables", "kcal")),
    HealthResource.ZONE_MINUTES to listOf(f("activeZoneMinutes", "Минуты активных зон", "min")),
    HealthResource.DAILY_VO2 to listOf(f("vo2Max", "Суточная VO₂ max · Fitbit", "ml/kg/min")),
    HealthResource.VO2 to listOf(f("vo2Max", "VO₂ max", "ml/kg/min")),
    HealthResource.RUN_VO2 to listOf(f("runVo2Max", "Беговая VO₂ max", "ml/kg/min"))
)
private val sleepKinds = mapOf("AWAKE" to "Бодрствование", "LIGHT" to "Лёгкий сон", "DEEP" to "Глубокий сон",
    "REM" to "REM", "ASLEEP" to "Сон (классический)", "RESTLESS" to "Беспокойный сон")

private val activityCodes = listOf("ACTIVITY_LEVEL_TYPE_UNSPECIFIED", "SEDENTARY", "LIGHTLY_ACTIVE", "MODERATELY_ACTIVE", "VERY_ACTIVE")
private val zoneCodes = listOf("HEART_RATE_ZONE_TYPE_UNSPECIFIED", "LIGHT", "MODERATE", "VIGOROUS", "PEAK")
private fun activityLevelMetric(code: String) = MetricDefinition(
    MetricId("google-health.active-minutes.$code"), "Активные минуты · $code", UnitCode("min"), ValueKind.SERIES)
private fun zoneMetric(code: String, edge: String) = MetricDefinition(
    MetricId("google-health.daily-heart-rate-zones.$code.$edge"), "Фирменная зона · $code · $edge", UnitCode("bpm"), ValueKind.SCALAR)
private val activityDefinitions = activityCodes.map(::activityLevelMetric)
private val zoneDefinitions = zoneCodes.flatMap { code -> listOf("min", "max").map { zoneMetric(code, it) } }

private fun HealthResource.metric(field: Field) = MetricDefinition(
    MetricId("google-health.$path.${field.key}"), field.label, UnitCode(field.unit),
    if (time in setOf(HealthTime.SAMPLE, HealthTime.INTERVAL)) ValueKind.SERIES else ValueKind.SCALAR
)

private fun HealthResource.coverageMetric() =
    MetricDefinition(MetricId("google-health.$path"), "Google Health · $path", UnitCode("s"), ValueKind.SCALAR)

fun HealthResource.healthMetricIds(): Set<MetricId> = buildSet {
    add(coverageMetric().id)
    fields[this@healthMetricIds].orEmpty().mapTo(this) { this@healthMetricIds.metric(it).id }
    if (this@healthMetricIds == HealthResource.ACTIVE_MINUTES) activityDefinitions.mapTo(this) { it.id }
    if (this@healthMetricIds == HealthResource.ZONES) zoneDefinitions.mapTo(this) { it.id }
    if (this@healthMetricIds == HealthResource.SLEEP) {
        sleepKinds.keys.mapTo(this) { MetricId("google-health.sleep.stage.$it") }
        add(MetricId("google-health.sleep.stage.SHORT_AWAKENING"))
        add(MetricId("google-health.sleep.stage.OUT_OF_BED"))
    }
}

val healthMetrics = HealthResource.entries.flatMap { resource ->
    listOf(resource.coverageMetric()) + fields[resource].orEmpty().map(resource::metric)
} + (sleepKinds + mapOf("SHORT_AWAKENING" to "Короткое пробуждение", "OUT_OF_BED" to "Вне постели")).map { (key, label) ->
    MetricDefinition(MetricId("google-health.sleep.stage.$key"), label, UnitCode("s"), ValueKind.SCALAR)
} + activityDefinitions + zoneDefinitions

data class HealthNormalizedPage(
    val page: ResearchPage,
    val exercises: List<TrainingSummary>,
    val count: Int,
    val malformed: Int,
    val seenDates: Set<LocalDate>,
    val nextToken: String?,
)

class GoogleHealthAdapter : SourceAdapter {
    override val descriptor = AdapterDescriptor(GOOGLE_HEALTH, "Google Health · Fitbit", healthMetrics)
    override fun devices(connection: Connection): List<Device> = emptyList()
    // Requests require a selected calendar window and an account-checked credential provider.
    override suspend fun read(connection: Connection, cursor: String?): PageResult = PageResult.Failed(SourceFailure.Unsupported)

    fun normalize(window: HealthWindow, response: JSONObject, namespace: String): HealthNormalizedPage {
        val rollup = window.resource.time == HealthTime.ROLLUP
        val listKey = if (rollup) "rollupDataPoints" else "dataPoints"
        val payload = response.optJSONArray(listKey)
        if ((response.has(listKey) && payload == null) || (payload?.length() ?: 0) > 4000) throw HealthFailure(422)
        val token = response.text("nextPageToken")?.takeIf(String::isNotBlank)
        if ((response.has("nextPageToken") && response.opt("nextPageToken") !is String) || (token?.length ?: 0) > 8192) {
            throw HealthFailure(422)
        }
        val points = response.objects(listKey).map { point ->
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
            archiveObject(if (rollup) "DailyRollupDataPoint" else "DataPoint", point, namespace)
        }
        return normalizeClean(window, points, token, (payload?.length() ?: 0) - points.size)
    }

    fun replay(original: Original): HealthNormalizedPage {
        require(original.mediaType == HEALTH_ARCHIVE_MEDIA)
        val envelope = JSONObject(original.bytes.decodeToString())
        require(envelope.getInt("format") == HEALTH_ARCHIVE_VERSION)
        val resource = HealthResource.valueOf(envelope.getString("resource"))
        val window = HealthWindow(resource, LocalDate.parse(envelope.getString("first")), LocalDate.parse(envelope.getString("endExclusive")))
        val replay = normalizeClean(window, envelope.objects("points"), null, 0)
        return replay.copy(page = replay.page.copy(originals = listOf(original.copy(key = "page"))))
    }

    private fun normalizeClean(window: HealthWindow, points: List<JSONObject>, token: String?, unreadable: Int): HealthNormalizedPage {
        val resource = window.resource
        val rollup = resource.time == HealthTime.ROLLUP
        val measurements = linkedMapOf<String, Measurement>()
        val exercises = linkedMapOf<String, TrainingSummary>()
        val seenDates = mutableSetOf<LocalDate>()
        var malformed = unreadable
        val envelope = JSONObject().put("format", HEALTH_ARCHIVE_VERSION).put("normalizer", 1)
            .put("resource", resource.name).put("first", window.first.toString())
            .put("endExclusive", window.endExclusive.toString()).put("points", JSONArray(points))
        val original = Original("page", HEALTH_ARCHIVE_MEDIA, envelope.toString().encodeToByteArray())
        for (point in points) {
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
            val value = if (rollup) point else point.obj(resource.field)
            val interval = value?.observation(resource.time)
            if (value == null || interval == null) { malformed++; continue }
            val date = checkNotNull(interval.localDate)
            if (date < window.first || date >= window.endExclusive) { malformed++; continue }
            seenDates += date
            val dataSource = point.obj("dataSource")
            val device = dataSource?.obj("device")
            val recording = dataSource?.text("recordingMethod")
            val attribution = OriginAttribution(
                platform = dataSource?.text("platform"),
                manufacturer = device?.text("manufacturer"),
                model = device?.text("displayName")?.takeIf { it == "Fitbit Air" &&
                    (dataSource.text("platform") == "FITBIT" || device.text("manufacturer")?.contains("Fitbit", true) == true) },
                recordingMethod = recording,
                family = if (rollup) "google-wearables" else null,
                sourceRecord = point.text("name"),
                created = value.instant("createTime"),
                updated = value.instant("updateTime"),
                originalRecordHash = healthHash(point.toString()),
                classification = when (resource) {
                    HealthResource.SLEEP -> value.text("type")
                    HealthResource.ACTIVITY_LEVEL -> value.text("activityLevelType")
                    HealthResource.ZONE_MINUTES -> value.text("heartRateZone")
                    else -> null
                },
            )
            val provenance = Provenance(null, dataSource?.obj("application")?.text("packageName"), null,
                Method(recording?.lowercase(Locale.ROOT) ?: if (rollup) "google_rollup" else "unknown"), attribution)
            fun record(metric: MetricDefinition, amount: Double, time: ObservedInterval, suffix: String = "",
                       method: Method? = null) {
                val identity = point.text("name") ?: healthHash("$resource/${interval.start}/${interval.endExclusive}/$dataSource/${attribution.classification}")
                val recordId = "google/" + healthHash("$identity/${metric.id.value}/$suffix")
                if (!amount.isFinite()) return
                val series = metric.kind == ValueKind.SERIES
                measurements[recordId] = Measurement(recordId, 1, metric.id, metric.canonicalUnit, time,
                    provenance.copy(method = method ?: provenance.method), amount.takeUnless { series },
                    if (series) listOf(Sample(time.start, amount)) else emptyList(), original.key)
            }
            for (field in fields[resource].orEmpty()) {
                value.numberAt(field.key)?.let { record(resource.metric(field), it * field.factor, interval, method = field.method) }
            }
            if (resource == HealthResource.SLEEP) {
                for ((key, special) in listOf("stages" to null, "shortAwakenings" to "SHORT_AWAKENING", "outOfBedSegments" to "OUT_OF_BED")) {
                    for (stage in value.objects(key)) {
                        val code = special ?: stage.text("type") ?: continue
                        val metric = healthMetrics.find { it.id.value == "google-health.sleep.stage.$code" } ?: continue
                        val whenStage = stage.interval(date) ?: continue
                        val end = checkNotNull(whenStage.endExclusive)
                        record(metric, Duration.between(whenStage.start, end).toMillis() / 1000.0, whenStage, "${whenStage.start}/$key")
                    }
                }
            }
            if (resource == HealthResource.ACTIVE_MINUTES) {
                for (entry in value.objects("activeMinutesByActivityLevel")) {
                    val code = entry.text("activityLevel") ?: continue
                    entry.number("activeMinutes")?.let { record(activityLevelMetric(code), it, interval, code) }
                }
            }
            if (resource == HealthResource.ACTIVITY_LEVEL) {
                val code = value.text("activityLevelType") ?: "ACTIVITY_LEVEL_TYPE_UNSPECIFIED"
                record(resource.coverageMetric(), Duration.between(interval.start, checkNotNull(interval.endExclusive)).toMillis() / 1000.0,
                    interval, code)
            }
            if (resource == HealthResource.ZONES) {
                for (entry in value.objects("heartRateZones")) {
                    val code = entry.text("heartRateZoneType") ?: continue
                    entry.number("minBeatsPerMinute")?.let { record(zoneMetric(code, "min"), it, interval, code) }
                    entry.number("maxBeatsPerMinute")?.let { record(zoneMetric(code, "max"), it, interval, code) }
                }
            }
            if (resource == HealthResource.SEDENTARY) {
                record(resource.coverageMetric(), Duration.between(interval.start, checkNotNull(interval.endExclusive)).toMillis() / 1000.0, interval)
            }
            if (resource == HealthResource.EXERCISE) {
                val summary = googleExercise(point, value, interval, attribution)
                exercises[summary.id] = summary
            }
        }
        return HealthNormalizedPage(ResearchPage(measurements.values.toList(), listOf(original), emptyMap(), null,
            retainOriginals = true, assignLocalRevisions = true), exercises.values.toList(), points.size, malformed, seenDates, token)
    }
}

private fun JSONObject.numberAt(path: String): Double? {
    val split = path.indexOf('.')
    return if (split < 0) number(path) else obj(path.take(split))?.number(path.drop(split + 1))
}

internal fun JSONObject.date(): LocalDate? = runCatching { LocalDate.of(getInt("year"), getInt("month"), getInt("day")) }.getOrNull()
internal fun JSONObject.offset(key: String): ZoneOffset? = text(key)?.removeSuffix("s")?.toDoubleOrNull()
    ?.takeIf { it % 1.0 == 0.0 && it in -64800.0..64800.0 }?.let { ZoneOffset.ofTotalSeconds(it.toInt()) }

private fun JSONObject.observation(time: HealthTime): ObservedInterval? = when (time) {
    HealthTime.DAILY, HealthTime.ROLLUP -> {
        val day = (obj("date") ?: obj("civilStartTime")?.obj("date"))?.date()
        // The data model requires an instant for indexing civil days. No source offset is inferred.
        day?.let { ObservedInterval(it.atStartOfDay().toInstant(ZoneOffset.UTC), localDate = it) }
    }
    HealthTime.SAMPLE -> obj("sampleTime")?.let { t ->
        val whenSample = t.instant("physicalTime") ?: return null
        val offset = t.offset("utcOffset")
        val date = t.obj("civilTime")?.obj("date")?.date() ?: whenSample.atOffset(offset ?: ZoneOffset.UTC).toLocalDate()
        ObservedInterval(whenSample, startOffset = offset, localDate = date)
    }
    else -> obj("interval")?.interval(useEnd = time == HealthTime.SLEEP)
}

private fun JSONObject.interval(parentDate: LocalDate? = null, useEnd: Boolean = false): ObservedInterval? {
    val start = instant("startTime") ?: return null
    val end = instant("endTime")?.takeIf { it > start } ?: return null
    val startOffset = offset("startUtcOffset")
    val endOffset = offset("endUtcOffset")
    val date = parentDate ?: (if (useEnd) obj("civilEndTime") else obj("civilStartTime"))?.obj("date")?.date()
        ?: if (useEnd) end.atOffset(endOffset ?: ZoneOffset.UTC).toLocalDate() else start.atOffset(startOffset ?: ZoneOffset.UTC).toLocalDate()
    return ObservedInterval(start, end, startOffset, endOffset, date)
}

private fun googleExercise(point: JSONObject, value: JSONObject, interval: ObservedInterval,
                           origin: OriginAttribution): TrainingSummary {
    val end = checkNotNull(interval.endExclusive)
    val metrics = value.obj("metricsSummary")
    val values = buildList {
        fun value(key: String, raw: Double?, unit: String, method: TrainingMethod = TrainingMethod.RECORDED) {
            raw?.let { add(TrainingValue(key, it, unit, method)) }
        }
        value("elapsed_time", Duration.between(interval.start, end).toMillis() / 1000.0, "s")
        value("moving_time", value.text("activeDuration")?.removeSuffix("s")?.toDoubleOrNull(), "s")
        value("heart_rate_avg", metrics?.number("averageHeartRateBeatsPerMinute"), "bpm")
        value("distance", metrics?.number("distanceMillimeters")?.div(1000), "m")
        value("speed_avg", metrics?.number("averageSpeedMillimetersPerSecond")?.div(1000), "m/s")
        value("pace_avg", metrics?.number("averagePaceSecondsPerMeter")?.times(1000), "s/km")
        value("energy", metrics?.number("caloriesKcal"), "kcal", TrainingMethod.DEVICE_ESTIMATE)
        value("steps", metrics?.number("steps"), "count")
        value("active_zone_minutes", metrics?.number("activeZoneMinutes"), "min", TrainingMethod.DEVICE_ESTIMATE)
        value("run_vo2_max", metrics?.number("runVo2Max"), "ml/kg/min", TrainingMethod.DEVICE_ESTIMATE)
        for (zone in listOf("light", "moderate", "vigorous", "peak")) {
            val duration = metrics?.obj("heartRateZoneDurations")?.text("${zone}Time")?.removeSuffix("s")?.toDoubleOrNull()
            value("google_zone_$zone", duration, "s", TrainingMethod.DEVICE_ESTIMATE)
        }
    }
    fun time(instant: Instant, offset: ZoneOffset?) = TrainingTime(instant, offset?.let { instant.atOffset(it).toLocalDateTime() }, offset)
    val type = when (val exercise = value.text("exerciseType")) {
        "RUNNING", "TREADMILL", "TRACK_RUN", "INDOOR_RUN" -> "running"
        "WALKING", "TREADMILL_WALK" -> "walking"
        "BIKING" -> "cycling"
        "STRENGTH_TRAINING" -> "strength"
        null -> null
        else -> exercise.lowercase(Locale.ROOT)
    }
    val events = value.objects("exerciseEvents").mapNotNull { event ->
        val instant = event.instant("eventTime") ?: return@mapNotNull null
        TrainingSegment("google_exercise_event", null, instant, event.text("exerciseEventType"), emptyList(),
            messageTimestamp = instant, endBasis = TrainingTimeBasis.MESSAGE_TIMESTAMP)
    }
    val document = TrainingDocument(type, time(interval.start, interval.startOffset), time(end, interval.endOffset),
        values = values, segments = events, sourceAttribution = origin)
    val id = point.text("name") ?: healthHash("exercise/${interval.start}/${point.obj("dataSource")}")
    val archive = JSONObject().put("format", HEALTH_ARCHIVE_VERSION).put("normalizer", 1).put("point", point)
    return TrainingSummary(id, document, TrainingProviderRecord(document,
        Original(id, HEALTH_ARCHIVE_MEDIA, archive.toString().encodeToByteArray()), "google-health-exercise/1"))
}
