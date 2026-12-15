package io.github.chartedkey.arete.research.connectors.coros

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CorosDevicesTest {
    private fun text(vararg blocks: String) = JSONObject().put("content", JSONArray(blocks.map {
        JSONObject().put("type", "text").put("text", it)
    }))

    @Test fun readsMultipleIndividualDevicesAndJsonBlocks() {
        val body = text("""{"deviceName":"Synthetic A"}""",
            "```json\n" + """{"deviceInfo":{"modelName":"Synthetic B"}}""" + "\n```",
            """[{"deviceModel":"Synthetic C"}]""")
        assertEquals(listOf("Synthetic A", "Synthetic B", "Synthetic C"), decodeDevices(body).models)
    }

    @Test fun prefersStructuredAndAcceptsNestedJsonWithinKnownContainers() {
        val result = text("""[{"model":"duplicate"}]""").put("structuredContent",
            JSONObject().put("data", """{"deviceInfoList":[{"deviceName":"Synthetic A"},{"unknown":true}]}"""))
        assertEquals(listOf("Synthetic A", null), decodeDevices(result).models)
        assertEquals(listOf("Synthetic B"), decodeDevices(text("""{"result":{"device":{"name":"Synthetic B"}}}""")).models)
    }

    @Test fun unknownContentAndIdentifiersAreNotModelsOrEmptyLists() {
        for (input in listOf(text(), text("private-value"), text("""{"name":"private-value"}"""),
            text("""["private-value"]"""), text("""{"success":false,"data":[]}"""), text("{malformed"),
            text("""{"devices":[]} trailing"""), text("""{"deviceName":"Synthetic A"}""", "private-value"))) {
            val result = decodeDevices(input)
            assertNull(result.models)
            assertFalse(result.format.name.contains("private-value"))
        }
        assertEquals(listOf(null), decodeDevices(text("""[{"deviceId":"private-value"}]""")).models)
        assertEquals(emptyList<String>(), decodeDevices(text("[]")).models)
    }

    @Test fun boundsApplyToAggregateAndNestedData() {
        val list = JSONArray(List(65) { JSONObject().put("model", "Synthetic") }).toString()
        assertEquals(DeviceFormat.LIMIT, decodeDevices(text(list, list)).format)
        assertEquals(DeviceFormat.LIMIT, decodeDevices(text("""{"data":""".repeat(8) + "[]" + "}".repeat(8))).format)
    }
}
