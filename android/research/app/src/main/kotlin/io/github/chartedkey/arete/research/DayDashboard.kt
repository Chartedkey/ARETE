package io.github.chartedkey.arete.research

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import io.github.chartedkey.arete.research.connectors.garmin.GARMIN_PROVIDER
import io.github.chartedkey.arete.research.connectors.googlehealth.GOOGLE_HEALTH
import io.github.chartedkey.arete.research.core.*
import io.github.chartedkey.arete.research.data.ComparisonPoint
import kotlinx.coroutines.CancellationException
import java.text.NumberFormat
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

internal enum class DailyMeasure(val title: String, val unit: String, val garmin: String?, val google: String?) {
    SLEEP("Сон · по дате пробуждения", "s", "garmin.sleep", "google-health.sleep.summary.minutesAsleep"),
    REST("Пульс покоя", "bpm", "garmin.resting_hr", "google-health.daily-resting-heart-rate.beatsPerMinute"),
    AWAKE("Бодрствование в окне сна", "s", "garmin.awake", "google-health.sleep.summary.minutesAwake"),
    BREATHING("Дыхание во сне", "breaths/min", "garmin.sleep_respiration",
        "google-health.respiratory-rate-sleep-summary.fullSleepStats.breathsPerMinute"),
    OXYGEN("Средняя SpO₂", "%", "garmin.spo2_average", "google-health.daily-oxygen-saturation.averagePercentage"),
    ENERGY("Общие энергозатраты", "kcal", "garmin.total_calories", "google-health.total-calories.totalCalories.kcalSum"),
    GARMIN_HRV("HRV · ночная оценка Garmin", "ms", "garmin.night_hrv", null),
    RMSSD("HRV · суточная RMSSD", "ms", null, "google-health.daily-heart-rate-variability.averageHeartRateVariabilityMilliseconds");

    fun field(provider: ProviderId) = when (provider) {
        GARMIN_PROVIDER -> garmin
        GOOGLE_HEALTH -> google
        else -> null
    }

    fun values(points: List<ComparisonPoint>, provider: ProviderId): List<Double> = points.mapNotNull {
        if (it.metricId == field(provider) && it.unit == unit && it.value.isFinite() &&
            (this != RMSSD || it.method == Method.RMSSD.value)) it.value else null
    }

    fun format(value: Double): String {
        if (unit == "s") return formatMeasurement(value, UnitCode(unit))
        val number = NumberFormat.getNumberInstance().apply { maximumFractionDigits = 1 }
        return "${number.format(value)} ${displayUnit(UnitCode(unit))}"
    }
}

internal val comparisonFields = DailyMeasure.entries.flatMap { listOfNotNull(it.garmin, it.google) }
private val shortDay = DateTimeFormatter.ofPattern("dd.MM")

private data class Series(val connection: Connection, val color: Color, val values: List<List<Double>>,
                          val coverage: DailyCoverage?)

