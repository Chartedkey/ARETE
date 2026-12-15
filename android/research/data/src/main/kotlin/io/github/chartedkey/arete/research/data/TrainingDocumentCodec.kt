package io.github.chartedkey.arete.research.data

import io.github.chartedkey.arete.research.core.*
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

internal object TrainingDocumentCodec {
    fun encode(document: TrainingDocument): List<String> = buildList {
        add(PREFIX + JSONObject().put("schema", 2).put("type", document.type)
            .put("start", document.start?.let(::encodeTime)).put("end", document.end?.let(::encodeTime))
            .put("device", document.device?.value).put("fileCreator", document.fileCreatorModelCode)
            .put("values", encodeValues(document.values))
            .put("sourceAttribution", document.sourceAttribution?.toJson())
            .put("calendarDate", document.calendarDate?.toString())
            .put("activityClocks", document.activityClocks.takeIf { it.isNotEmpty() }?.let { clocks ->
                JSONArray(clocks.map(::encodeTime))
            }).toString())
        document.points.asSequence().chunked(128).forEach { batch ->
            add(JSONObject().put("points", JSONArray(batch.map {
                JSONObject().put("time", it.time.toString()).put("values", encodeValues(it.values))
            })).toString())
        }
        document.segments.asSequence().chunked(128).forEach { batch ->
            add(JSONObject().put("segments", JSONArray(batch.map {
                JSONObject().put("kind", it.kind).put("start", it.start?.toString()).put("end", it.end?.toString())
                    .put("code", it.code).put("values", encodeValues(it.values))
                    .put("categories", JSONArray(it.categories)).put("subtypes", JSONArray(it.subtypes))
                    .put("messageTimestamp", it.messageTimestamp?.toString())
                    .put("startBasis", it.startBasis?.name).put("endBasis", it.endBasis?.name)
            })).toString())
        }
    }

    fun decode(encoded: List<String>): TrainingDocument {
        val chunks = encoded.iterator()
        val first = chunks.next()
        // The earlier single JSON document had arbitrary SQLite chunk boundaries.
        val compact = first.startsWith(PREFIX)
        val header = if (compact) JSONObject(first.removePrefix(PREFIX)) else JSONObject(encoded.joinToString(""))
        require(header.getInt("schema") == if (compact) 2 else 1)
        val symbols = HashMap<String, String>()
        fun values(container: JSONObject) = decodeValues(container.getJSONArray("values"), compact, symbols)
        val points = ArrayList<TrainingPoint>()
        val segments = ArrayList<TrainingSegment>()
        fun append(chunk: JSONObject) {
            chunk.optJSONArray("points")?.let {
                for (i in 0 until it.length()) {
                    val point = it.getJSONObject(i)
                    points.add(TrainingPoint(Instant.parse(point.getString("time")), values(point)))
                }
            }
            chunk.optJSONArray("segments")?.let {
                for (i in 0 until it.length()) {
                    val segment = it.getJSONObject(i)
                    segments.add(TrainingSegment(segment.getString("kind"), segment.instant("start"), segment.instant("end"),
                        segment.string("code"), values(segment), segment.getJSONArray("categories").ints(),
                        segment.getJSONArray("subtypes").ints(), segment.instant("messageTimestamp"),
                        segment.basis("startBasis"), segment.basis("endBasis")))
                }
            }
        }
        if (compact) while (chunks.hasNext()) append(JSONObject(chunks.next())) else append(header)
        val clocks = header.optJSONArray("activityClocks")
        return TrainingDocument(header.string("type"), header.optJSONObject("start")?.let(::decodeTime),
            header.optJSONObject("end")?.let(::decodeTime), header.string("device")?.let(::DeviceRef),
            values(header), points, segments, header.string("fileCreator"),
            if (clocks == null) emptyList() else (0 until clocks.length()).map { decodeTime(clocks.getJSONObject(it)) },
            header.optJSONObject("sourceAttribution")?.toAttribution(),
            header.string("calendarDate")?.let(java.time.LocalDate::parse))
    }

    private fun encodeTime(time: TrainingTime) = JSONObject().put("utc", time.instant?.toString())
        .put("local", time.local?.toString()).put("offset", time.offset?.id).put("basis", time.basis?.name)
    private fun decodeTime(json: JSONObject) = TrainingTime(json.instant("utc"),
        json.string("local")?.let(LocalDateTime::parse), json.string("offset")?.let(ZoneOffset::of), json.basis("basis"))
    private fun encodeValues(values: List<TrainingValue>) = JSONArray(values.map {
        JSONArray().put(it.metric).put(it.value).put(it.unit).put(it.method.name)
    })

    private fun decodeValues(values: JSONArray, compact: Boolean, symbols: MutableMap<String, String>): List<TrainingValue> =
        (0 until values.length()).map { position ->
            fun value(metric: String, data: Double, unit: String, method: String) =
                TrainingValue(symbols.getOrPut(metric) { metric }, data, symbols.getOrPut(unit) { unit }, TrainingMethod.valueOf(method))
            if (compact) {
                val row = values.getJSONArray(position)
                value(row.getString(0), row.getDouble(1), row.getString(2), row.getString(3))
            } else {
                val row = values.getJSONObject(position)
                value(row.getString("metric"), row.getDouble("value"), row.getString("unit"), row.getString("method"))
            }
        }

    private const val PREFIX = "ARETE-TRAINING-2\n"

    private fun JSONObject.string(name: String) = opt(name) as? String
    private fun JSONObject.basis(name: String) = string(name)?.let(TrainingTimeBasis::valueOf)
    private fun JSONObject.instant(name: String) = string(name)?.let(Instant::parse)
    private fun JSONArray.ints() = (0 until length()).map { opt(it) as? Int }
}

internal fun OriginAttribution.toJson() = JSONObject()
    .put("platform", platform).put("manufacturer", manufacturer).put("model", model)
    .put("recording", recordingMethod).put("family", family).put("record", sourceRecord)
    .put("created", created?.toString()).put("updated", updated?.toString())
    .put("fingerprint", originalRecordHash).put("classification", classification)

internal fun JSONObject.toAttribution(): OriginAttribution {
    fun text(key: String) = opt(key) as? String
    return OriginAttribution(text("platform"), text("manufacturer"), text("model"), text("recording"), text("family"),
        text("record"), text("created")?.let(Instant::parse), text("updated")?.let(Instant::parse),
        text("fingerprint"), text("classification"))
}
