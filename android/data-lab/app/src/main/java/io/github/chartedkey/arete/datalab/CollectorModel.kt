package io.github.chartedkey.arete.datalab

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

internal data class CollectorReview(
    val entries: List<ReviewEntry> = emptyList(),
    val manual: List<ManualValue> = emptyList(),
    val screenshots: List<String> = emptyList()
)

internal class CollectorModel(private val app: Application) : AndroidViewModel(app) {
    private val preferences = app.getSharedPreferences("collector-device-mapping", 0)
    private val store = CollectorStore(app.filesDir.resolve("collector"),
        BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE, BuildConfig.SOURCE_COMMIT)
    private val importsDir = app.cacheDir.resolve("collector-import-" + UUID.randomUUID())
    private var garminToken: String? = null
    private var fitbitToken: String? = null
    private var task: Job? = null
    private var imported = emptyMap<String, List<File>>()

    val zoneDefault: String get() = ZoneId.systemDefault().id
    var zone by mutableStateOf(zoneDefault)
    var wake by mutableStateOf(LocalDate.now().toString())
    var from by mutableStateOf(NightWindow.from(LocalDate.now()).toString())
    var until by mutableStateOf(NightWindow.until(LocalDate.now()).toString())
    var confirmedSamsungModel by mutableStateOf(preferences.getString("owner-confirmed-samsung-model", "").orEmpty())
        private set
    var garminConfirmed by mutableStateOf(false)
    var useHealthConnect by mutableStateOf(false)
    var useFitbitImport by mutableStateOf(false)
    var garminConnected by mutableStateOf(false)
        private set
    var fitbitConnected by mutableStateOf(false)
        private set
    var importCounts by mutableStateOf(emptyMap<String, Int>())
        private set
    var busy by mutableStateOf(false)
        private set
    var collecting by mutableStateOf(false)
        private set
    var selected by mutableStateOf<CollectorRun?>(null)
        private set
    var history by mutableStateOf(emptyList<CollectorRun>())
        private set
    var reviews by mutableStateOf(emptyMap<CollectorDevice, CollectorReview>())
        private set
    var commonContext by mutableStateOf(JSONObject())
        private set
    var message by mutableStateOf("")
    var progress by mutableStateOf("")
        private set

    init {
        viewModelScope.launch {
            history = withContext(Dispatchers.IO) { store.history() }
            history.firstOrNull()?.let { if (!busy && selected == null) select(it) }
        }
    }

    fun applyWakeDate() {
        val date = wake.date()
        if (date == null) {
            message = "Укажите дату в формате ГГГГ-ММ-ДД."
            return
        }
        from = NightWindow.from(date).toString()
        until = NightWindow.until(date).toString()
    }

    fun preset(days: Long, yesterday: Boolean = false) {
        try {
            val end = LocalDate.now(ZoneId.of(zone)).minusDays(if (yesterday) 1 else 0)
            wake = end.toString()
            if (days == 1L) applyWakeDate() else {
                from = NightWindow.from(end.minusDays(days - 1)).toString()
                until = NightWindow.until(end).toString()
            }
        } catch (_: Exception) {
            message = "Проверьте часовой пояс IANA."
        }
    }

    fun preview(): NightWindow? = runCatching { NightWindow.parse(wake, zone, from, until, Instant.now()) }.getOrNull()

    fun token(device: CollectorDevice, text: String?) {
        val bearer = text?.trim()?.removePrefix("Bearer ")?.takeUnless(String::isBlank)
        if (bearer != null && (!bearer.matches(Regex("[A-Za-z0-9._~+/-]+=*")) || bearer.length > 8_192)) {
            message = "Некорректный формат временного токена."
            return
        }
        when (device) {
            CollectorDevice.GARMIN -> { garminToken = bearer; garminConnected = bearer != null }
            CollectorDevice.FITBIT -> { fitbitToken = bearer; fitbitConnected = bearer != null }
            CollectorDevice.SAMSUNG -> return
        }
        message = if (bearer == null) "Токен удалён из памяти." else "Токен принят. Доступ проверяется при чтении."
    }

    fun acceptSamsungModel(model: String?) {
        confirmedSamsungModel = model.orEmpty()
        preferences.edit().putString("owner-confirmed-samsung-model", confirmedSamsungModel).apply()
    }

    fun select(run: CollectorRun) = work {
        selected = run
        refresh(run)
    }

    fun createManualRun() {
        val window = preview() ?: run { message = "Проверьте даты, время и часовой пояс."; return }
        work {
            val run = withContext(Dispatchers.IO) { store.create(window) }
            selected = run
            refresh(run)
            message = "Сбор создан. Можно вводить значения и прикреплять скриншоты."
        }
    }

