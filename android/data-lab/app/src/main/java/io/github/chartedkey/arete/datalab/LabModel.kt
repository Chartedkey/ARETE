package io.github.chartedkey.arete.datalab

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.health.connect.client.HealthConnectClient
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException

internal enum class SourceFilter(val label: String) {
    ALL("Все источники"), SAMSUNG("Samsung Health"), WATCH("Часы"), WATCH8("Galaxy Watch8 по метаданным");

    fun matches(origin: Origin) = when (this) {
        ALL -> true
        SAMSUNG -> origin.category == SourceCategory.SAMSUNG
        WATCH -> origin.device == DeviceCategory.WATCH
        WATCH8 -> origin.watch8
    }
}

internal class LabModel(application: Application) : AndroidViewModel(application) {
    private val prefs = application.getSharedPreferences("data-lab-v1", 0)
    val health = HealthAudit(application)
    val samsung = SamsungAudit(application)
    val updates = UpdateClient(application)
    val installed = BuildConfig.VERSION_CODE.toLong()
    var start by mutableStateOf(prefs.getString("start", "2026-01-01").orEmpty())
    var end by mutableStateOf(prefs.getString("end", "2027-01-01").orEmpty())
    var zone by mutableStateOf(prefs.getString("zone", ZoneId.systemDefault().id).orEmpty())
    var filter by mutableStateOf(SourceFilter.valueOf(prefs.getString("filter", "ALL") ?: "ALL"))
    var chosenMetric by mutableStateOf<Metric?>(null)
    var results by mutableStateOf<List<MetricResult>>(emptyList())
        private set
    var access by mutableStateOf<Access?>(null)
        private set
    var samsungAccess by mutableStateOf<Access?>(null)
        private set
    var scanWindow by mutableStateOf<AuditWindow?>(null)
        private set
    var runFilter by mutableStateOf(SourceFilter.ALL)
        private set
    var scanStatus by mutableStateOf("")
        private set
    var scanning by mutableStateOf(false)
        private set
    var exporting by mutableStateOf(false)
        private set
    var lastExport by mutableStateOf("")
        private set
    var autoCheck by mutableStateOf(prefs.getBoolean("autoCheck", true))
        private set
    var update by mutableStateOf<UpdateManifest?>(null)
        private set
    var apk by mutableStateOf<File?>(null)
        private set
    var updateStatus by mutableStateOf("")
        private set
    var updating by mutableStateOf(false)
        private set
    var installing by mutableStateOf(false)
    private var samsungAccessJob: Job? = null
    private var scanJob: Job? = null
    private var updateJob: Job? = null
    private val app = application

    init {
        updates.cleanup()
        refreshAccess()
    }

