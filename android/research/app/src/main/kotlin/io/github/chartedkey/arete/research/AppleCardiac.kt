package io.github.chartedkey.arete.research

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken

internal const val ECG = "ecg"
internal const val ALERTS = "heartRateNotifications"
internal val cardiacMetrics = setOf(ECG, ALERTS)

// Store only explicitly supported fields. ECG samples are kept in acquisition order even
// if timestamps are rounded to the same second. Never add nested HR/HRV to daily series.
private fun JsonReader.finiteNumber() = nextDouble().also { require(it.isFinite()) }

private fun JsonReader.eventSeries(kind: String): JsonArray {
    val rows = JsonArray()
    val field = when (kind) {
        "voltageMeasurements" -> "voltage"
        "heartRate" -> "hr"
        else -> "hrv"
    }
    beginArray()
    while (hasNext()) {
        require(rows.size() < 40000)
        var date = ""
        var end = ""
        var unit = ""
        var number: Double? = null
        var duration: Double? = null
        var durationUnit = ""
        fun interval() = fields {
            when (it) {
                "start" -> date = label()
                "end" -> end = label()
                "interval" -> fields { sub ->
                    when (sub) {
                        "duration" -> duration = finiteNumber()
                        "units" -> durationUnit = label()
                        else -> skipValue()
                    }
                }
                else -> skipValue()
            }
        }
        if (peek() == JsonToken.NUMBER) number = finiteNumber() else fields { key ->
            when (key) {
                "date", "start" -> date = label()
                "end" -> end = label()
                "units" -> unit = label()
                field, "qty" -> number = finiteNumber()
                "timestamp" -> when (peek()) {
                    JsonToken.BEGIN_OBJECT -> interval()
                    JsonToken.BEGIN_ARRAY -> {
                        beginArray()
                        while (hasNext()) interval()
                        endArray()
                    }
                    else -> date = label()
                }
                else -> skipValue()
            }
        }
        require(date.length <= 64 && end.length <= 64 && unit.length <= 32)
        rows.add(JsonArray().apply {
            add(checkNotNull(number))
            add(unit)
            add(date)
            if (end.isNotEmpty() || duration != null) add(end)
            if (duration != null) { add(duration); add(durationUnit) }
        })
    }
    endArray()
    return rows
}

internal fun JsonReader.cardiac(name: String): AppleRow {
    val ecg = name == ECG
    var source = ""
    var start = ""
    var end = ""
    var id = ""
    val attributes = sortedMapOf<String, String>()
    val numbers = sortedMapOf<String, Double>()
    val series = sortedMapOf<String, JsonArray>()
    fields { key ->
        when (key) {
            "id", "uuid" -> id = label()
            "start" -> start = label()
            "end" -> end = label()
            "source" -> if (peek() == JsonToken.BEGIN_OBJECT) fields {
                if (it == "name") source = label() else skipValue()
            } else source = label()
            "classification", "severity", "type", "notificationType" -> attributes[key] = label()
            "averageHeartRate", "samplingFrequency", "numberOfVoltageMeasurements", "threshold" ->
                numbers[key] = finiteNumber()
            "voltageMeasurements", "heartRate", "heartRateVariation" ->
                if (ecg == (key == "voltageMeasurements")) series[key] = eventSeries(key) else skipValue()
            else -> skipValue()
        }
    }
    require(start.isNotEmpty() && end.isNotEmpty())
    val data = JsonObject().apply {
        attributes.forEach { (k, v) -> addProperty(k, v) }
        numbers.forEach { (k, v) -> addProperty(k, v) }
        series.forEach { (k, v) -> add(k, v) }
    }
    val title = if (ecg) attributes["classification"] else attributes["notificationType"] ?: attributes["type"]
    val encoded = data.toString()
    // Leave ample room for the SQLite cursor window on supported Android versions.
    require(encoded.toByteArray().size <= 1_500_000)
    return AppleRow(start, start, end, source, id, 1.0, title.orEmpty(), encoded)
}

internal data class HeartEvent(val id: Long, val metric: String, val start: String, val end: String,
                               val source: String, val label: String, val disputed: Boolean)

internal data class EventDetails(val lines: List<String>, val waveform: List<Double>, val unit: String)

internal fun cardiacDetails(metric: String, raw: String): EventDetails {
    val data = JsonParser.parseString(raw).asJsonObject
    var waveform = emptyList<Double>()
    var unit = ""
    val lines = buildList {
        if (metric == ECG) {
            data["averageHeartRate"]?.let { add("Средний пульс · ${it.asDouble} уд/мин") }
            data["samplingFrequency"]?.let { add("Частота записи · ${it.asDouble} Гц") }
            data["severity"]?.let { add("Отметка источника · ${it.asString}") }
            val trace = data.getAsJsonArray("voltageMeasurements") ?: JsonArray()
            val declared = data["numberOfVoltageMeasurements"]?.asInt
            add("Отсчётов · ${trace.size()}" + (declared?.let { " из $it" } ?: " · ожидаемое число неизвестно"))
            if (trace.size() == 0 || declared != null && declared != trace.size()) {
                add("Неполная запись ЭКГ")
            } else {
                val units = trace.map { it.asJsonArray[1].asString }.distinct()
                if (units.size == 1) {
                    unit = units.single().ifEmpty { "единица неизвестна" }
                    waveform = trace.map { it.asJsonArray[0].asDouble }
                } else add("Единицы отсчётов различаются")
            }
        } else {
            data["threshold"]?.let { add("Порог · ${it.asDouble} уд/мин") }
            for ((key, title) in listOf("heartRate" to "Пульс", "heartRateVariation" to "HRV")) {
                val samples = data.getAsJsonArray(key) ?: continue
                for ((units, rows) in samples.groupBy { it.asJsonArray[1].asString }) {
                    val values = rows.map { it.asJsonArray[0].asDouble }
                    add("$title · ${values.min()} – ${values.max()} $units · ${values.size} изм.")
                }
            }
            if (isEmpty()) add("Порог и связанные измерения отсутствуют")
        }
    }
    return EventDetails(lines, waveform, unit)
}
