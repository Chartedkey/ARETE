package io.github.chartedkey.arete.watchlab

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

class WatchActivity : ComponentActivity() {
    private val runtime by lazy { WatchRuntime.get(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { WatchScreen() } }
    }

    override fun onStart() {
        super.onStart()
        isWatchVisible.set(true)
        runtime.diagnostics.emit("ui_visible", "activity")
    }

    override fun onStop() {
        isWatchVisible.set(false)
        runtime.diagnostics.emit("ui_hidden", "activity")
        super.onStop()
    }

    @Composable
    private fun WatchScreen() {
        val scope = rememberCoroutineScope()
        val status by runtime.state.collectAsState()
        val capabilities by runtime.capabilities.collectAsState()
        var pendingSource by remember { mutableStateOf<Source?>(null) }
        var started by remember { mutableStateOf(false) }
        var minutes by remember { mutableStateOf(15L) }
        var untilStopped by remember { mutableStateOf(false) }
        var chooseCustom by remember { mutableStateOf(false) }
        var custom by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        var rawConsent by remember { mutableStateOf(false) }
        var clearConsent by remember { mutableStateOf(false) }
        var message by remember { mutableStateOf("") }
        val transfer = remember { WatchTransport(this, runtime) }

        fun start(source: Source) {
            if (runtime.state.value.active || started || busy) return
            try {
                started = true
                ContextCompat.startForegroundService(this, RecordingService.intent(this, source, minutes, untilStopped))
            } catch (error: Exception) {
                started = false
                runtime.diagnostics.emit("start_request_failed", "activity", error = error)
                message = "Не удалось запустить запись"
            }
        }

        val requesting = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            runtime.diagnostics.emit("permissions_result", "activity", fields = runtime.permissions())
            val source = pendingSource
            pendingSource = null
            if (source != null) {
                if (isGranted(Manifest.permission.BODY_SENSORS)) start(source)
                else message = "Чтение ЧСС требует разрешения «Датчики тела»."
            }
        }

