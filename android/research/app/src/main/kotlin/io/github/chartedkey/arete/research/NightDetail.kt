package io.github.chartedkey.arete.research

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import io.github.chartedkey.arete.research.connectors.garmin.GARMIN_PROVIDER
import io.github.chartedkey.arete.research.data.ComparisonPoint
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

private val stageColors = mapOf("DEEP" to Color(0xFF876BD9), "LIGHT" to Color(0xFF429AD7),
    "REM" to Color(0xFFD85796), "AWAKE" to Color(0xFFCF8722))

@Composable
internal fun NightDetail(columns: List<ColumnData>, store: ComparisonStore, dark: Boolean, revision: Any) {
    val zone = ZoneId.systemDefault()
    val time = DateTimeFormatter.ofPattern("dd.MM HH:mm").withZone(zone)
    val selected = mutableListOf<Pair<ColumnData, SleepSpan>>()
    Text("Время телефона · $zone. Выберите по одному эпизоду для каждого источника.",
        style = MaterialTheme.typography.bodySmall)
    for (column in columns) key(column.source) {
        val episodes = column.sleep.filter { it.sleepBounds() }.sortedBy { it.start }
        Text(column.source.name, color = column.source.connection.tint(dark))
        if (episodes.isEmpty()) Text("Нет подтверждённых границ сна")
        else {
            var choice by rememberSaveable(episodes) { mutableStateOf(if (episodes.size == 1) 0 else -1) }
            if (episodes.size > 1) Row(Modifier.horizontalScroll(rememberScrollState())) {
                episodes.forEachIndexed { i, p ->
                    FilterChip(choice == i, { choice = i }, { Text(time.format(p.start) + " – " + time.format(p.end)) })
                }
            }
            episodes.getOrNull(choice)?.let { p ->
                val span = SleepSpan(checkNotNull(p.start), checkNotNull(p.end))
                selected += column to span
                Text(time.format(span.start) + " – " + time.format(span.end))
            }
        }
    }
    if (selected.size != columns.size) {
        Text("Для сравнения нужны границы у всех выбранных источников. Источник можно скрыть в «Сравнении».")
        return
    }
    val spans = selected.map { it.second }
    val first = spans.minOf { it.start }
    val last = spans.maxOf { it.end }
    for ((column, span) in selected) {
        val stages = column.stages.filter { it.start != null && it.end != null && it.start!! >= span.start && it.end!! <= span.end }
        Text(column.source.name + if (stages.isEmpty()) " · границы сна" else " · стадии", style = MaterialTheme.typography.labelMedium)
        StageBar(span, first, last, stages, column.source.connection.tint(dark))
    }
    if (columns.any { it.stages.isNotEmpty() }) {
        Text("Фиолетовый · глубокий   Синий · лёгкий\nРозовый · REM   Оранжевый · бодрствование",
            style = MaterialTheme.typography.bodySmall)
    }
    val shared = overlap(spans)
    if (shared == null || Duration.between(shared.start, shared.end).toMinutes() < 5) {
        Text("Нет общего интервала длиной 5 минут")
        return
    }
    Text("Пульс · уд/мин", style = MaterialTheme.typography.titleMedium)
    Text(time.format(shared.start) + " – " + time.format(shared.end))
    val sources = columns.map { it.source }
    ComparisonLoad(shared, sources, revision, load = { sources.map { store.pulse(it, shared) } }) { lines ->
        val common = lines.first().indices.filter { i -> lines.all { it[i] != null } }
        Text("Общих окон · ${common.size} из ${lines.first().size}")
        val clock = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(zone)
        var index by rememberSaveable(shared) { mutableIntStateOf(common.firstOrNull() ?: 0) }
        fun fmt(n: Double) = "%.1f".format(n)
        if (common.isNotEmpty()) {
            for ((j, source) in sources.withIndex()) {
                Text("${source.name} · ${fmt(common.map { lines[j][it]!! }.average())} уд/мин",
                    color = source.connection.tint(dark))
            }
        }
        Plot(sources, lines, index, dark, ::fmt) { index = it }
        if (lines.first().size > 1) Slider(index.toFloat(), { index = it.roundToInt() },
            valueRange = 0f..lines.first().lastIndex.toFloat())
        Text("С " + clock.format(shared.start.plusSeconds(index * 300L)) + " · " +
            sources.indices.joinToString(" / ") { "${sources[it].name} ${lines[it][index]?.let(::fmt) ?: "—"}" })
        Text("Экспериментальный расчёт. Включает бодрствование внутри эпизода. Сначала усредняем пульс в каждом полном окне 5 минут, затем берём среднее по общим окнам. Достаточно одной точки на источник. Пропуски не заполняем. Это не пульс покоя.",
            style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun StageBar(span: SleepSpan, first: Instant, last: Instant, stages: List<ComparisonPoint>, color: Color) {
    val width = Duration.between(first, last).toMillis().coerceAtLeast(1)
    val grid = MaterialTheme.colorScheme.outlineVariant
    val valid = stages.validIntervals()
    Canvas(Modifier.fillMaxWidth().height(18.dp)) {
        fun x(t: Instant) = size.width * (Duration.between(first, t).toMillis().toDouble() / width).toFloat()
        drawRect(grid.copy(alpha = .25f))
        drawRect(if (stages.isEmpty() || !valid) color else grid, Offset(x(span.start), 0f),
            Size(x(span.end) - x(span.start), size.height))
        if (valid) for (p in stages) {
            val left = x(p.start!!)
            drawRect(stageColors[p.metricId.substringAfterLast('.')] ?: grid, Offset(left, 0f), Size(x(p.end!!) - left, size.height))
        }
    }
    if (!valid) Text("Перекрытие стадий · показаны только границы")
}
