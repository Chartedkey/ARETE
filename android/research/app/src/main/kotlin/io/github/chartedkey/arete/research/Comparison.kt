package io.github.chartedkey.arete.research

import io.github.chartedkey.arete.research.connectors.garmin.GARMIN_PROVIDER
import io.github.chartedkey.arete.research.connectors.googlehealth.GOOGLE_HEALTH
import io.github.chartedkey.arete.research.core.*
import io.github.chartedkey.arete.research.data.ComparisonPoint
import java.text.NumberFormat
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

internal enum class Section(val title: String) {
    SLEEP("Сон"), HEART("Сердце"), RESP("Дыхание"), ACTIVITY("Активность"), RECOVERY("Восстановление"), FOOD("Питание и вода")
}

internal enum class DailyMeasure(val title: String, val unit: String, val garmin: String?, val google: String?,
                                val section: Section, val note: String = "") {
    SLEEP("Сон", "s", "garmin.sleep", "google-health.sleep.summary.minutesAsleep", Section.SLEEP,
        "По дате пробуждения. Несколько эпизодов показываем отдельно."),
    DEEP("Глубокий", "s", "garmin.deep_sleep", "google-health.sleep.stage.DEEP", Section.SLEEP),
    LIGHT("Лёгкий", "s", "garmin.light_sleep", "google-health.sleep.stage.LIGHT", Section.SLEEP),
    REM("REM", "s", "garmin.rem_sleep", "google-health.sleep.stage.REM", Section.SLEEP),
    AWAKE("Бодрствование", "s", "garmin.awake", "google-health.sleep.summary.minutesAwake", Section.SLEEP,
        "Сводка внутри эпизода сна. Короткие пробуждения повторно не прибавляем."),
    REST("Пульс покоя", "bpm", "garmin.resting_hr", "google-health.daily-resting-heart-rate.beatsPerMinute",
        Section.HEART, "Производители используют разные периоды покоя и алгоритмы."),
    NON_REM("Пульс NREM", "bpm", null, "google-health.daily-heart-rate-variability.nonRemHeartRateBeatsPerMinute", Section.HEART),
    GARMIN_HRV("HRV Garmin", "ms", "garmin.night_hrv", null, Section.HEART, "Ночная оценка Garmin. Метод производителя."),
    RMSSD("RMSSD", "ms", null, "google-health.daily-heart-rate-variability.averageHeartRateVariabilityMilliseconds",
        Section.HEART, "Суточная оценка RMSSD. SDNN и оценки с неизвестным методом исключены."),
    DEEP_RMSSD("RMSSD · глубокий сон", "ms", null,
        "google-health.daily-heart-rate-variability.deepSleepRootMeanSquareOfSuccessiveDifferencesMilliseconds", Section.HEART),
    BREATHING("Дыхание во сне", "breaths/min", "garmin.sleep_respiration",
        "google-health.respiratory-rate-sleep-summary.fullSleepStats.breathsPerMinute", Section.RESP),
    RESP_DAY("Дыхание · сутки", "breaths/min", "garmin.respiration", "google-health.daily-respiratory-rate.breathsPerMinute", Section.RESP),
    OXYGEN("Средняя SpO₂", "%", "garmin.spo2_average", "google-health.daily-oxygen-saturation.averagePercentage",
        Section.RESP, "Сводки могут охватывать разные части суток. HealthKit не относится к Fitbit."),
    MIN_OXYGEN("Минимум SpO₂", "%", "garmin.spo2_min", null, Section.RESP),
    STEPS("Шаги", "count", "garmin.steps", "google-health.steps.count", Section.ACTIVITY),
    ACTIVE("Активная энергия", "kcal", "garmin.active_calories", "google-health.active-energy-burned.kcal", Section.ACTIVITY),
    ENERGY("Общая энергия", "kcal", "garmin.total_calories", "google-health.total-calories.totalCalories.kcalSum",
        Section.ACTIVITY, "Сводка Google Wearables может не указывать устройство."),
    VO2("VO₂max", "ml/kg/min", null, "google-health.daily-vo2-max.vo2Max", Section.ACTIVITY),
    STRESS("Стресс Garmin", "score", "garmin.stress", null, Section.RECOVERY),
    BATTERY("Body Battery · макс.", "score", "garmin.battery_max", null, Section.RECOVERY),
    TEMPERATURE("Кожа · ночь", "°C", null, "google-health.daily-sleep-temperature-derivations.nightlyTemperatureCelsius", Section.RECOVERY),
    BASELINE("Кожа · базовая", "°C", null, "google-health.daily-sleep-temperature-derivations.baselineTemperatureCelsius", Section.RECOVERY),
    WRIST("Запястье · ночь", "°C", null, null, Section.RECOVERY),
    SDNN("HRV · SDNN", "ms", null, null, Section.HEART, "Среднее измерений HRV Apple Health за день. Отдельно от RMSSD."),
    DRINKS("Напитки · Waterllama", "mL", null, null, Section.FOOD),
    FOOD_WATER("Вода в продуктах", "mL", null, null, Section.FOOD),
    UNKNOWN_WATER("Вода · прочее", "mL", null, null, Section.FOOD),
    FOOD_ENERGY("Энергия пищи", "kcal", null, null, Section.FOOD),
    PROTEIN("Белки", "g", null, null, Section.FOOD),
    FAT("Жиры", "g", null, null, Section.FOOD),
    CARBS("Углеводы", "g", null, null, Section.FOOD);

    val stage get() = this == DEEP || this == LIGHT || this == REM
    val intervals get() = this == STEPS || this == ACTIVE
    fun field(provider: ProviderId) = when (provider) {
        GARMIN_PROVIDER -> garmin
        GOOGLE_HEALTH -> google
        APPLE -> appleKey
        else -> null
    }

    fun values(points: List<ComparisonPoint>, provider: ProviderId) = points.mapNotNull {
        if (it.metricId == field(provider) && it.unit == unit && it.value.isFinite() &&
            (this != RMSSD && this != DEEP_RMSSD || it.method == Method.RMSSD.value)) it.value else null
    }

    fun format(value: Double): String {
        if (unit == "s") return formatMeasurement(value, UnitCode(unit))
        val number = NumberFormat.getNumberInstance().apply { maximumFractionDigits = 1 }
        return number.format(value) + when (unit) {
            "count" -> ""
            "ml/kg/min" -> " мл/кг/мин"
            else -> " " + displayUnit(UnitCode(unit))
        }
    }
}