        fun request(source: Source) {
            pendingSource = source
            val wanted = buildList {
                if (!isGranted(Manifest.permission.BODY_SENSORS)) add(Manifest.permission.BODY_SENSORS)
                if (Build.VERSION.SDK_INT >= 33 && !isGranted(Manifest.permission.POST_NOTIFICATIONS)) {
                    add(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            if (wanted.isNotEmpty()) requesting.launch(wanted.toTypedArray())
            else {
                pendingSource = null
                start(source)
            }
        }

        fun send(raw: Boolean = false, retry: Boolean = false) {
            if (runtime.state.value.active || started || busy) return
            busy = true
            message = "Подготовка ZIP…"
            scope.launch {
                try {
                    val archive = if (retry) withContext(Dispatchers.IO) { transfer.pending() } else transfer.export(raw)
                    message = transfer.send(archive)
                } catch (_: TimeoutCancellationException) {
                    message = "Телефон не ответил. Архив сохранён на часах."
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    runtime.diagnostics.emit("export_failed", "transport", error = error)
                    message = "Ошибка экспорта. Проверьте сессию и свободное место."
                } finally { busy = false }
            }
        }

        LaunchedEffect(status) {
            if (started && (status.active || status.message != "Готов к тесту")) started = false
        }
        LaunchedEffect(started) {
            if (started) {
                kotlinx.coroutines.delay(8_000)
                if (!runtime.state.value.active) {
                    started = false
                    message = "Служба записи не ответила"
                }
            }
        }
        val allowed = !busy && !started && !status.active && pendingSource == null
        CenteredList {
            item { CenterText("ARETE Watch Lab", true) }
            item { CenterText("${BuildConfig.VERSION_NAME} · ${Build.MODEL} · API ${Build.VERSION.SDK_INT}") }
            item {
                CenterText(status.message + (status.source?.let {
                    if (it == Source.SAMSUNG) "\nSamsung HR + IBI" else "\nHealth Services · ЧСС"
                } ?: ""))
            }
            if (status.source != null) {
                item {
                    CenterText("${status.elapsedMs / 1000} с · ${status.received} точек\n" +
                        "ЧСС ${status.validHr} · IBI ${status.validIbi}\n" +
                        "Потери очереди ${status.dropped}")
                }
                item { CenterText(status.battery?.let { "Заряд $it%" } ?: "Заряд не сообщён") }
            }
            if (status.active) {
                item {
                    CenterText(if (status.finalizing) "Приём хвоста и сохранение" else
                        "Запись продолжает служба при выключенном экране")
                }
                if (!status.finalizing) item {
                    Action("СТОП", true) {
                        startService(Intent(this@WatchActivity, RecordingService::class.java).setAction(RecordingService.ACTION_STOP))
                    }
                }
            } else {
                if (BuildConfig.SAMSUNG_SENSOR_INCLUDED) {
                    item { CenterText(if (untilStopped) "До остановки · предел 12 ч" else "Длительность: ${minutesLabel(minutes)}") }
                    items(presetMinutes) { preset ->
                        Action(minutesLabel(preset), allowed) {
                            minutes = preset
                            untilStopped = false
                            chooseCustom = false
                        }
                    }
                    item {
                        Action("До остановки · максимум 12 ч", allowed) {
                            untilStopped = true
                            chooseCustom = false
                        }
                    }
                    item { Action("Своя длительность", allowed) { chooseCustom = !chooseCustom } }
                    if (chooseCustom) item {
                        CenterText("Введите минуты: 1–720")
                        BasicTextField(value = custom, onValueChange = { input ->
                            if (input.length <= 3 && input.all { it in '0'..'9' }) custom = input
                        }, singleLine = true, textStyle = MaterialTheme.typography.bodyMedium.copy(
                            color = MaterialTheme.colorScheme.onBackground, textAlign = TextAlign.Center
                        ), modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                        Action("Применить", allowed && (custom.toLongOrNull()?.let { it in 1L..MAX_RECORDING_MINUTES } == true)) {
                            custom.toLongOrNull()?.let { minutes = it }
                            untilStopped = false
                            chooseCustom = false
                        }
                    }
                    item { Action("СТАРТ HR + IBI", allowed) { request(Source.SAMSUNG) } }
                }
                item { Action("Тест ЧСС · 90 с", allowed) { request(Source.HEALTH_SERVICES) } }
            }
            item {
                Action("Возможности", allowed) {
                    busy = true
                    scope.launch {
                        try {
                            runtime.capabilities.value = runtime.samsung.capabilities() + runtime.health.capabilities() +
                                bleCapabilities()
                            runtime.diagnostics.emit("capabilities_checked", "sensor", fields = JSONObject()
                                .put("types", runtime.capabilities.value.size))
                            message = "Возможности проверены"
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            runtime.diagnostics.emit("capability_error", "sensor", error = error)
                            message = "Ошибка проверки возможностей"
                        } finally { busy = false }
                    }
                }
            }
            if (capabilities.isNotEmpty()) items(capabilities) { capability ->
                CenterText("${capability.source} · ${capability.name}\n${capability.state.label}" +
                    (capability.detail?.let { "\n$it" } ?: ""))
            }
            if (message.isNotBlank()) item { CenterText(message) }
            item { Action("Экспорт диагностики", allowed) { send() } }
            item { Action("Повторить отправку", allowed) { send(retry = true) } }
            item {
                Action(if (rawConsent) "Передать значения?" else "Экспорт сырой сессии", allowed) {
                    if (rawConsent) send(raw = true)
                    rawConsent = !rawConsent
                }
            }
            if (rawConsent) item {
                CenterText("ZIP будет содержать ЧСС и IBI.")
                Action("Отмена", true) { rawConsent = false }
            }
            item {
                Action("Подробные логи · 5 мин", allowed) {
                    runtime.diagnostics.enableVerbose()
                    runtime.diagnostics.emit("verbose_enabled", "activity")
                    message = "Подробные логи включены на 5 минут"
                }
            }
            item {
                Action(if (clearConsent) "Подтвердить очистку" else "Очистить логи", allowed) {
                    if (clearConsent) {
                        scope.launch(Dispatchers.IO) { runtime.diagnostics.clear() }
                        message = "Очистка журналов запрошена"
                    }
                    clearConsent = !clearConsent
                }
            }
            if (clearConsent) item { Action("Отмена", true) { clearConsent = false } }
        }
    }
}

@Composable
private fun CenteredList(content: androidx.wear.compose.foundation.lazy.ScalingLazyListScope.() -> Unit) {
    ScalingLazyColumn(
        horizontalAlignment = Alignment.CenterHorizontally,
        contentPadding = PaddingValues(horizontal = 23.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
        content = content
    )
}

@Composable
private fun CenterText(text: String, heading: Boolean = false) {
    Text(text, textAlign = TextAlign.Center,
        style = if (heading) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodySmall)
}

@Composable
private fun Action(text: String, enabled: Boolean, click: () -> Unit) {
    Button(onClick = click, enabled = enabled, modifier = Modifier.fillMaxWidth()) { CenterText(text) }
}


private fun minutesLabel(minutes: Long) =
    if (minutes % 60L == 0L && minutes != 60L) "${minutes / 60L} ч" else "$minutes мин"
