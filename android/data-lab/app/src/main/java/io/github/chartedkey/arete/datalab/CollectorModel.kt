package io.github.chartedkey.arete.datalab

import android.app.Application
import android.net.Uri
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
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
    private val garminKeys = GarminKeyStore(app)
    private val garminAuthorization = GarminAuthorization(
        exchange = { exchangeGarminKey(garminKeys.read(), Instant.now()) },
        client = { collectorGet(CollectorEndpoint.GARMIN, it) }
    )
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
    var samsungOwnerAttribution by mutableStateOf(false)
    var useFitbitImport by mutableStateOf(false)
    var hasGarminKey by mutableStateOf(garminKeys.hasKey)
        private set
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
        if (bearer != null && (bearer.length !in 16..8_192 || !bearer.matches(Regex("[A-Za-z0-9._~+/-]+=*")))) {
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

    fun saveGarminKey(key: String) {
        val trimmed = key.trim()
        if (trimmed.length !in 16..8_192 || !trimmed.matches(credentialFormat)) {
            message = "Проверьте формат Personal API Key."
            return
        }
        work {
            withContext(Dispatchers.IO) { garminKeys.save(trimmed) }
            garminToken = null
            garminConnected = false
            garminAuthorization.clear()
            hasGarminKey = true
            message = "Ключ сохранён под Android Keystore. Доступ проверится при сборе."
        }
    }

    fun disconnectGarmin() = work {
        withContext(Dispatchers.IO) { garminKeys.remove() }
        garminToken = null
        garminConnected = false
        garminAuthorization.clear()
        hasGarminKey = false
        message = "Ключ и токен удалены с этого телефона. Ключ можно отозвать в Garmin Connect."
    }

    fun acceptSamsungModel(model: String?) {
        confirmedSamsungModel = model.orEmpty()
        preferences.edit().putString("owner-confirmed-samsung-model", confirmedSamsungModel).apply()
    }

    fun select(run: CollectorRun, changeWindow: Boolean = false) = work {
        selected = run
        if (changeWindow) {
            wake = run.window.wake.toString()
            from = run.window.from.toString()
            until = run.window.until.toString()
            zone = run.window.zone.id
            resetPeriodAttribution()
        }
        refresh(run)
    }

    fun chooseWake(day: LocalDate) {
        wake = day.toString()
        resetPeriodAttribution()
        applyWakeDate()
    }

    fun resetPeriodAttribution() {
        samsungOwnerAttribution = false
        garminConfirmed = false
    }

    fun matchesSelected(): Boolean = selected?.window?.let {
        it.wake.toString() == wake && it.zone.id == zone &&
            it.from.toString() == from && it.until.toString() == until
    } == true

    fun rederiveSamsung() {
        val run = selected ?: return
        work {
            val result = withContext(Dispatchers.IO) {
                store.rederiveSamsung(run, confirmedSamsungModel.ifBlank { null }, samsungOwnerAttribution)
            }
            selected = result
            refresh(result)
            message = "Копия пересчитана из сохранённых данных. Исходный сбор сохранён."
        }
    }

    fun delete(run: CollectorRun) = work {
        history = withContext(Dispatchers.IO) { store.delete(run); store.history() }
        if (selected == run) {
            selected = null
            reviews = emptyMap()
            commonContext = JSONObject()
        }
        message = "Локальный сбор удалён."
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

    fun collect(samsung: SamsungChannel, only: CollectorDevice?, reuse: Boolean, retry: Boolean) {
        val prior = selected.takeIf { reuse }
        val window = prior?.window ?: preview() ?: run { message = "Проверьте даты, время и часовой пояс."; return }
        val devices = only?.let(::listOf) ?: CollectorDevice.entries
        val sources = buildList {
            devices.forEach { device ->
                when (device) {
                    CollectorDevice.GARMIN -> add(GarminCollector(garminToken?.let {
                        collectorGet(CollectorEndpoint.GARMIN, it)
                    } ?: if (hasGarminKey) garminAuthorization.forCollection() else null, garminConfirmed))
                    CollectorDevice.SAMSUNG -> add(SamsungCollector(samsung, confirmedSamsungModel.ifBlank { null }, samsungOwnerAttribution))
                    CollectorDevice.FITBIT -> {
                        val input = imported
                        val provider = if (useFitbitImport) null else fitbitToken?.let { collectorGet(CollectorEndpoint.GOOGLE, it) }
                        add(FitbitCollector(provider, if (useFitbitImport) ({ id -> input[id].orEmpty() }) else null))
                    }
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
                    if (reviews[source.device]?.entries.orEmpty().any { it.channel == source.channel &&
                            it.report.string("reason") == "http_401" }) {
                        when (source.device) {
                            CollectorDevice.GARMIN -> { garminToken = null; garminConnected = false }
                            CollectorDevice.FITBIT -> { fitbitToken = null; fitbitConnected = false }
                            CollectorDevice.SAMSUNG -> Unit
                        }
                    }
                }
                message = "Проверьте результаты перед экспортом."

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
                if (uri != null) store.addScreenshot(run, device, screenshotPixels(read(uri, MAX_COLLECTOR_PAGE_BYTES)))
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
        if (uri?.scheme != "content") return
        work {
            withContext(Dispatchers.IO) {
                val stream = app.contentResolver.openOutputStream(uri, "wt") ?: error("No document stream")
                stream.use { out -> file.inputStream().use { it.copyTo(out) } }
            }
            message = "ZIP сохранён."
        }
    }

    private fun read(uri: Uri, max: Int): ByteArray {
        require(uri.scheme == "content")
        return checkNotNull(app.contentResolver.openInputStream(uri)).use { it.readBounded(max) }
    }

    private fun screenshotPixels(encoded: ByteArray): ByteArray {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(encoded, 0, encoded.size, options)
        require(options.outMimeType in setOf("image/png", "image/jpeg", "image/webp"))
        require(options.outWidth in 1..8192 && options.outHeight in 1..8192)
        options.inSampleSize = if (options.outWidth.toLong() * options.outHeight > 8_000_000L) 2 else 1
        require(options.outWidth.toLong() * options.outHeight / (options.inSampleSize * options.inSampleSize) <= 8_000_000L)
        options.inJustDecodeBounds = false
        val bitmap = requireNotNull(BitmapFactory.decodeByteArray(encoded, 0, encoded.size, options))
        return try {
            ByteArrayOutputStream().use { out ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                require(out.size() <= MAX_COLLECTOR_PAGE_BYTES)
                out.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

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
                message = when (failure.reason) {
                    "storage_limit" -> "Недостаточно места для сбора."
                    "saved_samsung_fields_missing" -> "В сборе нет сохранённых исходных страниц Samsung. Повторите прямой сбор."
                    else -> "Действие не завершено."
                }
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
        garminAuthorization.clear()
        fitbitToken = null
        super.onCleared()
    }
}