internal val comparisonFields = DailyMeasure.entries.flatMap { listOfNotNull(it.garmin, it.google) }
internal val defaultPins = setOf(DailyMeasure.SLEEP, DailyMeasure.REST)
internal fun pins(saved: String?) = saved?.split(',')?.mapNotNull { name ->
    DailyMeasure.entries.find { it.name == name }
}?.toSet() ?: defaultPins

internal data class Reading(
    val values: List<Double> = emptyList(), val origin: String = "", val warning: String? = null,
    val excluded: Int = 0, val coverage: DailyCoverage? = null,
    val otherSummaries: Map<String, List<Double>> = emptyMap(),
) {
    val eligible get() = warning == null && (coverage == null ||
        coverage.status == Availability.AVAILABLE && !coverage.provisional)
}

internal fun List<ComparisonPoint>.validIntervals(): Boolean {
    var previous: Instant? = null
    for (p in sortedBy { it.start }) {
        val start = p.start ?: return false
        val end = p.end ?: return false
        if (start >= end || previous?.let { it > start } == true || p.value < 0 || !p.value.isFinite()) return false
        previous = end
    }
    return true
}

internal val stageFields = listOf("DEEP", "LIGHT", "REM", "AWAKE", "ASLEEP", "RESTLESS").map { "google-health.sleep.stage.$it" }
internal fun ComparisonPoint.sleepBounds() = start != null && end != null && start!! < end &&
    Duration.between(start, end) <= Duration.ofHours(24)

internal fun DailyMeasure.reading(provider: ProviderId, points: Map<String, List<ComparisonPoint>>, coverage: DailyCoverage?): Reading {
    val rows = points[field(provider)].orEmpty()
    if (provider == GARMIN_PROVIDER) return Reading(values(rows, provider), "Garmin", coverage = coverage)
    val fit = rows.filter { it.platform == "FITBIT" }
    val rollup = this == DailyMeasure.ENERGY && rows.all { it.platform == null }
    val use = if (rollup) rows else fit
    val others = if (rollup || stage || intervals) emptyMap() else rows.filter { it.platform != "FITBIT" }
        .groupBy {
            when (it.platform) {
                "HEALTH_KIT" -> "HealthKit"
                "HEALTH_CONNECT" -> "Health Connect"
                else -> "Платформа не подтверждена"
            }
        }.mapValues { values(it.value, provider) }.filterValues { it.isNotEmpty() }
    val base = Reading(origin = if (rollup) "Google Wearables" else "Fitbit",
        coverage = coverage, excluded = rows.size - use.size, otherSummaries = others)
    if (use.isEmpty()) return base
    val raw = values(use, provider)
    if (raw.size != use.size) return base.copy(warning = "Другие единицы или метод")
    if (!stage && !intervals) return base.copy(values = raw)
    if (!use.validIntervals()) return base.copy(warning = "Перекрытие или неверные интервалы")
    if (stage) {
        val sleep = points[DailyMeasure.SLEEP.google].orEmpty().filter { it.platform == "FITBIT" }.singleOrNull()
        val stages = stageFields.flatMap { points[it].orEmpty() }.filter { it.platform == "FITBIT" }
        if (sleep == null || !sleep.sleepBounds() || !stages.validIntervals() ||
            stages.any { it.start!! < sleep.start || it.end!! > sleep.end || it.unit != "s" ||
                kotlin.math.abs(Duration.between(it.start, it.end).toMillis() / 1000.0 - it.value) > .001 })
            return base.copy(warning = "Нет однозначной разметки эпизода")
    }
    return base.copy(values = listOf(raw.sum()))
}

/** Same dates for every participating source. Never convert a missing value to a zero. */
internal fun sharedDays(lines: List<List<Reading>>, dates: List<LocalDate>, today: LocalDate): List<Int> =
    dates.indices.filter { i -> dates[i] < today && lines.isNotEmpty() &&
        lines.all { line -> line[i].eligible && line[i].values.size == 1 } }

internal data class SleepSpan(val start: Instant, val end: Instant)
internal fun overlap(spans: List<SleepSpan>): SleepSpan? {
    if (spans.isEmpty()) return null
    val start = spans.maxOf { it.start }
    val end = spans.minOf { it.end }
    return if (start < end) SleepSpan(start, end) else null
}

internal class PulseBins(private val span: SleepSpan) {
    private val slots = Duration.between(span.start, span.end).toMinutes().toInt() / 5
    private val sums = DoubleArray(slots)
    private val counts = IntArray(slots)
    fun add(time: Instant, bpm: Double) {
        if (time < span.start || time >= span.end || bpm !in 1.0..300.0) return
        val slot = Duration.between(span.start, time).toMinutes().toInt() / 5
        if (slot < slots) {
            sums[slot] += bpm
            counts[slot]++
        }
    }
    fun averages() = counts.indices.map { if (counts[it] > 0) sums[it] / counts[it] else null }
}
