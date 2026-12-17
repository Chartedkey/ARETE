package io.github.chartedkey.arete.watchlab

import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import java.io.File
import java.util.concurrent.TimeUnit

internal fun inbox(context: android.content.Context) = File(context.filesDir, "watch-inbox").apply { mkdirs() }
internal fun setInboxStatus(context: android.content.Context, message: String) {
    context.getSharedPreferences("inbox", 0).edit().putString("status", message).apply()
}

class PhoneReceiver : WearableListenerService() {
    override fun onChannelOpened(channel: ChannelClient.Channel) {
        val request = ArchiveRequest.fromPath(channel.path) ?: return
        val client = Wearable.getChannelClient(this)
        val folder = inbox(this)
        var saved = false
        val timeout = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()
        timeout.schedule({ client.close(channel) }, 70, TimeUnit.SECONDS)
        try {
            val stream = Tasks.await(client.getInputStream(channel), 10, TimeUnit.SECONDS)
            stream.use { ArchiveInbox(folder).receive(request, it) }
            saved = true
            setInboxStatus(this, "Архив получен. SHA‑256 совпадает.")
            Tasks.await(Wearable.getMessageClient(this).sendMessage(channel.nodeId, ACK_PATH,
                request.sha256.toByteArray(Charsets.US_ASCII)), 10, TimeUnit.SECONDS)
        } catch (_: Exception) {
            setInboxStatus(this, if (saved) "Архив сохранён. Подтверждение можно запросить повторной отправкой."
                else "Не удалось принять или проверить архив.")
        } finally {
            timeout.shutdownNow()
            client.close(channel)
        }
    }
}
