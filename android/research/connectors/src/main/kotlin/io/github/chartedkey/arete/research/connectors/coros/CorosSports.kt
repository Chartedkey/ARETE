package io.github.chartedkey.arete.research.connectors.coros

import io.github.chartedkey.arete.research.core.*
import java.security.MessageDigest
import java.time.LocalDate
import org.json.JSONObject

private val record = Regex("""^\d+[.)]\s+Sport\((\d{1,8})\)\s+[—–-]\s+(\d{4}-\d{2}-\d{2})(?:\s*\|\s*(?:Label ID|labelId):\s*([\w-]{1,128}))?$""")
private val total = Regex("""\((\d+) records?\)""")
private val duration = Regex("""Duration:\s*(\d{1,3}):([0-5]\d):([0-5]\d(?:\.\d+)?)""")
private val distance = Regex("""Distance:\s*(\d+(?:\.\d+)?)\s*(km|m)""")
private val identifier = Regex("""(?i)Label *ID:\s*([\w-]{1,128})""")

private fun summary(day: LocalDate, sport: String, label: String?, seconds: Double, meters: Double?): TrainingSummary {
    require(sport.matches(Regex("[0-9]{1,8}")) && seconds > 0 && (meters == null || meters >= 0))
    require(label == null || label.matches(Regex("[a-zA-Z0-9_-]{1,128}")))
    val values = buildList {
        add(TrainingValue("duration", seconds, "s", TrainingMethod.RECORDED))
        if (meters != null) add(TrainingValue("distance", meters, "m", TrainingMethod.RECORDED))
    }
    // Without labelId, only identical summaries can be matched. Never use a list position as an ID.
    val identity = if (label != null) "id/$label" else "summary/$day/$sport/$seconds/$meters"
    val id = MessageDigest.getInstance("SHA-256").digest(identity.encodeToByteArray()).joinToString("") { "%02x".format(it) }
    val doc = TrainingDocument(type = "COROS · Sport($sport)", values = values, calendarDate = day,
        sourceAttribution = OriginAttribution(platform = "COROS MCP", family = CorosResource.SPORTS.tool,
            classification = if (label == null) "summary_fingerprint" else "provider_id"))
    val original = cleanRecord(id, JSONObject().put("date", day.toString()).put("sportType", sport)
        .put("durationSeconds", seconds).put("distanceMeters", meters).put("tool", CorosResource.SPORTS.tool))
    return TrainingSummary(id, doc, TrainingProviderRecord(doc, original, "COROS MCP/1"))
}

internal fun sportJson(day: LocalDate, row: JSONObject) = summary(day, row.get("sportType").toString(),
    if (row.isNull("labelId")) null else row.get("labelId").toString(), (row.get("durationSeconds") as Number).toDouble(),
    if (row.isNull("distanceMeters")) null else (row.get("distanceMeters") as Number).toDouble())

internal fun sportText(block: String): List<TrainingSummary> {
    val lines = block.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
    val header = lines.firstOrNull()?.takeIf { it.startsWith("Sport Records") }
    val count = header?.let { total.find(it)?.groupValues?.get(1)?.toInt() }
    val rows = if (header == null) lines else lines.drop(1)
    val starts = rows.indices.filter { record.matches(rows[it]) }
    require(count == null || count == starts.size)
    if (starts.isEmpty()) {
        require(count == 0 && rows.isEmpty())
        return emptyList()
    }
    require(starts.first() == 0)
    return starts.mapIndexed { index, offset ->
        val fields = record.matchEntire(rows[offset])!!.groupValues
        var seconds: Double? = null
        var meters: Double? = null
        var label = fields[3].ifEmpty { null }
        for (line in rows.subList(offset + 1, starts.getOrNull(index + 1) ?: rows.size)) {
            require(!line.first().isDigit())
            for (part in line.split('|').map(String::trim)) {
                when {
                    part.startsWith("Duration:") -> {
                        require(seconds == null)
                        val (_, h, m, s) = requireNotNull(duration.matchEntire(part)).groupValues
                        seconds = h.toInt() * 3600 + m.toInt() * 60 + s.toDouble()
                    }
                    part.startsWith("Distance:") -> {
                        require(meters == null)
                        val (_, value, unit) = requireNotNull(distance.matchEntire(part)).groupValues
                        meters = value.toBigDecimal().movePointRight(if (unit == "km") 3 else 0).toDouble()
                    }
                    identifier.matches(part) -> {
                        require(label == null)
                        label = identifier.matchEntire(part)!!.groupValues[1]
                    }
                }
            }
        }
        summary(corosDate(fields[2]), fields[1], label, requireNotNull(seconds), meters)
    }
}
