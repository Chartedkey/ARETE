package io.github.chartedkey.arete.research

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.chartedkey.arete.research.core.*
import io.github.chartedkey.arete.research.data.MeasurementDay
import kotlinx.coroutines.CancellationException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.text.NumberFormat
import java.util.Locale

internal data class MeasurementDayView(
    val date: LocalDate,
    val selectDate: (LocalDate) -> Unit,
    val zone: ZoneId,
    val sources: List<Source>,
    val source: String?,
    val selectSource: (String?) -> Unit,
    val metrics: List<MetricDefinition>,
    val metric: String?,
    val selectMetric: (String?) -> Unit,
    val result: Result<MeasurementDay>?,
    val reload: () -> Unit,
)

@Composable
internal fun rememberMeasurementDay(model: ResearchScreenModel, summary: Boolean): MeasurementDayView {
    val zone = ZoneId.systemDefault()
    var dateString by rememberSaveable { mutableStateOf(LocalDate.now(zone).toString()) }
    var selectedSource by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedMetric by rememberSaveable { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    val date = LocalDate.parse(dateString)
    val state = model.state
    val sources = state.catalog.sources.filter { !summary || !it.synthetic }
    val metrics = state.catalog.metrics.filter { !summary || it.kind == ValueKind.SCALAR }
    val source = selectedSource?.takeIf { id -> sources.any { it.id.value == id } }
    val metric = selectedMetric?.takeIf { id -> metrics.any { it.id.value == id } }
    val sync by model.auto.activity.collectAsState()
    val result = key(date, zone, source, metric, sync.revision) {
        produceState<Result<MeasurementDay>?>(null, state.busy, reload) {
            value = loadMeasurements {
                model.measurementDay(date, zone, source?.let(::SourceId), metric?.let(::MetricId), summary)
            }
        }.value
    }
    return MeasurementDayView(date, { dateString = it.toString() }, zone, sources, source, { selectedSource = it },
        metrics, metric, { selectedMetric = it }, result, { reload++ })
}

private suspend fun <T> loadMeasurements(read: suspend () -> T): Result<T> = try {
    Result.success(read())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    Result.failure(failure)
}

internal fun LazyListScope.measurementDay(view: MeasurementDayView, model: ResearchScreenModel, summary: Boolean) {
    item(key = "measurement-filters") {
        Panel {
            if (summary) Text("Суточная сводка", style = MaterialTheme.typography.titleLarge)
            DateFilter(view.date, view.selectDate)
            MeasurementFilter("Источник", "Все источники", view.source,
                view.sources.map { it.id.value to it.displayLabel() }, view.selectSource)
            if (!summary) {
                MeasurementFilter("Метрика", "Все метрики", view.metric,
                    view.metrics.map { it.id.value to it.label }, view.selectMetric)
            }
        }
    }

    val result = view.result
    val day = result?.getOrNull()
    if (day == null) {
        item {
            if (result == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            else Panel {
                Text("Не удалось прочитать измерения", color = MaterialTheme.colorScheme.error)
                TextButton(onClick = view.reload) { Text("Повторить") }
            }
        }
        return
    }

    val labels = view.metrics.associate { it.id to it.label }
    val coverage = day.coverage.associate { (source, status) -> (source to status.metricId) to status }
    val displayed = day.items.map { it.source.id to it.measurement.metricId }.toSet()
    val unrepresented = coverage.filterKeys { it !in displayed }.filterValues { it.status != Availability.AVAILABLE }
    if (day.items.isEmpty()) item {
        Text(if (unrepresented.isEmpty()) {
            "За выбранный день нет сохранённых измерений с этими фильтрами."
        } else {
            "За выбранный день нет сохранённых значений. Статусы сбора указаны ниже."
        })
    }

    items(day.items, key = { "measurement/" + it.source.id.value + "/" + it.measurement.recordId }) { entry ->
        val metric = entry.measurement.metricId
        val title = labels[metric] ?: metric.value
        var showHistory by rememberSaveable { mutableStateOf(false) }
        Panel {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(entry.source.displayLabel() + if (entry.sourceIsConnected) "" else " · отключён",
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            MeasurementValues(entry.measurement, view.zone)
            val status = coverage[entry.source.id to metric]
            if (status != null) {
                CoverageStatus(status)
                if (status.status !in listOf(Availability.AVAILABLE, Availability.PARTIAL)) {
                    Text("Показано ранее сохранённое значение", style = MaterialTheme.typography.bodySmall)
                }
            }
            if (!summary) {
                Text("Ревизия ${entry.measurement.revision} · ${entry.measurement.provenance.method.value}",
                    style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { showHistory = true }) { Text("История изменений") }
            }
        }
        if (showHistory) RevisionHistory(entry, title, view.zone, model) { showHistory = false }
    }

    if (unrepresented.isNotEmpty()) item {
        Text("Статусы сбора", style = MaterialTheme.typography.titleMedium)
    }
    val sources = view.sources.associateBy { it.id }
    items(unrepresented.entries.toList(), key = { "coverage/${it.key.first.value}/${it.key.second.value}" }) { (key, status) ->
        Panel {
            Text(labels[key.second] ?: key.second.value, style = MaterialTheme.typography.titleMedium)
            sources[key.first]?.let { Text(it.displayLabel(), style = MaterialTheme.typography.bodySmall) }
            CoverageStatus(status)
        }
    }
}

private fun Source.displayLabel() = if (synthetic) "${label} · демо" else label

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DateFilter(date: LocalDate, select: (LocalDate) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    val label = date.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))
    OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) { Text("Дата · $label") }
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        TextButton(onClick = { select(date.minusDays(1)) }) { Text("Предыдущий день") }
        TextButton(onClick = { select(date.plusDays(1)) }) { Text("Следующий день") }
    }
    if (open) {
        val picker = rememberDatePickerState(initialSelectedDateMillis = date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
        DatePickerDialog(
            onDismissRequest = { open = false },
            confirmButton = {
                TextButton(onClick = {
                    picker.selectedDateMillis?.let { select(Instant.ofEpochMilli(it).atOffset(ZoneOffset.UTC).toLocalDate()) }
                    open = false
                }, enabled = picker.selectedDateMillis != null) { Text("Выбрать") }
            },
            dismissButton = { TextButton(onClick = { open = false }) { Text("Отмена") } },
        ) { DatePicker(picker) }
    }
}

