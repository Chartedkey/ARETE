package io.github.chartedkey.arete.datalab

// The standalone build contains no licensed Samsung AAR.
internal object SamsungAudit : ReadAdapter {
    override val channel = "Samsung Health Data SDK"
    const val blocker = "В этой сборке отсутствует официальный Samsung Health Data SDK. Прямое чтение Samsung Health недоступно."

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
        "irregular_rhythm" to "Уведомления о нерегулярном ритме",
        "hrv" to "ВСР: доступ через официальный API не подтверждён",
        "stress" to "Стресс: доступ через официальный API не подтверждён",
        "vascular_load" to "Сосудистая нагрузка: доступ через официальный API не подтверждён",
        "antioxidant_index" to "Антиоксидантный индекс: доступ через официальный API не подтверждён",
        "ecg" to "ЭКГ: доступ через официальный API не подтверждён"
    ).map { (key, label) -> Metric(key, label, "Не проверено", "—") }

    override suspend fun access() = Access(History.UNAVAILABLE, metrics.associate { it.key to Coverage.UNAVAILABLE })
    override suspend fun read(metric: Metric, range: ClosedOpenRange, page: String?): Page =
        error("Samsung Health Data SDK unavailable")
}
