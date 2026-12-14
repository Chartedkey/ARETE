package io.github.chartedkey.arete.research

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.chartedkey.arete.research.connectors.fit.FitTrainingDecoder
import io.github.chartedkey.arete.research.core.*
import io.github.chartedkey.arete.research.data.DecodedTrainingOriginal
import kotlinx.coroutines.runBlocking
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
            // Generated for this test: FILE_ID activity, one RECORD with synthetic timestamp and HR, valid CRC.
            file.writeBytes(Base64.getDecoder().decode("DCA0CB0AAAAuRklUQQAAAAABAAEAAQRAAAAUAAL9BIYDAQIAAKuQQY6S5g=="))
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
                training.storeOriginals(key, listOf(DecodedTrainingOriginal(stored, document)),
                    FitTrainingDecoder().version, null)
                val installed = checkNotNull(training.verifiedOriginal(stored.original))
                assertEquals(storage.canonicalFile, installed.canonicalFile.parentFile)
                assertArrayEquals(file.readBytes(), installed.readBytes())
                assertEquals(OriginalStatus.AVAILABLE, training.localOriginalStatus(key))
                assertTrue(stage.deleteRecursively())
                assertArrayEquals(file.readBytes(), installed.readBytes())
            } finally {
                stage.deleteRecursively()
            }
        } finally {
            file.delete()
        }
    }
}
