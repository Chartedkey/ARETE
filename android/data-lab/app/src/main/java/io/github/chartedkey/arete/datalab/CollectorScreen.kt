package io.github.chartedkey.arete.datalab

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

private enum class CollectorSection(val label: String) {
    HOME("Ночной сбор"), CONNECTIONS("Подключения и окно"), HISTORY("История"), DETAILS("Результаты"),
    MANUAL("Дополнить показатели"), EXPORT("Экспорт ZIP")
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun CollectorScreen(model: CollectorModel, lab: LabModel, activity: MainActivity) {
    var section by rememberSaveable { mutableStateOf(CollectorSection.HOME) }
    var device by rememberSaveable { mutableStateOf(CollectorDevice.SAMSUNG) }
    var showCalendar by remember { mutableStateOf(false) }
    var showGarminKey by remember { mutableStateOf(false) }
    var tokenFor by remember { mutableStateOf<CollectorDevice?>(null) }
    var editing by remember { mutableStateOf<ManualValue?>(null) }
    var deleting by remember { mutableStateOf<CollectorRun?>(null) }
    var showContext by remember { mutableStateOf(false) }
    var showImport by remember { mutableStateOf(false) }
    var importMetric by rememberSaveable { mutableStateOf("sleep") }
    var exportPath by rememberSaveable { mutableStateOf<String?>(null) }
    val saveZip = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        exportPath?.let { model.saveArchive(File(it), uri) }
        exportPath = null
    }
    val pickScreenshot = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { model.screenshot(device, it) }
    val pickJson = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { model.importFitbit(importMetric, it) }
    val selectedReview = model.reviews[device] ?: CollectorReview()
    val canCollect = !model.busy && !lab.scanning && !lab.installing
    val current = model.matchesSelected()
    val wake = model.wake.date()
    val dayFormat = remember { DateTimeFormatter.ofPattern("dd.MM.yyyy") }
    val clockFormat = remember { DateTimeFormatter.ofPattern("dd.MM HH:mm") }
    val window = model.preview()

    fun collect(only: CollectorDevice?, retry: Boolean = false) =
        model.collect(lab.samsung, only, current, retry)

