package io.github.chartedkey.arete.research

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.chartedkey.arete.research.connectors.garmin.GARMIN_PROVIDER
import io.github.chartedkey.arete.research.core.Connection
import io.github.chartedkey.arete.research.core.ConnectionState
import kotlinx.coroutines.CancellationException
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

private val shortDay = DateTimeFormatter.ofPattern("dd.MM")

@Composable
internal fun <T> ComparisonLoad(vararg keys: Any?, load: suspend () -> T, content: @Composable (T) -> Unit) {
    var retry by remember { mutableIntStateOf(0) }
    // A spread vararg in key(*keys, retry) compiles to a group keyed by retry alone.
    // Key the entire state by the query so a new date range cannot reuse old columns.
    val result = key(keys.toList(), retry) {
        produceState<Result<T>?>(null) {
            value = try { Result.success(load()) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { Result.failure(e) }
        }.value
    }
    when {
        result == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
        result.isFailure -> TextButton(onClick = { retry++ }) { Text("Не удалось прочитать данные · повторить") }
        else -> content(result.getOrThrow())
    }
}

@Composable
internal fun ComparisonDialog(title: String, close: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.padding(12.dp).widthIn(max = 580.dp).fillMaxWidth().heightIn(max = 760.dp),
            shape = MaterialTheme.shapes.extraLarge, tonalElevation = 4.dp) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = close) { Text("Закрыть") }
                }
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
            }
        }
    }
}

@Composable
private fun Chips(content: @Composable RowScope.() -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp), content = content)
}

