package io.github.chartedkey.arete.research.connectors.fit

import io.github.chartedkey.arete.research.core.TrainingTimeBasis
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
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
        assertEquals(ZoneOffset.ofHours(-5), document.start?.offset)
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
        val document = checkNotNull(FitTrainingDecoder().decode(file))
        val points = document.points
        assertEquals(TrainingTimeBasis.RECORDS, document.end?.basis)
        assertEquals(instant(START + 37), document.end?.instant)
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

    @Test fun sessionTimestampAtStartDoesNotCollapseElapsedIntervalAndLap() {
        val start = Instant.parse("2026-12-13T16:27:38Z")
        val end = Instant.parse("2026-12-13T17:28:53Z")
        val fit = temporalFit()
        fit.summary(1, 18, fitSeconds(start), fitSeconds(start), 3_675_000, 3_500_000)
        fit.summary(2, 19, fitSeconds(start), fitSeconds(start), 3_675_000, 3_500_000)
        val document = decode(fit)
        assertEquals(start, document.start?.instant)
        assertEquals(end, document.end?.instant)
        assertEquals(3500.0, document.values.single { it.metric == "duration" }.value, 0.0)
        assertEquals(3675.0, document.values.single { it.metric == "elapsed_time" }.value, 0.0)
        for (segment in document.segments) {
            assertEquals(start, segment.start)
            assertEquals(end, segment.end)
            assertEquals(start, segment.messageTimestamp)
            assertEquals(TrainingTimeBasis.ELAPSED_TIME, segment.endBasis)
        }
        assertNull(document.start?.local)
        assertNull(document.end?.offset)
    }

    @Test fun contiguousSessionAndLapUseElapsedEvenWhenMessageIsWrittenLater() {
        val fit = temporalFit()
        fit.summary(1, 18, START + 61, START, 60_125, 60_125)
        fit.summary(2, 19, START + 61, START, 60_125, 60_125)
        val document = decode(fit)
        val end = instant(START).plusMillis(60_125)
        assertEquals(end, document.end?.instant)
        assertTrue(document.segments.all { it.end == end && it.messageTimestamp == instant(START + 61) })
    }

    @Test fun timeZoneProjectionUsesClockPairsAndKeepsLocalMidnight() {
        val start = Instant.parse("2026-12-13T20:50:00Z")
        for (offset in listOf(ZoneOffset.ofHours(3), ZoneOffset.ofHoursMinutes(-3, -30))) {
            val fit = temporalFit()
            val seconds = fitSeconds(start)
            fit.summary(1, 18, seconds + 1201, seconds, 1_200_250, 1_200_250)
            fit.clock(seconds + 1201, seconds + 1201 + offset.totalSeconds)
            val document = decode(fit)
            val end = start.plusMillis(1_200_250)
            assertEquals(LocalDateTime.ofInstant(start, offset), document.start?.local)
            assertEquals(LocalDateTime.ofInstant(end, offset), document.end?.local)
            assertEquals(offset, document.start?.offset)
            assertEquals(offset, document.end?.offset)
            assertEquals(end, document.end?.instant)
            assertEquals(start.plusSeconds(1201), document.activityClocks.single().instant)
        }
    }

    @Test fun multiSessionUsesEarliestStartAndLatestElapsedEndDespiteMessageOrder() {
        val fit = temporalFit()
        fit.summary(1, 18, START + 200, START + 120, 25_500, 20_000)
        fit.summary(1, 18, START + 100, START, 70_000, 65_000)
        fit.summary(2, 19, START + 198, START + 120, 21_000, 20_000)
        fit.clock(START + 170, START + 170 + 3600)
        fit.clock(START + 180, START + 180 - 3600)
        val document = decode(fit)
        assertEquals(instant(START), document.start?.instant)
        assertEquals(instant(START + 145).plusMillis(500), document.end?.instant)
        assertEquals(instant(START + 141), document.segments.single { it.kind == "lap" }.end)
        assertNull(document.start?.offset)
        assertNull(document.end?.offset)
        assertEquals(2, document.activityClocks.size)
    }

    @Test fun fallbacksAndUnknownTimeAreExplicitAndSetsUseTheirOwnFields() {
        val fit = temporalFit()
        fit.summary(1, 18, START + 80, START, INVALID, 5000)
        fit.summary(2, 19, START - 5, START, INVALID, 4000)
        fit.summary(2, 19, START + 90, 123, 45_000, 30_000)
        fit.clock(START + 80, INVALID)
        fit.define(4, 225, Field(254, 4, 134), Field(6, 4, 134), Field(0, 4, 134), Field(5, 1, 2))
        fit.write(4, (START + 90) to 4, (START + 10) to 4, 2_500L to 4, 1L to 1)
        fit.write(4, (START + 91) to 4, (START + 20) to 4, INVALID to 4, 1L to 1)
        val document = decode(fit)
        assertEquals(TrainingTimeBasis.MESSAGE_TIMESTAMP, document.end?.basis)
        assertEquals(instant(START + 80), document.end?.instant)
        assertNull(document.end?.offset)
        assertTrue(document.segments.filter { it.kind == "lap" }.all { it.end == null })
        assertNull(document.segments.filter { it.kind == "lap" }.last().start)
        val sets = document.segments.filter { it.kind == "active_set" }
        assertEquals(instant(START + 12).plusMillis(500), sets[0].end)
        assertEquals(TrainingTimeBasis.SET_DURATION, sets[0].endBasis)
        assertEquals(instant(START + 90), sets[0].messageTimestamp)
        assertNull(sets[1].end)
        assertEquals(instant(START + 91), sets[1].messageTimestamp)
    }

    @Test fun missingSummaryDoesNotUseActivityTimestampAsEnd() {
        val fit = temporalFit()
        fit.clock(START + 3600, START + 3600 + 10800)
        val document = decode(fit)
        assertNull(document.start)
        assertNull(document.end)
        assertEquals(instant(START + 3600), document.activityClocks.single().instant)
    }

    private fun instant(timestamp: Long) = Instant.ofEpochSecond(631065600 + timestamp)
    private fun fitSeconds(time: Instant) = time.epochSecond - 631065600

    private fun temporalFit() = SyntheticFit().apply {
        define(0, 0, Field(0, 1, 0))
        write(0, 4L to 1)
    }

    private fun SyntheticFit.summary(local: Int, message: Int, timestamp: Long, start: Long, elapsed: Long, timer: Long) {
        define(local, message, Field(253, 4, 134), Field(2, 4, 134), Field(7, 4, 134), Field(8, 4, 134))
        write(local, timestamp to 4, start to 4, elapsed to 4, timer to 4)
    }

    private fun SyntheticFit.clock(timestamp: Long, local: Long) {
        define(3, 34, Field(253, 4, 134), Field(5, 4, 134))
        write(3, timestamp to 4, local to 4)
    }

    private fun decode(fit: SyntheticFit) = checkNotNull(FitTrainingDecoder().decode(
        File.createTempFile("training-temporal-", ".fit", folder.root).apply { writeBytes(fit.build()) }
    ))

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

    private companion object {
        const val START = 1100000000L
        const val INVALID = 0xFFFFFFFFL
    }
}
