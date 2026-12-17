package io.github.chartedkey.arete.research

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.*
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.zip.ZipInputStream

internal enum class AppleGroup(val label: String) {
    HEALTH("Здоровье и активность"), FOOD("Питание"), WATER("Вода"), WORKOUT("Тренировки"),
    ECG("ЭКГ"), ALERTS("Уведомления о пульсе")
}

internal const val MAX_EXPORT = 96 * 1024 * 1024
internal const val WORKOUT = "workout"
internal const val SLEEP_KEY = "sleep_analysis"
internal const val WATER_KEY = "dietary_water"

private val healthFields = setOf(
    "active_energy", "basal_energy_burned", "step_count", "walking_running_distance", "heart_rate",
    "resting_heart_rate", "respiratory_rate", SLEEP_KEY, "blood_oxygen_saturation", "heart_rate_variability",
    "apple_sleeping_wrist_temperature", "vo2_max", "body_mass", "weight_body_mass", "body_fat_percentage",
    "height", "lean_body_mass", "body_mass_index", "apple_exercise_time", "apple_stand_time", "apple_stand_hour",
    "running_vertical_oscillation", "running_ground_contact_time", "running_stride_length", "running_power",
    "running_speed", "walking_step_length", "walking_speed", "walking_heart_rate_average", "physical_effort",
    "walking_double_support_percentage", "walking_asymmetry_percentage", "flights_climbed", "stair_speed_up",
    "stair_speed_down", "environmental_audio_exposure", "cardio_recovery", "breathing_disturbances"
)
private val nutrition = setOf(
    "dietary_energy", "protein", "total_fat", "carbohydrates", "dietary_sugar", "fiber", "caffeine",
    "saturated_fat", "polyunsaturated_fat", "monounsaturated_fat", "cholesterol", "vitamin_a",
    "vitamin_b6", "vitamin_b12", "vitamin_c", "vitamin_d", "vitamin_e", "vitamin_k", "calcium",
    "copper", "iron", "potassium", "magnesium", "manganese", "niacin", "pantothenic_acid",
    "riboflavin", "selenium", "sodium", "thiamin", "folate", "phosphorus", "zinc"
)

internal fun appleCategory(name: String) = when (name) {
    WATER_KEY -> AppleGroup.WATER
    WORKOUT -> AppleGroup.WORKOUT
    ECG -> AppleGroup.ECG
    ALERTS -> AppleGroup.ALERTS
    in healthFields -> AppleGroup.HEALTH
    in nutrition -> AppleGroup.FOOD
    else -> null
}

private val exportTime = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss xx").withResolverStyle(ResolverStyle.STRICT)
internal fun appleTime(value: String): OffsetDateTime =
    if ('T' in value) OffsetDateTime.parse(value) else OffsetDateTime.parse(value, exportTime)

internal data class AppleRow(
    val date: String, val start: String, val end: String, val source: String, val id: String,
    val amount: Double, val detail: String, val context: String
)

internal class LimitedInput(input: InputStream, private var left: Int = MAX_EXPORT) : FilterInputStream(input) {
    private fun checkSize(remaining: Int) {
        if (remaining < 0) throw AppleLimit("Превышен размер пакета или распакованных данных")
    }
    override fun read(): Int = super.read().also { if (it >= 0) checkSize(--left) }
    override fun read(b: ByteArray, off: Int, len: Int): Int =
        super.read(b, off, minOf(left + 1, len)).also { if (it > 0) { left -= it; checkSize(left) } }
}

/** ZipInputStream checks each entry CRC but accepts a file truncated before its directory.
 * Check the end record too, and include the entire document in the preview digest. */
private class ZipEnvelope(input: InputStream) : FilterInputStream(input) {
    private val tail = ByteArray(65536 + 22)
    private var count = 0
    override fun read(): Int = super.read().also { if (it >= 0) tail[count++ % tail.size] = it.toByte() }
    override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { n ->
        for (i in 0 until n) tail[count++ % tail.size] = b[off + i]
    }
    fun finish(entries: Int) {
        val buffer = ByteArray(8192)
        while (read(buffer) >= 0) { /* central directory */ }
        fun word(at: Int) = (tail[at % tail.size].toInt() and 255) or
            ((tail[(at + 1) % tail.size].toInt() and 255) shl 8)
        fun number(at: Int) = word(at) + (word(at + 2).toLong() shl 16)
        for (at in count - 22 downTo maxOf(0, count - tail.size)) {
            if (number(at) == 0x06054b50L && at + 22 + word(at + 20) == count) {
                require(word(at + 10) == entries && number(at + 12) + number(at + 16) == at.toLong())
                return
            }
        }
        error("Incomplete archive")
    }
}