    BackHandler(section != CollectorSection.HOME) { section = CollectorSection.HOME }
    key(section) {
        LazyColumn(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.navigationBars), contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                if (section != CollectorSection.HOME) TextButton(onClick = { section = CollectorSection.HOME }) { Text("‹ К сбору") }
                Text(section.label, style = MaterialTheme.typography.headlineSmall)
                if (model.message.isNotBlank()) Text(model.message, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            when (section) {
                CollectorSection.HOME -> {
                    item {
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                            TextButton(enabled = !model.busy && wake != null, onClick = {
                                wake?.let { model.chooseWake(it.minusDays(1)) }
                            }, modifier = Modifier.semantics { contentDescription = "Предыдущий день" }) { Text("‹") }
                            OutlinedButton(enabled = !model.busy, onClick = { showCalendar = true }) {
                                Text(wake?.format(dayFormat) ?: "Дата пробуждения")
                            }
                            TextButton(enabled = !model.busy && wake != null, onClick = {
                                wake?.let { model.chooseWake(it.plusDays(1)) }
                            }, modifier = Modifier.semantics { contentDescription = "Следующий день" }) { Text("›") }
                        }
                        val compact = window?.let {
                            "${it.start.atZone(it.zone).format(clockFormat)}–${it.end.atZone(it.zone).format(clockFormat)} · ${it.zone.id}" +
                                if (it.end != it.requestedEnd) " · до текущего времени" else ""
                        }
                        Text(compact ?: "Проверьте границы окна в настройках.",
                            color = if (compact == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    items(CollectorDevice.entries, key = { it.name }) { target ->
                        val entries = if (current) model.reviews[target]?.entries.orEmpty().filter {
                            it.channel != "android_health_connect"
                        } else emptyList()
                        val connected = when (target) {
                            CollectorDevice.GARMIN -> model.garminConnected || model.hasGarminKey
                            CollectorDevice.FITBIT -> model.fitbitConnected || (model.useFitbitImport && model.importCounts.isNotEmpty())
                            CollectorDevice.SAMSUNG -> lab.samsungAccess?.metrics?.any { it.value == null } == true
                        }
                        val active = model.collecting && model.progress.startsWith(target.label)
                        val state = when {
                            active -> "Собирается"
                            entries.any { it.status in setOf(Availability.EXPIRED, Availability.DENIED) } &&
                                entries.none { it.status == Availability.READY } -> "Нужен доступ"
                            entries.any { it.status == Availability.PARTIAL } ||
                                entries.any { it.status == Availability.READY } && entries.any {
                                    it.status in setOf(Availability.ERROR, Availability.EMPTY, Availability.DENIED, Availability.EXPIRED, Availability.CANCELLED)
                                } -> "Частично"
                            entries.any { it.status == Availability.READY && it.id != "paired_devices" } -> "Получено"
                            entries.any { it.status == Availability.ERROR } -> "Ошибка"
                            entries.any { it.status == Availability.EMPTY || it.status == Availability.STALE } -> "Нет данных в окне"
                            connected -> "Готов к сбору"
                            else -> if (target == CollectorDevice.SAMSUNG) "Нужен доступ Samsung Health" else "Нужен вход или импорт"
                        }
                        OutlinedCard(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(12.dp)) {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(target.label, style = MaterialTheme.typography.titleMedium)
                                        Text(state, style = MaterialTheme.typography.bodyMedium,
                                            color = if (state == "Ошибка") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    TextButton(enabled = canCollect && window != null, onClick = { collect(target) }) { Text("Собрать") }
                                }
                                if (active) LinearProgressIndicator(Modifier.fillMaxWidth())
                                if (entries.isNotEmpty()) TextButton(onClick = { device = target; section = CollectorSection.DETAILS }) {
                                    Text("Результаты · ${entries.count { it.status == Availability.READY }}/${entries.size}")
                                }
                            }
                        }
                    }
                    item {
                        Button(enabled = canCollect && window != null, onClick = { collect(null) }, modifier = Modifier.fillMaxWidth()) {
                            Text("Собрать все")
                        }
                        if (model.collecting) {
                            Text(model.progress)
                            TextButton(onClick = model::cancel) { Text("Остановить") }
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(enabled = current && !model.busy, onClick = { section = CollectorSection.EXPORT }) { Text("Экспорт ZIP") }
                            OutlinedButton(enabled = !model.busy && window != null, onClick = {
                                if (!current) model.createManualRun()
                                section = CollectorSection.MANUAL
                            }) { Text("Дополнить показатели") }
                            TextButton(onClick = { section = CollectorSection.CONNECTIONS }) { Text("Подключения") }
                            TextButton(onClick = { section = CollectorSection.HISTORY }) { Text("История") }
                        }
                    }
                }
                CollectorSection.CONNECTIONS -> {
                    item {
                        Text("Samsung Health", style = MaterialTheme.typography.titleMedium)
                        Text(lab.samsung.description)
                        Text("Разрешения на чтение доступны во вкладке «Аудит».")
                        val codes = model.reviews[CollectorDevice.SAMSUNG]?.entries.orEmpty()
                            .filter { it.channel == SAMSUNG_COLLECTOR }.flatMap { entry ->
                                val values = entry.report.optJSONArray("mappings")
                                (0 until (values?.length() ?: 0)).mapNotNull { values?.optString(it) }
                            }.distinct().filter { it.startsWith("candidate:") }.map { it.removePrefix("candidate:") }
                        codes.forEach { code ->
                            FilterChip(selected = model.confirmedSamsungModel == code, enabled = !model.busy,
                                onClick = { model.acceptSamsungModel(code.takeUnless { it == model.confirmedSamsungModel }) },
                                label = { Text("Мой Watch8 · $code") })
                        }
                        if (model.confirmedSamsungModel.isNotBlank()) TextButton(enabled = !model.busy,
                            onClick = { model.acceptSamsungModel(null) }) { Text("Снять подтверждение модели") }
                        CollectorToggle(model.samsungOwnerAttribution, !model.busy, "В эту ночь я использовал Watch8") {
                            model.samsungOwnerAttribution = it
                        }
                        Text("Отметка владельца добавляется к сводке. Измерившее устройство может быть неизвестно.")
                    }
                    items(listOf(CollectorDevice.GARMIN, CollectorDevice.FITBIT), key = { it.name }) { source ->
                        val garmin = source == CollectorDevice.GARMIN
                        val connected = if (garmin) model.garminConnected else model.fitbitConnected
                        Text(source.label, style = MaterialTheme.typography.titleMedium)
                        Text(when {
                            connected -> "Временный токен в памяти"
                            garmin && model.hasGarminKey -> "Personal API Key сохранён локально"
                            garmin -> "Нужен Personal API Key или временный токен"
                            else -> "Нужен временный токен или импорт"
                        })
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(enabled = !model.busy, onClick = {
                                val url = if (garmin) "https://connect.garmin.com/app/settings/personalApiToken"
                                    else "https://developers.google.com/health/codelabs/make-your-first-api-call-using-oauth2-playground"
                                runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                                    .onFailure { model.message = "Браузер недоступен." }
                            }) { Text(if (garmin) "Garmin Connect" else "Инструкция Google") }
                            if (garmin) OutlinedButton(enabled = !model.busy, onClick = { showGarminKey = true }) {
                                Text(if (model.hasGarminKey) "Заменить ключ" else "Ввести ключ Garmin")
                            }
                            TextButton(enabled = !model.busy, onClick = { tokenFor = source }) { Text("Ввести Bearer") }
                            if (connected || (garmin && model.hasGarminKey)) TextButton(enabled = !model.busy, onClick = {
                                if (garmin) model.disconnectGarmin() else model.token(source, null)
                            }) { Text("Отключить") }
                        }
                        if (garmin) {
                            CollectorToggle(model.garminConfirmed, !model.busy, "Garmin 970 использовался этой ночью") {
                                model.garminConfirmed = it
                            }
                        } else {
                            CollectorToggle(model.useFitbitImport, !model.busy, "Читать импортированные JSON Google Health") {
                                model.useFitbitImport = it
                            }
                            OutlinedButton(enabled = !model.busy, onClick = { showImport = true }) {
                                Text("Страницы JSON · ${model.importCounts.values.sum()}")
                            }
                        }
                    }
                    item {
                        Text("Границы окна", style = MaterialTheme.typography.titleMedium)
                        CollectorField("Начало · ГГГГ-ММ-ДДTчч:мм", model.from, !model.busy) { model.from = it; model.resetPeriodAttribution() }
                        CollectorField("Конец · ГГГГ-ММ-ДДTчч:мм", model.until, !model.busy) { model.until = it; model.resetPeriodAttribution() }
                        CollectorField("Часовой пояс IANA", model.zone, !model.busy) { model.zone = it; model.resetPeriodAttribution() }
                    }
                }
                CollectorSection.HISTORY -> {
                    if (model.history.isEmpty()) item { Text("Сохранённых сборов пока нет.") }
                    items(model.history, key = { it.id }) { run ->
                        OutlinedCard(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(12.dp)) {
                                Text(run.window.wake.format(dayFormat), style = MaterialTheme.typography.titleMedium)
                                Text("Сохранён ${run.created.atZone(run.window.zone).format(clockFormat)} · ${run.window.zone.id}")
                                Row {
                                    TextButton(enabled = !model.busy, onClick = {
                                        model.select(run, changeWindow = true)
                                        section = CollectorSection.HOME
                                    }) { Text("Открыть сбор") }
                                    TextButton(enabled = !model.busy, onClick = { deleting = run }) { Text("Удалить") }
                                }
                            }
                        }
                    }
                }
                CollectorSection.DETAILS -> {
                    item {
                        Text(device.label, style = MaterialTheme.typography.titleMedium)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(enabled = canCollect, onClick = { collect(device, retry = true) }) { Text("Повторить сбои") }
                            if (device == CollectorDevice.SAMSUNG) {
                                OutlinedButton(enabled = current && !model.busy, onClick = model::rederiveSamsung) { Text("Пересчитать копию из архива") }
                            }
                            TextButton(enabled = !model.busy, onClick = { section = CollectorSection.MANUAL }) { Text("Дополнить показатели") }
                        }
                    }
                    items(selectedReview.entries, key = { it.channel + ":" + it.id }) { entry ->
                        Column {
                            Text("${entry.label} · ${entry.status.label}")
                            Text("${entry.channel} · страниц ${entry.report.optInt("pages")} · записей ${entry.report.optInt("records")}",
                                style = MaterialTheme.typography.bodySmall)
                            entry.report.optJSONObject("provenanceCounts")?.let { count ->
                                Text("Watch8 ${count.optInt("confirmedWatch8")} · сводки ${count.optInt("vendorSummaries")} · прочие ${count.optInt("unknownOrOther")}",
                                    style = MaterialTheme.typography.bodySmall)
                            }
                            val hint = when (entry.report.string("reason")) {
                                "http_401" -> "Получите новый временный токен."
                                "garmin_key_rejected", "garmin_renewed_token_rejected" -> "Проверьте срок ключа в Garmin Connect и замените ключ."
                                "garmin_keystore_unavailable" -> "Удалите сохранённый ключ и введите его заново."
                                "http_403", "permission" -> "Проверьте разрешения на чтение."
                                "bearer_required" -> "Введите временный токен в разделе «Подключения»."
                                "remaining_json_pages_not_imported" -> "Добавьте остальные страницы JSON."
                                "target_device_unconfirmed" -> "Проверьте модель или происхождение записей."
                                "pagination_limit_or_cycle" -> "Достигнут предел пагинации."
                                else -> null
                            }
                            if (hint != null) Text(hint, style = MaterialTheme.typography.bodySmall)
                            entry.report.string("freshnessUtc")?.let { Text("Последняя синхронизация · $it") }
                        }
                    }
                }
                CollectorSection.MANUAL -> {
                    item {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            CollectorDevice.entries.forEach { target ->
                                FilterChip(selected = device == target, onClick = { device = target },
                                    enabled = !model.busy, label = { Text(target.label) })
                            }
                        }
                        Text(selectedReview.entries.filter { it.status != Availability.READY && it.channel != "android_health_connect" }
                            .distinctBy { it.id }.joinToString(" · ") { it.label }
                            .let { if (it.isBlank()) "Добавьте значение, если оно доступно в приложении устройства." else "Без полного результата · $it" })
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Button(enabled = !model.busy && current, onClick = { editing = ManualValue() }) { Text("Добавить значение") }
                            OutlinedButton(enabled = !model.busy && current, onClick = {
                                pickScreenshot.launch(arrayOf("image/png", "image/jpeg", "image/webp"))
                            }) { Text("Прикрепить скриншот") }
                            TextButton(enabled = !model.busy && current, onClick = { showContext = true }) { Text("Общий контекст сна") }
                        }
                    }
                    items(selectedReview.manual, key = { it.id }) { value ->
                        Row {
                            TextButton(enabled = !model.busy, onClick = { editing = value }) {
                                Text("${value.label} · ${value.value.ifBlank { "без значения" }} ${value.unit}")
                            }
                            TextButton(enabled = !model.busy, onClick = { model.updateManual(device, value, remove = true) }) { Text("Удалить") }
                        }
                    }
                    items(selectedReview.screenshots, key = { it }) { image ->
                        Row {
                            Text("Скриншот ${selectedReview.screenshots.indexOf(image) + 1}", Modifier.padding(top = 12.dp))
                            TextButton(enabled = !model.busy, onClick = { model.screenshot(device, null, image) }) { Text("Убрать") }
                        }
                    }
                }
                CollectorSection.EXPORT -> {
                    item {
                        Text("ZIP содержит персональные данные и сохраняется без шифрования. Выберите получателя или место сохранения.")
                        Button(enabled = !model.busy && current, onClick = {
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
                    items(CollectorDevice.entries, key = { it.name }) { target ->
                        OutlinedButton(enabled = !model.busy && current, onClick = {
                            model.archives(listOf(target)) { files ->
                                exportPath = files.single().path
                                saveZip.launch(files.single().name)
                            }
                        }) { Text("Сохранить ${target.label}") }
                    }
                }
            }
        }
    }

    if (showCalendar) {
        val picker = rememberDatePickerState(initialSelectedDateMillis = wake?.atStartOfDay(ZoneOffset.UTC)?.toInstant()?.toEpochMilli())
        DatePickerDialog(onDismissRequest = { showCalendar = false }, confirmButton = {
            TextButton(onClick = {
                picker.selectedDateMillis?.let { model.chooseWake(Instant.ofEpochMilli(it).atOffset(ZoneOffset.UTC).toLocalDate()) }
                showCalendar = false
            }) { Text("Выбрать") }
        }, dismissButton = { TextButton(onClick = { showCalendar = false }) { Text("Отмена") } }) {
            Column(Modifier.verticalScroll(rememberScrollState())) { DatePicker(picker) }
        }
    }
    if (showGarminKey) CredentialDialog("Personal API Key", "Введите ключ Garmin. Он хранится зашифрованным на этом телефоне.",
        onDismiss = { showGarminKey = false }, onSave = { model.saveGarminKey(it); showGarminKey = false })
    tokenFor?.let { target ->
        CredentialDialog("Временный Bearer · ${target.label}", "Введите read-only access token. Он хранится только до закрытия процесса или отключения.",
            onDismiss = { tokenFor = null }, onSave = { model.token(target, it); tokenFor = null })
    }
    deleting?.let { run ->
        AlertDialog(onDismissRequest = { deleting = null }, title = { Text("Удалить сбор?") },
            text = { Text("Сбор ${run.window.wake.format(dayFormat)} и его приватные копии ZIP будут удалены с этого телефона. Копии, которые вы уже экспортировали, остаются в месте сохранения.") },
            confirmButton = { TextButton(onClick = { model.delete(run); deleting = null }) { Text("Удалить сбор") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Отмена") } })
    }
    if (showImport) AlertDialog(onDismissRequest = { showImport = false },
        title = { Text("Страницы Google Health JSON") }, text = {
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
    editing?.let { initial ->
        ManualDialog(initial, selectedReview.screenshots, onDismiss = { editing = null }, onSave = {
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
private fun CredentialDialog(title: String, description: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = onDismiss, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(title) }, text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(description)
            OutlinedTextField(text, { if (it.length <= 8_200) text = it }, label = { Text("Ключ или токен") },
                singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                visualTransformation = PasswordVisualTransformation())
        } }, confirmButton = {
            TextButton(enabled = text.isNotBlank(), onClick = { onSave(text); text = "" }) { Text("Применить") }
        }, dismissButton = { TextButton(onClick = { text = ""; onDismiss() }) { Text("Отмена") } })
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
