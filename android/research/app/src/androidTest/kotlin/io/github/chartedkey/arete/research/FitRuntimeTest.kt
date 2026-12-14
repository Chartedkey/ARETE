package io.github.chartedkey.arete.research

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.chartedkey.arete.research.connectors.fit.FitTrainingDecoder
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Base64

@RunWith(AndroidJUnit4::class)
class FitRuntimeTest {
    @Test fun packagedInterpreterDecodesSyntheticFitOnAndroid() {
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
        } finally {
            file.delete()
        }
    }
}
