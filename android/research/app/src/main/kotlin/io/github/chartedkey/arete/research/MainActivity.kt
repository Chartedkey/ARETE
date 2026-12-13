package io.github.chartedkey.arete.research

import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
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
import io.github.chartedkey.arete.research.update.InstalledBuild
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val model by viewModels<ResearchScreenModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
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
            ResearchApp(model, useDark)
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
    private val repository = RoomResearchRepository.open(application)
    private val registry = AdapterRegistry(demoAdapters())
    val adapters = registry.descriptors
    val build = InstalledBuild(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toLong())

    var state by mutableStateOf(ScreenState())
        private set

    init { perform { } }

    fun add(descriptor: AdapterDescriptor) = perform {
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

    fun disconnect(id: ConnectionId) = perform { repository.disconnect(id) }

    fun changeAppearance(appearance: Appearance) = perform {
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
private fun ResearchApp(model: ResearchScreenModel, useDark: Boolean) {
    val state = model.state
    var tab by rememberSaveable { mutableStateOf(Tab.OVERVIEW) }
    var showAdapters by rememberSaveable { mutableStateOf(false) }
    MaterialTheme(colorScheme = if (useDark) dark else light) {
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
                                Text("Версия ${model.build.versionName} (${model.build.versionCode})")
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
