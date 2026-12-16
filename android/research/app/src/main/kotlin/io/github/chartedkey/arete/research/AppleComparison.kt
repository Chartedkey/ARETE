package io.github.chartedkey.arete.research

import io.github.chartedkey.arete.research.core.*
import io.github.chartedkey.arete.research.data.ComparisonPoint
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val APPLE = ProviderId("apple-health")
internal val appleConnection = Connection(ConnectionId("apple-local"), APPLE, null, "Apple Health", ConnectionState.CONNECTED)
internal val appleSource = Source(SourceId("apple-local"), appleConnection.id, "Apple Health", false)

internal val DailyMeasure.appleKey get() = when (this) {
    DailyMeasure.SLEEP, DailyMeasure.LIGHT, DailyMeasure.DEEP, DailyMeasure.REM, DailyMeasure.AWAKE -> SLEEP_KEY
    DailyMeasure.STEPS -> "step_count"
    DailyMeasure.ACTIVE -> "active_energy"
    DailyMeasure.REST -> "resting_heart_rate"
    DailyMeasure.VO2 -> "vo2_max"
    DailyMeasure.OXYGEN, DailyMeasure.MIN_OXYGEN -> "blood_oxygen_saturation"
    DailyMeasure.RESP_DAY -> "respiratory_rate"
    DailyMeasure.WRIST -> "apple_sleeping_wrist_temperature"
    DailyMeasure.SDNN -> "heart_rate_variability"
    DailyMeasure.DRINKS, DailyMeasure.FOOD_WATER, DailyMeasure.UNKNOWN_WATER -> WATER_KEY
    DailyMeasure.FOOD_ENERGY -> "dietary_energy"
    DailyMeasure.PROTEIN -> "protein"
    DailyMeasure.FAT -> "total_fat"
    DailyMeasure.CARBS -> "carbohydrates"
    else -> null
}

private fun stageName(value: String) = when (value.lowercase()) {
    "глубокий", "deep", "asleepdeep" -> "DEEP"
    "основная", "core", "asleepcore" -> "LIGHT"
    "бдг", "rem", "asleeprem" -> "REM"
    "бодрствование", "awake" -> "AWAKE"
    "сон", "asleep", "asleepunspecified" -> "ASLEEP"
    else -> null
}

internal fun appleSleep(rows: List<ComparisonPoint>): List<Pair<ComparisonPoint, List<ComparisonPoint>>> {
    val result = mutableListOf<Pair<ComparisonPoint, List<ComparisonPoint>>>()
    for (series in rows.groupBy { it.platform }.values) {
        val episode = mutableListOf<ComparisonPoint>()
        fun flush() {
            if (episode.isEmpty()) return
            val total = episode.filterNot { it.metricId == "AWAKE" }.sumOf { it.value }
            val first = episode.first()
            val last = episode.last()
            val day = last.end!!.atOffset(ZoneOffset.of(last.endOffset)).toLocalDate().toString()
            val point = first.copy(localDate = day, value = total, metricId = SLEEP_KEY, end = last.end, endOffset = last.endOffset)
            if (total > 0 && episode.validIntervals() && point.sleepBounds()) result += point to episode.toList()
            episode.clear()
        }
        for (row in series.sortedBy { it.start }) {
            if (episode.isNotEmpty() && Duration.between(episode.last().end, row.start) > Duration.ofMinutes(30)) flush()
            episode.add(row)
        }
        flush()
    }
    return result
}

private data class DailyPart(val source: String, val unit: String, val sum: Double, val average: Double,
                             val minimum: Double, val water: DailyMeasure?)

private fun DailyMeasure.read(parts: List<DailyPart>): Reading {
    val selected = parts.filter { it.water == null || it.water == this }
    if (selected.isEmpty()) return Reading()
    val p = selected.singleOrNull() ?: return Reading(warning = "Несколько источников или единиц · см. архив")
    val raw = when (this) {
        DailyMeasure.REST, DailyMeasure.RESP_DAY, DailyMeasure.OXYGEN, DailyMeasure.SDNN,
        DailyMeasure.WRIST, DailyMeasure.VO2 -> p.average
        DailyMeasure.MIN_OXYGEN -> p.minimum
        else -> p.sum
    }
    val value = when {
        p.unit == unit -> raw
        p.unit == "kJ" && unit == "kcal" -> raw / 4.184
        p.unit == "count/min" && unit in listOf("bpm", "breaths/min") -> raw
        p.unit == "degC" && unit == "°C" -> raw
        p.unit == "ml/(kg·min)" && unit == "ml/kg/min" -> raw
        p.unit == "L" && unit == "mL" -> raw * 1000
        else -> return Reading(warning = "Другая единица · ${p.unit}")
    }
    return Reading(listOf(value), p.source)
}

