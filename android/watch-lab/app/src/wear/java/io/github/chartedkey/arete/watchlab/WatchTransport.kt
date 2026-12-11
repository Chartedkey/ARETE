package io.github.chartedkey.arete.watchlab

import android.content.Context
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal class WatchTransport(private val context: Context, private val runtime: WatchRuntime) {
    suspend fun export(includeRaw: Boolean): List<File> = withContext(Dispatchers.IO) {
        runtime.recovering.await()
        val manifest = JSONObject().put("schemaVersion", 1).put("version", BuildConfig.VERSION_NAME)
            .put("versionCode", BuildConfig.VERSION_CODE).put("build", BuildConfig.SOURCE_COMMIT)
            .put("osApi", android.os.Build.VERSION.SDK_INT).put("model", android.os.Build.MODEL)
            .put("healthSensorServiceVersion", runtime.serviceVersion("com.samsung.android.service.health") ?: JSONObject.NULL)
            .put("healthServicesVersion", runtime.serviceVersion("com.google.android.wearable.healthservices") ?: JSONObject.NULL)
            .put("createdUtc", now().utc.toString()).put("elapsedMs", now().elapsed)
            .put("capabilities", JSONArray(runtime.capabilities.value.map(Capability::json)))
            .put("permissions", runtime.permissions()).put("droppedLogCount", runtime.diagnostics.droppedCount())
            .put("batteryNullReason", "not_reported_by_platform")
        runtime.diagnostics.flush()
        DiagnosticArchive(runtime.journal, runtime.diagnostics).create(manifest, runtime.journal.recent(), includeRaw)
    }

    fun pending(): List<File> = runtime.journal.outboundArchives().filterNot {
        File(it.parentFile, it.nameWithoutExtension + ".ack").isFile
    }.sortedBy(File::lastModified)

    suspend fun send(archives: List<File>): String {
        if (archives.isEmpty()) return "Нет ZIP в ожидании отправки"
        for ((index, archive) in archives.withIndex()) {
            val result = send(archive)
            if (!File(archive.parentFile, archive.nameWithoutExtension + ".ack").isFile) {
                return if (archives.size == 1) result else "Подтверждено $index из ${archives.size}. $result"
            }
        }
        return if (archives.size == 1) "ZIP получен и проверен на телефоне"
        else "На телефоне проверены все части: ${archives.size}"
    }

    suspend fun send(archive: File): String = withContext(Dispatchers.IO) {
        val hash = archive.nameWithoutExtension
        require(digestPattern.matches(hash) && archive.sha256() == hash)
        val ack = File(archive.parentFile, "$hash.ack")
        if (ack.isFile) return@withContext "Телефон уже подтвердил получение"
        val capability = withTimeout(12_000) {
            Wearable.getCapabilityClient(context).getCapability(PHONE_CAPABILITY, CapabilityClient.FILTER_REACHABLE).await()
        }
        val node = capability.nodes.filter { it.isNearby }.singleOrNull() ?: capability.nodes.singleOrNull()
            ?: return@withContext if (capability.nodes.isEmpty()) "Телефон недоступен. Архив сохранён на часах."
            else "Доступно несколько телефонов. Оставьте одно подключение."
        val client = Wearable.getChannelClient(context)
        val channel = withTimeout(10_000) { client.openChannel(node.id, ArchiveRequest(hash, archive.length()).channelPath).await() }
        runtime.diagnostics.emit("transfer_started", "transport")
        try {
            // File transfer is delegated to Play services instead of blocking on a raw stream.
            withTimeout(60_000) { client.sendFile(channel, android.net.Uri.fromFile(archive)).await() }
            val confirmed = withTimeoutOrNull(20_000) {
                while (!ack.isFile) delay(500)
                true
            } == true
            if (confirmed) "ZIP получен и проверен на телефоне"
            else "Нет подтверждения. Архив сохранён, повторите отправку."
        } catch (cancelled: CancellationException) {
            if (cancelled !is kotlinx.coroutines.TimeoutCancellationException) throw cancelled
            runtime.diagnostics.emit("transfer_timeout", "transport", warning = true)
            "Передача заняла слишком долго. Архив сохранён."
        } catch (error: Exception) {
            runtime.diagnostics.emit("transfer_failed", "transport", error = error)
            "Ошибка передачи. Архив сохранён."
        } finally {
            withContext(NonCancellable) {
                withTimeoutOrNull(5_000) { runCatching { client.close(channel).await() } }
            }
        }
    }
}

class WatchAckService : WearableListenerService() {
    override fun onMessageReceived(message: MessageEvent) {
        if (message.path != ACK_PATH || message.data.size != 64) return
        val hash = message.data.toString(Charsets.US_ASCII)
        if (!digestPattern.matches(hash)) return
        val runtime = WatchRuntime.get(this)
        val archive = runtime.journal.outboundArchives().firstOrNull { it.nameWithoutExtension == hash } ?: return
        val marker = File(archive.parentFile, "$hash.ack")
        if (!marker.exists()) {
            try {
                atomicText(marker, "acknowledged\n")
                runtime.diagnostics.emit("phone_ack_received", "transport")
            } catch (error: Exception) {
                runtime.diagnostics.emit("phone_ack_save_failed", "transport", error = error)
            }
        }
    }
}
