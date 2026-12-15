package io.github.chartedkey.arete.research

import android.app.Activity
import android.accounts.Account
import android.accounts.AccountManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.google.android.gms.auth.api.identity.Identity
import io.github.chartedkey.arete.research.connectors.googlehealth.*
import io.github.chartedkey.arete.research.core.*
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun GoogleHealthScreen(model: ResearchScreenModel, close: () -> Unit) {
    BackHandler(onBack = close)
    Scaffold { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item { TextButton(onClick = close) { Text("К обзору") } }
            item { GoogleHealthPanel(model) }
        }
    }
}

@Composable
private fun GoogleHealthPanel(model: ResearchScreenModel) {
    val context = LocalContext.current
    val job = rememberCoroutineScope()
    var consentBusy by remember { mutableStateOf(false) }
    var diagnostic by remember { mutableStateOf(false) }
    var revoke by remember { mutableStateOf<Connection?>(null) }
    val session = model.googleSession
    val busy = model.state.busy || consentBusy
    val client = remember(context) { Identity.getAuthorizationClient(context) }
    var selectedAccount by remember { mutableStateOf<Account?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        consentBusy = false
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            try {
                model.connectGoogleHealth(client.getAuthorizationResultFromIntent(result.data), selectedAccount)
            } catch (_: com.google.android.gms.common.api.ApiException) {
                model.googleAuthorizationFeedback("Play services не завершили авторизацию Google Health.")
            }
        } else model.googleAuthorizationFeedback("Предоставление доступа отменено.")
    }
    fun authorize(settings: Boolean, account: Account) {
        if (!session.available) {
            model.googleAuthorizationFeedback("Google Play services отсутствуют или требуют обновления.")
            return
        }
        selectedAccount = account
        consentBusy = true
        job.launch {
            var resolving = false
            try {
                val scopes = setOf(HealthScope.METRICS, HealthScope.SLEEP, HealthScope.ACTIVITY) +
                    if (settings) setOf(HealthScope.SETTINGS) else emptySet()
                val response = client.authorize(session.request(scopes, account)).awaitTask()
                val resolution = response.pendingIntent
                if (response.hasResolution() && resolution != null) {
                    launcher.launch(IntentSenderRequest.Builder(resolution).build())
                    resolving = true
                } else model.connectGoogleHealth(response, account)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: com.google.android.gms.common.api.ApiException) {
                model.googleAuthorizationFeedback("Авторизация Google Health не завершена · код Play services ${failure.statusCode}.")
            } catch (_: Exception) {
                model.googleAuthorizationFeedback("Не удалось открыть авторизацию Google Health.")
            } finally {
                if (!resolving) consentBusy = false
            }
        }
    }

    var requestSettings by rememberSaveable { mutableStateOf(false) }
    val accountPicker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        consentBusy = false
        val name = result.data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME)
        val type = result.data?.getStringExtra(AccountManager.KEY_ACCOUNT_TYPE)
        if (result.resultCode == Activity.RESULT_OK && !name.isNullOrBlank() && type == "com.google") {
            authorize(requestSettings, Account(name, type))
        } else model.googleAuthorizationFeedback("Аккаунт Google не выбран.")
    }
    fun selectAccount(settings: Boolean) {
        if (!session.available) {
            model.googleAuthorizationFeedback("Google Play services отсутствуют или требуют обновления.")
            return
        }
        requestSettings = settings
        consentBusy = true
        try {
            accountPicker.launch(AccountManager.newChooseAccountIntent(null, null, arrayOf("com.google"),
                null, null, null, null))
        } catch (_: android.content.ActivityNotFoundException) {
            consentBusy = false
            model.googleAuthorizationFeedback("Системный выбор аккаунта Google недоступен.")
        }
    }

    Panel {
        Text("Google Health · Fitbit", style = MaterialTheme.typography.titleMedium)
        HorizontalDivider(color = Color(0xFF35C7AF), thickness = 2.dp)
        TextButton(onClick = { selectAccount(false) }, enabled = !busy) { Text("Подключить или сменить аккаунт Google") }
        TextButton(onClick = { diagnostic = true }, enabled = !busy) { Text("Диагностический Bearer") }
        model.googleMessage?.let { Text(it) }
        model.googleProgress?.let {
            Text(it)
            TextButton(onClick = model::cancelGoogle) { Text("Остановить Google Health") }
        }
        for (connection in model.state.connections.filter { it.provider == GOOGLE_HEALTH }) {
            val online = connection.account == session.owner && connection.state == ConnectionState.CONNECTED
            GoogleConnectionCard(connection, online, busy, model, { selectAccount(true) }) { revoke = connection }
        }
        for ((index, device) in model.googleDevices.withIndex()) {
            Text("Устройство ${index + 1} · ${device.version ?: "модель неизвестна"} · ${device.type ?: "тип неизвестен"}")
            Text("Заряд · ${device.batteryPercent?.let { "$it %" } ?: "—"} · ${device.batteryStatus ?: "—"}")
            Text("Последняя синхронизация устройства · ${device.lastSync ?: "—"}")
            if (device.features.isNotEmpty()) Text("Возможности устройства · ${device.features.joinToString()}")
        }
    }
    if (diagnostic) {
        var token by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { diagnostic = false },
            title = { Text("Временная диагностика") },
            text = {
                Column {
                    Text("Вставьте краткоживущий access token. Он хранится только до отключения или завершения процесса.")
                    OutlinedTextField(token, { if (it.length <= 8192) token = it },
                        label = { Text("Access token") }, visualTransformation = PasswordVisualTransformation(), singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                }
            },
            confirmButton = {
                TextButton(enabled = token.isNotBlank(), onClick = {
                    model.connectGoogleDiagnostic(token)
                    token = ""
                    diagnostic = false
                }) { Text("Проверить") }
            },
            dismissButton = { TextButton(onClick = { diagnostic = false }) { Text("Отмена") } },
        )
    }
    revoke?.let { account ->
        AlertDialog(onDismissRequest = { revoke = null },
            title = { Text("Отозвать разрешения Google?") },
            text = { Text("Google отзовёт доступ приложения. Сохранённые данные останутся в ARETE.") },
            confirmButton = { TextButton(onClick = { model.disconnectGoogle(account, true); revoke = null }) { Text("Отозвать") } },
            dismissButton = { TextButton(onClick = { revoke = null }) { Text("Отмена") } })
    }
}