internal fun AppleStore.column(source: ComparisonSource, dates: List<LocalDate>, wanted: List<DailyMeasure>): ColumnData {
    val first = dates.first()
    val last = dates.last()
    val keys = wanted.mapNotNull { it.appleKey }.toSet()
    val stages = mutableListOf<ComparisonPoint>()
    if (SLEEP_KEY in keys) readableDatabase.rawQuery(
        """SELECT start,finish,detail,origin FROM facts WHERE metric='sleep_analysis' AND state=1
           AND day BETWEEN ? AND ?""", arrayOf(first.minusDays(2).toString(), last.plusDays(1).toString())
    ).use { c ->
        while (c.moveToNext()) {
            val start = appleTime(c.getString(0))
            val end = appleTime(c.getString(1))
            val type = stageName(c.getString(2)) ?: continue
            stages += ComparisonPoint(appleSource.id.value, "", type, "s", "apple",
                Duration.between(start, end).toMillis() / 1000.0, start.toInstant(), end.toInstant(),
                c.getString(3), start.offset.id, end.offset.id)
        }
    }
    val episodes = appleSleep(stages).groupBy { it.first.localDate }
    val values = mutableMapOf<Pair<String, String>, MutableList<DailyPart>>()
    for (key in keys - SLEEP_KEY) {
        readableDatabase.rawQuery("""SELECT day,origin,unit,sum(qty),avg(qty),min(qty),
            CASE WHEN metric='dietary_water' AND detail<>'' THEN 1 ELSE 0 END AS food
            FROM facts WHERE metric=? AND state=1 AND day BETWEEN ? AND ? GROUP BY day,origin,unit,food""",
            arrayOf(key, first.toString(), last.toString())).use { c ->
            while (c.moveToNext()) {
                val origin = c.getString(1)
                val water = when {
                    key != WATER_KEY -> null
                    origin.contains("waterllama", true) -> DailyMeasure.DRINKS
                    c.getInt(6) == 1 -> DailyMeasure.FOOD_WATER
                    else -> DailyMeasure.UNKNOWN_WATER
                }
                values.getOrPut(c.getString(0) to key) { mutableListOf() } +=
                    DailyPart(origin, c.getString(2), c.getDouble(3), c.getDouble(4), c.getDouble(5), water)
            }
        }
    }
    val cells = wanted.associateWith { m ->
        dates.map { date ->
            val day = date.toString()
            val key = checkNotNull(m.appleKey)
            if (key != SLEEP_KEY) m.read(values[day to key].orEmpty()) else {
                val nights = episodes[day].orEmpty()
                val samples = nights.mapNotNull { (summary, parts) ->
                    if (m == DailyMeasure.SLEEP) summary.value
                    else parts.filter { it.metricId == m.name }.takeIf { it.isNotEmpty() }?.sumOf { it.value }
                }
                Reading(samples, nights.mapNotNull { it.first.platform }.distinct().joinToString())
            }
        }
    }
    val current = episodes[last.toString()].orEmpty()
    return ColumnData(source, cells, current.map { it.first }, current.flatMap { it.second })
}

internal suspend fun AppleStore.pulse(span: SleepSpan) = withContext(Dispatchers.IO) {
    val bins = PulseBins(span)
    readableDatabase.rawQuery("""SELECT stamp,qty FROM facts WHERE metric='heart_rate' AND state=1
        AND unit='count/min' AND day BETWEEN ? AND ?""", arrayOf(
        span.start.atOffset(ZoneOffset.MIN).toLocalDate().toString(),
        span.end.atOffset(ZoneOffset.MAX).toLocalDate().toString())).use { c ->
        while (c.moveToNext()) bins.add(appleTime(c.getString(0)).toInstant(), c.getDouble(1))
    }
    bins.averages()
}