@Composable
private fun MeasurementFilter(label: String, all: String, selected: String?, options: List<Pair<String, String>>,
                              select: (String?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
            Text("$label · ${options.firstOrNull { it.first == selected }?.second ?: all}")
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text(all) }, onClick = { select(null); open = false })
            for ((id, title) in options) {
                DropdownMenuItem(text = { Text(title) }, onClick = { select(id); open = false })
            }
        }
    }
}

internal fun coverageStatusLabels(coverage: DailyCoverage): List<String> = buildList {
    add(when (coverage.status) {
        Availability.AVAILABLE -> "Данные получены"
        Availability.PARTIAL -> "Данные получены частично"
        Availability.EMPTY -> "Измерения отсутствуют"
        Availability.UNSUPPORTED -> "Метрика не поддерживается"
        Availability.DENIED -> "Доступ запрещён"
        Availability.ERROR -> "Ошибка запроса"
        Availability.NOT_SYNCED -> "Ожидается синхронизация"
        Availability.NOT_REQUESTED -> "Данные ещё не запрашивались"
    })
    if (coverage.provisional) add("Предварительные данные")
}

@Composable
private fun CoverageStatus(coverage: DailyCoverage) {
    val colors = MaterialTheme.colorScheme
    for (label in coverageStatusLabels(coverage)) {
        Text(label, style = MaterialTheme.typography.labelMedium,
            color = if (coverage.status == Availability.ERROR) colors.error else colors.onSurfaceVariant)
    }
}

