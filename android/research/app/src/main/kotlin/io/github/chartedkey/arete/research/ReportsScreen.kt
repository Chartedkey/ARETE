package io.github.chartedkey.arete.research

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import io.github.chartedkey.arete.research.core.*
import java.io.File
import java.io.OutputStream
import java.time.LocalDate
import kotlinx.coroutines.*

private suspend fun Context.shareReport(zip: Boolean, write: suspend (OutputStream) -> Unit) {
    val directory = File(cacheDir, "reports")
    val file = withContext(Dispatchers.IO) {
        directory.mkdirs()
        directory.listFiles()?.filter { it.lastModified() < System.currentTimeMillis() - 86_400_000L }
            ?.forEach { it.delete() }
        File.createTempFile("ARETE-", if (zip) ".zip" else ".txt", directory)
    }
    try {
        withContext(Dispatchers.IO) { file.outputStream().use { write(it) } }
        currentCoroutineContext().ensureActive()
        val uri = FileProvider.getUriForFile(this, "$packageName.reports", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = if (zip) "application/zip" else "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri("ARETE", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Поделиться"))
    } catch (failure: Exception) {
        file.delete()
        throw failure
    }
}

@Composable
private fun Choice(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(checked, onValueChange = change).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, onCheckedChange = null)
        Text(label, Modifier.padding(start = 10.dp))
    }
}

private fun <T> Set<T>.toggle(value: T) = if (value in this) this - value else this + value
private fun date(text: String) = runCatching { LocalDate.parse(text) }.getOrNull()?.takeIf { it.year in 1900..9999 }

