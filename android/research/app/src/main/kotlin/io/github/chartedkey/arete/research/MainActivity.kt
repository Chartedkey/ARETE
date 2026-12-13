package io.github.chartedkey.arete.research

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.chartedkey.arete.research.connectors.demoAdapters
import io.github.chartedkey.arete.research.core.*
import io.github.chartedkey.arete.research.data.RoomResearchRepository
import io.github.chartedkey.arete.research.update.UpdateChannel
import io.github.chartedkey.arete.research.update.OPEN_RESEARCH_UPDATES
import kotlinx.coroutines.Job
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val model by viewModels<ResearchScreenModel>()
    private var showUpdates by mutableStateOf(false)
    private var notificationsAllowed by mutableStateOf(false)
    private val requestNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        refreshNotifications()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        showUpdates = savedInstanceState?.getBoolean("showUpdates") ?: (intent.action == OPEN_RESEARCH_UPDATES)
        setContent {
            val useDark = when (model.state.appearance) {
                Appearance.SYSTEM -> isSystemInDarkTheme()
                Appearance.LIGHT -> false
                Appearance.DARK -> true
            }
            SideEffect {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !useDark
                    isAppearanceLightNavigationBars = !useDark
                }
            }
            ResearchApp(model, useDark, openInstallAccess = {
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.fromParts("package", packageName, null)))
            }, openConfirmation = ::startActivity, showUpdates = showUpdates,
                setShowUpdates = { showUpdates = it }, notificationsAllowed = notificationsAllowed,
                openNotificationAccess = ::openNotificationAccess)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == OPEN_RESEARCH_UPDATES) showUpdates = true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("showUpdates", showUpdates)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        refreshNotifications()
    }

    private fun refreshNotifications() {
        notificationsAllowed = model.updater.notificationsAllowed()
        if (notificationsAllowed) lifecycleScope.launch { model.updater.refreshNotification() }
    }

    private fun openNotificationAccess() {
        val preferences = getPreferences(MODE_PRIVATE)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            (!preferences.getBoolean("askedForNotifications", false) ||
                shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS))) {
            preferences.edit().putBoolean("askedForNotifications", true).apply()
            requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
        }
    }
}

internal enum class Appearance(val title: String) {
    SYSTEM("Системная"), LIGHT("Светлая"), DARK("Тёмная")
}

internal data class ScreenState(
    val connections: List<Connection> = emptyList(),
    val recent: List<HistoryItem> = emptyList(),
    val history: List<HistoryItem> = emptyList(),
    val appearance: Appearance = Appearance.SYSTEM,
    val busy: Boolean = true,
    val failed: Boolean = false,
)

internal class ResearchScreenModel(application: Application) : AndroidViewModel(application) {
    private val graph = application as ResearchApplication
    private val repository = graph.repository
    val updater = graph.updateEngine
    private var downloadJob: Job? = null
    private val registry = AdapterRegistry(demoAdapters())
    val adapters = registry.descriptors

    var state by mutableStateOf(ScreenState())
        private set

    init {
        viewModelScope.launch { updater.start() }
        perform { }
    }

    fun checkUpdate() = viewModelScope.launch { updater.check(manual = true) }
    fun channel(channel: UpdateChannel) = viewModelScope.launch { updater.selectChannel(channel) }
    fun automatic(enabled: Boolean) = viewModelScope.launch { updater.setAutomatic(enabled) }
    fun wifiOnly(enabled: Boolean) = viewModelScope.launch { updater.setWifiOnly(enabled) }
    fun defer() = viewModelScope.launch { updater.remindLater() }
    fun download() {
        if (downloadJob?.isActive != true) downloadJob = viewModelScope.launch { updater.downloadAndInstall() }
    }
    fun cancelUpdate() {
        if (downloadJob?.isActive == true) downloadJob?.cancel()
        else viewModelScope.launch { updater.cancelInstall() }
    }
    fun confirm(launch: (Intent) -> Unit) = viewModelScope.launch {
        updater.takeConfirmation()?.let {
            try { launch(it) } catch (_: android.content.ActivityNotFoundException) { updater.cancelInstall() }
        }
    }

