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
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.TimeUnit

/** Offline, interpreted JavaScript with no host objects, classes, network, or filesystem exposed to the reader. */
class FitTrainingDecoder {
    val version = "fit-file-parser/6.2.12+arete-fields/2"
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
    val start = sessions.mapNotNull { it.instant("start") }.minOrNull()
    val end = sessions.mapNotNull { it.instant("end") }.maxOrNull()
    val wall = json.optJSONObject("wallTime")
    val offset = wall?.takeIf { end != null && it.instant("end") == end }?.optInt("offset")
        ?.let(ZoneOffset::ofTotalSeconds)
    val rawSport = sessions.mapNotNull { it.opt("sport") as? Number }.map { it.toInt() }.distinct().singleOrNull()
    val creator = json.optJSONArray("fileCreator")?.let { "${it.getInt(0)}:${it.getInt(1)}" }
    val sessionSegments = sessions.map { it.segment("session") }
    val laps = json.objects("laps").map { it.segment("lap") }
    val sets = json.objects("sets").map {
        it.segment(when (it.opt("code")) {
            0 -> "rest"
            1 -> "active_set"
            else -> "set"
        })
    }
    val events = json.objects("events").map { it.segment("timer_event") }
    return TrainingDocument(
        type = rawSport?.let { when (it) {
            1 -> "running"
            2 -> "cycling"
            5 -> "swimming"
            11 -> "walking"
            15 -> "rowing"
            else -> "fit_sport_$it"
        } },
        start = start?.let { TrainingTime(it, null, null) },
        end = end?.let { TrainingTime(it, offset?.let { zone -> it.atOffset(zone).toLocalDateTime() }, offset) },
        values = sessions.singleOrNull()?.values().orEmpty(),
        points = points,
        segments = sessionSegments + laps + sets + events,
        fileCreatorModelCode = creator,
    )
}

private fun JSONObject.segment(kind: String) = TrainingSegment(kind, instant("start"), instant("end"),
    (opt("code") as? Number)?.toString(), values(), ints("categories"), ints("subtypes"))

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
