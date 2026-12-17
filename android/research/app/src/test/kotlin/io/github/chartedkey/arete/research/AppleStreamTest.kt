package io.github.chartedkey.arete.research

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.SequenceInputStream
import java.util.Collections
import org.junit.Assert.*
import org.junit.Test

class AppleStreamTest {
    private val point = """{"date":"2025-02-11 20:00:00 +0100","qty":1.5}"""
    private fun series(size: Int, sample: String = point): InputStream {
        val chunk = ",$sample".toByteArray()
        val repeated = object : InputStream() {
            var n = 0
            override fun read(): Int =
                if (n >= chunk.size * (size - 1)) -1 else chunk[n++ % chunk.size].toInt() and 255
        }
        return SequenceInputStream("$sample".byteInputStream(), repeated)
    }

    private fun document(rows: Int, sample: String = point): InputStream {
        // Metadata before and after the measurements in the same request.
        val parts = listOf(
            """{"data":{"metrics":[{"name":"basal_energy_burned","units":"kJ","data":[""".byteInputStream(),
            series(rows, sample),
            """]},{"data":[""".byteInputStream(), series(rows, sample),
            """],"units":"kJ","name":"active_energy"}]}}""".byteInputStream()
        )
        return SequenceInputStream(Collections.enumeration(parts))
    }

    @Test fun twoFullDaysInTwoSeriesWithoutAggregation() {
        var received = 0
        val parser = AppleExport { group, _, unit, row ->
            assertEquals(AppleGroup.HEALTH, group)
            assertEquals("kJ", unit)
            assertEquals(1.5, row.amount, 0.0)
            received++
        }
        var progress = 0
        parser.progress = { progress = it }
        parser.read(document(172_800), false)
        assertEquals(345600, received)
        assertEquals(340000, progress)
        assertEquals(0, parser.skipped)
    }

    @Test fun badMeasurementsStayLocalAndPrivate() {
        val raw = """{"data":{"metrics":[
           {"name":"height","units":"m","data":[$point,null,{"date":"secret","qty":1},$point]},
           {"data":[{"date":"2025-02-11T00:00:00Z","qty":"bad"},$point],"units":"kg","name":"weight_body_mass"},
           {"name":"secret","units":"x","data":[$point]},
           {"name":"protein","units":"g","data":[{"qty":{}},$point]}
        ]}}"""
        val names = mutableListOf<String>()
        val parser = AppleExport { _, name, _, _ -> names += name }
        parser.read(raw.byteInputStream(), true)
        assertEquals(listOf("height", "height", "weight_body_mass", "protein"), names)
        assertEquals(5, parser.skipped)
        assertEquals(9, parser.count)
        assertTrue("height" in parser.warnings && "weight_body_mass" in parser.warnings)
        assertFalse("secret" in parser.warnings)
    }

    @Test fun noSilentTruncationAtTheTotalLimit() {
        val parser = AppleExport { _, _, _, _ -> fail() }
        assertThrows(AppleLimit::class.java) {
            parser.read(document(MAX_APPLE_ROWS / 2 + 1, "null"), false)
        }
        val request = "POST /apple/health HTTP/1.1\r\nAuthorization: Bearer demo\r\n" +
            "Content-Type: application/json\r\nContent-Length: 2\r\n\r\n{}"
        val output = ByteArrayOutputStream()
        assertEquals(413, AppleHttp.serve(request.byteInputStream(), output, sha256().digest("demo".toByteArray())) {
            throw AppleLimit("private detail")
        })
        assertFalse(output.toString().contains("private detail"))
    }

    @Test fun damagedLateMetadataOrDuplicateKeyAborts() {
        for (tail in listOf("", ""","data":[]""", ""","name":"height","name":"height","units":"m"""")) {
            val raw = """{"data":{"metrics":[{"data":[$point]$tail}]}}"""
            assertThrows(IllegalArgumentException::class.java) {
                AppleExport { _, _, _, _ -> fail() }.read(raw.byteInputStream(), true)
            }
        }
    }
}
