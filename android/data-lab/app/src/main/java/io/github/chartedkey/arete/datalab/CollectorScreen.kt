package io.github.chartedkey.arete.datalab

import android.content.ClipData
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CollectorScreen(model: CollectorModel, lab: LabModel, activity: MainActivity) {
    var device by remember { mutableStateOf(CollectorDevice.SAMSUNG) }
    var tokenFor by remember { mutableStateOf<CollectorDevice?>(null) }
    var editing by remember { mutableStateOf<ManualValue?>(null) }
    var showContext by remember { mutableStateOf(false) }
    var showHistory by remember { mutableStateOf(false) }
    var showImport by remember { mutableStateOf(false) }
    var importMetric by remember { mutableStateOf("sleep") }
    var exportFile by remember { mutableStateOf<File?>(null) }
    val saveZip = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        exportFile?.let { model.saveArchive(it, uri) }
        exportFile = null
    }
    val pickScreenshot = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { model.screenshot(device, it) }
    val pickJson = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { model.importFitbit(importMetric, it) }
    val selectedReview = model.reviews[device] ?: CollectorReview()
    val canCollect = !model.busy && !lab.scanning && !lab.installing

    fun collect(only: CollectorDevice?, reuse: Boolean = false, retry: Boolean = false) =
        model.collect(lab, only, reuse, retry)

    LazyColumn(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.navigationBars), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Text("Ночной сбор", style = MaterialTheme.typography.headlineSmall)
            CollectorField("Дата пробуждения", model.wake, !model.busy) { model.wake = it }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(enabled = !model.busy, onClick = model::applyWakeDate) { Text("Окно по дате") }
                listOf("Сегодня" to 0L, "Вчера" to -1L, "7 дней" to 7L, "30 дней" to 30L).forEach { (label, days) ->
                    TextButton(enabled = !model.busy, onClick = { model.preset(if (days < 1) 1 else days, days == -1L) }) {
                        Text(label)
                    }
                }
            }
            CollectorField("Начало · ГГГГ-ММ-ДДTчч:мм", model.from, !model.busy) { model.from = it }
            CollectorField("Конец · ГГГГ-ММ-ДДTчч:мм", model.until, !model.busy) { model.until = it }
            CollectorField("Часовой пояс IANA", model.zone, !model.busy) { model.zone = it }
            val window = model.preview()
            if (window == null) {
                Text("Проверьте границы и часовой пояс. Доступный диапазон до 31 дня.", color = MaterialTheme.colorScheme.error)
            } else {
                Text("${window.start.atZone(window.zone)} — ${window.end.atZone(window.zone)}" +
                    if (window.end < window.requestedEnd) " · конец ограничен текущим временем" else "")
            }
        }
        item {
            Text("Источники", style = MaterialTheme.typography.titleLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                CollectorDevice.entries.forEach {
                    FilterChip(selected = device == it, onClick = { device = it },
                        label = { Text(it.label) }, enabled = !model.busy)
                }
            }
            when (device) {
                CollectorDevice.SAMSUNG -> {
                    val grants = lab.samsungAccess?.metrics?.count { it.value == null }
                    Text(if (grants == null) lab.samsung.description else "Samsung SDK · разрешено типов: $grants. Разрешения доступны во вкладке «Аудит».")
                    val candidates = selectedReview.entries.flatMap { entry ->
                        val values = entry.report.optJSONArray("mappings")
                        (0 until (values?.length() ?: 0)).mapNotNull { values?.optString(it) }
                    }.distinct().filter { it.startsWith("candidate:") }.map { it.removePrefix("candidate:") }
                    candidates.forEach { candidate ->
                        FilterChip(selected = model.confirmedSamsungModel == candidate, enabled = !model.busy,
                            onClick = { model.acceptSamsungModel(candidate.takeUnless { it == model.confirmedSamsungModel }) },
                            label = { Text("Подтверждаю Watch8 · $candidate") })
                    }
                    if (model.confirmedSamsungModel.isNotBlank()) Text("После подтверждения повторите сбор для Samsung.")
                }
                CollectorDevice.GARMIN, CollectorDevice.FITBIT -> {
                    val supplied = if (device == CollectorDevice.GARMIN) model.garminConnected else model.fitbitConnected
                    val live = selectedReview.entries.filter { it.channel in setOf("garmin_personal_api", "google_health_api_v4") }
                    val status = when {
                        live.any { it.status == Availability.EXPIRED || it.report.string("reason") == "http_401" } -> "Последний запрос: токен истёк"
                        live.any { it.status == Availability.DENIED } -> "Последний запрос: доступ ограничен"
                        supplied -> "Временный токен в памяти"
                        else -> "Токен не введён"
                    }
                    Text(status)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(enabled = !model.busy, onClick = { tokenFor = device }) { Text("Временный токен") }
                        if (supplied) TextButton(enabled = !model.busy, onClick = { model.token(device, null) }) { Text("Удалить токен") }
                    }
                    if (device == CollectorDevice.GARMIN) {
                        CollectorToggle(model.garminConfirmed, !model.busy, "Подтверждаю, что Garmin 970 использовался в эту ночь") {
                            model.garminConfirmed = it
                        }
                    } else {
                        CollectorToggle(model.useFitbitImport, !model.busy, "Локальные JSON вместо запросов Google Health") {
                            model.useFitbitImport = it
                        }
                        OutlinedButton(enabled = !model.busy, onClick = { showImport = true }) {
                            Text("Импорт JSON страниц · ${model.importCounts.values.sum()}")
                        }
                    }
                }
            }
            CollectorToggle(model.useHealthConnect, !model.busy,
                "Добавить данные Health Connect отдельным каналом для Samsung и Fitbit") { model.useHealthConnect = it }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = canCollect, onClick = { collect(null) }) { Text("Собрать все") }
                OutlinedButton(enabled = canCollect, onClick = { collect(device) }) { Text("Собрать · ${device.label}") }
                TextButton(enabled = !model.busy, onClick = model::createManualRun) { Text("Только ручной ввод") }
            }
            if (model.collecting) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(model.progress)
                TextButton(onClick = model::cancel) { Text("Остановить сбор") }
            }
            if (model.message.isNotBlank()) Text(model.message)
        }
        item {
            val current = model.selected
            Text("Локальная история", style = MaterialTheme.typography.titleMedium)
            if (current != null) {
                Text("Выбран сбор ${current.window.wake} · ${current.window.start.atZone(current.window.zone).toLocalDateTime()} — " +
                    current.window.end.atZone(current.window.zone).toLocalDateTime())
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(enabled = model.history.isNotEmpty() && !model.busy, onClick = { showHistory = true }) {
                    Text("Выбрать сбор · ${model.history.size}")
                }
                if (current != null) {
                    TextButton(enabled = canCollect, onClick = { collect(null, reuse = true, retry = true) }) { Text("Повторить сбои") }
                    TextButton(enabled = canCollect, onClick = { collect(device, reuse = true) }) { Text("Собрать ${device.label} после синхронизации") }
                }
            }
        }
        if (model.selected != null) {
            item {
                Text(device.label, style = MaterialTheme.typography.titleLarge)
                if (selectedReview.entries.isEmpty()) Text("Источник в выбранном сборе ещё не запрошен.")
            }
            items(selectedReview.entries, key = { it.channel + ":" + it.id }) { entry ->
                Column {
                    Text("${entry.label} · ${entry.status.label}")
                    Text("${entry.channel} · страниц ${entry.report.optInt("pages")} · записей в выборке ${entry.report.optInt("records")}",
                        style = MaterialTheme.typography.bodySmall)
                    entry.report.string("reason")?.let { reason ->
                        val hint = when (reason) {
                            "http_401" -> "Получите новый временный токен."
                            "http_403", "permission" -> "Проверьте разрешения на чтение."
                            "pagination_limit_or_cycle" -> "Достигнут предел пагинации. Попробуйте меньший период."
                            "remaining_json_pages_not_imported" -> "Добавьте оставшиеся страницы JSON."
                            "target_device_unconfirmed" -> "Проверьте происхождение записей или модель устройства."
                            else -> null
                        }
                        if (hint != null) Text(hint, style = MaterialTheme.typography.bodySmall)
                    }
                    entry.report.string("freshnessUtc")?.let { Text("Последняя синхронизация · $it") }
                    val excluded = entry.report.optInt("excludedByProvenance")
                    if (excluded > 0) Text("Записей другого или неподтверждённого устройства · $excluded", style = MaterialTheme.typography.bodySmall)
                    if (entry.status != Availability.READY || entry.id != "paired_devices") {
                        TextButton(enabled = !model.busy, onClick = {
                            editing = ManualValue(label = entry.label, unit = entry.unit, comparison = entry.status == Availability.READY)
                        }) { Text(if (entry.status == Availability.READY) "Добавить сравнение с приложением" else "Дополнить вручную") }
                    }
                }
            }
            item {
                Text("Ручные записи и скриншоты", style = MaterialTheme.typography.titleMedium)
                selectedReview.manual.forEach { value ->
                    Row {
                        TextButton(enabled = !model.busy, onClick = { editing = value }) {
                            Text("${value.label} · ${value.value.ifBlank { "без значения" }} ${value.unit}")
                        }
                        TextButton(enabled = !model.busy, onClick = { model.updateManual(device, value, remove = true) }) { Text("Удалить") }
                    }
                }
                selectedReview.screenshots.forEachIndexed { index, image ->
                    Row {
                        Text("Скриншот ${index + 1}", Modifier.padding(top = 12.dp))
                        TextButton(enabled = !model.busy, onClick = { model.screenshot(device, null, image) }) { Text("Убрать") }
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(enabled = !model.busy, onClick = { editing = ManualValue() }) { Text("Добавить значение") }
                    OutlinedButton(enabled = !model.busy, onClick = { pickScreenshot.launch(arrayOf("image/png", "image/jpeg", "image/webp")) }) {
                        Text("Прикрепить скриншот")
                    }
                    OutlinedButton(enabled = !model.busy, onClick = { showContext = true }) { Text("Общий контекст сна") }
                }
            }
            item {
                Text("Экспорт ZIP", style = MaterialTheme.typography.titleMedium)
                Text("Архив содержит персональные данные и скриншоты. ZIP не зашифрован. Выберите получателя или место сохранения.")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = !model.busy, onClick = {
                        model.archives(listOf(device)) { files ->
                            exportFile = files.single()
                            saveZip.launch(files.single().name)
                        }
                    }) { Text("Сохранить ${device.label}") }
                    OutlinedButton(enabled = !model.busy, onClick = {
                        model.archives(CollectorDevice.entries) { files ->
                            val uris = ArrayList(files.map { FileProvider.getUriForFile(activity, "${activity.packageName}.updates", it) })
                            val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                                type = "application/zip"
                                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                                clipData = ClipData.newUri(activity.contentResolver, "ARETE ZIP", uris.first()).apply {
                                    uris.drop(1).forEach { addItem(ClipData.Item(it)) }
                                }
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            activity.startActivity(Intent.createChooser(intent, "Три архива ночного сбора"))
                        }
                    }) { Text("Поделиться тремя ZIP") }
                }
            }
        }
    }

    tokenFor?.let { target ->
        var text by remember { mutableStateOf("") }
        AlertDialog(onDismissRequest = { tokenFor = null },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text("Временный Bearer · ${target.label}") },
            text = { Column {
                Text("Вставьте read-only access token. Поле не сохраняется после закрытия процесса.")
                OutlinedTextField(text, { text = it }, label = { Text("Access token") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation())
            } }, confirmButton = {
                TextButton(onClick = { model.token(target, text); tokenFor = null }) { Text("Применить") }
            }, dismissButton = { TextButton(onClick = { tokenFor = null }) { Text("Отмена") } })
    }
    if (showHistory) AlertDialog(onDismissRequest = { showHistory = false },
        title = { Text("Сборы на телефоне") }, text = {
            LazyColumn {
                items(model.history, key = { it.id }) { run ->
                    TextButton(onClick = { model.select(run); showHistory = false }) {
                        Text("${run.window.wake} · ${run.created.atZone(run.window.zone).toLocalDateTime().withNano(0)}")
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = { showHistory = false }) { Text("Закрыть") } })
    if (showImport) AlertDialog(onDismissRequest = { showImport = false },
        title = { Text("Импортировать страницу Google Health") }, text = {
            LazyColumn {
                items(googleCollectorMetrics, key = { it.id }) { metric ->
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = {
                            importMetric = metric.id
                            showImport = false
                            pickJson.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
                        }) { Text("${metric.label} · ${model.importCounts[metric.id] ?: 0}") }
                        if ((model.importCounts[metric.id] ?: 0) > 0) TextButton(onClick = {
                            model.clearImports(metric.id)
                            showImport = false
                        }) { Text("Убрать страницы") }
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = { showImport = false }) { Text("Закрыть") } })
    editing?.let { current ->
        ManualDialog(current, selectedReview.screenshots, onDismiss = { editing = null }, onSave = {
            model.updateManual(device, it)
            editing = null
        })
    }
    if (showContext) ContextDialog(model.commonContext, onDismiss = { showContext = false }, onSave = { fields, consent ->
        model.saveContext(fields, consent)
        showContext = false
    })
}

@Composable
private fun CollectorField(label: String, value: String, enabled: Boolean = true, change: (String) -> Unit) {
    OutlinedTextField(value, { if (it.length <= 1_000) change(it) }, Modifier.fillMaxWidth(), enabled = enabled,
        label = { Text(label) }, singleLine = true)
}

@Composable
private fun CollectorToggle(checked: Boolean, enabled: Boolean, label: String, change: (Boolean) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Checkbox(checked, change, enabled = enabled)
        Text(label, Modifier.weight(1f))
    }
}

