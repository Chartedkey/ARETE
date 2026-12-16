package io.github.chartedkey.arete.research

import android.content.Intent
import android.net.Uri
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import io.github.chartedkey.arete.research.connectors.coros.*
import io.github.chartedkey.arete.research.core.ConnectionState
import kotlinx.coroutines.*

internal class CorosController(
    private val app: ResearchApplication, private val scope: CoroutineScope, private val refresh: suspend () -> Unit,
) {
    private var job: Job? = null
    var busy by mutableStateOf(false)
        private set
    var progress by mutableStateOf<String?>(null)
        private set
    var pending by mutableStateOf(false)
        private set
    var linked by mutableStateOf(false)
        private set
    var message by mutableStateOf<String?>(null)
        private set
    var modelsCurrent by mutableStateOf(false)
        private set
    var models by mutableStateOf<List<String?>?>(null)
        private set
    var tools by mutableStateOf(emptySet<String>())
        private set

    private suspend fun snapshot() {
        val selected = app.repository.connections().singleOrNull {
            it.provider == COROS && it.state != ConnectionState.DISCONNECTED
        }
        linked = selected != null
        pending = selected?.let {
            app.repository.checkpoint(io.github.chartedkey.arete.research.core.SourceId("coros.${it.id.value}"))?.complete == false
        } == true
        models = null
        if (selected != null) models = app.corosStore.models(selected.id)
    }

    private fun operation(action: suspend () -> String?) {
        val previous = job
        val wasLinked = linked
        busy = true
        job = scope.launch {
            try {
                previous?.join()
                busy = true
                modelsCurrent = false
                message = action()
            } catch (cancelled: CancellationException) {
                message = "Запрос COROS остановлен."
                throw cancelled
            } catch (failure: CorosFailure) {
                message = when (failure.problem) {
                    CorosProblem.NETWORK -> "Нет связи с COROS. Повторите проверку позже."
                    CorosProblem.METADATA -> "Не удалось проверить параметры OAuth и регион COROS."
                    CorosProblem.REGISTRATION -> "COROS не подтвердил регистрацию публичного клиента."
                    CorosProblem.LOOPBACK_UNAVAILABLE -> "Локальный порт 43123 занят или недоступен. Повторите вход позже."
                    CorosProblem.CALLBACK_LIMIT -> "Слишком много неверных запросов к порту входа COROS. Начните вход заново."
                    CorosProblem.CALLBACK_TIMEOUT -> "Время ожидания COROS истекло. Начните вход заново."
                    CorosProblem.IDENTITY_UNCONFIRMED -> "COROS не подтвердил постоянный идентификатор аккаунта. Привязка остановлена."
                    CorosProblem.CALLBACK -> "Ответ авторизации недействителен или устарел."
                    CorosProblem.CONSENT_DENIED -> "Авторизация COROS отменена."
                    CorosProblem.AUTH_REQUIRED -> "Требуется повторная авторизация COROS."
                    CorosProblem.ACCOUNT_MISMATCH -> "Владелец COROS не подтверждён. Проверьте аккаунт."
                    CorosProblem.PERMISSION -> "COROS отклонил доступ."
                    CorosProblem.RATE_LIMIT -> "Лимит запросов COROS." + (failure.retryAfter?.let { " Повтор через $it с." } ?: "")
                    CorosProblem.SERVER -> "Сервис COROS временно недоступен."
                    CorosProblem.RESPONSE_SIZE -> "Ответ COROS превышает 4 МиБ."
                    CorosProblem.PROTOCOL -> when (app.coros.lastMcpFailure?.stage) {
                        CorosMcpStage.INITIALIZE, CorosMcpStage.INITIALIZED -> "Не удалось начать сеанс COROS MCP."
                        CorosMcpStage.TOOLS_LIST -> "Не удалось получить список инструментов COROS MCP."
                        CorosMcpStage.TOOL_CALL -> "COROS MCP вернул ошибку при запросе устройств."
                        CorosMcpStage.DEVICE_FORMAT -> "Не удалось распознать формат списка устройств COROS."
                        null -> "Не удалось проверить ответ COROS при авторизации или обновлении доступа."
                    }
                    CorosProblem.TOOL_UNAVAILABLE -> "COROS не предоставил совместимый инструмент чтения."
                    CorosProblem.STORAGE -> "Привязка недоступна. Отключите COROS и подключите снова."
                }
            } catch (_: Exception) {
                message = "Не удалось завершить операцию COROS."
            } finally {
                withContext(NonCancellable) {
                    try {
                        snapshot()
                        if (wasLinked || linked) refresh()
                    } catch (_: Exception) {
                        message = "Не удалось прочитать локальную привязку COROS."
                    }
                    progress = null
                busy = false
                }
            }
        }
    }

    private fun connected(info: CorosConnection): String {
        tools = info.tools
        modelsCurrent = info.models != null
        if (!modelsCurrent) return "COROS MCP подключён. Модель не определена. Данные можно загрузить."
        return "Подключено · ${info.issuer}"
    }

    fun restore() = operation {
        snapshot()
        tools = emptySet()
        if (linked) app.coros.restore()?.let(::connected) ?: "Требуется авторизация COROS." else null
    }

    fun connect(switch: Boolean, browse: (String) -> Unit) = operation {
        tools = emptySet()
        connected(app.coros.authorize(switch) { url ->
            withContext(Dispatchers.Main.immediate) { browse(url) }
        })
    }

    fun importHistory() = operation {
        val active = app.repository.connections().singleOrNull {
            it.provider == COROS && it.state == ConnectionState.CONNECTED
        } ?: throw CorosFailure(CorosProblem.AUTH_REQUIRED)
        app.corosSync.collect(active) { progress = it }
    }

    fun disconnect() = operation {
        app.coros.disconnect()
        tools = emptySet()
        "COROS отключён. История сохранена."
    }

    fun stop() = job?.cancel()
}