    fun refreshAccess() {
        viewModelScope.launch {
            access = try {
                withContext(Dispatchers.IO) { health.access() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }
        samsungAccessJob?.cancel()
        samsungAccessJob = viewModelScope.launch {
            samsungAccess = try {
                withContext(Dispatchers.IO) { samsung.access() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Access(History.PROVIDER, emptyMap(), "Не удалось проверить доступ Samsung Health.")
            }
        }
    }

    fun cancelScan() {
        scanJob?.cancel()
    }

    fun clear() {
        if (scanning || exporting) return
        results = emptyList()
        scanWindow = null
        scanStatus = ""
        lastExport = ""
    }

    fun scan(single: Metric?) {
        if (scanning || exporting || installing) return
        val window = try {
            AuditWindow.from(LocalDate.parse(start), LocalDate.parse(end), ZoneId.of(zone), Instant.now())
        } catch (_: DateTimeParseException) {
            scanStatus = "Введите даты в формате ГГГГ-ММ-ДД."
            return
        } catch (_: java.time.DateTimeException) {
            scanStatus = "Укажите действительный часовой пояс, например Europe/Moscow."
            return
        } catch (error: IllegalArgumentException) {
            scanStatus = error.message.orEmpty()
            return
        }
        val selection = filter
        prefs.edit().putString("start", start).putString("end", end).putString("zone", zone)
            .putString("filter", selection.name).apply()
        val adapters = listOf(health, samsung)
        val work = adapters.flatMap { adapter ->
            adapter.metrics.filter { single == null || it.key == single.key }.map { adapter to it }
        }
        scanning = true
        results = emptyList()
        scanWindow = window
        runFilter = selection
        scanJob = viewModelScope.launch {
            try {
                work.forEachIndexed { index, (adapter, metric) ->
                    val prefix = "${index + 1}/${work.size} · ${adapter.channel} · ${metric.label}"
                    scanStatus = prefix
                    val row = try {
                        withContext(Dispatchers.IO) {
                            if (metric.aggregate && selection != SourceFilter.ALL) {
                                MetricResult(adapter.channel, metric, Coverage.UNAVAILABLE,
                                    error = "Агрегат без разбивки по источникам. Выберите «Все источники».")
                            } else {
                                scanMetric(adapter, metric, window, selection::matches) { month, total ->
                                    scanStatus = "$prefix · месяц $month/$total"
                                }
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        MetricResult(adapter.channel, metric, Coverage.ERROR, error = "Не удалось проверить доступ")
                    }
                    results = results + row
                }
                scanStatus = "Проверка завершена · ${results.size} типов по каналам"
            } catch (cancelled: CancellationException) {
                scanStatus = "Проверка отменена · показаны завершённые типы"
                throw cancelled
            } finally {
                scanning = false
                refreshAccess()
            }
        }
    }

    fun expectExport(): Boolean {
        if (results.isEmpty() || scanning || exporting || installing) return false
        exporting = true
        return true
    }

    fun export(uri: Uri?, json: Boolean) {
        if (uri == null) {
            exporting = false
            return
        }
        val snapshot = results
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val text = if (json) technicalJson(snapshot) else technicalMarkdown(snapshot)
                    val stream = app.contentResolver.openOutputStream(uri, "wt") ?: error("No output")
                    stream.bufferedWriter(Charsets.UTF_8).use { it.write(text) }
                }
                lastExport = "Технический отчёт сохранён."
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                lastExport = "Не удалось сохранить отчёт."
            } finally {
                exporting = false
            }
        }
    }

    fun changeAutoCheck(enabled: Boolean) {
        autoCheck = enabled
        prefs.edit().putBoolean("autoCheck", enabled).apply()
    }

    fun checkUpdates(manual: Boolean) {
        if (BuildConfig.PRIVATE_COLLECTOR || BuildConfig.DEBUG || updating || installing) return
        val now = System.currentTimeMillis()
        val lastCheck = prefs.getLong("lastUpdateCheck", 0)
        if (!manual && (!autoCheck || now - lastCheck in 0 until 6 * 60 * 60 * 1000L)) return
        updateStatus = "Проверка GitHub Releases…"
        apk = null
        update = null
        runUpdate {
            prefs.edit().putLong("lastUpdateCheck", now).apply()
            updates.cleanup()
            update = withContext(Dispatchers.IO) { updates.check(installed, android.os.Build.VERSION.SDK_INT) }
            updateStatus = if (update == null) "Совместимых обновлений нет." else "Доступно обновление."
        }
    }

    fun download() {
        if (BuildConfig.PRIVATE_COLLECTOR) return
        val candidate = update ?: return
        if (updating || installing) return
        apk = null
        runUpdate {
            updateStatus = "Загрузка APK…"
            apk = withContext(Dispatchers.IO) {
                var lastProgress = -1
                updates.download(candidate) { progress ->
                    if (progress != lastProgress) {
                        lastProgress = progress
                        updateStatus = "Загрузка APK · $progress%"
                    }
                }
            }
            updateStatus = "APK проверен. Можно установить обновление."
        }
    }

    fun cancelUpdate() {
        updateJob?.cancel()
    }

    fun postpone() {
        if (updating || installing) return
        apk = null
        update = null
        updates.cleanup()
        updateStatus = "Обновление отложено."
    }

    fun installResult(installed: Boolean) {
        installing = false
        if (installed) {
            updates.cleanup()
            apk = null
            update = null
        }
        updateStatus = if (installed) "Обновление установлено." else "Установка отменена или отклонена Android."
        refreshAccess()
    }

    fun updateError(message: String) {
        updateStatus = message
    }

    private fun runUpdate(job: suspend () -> Unit) {
        updating = true
        updateJob = viewModelScope.launch {
            try {
                job()
            } catch (cancelled: CancellationException) {
                updateStatus = "Операция отменена."
                throw cancelled
            } catch (failure: Exception) {
                val message = when (failure) {
                    is java.net.UnknownHostException, is java.io.IOException ->
                        "GitHub недоступен. Проверьте сеть и повторите."
                    else -> "Не удалось проверить релиз или APK. Повторите проверку позже."
                }
                updateStatus = message
            } finally {
                updating = false
            }
        }
    }
}