    private fun write(operation: suspend () -> Unit) = perform { updater.coordinatedWrite(operation) }

    fun add(descriptor: AdapterDescriptor) = write {
        val adapter = checkNotNull(registry.find(descriptor.provider))
        val connectionId = ConnectionId(UUID.randomUUID().toString())
        val sourceId = SourceId(UUID.randomUUID().toString())
        val label = "${descriptor.label} · ${connectionId.value.take(5)}"
        val connection = Connection(connectionId, descriptor.provider, AccountRef(connectionId.value), label, ConnectionState.CONNECTED)
        repository.register(connection, Source(sourceId, connectionId, label, true), adapter.devices(connection), descriptor.metrics)
        var checkpoint: Checkpoint? = null
        do {
            val result = adapter.read(connection, checkpoint?.nextCursor)
            check(result is PageResult.Received)
            val write = repository.savePage(sourceId, checkpoint, result.page)
            check(write is WriteOutcome.Accepted)
            checkpoint = write.checkpoint
        } while (!checkNotNull(checkpoint).complete)
    }

    fun disconnect(id: ConnectionId) = write { repository.disconnect(id) }

    fun changeAppearance(appearance: Appearance) = write {
        repository.putSetting("appearance", appearance.name)
    }

    private fun perform(operation: suspend () -> Unit) {
        viewModelScope.launch {
            state = state.copy(busy = true, failed = false)
            try {
                operation()
                val appearance = repository.setting("appearance")
                state = ScreenState(repository.connections(), repository.history(true), repository.history(false),
                    Appearance.entries.firstOrNull { it.name == appearance } ?: Appearance.SYSTEM, busy = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                state = state.copy(busy = false, failed = true)
            }
        }
    }
}

private enum class Tab(val title: String) {
    OVERVIEW("Обзор"), COMPARE("Сравнение"), ARCHIVE("Архив"), SETTINGS("Настройки")
}

private val light = lightColorScheme(
    background = Color(0xFFF3F7FA), surface = Color(0xFFFFFFFF), surfaceContainer = Color(0xFFE7EFF4),
    primary = Color(0xFF245C70), onPrimary = Color.White, secondaryContainer = Color(0xFFD8E9EF),
    onSecondaryContainer = Color(0xFF173944), onSurface = Color(0xFF182A34), onSurfaceVariant = Color(0xFF425F6D),
    outlineVariant = Color(0xFFCFDCE3),
)
private val dark = darkColorScheme(
    background = Color(0xFF101B22), surface = Color(0xFF182A34), surfaceContainer = Color(0xFF203440),
    primary = Color(0xFF9CD4E5), onPrimary = Color(0xFF173944), secondaryContainer = Color(0xFF29434E),
    onSecondaryContainer = Color(0xFFE5F0F6), onSurface = Color(0xFFE5F0F6), onSurfaceVariant = Color(0xFF9CB8C7),
    outlineVariant = Color(0xFF29434E),
)

@Composable
private fun ResearchApp(
    model: ResearchScreenModel, useDark: Boolean, openInstallAccess: () -> Unit, openConfirmation: (Intent) -> Unit,
    showUpdates: Boolean, setShowUpdates: (Boolean) -> Unit, notificationsAllowed: Boolean,
    openNotificationAccess: () -> Unit,
) {
    val state = model.state
    var tab by rememberSaveable { mutableStateOf(Tab.OVERVIEW) }
    var showAdapters by rememberSaveable { mutableStateOf(false) }
    val update by model.updater.state.collectAsState()
    MaterialTheme(colorScheme = if (useDark) dark else light) {
        if (showUpdates) {
            androidx.activity.compose.BackHandler { setShowUpdates(false) }
            UpdateScreen(update, model, { setShowUpdates(false) }, openInstallAccess, openConfirmation,
                notificationsAllowed, openNotificationAccess)
            return@MaterialTheme
        }
        Scaffold(
            bottomBar = {
                Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                    Row(
                        Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 4.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                    ) {
                        for (entry in Tab.entries) {
                            if (tab == entry) {
                                FilledTonalButton(onClick = {}, contentPadding = PaddingValues(horizontal = 7.dp)) {
                                    Text(entry.title, style = MaterialTheme.typography.labelMedium)
                                }
                            } else {
                                TextButton(onClick = { tab = entry }, contentPadding = PaddingValues(horizontal = 7.dp)) {
                                    Text(entry.title, style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    }
                }
            },
        ) { padding ->
            key(tab) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    contentPadding = PaddingValues(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    item {
                        Text("ARETE Research", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.height(6.dp))
                        Text(tab.title, style = MaterialTheme.typography.headlineMedium)
                        Spacer(Modifier.height(6.dp))
                        Text("Синтетические данные", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (state.busy) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    if (state.failed) item { Text("Не удалось выполнить операцию", color = MaterialTheme.colorScheme.error) }
                    when (tab) {
                        Tab.OVERVIEW -> {
                            item {
                                Button(onClick = { showAdapters = true }, enabled = !state.busy) { Text("Добавить демо-источник") }
                            }
                            if (state.connections.isEmpty() && !state.busy) item { Text("Источники пока отсутствуют") }
                            items(state.connections, key = { it.id.value }) { connection ->
                                Panel {
                                    Text(connection.label, style = MaterialTheme.typography.titleMedium)
                                    if (connection.state == ConnectionState.CONNECTED) {
                                        TextButton(onClick = { model.disconnect(connection.id) }, enabled = !state.busy) {
                                            Text("Отключить")
                                        }
                                    } else {
                                        Text("Отключён")
                                    }
                                }
                            }
                            measurements(state.recent)
                        }
                        Tab.COMPARE -> measurements(state.recent)
                        Tab.ARCHIVE -> measurements(state.history)
                        Tab.SETTINGS -> item {
                            Panel {
                                Text("Тема", style = MaterialTheme.typography.titleMedium)
                                for (appearance in Appearance.entries) {
                                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                        RadioButton(
                                            selected = appearance == state.appearance,
                                            onClick = { model.changeAppearance(appearance) },
                                            enabled = !state.busy,
                                        )
                                        Text(appearance.title)
                                    }
                                }
                                Text("Версия ${update.installed.versionName} (${update.installed.versionCode})")
                                OutlinedButton(onClick = { setShowUpdates(true) }) { Text("Обновление приложения") }
                            }
                        }
                    }
                }
            }
        }
        if (showAdapters) {
            AlertDialog(onDismissRequest = { showAdapters = false }, title = { Text("Добавить демо-источник") }, text = {
                Column {
                    for (descriptor in model.adapters) {
                        TextButton(onClick = { showAdapters = false; model.add(descriptor) }) { Text(descriptor.label) }
                    }
                }
            }, confirmButton = { TextButton(onClick = { showAdapters = false }) { Text("Отмена") } })
        }
    }
}

private fun LazyListScope.measurements(history: List<HistoryItem>) {
    if (history.isEmpty()) item { Text("Сохранённых измерений пока нет") }
    for ((metric, methods) in history.groupBy { it.measurement.metricId }.mapValues { (_, rows) ->
        rows.groupBy { it.measurement.provenance.method }
    }) {
        for ((method, rows) in methods) {
            val name = when (metric.value) {
                "hrv" -> "Вариабельность пульса · ${method.value.uppercase()}"
                "heart_rate" -> "Частота пульса"
                else -> "${metric.value} · ${method.value}"
            }
            item { Text(name, style = MaterialTheme.typography.titleSmall) }
            items(rows) { item ->
                val value = item.measurement
                Panel {
                    Text(item.source.label, style = MaterialTheme.typography.titleMedium)
                    if (value.samples.isEmpty()) {
                        Text(value.value?.let { "$it ${value.unit.value}" } ?: "Значение отсутствует")
                    } else {
                        Text(value.samples.joinToString(" · ") { it.value?.toString() ?: "пропуск" } + " ${value.unit.value}")
                    }
                    Text("${value.interval.localDate ?: value.interval.start} · рев. ${value.revision}" +
                        if (item.sourceIsConnected) "" else " · отключён",
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun Panel(content: @Composable ColumnScope.() -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp), content = content)
    }
}