@Composable
internal fun DayDashboard(model: ResearchScreenModel, connections: List<Connection>, dark: Boolean,
                          compact: Boolean, open: () -> Unit) {
    val activity by model.auto.activity.collectAsState()
    val today = LocalDate.now()
    var endDay by rememberSaveable { mutableStateOf<String?>(null) }
    val end = endDay?.let(LocalDate::parse) ?: today
    var length by rememberSaveable { mutableIntStateOf(if (compact) 1 else 7) }
    val first = end.minusDays(length - 1L)
    val dates = remember(end, length) { List(length) { first.plusDays(it.toLong()) } }
    var index by rememberSaveable(end, length) { mutableIntStateOf(length - 1) }
    val day = dates[index.coerceIn(dates.indices)]
    val sources = model.state.catalog.sources.filterNot { it.synthetic }.associateBy { it.connectionId }
    val available = connections.filter { it.id in sources }.sortedBy { it.brand() }
    var hidden by rememberSaveable {
        val archived = if (available.any { it.state != ConnectionState.DISCONNECTED })
            available.filter { it.state == ConnectionState.DISCONNECTED }.map { it.id.value } else emptyList()
        mutableStateOf(archived)
    }
    val visible = available.filter {
        if (compact) it.state != ConnectionState.DISCONNECTED else it.id.value !in hidden
    }
    val select: (LocalDate) -> Unit = { endDay = it.takeUnless { d -> d == today }?.toString() }
    if (!compact) {
        DateFilter(end, select)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (n in listOf(7, 14, 30, 90)) FilterChip(length == n, { length = n }, { Text("$n дн.") })
            if (end != today) TextButton(onClick = { select(today) }) { Text("Сегодня") }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (item in available) {
                val id = item.id.value
                FilterChip(id !in hidden, { hidden = if (id in hidden) hidden - id else hidden + id },
                    { Text(item.label + if (item.state == ConnectionState.DISCONNECTED) " · архив" else "") })
            }
        }
    }
    if (visible.isEmpty()) {
        Text("Выберите источник для сравнения")
        return
    }
    var reload by remember { mutableIntStateOf(0) }
    val busy = model.state.busy
    val data = key(first, end, activity.revision, busy, reload) {
        produceState<Result<List<ComparisonPoint>>?>(null) {
            value = try {
                Result.success(model.compare(first, end))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Result.failure(e)
            }
        }.value
    }
    val points = data?.getOrNull()
    if (points == null) {
        if (data == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        else TextButton(onClick = { reload++ }) { Text("Не удалось прочитать сводку · повторить") }
        return
    }
    val grouped = remember(points) { points.groupBy { it.sourceId to it.localDate } }
    val coverage = key(day, visible, activity.revision, busy) {
        produceState<Map<ConnectionId, Map<MetricId, DailyCoverage>>>(emptyMap()) {
            value = try {
                visible.associate { it.id to model.dayCoverage(sources.getValue(it.id).id, day).associateBy { row -> row.metricId } }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) { emptyMap() }
        }.value
    }
    if (compact) {
        Text("Сегодня · ${shortDay.format(day)}", style = MaterialTheme.typography.titleLarge)
    } else {
        Text("Значения за ${shortDay.format(day)}", style = MaterialTheme.typography.titleMedium)
        Text("Коснитесь графика, чтобы выбрать день. Круги — Garmin, квадраты — Google Health. Пропуски и несколько записей за день не соединяем.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (day == today) Text("Текущий день · предварительно", style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary)
    Spacer(Modifier.height(8.dp))
    for (metric in if (compact) DailyMeasure.entries.take(2) else DailyMeasure.entries) {
        val series = visible.mapNotNull { item ->
            val field = metric.field(item.provider) ?: return@mapNotNull null
            val source = sources.getValue(item.id).id.value
            Series(item, item.tint(dark), dates.map {
                metric.values(grouped[source to it.toString()].orEmpty(), item.provider)
            }, coverage[item.id]?.get(MetricId(field)))
        }
        if (series.isEmpty()) continue
        Panel {
            Text(metric.title + if (compact) "" else " · ${shortDay.format(day)}", style = MaterialTheme.typography.titleMedium)
            for (line in series) {
                val entries = line.values[dates.indexOf(day)]
                val status = line.coverage
                HorizontalDivider(Modifier.padding(vertical = 3.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val label = if (available.count { it.provider == line.connection.provider } == 1)
                        line.connection.brand() else line.connection.label
                    Text(label, Modifier.weight(1f), color = line.color, style = MaterialTheme.typography.labelLarge)
                    if (entries.isNotEmpty()) Column(horizontalAlignment = Alignment.End) {
                        for (v in entries.take(3)) Text(metric.format(v), style = MaterialTheme.typography.titleLarge)
                        if (entries.size > 3) Text("Всего записей · ${entries.size}")
                    } else Text("—", style = MaterialTheme.typography.titleLarge)
                }
                if (entries.isEmpty() || status != null && (status.status != Availability.AVAILABLE || status.provisional && day != today)) {
                    Text(if (status == null || status.status == Availability.AVAILABLE && entries.isEmpty()) "Нет сводки"
                        else coverageStatusLabels(status).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (!compact) Text("Дней с данными · ${line.values.count { it.isNotEmpty() }} из $length",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (!compact) Trend(series, dates, dates.indexOf(day), metric) { index = it }
        }
        Spacer(Modifier.height(10.dp))
    }
    if (compact) TextButton(onClick = open) { Text("Сравнить за период →") }
    else Text("Источники могут использовать разные окна и методы. HRV Garmin и RMSSD показаны отдельно. Несколько эпизодов сна не суммируются.",
        style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun Trend(lines: List<Series>, days: List<LocalDate>, index: Int, metric: DailyMeasure, select: (Int) -> Unit) {
    val values = lines.flatMap { line -> line.values.mapNotNull { it.singleOrNull() } }
    if (values.isEmpty()) return
    val low = values.min()
    val high = values.max()
    val grid = MaterialTheme.colorScheme.outlineVariant
    val cursor = MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(Modifier.fillMaxWidth().height(100.dp).padding(6.dp).pointerInput(days) {
        detectTapGestures { select((it.x / size.width * days.lastIndex).roundToInt().coerceIn(days.indices)) }
    }) {
        fun x(i: Int) = size.width * i / days.lastIndex
        fun y(v: Double) = if (high == low) size.height / 2 else size.height * ((high - v) / (high - low)).toFloat()
        for (row in 0..2) {
            val at = size.height * row / 2
            drawLine(grid, Offset(0f, at), Offset(size.width, at), 1.dp.toPx())
        }
        drawLine(cursor, Offset(x(index), 0f), Offset(x(index), size.height), 1.dp.toPx())
        for (line in lines) {
            var previous: Offset? = null
            for ((i, samples) in line.values.withIndex()) {
                val point = samples.singleOrNull()?.let { Offset(x(i), y(it)) }
                if (point != null) {
                    previous?.let { drawLine(line.color, it, point, 2.dp.toPx()) }
                    val r = (if (i == index) 4.dp else 2.5.dp).toPx()
                    if (line.connection.provider == GARMIN_PROVIDER) drawCircle(line.color, r, point)
                    else drawRect(line.color, point - Offset(r, r), Size(r * 2, r * 2))
                }
                previous = point
            }
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(shortDay.format(days.first()), style = MaterialTheme.typography.labelSmall)
        Text(metric.format(low) + " – " + metric.format(high), style = MaterialTheme.typography.labelSmall)
        Text(shortDay.format(days.last()), style = MaterialTheme.typography.labelSmall)
    }
}
