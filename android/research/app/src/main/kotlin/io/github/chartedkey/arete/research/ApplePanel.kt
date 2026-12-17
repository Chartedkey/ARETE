package io.github.chartedkey.arete.research

import android.Manifest
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.PersistableBundle
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.Canvas
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.compose.ui.window.DialogProperties
import java.time.LocalDate
import kotlinx.coroutines.*

internal fun authorizationClip(key: String) = ClipData.newPlainText("Authorization", "Bearer $key").apply {
    description.extras = PersistableBundle().apply {
        val sensitive = if (Build.VERSION.SDK_INT >= 33) ClipDescription.EXTRA_IS_SENSITIVE
            else "android.content.extra.IS_SENSITIVE"
        putBoolean(sensitive, true)
    }
}

@Composable
internal fun ApplePanel(store: AppleStore) {
    val receiver by AppleReceiver.state.collectAsState()
    val revision by store.revision.collectAsState()
    var opened by remember { mutableStateOf(false) }
    Panel {
        Text("Apple Health", style = MaterialTheme.typography.titleMedium)
        Text(receiver.text, style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { opened = true }) { Text("Домашний Wi-Fi и импорт") }
        if (opened) ComparisonDialog("Apple Health", { opened = false }) { AppleSettings(store) }
        ComparisonLoad(revision, load = { withContext(Dispatchers.IO) { store.deliveries() } }) { messages ->
            for (message in messages) {
                HorizontalDivider()
                Text(message, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun AppleSettings(store: AppleStore) {
    val context = LocalContext.current
    val app = context.applicationContext as ResearchApplication
    val scope = rememberCoroutineScope()
    val receiver by AppleReceiver.state.collectAsState()
    var pairing by remember { mutableStateOf(ApplePairing(app)) }
    var selected by remember { mutableStateOf(if (pairing.active) pairing.groups else AppleGroup.entries.toSet()) }
    var token by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<Pair<Uri, AppleReceipt>?>(null) }
    var confirmed by remember { mutableStateOf(false) }
    var simple by remember(pairing) { mutableStateOf(!pairing.active || pairing.simple) }
    var automatic by remember { mutableStateOf(false) }
    var change by remember(pairing) { mutableStateOf(false) }
    val enabled = !busy && !receiver.active

    fun work(task: suspend () -> String) {
        busy = true
        message = ""
        scope.launch {
            try { message = withContext(Dispatchers.IO) { task() } }
            catch (e: CancellationException) { throw e }
            catch (e: AppleInput) { message = e.reason }
            catch (_: android.database.sqlite.SQLiteException) { message = "Ошибка архива · проверьте свободное место" }
            catch (_: Exception) { message = "Операция не выполнена. Проверьте сеть, доступ к файлу и формат JSON v2." }
            finally { busy = false }
        }
    }
    fun read(uri: Uri, expected: String?) = work {
        val document = checkNotNull(app.contentResolver.openInputStream(uri))
        val job = currentCoroutineContext().job
        val receipt = document.use { input ->
            if (expected == null) store.ingest(input, selected, true)
            else app.updateEngine.coordinatedWrite {
                store.ingest(input, selected, true, expected) { job.isActive }
            }
        }
        withContext(Dispatchers.Main) { preview = if (expected == null) uri to receipt else null }
        when {
            expected == null -> receipt.summary
            receipt.partial -> "Импорт завершён с пропусками. " + receipt.summary
            else -> "Импорт завершён. " + receipt.summary
        }
    }
    val choose = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) read(uri, null)
    }
    val certificate = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-x509-ca-cert")) { uri ->
        if (uri != null) work {
            checkNotNull(app.contentResolver.openOutputStream(uri)).use { it.write(pairing.root) }
            "Публичный сертификат сохранён"
        }
    }
    fun start() {
        val link = app.homeLink()
        if (link == null || (!pairing.simple && link.url != pairing.url)) {
            message = "Проверьте Wi-Fi. Для HTTPS нужен адрес из сертификата."
            return
        }
        val intent = Intent(context, AppleReceiver::class.java).putExtra("network", link.network.networkHandle)
        if (automatic) {
            val id = app.homeAccessPoint()
            if (id == null) {
                message = "Точка Wi-Fi не определена. Включите геолокацию и разрешите точное местоположение или отключите автовозврат."
                return
            }
            intent.putExtra("home", id)
        }
        message = ""
        runCatching { context.startForegroundService(intent) }.onFailure { message = "Android не разрешил запуск" }
    }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (it[Manifest.permission.POST_NOTIFICATIONS] == false) message = "Для видимого приёма разрешите уведомления"
        else start()
    }
    Text(receiver.text, color = MaterialTheme.colorScheme.primary)
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (message.isNotEmpty()) Text(message)
    if (pairing.active) {
        Text((if (pairing.simple) "HTTP" else "HTTPS") + " · " + pairing.groups.joinToString { it.label })
        if (receiver.active) {
            Button(onClick = { context.stopService(Intent(context, AppleReceiver::class.java)) }) {
                Text("Остановить приём")
            }
            if (receiver.automatic) Text("Автовозврат включён для одной точки Wi-Fi")
        } else if (!change) {
            if (pairing.simple) Text(httpNotice, style = MaterialTheme.typography.bodySmall)
            else {
                Text("Адрес · ${pairing.url}$HOME_PATH")
                Text("SHA-256 · " + sha256().digest(pairing.root).joinToString("") { "%02X".format(it) },
                    style = MaterialTheme.typography.bodySmall)
                Text("Установите .cer на iPhone. Сверьте отпечаток перед включением полного доверия в «Основные → Об этом устройстве → Доверие сертификатам».")
                OutlinedButton(onClick = { certificate.launch("ARETE-Home.cer") }, enabled = !busy) { Text("Сохранить сертификат") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(automatic, { automatic = it })
                Text("Возобновлять при возвращении домой")
            }
            if (automatic) Text("Для распознавания точки Wi-Fi Android требует точное местоположение. Координаты не собираем. Работает до остановки службы. При смене точки запустите приём заново.",
                style = MaterialTheme.typography.bodySmall)
            Button(onClick = {
                val needed = buildList {
                    if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
                    if (automatic) {
                        add(Manifest.permission.ACCESS_COARSE_LOCATION)
                        add(Manifest.permission.ACCESS_FINE_LOCATION)
                    }
                }
                if (needed.isEmpty()) start() else permissions.launch(needed.toTypedArray())
            }, enabled = enabled && preview == null) { Text("Я дома · включить приём") }
        }
        if (!change) AppleAutomations(store, receiver, pairing.groups)
        if (!receiver.active) {
            TextButton(enabled = enabled, onClick = {
                change = !change
                simple = pairing.simple
                selected = pairing.groups
                confirmed = false
                preview = null
            }) { Text(if (change) "Оставить текущую пару" else "Изменить способ или категории") }
            if (change) TextButton(enabled = enabled, onClick = {
                work {
                    pairing.revoke()
                    withContext(Dispatchers.Main) { pairing = ApplePairing(app); token = null; confirmed = false }
                    "Доступ отозван. Отключите автоматизации и удалите профиль, если он был."
                }
            }) { Text("Отозвать доступ") }
        }
        HorizontalDivider()
    }
    if (receiver.active) return
    if (!pairing.active || change) {
        Text("Как подключить iPhone", style = MaterialTheme.typography.titleMedium)
        Row(verticalAlignment = Alignment.CenterVertically) {
            RadioButton(simple, { simple = true; confirmed = false }, enabled = enabled)
            Text("Проще · HTTP без сертификата")
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            RadioButton(!simple, { simple = false; confirmed = false }, enabled = enabled)
            Text("С шифрованием · HTTPS")
        }
        Text(if (simple) httpNotice else "Потребуется установить сертификат на iPhone и закрепить IP Android на роутере.",
            style = MaterialTheme.typography.bodySmall)
    }
    Text("Один личный архив на этом телефоне. Используйте только свой iPhone и свои файлы. Отключение сохраняет историю.",
        style = MaterialTheme.typography.bodySmall)
    Text(if (!pairing.active || change) "Выберите категории для пары или файла" else "Только для импорта файла", style = MaterialTheme.typography.titleSmall)
    for (group in AppleGroup.entries) Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Checkbox(group in selected, { checked ->
            confirmed = false
            selected = if (checked) selected + group else selected - group
            preview = null
        }, enabled = enabled)
        Text(group.label)
    }
    if (!pairing.active || change) {
        if (change) Text("При замене старый ключ перестанет работать. Обновите заголовок и адреса на iPhone.")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(confirmed, { confirmed = it }, enabled = enabled)
            Text("Я дома. Доверяю текущей сети и разрешаю автоматическую запись выбранных категорий.")
        }
        Button(enabled = enabled && confirmed && selected.isNotEmpty() && preview == null, onClick = {
            val home = app.homeLink()
            if (home == null) message = "Нужен Wi-Fi с частным IPv4" else work {
                check(home == app.homeLink())
                val secret = pairing.pair(home, selected, simple)
                withContext(Dispatchers.Main) {
                    confirmed = false
                    pairing = ApplePairing(app)
                    token = secret
                }
                "Пара создана. Включите приём для настройки QR. Удалите прежний профиль с iPhone, если он был."
            }
        }) { Text(if (pairing.active) "Заменить пару" else "Подключить Apple Health") }
    }
    HorizontalDivider()
    OutlinedButton(onClick = { preview = null; choose.launch(arrayOf("*/*")) }, enabled = enabled && selected.isNotEmpty()) {
        Text("Проверить JSON или ZIP")
    }
    preview?.let { (uri, receipt) ->
        Text("Предпросмотр · координаты, GPX и вложенные ряды тренировок не сохраняются.")
        for (part in receipt.parts.values) Text(part, style = MaterialTheme.typography.bodySmall)
        Row {
            Button(onClick = { read(uri, receipt.digest) }, enabled = enabled && receipt.parts.isNotEmpty()) { Text("Сохранить") }
            TextButton(onClick = { preview = null; message = "" }, enabled = !busy) { Text("Отмена") }
        }
    }
    token?.let { key ->
        var copyStatus by remember { mutableStateOf("") }
        AlertDialog(onDismissRequest = {}, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text("Ключ показывается один раз") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Заголовок Authorization для всех автоматизаций. Сохраните значение до закрытия.")
                    Text("Bearer $key", fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                    OutlinedButton(onClick = {
                        copyStatus = runCatching {
                            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(authorizationClip(key))
                            "Скопировано на Android вместе с Bearer"
                        }.getOrElse { "Скопировать не удалось" }
                    }) { Text("Скопировать для Authorization") }
                    if (copyStatus.isNotEmpty()) Text(copyStatus)
                    Text("В QR ключа нет. Не отправляйте его в чат.")
                }
            },
            confirmButton = { TextButton(onClick = { token = null }) { Text("Ключ перенесён") } })
    }
}