internal fun healthPreset(days: Long, today: LocalDate = LocalDate.now()) = today.minusDays(days - 1).toString()

internal fun healthStart(text: String, today: LocalDate = LocalDate.now()) =
    runCatching { LocalDate.parse(text) }.getOrNull()?.takeIf { it <= today && it.year >= 2009 }

@Composable
private fun GoogleConnectionCard(connection: Connection, online: Boolean, busy: Boolean, model: ResearchScreenModel,
                                 authorizeSettings: () -> Unit, revoke: () -> Unit) {
    var pendingReady by remember(connection.id, busy) { mutableStateOf(false) }
    val pending by produceState<HealthPeriod?>(null, connection.id, busy) {
        if (!busy) {
            value = model.pendingGooglePlan(connection)
            pendingReady = true
        }
    }
    var selectedDate by rememberSaveable(connection.id.value) { mutableStateOf<String?>(null) }
    val date = selectedDate ?: pending?.first?.toString() ?: healthPreset(7)
    val first = healthStart(date)
    var coverage by remember { mutableStateOf(false) }
    var diagnosticsOpen by rememberSaveable(connection.id.value) { mutableStateOf(false) }
    val diagnostics by model.googleDiagnostics.collectAsState()
    val pages = diagnostics[connection.id]

    val status by produceState<Triple<String?, List<DailyCoverage>, java.time.Instant?>?>(null, connection.id, first, busy, coverage) {
        value = if (first != null && !busy) model.googleStatus(connection, if (coverage) first else LocalDate.now()) else null
    }
    Text(connection.label, style = MaterialTheme.typography.titleSmall)
    Text(when {
        online && model.googleSession.diagnostic -> "Временная диагностика · доступ проверяется каждым запросом"
        online -> "Разрешения · " + model.googleSession.scopes.joinToString { it.name }
        else -> "Для получения новых данных подтвердите доступ к этому аккаунту Google."
    })
    status?.let { (lastSync, rows, latest) ->
        Text("Последний сбор ARETE · ${lastSync ?: "—"}")
        Text("Последнее измерение с подтверждённым временем · ${latest ?: "—"}")
        if (coverage) {
            for ((metric, days) in rows.filter { it.metricId.value.count { c -> c == '.' } == 1 }.groupBy { it.metricId }) {
                val statuses = days.groupingBy { coverageStatusLabels(it).joinToString(" · ") }.eachCount()
                Text("${metric.value.substringAfter('.')} · " + statuses.entries.joinToString { "${it.key} ${it.value}" })
            }
        }
    }
    Row {
        TextButton(onClick = { selectedDate = healthPreset(7) }, enabled = !busy) { Text("7 дней") }
        TextButton(onClick = { selectedDate = healthPreset(30) }, enabled = !busy) { Text("30 дней") }
    }
    OutlinedTextField(date, { if (it.length <= 10) selectedDate = it }, label = { Text("Начало · ГГГГ-ММ-ДД") },
        singleLine = true, enabled = !busy)
    if (pages != null) {
        TextButton(onClick = { diagnosticsOpen = !diagnosticsOpen }) {
            Text("Диагностика синхронизации")
        }
        if (diagnosticsOpen) {
            Text("Последняя страница", style = MaterialTheme.typography.titleSmall)
            Text(healthDiagnosticText(pages.latest), style = MaterialTheme.typography.bodySmall)
            pages.problem?.takeIf { it != pages.latest }?.let {
                Text("Последняя проблема", style = MaterialTheme.typography.titleSmall)
                Text(healthDiagnosticText(it), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    TextButton(onClick = { coverage = !coverage }, enabled = first != null && !busy) { Text("Покрытие периода") }
    if (online && first != null) {
        val continued = pending?.takeIf { it.first == first }
        fun start(mode: HealthSyncMode) = model.collectGoogle(connection, HealthPeriod(first, LocalDate.now(), mode))
        Button(onClick = {
            if (continued != null) model.collectGoogle(connection, continued) else start(HealthSyncMode.INCREMENTAL)
        }, enabled = !busy && pendingReady) {
            Text(if (continued == null) "Синхронизировать изменения"
                else "Продолжить ${continued.mode} · ${continued.first}…${continued.last}")
        }
        TextButton(onClick = { start(HealthSyncMode.FULL) }, enabled = !busy && pendingReady) {
            Text("Загрузить весь период · $first…сегодня")
        }
        TextButton(onClick = { start(HealthSyncMode.MISSING) }, enabled = !busy && pendingReady) { Text("Догрузить пропуски") }
        if (model.googleSession.diagnostic || HealthScope.SETTINGS in model.googleSession.scopes) {
            TextButton(onClick = model::diagnoseGoogle, enabled = !busy) { Text("Проверить устройства") }
        } else TextButton(onClick = authorizeSettings, enabled = !busy) { Text("Разрешить диагностику устройств") }
        TextButton(onClick = { model.disconnectGoogle(connection, false) }, enabled = !busy) { Text("Отключить Google Health") }
        if (!model.googleSession.diagnostic) TextButton(onClick = revoke, enabled = !busy) { Text("Отозвать доступ Google") }
    }
    TextButton(onClick = { model.replayGoogle(connection) }, enabled = !busy) { Text("Повторно обработать локальный архив") }
}

@Composable
internal fun GoogleDayComparison(model: ResearchScreenModel) {
    var day by rememberSaveable { mutableStateOf(LocalDate.now().toString()) }
    val date = runCatching { LocalDate.parse(day) }.getOrNull()
    val result by produceState<List<HistoryItem>>(emptyList(), date, model.state.busy) {
        value = date?.let { model.measurementDay(it, ZoneId.systemDefault(), null, null, true).items }.orEmpty()
    }
    Panel {
        Text("Сравнение Garmin и Google Health", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(day, { if (it.length <= 10) day = it }, label = { Text("Дата · ГГГГ-ММ-ДД") }, singleLine = true)
        val pairs = listOf(
            Triple("Пульс в покое", "garmin.resting_hr", "google-health.daily-resting-heart-rate.beatsPerMinute"),
            Triple("Продолжительность сна", "garmin.sleep", "google-health.sleep.summary.minutesAsleep"),
        )
        for ((name, garmin, google) in pairs) {
            Text(name, style = MaterialTheme.typography.titleSmall)
            val matching = result.filter { it.measurement.metricId.value in setOf(garmin, google) }
            for (provider in listOf(garmin to "Garmin", google to "Google Health")) {
                val entries = matching.filter { it.measurement.metricId.value == provider.first }
                if (entries.isEmpty()) Text("${provider.second} · нет сохранённых данных")
                for (entry in entries.take(12)) {
                    Text("${entry.source.label} · ${formatMeasurement(entry.measurement.value, entry.measurement.unit)}")
                }
            }
        }
    }
}