    fun collect(lab: LabModel, only: CollectorDevice?, reuse: Boolean, retry: Boolean) {
        val prior = selected.takeIf { reuse }
        val window = prior?.window ?: preview() ?: run { message = "Проверьте даты, время и часовой пояс."; return }
        val devices = only?.let(::listOf) ?: CollectorDevice.entries
        val sources = buildList {
            devices.forEach { device ->
                when (device) {
                    CollectorDevice.GARMIN -> add(GarminCollector(garminToken?.let {
                        collectorGet("personal.connectapi.garmin.com", it)
                    }, garminConfirmed))
                    CollectorDevice.SAMSUNG -> add(LocalCollector(device, lab.samsung, confirmedSamsungModel.ifBlank { null }))
                    CollectorDevice.FITBIT -> {
                        val input = imported
                        val provider = if (useFitbitImport) null else fitbitToken?.let { collectorGet("health.googleapis.com", it) }
                        add(FitbitCollector(provider, if (useFitbitImport) ({ id -> input[id].orEmpty() }) else null))
                    }
                }
                if (useHealthConnect && device != CollectorDevice.GARMIN) {
                    add(LocalCollector(device, lab.health, confirmedSamsungModel.ifBlank { null }))
                }
            }
        }
        work(collect = true) {
            val run = prior ?: withContext(Dispatchers.IO) { store.create(window) }
            selected = run
            try {
                for (source in sources) {
                    withContext(Dispatchers.IO) {
                        store.collect(run, source, retry) { metric ->
                            progress = "${source.device.label} · $metric"
                        }
                    }
                    refresh(run)
                }
                message = "Сбор завершён. Проверьте статусы по источникам перед экспортом."
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) {
                    refresh(run)
                    message = "Сбор остановлен. Уже записанные страницы сохранены."
                }
                throw cancelled
            }
        }
    }

    fun cancel() { if (collecting) task?.cancel() }

    fun importFitbit(metric: String, uri: Uri?) {
        if (uri == null) return
        require(googleCollectorMetrics.any { it.id == metric })
        work {
            val old = imported[metric].orEmpty()
            val file = withContext(Dispatchers.IO) {
                require(old.size < 160)
                require(imported.values.flatten().sumOf(File::length) < 96L * 1024 * 1024)
                val data = JSONObject(read(uri, MAX_COLLECTOR_PAGE_BYTES).toString(Charsets.UTF_8))
                require(data.has("dataPoints") || data.has("pairedDevices") || data.length() == 0)
                val clean = (cleanResponse(data) as JSONObject).put("areteImportOmittedCursor", data.has("nextPageToken"))
                importsDir.resolve(UUID.randomUUID().toString() + ".json").also { atomic(it, clean.toString()) }
            }
            imported = imported + (metric to (old + file))
            importCounts = imported.mapValues { it.value.size }
            useFitbitImport = true
            message = "Страница добавлена. При наличии продолжения импортируйте страницы по порядку."
        }
    }

    fun clearImports(metric: String) = work {
        val files = imported[metric].orEmpty()
        withContext(Dispatchers.IO) { files.forEach(File::delete) }
        imported = imported - metric
        importCounts = imported.mapValues { it.value.size }
    }

    fun updateManual(device: CollectorDevice, value: ManualValue, remove: Boolean = false) {
        val run = selected ?: return
        work {
            withContext(Dispatchers.IO) { store.saveManual(run, device, value, remove) }
            refresh(run)
            message = if (remove) "Ручная запись удалена." else "Ручная запись сохранена."
        }
    }

    fun screenshot(device: CollectorDevice, uri: Uri?, name: String? = null) {
        val run = selected ?: return
        if (uri == null && name == null) return
        work {
            withContext(Dispatchers.IO) {
                if (uri != null) store.addScreenshot(run, device, read(uri, MAX_COLLECTOR_PAGE_BYTES))
                else store.removeScreenshot(run, device, checkNotNull(name))
            }
            refresh(run)
            message = if (uri == null) "Скриншот удалён." else "Скриншот сохранён локально."
        }
    }

    fun saveContext(fields: JSONObject, consent: Boolean) {
        val run = selected ?: return
        work {
            withContext(Dispatchers.IO) { store.saveContext(run, fields, consent) }
            refresh(run)
        }
    }

    fun archives(devices: List<CollectorDevice>, ready: (List<File>) -> Unit) {
        val run = selected ?: return
        work {
            val files = withContext(Dispatchers.IO) { devices.map { store.archive(run, it) } }
            ready(files)
        }
    }

    fun saveArchive(file: File, uri: Uri?) {
        if (uri == null) return
        work {
            withContext(Dispatchers.IO) {
                val stream = app.contentResolver.openOutputStream(uri, "wt") ?: error("No document stream")
                stream.use { out -> file.inputStream().use { it.copyTo(out) } }
            }
            message = "ZIP сохранён."
        }
    }

    private fun read(uri: Uri, max: Int): ByteArray =
        checkNotNull(app.contentResolver.openInputStream(uri)).use { it.readBounded(max) }

    private suspend fun refresh(run: CollectorRun) {
        val data = withContext(Dispatchers.IO) {
            Triple(store.history(), store.context(run), CollectorDevice.entries.associateWith {
                CollectorReview(store.reviews(run, it), store.manual(run, it), store.screenshots(run, it))
            })
        }
        history = data.first
        commonContext = data.second
        reviews = data.third
    }

    private fun work(collect: Boolean = false, block: suspend () -> Unit) {
        if (busy) return
        busy = true
        collecting = collect
        message = ""
        task = viewModelScope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: CollectorFailure) {
                message = if (failure.reason == "storage_limit") "Недостаточно места для сбора." else "Действие не завершено."
            } catch (_: Exception) {
                message = "Действие не завершено. Проверьте формат файла, поля или доступное место."
            } finally {
                progress = ""
                collecting = false
                busy = false
            }
        }
    }

    override fun onCleared() {
        garminToken = null
        fitbitToken = null
        super.onCleared()
    }
}
