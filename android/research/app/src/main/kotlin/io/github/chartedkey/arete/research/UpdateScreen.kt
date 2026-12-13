package io.github.chartedkey.arete.research

import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.chartedkey.arete.research.update.UpdateChannel
import io.github.chartedkey.arete.research.update.UpdateError
import io.github.chartedkey.arete.research.update.UpdatePhase
import io.github.chartedkey.arete.research.update.UpdateState
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

@Composable
internal fun UpdateScreen(
    state: UpdateState,
    model: ResearchScreenModel,
    back: () -> Unit,
    openInstallAccess: () -> Unit,
    openConfirmation: (Intent) -> Unit,
    notificationsAllowed: Boolean,
    openNotificationAccess: () -> Unit,
) {
    val busy = state.phase in setOf(UpdatePhase.CHECKING, UpdatePhase.DOWNLOADING, UpdatePhase.VERIFYING,
        UpdatePhase.INSTALLING, UpdatePhase.CONFIRMATION)
    Surface {
        LazyColumn(
            Modifier.fillMaxSize().safeDrawingPadding(),
            contentPadding = PaddingValues(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                TextButton(onClick = back, contentPadding = PaddingValues(0.dp)) { Text("‹ Настройки") }
                Text("Обновление приложения", style = MaterialTheme.typography.headlineMedium)
            }
            item {
                UpdatePanel {
                    Text("Установлена ${state.installed.versionName} (${state.installed.versionCode})")
                    state.release?.let {
                        Text("Доступна ${it.version.versionName} (${it.version.versionCode})",
                            style = MaterialTheme.typography.titleMedium)
                        val size = android.text.format.Formatter.formatFileSize(androidx.compose.ui.platform.LocalContext.current, it.size)
                        Text("Размер APK · $size")
                        Text("Изменения", style = MaterialTheme.typography.titleSmall)
                        Text(it.notes)
                    }
                    val status = state.error?.let(::errorText) ?: when (state.phase) {
                        UpdatePhase.IDLE -> "Проверка ещё не выполнена"
                        UpdatePhase.CHECKING -> "Проверка обновлений"
                        UpdatePhase.CURRENT -> "Установлена актуальная версия"
                        UpdatePhase.AVAILABLE -> "Обновление доступно"
                        UpdatePhase.DOWNLOADING -> "Загрузка APK"
                        UpdatePhase.VERIFYING -> "Проверка APK"
                        UpdatePhase.INSTALLING -> "Ожидание результата Android"
                        UpdatePhase.CONFIRMATION -> "Требуется подтверждение Android"
                        UpdatePhase.DEFERRED -> "Напоминание отложено"
                        UpdatePhase.INSTALLED -> "Новая версия и локальная история проверены"
                        UpdatePhase.CANCELLED -> "Обновление отменено"
                        UpdatePhase.ERROR -> "Ошибка обновления"
                    }
                    Text(status, color = if (state.error == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
                    state.lastCheck?.let {
                        val formatted = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT)
                            .withLocale(Locale.forLanguageTag("ru")).withZone(ZoneId.systemDefault()).format(it)
                        Text("Последняя проверка · $formatted", style = MaterialTheme.typography.bodySmall)
                    }
                    if (state.phase == UpdatePhase.DOWNLOADING) {
                        val progress = (state.bytes.toDouble() / (state.release?.size ?: 1L)).toFloat().coerceIn(0f, 1f)
                        LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                        Text("${(progress * 100).toInt()} %")
                    }
                    if (state.phase in setOf(UpdatePhase.CHECKING, UpdatePhase.VERIFYING)) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    if (state.canOpenConfirmation) Button(onClick = { model.confirm(openConfirmation) }) {
                        Text("Подтвердить в Android")
                    }
                    if (state.phase in setOf(UpdatePhase.DOWNLOADING, UpdatePhase.VERIFYING, UpdatePhase.CONFIRMATION)) {
                        TextButton(onClick = model::cancelUpdate) { Text("Отмена") }
                    }
                    if (state.error == UpdateError.INSTALL_ACCESS) {
                        OutlinedButton(onClick = openInstallAccess) { Text("Открыть разрешения Android") }
                    }
                    if (state.release != null && !busy) {
                        Button(onClick = model::download) { Text("Скачать и установить") }
                        TextButton(onClick = { model.defer() }) { Text("Напомнить позже") }
                    }
                    OutlinedButton(onClick = { model.checkUpdate() }, enabled = !busy) { Text("Проверить обновления") }
                }
            }
            item {
                UpdatePanel {
                    Text("Канал обновлений", style = MaterialTheme.typography.titleMedium)
                    UpdateChannel.entries.forEach { channel ->
                        val selected = state.channel == channel
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .selectable(selected, enabled = !busy, role = Role.RadioButton, onClick = { model.channel(channel) }),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected, onClick = null, enabled = !busy)
                            Spacer(Modifier.width(10.dp))
                            Text(if (channel == UpdateChannel.STABLE) "Stable · стабильный" else "Test · предварительный")
                        }
                    }
                    UpdateSwitch("Автоматически проверять", state.automatic, !busy) { model.automatic(it) }
                    UpdateSwitch("Скачивать только по Wi-Fi", state.wifiOnly, !busy) { model.wifiOnly(it) }
                    if (!notificationsAllowed) {
                        OutlinedButton(onClick = openNotificationAccess) { Text("Включить уведомления") }
                    }
                }
            }
        }
    }
}

@Composable
private fun UpdatePanel(content: @Composable ColumnScope.() -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
private fun UpdateSwitch(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f).padding(end = 8.dp))
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled,
            modifier = Modifier.semantics { contentDescription = label })
    }
}

private fun errorText(error: UpdateError): String = when (error) {
    UpdateError.TRUST_UNCONFIGURED -> "Публичное доверие к подписи ещё не настроено"
    UpdateError.OFFLINE -> "Нет подключения к сети"
    UpdateError.WIFI_REQUIRED -> "Для загрузки подключитесь к Wi-Fi"
    UpdateError.HTTP -> "Не удалось получить данные с GitHub"
    UpdateError.BAD_INDEX, UpdateError.UNKNOWN_KEY, UpdateError.BAD_SIGNATURE -> "Подпись или формат данных обновления отклонены"
    UpdateError.EXPIRED -> "Срок данных обновления истёк. Проверьте дату устройства и обновления"
    UpdateError.WRONG_CHANNEL -> "Данные получены для другого канала"
    UpdateError.ROLLBACK -> "Обнаружена более старая или изменённая запись канала"
    UpdateError.UNSUPPORTED_ANDROID -> "Для этой версии требуется более новый Android"
    UpdateError.NO_SPACE -> "Недостаточно места для загрузки и установки"
    UpdateError.INVALID_APK -> "APK не прошёл проверку целостности или совместимости"
    UpdateError.INSTALL_ACCESS -> "Android требует разрешение на установку из ARETE Research"
    UpdateError.INSTALL_REJECTED -> "Установка отменена или заблокирована Android"
    UpdateError.INSTALL_FAILED -> "Android не завершил установку"
    UpdateError.INTERRUPTED -> "Операция прервана. Повторите проверку или загрузку"
    UpdateError.STORAGE -> "Хранилище требует проверки. Запись приостановлена"
    UpdateError.BUSY -> "Дождитесь сохранения текущих измерений и повторите"
}
