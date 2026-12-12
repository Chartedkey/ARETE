package io.github.chartedkey.arete.datalab

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val model by viewModels<LabModel>()
    private val collector by viewModels<CollectorModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val colors = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
            MaterialTheme(colorScheme = colors) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                var tab by rememberSaveable { mutableIntStateOf(1) }
                Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBars)) {
                    TabRow(selectedTabIndex = tab) {
                        Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Аудит") })
                        Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Collector") })
                    }
                    if (tab == 0) Lab(model, this@MainActivity) else CollectorScreen(collector, model, this@MainActivity)
                }
                }
            }
        }
        model.checkUpdates(manual = false)
    }

    override fun onResume() {
        super.onResume()
        model.refreshAccess()
    }
}

class PermissionsInfoActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply {
            setPadding(32, 32, 32, 32)
            setText(R.string.read_rationale)
        })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Lab(model: LabModel, activity: MainActivity) {
    val scope = rememberCoroutineScope()
    var permissionsStatus by remember { mutableStateOf("") }
    var samsungPermissionStatus by remember { mutableStateOf("") }
    var requestingSamsung by remember { mutableStateOf(false) }
    var metricMenu by remember { mutableStateOf(false) }
    var selectedDetails by remember { mutableStateOf<MetricResult?>(null) }
    val healthPermissions = rememberLauncherForActivityResult(
        PermissionController.createRequestPermissionResultContract()
    ) {
        permissionsStatus = "Выдано разрешений в этом запросе: ${it.size}"
        model.refreshAccess()
    }
    val exportJson = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) {
        model.export(it, true)
    }
    val exportMarkdown = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) {
        model.export(it, false)
    }
    val installer = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        model.installResult(it.resultCode == Activity.RESULT_OK)
    }
    val permissionSettings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        model.updateError(if (activity.packageManager.canRequestPackageInstalls()) {
            "Разрешение получено. Нажмите «Установить» ещё раз."
        } else "Установка из этого источника не разрешена.")
    }

    Scaffold(contentWindowInsets = WindowInsets.safeDrawing) { inset ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(inset),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Text("ARETE Data Lab", style = MaterialTheme.typography.headlineMedium)
                Text("Версия ${BuildConfig.VERSION_NAME} · технический аудит истории")
            }
            item {
                Text("Health Connect", style = MaterialTheme.typography.titleLarge)
                val status = when (model.health.providerStatus) {
                    HealthConnectClient.SDK_AVAILABLE -> model.access?.history?.label ?: "Проверка доступа…"
                    HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> "Установите или обновите Health Connect."
                    else -> "Health Connect недоступен на этом устройстве."
                }
                Text(status)
                Text("Android API ${android.os.Build.VERSION.SDK_INT} · клиент 1.1.0")
                if (model.health.providerStatus == HealthConnectClient.SDK_AVAILABLE) {
                    OutlinedButton(enabled = !model.scanning && !model.installing, onClick = {
                        scope.launch {
                            try {
                                val wanted = model.health.missingPermissions()
                                if (wanted.isEmpty()) permissionsStatus = "Доступные разрешения уже выданы."
                                else healthPermissions.launch(wanted)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                permissionsStatus = "Не удалось открыть запрос разрешений."
                            }
                        }
                    }) { Text("Разрешения на чтение") }
                    Text(permissionsStatus)
                    model.access?.metrics?.let { grants ->
                        Text("Типов с доступом: ${grants.values.count { it == null }} из ${grants.size}.")
                    }
                }
            }
            item {
                Text("Samsung Health Data SDK", style = MaterialTheme.typography.titleLarge)
                Text(model.samsung.description)
                model.samsungAccess?.let { access ->
                    Text(access.message ?: "Типов с доступом: ${access.metrics.values.count { it == null }}.")
                }
                if (model.samsung.canRequestPermissions) {
                    OutlinedButton(enabled = !requestingSamsung && !model.scanning && !model.installing, onClick = {
                        requestingSamsung = true
                        scope.launch {
                            try {
                                model.samsung.requestPermissions(activity)
                                samsungPermissionStatus = "Проверьте выданные разрешения в сводке."
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                samsungPermissionStatus = "Запрос отклонён. Проверьте Developer Mode for Data Read и версию Samsung Health."
                            } finally {
                                requestingSamsung = false
                                model.refreshAccess()
                            }
                        }
                    }) { Text("Samsung Health · разрешения на чтение") }
                    if (samsungPermissionStatus.isNotEmpty()) Text(samsungPermissionStatus)
                }
            }
            item {
                Text("Период", style = MaterialTheme.typography.titleLarge)
                val enabled = !requestingSamsung && !model.scanning && !model.exporting && !model.installing
                OutlinedTextField(model.start, { model.start = it }, Modifier.fillMaxWidth(),
                    label = { Text("От · включительно") }, singleLine = true, enabled = enabled)
                OutlinedTextField(model.end, { model.end = it }, Modifier.fillMaxWidth(),
                    label = { Text("До · исключительно") }, singleLine = true, enabled = enabled)
                OutlinedTextField(model.zone, { model.zone = it }, Modifier.fillMaxWidth(),
                    label = { Text("Часовой пояс · IANA") }, singleLine = true, enabled = enabled)
                Text("До текущего момента. Пустое покрытие не доказывает отсутствие измерений.")
                model.scanWindow?.let { window ->
                    Text("Последний запрос: ${window.start.atZone(window.zone)} — ${window.end.atZone(window.zone)}")
                    Text("Источники запроса: ${model.runFilter.label}")
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    SourceFilter.entries.forEach { filter ->
                        FilterChip(selected = model.filter == filter, onClick = { model.filter = filter },
                            label = { Text(filter.label) }, enabled = enabled)
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { model.scan(null) }, enabled = enabled) { Text("Проверить все") }
                    Box {
                        OutlinedButton(onClick = { metricMenu = true }, enabled = enabled) {
                            Text(model.chosenMetric?.label ?: "Выбрать метрику")
                        }
                        DropdownMenu(expanded = metricMenu, onDismissRequest = { metricMenu = false }) {
                            (model.health.metrics + model.samsung.metrics).distinctBy { it.key }.forEach { metric ->
                                DropdownMenuItem(text = { Text(metric.label) }, onClick = {
                                    metricMenu = false
                                    model.chosenMetric = metric
                                    model.scan(metric)
                                })
                            }
                        }
                    }
                    model.chosenMetric?.let { metric ->
                        TextButton(onClick = { model.scan(metric) }, enabled = enabled) { Text("Повторить метрику") }
                    }
                    if (model.scanning) TextButton(onClick = model::cancelScan) { Text("Отменить") }
                }
                Text(model.scanStatus)
            }
            if (model.results.isNotEmpty()) item {
                Text("Экспорт технического отчёта", style = MaterialTheme.typography.titleMedium)
                Text("Только сводка. Значения, точные даты, координаты и идентификаторы остаются на телефоне.")
                val enabled = !model.scanning && !model.exporting && !model.installing
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(enabled = enabled, onClick = {
                        if (model.expectExport()) exportJson.launch("arete-data-lab-report.json")
                    }) { Text("JSON") }
                    OutlinedButton(enabled = enabled, onClick = {
                        if (model.expectExport()) exportMarkdown.launch("arete-data-lab-report.md")
                    }) { Text("Markdown") }
                    TextButton(enabled = enabled, onClick = model::clear) { Text("Очистить результаты") }
                }
                Text(model.lastExport)
            }
            item {
                Text("Обновления", style = MaterialTheme.typography.titleLarge)
                if (BuildConfig.PRIVATE_COLLECTOR) {
                    Text("Установленная версия ${BuildConfig.VERSION_NAME}. Скачивайте совместимый APK из приватного ARETE-Builds и устанавливайте поверх текущей версии.")
                } else if (BuildConfig.DEBUG) {
                    Text("Тестовая сборка. Канал релизов доступен в версии с подписью владельца.")
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Switch(checked = model.autoCheck, onCheckedChange = model::changeAutoCheck)
                        Text("Проверять при запуске · раз в 6 часов")
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(enabled = !model.updating && !model.installing,
                            onClick = { model.checkUpdates(manual = true) }) { Text("Проверить обновления") }
                        if (model.updating) TextButton(onClick = model::cancelUpdate) { Text("Отменить") }
                    }
                    Text(model.updateStatus)
                    model.update?.let { candidate ->
                        Text("Новая версия ${candidate.versionName}")
                        if (candidate.notes.isNotBlank()) Text(candidate.notes)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (model.apk == null) {
                                Button(enabled = !model.updating, onClick = model::download) { Text("Загрузить") }
                            } else {
                                Button(enabled = !model.updating && !model.scanning && !model.exporting && !model.installing,
                                    onClick = install@{
                                        if (model.scanning || model.exporting || model.installing || model.updating) {
                                            return@install
                                        }
                                        try {
                                            if (!activity.packageManager.canRequestPackageInstalls()) {
                                                permissionSettings.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                                    Uri.parse("package:${activity.packageName}")))
                                            } else {
                                                model.installing = true
                                                scope.launch {
                                                    try {
                                                        val apk = checkNotNull(model.apk)
                                                        val intent = withContext(Dispatchers.IO) {
                                                            model.updates.installIntent(apk, candidate)
                                                        }
                                                        installer.launch(intent)
                                                    } catch (cancelled: CancellationException) {
                                                        model.installing = false
                                                        throw cancelled
                                                    } catch (_: Exception) {
                                                        model.installing = false
                                                        model.updateError("Не удалось проверить APK или открыть установщик.")
                                                    }
                                                }
                                            }
                                        } catch (_: Exception) {
                                            model.installing = false
                                            model.updateError("Не удалось открыть системный установщик.")
                                        }
                                    }) { Text("Установить") }
                            }
                            TextButton(enabled = !model.updating && !model.installing,
                                onClick = model::postpone) { Text("Отложить") }
                        }
                    }
                }
            }
            if (model.results.isNotEmpty()) item {
                Text("Покрытие по каналам", style = MaterialTheme.typography.titleLarge)
                Text("Месяцы показывают пересечения сессий. Счётчики каналов не складываются.")
            }
            val groups = model.results.groupBy { it.metric.key }.values.toList()
            items(groups) { group ->
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(group.first().metric.label, style = MaterialTheme.typography.titleMedium)
                        group.forEach { row ->
                            Text("${row.channel} · ${row.status.label}")
                            Text(row.totals.describe(row.metric.aggregate))
                            TextButton(onClick = { selectedDetails = row }) { Text("Подробности") }
                        }
                    }
                }
            }
        }
    }
    selectedDetails?.let { row ->
        AlertDialog(onDismissRequest = { selectedDetails = null },
            title = { Text(row.metric.label) },
            confirmButton = { TextButton(onClick = { selectedDetails = null }) { Text("Закрыть") } },
            text = {
                LazyColumn(Modifier.heightIn(max = 500.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    item {
                        Text("${row.channel} · ${row.status.label}")
                        Text("${row.metric.fields} · ${row.metric.unit}")
                        row.history?.let { Text(it.label) }
                        row.error?.let { Text(it) }
                        if (row.first != null) Text("Границы в UTC: ${row.first} — ${row.last}")
                        Text("Сегментов: ${row.totals.segments}")
                        row.cadence?.let {
                            Text("Интервалы внутри записей, с: ${it.minSeconds} / ≤${it.medianBucketUpperSeconds} / ${it.maxSeconds}. Пар: ${it.count}.")
                        }
                    }
                    items(row.months.entries.toList()) { (month, counts) ->
                        Text("$month · ${counts.describe(row.metric.aggregate)}")
                    }
                    items(row.origins.entries.toList()) { (origin, counts) ->
                        Text("${origin.category.label} · ${origin.device.label} · ${origin.localLabel}" +
                            (origin.model?.let { " · $it" } ?: "") +
                            " · ${counts.describe(row.metric.aggregate)}")
                    }
                    if (row.preview.isNotEmpty()) item { Text("Предпросмотр только на телефоне") }
                    items(row.preview) { observation ->
                        Text("${observation.start} (смещение ${observation.startOffset ?: "неизвестно"})" +
                            (observation.end?.let { " — $it (смещение ${observation.endOffset ?: "неизвестно"})" } ?: "") +
                            "\n${observation.preview}")
                        observation.lastModified?.let { Text("Изменено в UTC: $it") }
                        observation.recordingMethod?.let { Text("Метод записи по данным Health Connect: $it") }
                    }
                }
            }
        )
    }
}