@Composable
private fun RevisionHistory(entry: HistoryItem, title: String, zone: ZoneId, model: ResearchScreenModel, close: () -> Unit) {
    val result by produceState<Result<List<HistoryItem>>?>(null, entry) {
        value = loadMeasurements { model.measurementRevisions(entry.source.id, entry.measurement.recordId) }
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("История изменений") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(title)
                val entries = result?.getOrNull()
                when {
                    result == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    entries == null -> Text("Не удалось прочитать историю", color = MaterialTheme.colorScheme.error)
                    entries.isEmpty() -> Text("Сохранённых ревизий нет")
                    else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(entries, key = { it.measurement.revision }) { version ->
                            val measurement = version.measurement
                            Panel {
                                val current = if (version == entries.first()) " · актуальная" else ""
                                Text("Ревизия ${measurement.revision}$current", style = MaterialTheme.typography.titleSmall)
                                val day = measurement.interval.localDate ?: measurement.interval.start.atZone(zone).toLocalDate()
                                Text("Дата измерения · $day")
                                Text("Получена · ${localTime(version.receivedAt, zone)}", style = MaterialTheme.typography.bodySmall)
                                MeasurementValues(measurement, zone)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("Закрыть") } },
    )
}

@Composable
internal fun MeasurementValues(measurement: Measurement, zone: ZoneId) {
    val unit = measurement.unit
    measurement.provenance.attribution?.let { origin ->
        Text(listOfNotNull(origin.platform ?: "Платформа неизвестна", origin.manufacturer,
            origin.model ?: "модель не подтверждена", origin.recordingMethod, origin.family,
            measurement.provenance.originApp, origin.classification).joinToString(" · "),
            style = MaterialTheme.typography.bodySmall)
        measurement.interval.endExclusive?.let { end ->
            val start = measurement.interval.start
            Text("${utcTime(start)} — ${utcTime(end)} UTC", style = MaterialTheme.typography.bodySmall)
            val from = measurement.interval.startOffset?.let { start.atOffset(it) }
            val until = measurement.interval.endOffset?.let { end.atOffset(it) }
            if (from != null && until != null) Text("$from — $until · время источника", style = MaterialTheme.typography.bodySmall)
        }
    }
    if (measurement.samples.isEmpty()) {
        Text(formatMeasurement(measurement.value, unit), style = MaterialTheme.typography.titleSmall)
        return
    }
    val samples = measurement.samples
    var page by remember(measurement.revision, samples) { mutableIntStateOf(-1) }
    val pageSize = 24
    Text("${samples.count { it.value != null }} измерений · ${displayUnit(unit)}")
    if (page == -1) {
        TextButton(onClick = { page = 0 }) { Text("Показать точки ряда") }
    } else {
        val first = page * pageSize
        val end = minOf(first + pageSize, samples.size)
        Text("Точки ${first + 1}–$end из ${samples.size} · местное время ($zone) и UTC",
            style = MaterialTheme.typography.labelMedium)
        Row {
            TextButton(onClick = { page-- }, enabled = page > 0) { Text("Предыдущие") }
            TextButton(onClick = { page++ }, enabled = end < samples.size) { Text("Следующие") }
        }
        TextButton(onClick = { page = -1 }) { Text("Свернуть ряд") }
        for (sample in samples.subList(first, end)) {
            Text("${localTime(sample.time, zone)} · ${formatMeasurement(sample.value, unit)}")
            Text("${utcTime(sample.time)} · UTC", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

internal fun localTime(time: Instant, zone: ZoneId): String =
    DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(time.atZone(zone)).replace('T', ' ')
internal fun utcTime(time: Instant): String = DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(time.atOffset(ZoneOffset.UTC))
    .replace('T', ' ')

internal fun formatMeasurement(value: Double?, unit: UnitCode): String {
    if (value == null) return "Значение отсутствует"
    if (unit.value == "s" && value >= 0) {
        val minutes = (value / 60).toLong()
        return "${minutes / 60} ч ${minutes % 60} мин"
    }
    val number = NumberFormat.getNumberInstance(Locale.getDefault()).apply { maximumFractionDigits = 12 }
    return "${number.format(value)} ${displayUnit(unit)}"
}

internal fun displayUnit(unit: UnitCode): String = when (unit.value) {
    "bpm" -> "уд/мин"
    "ms" -> "мс"
    "breaths/min" -> "дых./мин"
    "kcal" -> "ккал"
    "score" -> "балл."
    "count" -> "шт."
    else -> unit.value
}
