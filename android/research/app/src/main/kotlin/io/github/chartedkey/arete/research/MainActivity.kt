package io.github.chartedkey.arete.research

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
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
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.chartedkey.arete.research.connectors.demoAdapters
import io.github.chartedkey.arete.research.connectors.coros.*
import io.github.chartedkey.arete.research.connectors.googlehealth.*
import io.github.chartedkey.arete.research.connectors.garmin.GARMIN_PROVIDER
import io.github.chartedkey.arete.research.connectors.garmin.GarminFailure
import io.github.chartedkey.arete.research.connectors.garmin.GarminSyncMode
import io.github.chartedkey.arete.research.core.*
import io.github.chartedkey.arete.research.data.MeasurementCatalog
import io.github.chartedkey.arete.research.update.UpdateChannel
import io.github.chartedkey.arete.research.update.OPEN_RESEARCH_UPDATES
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.UUID
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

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

    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        private var validated: Network? = null

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val online = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (online && validated != network) runOnUiThread {
                if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED))
                    model.networkValidated()
            }
            validated = if (online) network else null
        }

        override fun onLost(network: Network) {
            if (validated == network) validated = null
        }
    }

    override fun onStart() {
        super.onStart()
        connectivity.registerDefaultNetworkCallback(networkCallback)
        model.retryGoogleAccess()
        model.syncOnOpen()
    }

    override fun onStop() {
        connectivity.unregisterNetworkCallback(networkCallback)
        super.onStop()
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
    val catalog: MeasurementCatalog = MeasurementCatalog(emptyList(), emptyList()),
    val appearance: Appearance = Appearance.SYSTEM,
    val busy: Boolean = true,
    val failed: Boolean = false,
    val schedule: SyncSchedule = SyncSchedule(),
)

internal class ResearchScreenModel(application: Application) : AndroidViewModel(application) {
    private val graph = application as ResearchApplication
    private val repository = graph.repository
    val auto = graph.automaticSync
    var syncNotice by mutableStateOf<String?>(null)
        private set