@Composable
private fun ManualDialog(initial: ManualValue, screenshots: List<String>, onDismiss: () -> Unit, onSave: (ManualValue) -> Unit) {
    var value by remember { mutableStateOf(initial) }
    val parsed = value.value.trim().replace(',', '.')
    val valid = parsed.isEmpty() || parsed.matches(Regex("[-+]?[0-9]{1,14}(\\.[0-9]{1,6})?"))
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Ручная запись") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            CollectorField("Название · ВСР, дыхание, стресс…", value.label) { value = value.copy(label = it) }
            CollectorField("Число · можно оставить пустым", value.value) { value = value.copy(value = it) }
            CollectorField("Единица · ms, bpm, breaths/min…", value.unit) { value = value.copy(unit = it) }
            CollectorField("Метод · RMSSD, SDNN, неизвестен…", value.method) { value = value.copy(method = it) }
            CollectorField("Шкала · например 0–100", value.scale) { value = value.copy(scale = it) }
            CollectorField("Дата или интервал в приложении", value.context) { value = value.copy(context = it) }
            CollectorField("Заметка", value.notes) { value = value.copy(notes = it) }
            CollectorToggle(value.comparison, true, "Сравнение с показателем в приложении") { value = value.copy(comparison = it) }
            screenshots.forEachIndexed { index, image ->
                CollectorToggle(image in value.screenshots, true, "Ссылка на скриншот ${index + 1}") { checked ->
                    value = value.copy(screenshots = if (checked) value.screenshots + image else value.screenshots - image)
                }
            }
        }
    }, confirmButton = {
        TextButton(enabled = value.label.isNotBlank() && valid, onClick = { onSave(value.copy(value = parsed)) }) { Text("Сохранить") }
    }, dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } })
}

@Composable
private fun ContextDialog(initial: JSONObject, onDismiss: () -> Unit, onSave: (JSONObject, Boolean) -> Unit) {
    val labels = mapOf("sleepIntent" to "Когда легли с намерением спать", "sleepOnset" to "Примерное засыпание",
        "wake" to "Пробуждение", "outOfBed" to "Подъём", "awakenings" to "Пробуждения ночью",
        "devicePlacement" to "На какой руке и как были надеты устройства")
    val fields = remember { mutableStateMapOf<String, String>().apply {
        labels.keys.forEach { put(it, initial.optJSONObject("fields")?.string(it).orEmpty()) }
    } }
    var consent by remember { mutableStateOf(initial.optBoolean("consent")) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Общий контекст сна") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            labels.forEach { (key, label) -> CollectorField(label, fields.getValue(key)) { fields[key] = it } }
            CollectorToggle(consent, true, "Включать эти сведения во все три архива") { consent = it }
        }
    }, confirmButton = {
        TextButton(onClick = { onSave(JSONObject(fields.filterValues(String::isNotBlank)), consent) }) { Text("Сохранить") }
    }, dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } })
}
