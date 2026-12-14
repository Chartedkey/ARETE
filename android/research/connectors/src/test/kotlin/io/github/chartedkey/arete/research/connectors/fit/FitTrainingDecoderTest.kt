package io.github.chartedkey.arete.research.connectors.fit

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.time.ZoneOffset

class FitTrainingDecoderTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun irregularRunningSamplesEnhancedFieldsAndLapsUseProfileUnits() {
        val document = checkNotNull(FitTrainingDecoder().decode(fixture()))
        val points = document.points
        assertEquals(2, points.size)
        assertEquals(7, points[1].time.epochSecond - points[0].time.epochSecond)
        assertEquals(156.0, points[0].values.single { it.metric == "heart_rate" }.value, 0.0)
        assertTrue(points[1].values.none { it.metric == "heart_rate" })
        assertEquals(3.21, points[0].values.single { it.metric == "speed" }.value, 0.0001)
        assertEquals(-10.0, points[0].values.single { it.metric == "altitude" }.value, 0.0001)
        assertEquals(-90.0, points[0].values.single { it.metric == "longitude" }.value, 0.0001)
        assertEquals(-5.0, points[0].values.single { it.metric == "temperature" }.value, 0.0)
        assertEquals(255.2, points[0].values.single { it.metric == "ground_contact_time" }.value, 0.0001)
        assertEquals(49.8, points[0].values.single { it.metric == "ground_contact_balance" }.value, 0.0001)
        assertEquals(953.5, points[0].values.single { it.metric == "step_length" }.value, 0.0001)
        assertEquals("running", document.type)
        assertEquals(1, document.segments.count { it.kind == "lap" })
        assertEquals(1, document.segments.count { it.kind == "timer_event" })
        assertEquals(Instant.ofEpochSecond(631065600 + START), document.start?.instant)
        assertNull(document.start?.offset)
        assertEquals(ZoneOffset.ofHours(-5), document.end?.offset)
        assertEquals("1:1234", document.fileCreatorModelCode)
    }

    @Test fun setsKeepWeightMissingAndKilogramsSeparateFromDisplayUnit() {
        val segments = checkNotNull(FitTrainingDecoder().decode(fixture())).segments
        val sets = segments.filter { it.kind == "active_set" }
        assertEquals(3, sets.size)
        assertEquals(6.0, sets[0].values.single { it.metric == "repetitions" }.value, 0.0)
        assertEquals(12.5, sets[0].values.single { it.metric == "weight" }.value, 0.0)
        assertEquals("kg", sets[0].values.single { it.metric == "weight" }.unit)
        assertEquals(listOf(10, null), sets[0].categories)
        assertEquals(listOf(7, 9), sets[0].subtypes)
        assertTrue(sets.drop(1).all { set -> set.values.none { it.metric == "weight" } })
        assertEquals(1, segments.count { it.kind == "rest" })
    }

    @Test fun compressedTimestampRolloverAndCadenceFollowProfileWithoutGuessingUnknownFields() {
        val fit = SyntheticFit()
        fit.define(0, 0, Field(0, 1, 2))
        fit.write(0, 4L to 1)
        val fields = arrayOf(Field(4, 1, 2), Field(53, 1, 2), Field(39, 2, 132), Field(83, 2, 132), Field(250, 1, 2))
        fit.define(1, 20, Field(253, 4, 134), *fields)
        fit.write(1, (START + 31) to 4, 88L to 1, 64L to 1, 725L to 2, 815L to 2, 199L to 1)
        fit.define(2, 20, *fields)
        fit.compressed(2, START + 33, 89L to 1, 255L to 1, 65535L to 2, 900L to 2, 200L to 1)
        fit.compressed(1, START + 37, 90L to 1, 255L to 1, 65535L to 2, 910L to 2, 201L to 1)
        val file = folder.newFile("protocol-02.fit").apply { writeBytes(fit.build(0x02)) }
        val points = checkNotNull(FitTrainingDecoder().decode(file)).points
        assertEquals(listOf(START + 31, START + 33, START + 37), points.map { it.time.epochSecond - 631065600 })
        val first = points.first().values.associateBy { it.metric }
        assertEquals(setOf("cadence", "cadence_fraction", "vertical_oscillation", "vertical_ratio"), first.keys)
        assertEquals("rpm", first.getValue("cadence").unit)
        assertEquals(88.0, first.getValue("cadence").value, 0.0)
        assertEquals(0.5, first.getValue("cadence_fraction").value, 0.0)
        assertEquals(72.5, first.getValue("vertical_oscillation").value, 0.0)
        assertEquals(8.15, first.getValue("vertical_ratio").value, 0.0)
        assertEquals(setOf("cadence", "vertical_ratio"), points.last().values.map { it.metric }.toSet())
        file.writeBytes(fit.build(0x30))
        assertNull(FitTrainingDecoder().decode(file))
    }

    @Test fun checksumAndTruncationRejectFileAndLeaveOriginalUntouched() {
        val file = fixture()
        val before = file.readBytes()
        assertNotNull(FitTrainingDecoder().decode(file))
        assertArrayEquals(before, file.readBytes())
        file.writeBytes(before.copyOf().apply { this[20] = (this[20].toInt() xor 1).toByte() })
        assertNull(FitTrainingDecoder().decode(file))
        file.writeBytes(before.copyOf(before.size - 1))
        assertNull(FitTrainingDecoder().decode(file))
    }

    private fun fixture(): File {
        val fit = SyntheticFit()
        fit.define(0, 0, Field(0, 1, 0), Field(1, 2, 132), Field(2, 2, 132))
        fit.write(0, 4L to 1, 1L to 2, 1234L to 2)
        fit.define(1, 20, Field(253, 4, 134), Field(1, 4, 133), Field(3, 1, 2),
            Field(6, 2, 132), Field(73, 4, 134), Field(78, 4, 134), Field(13, 1, 1),
            Field(41, 2, 132), Field(84, 2, 132), Field(85, 2, 132))
        fit.write(1, START to 4, -1073741824L to 4, 156L to 1, 3110L to 2, 3210L to 4, 2450L to 4,
            -5L to 1, 2552L to 2, 4980L to 2, 9535L to 2)
        fit.write(1, (START + 7) to 4, 2147483647L to 4, 255L to 1, 3005L to 2, 0xffffffffL to 4,
            0xffffffffL to 4, 127L to 1, 65535L to 2, 65535L to 2, 65535L to 2)
        fit.define(2, 18, Field(253, 4, 134), Field(2, 4, 134), Field(5, 1, 0), Field(8, 4, 134))
        fit.write(2, (START + 60) to 4, START to 4, 1L to 1, 60000L to 4)
        fit.define(3, 19, Field(253, 4, 134), Field(2, 4, 134), Field(9, 4, 134))
        fit.write(3, (START + 60) to 4, START to 4, 15000L to 4)
        fit.define(4, 21, Field(253, 4, 134), Field(0, 1, 0), Field(1, 1, 0))
        fit.write(4, (START + 60) to 4, 0L to 1, 4L to 1)
        fit.define(5, 34, Field(253, 4, 134), Field(5, 4, 134))
        fit.write(5, (START + 60) to 4, (START + 60 - 18000) to 4)
        fit.define(6, 225, Field(0, 4, 134), Field(3, 2, 132), Field(4, 2, 132),
            Field(5, 1, 2), Field(6, 4, 134), Field(7, 4, 132), Field(8, 4, 132), Field(9, 2, 132))
        for ((i, weight) in listOf(200L, 0L, 65535L, 65535L).withIndex()) {
            fit.write(6, 1000L to 4, 6L to 2, weight to 2, (if (i == 3) 0L else 1L) to 1,
                (START + i) to 4, 10L to 2, 65535L to 2, 7L to 2, 9L to 2, 2L to 2)
        }
        return folder.newFile("synthetic.fit").apply { writeBytes(fit.build()) }
    }

    private data class Field(val id: Int, val size: Int, val type: Int)
    private class SyntheticFit {
        private val data = ByteArrayOutputStream()
        fun define(local: Int, message: Int, vararg fields: Field) {
            data.write(0x40 or local)
            data.write(0)
            data.write(0)
            data.little(message.toLong(), 2)
            data.write(fields.size)
            for (field in fields) {
                data.write(field.id)
                data.write(field.size)
                data.write(field.type)
            }
        }

        fun write(local: Int, vararg fields: Pair<Long, Int>) {
            data.write(local)
            for ((value, size) in fields) data.little(value, size)
        }

        fun compressed(local: Int, timestamp: Long, vararg fields: Pair<Long, Int>) {
            data.write(0x80 or (local shl 5) or (timestamp.toInt() and 31))
            for ((value, size) in fields) data.little(value, size)
        }

        fun build(protocol: Int = 0x20): ByteArray = ByteArrayOutputStream().apply {
            write(12)
            write(protocol)
            little(2100, 2)
            little(data.size().toLong(), 4)
            write(".FIT".encodeToByteArray())
            write(data.toByteArray())
            var crc = 0
            for (byte in toByteArray()) {
                crc = crc xor (byte.toInt() and 255)
                repeat(8) { crc = (crc ushr 1) xor if (crc and 1 == 1) 0xa001 else 0 }
            }
            little(crc.toLong(), 2)
        }.toByteArray()

        private fun ByteArrayOutputStream.little(value: Long, size: Int) {
            repeat(size) { write((value shr (8 * it)).toInt() and 255) }
        }
    }

    private companion object { const val START = 1100000000L }
}
