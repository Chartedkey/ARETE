package io.github.chartedkey.arete.research.connectors.fit

import io.github.chartedkey.arete.research.core.*
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONException
import org.mozilla.javascript.BaseFunction
import org.mozilla.javascript.Context
import org.mozilla.javascript.ContextFactory
import org.mozilla.javascript.Function
import org.mozilla.javascript.RhinoException
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.ScriptableObject
import org.mozilla.javascript.Undefined
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.TimeUnit

/** Offline, interpreted JavaScript with no host objects, classes, network, or filesystem exposed to the reader. */
class FitTrainingDecoder {
    val version = "fit-file-parser/6.2.12+arete-fields/3"
    private val source by lazy {
        "var exports = {};\n" + resource("fit-file-parser-6.2.12.js") + "\n" + resource("fields.js")
    }

    /** Must be called on a cancellable IO thread. Null means decoding failed, not an empty activity. */
    fun decode(file: File): TrainingDocument? {
        return try {
            val length = file.length()
            if (length !in 14..MAX_INPUT.toLong()) return null
            val bytes = ByteArray(length.toInt())
            DataInputStream(file.inputStream()).use {
                it.readFully(bytes)
                if (it.read() != -1) return null
            }
            val stopAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
            val points = ArrayList<TrainingPoint>()
            val names = HashMap<String, String>()
            val output = Budget(stopAt).call { context ->
                val scope = context.initSafeStandardObjects()
                context.evaluateString(scope, source, "research-fit", 1, null)
                val project = ScriptableObject.getProperty(scope, "projectFit") as Function
                // Receive bounded batches rather than materializing an entire activity in Rhino and JSON twice.
                val emit = object : BaseFunction(scope, ScriptableObject.getFunctionPrototype(scope)) {
                    override fun call(cx: Context, scope: Scriptable, thisObj: Scriptable, args: Array<out Any>): Any {
                        val batch = JSONArray(Context.toString(args.single()))
                        for (i in 0 until batch.length()) {
                            val row = batch.getJSONObject(i)
                            val time = checkNotNull(row.instant("time"))
                            points.add(TrainingPoint(time, row.values(names)))
                        }
                        return Undefined.instance
                    }
                }
                project.call(context, scope, scope, arrayOf(Base64.getEncoder().encodeToString(bytes), bytes.size, emit))
                    .let(Context::toString)
            }
            normalize(JSONObject(output), points)
        } catch (_: RhinoException) {
            null
        } catch (_: DecodeBudgetExceeded) {
            null
        } catch (_: IOException) {
            null
        } catch (_: JSONException) {
            null
        }
    }

    private fun resource(name: String): String =
        checkNotNull(javaClass.getResourceAsStream("/research-fit/$name")).bufferedReader().use { it.readText() }

    private class Budget(private val stopAt: Long) : ContextFactory() {
        override fun makeContext(): Context = super.makeContext().apply {
            languageVersion = Context.VERSION_ES6
            isInterpretedMode = true
            maximumInterpreterStackDepth = 100
            instructionObserverThreshold = 10_000
            setClassShutter { false }
        }

        override fun observeInstructionCount(context: Context, instructionCount: Int) {
            if (Thread.currentThread().isInterrupted || System.nanoTime() >= stopAt) throw DecodeBudgetExceeded()
        }
    }

    private class DecodeBudgetExceeded : RuntimeException()
    private companion object { const val MAX_INPUT = 8 * 1024 * 1024 }
}

private fun normalize(json: JSONObject, points: List<TrainingPoint>): TrainingDocument {
    val sessions = json.objects("sessions")
    val clocks = json.objects("activityClocks").map { clock ->
        val utc = clock.instant("messageTime")
        val wall = clock.instant("local")
        val offset = if (utc != null && wall != null) {
            Duration.between(utc, wall).seconds.takeIf { it in -64800..64800 && it % 60 == 0L }
                ?.let { ZoneOffset.ofTotalSeconds(it.toInt()) }
        } else null
        TrainingTime(utc, wall?.let { LocalDateTime.ofInstant(it, ZoneOffset.UTC) }, offset)
    }
    val rawSport = sessions.mapNotNull { it.opt("sport") as? Number }.map { it.toInt() }.distinct().singleOrNull()
    val creator = json.optJSONArray("fileCreator")?.let { "${it.getInt(0)}:${it.getInt(1)}" }
    val sessionSegments = sessions.map { it.interval("session") }
    val laps = json.objects("laps").map { it.interval("lap") }
    val sets = json.objects("sets").map {
        it.interval(when ((it.opt("code") as? Number)?.toInt()) {
            0 -> "rest"
            1 -> "active_set"
            else -> "set"
        }, isSet = true)
    }
    val events = json.objects("events").map {
        val time = it.instant("messageTime")
        it.segment("timer_event", null, time, time, TrainingTimeBasis.MESSAGE_TIMESTAMP)
    }
    val start = bounds(sessionSegments, laps, points, first = true)
    val end = bounds(sessionSegments, laps, points, first = false)
    return TrainingDocument(
        type = rawSport?.let { when (it) {
            1 -> "running"
            2 -> "cycling"
            5 -> "swimming"
            11 -> "walking"
            15 -> "rowing"
            else -> "fit_sport_$it"
        } },
        start = start?.localized(clocks),
        end = end?.takeUnless { start != null && it.instant < start.instant }?.localized(clocks),
        values = sessions.singleOrNull()?.values().orEmpty(),
        points = points,
        segments = sessionSegments + laps + sets + events,
        fileCreatorModelCode = creator,
        activityClocks = clocks,
    )
}