    fun syncOnOpen() {
        viewModelScope.launch {
            try { auto.onOpen() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { syncNotice = "Не удалось проверить расписание" }
        }
    }

    var scheduling by mutableStateOf(false)
        private set

    fun requestSync() = scheduleAction {
        auto.onOpen(force = true)
        "Запрос поставлен в очередь Android"
    }

    fun saveSchedule(options: SyncSchedule) = scheduleAction {
        auto.configure(options)
        state = state.copy(schedule = options)
        if (options.connections.isEmpty()) "Автосбор остановлен" else "Расписание сохранено"
    }

    private fun scheduleAction(action: suspend () -> String) {
        if (scheduling) return
        scheduling = true
        syncNotice = null
        viewModelScope.launch {
            try {
                syncNotice = action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                syncNotice = "Не удалось применить расписание. Проверьте настройки сбора."
                // The settings transaction may already have committed before WorkManager failed.
                try {
                    val saved = auto.schedule()
                    state = state.copy(schedule = saved)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    syncNotice = "Не удалось прочитать расписание"
                }
            } finally {
                scheduling = false
            }
        }
    }

    suspend fun latestSample(connection: Connection) = repository.latestMeasurement(
        if (connection.provider == GARMIN_PROVIDER) SourceId("garmin.${connection.id.value}") else GoogleHealthSync.source(connection.id))

    suspend fun lastSuccess(connection: Connection) = if (connection.provider == GARMIN_PROVIDER)
        garminStatus[connection.id]?.lastSuccess
    else repository.setting(GoogleHealthSync.setting(connection.id, "lastSuccess"))?.let(java.time.Instant::parse)

    val apple = graph.apple
    val comparison = ComparisonStore(repository, apple)
    private val favorites = graph.getSharedPreferences("comparison", android.content.Context.MODE_PRIVATE)
    var pinned by mutableStateOf(pins(favorites.getString("pinned", null)))
        private set

    fun togglePin(metric: DailyMeasure) {
        pinned = if (metric in pinned) pinned - metric else pinned + metric
        favorites.edit().putString("pinned", pinned.joinToString(",") { it.name }).apply()
    }

    val updater = graph.updateEngine
    private var downloadJob: Job? = null
    private val registry = AdapterRegistry(demoAdapters() + listOf(graph.garminAdapter, graph.googleAdapter))
    private val garmin = graph.garminSync
    val adapters = registry.descriptors.filter { it.provider != GARMIN_PROVIDER && it.provider != GOOGLE_HEALTH }
    val garminMetrics = checkNotNull(registry.find(GARMIN_PROVIDER)).descriptor.metrics
    var garminStatus by mutableStateOf<Map<ConnectionId, GarminStatus>>(emptyMap())
        private set
    var garminProgress by mutableStateOf<GarminProgress?>(null)
        private set
    var garminMessage by mutableStateOf<String?>(null)
        private set
    private var garminJob: Job? = null

    var state by mutableStateOf(ScreenState())
        private set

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

    fun connectGarmin(existing: Connection?, key: String, start: LocalDate) = garminOperation {
        val connected = garmin.connect(existing, key, start)
        val mode = garmin.status(connected.id).resumeMode ?: GarminSyncMode.INCREMENTAL
        garmin.collect(connected, start, mode) { garminProgress = it }
    }

    fun syncGarmin(connection: Connection, start: LocalDate, mode: GarminSyncMode) = garminOperation {
        garmin.collect(connection, start, mode) { garminProgress = it }
    }

    suspend fun garminCoverage(id: ConnectionId, first: LocalDate, last: LocalDate) = garmin.coverage(id, first, last)

    suspend fun measurementDay(date: LocalDate, zone: ZoneId, source: SourceId?, metric: MetricId?, summary: Boolean) =
        repository.measurementDay(date, zone, source, metric, summary)

    suspend fun measurementRevisions(source: SourceId, record: String) = repository.measurementRevisions(source, record)

    fun disconnectGarmin(connection: Connection) = garminOperation {
        garmin.disconnect(connection)
        "Garmin отключён. История измерений сохранена."
    }

    fun cancelGarmin() { garminJob?.cancel() }

    fun deleteDemoHistory() = write { repository.deleteDemoHistory() }

    private fun garminOperation(operation: suspend () -> String) {
        if (state.busy) return
        garminJob = perform {
            garminMessage = null
            try {
                garminMessage = auto.manual(SyncQueue.GARMIN, operation)
            } catch (_: SyncInProgress) {
                garminMessage = "Идёт фоновый сбор. Дождитесь завершения или остановите его в настройках."
            } catch (_: GarminSyncBusy) {
                garminMessage = "Уже выполняется операция Garmin."
            } catch (failure: GarminFailure) {
                garminMessage = when (failure.problem) {
                    SourceFailure.AuthorizationRequired -> "Проверьте Personal API Key или замените его."
                    is SourceFailure.RateLimited -> "Garmin ограничил запросы. Повторите синхронизацию после указанного времени."
                    else -> "Не удалось завершить синхронизацию Garmin. Сохранённые данные доступны."
                }
            } catch (cancelled: CancellationException) {
                garminMessage = "Синхронизация остановлена. Сохранённые страницы доступны."
                throw cancelled
            } finally {
                garminProgress = null
            }
        }
    }

    var trainingProgress by mutableStateOf<String?>(null)
        private set
    var trainingMessage by mutableStateOf<String?>(null)
        private set
    private var trainingJob: Job? = null

    val fitAttempts get() = graph.trainingSync.fitAttempts

    suspend fun trainingEntries() = graph.training.entries()
    suspend fun trainingVersions(key: TrainingKey) = graph.training.versions(key, includeFitData = false)
    suspend fun trainingLocalOriginal(key: TrainingKey) = graph.training.localOriginalStatus(key)
    suspend fun trainingRevisionHistory(key: TrainingKey) = graph.training.revisionHistory(key)
    suspend fun trainingRevision(key: TrainingKey, ref: TrainingRevisionRef) = graph.training.readRevision(key, ref)

    fun collectTraining(connection: Connection, first: LocalDate, last: LocalDate) = trainingOperation {
        graph.trainingSync.collect(connection, first, last) { trainingProgress = it }
    }

    fun retryTraining(connection: Connection, key: TrainingKey, force: Boolean) = trainingOperation {
        graph.trainingSync.retry(connection, key, force)
    }

    fun replayTraining(key: TrainingKey) = trainingOperation { graph.trainingSync.replay(key) }

    fun replayStaleTraining() = trainingOperation {
        graph.trainingSync.replayStale { trainingProgress = it }
    }

    fun replayTrainingJson(key: TrainingKey) = trainingOperation { graph.trainingSync.replayProvider(key) }

    fun cancelTraining() { trainingJob?.cancel() }

    private fun trainingOperation(operation: suspend () -> String) {
        if (state.busy) return
        trainingJob = perform {
            trainingMessage = null
            trainingProgress = "Подготовка"
            try {
                trainingMessage = auto.manual(SyncQueue.GARMIN, operation)
            } catch (_: SyncInProgress) {
                trainingMessage = "Идёт фоновый сбор. Дождитесь завершения или остановите его в настройках."
            } catch (_: GarminSyncBusy) {
                trainingMessage = "Уже выполняется синхронизация Garmin."
            } catch (failure: GarminFailure) {
                trainingMessage = when (val reason = failure.problem) {
                    SourceFailure.AuthorizationRequired -> "Требуется повторная авторизация Garmin."
                    is SourceFailure.RateLimited -> reason.retryAtEpochSeconds?.let {
                        "Garmin ограничил запросы до ${localTime(java.time.Instant.ofEpochSecond(it), ZoneId.systemDefault())}."
                    } ?: "Garmin ограничил запросы. Повторите попытку позже."
                    else -> "Сбор прерван. Сохранена позиция для продолжения."
                }
            } catch (cancelled: CancellationException) {
                trainingMessage = "Сбор остановлен. Сохранённые данные доступны."
                throw cancelled
            } catch (_: Exception) {
                trainingMessage = "Операция с тренировками прервана. Сохранённые данные доступны."
            } finally {
                trainingProgress = null
            }
        }
    }

    fun changeAppearance(appearance: Appearance) = write {
        repository.putSetting("appearance", appearance.name)
    }

    val googleSession get() = graph.googleSession
    val googleDiagnostics get() = graph.googleSync.diagnostics
    var googleMessage by mutableStateOf<String?>(null)
        private set
    var googleProgress by mutableStateOf<String?>(null)
        private set
    var googleDevices by mutableStateOf<List<HealthDeviceDiagnostic>>(emptyList())
        private set
    private var googleJob: Job? = null

    private val recovery = GoogleAccessRecovery({ googleSession.access.value }, graph.googleSync::restoreAccess,
        android.os.SystemClock::elapsedRealtime)

    val coros = CorosController(graph, viewModelScope) {
        val catalog = repository.measurementCatalog()
        val connections = repository.connections()
        val recent = comparisonHistory(connections)
        state = state.copy(connections = connections, catalog = catalog, recent = recent)
    }

    var googleAuthorization: GoogleAuthorization? by mutableStateOf(null)

    init {
        viewModelScope.launch { updater.start() }
        viewModelScope.launch {
            try {
                refreshScreen(initial = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                state = state.copy(busy = false, failed = true)
            }
            coros.restore()
            if (googleSession.owner == null) retryGoogleAccess(force = true)
        }
        viewModelScope.launch {
            var seen = auto.activity.value.revision
            auto.activity.collect { activity ->
                if (activity.revision != seen) {
                    seen = activity.revision
                    syncNotice = null
                    if (!state.busy) {
                        val connections = repository.connections()
                        val latest = connections.filter { it.provider == GARMIN_PROVIDER }.associate { it.id to garmin.status(it.id) }
                        if (!state.busy) {
                            garminStatus = latest
                            state = state.copy(connections = connections)
                        }
                    }
                }
            }
        }
    }

    private val networkChanges = MutableStateFlow(0L)

    fun networkValidated() {
        networkChanges.value++
        retryGoogleAccess(networkChanged = true)
    }

    fun retryGoogleAccess(force: Boolean = false, networkChanged: Boolean = false) {
        if (state.busy || googleAuthorization != null || googleProgress != null) return
        viewModelScope.launch {
            when (recovery.recover(force, networkChanged)) {
                GoogleAccess.ACTIVE -> {
                    state = state.withRestoredGoogle(googleSession.owner)
                    resumeAfterRestore()
                }
                GoogleAccess.TEMPORARY_FAILURE -> if (googleSession.owner == null && googleSession.access.value != GoogleAccess.TEMPORARY_FAILURE)
                    googleSession.report(GoogleAccess.TEMPORARY_FAILURE, GoogleAccessIssue.UNKNOWN)
                else -> Unit
            }
        }
    }

    private suspend fun resumeAfterRestore() {
        try {
            auto.onGoogleRestored()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            syncNotice = "Доступ восстановлен. Не удалось поставить повторный сбор в очередь."
        }
    }

    suspend fun savedGoogleAuthorization(settings: Boolean) = graph.googleSync.savedAuthorization(settings)

    fun connectGoogleHealth(result: com.google.android.gms.auth.api.identity.AuthorizationResult, request: GoogleAuthorization) = googleOperation(restore = true) {
        graph.googleSync.connect(result.healthGrant(request.account), request)
        googleDevices = emptyList()
        "Разрешения Google Health проверены."
    }

    fun connectGoogleDiagnostic(token: String) = googleOperation {
        graph.googleSync.connect(HealthGrant(token.trim(), emptySet(), diagnostic = true))
        googleDevices = emptyList()
        "Диагностический Bearer проверен через Google Health. Токен действует только в памяти."
    }

    fun googleAuthorizationFeedback(message: String) { googleMessage = message }

    suspend fun pendingGooglePlan(connection: Connection) = graph.googleSync.pendingPlan(connection.id)

    fun collectGoogle(connection: Connection, period: HealthPeriod) = googleOperation(collecting = true) {
        val network = graph.getSystemService(ConnectivityManager::class.java)
        val recovery = GooglePageRecovery(networkChanges, allowed = {
            googleSession.owner == connection.account &&
                (!state.schedule.unmetered || !network.isActiveNetworkMetered)
        })
        graph.googleSync.collect(connection, period, recovery = recovery) { googleProgress = it }
    }

    fun replayGoogle(connection: Connection) = googleOperation {
        graph.googleSync.replay(connection) { googleProgress = it }
    }

    fun diagnoseGoogle() = googleOperation {
        googleDevices = graph.googleSync.devices()
        "Устройств в ответе Google Health · ${googleDevices.size}."
    }

    fun disconnectGoogle(connection: Connection, revoke: Boolean) = googleOperation {
        graph.googleSync.disconnect(connection, revoke)
        googleDevices = emptyList()
        "Google Health отключён. Сохранённая история доступна."
    }

    suspend fun googleStatus(connection: Connection, first: LocalDate) = Triple(
        repository.setting(GoogleHealthSync.setting(connection.id, "lastSuccess")),
        repository.dailyCoverage(GoogleHealthSync.source(connection.id), first, LocalDate.now()),
        repository.latestMeasurement(GoogleHealthSync.source(connection.id)),
    )

    suspend fun googleTrainingSeries(key: TrainingKey, first: java.time.Instant, last: java.time.Instant) =
        repository.measurementsBetween(key.source, first, last, 6000)

    fun cancelGoogle() { googleJob?.cancel() }

    private fun googleOperation(restore: Boolean = false, collecting: Boolean = false, operation: suspend () -> String) {
        if (state.busy || googleJob?.isActive == true) return
        val run: suspend () -> Unit = {
            googleProgress = "Подготовка Google Health"
            googleMessage = null
            try {
                googleMessage = auto.manual(SyncQueue.FITBIT, operation)
                if (restore) resumeAfterRestore()
            } catch (_: SyncInProgress) {
                googleMessage = "Идёт фоновый сбор. Дождитесь завершения или остановите его в настройках."
            } catch (cancelled: CancellationException) {
                googleMessage = "Остановлено. Полученные страницы и позиция сохранены."
                throw cancelled
            } catch (_: GoogleOwnerMismatch) {
                googleMessage = "Google Health вернул другого владельца. Выберите нужный аккаунт."
            } catch (failure: HealthFailure) {
                googleMessage = if (failure.http.network != null || failure.reason == HealthReason.NETWORK) {
                    val issue = when (failure.http.network) {
                        HealthNetworkIssue.DNS -> "Не удалось найти сервер Google Health."
                        HealthNetworkIssue.TIMEOUT -> "Сервер Google Health не ответил вовремя."
                        HealthNetworkIssue.TLS -> "Не удалось установить защищённое соединение с Google Health."
                        HealthNetworkIssue.INTERRUPTED -> "Соединение с Google Health прервалось."
                        else -> "Нет связи с Google Health."
                    }
                    if (collecting) "$issue Проверьте сеть и продолжите с сохранённой позиции." else issue
                } else when (failure.status) {
                    401 -> "Сессия истекла. Подтвердите доступ Google Health."
                    403 -> "Google Health отклонил запрос. Проверьте разрешения."
                    409 -> "Play services не вернули аккаунт для отзыва. Отзовите доступ в настройках аккаунта Google."
                    429 -> "Достигнут лимит Google Health. Следующая попытка · ${failure.retryAt ?: "позже"}."
                    in 500..599 -> "Сервис недоступен. Позиция сохранена. Повторите после ${failure.retryAt ?: "восстановления связи"}."
                    else -> "Не удалось выполнить операцию Google Health · ${failure.reason}."
                }
            } catch (_: Exception) {
                googleMessage = "Не удалось выполнить операцию Google Health. Сохранённая история доступна."
            } finally {
                googleProgress = null
            }
        }
        googleJob = if (collecting) viewModelScope.launch { run() } else perform(run)
    }

    // Only the legacy comparison without Garmin/Google uses full history.
    private suspend fun comparisonHistory(connections: List<Connection>) =
        if (connections.any { it.autoSupported }) emptyList() else repository.recentHistory()

    private suspend fun refreshScreen(initial: Boolean = false) {
        val connections = repository.connections()
        val appearance = repository.setting("appearance")
        garminStatus = connections.filter { it.provider == GARMIN_PROVIDER }.associate { it.id to garmin.status(it.id) }
        val recent = comparisonHistory(connections)
        val catalog = repository.measurementCatalog()
        val schedule = if (initial) auto.schedule() else state.schedule
        state = ScreenState(connections, recent, catalog,
            Appearance.entries.firstOrNull { it.name == appearance } ?: Appearance.SYSTEM, busy = false, schedule = schedule)
    }

    private fun perform(operation: suspend () -> Unit): Job {
        state = state.copy(busy = true, failed = false)
        return viewModelScope.launch {
            try {
                operation()
                refreshScreen()
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) {
                    try { refreshScreen() } catch (_: Exception) { state = state.copy(busy = false, failed = true) }
                }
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
    var showReports by rememberSaveable { mutableStateOf(false) }
    var showSummary by rememberSaveable { mutableStateOf(false) }
    var showTraining by rememberSaveable { mutableStateOf(false) }
    var showGoogleHealth by rememberSaveable { mutableStateOf(false) }
    var manageSources by rememberSaveable { mutableStateOf(false) }
    val appleVersion by model.apple.revision.collectAsState()
    val hasApple by produceState(false, appleVersion) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { model.apple.hasData() }.getOrDefault(false)
        }
    }
    val sources = state.connections.filter { it.autoSupported } + listOfNotNull(appleConnection.takeIf { hasApple })
    val active = sources.any { it.state != ConnectionState.DISCONNECTED }
    var showAdapters by rememberSaveable { mutableStateOf(false) }
    var garminDialog by remember { mutableStateOf(false) }
    var garminReplacement by remember { mutableStateOf<Connection?>(null) }
    var confirmDemoDeletion by rememberSaveable { mutableStateOf(false) }
    val garminLabels = remember(model) { (model.garminMetrics + CorosMetric.entries.map { it.definition }).associate { it.id to it.label } }
    val update by model.updater.state.collectAsState()
    val measurementState = rememberSaveableStateHolder()
    MaterialTheme(colorScheme = if (useDark) dark else light) {
        if (showUpdates) {
            androidx.activity.compose.BackHandler { setShowUpdates(false) }
            UpdateScreen(update, model, { setShowUpdates(false) }, openInstallAccess, openConfirmation,
                notificationsAllowed, openNotificationAccess)
            return@MaterialTheme
        }
        if (showReports) {
            ReportsScreen(model) { showReports = false }
            return@MaterialTheme
        }
        if (showTraining) {
            TrainingScreen(model) { showTraining = false }
            return@MaterialTheme
        }
        if (showGoogleHealth) {
            GoogleHealthScreen(model) { showGoogleHealth = false }
            return@MaterialTheme
        }
        androidx.activity.compose.BackHandler(tab == Tab.OVERVIEW && showSummary) { showSummary = false }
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
            val summary = tab == Tab.OVERVIEW && showSummary
            measurementState.SaveableStateProvider(if (summary) "summary" else tab.name) {
                val day = if (summary || tab == Tab.ARCHIVE) rememberMeasurementDay(model, summary) else null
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
                    }
                    if (state.busy) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    if (state.failed) item { Text("Не удалось выполнить операцию", color = MaterialTheme.colorScheme.error) }
                    when (tab) {
                        Tab.OVERVIEW -> {
                            item {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(onClick = { showSummary = !showSummary }, modifier = Modifier.weight(1f)) {
                                        Text(if (summary) "К обзору" else "Суточная сводка")
                                    }
                                    if (!summary) OutlinedButton(onClick = { showTraining = true }, modifier = Modifier.weight(1f)) {
                                        Text("Тренировки")
                                    }
                                }
                                if (!summary) TextButton(onClick = { showGoogleHealth = true }) { Text("Google Health · Fitbit") }
                            }
                            if (!summary && active) {
                                if (state.connections.any { it.autoSupported }) item { SyncPanel(model, useDark) }
                                item { DayDashboard(model, sources, useDark, compact = true) { tab = Tab.COMPARE } }
                                item {
                                    OutlinedButton(onClick = { manageSources = !manageSources }, modifier = Modifier.fillMaxWidth()) {
                                        Text(if (manageSources) "Скрыть подключения" else "Управление подключениями")
                                    }
                                }
                            }
                            if (summary) {
                                measurementDay(checkNotNull(day), model, summary = true)
                            } else if (!active || manageSources) {
                                item {
                                    GarminEntryCard(useDark, !state.busy) { garminReplacement = null; garminDialog = true }
                                }
                                model.garminMessage?.let { message -> item { Text(message) } }
                                model.garminProgress?.let { progress -> item { GarminSyncProgress(progress, model::cancelGarmin) } }
                                items(state.connections.filter { it.provider == GARMIN_PROVIDER }, key = { it.id.value }) { connection ->
                                    GarminCard(connection, model.garminStatus[connection.id], garminLabels, useDark,
                                        state.busy, { start, mode -> model.syncGarmin(connection, start, mode) },
                                        { first, last -> model.garminCoverage(connection.id, first, last) }, {
                                            garminReplacement = connection; garminDialog = true
                                        }, { model.disconnectGarmin(connection) })
                                }
                                item { CorosPanel(model.coros, state.busy) }
                                item {
                                    Text("Демонстрационные источники", style = MaterialTheme.typography.titleSmall)
                                    TextButton(onClick = { showAdapters = true }, enabled = !state.busy) { Text("Добавить демо-источник") }
                                }
                                items(state.connections.filter { it.provider != GARMIN_PROVIDER && it.provider != GOOGLE_HEALTH && it.provider != COROS }, key = { it.id.value }) { connection ->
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
                            }
                        }
                        Tab.COMPARE -> {
                            if (sources.isNotEmpty()) item { DayDashboard(model, sources, useDark, compact = false) {} }
                            else measurements(state.recent, garminLabels)
                        }
                        Tab.ARCHIVE -> {
                            if (hasApple) item { AppleArchive(model.apple) }
                            measurementDay(checkNotNull(day), model, summary = false)
                        }
                        Tab.SETTINGS -> item {
                            if (state.connections.any { it.autoSupported } || state.schedule.connections.isNotEmpty()) {
                                SyncPanel(model, useDark)
                                Spacer(Modifier.height(10.dp))
                            }
                            ApplePanel(model.apple)
                            Spacer(Modifier.height(10.dp))
                            Panel {
                                OutlinedButton(onClick = { showReports = true }) {
                                    Text("Диагностика и экспорт")
                                }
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
                                if (state.connections.any { it.provider != GARMIN_PROVIDER && it.provider != GOOGLE_HEALTH && it.provider != COROS }) {
                                    TextButton(onClick = { confirmDemoDeletion = true }, enabled = !state.busy) {
                                        Text("Удалить демонстрационные записи")
                                    }
                                }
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
        if (garminDialog) {
            val replacement = garminReplacement
            GarminConnectDialog(replacement != null, replacement?.let { model.garminStatus[it.id]?.start }, {
                garminDialog = false
            }) { key, start ->
                garminDialog = false
                model.connectGarmin(replacement, key, start)
            }
        }
        if (confirmDemoDeletion) {
            AlertDialog(onDismissRequest = { confirmDemoDeletion = false }, title = { Text("Удалить демонстрационные записи?") },
                text = { Text("Реальные измерения и источники сохранятся.") }, confirmButton = {
                    TextButton(onClick = { confirmDemoDeletion = false; model.deleteDemoHistory() }) { Text("Удалить демо") }
                }, dismissButton = { TextButton(onClick = { confirmDemoDeletion = false }) { Text("Отмена") } })
        }
    }
}

private fun LazyListScope.measurements(history: List<HistoryItem>, labels: Map<MetricId, String>) {
    if (history.isEmpty()) item { Text("Сохранённых измерений пока нет") }
    for ((synthetic, category) in history.groupBy { it.source.synthetic }.toSortedMap()) {
        item { Text(if (synthetic) "Демонстрационные измерения" else "Реальные измерения", style = MaterialTheme.typography.titleMedium) }
        measurementGroup(category, labels)
    }
}

private fun LazyListScope.measurementGroup(history: List<HistoryItem>, labels: Map<MetricId, String>) {
    for ((metric, methods) in history.groupBy { it.measurement.metricId }.mapValues { (_, rows) ->
        rows.groupBy { it.measurement.provenance.method }
    }) {
        for ((method, rows) in methods) {
            val name = labels[metric] ?: when (metric.value) {
                "hrv" -> "Вариабельность пульса · ${method.value.uppercase()}"
                "heart_rate" -> "Частота пульса"
                else -> "${metric.value} · ${method.value}"
            }
            item { Text(name, style = MaterialTheme.typography.titleSmall) }
            items(rows, key = { "${it.source.id.value}/${it.measurement.recordId}/${it.measurement.revision}" }) { item ->
                val value = item.measurement
                Panel {
                    Text(item.source.label, style = MaterialTheme.typography.titleMedium)
                    MeasurementValues(value, ZoneId.systemDefault())
                    Text("${value.interval.localDate ?: value.interval.start} · рев. ${value.revision}" +
                        if (item.sourceIsConnected) "" else " · отключён",
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
internal fun Panel(content: @Composable ColumnScope.() -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp), content = content)
    }
}
