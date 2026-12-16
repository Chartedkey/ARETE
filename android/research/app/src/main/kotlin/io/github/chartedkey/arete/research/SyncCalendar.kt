package io.github.chartedkey.arete.research

import io.github.chartedkey.arete.research.core.ConnectionId
import java.time.Instant
import java.time.LocalDate
import org.json.JSONArray
import org.json.JSONObject

internal val syncIntervals = listOf(30, 60, 180, 360, 1440)

internal data class SyncSchedule(
    val start: LocalDate = minOf(LocalDate.now(), LocalDate.of(2026, 12, 12)),
    val connections: Set<ConnectionId> = emptySet(),
    val minutes: Int = 60,
    val unmetered: Boolean = false,
) {
    init {
        require(minutes in syncIntervals && start >= LocalDate.of(2009, 1, 1))
    }

    fun encode() = JSONObject().put("start", start.toString()).put("minutes", minutes)
        .put("unmetered", unmetered).put("connections", JSONArray(connections.map { it.value }.sorted())).toString()

    companion object {
        const val KEY = "research.background.v1"
        fun read(encoded: String?): SyncSchedule {
            val data = encoded?.let(::JSONObject) ?: return SyncSchedule()
            val ids = data.getJSONArray("connections")
            return SyncSchedule(LocalDate.parse(data.getString("start")),
                (0 until ids.length()).map { ConnectionId(ids.getString(it)) }.toSet(),
                data.getInt("minutes"), data.getBoolean("unmetered"))
        }
    }
}

internal data class SyncRange(val first: LocalDate, val last: LocalDate) {
    init { require(first <= last) }
}

internal enum class AutoResult(val label: String) {
    SAVED("Сохранено"), PARTIAL("Есть пропуски"), PENDING("Остались страницы"),
    ACCESS("Проверьте доступ"), LIMITED("Лимит запросов"), FAILED("Сбой загрузки"),
    MANUAL("Завершите ручной план"),
}

/**
 * The page cursor belongs to the connector. This calendar records only finished passes.
 * One short fresh window per tick, then at most one older window. After the first sweep,
 * rotate through old days once a day, including previously successful and empty days.
 */
internal data class SyncCalendar(
    val start: LocalDate,
    val through: LocalDate? = null,
    val olderEnd: LocalDate? = null,
    val reviewed: LocalDate? = null,
) {
    fun fresh(today: LocalDate, google: Boolean = false): SyncRange {
        val first = if (through == today) today else maxOf(start, today.minusDays(if (google) 1 else 2))
        return SyncRange(first, today)
    }

    fun afterFresh(today: LocalDate, google: Boolean = false): SyncCalendar {
        val latest = fresh(today, google)
        return when {
            through == null || through < latest.first || through > today ->
                SyncCalendar(start, today, latest.first.minusDays(1))
            else -> copy(through = today)
        }
    }

    fun older(today: LocalDate, google: Boolean = false): SyncRange? {
        val boundary = today.minusDays(if (google) 2 else 3)
        if (boundary < start || reviewed == today) return null
        val end = minOf(olderEnd?.takeIf { it >= start } ?: boundary, boundary)
        return SyncRange(maxOf(start, end.minusDays(if (google && reviewed != null) 0 else 2)), end)
    }

    fun afterOlder(range: SyncRange, today: LocalDate) = copy(
        olderEnd = range.first.minusDays(1),
        reviewed = today.takeIf { reviewed != null || range.first == start },
    )

    fun encode() = JSONObject().put("start", start.toString()).put("through", through?.toString())
        .put("older", olderEnd?.toString()).put("reviewed", reviewed?.toString()).toString()

    companion object {
        fun read(encoded: String?, start: LocalDate): SyncCalendar {
            val data = encoded?.let(::JSONObject) ?: return SyncCalendar(start)
            fun date(key: String) = (data.opt(key) as? String)?.let(LocalDate::parse)
            if (start != date("start")) return SyncCalendar(start)
            return SyncCalendar(start, date("through"), date("older"), date("reviewed"))
        }
    }
}

internal fun syncDue(previous: Instant?, now: Instant, minutes: Int): Boolean =
    previous == null || previous > now || now >= previous.plusSeconds(minutes * 60L)