internal inline fun JsonReader.fields(consume: (String) -> Unit) {
    beginObject()
    val seen = hashSetOf<String>()
    while (hasNext()) {
        val name = nextName()
        require(seen.size < 256 && seen.add(name))
        if (peek() == JsonToken.NULL) nextNull() else consume(name)
    }
    endObject()
}

internal fun JsonReader.label() = nextString().also {
    require(it.length <= 256 && it.none(Char::isISOControl))
}

private fun JsonReader.measure(): String {
    var qty: Double? = null
    var unit = ""
    fields {
        when (it) {
            "qty" -> qty = nextDouble()
            "units" -> unit = label()
            else -> skipValue()
        }
    }
    return qty?.let { "$it $unit" }.orEmpty()
}

private fun JsonReader.sample(workout: Boolean): AppleRow? {
    if (!workout && peek() != JsonToken.BEGIN_OBJECT) {
        skipValue()
        return null
    }
    var invalid = false
    fun text(): String {
        if (peek() != JsonToken.STRING && peek() != JsonToken.NUMBER) {
            invalid = true
            skipValue()
            return ""
        }
        return nextString().also { if (it.length > 256 || it.any(Char::isISOControl)) invalid = true }
    }
    fun quantity(): Double? = when (peek()) {
        JsonToken.NUMBER, JsonToken.STRING -> nextString().toDoubleOrNull()?.takeIf { it.isFinite() }
        else -> { skipValue(); null }
    }
    var date = ""
    var start = ""
    var end = ""
    var source = ""
    var id = ""
    var detail = ""
    var context = ""
    var qty: Double? = null
    val stats = sortedMapOf<String, String>()
    fields { key ->
        when (key) {
            "date" -> date = text()
            "start" -> start = text()
            "end" -> end = text()
            "id", "uuid" -> id = text()
            "source" -> if (peek() == JsonToken.BEGIN_OBJECT) fields {
                if (it == "name") source = text() else skipValue()
            } else source = text()
            "qty", "Avg" -> if (!workout) qty = quantity() else skipValue()
            "duration" -> if (workout) qty = quantity() else skipValue()
            "value", "foodType", "name" -> detail = text()
            "context" -> if (peek() == JsonToken.STRING) context = text() else skipValue()
            "distance", "avgHeartRate", "maxHeartRate", "activeEnergyBurned", "stepCadence" ->
                if (workout && peek() == JsonToken.BEGIN_OBJECT) stats[key] = measure() else skipValue()
            // Exclude GPS, identifiers in metadata and repeated heartRateData.
            else -> skipValue()
        }
    }
    if (invalid) return null
    if (date.isEmpty()) date = start
    if (start.isEmpty()) start = date
    if (end.isEmpty()) end = start
    if (qty == null || date.isEmpty()) return null
    if (workout) context = stats.entries.joinToString(" · ") { (key, value) ->
        when (key) {
            "distance" -> "Дистанция"
            "avgHeartRate" -> "Средний пульс"
            "maxHeartRate" -> "Пик пульса"
            "activeEnergyBurned" -> "Энергия"
            else -> "Каденс"
        } + " $value"
    }
    return AppleRow(date, start, end, source, id, checkNotNull(qty), detail, context)
}

internal class AppleExport(private val consume: (AppleGroup, String, String, AppleRow) -> Unit) {
    val feeds = mutableSetOf<AppleFeed>()
    val populated = mutableSetOf<AppleFeed>()
    var skipped = 0
        private set
    private val issues = linkedMapOf<String, Int>()
    val warnings get() = issues.entries.take(6).joinToString(" · ") { "${it.key} × ${it.value}" } +
        if (issues.size > 6) " · ещё ${issues.size - 6}" else ""
    var count = 0
        private set
    private var current = ""
    var progress: (Int) -> Unit = {}
    private fun nextRow() {
        if (++count > MAX_APPLE_ROWS) throw AppleLimit("Более $MAX_APPLE_ROWS записей в пакете · $current")
        if (count % 10000 == 0) progress(count)
    }
    private fun reject(reason: String) {
        skipped++
        val key = "$current · $reason"
        issues[key] = (issues[key] ?: 0) + 1
    }
    val position get() = "Разбор JSON · $current · прочитано $count"
    private var series = 0