@Composable
internal fun DayDashboard(model: ResearchScreenModel, connections: List<Connection>,
                          dark: Boolean, compact: Boolean, open: () -> Unit) {
    val activity by model.auto.activity.collectAsState()
    val appleRevision by model.apple.revision.collectAsState()
    val revision = Triple(activity.revision, model.state.busy, appleRevision)
    val today = LocalDate.now()
    var endDay by rememberSaveable { mutableStateOf<String?>(null) }
    val end = endDay?.let(LocalDate::parse) ?: today
    var length by rememberSaveable { mutableIntStateOf(if (compact) 1 else 7) }
    val dates = remember(end, length) { List(length) { end.minusDays(length - 1L - it) } }
    val sources = model.state.catalog.sources.filterNot { it.synthetic }.associateBy { it.connectionId } + (appleConnection.id to appleSource)
    val available = connections.filter { it.id in sources }.sortedBy { it.brand() }
    var hidden by rememberSaveable {
        mutableStateOf<List<String>>(if (available.any { it.state != ConnectionState.DISCONNECTED })
            available.filter { it.state == ConnectionState.DISCONNECTED }.map { it.id.value } else emptyList())
    }
    val visible = available.filter {
        if (compact) it.state != ConnectionState.DISCONNECTED else it.id.value !in hidden
    }.map { item ->
        ComparisonSource(item, sources.getValue(item.id).id,
            if (available.count { it.provider == item.provider } > 1) item.label else item.brand())
    }
    var category by rememberSaveable { mutableStateOf("Все") }
    var selected by rememberSaveable { mutableStateOf<DailyMeasure?>(null) }
    var night by rememberSaveable { mutableStateOf(false) }
    if (compact) {
        Text("Сегодня · ${shortDay.format(end)}", style = MaterialTheme.typography.titleLarge)
    } else {
        DateFilter(end) { endDay = it.takeUnless { d -> d == today }?.toString() }
        Chips {
            for (n in listOf(7, 14, 30, 90)) FilterChip(length == n, { length = n }, { Text("$n дн.") })
            if (end != today) TextButton(onClick = { endDay = null }) { Text("Сегодня") }
        }
        Chips {
            for (item in available) {
                val id = item.id.value
                FilterChip(id !in hidden, { hidden = if (id in hidden) hidden - id else hidden + id },
                    { Text(item.label + if (item.state == ConnectionState.DISCONNECTED) " · архив" else "") })
            }
        }
        Chips {
            for (name in listOf("Все", "★ Избранное") + Section.entries.map { it.title }) {
                FilterChip(category == name, { category = name }, { Text(name) })
            }
        }
    }
    if (visible.isEmpty()) {
        Text("Выберите источник для сравнения")
        return
    }
    if (end == today) Text("Текущий день · предварительно", style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary)
    val wanted = DailyMeasure.entries.filter { measure ->
        when {
            compact || category == "★ Избранное" -> measure in model.pinned
            else -> category == "Все" || category == measure.section.title
        } && visible.any { measure.field(it.connection.provider) != null }
    }.toSet()
    if (wanted.isEmpty()) Text("Нет строк для этих источников. В «Сравнении» откройте показатель и добавьте его в избранное.")
    else ComparisonLoad(visible, dates, revision, wanted, load = {
        model.comparison.load(visible, dates, wanted)
    }) { columns ->
        if (!compact && DailyMeasure.SLEEP in wanted) {
            val common = dates.indices.count { i -> columns.all { it.cells.getValue(DailyMeasure.SLEEP)[i].values.isNotEmpty() } }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Сон · все источники", style = MaterialTheme.typography.labelMedium)
                    Text("Дней с данными · $common из $length", style = MaterialTheme.typography.bodySmall)
                }
                TextButton(onClick = { night = true }) { Text("Ночь и пульс") }
            }
            if (night) ComparisonDialog("Ночь · ${shortDay.format(end)}", { night = false }) {
                NightDetail(columns, model.comparison, dark, revision)
            }
        }
        if (!compact) Text("Строка → график и избранное", style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(6.dp))
        for ((group, measures) in wanted.groupBy { if (compact) null else it.section }) {
            Panel {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val width = maxOf(maxWidth, 106.dp + 91.dp * columns.size)
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        Column(Modifier.width(width)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(group?.title ?: "Избранное", Modifier.weight(1.2f), style = MaterialTheme.typography.labelLarge)
                                for (column in columns) Text(column.source.name, Modifier.weight(1f),
                                    textAlign = TextAlign.End, color = column.source.connection.tint(dark),
                                    style = MaterialTheme.typography.labelMedium)
                            }
                            for (metric in measures) {
                                HorizontalDivider(Modifier.padding(top = 5.dp))
                                Row(Modifier.fillMaxWidth().clickable { selected = metric }.heightIn(min = 52.dp)
                                    .padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text(metric.title + if (!compact && metric in model.pinned) " ★" else "",
                                        Modifier.weight(1.2f), style = MaterialTheme.typography.bodyMedium)
                                    for (column in columns) {
                                        val cell = column.cells[metric]?.last()
                                        Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
                                            Text(when (cell?.values?.size) {
                                                null, 0 -> "—"
                                                1 -> metric.format(cell.values.single())
                                                else -> "${cell.values.size} зап."
                                            }, style = MaterialTheme.typography.titleSmall, textAlign = TextAlign.End)
                                            val flag = when {
                                                cell == null -> null
                                                cell.warning != null -> "Проверить"
                                                cell.excluded > 0 && cell.values.isEmpty() -> "Другой источник"
                                                !cell.eligible -> "См. статус"
                                                cell.origin == "Fitbit" && cell.values.isNotEmpty() -> "Fitbit"
                                                else -> null
                                            }
                                            if (flag != null) Text(flag, style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
    if (compact) TextButton(onClick = open) { Text("Сравнить за период →") }
    else Text("Google Health · для Fitbit учитываем только платформу FITBIT. Сводка общих калорий может быть без устройства. Другие записи остаются в архиве.",
        style = MaterialTheme.typography.bodySmall)
    selected?.let { metric ->
        val period = if (compact) List(7) { end.minusDays(6L - it) } else dates
        ComparisonDialog(metric.title, { selected = null }) {
            TextButton(onClick = { model.togglePin(metric) }) {
                Text(if (metric in model.pinned) "★ Убрать из обзора" else "☆ Добавить на обзор")
            }
            ComparisonLoad(visible, period, metric, revision, load = {
                model.comparison.load(visible.filter { metric.field(it.connection.provider) != null }, period, setOf(metric), history = true)
            }) { columns -> MetricDetail(metric, columns, period, dark, today) }
        }
    }
}

@Composable
private fun MetricDetail(metric: DailyMeasure, columns: List<ColumnData>, dates: List<LocalDate>, dark: Boolean, today: LocalDate) {
    var index by rememberSaveable(dates) { mutableIntStateOf(dates.lastIndex) }
    val lines = columns.map { it.cells.getValue(metric) }
    val common = sharedDays(lines, dates, today)
    val day = dates[index.coerceIn(dates.indices)]
    Text("${shortDay.format(day)}" + if (day == today) " · предварительно" else "", style = MaterialTheme.typography.titleMedium)
    for ((i, column) in columns.withIndex()) {
        val cell = lines[i][index]
        Text(column.source.name + if (cell.values.isNotEmpty() && cell.origin != column.source.name) " · ${cell.origin}" else "",
            color = column.source.connection.tint(dark), style = MaterialTheme.typography.labelLarge)
        Text(cell.values.joinToString("  /  ") { metric.format(it) }.ifEmpty { "—" }, style = MaterialTheme.typography.titleMedium)
        for ((origin, data) in cell.otherSummaries) {
            Text("$origin · " + data.joinToString(" / ") { metric.format(it) } + " · вне расчёта Fitbit",
                style = MaterialTheme.typography.bodyMedium)
        }
        val info = listOfNotNull(cell.warning, cell.coverage?.let { coverageStatusLabels(it).joinToString(" · ") },
            if (cell.excluded > 0) "Другие или неизвестные платформы в архиве · ${cell.excluded}" else null,
            if (cell.coverage == null && cell.values.isEmpty()) "Нет сводки" else null)
        if (info.isNotEmpty()) Text(info.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
    }
    val values = lines.map { line -> line.map { it.values.singleOrNull() } }
    Plot(columns.map { it.source }, values, index, dark, metric::format) { index = it }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(shortDay.format(dates.first()))
        Text(shortDay.format(dates.last()))
    }
    Slider(index.toFloat(), { index = it.roundToInt() }, valueRange = 0f..dates.lastIndex.toFloat())
    Text("Среднее · общих дней ${common.size} из ${dates.size}", style = MaterialTheme.typography.titleMedium)
    if (common.isNotEmpty()) columns.forEachIndexed { i, column ->
        val avg = common.map { lines[i][it].values.single() }.average()
        Text("${column.source.name} · ${metric.format(avg)}", color = column.source.connection.tint(dark))
    }
    if (columns.any { it.source.connection.provider == APPLE }) Text("Apple Health · только присланные записи. Полнота суток неизвестна. Для показателей здоровья показано среднее, для активности и питания — сумма, для сна — эпизоды.", style = MaterialTheme.typography.bodySmall)
    Text("Один итог на источник за прошедший день. Пропуски, неполные и предварительные дни в среднее не входят. Касание графика выбирает дату.",
        style = MaterialTheme.typography.bodySmall)
    Text(when {
        metric.stage -> "Стадии определяются разными алгоритмами. Fitbit · сумма непересекающихся интервалов одного эпизода."
        metric.intervals -> "Garmin · сводка. Fitbit · сумма доступных интервалов без пересечений. Покрытие может быть неполным."
        else -> metric.note
    }, style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun Plot(sources: List<ComparisonSource>, lines: List<List<Double?>>, index: Int, dark: Boolean,
                  format: (Double) -> String, select: (Int) -> Unit) {
    val values = lines.flatten().filterNotNull()
    if (values.isEmpty()) {
        Text("Нет однозначных значений для графика")
        return
    }
    val low = values.min()
    val high = values.max()
    val grid = MaterialTheme.colorScheme.outlineVariant
    val cursor = MaterialTheme.colorScheme.onSurfaceVariant
    val last = lines.first().lastIndex
    Text("${format(low)} – ${format(high)}", style = MaterialTheme.typography.labelMedium)
    Canvas(Modifier.fillMaxWidth().height(128.dp).padding(6.dp).pointerInput(last) {
        detectTapGestures { select((it.x / size.width * last).roundToInt().coerceIn(0, last)) }
    }) {
        fun x(i: Int) = if (last == 0) size.width / 2 else size.width * i / last
        fun y(v: Double) = if (high == low) size.height / 2 else size.height * ((high - v) / (high - low)).toFloat()
        for (row in 0..2) {
            val at = size.height * row / 2
            drawLine(grid, Offset(0f, at), Offset(size.width, at), 1.dp.toPx())
        }
        drawLine(cursor, Offset(x(index), 0f), Offset(x(index), size.height), 1.dp.toPx())
        for ((j, line) in lines.withIndex()) {
            val item = sources[j].connection
            val color = item.tint(dark)
            var previous: Offset? = null
            for ((i, sample) in line.withIndex()) {
                val point = sample?.let { Offset(x(i), y(it)) }
                if (point != null) {
                    previous?.let { drawLine(color, it, point, 2.dp.toPx()) }
                    val r = (if (i == index) 4.dp else 2.dp).toPx()
                    if (item.provider == GARMIN_PROVIDER) drawCircle(color, r, point)
                    else drawRect(color, point - Offset(r, r), Size(r * 2, r * 2))
                }
                previous = point
            }
        }
    }
}
