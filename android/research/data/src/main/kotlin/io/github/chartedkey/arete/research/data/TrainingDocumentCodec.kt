package io.github.chartedkey.arete.research.data

import io.github.chartedkey.arete.research.core.*
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

internal object TrainingDocumentCodec {
    fun encode(document: TrainingDocument): String = JSONObject()
        .put("schema", 1)
        .put("type", document.type)
        .put("start", document.start?.let(::encodeTime))
        .put("end", document.end?.let(::encodeTime))
        .put("device", document.device?.value)
        .put("fileCreator", document.fileCreatorModelCode)
        .put("values", encodeValues(document.values))
        .put("points", JSONArray(document.points.map {
            JSONObject().put("time", it.time.toString()).put("values", encodeValues(it.values))
        }))
        .put("segments", JSONArray(document.segments.map {
            JSONObject().put("kind", it.kind).put("start", it.start?.toString()).put("end", it.end?.toString())
                .put("code", it.code).put("values", encodeValues(it.values))
                .put("categories", JSONArray(it.categories)).put("subtypes", JSONArray(it.subtypes))
        })).toString()

    fun decode(encoded: String): TrainingDocument {
        val json = JSONObject(encoded)
        require(json.getInt("schema") == 1)
        return TrainingDocument(json.string("type"), json.optJSONObject("start")?.let(::decodeTime),
            json.optJSONObject("end")?.let(::decodeTime), json.string("device")?.let(::DeviceRef),
            decodeValues(json.getJSONArray("values")),
            json.getJSONArray("points").objects().map {
                TrainingPoint(Instant.parse(it.getString("time")), decodeValues(it.getJSONArray("values")))
            },
            json.getJSONArray("segments").objects().map {
                TrainingSegment(it.getString("kind"), it.instant("start"), it.instant("end"),
                    it.string("code"), decodeValues(it.getJSONArray("values")),
                    it.getJSONArray("categories").ints(), it.getJSONArray("subtypes").ints())
            }, json.string("fileCreator"))
    }

    private fun encodeTime(time: TrainingTime) = JSONObject().put("utc", time.instant?.toString())
        .put("local", time.local?.toString()).put("offset", time.offset?.id)
    private fun decodeTime(json: JSONObject) = TrainingTime(json.instant("utc"),
        json.string("local")?.let(LocalDateTime::parse), json.string("offset")?.let(ZoneOffset::of))
    private fun encodeValues(values: List<TrainingValue>) = JSONArray(values.map {
        JSONObject().put("metric", it.metric).put("value", it.value).put("unit", it.unit).put("method", it.method.name)
    })
    private fun decodeValues(values: JSONArray) = values.objects().map {
        TrainingValue(it.getString("metric"), it.getDouble("value"), it.getString("unit"),
            TrainingMethod.valueOf(it.getString("method")))
    }

    private fun JSONObject.string(name: String) = opt(name) as? String
    private fun JSONObject.instant(name: String) = string(name)?.let(Instant::parse)
    private fun JSONArray.objects() = (0 until length()).map(::getJSONObject)
    private fun JSONArray.ints() = (0 until length()).map { opt(it) as? Int }
}
