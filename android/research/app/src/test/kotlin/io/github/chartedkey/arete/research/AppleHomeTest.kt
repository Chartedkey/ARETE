package io.github.chartedkey.arete.research

import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.decoder.Decoder
import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import org.junit.Assert.*
import org.junit.Test

class AppleHomeTest {
    @Test fun qrCodesRoundTripWithoutSecrets() {
        for (base in listOf(SIMPLE_URL, "http://arete-2.local:8743", "https://192.168.5.7:8743")) {
            for (feed in AppleFeed.entries) {
                val matrix = feed.qr(base)
                val square = BitMatrix(matrix.width - 8)
                for (x in 0 until square.width) for (y in 0 until square.height) {
                    if (matrix[x + 4, y + 4]) square.set(x,y)
                }
                val link = Decoder().decode(square).text
                assertEquals(feed.link(base), link)
                assertTrue(link.startsWith("com.HealthExport://automation?"))
                val fields = link.substringAfter('?').split("&").associate {
                    it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8")
                }
                assertEquals(feed.endpoint(base), fields["url"])
                assertEquals(feed.type, fields["datatype"])
                assertEquals("30", fields["syncquantity"])
                assertEquals("false", fields["enabled"])
                assertEquals("false", fields["aggregatedata"])
                assertFalse("headers" in fields)
            }
        }
        assertThrows(IllegalArgumentException::class.java) { AppleFeed.TRACE.link("$SIMPLE_URL/?token=1") }
    }

    @Test fun onlyMatchingVisibleAccessPointCanResume() {
        for (id in listOf(null, "", "02:00:00:00:00:00", "ff:ff:ff:ff:ff:ff", "hidden")) {
            assertNull(accessPointKey(id))
            assertFalse(sameHome(null, accessPointKey(id)))
        }
        val home = accessPointKey("aa:11:22:33:44:55")
        assertTrue(sameHome(home, accessPointKey("AA:11:22:33:44:55")))
        assertFalse(sameHome(home, accessPointKey("aa:11:22:33:44:56")))
        assertFalse(sameHome(home, null))
    }

    @Test fun authenticatedRoutes() {
        for (feed in AppleFeed.entries) {
            val post = "POST /apple/${feed.path} HTTP/1.1\r\nAuthorization: Bearer demo\r\n" +
                "Content-Type: application/json\r\nContent-Length: 2\r\n\r\n{}"
            var route: AppleFeed? = null
            fun request(key: String) = AppleHttp.serve(post.byteInputStream(), ByteArrayOutputStream(),
                sha256().digest(key.toByteArray()), { route = it }) { assertEquals("{}", it.reader().readText()) }
            assertEquals(401, request("wrong"))
            assertNull(route)
            assertEquals(200, request("demo"))
            assertEquals(feed, route)
        }
    }

    private val time = """"start":"2025-01-14 10:30:33 +0000","end":"2025-01-14 10:31:03 +0000""""
    private val sample = """{"data":{"ecg":[{$time,"source":"Demo","classification":"Source label",
        "samplingFrequency":512,"numberOfVoltageMeasurements":2,"averageHeartRate":65,"metadata":"skip-me",
        "voltageMeasurements":[{"date":"t","voltage":-1,"units":"mV"},{"date":"t","voltage":2,"units":"mV"}]}],
        "heartRateNotifications":[{$time,"type":"high","threshold":105,
        "heartRate":[{"hr":108,"units":"bpm","timestamp":{"start":"a","end":"b","interval":{"duration":1,"units":"s"}}}],
        "heartRateVariation":[{"hrv":35,"units":"ms","timestamp":[{"start":"a","end":"b"}]}]}]}}"""

    private fun parse(json: String) = buildList {
        AppleExport { _, name, _, row -> add(name to row) }.read(json.byteInputStream(), true)
    }

    @Test fun nestedPulseRemainsWithEventAndEcgKeepsSampleOrder() {
        val rows = parse(sample)
        assertEquals(listOf(ECG, ALERTS), rows.map { it.first })
        val ecg = rows.first().second
        assertEquals("Source label", ecg.detail)
        assertFalse(ecg.context.contains("skip-me"))
        val trace = cardiacDetails(ECG, ecg.context)
        assertEquals(listOf(-1.0, 2.0), trace.waveform)
        assertEquals("mV", trace.unit)
        val alert = rows.last().second
        assertEquals("high", alert.detail)
        assertTrue(alert.context.contains("108"))
        assertTrue(cardiacDetails(ALERTS, alert.context).lines.any { "35.0" in it && "ms" in it })
    }

    @Test fun incompleteOrMixedSignalsAreFlagged() {
        for (raw in listOf(sample.replace("Measurements\":2", "Measurements\":3"),
                sample.replaceFirst("mV", "V"))) {
            val trace = cardiacDetails(ECG, parse(raw).first().second.context)
            assertTrue(trace.waveform.isEmpty())
        }
        assertThrows(IllegalArgumentException::class.java) { parse(sample.replace("10:31", "09:31")) }
        assertThrows(IllegalArgumentException::class.java) { parse(sample.replace("$time,", "")) }
    }
}
