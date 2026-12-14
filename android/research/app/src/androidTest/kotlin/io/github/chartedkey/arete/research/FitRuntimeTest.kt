package io.github.chartedkey.arete.research

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.chartedkey.arete.research.connectors.fit.FitTrainingDecoder
import io.github.chartedkey.arete.research.core.*
import io.github.chartedkey.arete.research.data.DecodedTrainingOriginal
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.time.ZoneOffset
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class FitRuntimeTest {
    @Test fun packagedInterpreterDecodesSyntheticFitOnAndroid() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("synthetic-training", ".fit", context.cacheDir)
        try {
            // Synthetic FILE_ID, one pulse RECORD, Session/Lap timestamps at their start and an Activity clock.
            val fixture = "DCA0CHgAAAAuRklUQAAAAAABAAEAAARBAAAUAAL9BIYDAQIBenuBRY5CAAASAAT9BIYCBIYH" +
                "BIYIBIYCenuBRXp7gUV4EzgA4Gc1AEMAABMABP0EhgIEhgcEhggEhgN6e4FFenuBRXgTOADgZzUARAAAIgAC/QSGBQSGBNaJgUUGtIFFMl8="
            file.writeBytes(Base64.getDecoder().decode(fixture))
            val document = checkNotNull(FitTrainingDecoder().decode(file))
            val pulse = document.points.single().values.single()
            assertEquals("heart_rate", pulse.metric)
            assertEquals(142.0, pulse.value, 0.0)
            assertEquals("bpm", pulse.unit)
            val graph = context.applicationContext as ResearchApplication
            val connection = ConnectionId("training-ui-fixture")
            val source = SourceId("training-ui-fixture")
            val label = "Синтетический пример"
            val start = document.points.single().time
            val offset = ZoneOffset.ofHours(3)
            val local = start.atOffset(offset).toLocalDateTime()
            val day = local.toLocalDate()
            if (graph.repository.connections().none { it.id == connection }) {
                graph.repository.register(Connection(connection, ProviderId("fixture"), null, label, ConnectionState.CONNECTED),
                    Source(source, connection, label, false), emptyList(), emptyList())
            }
            val training = graph.training
            val stage = training.staging()
            try {
                val checkpoint = training.begin(source, day, day)
                val summary = TrainingDocument("running", TrainingTime(start, local, offset),
                    values = listOf(TrainingValue("heart_rate_avg", 142.0, "bpm", TrainingMethod.RECORDED)))
                training.finish(training.savePage(checkpoint, listOf(TrainingSummary("1", summary)), 100))
                val storage = File(context.noBackupFilesDir, "training-originals")
                assertEquals(storage.canonicalFile, stage.canonicalFile.parentFile)
                val zip = File(stage, "download")
                ZipOutputStream(zip.outputStream()).use { output ->
                    output.putNextEntry(ZipEntry("activity/fixture.fit"))
                    file.inputStream().use { it.copyTo(output) }
                    output.closeEntry()
                }
                val key = TrainingKey(source, "1")
                val stored = training.unpack(zip, stage).single()
                val legacy = document.copy(
                    end = TrainingTime(start, null, null), segments = emptyList(), activityClocks = emptyList())
                training.storeOriginals(key, listOf(DecodedTrainingOriginal(stored, legacy)),
                    "fit-file-parser/6.2.12+arete-fields/2", null)
                val installed = checkNotNull(training.verifiedOriginal(stored.original))
                assertEquals(storage.canonicalFile, installed.canonicalFile.parentFile)
                assertArrayEquals(file.readBytes(), installed.readBytes())
                assertEquals(OriginalStatus.AVAILABLE, training.localOriginalStatus(key))
                assertTrue(stage.deleteRecursively())
                assertArrayEquals(file.readBytes(), installed.readBytes())

                val decoder = FitTrainingDecoder().version
                assertTrue((key to stored.original) in training.staleOriginals(decoder))
                graph.trainingSync.replayStale {}
                assertTrue(training.staleOriginals(decoder).none { it.first == key })
                val revisions = training.versions(key, history = true).filter { it.origin == TrainingOrigin.ORIGINAL }
                val current = checkNotNull(revisions.single { it.metadata.current }.data)
                assertEquals(Instant.parse("2026-12-13T17:28:53Z"), current.end?.instant)
                assertEquals(offset, current.start?.offset)
                assertEquals(start, current.segments.single { it.kind == "lap" }.messageTimestamp)
                assertEquals(TrainingTimeBasis.ELAPSED_TIME, current.segments.single { it.kind == "session" }.endBasis)
                assertEquals(document, current)
                assertEquals(legacy, revisions.first { !it.metadata.current }.data)
                assertArrayEquals(file.readBytes(), installed.readBytes())
            } finally {
                stage.deleteRecursively()
            }
        } finally {
            file.delete()
        }
    }
}
