package io.github.chartedkey.arete.research

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.compose.ui.window.DialogProperties
import java.time.LocalDate
import kotlinx.coroutines.*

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
    var selected by remember { mutableStateOf(if (pairing.active) pairing.groups else setOf(AppleGroup.HEALTH)) }
    var token by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<Pair<Uri, AppleReceipt>?>(null) }
    var confirmed by remember { mutableStateOf(false) }
    val enabled = !busy && !receiver.active

    fun work(task: suspend () -> String) {
        busy = true
        message = ""
        scope.launch {
            try { message = withContext(Dispatchers.IO) { task() } }
            catch (e: CancellationException) { throw e }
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
        if (expected == null) receipt.summary else "Импорт завершён. " + receipt.summary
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
        if (link == null || link.url != pairing.url) {
            message = "Нет домашнего Wi-Fi или изменился IP. Проверьте сеть и при необходимости замените сертификат."
            return
        }
        runCatching {
            context.startForegroundService(Intent(context, AppleReceiver::class.java).putExtra("network", link.network.networkHandle))
        }.onFailure { message = "Android не разрешил запуск" }
    }
    val notify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) start() else message = "Для видимого приёма разрешите уведомления"
    }
    Text(receiver.text, color = MaterialTheme.colorScheme.primary)
    if (receiver.active) Button(onClick = { context.stopService(Intent(context, AppleReceiver::class.java)) }) {
        Text("Остановить приём")
    }
    Text("Один личный архив на этом телефоне. Используйте только свой iPhone и свои файлы. Отключение сохраняет историю.",
        style = MaterialTheme.typography.bodySmall)
    Text("Разрешить для файла или новой пары", style = MaterialTheme.typography.titleSmall)
    for (group in AppleGroup.entries) Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Checkbox(group in selected, { checked ->
            selected = if (checked) selected + group else selected - group
            preview = null
        }, enabled = enabled)
        Text(group.label)
    }
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (message.isNotEmpty()) Text(message)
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
    HorizontalDivider()
    Text("Приём с iPhone · HTTPS", style = MaterialTheme.typography.titleMedium)
    Text("Выберите домашний Wi-Fi. Желательно закрепить IPv4 Android на роутере. После потери сети включите приём снова.")
    if (pairing.active) {
        Text("${pairing.url}$HOME_PATH", color = MaterialTheme.colorScheme.primary)
        Text("Принимаем · " + pairing.groups.joinToString { it.label })
        Text("SHA-256 · " + sha256().digest(pairing.root).joinToString("") { "%02X".format(it) },
            style = MaterialTheme.typography.bodySmall)
        Text("Передайте .cer на iPhone лично. Установите профиль и сверьте отпечаток перед включением полного доверия в «Основные → Об этом устройстве → Доверие сертификатам». Удалите профиль после отвязки.")
        OutlinedButton(onClick = { certificate.launch("ARETE-Home.cer") }, enabled = !busy) { Text("Сохранить сертификат") }
        if (!receiver.active) Button(onClick = {
            if (Build.VERSION.SDK_INT >= 33) notify.launch(Manifest.permission.POST_NOTIFICATIONS) else start()
        }, enabled = enabled && preview == null) { Text("Включить приём в этой сети") }
        Text("Проверка в Safari · ${pairing.url}/check\nЗатем Health Auto Export → REST API. Две автоматизации отдельно для показателей и тренировок. JSON v2, без суммирования и маршрутов, интервал 30 минут. Заголовок Authorization со значением Bearer и ключом через пробел.")
        TextButton(enabled = enabled, onClick = {
            work {
                pairing.revoke()
                withContext(Dispatchers.Main) { pairing = ApplePairing(app); token = null }
                "Доступ отозван. Удалите профиль с iPhone."
            }
        }) { Text("Отозвать ключ и сертификат") }
    }
    if (!receiver.active) {
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Checkbox(confirmed, { confirmed = it }, enabled = enabled)
            Text("Я дома. Доверяю текущей сети и разрешаю автоматическую запись выбранных категорий.")
        }
        OutlinedButton(enabled = enabled && confirmed && selected.isNotEmpty() && preview == null, onClick = {
            val home = app.homeLink()
            if (home == null) message = "Нужен Wi-Fi с частным IPv4" else work {
                check(home == app.homeLink())
                val secret = pairing.pair(home, selected)
                withContext(Dispatchers.Main) {
                    confirmed = false
                    pairing = ApplePairing(app)
                    token = secret
                }
                "Пара создана на 180 дней. Удалите предыдущий профиль с iPhone, если он был."
            }
        }) { Text(if (pairing.active) "Заменить ключ и сертификат" else "Создать пару") }
    }
    token?.let { key ->
        AlertDialog(onDismissRequest = {}, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text("Ключ показывается один раз") },
            text = { Text("${pairing.url}$HOME_PATH\n\nЗаголовок Authorization для обеих автоматизаций\n\nBearer $key\n\nНе включайте автоматизации до проверки сертификата. Не отправляйте ключ в чат.") },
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
        Text("Диапазон значений по источнику · исходные единицы")
        ComparisonLoad(day, revision, load = {
            withContext(Dispatchers.IO) { store.history(day.toString(), day.toString(), false) }
        }) { lines ->
            if (lines.isEmpty()) Text("Нет записей")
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