@Composable
internal fun CorosPanel(controller: CorosController, otherBusy: Boolean) {
    val context = LocalContext.current
    var expanded by remember { mutableStateOf(false) }
    fun connect(switch: Boolean) = controller.connect(switch) { url ->
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
    }
    Panel {
        Text("COROS MCP · вручную", style = MaterialTheme.typography.titleMedium)
        if (controller.busy) {
            Text(controller.progress ?: "Проверка подключения COROS…")
            TextButton(onClick = { controller.stop() }) { Text("Остановить") }
        } else {
            controller.message?.let { Text(it) }
            if (controller.linked) {
                Text("Сон, ночная HRV, средний пульс и сводки тренировок", style = MaterialTheme.typography.bodySmall)
                Button(enabled = !otherBusy, onClick = controller::importHistory) {
                    Text(if (controller.pending) "Продолжить импорт COROS" else "Загрузить с 12.12.2026")
                }
                controller.models?.let { models ->
                    if (controller.modelsCurrent && models.isEmpty()) Text("Нет привязанных устройств")
                    if (!controller.modelsCurrent && models.isNotEmpty()) Text("Последние сохранённые устройства")
                    models.forEach { Text(it ?: "Модель не указана") }
                }
                if (controller.tools.isNotEmpty()) {
                    TextButton(onClick = { expanded = !expanded }) { Text("Инструменты чтения · ${controller.tools.size}") }
                    if (expanded) Text(controller.tools.sorted().joinToString("\n"))
                }
                TextButton(enabled = !otherBusy, onClick = controller::restore) { Text("Проверить подключение") }
                TextButton(enabled = !otherBusy, onClick = { connect(false) }) { Text("Повторная авторизация") }
                TextButton(enabled = !otherBusy, onClick = { connect(true) }) { Text("Сменить аккаунт") }
                TextButton(enabled = !otherBusy, onClick = controller::disconnect) { Text("Отключить COROS") }
            } else {
                OutlinedButton(enabled = !otherBusy, onClick = { connect(true) }) { Text("Подключить COROS") }
            }
        }
    }
}
