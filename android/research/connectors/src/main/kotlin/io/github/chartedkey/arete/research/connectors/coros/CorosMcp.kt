package io.github.chartedkey.arete.research.connectors.coros

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive
import org.json.JSONArray
import org.json.JSONObject

/** Future collectors must supply the local connection they intend to read. */
interface CorosReader {
    suspend fun read(connection: io.github.chartedkey.arete.research.core.ConnectionId, tool: String, arguments: JSONObject): JSONObject
}

internal val readable = setOf(
    "queryDevices", "querySportRecords", "getActivityDetail", "queryActivityLapData", "downloadActivityFitFiles",
    "queryDailyHealthData", "querySleepOverview", "querySleepHrv", "queryAvgHeartRate", "queryRestingHeartRate",
    "queryStressLevel", "queryHealthCheckTimeSeries", "queryStressTimeSeries", "queryRecoveryStatus",
    "queryTrainingLoadAssessment", "queryFitnessAssessmentOverview",
)

private fun valid(schema: JSONObject, value: Any, depth: Int = 0): Boolean {
    if (depth > 8 || listOf("oneOf", "anyOf", "allOf", "not", "\$ref").any(schema::has)) return false
    if (schema.has("const") && schema.get("const") != value) return false
    if (value is Number && (!value.toDouble().isFinite() ||
        value.toDouble() < schema.optDouble("minimum", Double.NEGATIVE_INFINITY) ||
        value.toDouble() > schema.optDouble("maximum", Double.POSITIVE_INFINITY))) return false
    if (value is String && value.length !in schema.optInt("minLength", 0)..schema.optInt("maxLength", Int.MAX_VALUE)) return false
    if (value is JSONArray && value.length() !in schema.optInt("minItems", 0)..schema.optInt("maxItems", Int.MAX_VALUE)) return false
    val choices = schema.optJSONArray("enum")
    if (choices != null && (0 until choices.length()).none { choices.get(it) == value }) return false
    return when (schema.optString("type")) {
        "object" -> {
            if (value !is JSONObject) return false
            if (schema.optJSONArray("required")?.strings()?.any { !value.has(it) } == true) return false
            val properties = schema.optJSONObject("properties")
            value.keys().asSequence().all { key ->
                val child = properties?.optJSONObject(key) ?: return@all false
                valid(child, value.get(key), depth + 1)
            }
        }
        "array" -> value is JSONArray && (0 until value.length()).all {
            valid(schema.getJSONObject("items"), value.get(it), depth + 1)
        }
        "string" -> value is String
        "integer" -> value is Int || value is Long
        "number" -> value is Number
        "boolean" -> value is Boolean
        else -> false
    }
}

internal fun sseResult(body: String, id: Int): JSONObject? =
    body.replace("\r\n", "\n").splitToSequence("\n\n").mapNotNull { event ->
        val data = event.lineSequence().filter { it.startsWith("data:") }.joinToString("\n") { it.drop(5).trimStart() }
        if (data.isBlank()) null else json(data)
    }.firstOrNull { it.opt("id") == id }

enum class CorosMcpStage { INITIALIZE, INITIALIZED, TOOLS_LIST, TOOL_CALL, DEVICE_FORMAT }

data class CorosMcpFailure(val stage: CorosMcpStage, val httpStatus: Int?, val problem: CorosProblem)

internal class Mcp(private val http: CorosTransport, private val grant: Grant) {
    init { expect(!grant.needsConfirmation && !grant.rotationPending, CorosProblem.ACCOUNT_MISMATCH) }
    private var stage = CorosMcpStage.INITIALIZE
    private var httpStatus: Int? = null
    fun failure(problem: CorosProblem) = CorosMcpFailure(stage, httpStatus, problem)

    private var session: String? = null
    private var version: String? = null
    private var sequence = 0
    private val url = trustedIssuer(grant.client.issuer) + "/mcp"
    private val tools = linkedMapOf<String, JSONObject>()

    private suspend fun rpc(method: String, params: JSONObject, notify: Boolean = false): JSONObject {
        val body = JSONObject().put("jsonrpc", "2.0").put("method", method).put("params", params)
        if (!notify) body.put("id", ++sequence)
        httpStatus = null
        val reply = http.send(Request(url, body.toString(), bearer = grant.access, protocol = version,
            session = session, responseId = sequence.takeUnless { notify }))
        httpStatus = reply.status.takeIf { it in 100..599 }
        reply.checked()
        reply.session?.let {
            expect(it.length in 1..512 && it.all { char -> char.code in 33..126 })
            if (method == "initialize") session = it else expect(it == session)
        }
        if (notify) return JSONObject()
        val result = if (reply.sse) {
            sseResult(reply.body, sequence) ?: throw CorosFailure(CorosProblem.PROTOCOL)
        } else json(reply.body)
        expect(result.opt("id") == sequence && result.optString("jsonrpc") == "2.0" && !result.has("error"))
        return result.optJSONObject("result") ?: throw CorosFailure(CorosProblem.PROTOCOL)
    }

