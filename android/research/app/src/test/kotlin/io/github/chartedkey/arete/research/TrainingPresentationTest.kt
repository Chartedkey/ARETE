package io.github.chartedkey.arete.research

import io.github.chartedkey.arete.research.connectors.garmin.FitDownloadDiagnostic
import io.github.chartedkey.arete.research.connectors.garmin.FitDownloadStage
import io.github.chartedkey.arete.research.connectors.garmin.FitMediaType
import io.github.chartedkey.arete.research.core.TrainingMethod
import io.github.chartedkey.arete.research.core.TrainingValue
import io.github.chartedkey.arete.research.core.ProviderId
import io.github.chartedkey.arete.research.core.TrainingOrigin
import io.github.chartedkey.arete.research.connectors.coros.COROS
import io.github.chartedkey.arete.research.connectors.googlehealth.GOOGLE_HEALTH
import io.github.chartedkey.arete.research.connectors.garmin.GARMIN_PROVIDER
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class TrainingPresentationTest {
    @Test fun providerSummaryAndFitSectionsFollowTheTrainingSource() {
        assertTrue(hasFitSection(ProviderId("fixture")))
        assertTrue(hasFitSection(GARMIN_PROVIDER))
        assertFalse(hasFitSection(COROS))
        assertFalse(hasFitSection(GOOGLE_HEALTH))
        assertEquals("Сводка COROS", trainingOriginLabel(TrainingOrigin.PROVIDER_SUMMARY, COROS))
        assertEquals("Сводка Google Health", trainingOriginLabel(TrainingOrigin.PROVIDER_SUMMARY, GOOGLE_HEALTH))
        assertEquals("Сводка Garmin Connect", trainingOriginLabel(TrainingOrigin.PROVIDER_SUMMARY, GARMIN_PROVIDER))
    }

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

    @Test fun fitbitTrainingUsesLocalizedLabelsPaceAndKilometers() {
        val ru = Locale.forLanguageTag("ru-RU")
        val pace = TrainingValue("pace_avg", 359.8, "s/km", TrainingMethod.RECORDED)
        val distance = TrainingValue("distance", 5145.42, "m", TrainingMethod.RECORDED)
        assertEquals("6:00 мин:сек/км", trainingValue(pace, ru))
        assertEquals("5,145 км", trainingValue(distance, ru))
        assertEquals(5145.42, distance.value, 0.0)
        val labels = mapOf("pace_avg" to "Средний темп", "steps" to "Шаги", "active_zone_minutes" to "Минуты активных зон",
            "google_zone_light" to "Лёгкая зона", "google_zone_moderate" to "Умеренная зона",
            "google_zone_vigorous" to "Интенсивная зона", "google_zone_peak" to "Пиковая зона")
        assertEquals(labels, labels.keys.associateWith(::trainingMetric))
    }

    @Test fun googleDiagnosticExposesOnlyTypedMetadataAndRecordCounts() {
        val day = java.time.LocalDate.of(2025, 3, 5)
        val text = healthDiagnosticText(HealthSyncDiagnostic(
            io.github.chartedkey.arete.research.connectors.googlehealth.HealthResource.ACTIVE_MINUTES,
            day, day, 2, HealthSyncStage.STORAGE,
            io.github.chartedkey.arete.research.connectors.googlehealth.HealthHttpInfo(200, 156),
            io.github.chartedkey.arete.research.connectors.googlehealth.HealthReason.STORAGE_REJECTED,
            received = 9, processed = 8, rejected = 1, partial = 2,
        ))
        assertTrue(text.contains("active-minutes · 2025-03-05 — 2025-03-05 · страница 2"))
        assertTrue(text.contains("HTTP 200 · прочитано байт 156"))
        assertTrue(text.contains("Получено 9, обработано 8, отклонено 1, с пропусками 2"))
        assertTrue(text.contains("STORAGE_REJECTED"))
        assertFalse(text.contains("https://"))
    }

}
