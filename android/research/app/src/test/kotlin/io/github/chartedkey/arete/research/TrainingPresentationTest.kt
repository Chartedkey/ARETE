package io.github.chartedkey.arete.research

import io.github.chartedkey.arete.research.connectors.garmin.FitDownloadDiagnostic
import io.github.chartedkey.arete.research.connectors.garmin.FitDownloadStage
import io.github.chartedkey.arete.research.connectors.garmin.FitMediaType
import io.github.chartedkey.arete.research.core.TrainingMethod
import io.github.chartedkey.arete.research.core.TrainingValue
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class TrainingPresentationTest {
    @Test fun roundsDisplayWithoutChangingTrainingValue() {
        val speed = TrainingValue("speed", 3.456789, "m/s", TrainingMethod.RECORDED)
        assertEquals("3,46 м/с", trainingValue(speed, Locale.forLanguageTag("ru-RU")))
        assertEquals(3.456789, speed.value, 0.0)
        assertEquals("142 уд/мин", trainingValue(speed.copy(value = 142.234, unit = "bpm"), Locale.US))
        assertEquals("1 ч 0 мин 1 с", trainingValue(speed.copy(value = 3600.6, unit = "s"), Locale.US))
        assertEquals("47.123457 °", trainingValue(speed.copy(value = 47.123456789, unit = "deg"), Locale.US))
    }

    @Test fun rendersTypedDiagnosticsWithWireCountsAndStage() {
        val report = fitDiagnosticText(FitDownloadDiagnostic(FitDownloadStage.TRANSFER,
            200, FitMediaType.LEGACY_ZIP, declaredBytes = 480, receivedBytes = 127))
        assertTrue(report.contains("ошибка передачи"))
        assertTrue(report.contains("HTTP 200"))
        assertTrue(report.contains("application/x-zip-compressed"))
        assertTrue(report.contains("127 из 480"))
        assertTrue(fitDiagnosticText(FitDownloadDiagnostic(FitDownloadStage.STORAGE)).contains("ошибка записи"))
        assertTrue(fitDiagnosticText(FitDownloadDiagnostic(FitDownloadStage.DECODER)).contains("не декодированы"))
    }
}
