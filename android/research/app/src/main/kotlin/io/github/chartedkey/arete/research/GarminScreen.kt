package io.github.chartedkey.arete.research

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import io.github.chartedkey.arete.research.connectors.garmin.GarminCursor
import io.github.chartedkey.arete.research.connectors.garmin.validGarminKey
import io.github.chartedkey.arete.research.core.Connection
import io.github.chartedkey.arete.research.core.ConnectionState
import io.github.chartedkey.arete.research.core.HistoryItem
import io.github.chartedkey.arete.research.core.MetricId
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private fun thirtyDays() = LocalDate.now().minusDays(29)
private fun parseDay(text: String): LocalDate? = runCatching { LocalDate.parse(text.trim()) }.getOrNull()
    ?.takeIf { it in GarminCursor.earliest..LocalDate.now() }
private val timeFormat = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss", Locale.forLanguageTag("ru"))
    .withZone(ZoneId.systemDefault())

@Composable
internal fun GarminEntryCard(dark: Boolean, enabled: Boolean, connect: () -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Garmin Personal API", color = Color(if (dark) 0xFF559CFF else 0xFF286AC2),
                style = MaterialTheme.typography.titleLarge)
            Text("Чтение истории Garmin Connect. Для подключения нужен Personal API Key.")
            Button(onClick = connect, enabled = enabled) { Text("Подключить Garmin") }
        }
    }
}

@Composable
internal fun GarminCard(
    connection: Connection,
    status: GarminStatus?,
    history: List<HistoryItem>,
    labels: Map<MetricId, String>,
    dark: Boolean,
    busy: Boolean,
    sync: (LocalDate) -> Unit,
    replace: () -> Unit,
    disconnect: () -> Unit,
) {
    var date by rememberSaveable(connection.id.value, status?.start?.toString()) {
        mutableStateOf((status?.start ?: thirtyDays()).toString())
    }
    val start = parseDay(date)
    val retryAt = status?.retryAt?.takeIf { it.isAfter(java.time.Instant.now()) }
    val measured = history.asSequence().filter { it.source.connectionId == connection.id && !it.source.synthetic }
        .mapNotNull { labels[it.measurement.metricId] }.toSet()
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(connection.label, style = MaterialTheme.typography.titleLarge,
                color = Color(if (dark) 0xFF559CFF else 0xFF286AC2))
            Text(when (connection.state) {
                ConnectionState.CONNECTED -> "Подключён · чтение данных"
                ConnectionState.AUTH_REQUIRED -> "Требуется повторная авторизация"
                ConnectionState.DISCONNECTED -> "Отключён · история сохранена"
            })
            Text(status?.lastSuccess?.let { "Последний успешный сбор · ${timeFormat.format(it)}" }
                ?: "Успешных сборов пока нет", style = MaterialTheme.typography.bodyMedium)
            if (retryAt != null) Text("Лимит Garmin до ${timeFormat.format(retryAt)}", color = MaterialTheme.colorScheme.error)
            Text("Доступные показатели", style = MaterialTheme.typography.titleSmall)
            Text(measured.takeIf { it.isNotEmpty() }?.joinToString(", ") ?: "Пока нет полученных измерений",
                style = MaterialTheme.typography.bodyMedium)
            if (connection.state == ConnectionState.CONNECTED) {
                HistoryPeriod(date, { date = it }, !busy)
                Button(onClick = { start?.let(sync) }, enabled = start != null && !busy) {
                    Text(if (status?.inProgress == true && start == status.start) "Продолжить синхронизацию" else "Синхронизировать")
                }
            }
            TextButton(onClick = replace, enabled = !busy) {
                Text(if (connection.state == ConnectionState.CONNECTED) "Заменить ключ Garmin" else "Авторизовать снова")
            }
            if (connection.state != ConnectionState.DISCONNECTED) {
                TextButton(onClick = disconnect, enabled = !busy) { Text("Отключить Garmin") }
            }
        }
    }
}

@Composable
internal fun GarminSyncProgress(progress: GarminProgress, cancel: () -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Синхронизация Garmin · ${progress.date}")
            LinearProgressIndicator(progress = { progress.completed.toFloat() / progress.total }, Modifier.fillMaxWidth())
            Text("Запросы истории · ${progress.completed} / ${progress.total}")
            TextButton(onClick = cancel) { Text("Остановить синхронизацию") }
        }
    }
}

@Composable
internal fun GarminConnectDialog(
    replacement: Boolean,
    initialDate: LocalDate?,
    dismiss: () -> Unit,
    connect: (String, LocalDate) -> Unit,
) {
    var key by remember { mutableStateOf("") }
    var date by remember { mutableStateOf((initialDate ?: thirtyDays()).toString()) }
    var sameAccount by remember { mutableStateOf(false) }
    val start = parseDay(date)
    AlertDialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(if (replacement) "Авторизация Garmin" else "Подключить Garmin") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Ключ Garmin Connect используется для чтения данных.")
                DisableSelection {
                    OutlinedTextField(
                        value = key, onValueChange = { if (it.length <= 8192) key = it },
                        modifier = Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text("Personal API Key") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    )
                }
                HistoryPeriod(date, { date = it }, true)
                if (replacement) {
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Checkbox(checked = sameAccount, onCheckedChange = { sameAccount = it })
                        Text("Ключ того же аккаунта Garmin")
                    }
                    Text("Для другого аккаунта добавьте отдельное подключение.", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = start != null && validGarminKey(key.trim()) && (!replacement || sameAccount), onClick = {
                val value = key.trim()
                key = ""
                start?.let { connect(value, it) }
            }) { Text("Подключить и загрузить") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("Отмена") } },
    )
}

@Composable
private fun HistoryPeriod(value: String, onChange: (String) -> Unit, enabled: Boolean) {
    OutlinedTextField(
        value = value, onValueChange = { if (it.length <= 10) onChange(it) }, modifier = Modifier.fillMaxWidth(),
        enabled = enabled, label = { Text("Начало истории") }, supportingText = { Text("ГГГГ-ММ-ДД") },
        singleLine = true, isError = parseDay(value) == null,
    )
    Row {
        TextButton(onClick = { onChange(thirtyDays().toString()) }, enabled = enabled) { Text("30 дней") }
        TextButton(onClick = { onChange(LocalDate.now().toString()) }, enabled = enabled) { Text("Сегодня") }
    }
}
