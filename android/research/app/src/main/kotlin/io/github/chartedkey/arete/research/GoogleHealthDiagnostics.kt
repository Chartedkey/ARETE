package io.github.chartedkey.arete.research

import io.github.chartedkey.arete.research.connectors.googlehealth.HealthHttpInfo
import io.github.chartedkey.arete.research.connectors.googlehealth.HealthReason
import io.github.chartedkey.arete.research.connectors.googlehealth.HealthResource
import java.time.LocalDate

internal enum class HealthSyncStage(val label: String) {
    REQUEST("Запрос"), RESPONSE("Чтение ответа"), NORMALIZATION("Обработка полей"),
    CURSOR("Пагинация"), STORAGE("Запись в хранилище"), SAVED("Страница сохранена")
}

/** The diagnostic contains no request, exception, cursor, account or response objects. */
internal data class HealthSyncDiagnostic(
    val resource: HealthResource,
    val first: LocalDate,
    val last: LocalDate,
    val page: Int,
    val stage: HealthSyncStage = HealthSyncStage.REQUEST,
    val http: HealthHttpInfo = HealthHttpInfo(),
    val reason: HealthReason? = null,
    val received: Int? = null,
    val processed: Int? = null,
    val rejected: Int? = null,
    val partial: Int? = null,
)

internal data class HealthSyncDiagnostics(val latest: HealthSyncDiagnostic, val problem: HealthSyncDiagnostic?)

internal fun healthDiagnosticText(value: HealthSyncDiagnostic): String = buildString {
    appendLine("${value.resource.path} · ${value.first} — ${value.last} · страница ${value.page}")
    val sizeLabel = if (value.http.declaredSize) "заявлено байт" else "прочитано байт"
    appendLine("${value.stage.label} · HTTP ${value.http.status ?: "—"} · $sizeLabel ${value.http.responseBytes ?: "—"}")
    append("Получено ${value.received ?: "—"}, обработано ${value.processed ?: "—"}, отклонено ${value.rejected ?: "—"}")
    value.partial?.takeIf { it > 0 }?.let { append(", с пропусками $it") }
    value.http.network?.let { append("\nСеть · ${it.name}") }
    value.reason?.let { append("\nКод причины · ${it.name}") }
}
