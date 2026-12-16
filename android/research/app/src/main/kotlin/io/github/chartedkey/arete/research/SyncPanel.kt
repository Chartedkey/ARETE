package io.github.chartedkey.arete.research

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import io.github.chartedkey.arete.research.connectors.garmin.GARMIN_PROVIDER
import io.github.chartedkey.arete.research.connectors.googlehealth.GOOGLE_HEALTH
import io.github.chartedkey.arete.research.core.*
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal val Connection.autoSupported get() = provider == GOOGLE_HEALTH || provider == GARMIN_PROVIDER
internal fun Connection.brand() = when (provider) { GARMIN_PROVIDER -> "Garmin" ; APPLE -> "Apple Health" ; else -> "Google Health" }
internal fun Connection.tint(dark: Boolean): Color = when (provider) {
    APPLE -> Color(if (dark) 0xFFFF839B else 0xFFAE254B)
    GARMIN_PROVIDER -> Color(if (dark) 0xFF559CFF else 0xFF286AC2)
    else -> Color(if (dark) 0xFF35C7AF else 0xFF007363)
}

private fun frequency(minutes: Int) = if (minutes < 60) "$minutes мин" else "${minutes / 60} ч"
private fun time(at: Instant) = DateTimeFormatter.ofPattern("dd.MM · HH:mm").withZone(ZoneId.systemDefault()).format(at)

@Composable
internal fun SyncPanel(model: ResearchScreenModel, dark: Boolean) {
    val schedule = model.state.schedule
    val connections = model.state.connections.filter { it.autoSupported && it.state != ConnectionState.DISCONNECTED }
    val enabled = connections.any { it.id in schedule.connections }
    val activity by model.auto.activity.collectAsState()
    val access by model.googleSession.access.collectAsState()
    var editing by rememberSaveable { mutableStateOf(false) }
    Panel {
        Text("Автосинхронизация", style = MaterialTheme.typography.titleMedium)
        Text(if (enabled) "С ${schedule.start} · интервал ${frequency(schedule.minutes)}" +
            if (schedule.unmetered) " · безлимитная сеть" else ""
        else "Выберите источники и дату начала сбора", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        for (connection in connections) {
            val id = connection.id
            val selected = id in schedule.connections
            val running = activity.progress[id]
            val statuses by produceState<List<String>>(emptyList(), id, selected, activity.revision, model.state.busy, schedule) {
                value = buildList {
                    if (selected) {
                        for (stream in SyncStream.entries) {
                            model.auto.status(id, stream)?.let {
                                val type = if (stream == SyncStream.TRAINING) "Тренировки" else "Измерения"
                                val result = it.accessIssue?.label ?: it.result.label.lowercase()
                                add("Автосбор · ${type.lowercase()} · $result · ${time(it.at)}")
                            }
                        }
                    }
                    model.lastSuccess(connection)?.let { add("Последняя успешная страница · ${time(it)}") }
                    model.latestSample(connection)?.let { add("Последнее измерение · ${time(it)}") }
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(connection.label, modifier = Modifier.weight(1f), color = connection.tint(dark),
                    style = MaterialTheme.typography.titleSmall)
                Text(when {
                    connection.state != ConnectionState.CONNECTED -> "Нужен вход"
                    running != null -> "Загрузка"
                    selected -> "Авто"
                    else -> "Вручную"
                }, style = MaterialTheme.typography.labelMedium)
            }
            if (running != null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(running, style = MaterialTheme.typography.bodySmall)
            } else for (text in statuses) Text(text, style = MaterialTheme.typography.bodySmall)
        }
        model.googleProgress?.let { Text("Google Health · $it", style = MaterialTheme.typography.bodySmall) }
        if (connections.any { it.provider == GOOGLE_HEALTH && it.id in schedule.connections }) {
            when (access) {
                GoogleAccess.RESTORING -> Text("Проверяем доступ к Google Health…")
                GoogleAccess.TEMPORARY_FAILURE -> Text("Доступ к Google Health пока не восстановлен. Повторить можно в «Google Health · Fitbit».")
                GoogleAccess.PLAY_SERVICES_UNAVAILABLE -> Text("Google Play services недоступны.")
                else -> Unit
            }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (enabled) Button(onClick = model::requestSync, enabled = activity.progress.isEmpty() && model.googleProgress == null && !model.scheduling) {
                Text("Обновить")
            }
            OutlinedButton(onClick = { editing = true }, enabled = !model.scheduling) {
                Text(if (enabled) "Настроить" else "Настроить сбор")
            }
        }
        model.syncNotice?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
    if (editing) SyncOptions(schedule, connections, model, { editing = false }) {
        model.saveSchedule(it)
        editing = false
    }
}

@Composable
private fun SyncOptions(saved: SyncSchedule, connections: List<Connection>, model: ResearchScreenModel,
                        close: () -> Unit, save: (SyncSchedule) -> Unit) {
    var ids by rememberSaveable { mutableStateOf(connections.filter { it.id in saved.connections }.map { it.id.value }) }
    var start by rememberSaveable { mutableStateOf(saved.start.toString()) }
    var minutes by rememberSaveable { mutableIntStateOf(saved.minutes) }
    var unmetered by rememberSaveable { mutableStateOf(saved.unmetered) }
    val date = runCatching { LocalDate.parse(start) }.getOrNull()?.takeIf { it in LocalDate.of(2009,1,1)..LocalDate.now() }
    AlertDialog(onDismissRequest = close, title = { Text("Фоновый сбор") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Загружать измерения и тренировки в локальную историю телефона.")
            for (connection in connections) {
                val id = connection.id.value
                val diagnostic = connection.provider == GOOGLE_HEALTH && model.googleSession.diagnostic
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(id in ids, { ids = if (it) ids + id else ids - id },
                        enabled = id in ids || (!diagnostic && connection.state == ConnectionState.CONNECTED))
                    Text(connection.label + if (diagnostic) " · временный доступ" else "")
                }
            }
            OutlinedTextField(start, { if (it.length <= 10) start = it }, singleLine = true,
                label = { Text("С даты · ГГГГ-ММ-ДД") }, isError = date == null,
                supportingText = { if (date == null) Text("Укажите день с 2009 года до сегодняшнего включительно") })
            Text("Интервал", style = MaterialTheme.typography.labelLarge)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                for (option in syncIntervals) FilterChip(minutes == option, { minutes = option }, { Text(frequency(option)) })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(unmetered, { unmetered = it })
                Text("Только безлимитная сеть")
            }
            Text("Для Google кнопка «Обновить» проверяет свежие данные и продолжает прерванное. Историю до трёх дней за раз загружаем по расписанию. Старые дни проверяются повторно. Android может отложить запуск.",
                style = MaterialTheme.typography.bodySmall)
            if (saved.connections.isNotEmpty()) TextButton(onClick = { save(saved.copy(connections = emptySet())) }) {
                Text("Остановить автосбор")
            }
        }
    }, confirmButton = {
        TextButton(enabled = date != null && ids.isNotEmpty(), onClick = {
            save(SyncSchedule(checkNotNull(date), ids.map(::ConnectionId).toSet(), minutes, unmetered))
        }) { Text("Сохранить") }
    }, dismissButton = { TextButton(onClick = close) { Text("Отмена") } })
}