    fun read(input: InputStream, allowZip: Boolean) {
        val stream = LimitedInput(input).buffered()
        stream.mark(2)
        val zipped = stream.read() == 80 && stream.read() == 75
        stream.reset()
        if (zipped) {
            require(allowZip)
            val envelope = ZipEnvelope(stream)
            ZipInputStream(envelope).use { zip ->
                val bounded = LimitedInput(zip)
                var entries = 0
                var found = false
                while (true) {
                    val item = zip.nextEntry ?: break
                    require(++entries <= 64)
                    if (!item.isDirectory && item.name.endsWith(".json", true)) {
                        require(!found)
                        json(bounded)
                        found = true
                    } else {
                        val buffer = ByteArray(8192)
                        while (bounded.read(buffer) >= 0) { /* check CRC and expanded size */ }
                    }
                }
                require(found)
                envelope.finish(entries)
            }
        } else json(stream)
    }

    private fun json(stream: InputStream) {
        val reader = JsonReader(InputStreamReader(stream, Charsets.UTF_8.newDecoder()))
        reader.strictness = Strictness.STRICT
        var recognized = false
        reader.fields { outer ->
            if (outer != "data") reader.skipValue() else reader.fields { kind ->
                val feed = AppleFeed.entries.find { it.field == kind }
                if (feed != null) {
                    current = feed.title
                    feeds += feed
                    recognized = true
                    reader.beginArray()
                    if (reader.hasNext()) populated += feed
                    while (reader.hasNext()) {
                        if (kind == "metrics") metric(reader) else {
                            nextRow()
                            if (kind in cardiacMetrics) emit(kind, "event", reader.cardiac(kind))
                            else emit(WORKOUT, "s", reader.sample(true))
                        }
                    }
                    reader.endArray()
                } else reader.skipValue()
            }
        }
        require(recognized && reader.peek() == JsonToken.END_DOCUMENT)
    }

    // Health Auto Export normally sends name and units first. A JSON producer can
    // also put data first, so keep that case bounded without re-reading the network.
    private fun metric(reader: JsonReader) {
        if (++series > 512) throw AppleLimit("Более 512 серий показателей")
        var name = ""
        var unit = ""
        var samples = false
        current = "Серия $series"
        var pending: PendingRows? = null
        try {
            reader.fields { key ->
                when (key) {
                    "name" -> {
                        name = reader.label()
                        if (appleCategory(name) != null) current = name
                    }
                    "units" -> unit = reader.label()
                    "data" -> {
                        samples = true
                        reader.beginArray()
                        val buffer = if (name.isEmpty() || unit.isEmpty()) PendingRows().also { pending = it } else null
                        while (reader.hasNext()) {
                            nextRow()
                            val row = reader.sample(false)
                            if (buffer == null) emit(name, unit, row) else buffer.add(row)
                        }
                        reader.endArray()
                    }
                    else -> reader.skipValue()
                }
            }
            require(samples && name.isNotBlank() && name != WORKOUT && name !in cardiacMetrics)
            pending?.replay { emit(name, unit, it) }
        } finally {
            pending?.close()
        }
    }

    private fun emit(name: String, unit: String, row: AppleRow?) {
        val group = appleCategory(name) ?: return reject("нет поддержки")
        if (unit.isBlank()) return reject("нет единицы")
        if (row == null || !row.amount.isFinite()) return reject("поля измерения")
        val timesValid = try {
            val from = appleTime(row.start)
            val to = if (row.start == row.end) from else appleTime(row.end)
            if (row.date != row.start) appleTime(row.date)
            !to.isBefore(from) && from.year in 1900..2200 && to.year in 1900..2200 &&
                (name != WORKOUT && name != SLEEP_KEY || to.isAfter(from))
        } catch (_: java.time.DateTimeException) {
            false
        }
        if (!timesValid) {
            if (name in cardiacMetrics || name == WORKOUT) throw AppleInput("Время события · $current")
            return reject("дата или интервал")
        }
        consume(group, name, unit, row)
    }
}