@Composable
internal fun ReportsScreen(model: ResearchScreenModel, close: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as ResearchApplication
    val scope = rememberCoroutineScope()
    val catalog = model.state.catalog
    val aliases = remember(catalog) {
        catalog.sources.mapIndexed { index, source ->
            source.id to sourceAlias(model.state.connections.first { it.id == source.connectionId }, index + 1)
        }.toMap()
    }
    var report by remember { mutableStateOf<String?>(null) }
    var failure by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var expanded by remember { mutableStateOf(false) }
    var available by remember { mutableStateOf<Map<SourceId, List<MetricId>>>(emptyMap()) }
    var entries by remember { mutableStateOf<List<TrainingEntry>>(emptyList()) }
    var sources by remember { mutableStateOf(emptySet<SourceId>()) }
    var selected by remember { mutableStateOf(emptySet<MetricId>()) }
    var workouts by remember { mutableStateOf(emptySet<TrainingKey>()) }
    var first by remember { mutableStateOf(LocalDate.now().minusDays(6).toString()) }
    var last by remember { mutableStateOf(LocalDate.now().toString()) }
    var fit by remember { mutableStateOf(false) }
    var api by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<ExportSelection?>(null) }
    LaunchedEffect(app) {
        try {
            report = app.diagnosticReport()
            entries = model.trainingEntries()
            available = aliases.keys.associateWith { app.repository.reports.metrics(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failure = true
        }
    }
    fun share(selection: ExportSelection?) {
        if (job != null) return
        failure = false
        job = scope.launch {
            try {
                context.shareReport(selection != null) { stream ->
                    if (selection == null) stream.write(checkNotNull(report).encodeToByteArray())
                    else ResearchArchive(app.repository.reports, app.training).write(selection, stream)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failure = true
            } finally {
                job = null
            }
        }
    }
    val start = date(first)
    val end = date(last)
    val valid = start != null && end != null && start <= end
    val matching = remember(entries, sources, start, end) {
        entries.filter { it.key.source in sources && start != null && end != null &&
            it.date?.let { day -> day in start..end } == true }
    }
    val included = matching.filter { it.key in workouts }
    val metrics = remember(available, sources) { sources.flatMap { available[it].orEmpty() }.toSet() }
    val chosen = selected.intersect(metrics)
    BackHandler(onBack = close)
    Scaffold { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                TextButton(onClick = close) { Text("К настройкам") }
                Text("Диагностика и экспорт", style = MaterialTheme.typography.headlineSmall)
                if (failure) Text("Операция не завершена. Проверьте свободное место и доступность исходных файлов.",
                    color = MaterialTheme.colorScheme.error)
                if (job != null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    TextButton(onClick = { job?.cancel() }) { Text("Остановить подготовку") }
                }
            }
            item {
                Panel {
                    Text("Безопасный отчёт", style = MaterialTheme.typography.titleMedium)
                    Text("Версии, разрешения, покрытие по датам и журнал синхронизации без значений измерений.")
                    report?.let { text ->
                        TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Свернуть" else "Прочитать отчёт") }
                        Row {
                            OutlinedButton(onClick = {
                                context.getSystemService(ClipboardManager::class.java)
                                    ?.setPrimaryClip(ClipData.newPlainText("ARETE", text))
                            }) { Text("Копировать") }
                            TextButton(onClick = { share(null) }, enabled = job == null) { Text("Поделиться TXT") }
                        }
                    }
                }
            }
            if (expanded) items(report.orEmpty().lines()) { Text(it, style = MaterialTheme.typography.bodySmall) }
            item {
                Text("Исследовательский ZIP", style = MaterialTheme.typography.titleLarge)
                Text("Конфиденциальные данные. Даты включительно по календарю источника, для тренировок — по дате начала.")
                OutlinedTextField(first, { first = it.take(10) }, label = { Text("С · ГГГГ-ММ-ДД") }, singleLine = true)
                OutlinedTextField(last, { last = it.take(10) }, label = { Text("По · ГГГГ-ММ-ДД") }, singleLine = true)
                if (!valid) Text("Проверьте даты", color = MaterialTheme.colorScheme.error)
                Text("Источники", style = MaterialTheme.typography.titleMedium)
                if (aliases.isEmpty()) Text("Нет локальных источников.")
                for (source in catalog.sources) Choice("${aliases[source.id]} · ${source.label}", source.id in sources) {
                    sources = sources.toggle(source.id)
                    workouts = workouts.filterTo(mutableSetOf()) { it.source in sources }
                    fit = false
                    api = false
                }
            }
            if (sources.isNotEmpty()) {
                item {
                    Text("Показатели · ${chosen.size}", style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = { selected = if (chosen == metrics) emptySet() else metrics }) {
                        Text(if (chosen == metrics) "Снять выбор" else "Выбрать все показатели")
                    }
                }
                items(catalog.metrics.filter { it.id in metrics }) { metric ->
                    Choice("${metric.label} · ${metric.id.value}", metric.id in chosen) { selected = selected.toggle(metric.id) }
                }
                item {
                    Text("Тренировки · ${included.size}", style = MaterialTheme.typography.titleMedium)
                    Text("Целые сводки и ряды всех ревизий. Для связи с отдельными измерениями выберите показатели выше.")
                    if (matching.isEmpty()) Text("Нет тренировок за период.")
                    else TextButton(onClick = {
                        workouts = if (included.size == matching.size) emptySet() else matching.map { it.key }.toSet()
                    }) { Text(if (included.size == matching.size) "Снять выбор" else "Выбрать все тренировки") }
                }
                items(matching) { entry ->
                    Choice("${entry.date} · ${entry.type ?: "Тренировка"} · ${aliases[entry.key.source]}",
                        entry.key in workouts) { workouts = workouts.toggle(entry.key) }
                }
                item {
                    if (included.isNotEmpty()) Choice("Включить оригиналы FIT (возможны координаты и идентификаторы)", fit) { fit = it }
                    Choice("Включить очищенные ответы API целиком (возможны соседние даты и другие показатели)", api) { api = it }
                    Button(enabled = job == null && valid && (chosen.isNotEmpty() || included.isNotEmpty()), onClick = {
                        preview = ExportSelection(checkNotNull(start), checkNotNull(end), aliases.filterKeys { it in sources },
                            chosen, included, fit && included.isNotEmpty(), api)
                    }) { Text("Проверить состав ZIP") }
                }
            }
        }
    }
    preview?.let { plan ->
        AlertDialog(onDismissRequest = { preview = null }, title = { Text("Передача личных данных") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("${plan.first} — ${plan.last} · ${plan.sources.values.joinToString()}")
                    Text("manifest.json и README.txt · все ревизии")
                    if (plan.metrics.isNotEmpty()) Text("measurements.csv · " + plan.metrics.joinToString { it.value })
                    if (plan.workouts.isNotEmpty()) {
                        Text("training.csv · сводки и ряды: ${plan.workouts.size}")
                        plan.workouts.take(10).forEach { Text("${it.date} · ${it.type ?: "Тренировка"} · ${plan.sources[it.key.source]}") }
                        if (plan.workouts.size > 10) Text("И ещё ${plan.workouts.size - 10}")
                    }
                    if (plan.fit) Text("Оригиналы FIT, включая возможные маршруты и идентификаторы")
                    if (plan.api) Text("Полные очищенные страницы API, включая соседние данные")
                    Text("ZIP без шифрования. Выберите доверенного получателя в системном меню.")
                }
            },
            confirmButton = { Button(onClick = { preview = null; fit = false; api = false; share(plan) }) { Text("Создать и поделиться") } },
            dismissButton = { TextButton(onClick = { preview = null }) { Text("Отмена") } })
    }
}
