package io.github.chartedkey.arete.research

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.chartedkey.arete.research.connectors.coros.COROS
import io.github.chartedkey.arete.research.connectors.garmin.FitContentEncoding
import io.github.chartedkey.arete.research.connectors.garmin.FitDownloadDiagnostic
import io.github.chartedkey.arete.research.connectors.garmin.FitDownloadStage
import io.github.chartedkey.arete.research.connectors.garmin.GARMIN_PROVIDER
import io.github.chartedkey.arete.research.connectors.googlehealth.GOOGLE_HEALTH
import io.github.chartedkey.arete.research.core.*
import kotlinx.coroutines.CancellationException
import java.text.NumberFormat
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToLong

@Composable
internal fun TrainingScreen(model: ResearchScreenModel, close: () -> Unit) {
    var selectedSource by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedType by rememberSaveable { mutableStateOf<String?>(null) }
    var sourceToSync by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedRecord by rememberSaveable { mutableStateOf<String?>(null) }
    var recordSource by rememberSaveable { mutableStateOf<String?>(null) }
    var firstText by rememberSaveable { mutableStateOf(LocalDate.now().minusDays(29).toString()) }
    var lastText by rememberSaveable { mutableStateOf(LocalDate.now().toString()) }
    val first = LocalDate.parse(firstText)
    val last = LocalDate.parse(lastText)
    val state = model.state
    val entries by produceState<Result<List<TrainingEntry>>?>(null, state.busy) {
        value = trainingRead { model.trainingEntries() }
    }
    val saved = entries?.getOrNull().orEmpty()
    val selected = saved.firstOrNull { it.key.externalId == selectedRecord && it.key.source.value == recordSource }
    val linked = state.connections.filter { it.provider == GARMIN_PROVIDER && it.state == ConnectionState.CONNECTED }
    val syncConnection = linked.firstOrNull { it.id.value == sourceToSync } ?: linked.singleOrNull()
    val back = {
        if (selectedRecord != null) {
            selectedRecord = null
            recordSource = null
        } else {
            close()
        }
    }
    BackHandler(onBack = back)
    Scaffold { padding ->
        key(selectedRecord, recordSource) {
            LazyColumn(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding),
                contentPadding = PaddingValues(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    TextButton(onClick = back) { Text(if (selectedRecord == null) "К обзору" else "К тренировкам") }
                    Text(selected?.let { activityLabel(it.type) } ?: "Тренировки", style = MaterialTheme.typography.headlineMedium)
                    if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    model.trainingProgress?.let {
                        Text(it)
                        TextButton(onClick = model::cancelTraining) { Text("Остановить") }
                    }
                    model.trainingMessage?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
                if (selectedRecord != null) {
                    if (selected != null) trainingDetails(selected, model, linked.firstOrNull { it.id == selected.source.connectionId })
                    else if (!state.busy && entries != null) item { Text("Тренировка недоступна.") }
                } else {
                    item {
                        Panel {
                            Text("Загрузка истории", style = MaterialTheme.typography.titleMedium)
                            if (linked.size > 1) {
                                TrainingSelect("Подключение", "Выбрать Garmin", sourceToSync,
                                    linked.map { it.id.value to it.label }, { sourceToSync = it })
                            }
                            if (linked.isEmpty()) Text("Для загрузки истории подключите Garmin в обзоре.")
                            TrainingDate("Начало", first) { firstText = it.toString() }
                            TrainingDate("Конец", last) { lastText = it.toString() }
                            if (first > last) Text("Дата начала позже даты окончания", color = MaterialTheme.colorScheme.error)
                            Button(onClick = { syncConnection?.let { model.collectTraining(it, first, last) } },
                                enabled = syncConnection != null && !state.busy && first <= last && last <= LocalDate.now()) {
                                Text("Синхронизировать историю")
                            }
                            if (last > LocalDate.now()) Text("Конец периода позже сегодняшнего дня", color = MaterialTheme.colorScheme.error)
                        }
                    }
                    item { AppleWorkouts(model.apple, first, last) }
                    if (saved.isNotEmpty()) item {
                        TextButton(onClick = model::replayStaleTraining, enabled = !state.busy) {
                            Text("Обработать устаревшие FIT")
                        }
                    }
                    val sources = saved.distinctBy { it.source.id }.map { it.source.id.value to it.source.label }
                    val types = saved.mapNotNull { it.type }.distinct().map { it to activityLabel(it) }.sortedBy { it.second }
                    item {
                        Panel {
                            TrainingSelect("Источник", "Все источники", selectedSource, sources) { selectedSource = it }
                            TrainingSelect("Тип", "Все типы", selectedType, types) { selectedType = it }
                        }
                    }
                    val filtered = saved.filter { (selectedSource == null || it.source.id.value == selectedSource) &&
                        (selectedType == null || it.type == selectedType) }
                    if (filtered.isEmpty()) item {
                        Text(when {
                            entries == null -> "Читаю сохранённые тренировки…"
                            entries?.isFailure == true -> "Не удалось прочитать тренировки."
                            else -> "Нет тренировок с выбранными фильтрами."
                        })
                    }
                    for ((date, group) in filtered.groupBy { it.date }) {
                        item(key = "training-date/$date") {
                            Text(date?.toString() ?: "Дата неизвестна", style = MaterialTheme.typography.titleMedium)
                        }
                        items(group, key = { "${it.key.source.value}/${it.key.externalId}" }) { entry ->
                            Panel {
                                Text(activityLabel(entry.type), style = MaterialTheme.typography.titleMedium)
                                Text(entry.source.label)
                                if (hasFitSection(entry.provider)) Text("Последняя загрузка FIT · ${trainingStatus(entry.original)}")
                                TextButton(onClick = { selectedRecord = entry.key.externalId; recordSource = entry.key.source.value }) {
                                    Text("Открыть тренировку")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun LazyListScope.trainingDetails(entry: TrainingEntry, model: ResearchScreenModel, connection: Connection?) {
    item { TrainingDetails(entry, model, connection) }
}

@Composable
private fun TrainingDetails(entry: TrainingEntry, model: ResearchScreenModel, connection: Connection?) {
    val busy = model.state.busy
    val versions by produceState<Result<List<TrainingVersion>>?>(null, entry.key, busy) {
        value = trainingRead { model.trainingVersions(entry.key) }
    }
    val local by produceState<Result<OriginalStatus?>?>(null, entry.key, busy) {
        value = trainingRead { model.trainingLocalOriginal(entry.key) }
    }
    val attempts by model.fitAttempts.collectAsState()
    val fileStatus = local?.getOrNull()
    val needsRepair = fileStatus == OriginalStatus.MISSING || fileStatus == OriginalStatus.CORRUPT
    var showHistory by rememberSaveable(entry.key) { mutableStateOf(false) }
    var selectedFit by remember(entry.key) { mutableStateOf<TrainingRevisionRef?>(null) }
    val current = versions?.getOrNull().orEmpty()
    val zone = ZoneId.systemDefault()
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Panel {
            Text(entry.source.label)
            Text("Сводка · ${trainingStatus(entry.summary)}")
            if (hasFitSection(entry.provider)) {
                Text("Подробности · ${trainingStatus(entry.detail)}")
                Text("Последняя загрузка FIT · ${trainingStatus(entry.original)}")
                attempts[entry.key]?.let { Text(fitDiagnosticText(it), style = MaterialTheme.typography.bodySmall) }
                Text("Актуальные файлы FIT · " + when (fileStatus) {
                    OriginalStatus.AVAILABLE -> "целостность подтверждена"
                    OriginalStatus.MISSING -> "один или несколько файлов отсутствуют"
                    OriginalStatus.CORRUPT -> "один или несколько файлов повреждены"
                    null -> when {
                        local == null -> "проверка"
                        local?.isFailure == true -> "не удалось проверить"
                        else -> "нет локальных файлов"
                    }
                })
                Text("Обработка оригинала · ${trainingStatus(entry.processed)}")
                if (connection != null) {
                    TextButton(onClick = { model.retryTraining(connection, entry.key, false) }, enabled = !busy) {
                        Text(if (needsRepair) "Восстановить FIT через синхронизацию" else "Повторить запрос")
                    }
                    if (!needsRepair) TextButton(onClick = { model.retryTraining(connection, entry.key, true) }, enabled = !busy) {
                        Text("Загрузить FIT заново")
                    }
                } else if (needsRepair) {
                    Text("Для восстановления FIT подключите Garmin.")
                }
                if (fileStatus == OriginalStatus.AVAILABLE) {
                    TextButton(onClick = { model.replayTraining(entry.key) }, enabled = !busy) {
                        Text("Обработать локальные оригиналы")
                    }
                }
                if (current.any { it.metadata.current && it.metadata.cleanedOriginalDigest != null }) {
                    TextButton(onClick = { model.replayTrainingJson(entry.key) }, enabled = !busy) {
                        Text("Повторно нормализовать ответы Garmin")
                    }
                }
            } else if (entry.provider == GOOGLE_HEALTH) Text("Google Health · данные тренировки и локальный архив JSON")
            else Text("COROS · сводка тренировки")
            TextButton(onClick = { showHistory = !showHistory }) {
                Text(if (showHistory) "К актуальным данным" else "История ревизий")
            }
        }
        if (showHistory) {
            TrainingHistory(entry, model, zone)
        } else {
            if (versions == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (versions?.isFailure == true) Text("Не удалось прочитать подробности.")
            if (entry.provider == GOOGLE_HEALTH) {
                val document = current.firstOrNull { it.origin == TrainingOrigin.PROVIDER_SUMMARY }?.data
                if (document != null) GoogleTrainingRelated(entry.key, document, model)
            }
            for (version in current) {
                val ref = version.metadata.ref
                key(ref) {
                    val expanded = selectedFit == ref
                    if (expanded) {
                        val loaded by produceState<Result<TrainingVersion?>?>(null, ref, busy) {
                            value = trainingRead { model.trainingRevision(entry.key, ref) }
                        }
                        TrainingDocumentCard(loaded?.getOrNull() ?: version, zone, entry.provider, fallback = !version.metadata.current,
                            loading = loaded == null, toggle = { selectedFit = null })
                    } else {
                        TrainingDocumentCard(version, zone, entry.provider, fallback = !version.metadata.current,
                            toggle = if (version.original != null && version.metadata.hasData) ({ selectedFit = ref }) else null)
                    }
                }
            }
        }
    }
}

@Composable
private fun TrainingHistory(entry: TrainingEntry, model: ResearchScreenModel, zone: ZoneId) {
    val trainingKey = entry.key
    val busy = model.state.busy
    val versions by produceState<Result<List<TrainingRevision>>?>(null, trainingKey, busy) {
        value = trainingRead { model.trainingRevisionHistory(trainingKey) }
    }
    var page by remember { mutableIntStateOf(0) }
    var selected by remember { mutableStateOf<TrainingRevisionRef?>(null) }
    val metadata = versions?.getOrNull().orEmpty()
    Panel {
        Text("История ревизий", style = MaterialTheme.typography.titleMedium)
        if (versions == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (versions?.isFailure == true) Text("Не удалось прочитать историю ревизий.")
        if (metadata.isNotEmpty()) {
            val visiblePage = minOf(page, (metadata.size - 1) / 12)
            TrainingPage(visiblePage, metadata.size) { page = it }
            for (item in metadata.drop(visiblePage * 12).take(12)) {
                val status = if (item.current) " · актуальная" else ""
                TextButton(onClick = { selected = item.ref }) {
                    Text("${trainingOriginLabel(item.ref.origin, entry.provider)} · ревизия ${item.ref.revision}$status")
                }
                Text("${utcTime(item.recordedAt)} UTC", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    selected?.let { ref ->
        val selectedVersion by produceState<Result<TrainingVersion?>?>(null, trainingKey, ref, busy) {
            value = trainingRead { model.trainingRevision(trainingKey, ref) }
        }
        val version = selectedVersion?.getOrNull()
        if (version != null) key(ref) { TrainingDocumentCard(version, zone, entry.provider) }
        else if (selectedVersion != null) Text("Не удалось прочитать ревизию.")
    }
}

internal fun hasFitSection(provider: ProviderId) = provider != COROS && provider != GOOGLE_HEALTH

internal fun trainingOriginLabel(origin: TrainingOrigin, provider: ProviderId): String {
    if (origin == TrainingOrigin.ORIGINAL) return "Оригинал FIT"
    val source = when (provider) {
        COROS -> "COROS"
        GOOGLE_HEALTH -> "Google Health"
        GARMIN_PROVIDER -> "Garmin Connect"
        else -> "источника"
    }
    return if (origin == TrainingOrigin.PROVIDER_SUMMARY) "Сводка $source" else "Подробности $source"
}

@Composable
private fun TrainingDocumentCard(version: TrainingVersion, zone: ZoneId, provider: ProviderId, fallback: Boolean = false,
                                 loading: Boolean = false, toggle: (() -> Unit)? = null) {
    Panel {
        Text(trainingOriginLabel(version.origin, provider), style = MaterialTheme.typography.titleMedium)
        Text(when {
            fallback -> "Последний успешный результат предыдущей ревизии"
            version.metadata.current && version.original != null -> "Актуальный оригинал"
            version.metadata.current -> "Актуальная ревизия"
            else -> "Предыдущая ревизия"
        } + " · ${version.revision}", style = MaterialTheme.typography.labelMedium)
        version.metadata.cleanedOriginalDigest?.let {
            Text("Очищенный ответ API · SHA‑256 ${it.take(12)}…", style = MaterialTheme.typography.bodySmall)
        }
        version.original?.let {
            val size = if (it.size < 1024L) "${it.size} байт" else "${it.size / 1024} КиБ"
            Text("$size · SHA‑256 ${it.digest.take(12)}…", style = MaterialTheme.typography.bodySmall)
        }
        val document = version.data
        if (toggle != null) {
            TextButton(onClick = toggle) { Text(if (document == null) "Открыть измерения FIT" else "Свернуть измерения") }
        }
        if (document == null) {
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            else if (!version.metadata.hasData) Text("Нет доступного результата декодирования")
        } else {
            document.sourceAttribution?.let { source ->
                Text("${source.platform ?: "Платформа неизвестна"} · ${source.model ?: "модель не подтверждена"}")
                source.recordingMethod?.let { Text("Метод записи · $it") }
            }
            document.fileCreatorModelCode?.let { Text("Код модели создателя файла · $it") }
            val fit = version.origin == TrainingOrigin.ORIGINAL
            document.calendarDate?.let { Text("Дата по календарю источника · $it") }
            TrainingTimeText("Начало", document.start, fit)
            TrainingTimeText("Окончание", document.end, fit)
            if (fit) for (clock in document.activityClocks) TrainingTimeText("Отметка Activity", clock, true)
            for (value in document.values) TrainingValueText(value)
            if (document.points.isNotEmpty()) TrainingSeries(document.points, zone, version.revision)
            if (document.segments.isNotEmpty()) TrainingSegments(document.segments, document.activityClocks, version.revision)
        }
    }
}

@Composable
private fun GoogleTrainingRelated(key: TrainingKey, document: TrainingDocument, model: ResearchScreenModel) {
    val first = document.start?.instant ?: return
    val last = document.end?.instant ?: return
    var open by remember(key) { mutableStateOf(false) }
    var page by remember(key) { mutableIntStateOf(0) }
    var selected by remember(key) { mutableStateOf<String?>(null) }
    val result by produceState<Result<List<HistoryItem>>?>(null, key, open, first, last) {
        value = if (open) trainingRead { model.googleTrainingSeries(key, first, last) } else null
    }
    Panel {
        TextButton(onClick = { open = !open }) { Text("Данные Google Health за время тренировки") }
        if (open) {
            Text("Совпадение по времени. Источники записей показаны отдельно.")
            val rows = result?.getOrNull()
            if (result == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            else if (rows == null) Text("Не удалось прочитать данные.")
            else if (rows.isEmpty()) Text("Нет локальных записей в этом интервале. Синхронизируйте период Google Health.")
            else {
                if (rows.size >= 6000) Text("Показано до 6000 записей за диапазон.")
                val grouping = rows.groupBy { it.measurement.metricId.value }
                val titles = mapOf("google-health.heart-rate.beatsPerMinute" to "Пульс",
                    "google-health.distance.millimeters" to "Дистанция", "google-health.steps.count" to "Шаги")
                TrainingSelect("Показатель", "Выбрать", selected, grouping.keys.map { it to (titles[it] ?: it) }) {
                    selected = it
                    page = 0
                }
                val matches = grouping[selected].orEmpty()
                if (matches.isNotEmpty()) TrainingPage(page, matches.size) { page = it }
                for (entry in matches.drop(page * 12).take(12)) {
                    val value = entry.measurement
                    val origin = value.provenance.attribution
                    val amount = value.value ?: value.samples.singleOrNull()?.value
                    val display = if (amount != null && value.metricId.value == "google-health.distance.millimeters") {
                        trainingValue(TrainingValue("distance", amount, value.unit.value, TrainingMethod.RECORDED))
                    } else formatMeasurement(amount, value.unit)
                    Text("${utcTime(value.interval.start)} UTC · $display")
                    Text(listOfNotNull(origin?.platform, origin?.model, origin?.recordingMethod).joinToString(" · ")
                        .ifEmpty { "Происхождение неизвестно" }, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun TrainingTimeText(label: String, time: TrainingTime?, fit: Boolean) {
    if (time == null) {
        if (fit) Text("$label · неизвестно", style = MaterialTheme.typography.bodySmall)
        return
    }
    time.local?.let {
        val origin = if (fit) " · местное время источника" else ""
        Text("$label · ${it.toString().replace('T', ' ')} ${time.offset?.id.orEmpty()}$origin")
    }
    val basis = when (time.basis) {
        TrainingTimeBasis.START_TIME -> " · start_time"
        TrainingTimeBasis.ELAPSED_TIME -> " · по началу и полному времени"
        TrainingTimeBasis.MESSAGE_TIMESTAMP -> " · по отметке сообщения"
        TrainingTimeBasis.SET_DURATION -> " · по длительности подхода"
        TrainingTimeBasis.SESSIONS -> " · по сессиям"
        TrainingTimeBasis.LAPS -> " · по кругам"
        TrainingTimeBasis.RECORDS -> " · по записям"
        null -> ""
    }
    time.instant?.let { Text("$label · ${utcTime(it)} UTC$basis", style = MaterialTheme.typography.bodySmall) }
}

@Composable
private fun TrainingSeries(points: List<TrainingPoint>, zone: ZoneId, revision: Long) {
    var selected by remember(revision) { mutableStateOf<String?>(null) }
    var page by remember(revision) { mutableIntStateOf(0) }
    val available = remember(points) { points.asSequence().flatMap { it.values.asSequence() }.map { it.metric }.distinct().toList() }
    TrainingSelect("Временной ряд", "Выбрать метрику", selected, available.map { it to trainingMetric(it) }) {
        selected = it
        page = 0
    }
    if (selected == null) return
    // Keep sample timestamps and explicit gaps, even when a particular metric was absent in a record.
    TrainingPage(page, points.size, { page = it })
    for (point in points.drop(page * 12).take(12)) {
        Text("${localTime(point.time, zone)} · время телефона · ${utcTime(point.time)} UTC", style = MaterialTheme.typography.bodySmall)
        val measurement = point.values.firstOrNull { it.metric == selected }
        if (measurement == null) Text("Нет измерения") else TrainingValueText(measurement)
    }
}

@Composable
private fun TrainingSegments(segments: List<TrainingSegment>, clocks: List<TrainingTime>, revision: Long) {
    var selection by remember(revision) { mutableStateOf<String?>(null) }
    var page by remember(revision) { mutableIntStateOf(0) }
    val groups = remember(segments) { segments.groupBy {
        when (it.kind) {
            "active_set", "rest", "set" -> "sets"
            else -> it.kind
        }
    } }
    val labels = mapOf("sets" to "Подходы и отдых", "lap" to "Круги", "session" to "Сессии", "timer_event" to "События таймера", "google_exercise_event" to "События Google Health")
    TrainingSelect("Интервалы", "Выбрать вид", selection, groups.keys.map { it to (labels[it] ?: it) }) {
        selection = it
        page = 0
    }
    val group = groups[selection] ?: return
    TrainingPage(page, group.size, { page = it })
    for ((index, segment) in group.drop(page * 12).take(12).withIndex()) {
        val kind = when (segment.kind) {
            "active_set" -> "Рабочий подход"
            "rest" -> "Отдых"
            "set" -> "Подход"
            "lap" -> "Круг"
            "session" -> "Сессия"
            "google_exercise_event" -> segment.code ?: "Событие"
            else -> when (segment.code) {
                "0" -> "Старт или возобновление"
                "1", "4", "8", "9" -> "Остановка или пауза"
                else -> "Событие таймера"
            }
        }
        Text("$kind ${page * 12 + index + 1}", style = MaterialTheme.typography.titleSmall)
        fun time(instant: Instant?, basis: TrainingTimeBasis?) = instant?.let {
            val offset = clocks.fitOffsetAt(it)
            TrainingTime(it, offset?.let { zone -> LocalDateTime.ofInstant(it, zone) }, offset, basis)
        }
        if (segment.kind !in setOf("timer_event", "google_exercise_event")) {
            TrainingTimeText("Начало", time(segment.start, segment.startBasis), true)
            TrainingTimeText("Конец", time(segment.end, segment.endBasis), true)
        }
        if (segment.messageTimestamp != null || segment.kind == "timer_event") {
            TrainingTimeText("Отметка сообщения", time(segment.messageTimestamp ?: segment.end, null), true)
        }
        if (segment.categories.any { it != null }) Text("Категории FIT · ${segment.categories.joinToString { it?.toString() ?: "—" }}")
        if (segment.subtypes.any { it != null }) Text("Подтипы FIT · ${segment.subtypes.joinToString { it?.toString() ?: "—" }}")
        for (value in segment.values) TrainingValueText(value)
        if (segment.kind == "active_set" && segment.values.none { it.metric == "weight" }) Text("Вес не указан")
        HorizontalDivider()
    }
}

@Composable
private fun TrainingPage(page: Int, size: Int, select: (Int) -> Unit) {
    Text("${page * 12 + 1}–${minOf(page * 12 + 12, size)} из $size", style = MaterialTheme.typography.labelMedium)
    Row {
        TextButton(onClick = { select(page - 1) }, enabled = page > 0) { Text("Предыдущие") }
        TextButton(onClick = { select(page + 1) }, enabled = (page + 1) * 12 < size) { Text("Следующие") }
    }
}

@Composable
private fun TrainingValueText(value: TrainingValue) {
    val estimate = when (value.method) {
        TrainingMethod.DEVICE_ESTIMATE -> " · оценка устройства"
        TrainingMethod.USER_REPORTED -> " · введено пользователем"
        TrainingMethod.RECORDED -> ""
    }
    Text("${trainingMetric(value.metric)} · ${trainingValue(value)}$estimate", style = MaterialTheme.typography.bodyMedium)
}

internal fun trainingValue(value: TrainingValue, locale: Locale = Locale.getDefault()): String {
    if (value.metric == "distance" && value.unit == "m") {
        val number = NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 3 }
        return "${number.format(value.value / 1000.0)} км"
    }
    if (value.unit == "s/km") {
        if (value.value < 0 || value.value >= Long.MAX_VALUE.toDouble()) return "—"
        val seconds = value.value.roundToLong()
        return "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')} мин:сек/км"
    }
    if (value.unit == "s") {
        val seconds = value.value.roundToLong()
        return "${seconds / 3600} ч ${seconds / 60 % 60} мин ${seconds % 60} с"
    }
    if (value.unit in setOf("fit_code", "garmin_code")) return "код ${value.value.toInt()}"
    val digits = when (value.unit) {
        "bpm", "rpm", "kcal", "count", "W" -> 0
        "deg" -> 6
        "m/s", "kg" -> 2
        else -> 1
    }
    val unit = when (value.unit) {
        "rpm" -> "об/мин"
        "m/s" -> "м/с"
        "kg" -> "кг"
        "C" -> "°C"
        "W" -> "Вт"
        "m" -> "м"
        "mm" -> "мм"
        "deg" -> "°"
        "mL" -> "мл"
        else -> displayUnit(UnitCode(value.unit))
    }
    val number = NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = digits }
    return "${number.format(value.value)} $unit"
}

internal fun fitDiagnosticText(value: FitDownloadDiagnostic): String {
    val stage = when (value.stage) {
        FitDownloadStage.REQUEST -> "не получен ответ Garmin"
        FitDownloadStage.HTTP -> "ответ Garmin без файла"
        FitDownloadStage.REDIRECT -> "перенаправление заблокировано"
        FitDownloadStage.CONTENT_ENCODING -> "кодирование ответа не поддерживается"
        FitDownloadStage.TRANSFER -> "ошибка передачи"
        FitDownloadStage.SIZE_LIMIT -> "превышен лимит загрузки"
        FitDownloadStage.STORAGE -> "ошибка записи в локальное хранилище"
        FitDownloadStage.RECEIVED -> "ответ получен"
        FitDownloadStage.ARCHIVE -> "ошибка чтения оригинала или распаковки ZIP"
        FitDownloadStage.DECODER -> "один или несколько оригиналов не декодированы"
        FitDownloadStage.COMPLETE -> "оригиналы сохранены и обработаны"
        FitDownloadStage.UNCHANGED -> "локальные файлы проверены, обновлений нет"
        FitDownloadStage.CANCELLED -> "загрузка отменена"
    }
    val encoding = when (value.encoding) {
        FitContentEncoding.IDENTITY -> "identity"
        FitContentEncoding.GZIP -> "gzip"
        FitContentEncoding.OTHER -> "другое кодирование"
        null -> "—"
    }
    return buildString {
        append("Диагностика FIT · ").append(stage)
        append("\nHTTP ").append(value.status ?: "—")
        append(" · ").append(value.mediaType?.label ?: "тип не указан")
        append(" · ").append(encoding)
        append("\nПолучено байтов по HTTP · ").append(value.receivedBytes ?: "—")
        value.declaredBytes?.let { append(" из ").append(it) }
    }
}

internal fun trainingMetric(id: String): String = metricLabels[id] ?: id
private val metricLabels = mapOf(
    "duration" to "Длительность", "elapsed_time" to "Общее время", "moving_time" to "Время движения",
    "distance" to "Дистанция", "heart_rate" to "Пульс", "heart_rate_avg" to "Средний пульс",
    "heart_rate_max" to "Максимальный пульс", "energy" to "Калории", "speed" to "Скорость",
    "speed_avg" to "Средняя скорость", "speed_max" to "Максимальная скорость",
    "pace_avg" to "Средний темп", "steps" to "Шаги", "active_zone_minutes" to "Минуты активных зон",
    "google_zone_light" to "Лёгкая зона", "google_zone_moderate" to "Умеренная зона",
    "google_zone_vigorous" to "Интенсивная зона", "google_zone_peak" to "Пиковая зона",
    "cadence" to "Каденс", "cadence_fraction" to "Дробная часть каденса", "power" to "Мощность",
    "power_avg" to "Средняя мощность", "power_max" to "Максимальная мощность", "altitude" to "Высота",
    "ascent" to "Набор высоты", "descent" to "Сброс высоты", "latitude" to "Широта", "longitude" to "Долгота",
    "step_length" to "Длина шага", "vertical_oscillation" to "Вертикальные колебания", "vertical_ratio" to "Вертикальное соотношение",
    "ground_contact_time" to "Время контакта с землёй", "ground_contact_ratio" to "Доля контакта с землёй",
    "ground_contact_balance" to "Баланс контакта с землёй", "temperature" to "Температура",
    "training_effect_aerobic" to "Аэробный Training Effect", "training_effect_anaerobic" to "Анаэробный Training Effect",
    "training_load" to "Training Load", "rpe" to "Субъективная нагрузка", "feel" to "Самочувствие",
    "weight" to "Вес", "weight_display_unit" to "Единица отображения FIT", "repetitions" to "Повторения",
    "repetitions_total" to "Всего повторений", "sets_active" to "Рабочие подходы", "sets_total" to "Всего подходов",
    "water_estimated" to "Оценка потери воды", "body_battery_change" to "Изменение Body Battery",
)

private fun activityLabel(type: String?): String = when (type) {
    "running", "trail_running", "treadmill_running" -> if (type == "running") "Бег" else
        if (type == "trail_running") "Трейлраннинг" else "Бег на дорожке"
    "walking" -> "Ходьба"
    "strength_training" -> "Силовая тренировка"
    "cycling" -> "Велотренировка"
    "swimming" -> "Плавание"
    "rowing" -> "Гребля"
    "mobility" -> "Мобильность"
    else -> type ?: "Тип не указан"
}

@Composable
private fun TrainingSelect(label: String, empty: String, selected: String?, options: List<Pair<String, String>>,
                           change: (String?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth(), enabled = options.isNotEmpty()) {
            Text("$label · ${options.firstOrNull { it.first == selected }?.second ?: empty}")
        }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text(empty) }, onClick = { open = false; change(null) })
            for ((id, title) in options) DropdownMenuItem(text = { Text(title) }, onClick = { open = false; change(id) })
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TrainingDate(label: String, date: LocalDate, select: (LocalDate) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) { Text("$label · $date") }
    if (open) {
        val state = rememberDatePickerState(initialSelectedDateMillis = date.toEpochDay() * 86_400_000)
        DatePickerDialog(onDismissRequest = { open = false }, confirmButton = {
            TextButton(onClick = {
                state.selectedDateMillis?.let { select(LocalDate.ofEpochDay(Math.floorDiv(it, 86_400_000L))) }
                open = false
            }, enabled = state.selectedDateMillis != null) { Text("Выбрать") }
        }, dismissButton = { TextButton(onClick = { open = false }) { Text("Отмена") } }) { DatePicker(state) }
    }
}

private suspend fun <T> trainingRead(read: suspend () -> T): Result<T> = try {
    Result.success(read())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    Result.failure(failure)
}
