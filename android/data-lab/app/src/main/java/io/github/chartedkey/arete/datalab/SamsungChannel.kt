package io.github.chartedkey.arete.datalab

import android.app.Activity

internal interface SamsungChannel : ReadAdapter {
    val canRequestPermissions: Boolean
    val description: String
    suspend fun collectorRead(metric: Metric, range: ClosedOpenRange, page: String?): Page = read(metric, range, page)
    suspend fun requestPermissions(activity: Activity)
}

internal val samsungUnexposed = listOf(
    "hrv" to "ВСР", "stress" to "Стресс", "vascular_load" to "Сосудистая нагрузка",
    "antioxidant_index" to "Антиоксидантный индекс", "ecg" to "ЭКГ"
).map { (key, label) -> Metric(key, label, "Отдельный тип в Samsung SDK 1.1.0 не опубликован", "—") }