private fun JSONObject.interval(kind: String, isSet: Boolean = false): TrainingSegment {
    val start = instant("start")
    val message = instant("messageTime")
    val elapsed = (opt("elapsedMs") as? Number)?.toLong()
    val calculated = if (start != null && elapsed != null) start.plusMillis(elapsed) else null
    // A summary timestamp can be written at any point in the activity. Retain it independently.
    val fallback = message?.takeIf { !isSet && start != null && it > start }
    val basis = when {
        calculated != null -> if (isSet) TrainingTimeBasis.SET_DURATION else TrainingTimeBasis.ELAPSED_TIME
        fallback != null -> TrainingTimeBasis.MESSAGE_TIMESTAMP
        else -> null
    }
    return segment(kind, start, calculated ?: fallback, message, basis)
}

private fun JSONObject.segment(kind: String, start: Instant?, end: Instant?, message: Instant?,
                               endBasis: TrainingTimeBasis?) = TrainingSegment(
    kind, start, end, (opt("code") as? Number)?.toInt()?.toString(), values(), ints("categories"), ints("subtypes"),
    message, start?.let { TrainingTimeBasis.START_TIME }, endBasis,
)

private data class FitBoundary(val instant: Instant, val basis: TrainingTimeBasis) {
    fun localized(clocks: List<TrainingTime>): TrainingTime {
        val offset = clocks.fitOffsetAt(instant)
        return TrainingTime(instant, offset?.let { LocalDateTime.ofInstant(instant, it) }, offset, basis)
    }
}

private fun bounds(sessions: List<TrainingSegment>, laps: List<TrainingSegment>, points: List<TrainingPoint>,
                   first: Boolean): FitBoundary? {
    fun boundary(segment: TrainingSegment) = if (first) segment.start else segment.end
    fun edge(values: Iterable<Instant>) = if (first) values.minOrNull() else values.maxOrNull()
    val fromSessions = sessions.mapNotNull(::boundary)
    if (fromSessions.isNotEmpty() && fromSessions.size == sessions.size) {
        val selected = checkNotNull(edge(fromSessions))
        val fallback = !first && sessions.filter { it.end == selected }.all { it.endBasis == TrainingTimeBasis.MESSAGE_TIMESTAMP }
        return FitBoundary(selected, if (fallback) TrainingTimeBasis.MESSAGE_TIMESTAMP else TrainingTimeBasis.SESSIONS)
    }
    val fromLaps = laps.mapNotNull(::boundary)
    val lapEdge = edge(fromLaps)
    val recordEdge = if (first) points.minOfOrNull { it.time } else points.maxOfOrNull { it.time }
    val best = edge(fromSessions + listOfNotNull(lapEdge, recordEdge)) ?: return null
    val basis = when (best) {
        lapEdge -> TrainingTimeBasis.LAPS
        recordEdge -> TrainingTimeBasis.RECORDS
        else -> TrainingTimeBasis.SESSIONS
    }
    return FitBoundary(best, basis)
}

private fun JSONObject.instant(key: String) = (opt(key) as? Number)?.toLong()?.let(Instant::ofEpochMilli)
private fun JSONObject.objects(key: String): List<JSONObject> = optJSONArray(key).let { values ->
    if (values == null) emptyList() else (0 until values.length()).map(values::getJSONObject)
}
private fun JSONObject.ints(key: String): List<Int?> = optJSONArray(key).let { values ->
    if (values == null) emptyList() else (0 until values.length()).map { (values.opt(it) as? Number)?.toInt() }
}

private fun JSONObject.values(names: MutableMap<String, String> = HashMap()): List<TrainingValue> {
    val metrics = optJSONObject("metrics") ?: return emptyList()
    return metrics.keys().asSequence().mapNotNull { id ->
        val pair = metrics.getJSONArray(id)
        val value = pair.getDouble(0)
        if (!value.isFinite()) return@mapNotNull null
        val method = when (id) {
            "training_effect_aerobic", "training_effect_anaerobic", "training_load", "energy" -> TrainingMethod.DEVICE_ESTIMATE
            else -> TrainingMethod.RECORDED
        }
        val unit = pair.getString(1)
        TrainingValue(names.getOrPut(id) { id }, value, names.getOrPut(unit) { unit }, method)
    }.toList()
}
