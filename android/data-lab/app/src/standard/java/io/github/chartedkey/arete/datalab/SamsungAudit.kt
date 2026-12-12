package io.github.chartedkey.arete.datalab

import android.app.Activity
import android.content.Context

// The standalone build contains no licensed Samsung AAR.
internal class SamsungAudit(@Suppress("UNUSED_PARAMETER") context: Context) : SamsungChannel {
    override val channel = "Samsung Health Data SDK"
    override val canRequestPermissions = false
    override val description = "В этой сборке отсутствует официальный Samsung Health Data SDK. Прямое чтение Samsung Health недоступно."

    override val metrics = listOf(
        "sleep" to "Сон, стадии, score и связанные данные",
        "heart_rate" to "ЧСС",
        "energy_score" to "Energy Score",
        "oxygen_saturation" to "SpO₂",
        "skin_temperature" to "Температура кожи",
        "body_temperature" to "Температура тела",
        "blood_pressure" to "Давление",
        "blood_glucose" to "Глюкоза",
        "body_composition" to "Состав тела",
        "exercise" to "Тренировка: сводки, точки и круги",
        "activity_summary" to "Сводка активности",
        "steps" to "Шаги: агрегаты",
        "floors" to "Этажи",
        "sleep_apnea" to "Уведомления об апноэ",
        "irregular_rhythm" to "Уведомления о нерегулярном ритме"
    ).map { (key, label) -> Metric(key, label, "Не проверено", "—") } + samsungUnexposed

    override suspend fun requestPermissions(activity: Activity) = Unit

    override suspend fun access() = Access(History.UNAVAILABLE, metrics.associate { it.key to Coverage.UNAVAILABLE })
    override suspend fun read(metric: Metric, range: ClosedOpenRange, page: String?): Page =
        error("Samsung Health Data SDK unavailable")
}