    suspend fun discover(): Set<String> {
        val init = rpc("initialize", JSONObject().put("protocolVersion", "2025-06-18")
            .put("capabilities", JSONObject()).put("clientInfo", JSONObject().put("name", "ARETE Research").put("version", "0.4.2")))
        version = init.string("protocolVersion")
        expect(version in setOf("2025-03-26", "2025-06-18", "2025-11-25"))
        // COROS's stateless login helper goes directly from initialize to tools/list.
        if (session != null) {
            stage = CorosMcpStage.INITIALIZED
            rpc("notifications/initialized", JSONObject(), notify = true)
        }
        stage = CorosMcpStage.TOOLS_LIST
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        repeat(32) {
            val result = rpc("tools/list", JSONObject().put("cursor", cursor))
            val list = result.getJSONArray("tools")
            for (i in 0 until list.length()) {
                val tool = list.getJSONObject(i)
                val name = tool.string("name")
                if (name !in readable) continue
                val schema = tool.optJSONObject("inputSchema") ?: continue
                val hints = tool.optJSONObject("annotations")
                if (schema.optString("type") != "object" || hints?.optBoolean("destructiveHint") == true ||
                    hints?.optBoolean("readOnlyHint", true) == false) continue
                expect(tools.put(name, schema) == null)
            }
            if (result.isNull("nextCursor") || result.optString("nextCursor").isBlank()) return tools.keys.toSet()
            cursor = result.string("nextCursor")
            expect(seen.add(result.string("nextCursor")))
        }
        throw CorosFailure(CorosProblem.PROTOCOL)
    }

    suspend fun call(name: String, arguments: JSONObject): JSONObject {
        stage = CorosMcpStage.TOOL_CALL
        httpStatus = null
        val schema = tools[name] ?: throw CorosFailure(CorosProblem.TOOL_UNAVAILABLE)
        expect(name in readable && valid(schema, arguments), CorosProblem.TOOL_UNAVAILABLE)
        val result = rpc("tools/call", JSONObject().put("name", name).put("arguments", arguments))
        expect(!result.optBoolean("isError"))
        return result
    }

    suspend fun devices(): List<String?> {
        val result = call("queryDevices", JSONObject())
        stage = CorosMcpStage.DEVICE_FORMAT
        return deviceModels(result)
    }

    suspend fun close() {
        val id = session ?: return
        if (!kotlinx.coroutines.currentCoroutineContext().isActive) return
        session = null
        try {
            http.send(Request(url, bearer = grant.access, protocol = version, session = id, method = "DELETE"))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: CorosFailure) {
            // Session termination is optional. HTTP streams are closed independently.
        }
    }
}

internal fun deviceModels(result: JSONObject): List<String?> {
    fun devices(value: Any?, depth: Int): JSONArray? {
        if (depth > 4) return null
        if (value is JSONArray) return value
        if (value !is JSONObject) return null
        for (key in listOf("devices", "deviceList", "data", "list", "result")) {
            devices(value.opt(key), depth + 1)?.let { return it }
        }
        return null
    }
    var rows = devices(result.opt("structuredContent"), 0)
    if (rows == null) {
        val content = result.optJSONArray("content") ?: throw CorosFailure(CorosProblem.PROTOCOL)
        for (i in 0 until content.length()) {
            val item = content.getJSONObject(i)
            if (item.optString("type") != "text") continue
            val text = item.string("text").trim()
            rows = when {
                text.startsWith("[") -> JSONArray(text)
                text.startsWith("{") -> devices(json(text), 0)
                else -> null
            }
            if (rows != null) break
        }
    }
    val devices = rows ?: throw CorosFailure(CorosProblem.PROTOCOL)
    expect(devices.length() <= 128)
    return (0 until devices.length()).map { index ->
        val device = devices.getJSONObject(index)
        listOf("model", "deviceModel", "modelName", "deviceName", "name").firstNotNullOfOrNull { field ->
            (device.opt(field) as? String)?.trim()?.takeIf { it.length in 1..100 && it.none(Char::isISOControl) }
        }
    }
}