@Composable
internal fun AppleArchive(store: AppleStore) {
    var show by remember { mutableStateOf(false) }
    var day by remember { mutableStateOf(LocalDate.now()) }
    val revision by store.revision.collectAsState()
    OutlinedButton(onClick = { show = true }) { Text("Архив Apple Health") }
    if (show) ComparisonDialog("Архив Apple Health", { show = false }) {
        DateFilter(day) { day = it }
        AppleEvents(store, day, revision)
        Text("Диапазон значений по источнику · исходные единицы")
        ComparisonLoad(day, revision, load = {
            withContext(Dispatchers.IO) { store.history(day.toString(), day.toString(), false) }
        }) { lines ->
            if (lines.isEmpty()) Text("Нет других записей")
            for (line in lines) Text(line, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
internal fun AppleWorkouts(store: AppleStore, first: LocalDate, last: LocalDate) {
    val revision by store.revision.collectAsState()
    ComparisonLoad(first, last, revision, load = {
        withContext(Dispatchers.IO) { store.history(first.toString(), last.toString(), true) }
    }) { entries ->
        if (entries.isNotEmpty()) Panel {
            Text("Apple Health · до 100 последних за период", style = MaterialTheme.typography.titleMedium)
            for (workout in entries) {
                HorizontalDivider()
                Text(workout)
            }
        }
    }
}

private const val httpNotice = "Только для доверенного Wi-Fi. HTTP передаёт ключ и данные открыто. В чужой сети тот же адрес может вести к другому устройству. Ограничьте отправку на iPhone или выберите HTTPS."

@Composable
private fun AppleAutomations(store: AppleStore, receiver: ReceiverState, groups: Set<AppleGroup>) {
    val revision by store.revision.collectAsState()
    var ip by remember { mutableStateOf(false) }
    val base = (if (ip) null else receiver.local) ?: receiver.address
    var setup by remember(base) { mutableStateOf<AppleFeed?>(null) }
    Text("Автоматизации iPhone", style = MaterialTheme.typography.titleMedium)
    if (base == null) Text("QR-коды доступны во время приёма.") else {
        Text("Проверка в Safari · $base/check")
        if (receiver.local != null) TextButton(onClick = { ip = !ip }) {
            Text(if (ip) "Использовать имя · ${receiver.local}" else "Не открывается? Использовать IP")
        }
        Text("Создайте по одной автоматизации в Health Auto Export для каждого нужного типа. Сканируйте QR один раз при настройке.")
    }
    Text("Один пакет не подтверждает весь период. Проверьте журнал на iPhone.",
        style = MaterialTheme.typography.bodySmall)
    ComparisonLoad(revision, groups, load = {
        withContext(Dispatchers.IO) { AppleFeed.entries.filter { it.accepts(groups) }.associateWith { store.packets(it) } }
    }) { history ->
        for ((feed, packets) in history) {
            HorizontalDivider()
            if (base == null) Text(feed.title) else OutlinedButton(onClick = { setup = feed }) { Text("QR · ${feed.title}") }
            receiver.attempts[feed]?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
            Text(packets.firstOrNull() ?: "В журнале пока нет пакетов", style = MaterialTheme.typography.bodySmall)
            if (packets.size > 1) {
                var more by remember(feed) { mutableStateOf(false) }
                TextButton(onClick = { more = !more }) { Text(if (more) "Свернуть" else "Предыдущие пакеты") }
                if (more) for (packet in packets.drop(1)) Text(packet, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    if (base != null) setup?.let { feed ->
        ComparisonDialog(feed.title, { setup = null }) {
            val qr = remember(feed, base) { feed.qr(base) }
            Canvas(Modifier.size(260.dp).align(Alignment.CenterHorizontally)) {
                drawRect(Color.White)
                val pixel = (size.minDimension / qr.width).toInt().toFloat()
                val x0 = ((size.width - qr.width * pixel) / 2).toInt()
                val y0 = ((size.height - qr.height * pixel) / 2).toInt()
                for (y in 0 until qr.height) for (x in 0 until qr.width) if (qr[x,y]) {
                    drawRect(Color.Black, Offset(x0 + x * pixel, y0 + y * pixel), Size(pixel, pixel))
                }
            }
            if (feed.type == null) Text("Обязательно выберите тип «${feed.title}» вручную. Проверьте его до включения.",
                color = MaterialTheme.colorScheme.primary)
            Text("Если QR не открылся, создайте автоматизацию REST API вручную или дублируйте готовую.")
            Text(feed.endpoint(base), color = MaterialTheme.colorScheme.primary)
            Text("Тип · ${feed.title}\nЗаголовок · Authorization\nЗначение · Bearer и сохранённый ключ через пробел")
            Text("JSON v2 · диапазон по умолчанию · без суммирования и маршрутов. Каждые 30 минут, ожидание 60 секунд.")
            Text(if (feed.type != null) "Для первой проверки выключите пакетные запросы. Для больших выгрузок отправьте дни по отдельности или включите разбиение."
                else "Пакетные запросы выключены, если настройка доступна.")
            Text("Проверьте параметры, включите автоматизацию и сверьте приём. Фоновый запуск зависит от iOS.")
        }
    }
}

@Composable
private fun AppleEvents(store: AppleStore, day: LocalDate, revision: Long) {
    ComparisonLoad(day, revision, load = { withContext(Dispatchers.IO) { store.events(day.toString()) } }) { events ->
        if (events.isNotEmpty()) Text("События сердца · до 100 за день", style = MaterialTheme.typography.titleMedium)
        for (event in events) {
            val title = if (event.metric == ECG) "ЭКГ" else "Уведомление о пульсе"
            var expanded by remember(event) { mutableStateOf(false) }
            OutlinedButton(onClick = { expanded = !expanded }) { Text("$title · ${event.start.drop(11).take(8)}") }
            Text(event.label.ifEmpty { "Тип или классификация не указаны" })
            if (event.disputed) Text("Спорная версия")
            if (expanded) {
                Text("${event.start} → ${event.end}\n${event.source.ifEmpty { "Источник не указан" }}")
                ComparisonLoad(event, revision, load = { withContext(Dispatchers.IO) { store.details(event) } }) { details ->
                    for (line in details.lines) Text(line)
                    val trace = details.waveform
                    if (trace.isNotEmpty()) {
                        Text("Обзор сигнала · ${details.unit} · без диагностики")
                        val ink = MaterialTheme.colorScheme.primary
                        Canvas(Modifier.fillMaxWidth().height(110.dp)) {
                            val low = trace.min()
                            val span = (trace.max() - low).takeIf { it > 0 } ?: 1.0
                            val columns = minOf(size.width.toInt(), trace.size)
                            fun y(v: Double) = 1f + (size.height - 2f) * (1 - (v - low) / span).toFloat()
                            for (i in 0 until columns) {
                                val values = trace.subList(i * trace.size / columns, (i + 1) * trace.size / columns)
                                val x = (i + 0.5f) * size.width / columns
                                drawLine(ink, Offset(x, y(values.max())), Offset(x, y(values.min()) + 1f))
                            }
                        }
                    }
                }
            }
        }
    }
}
