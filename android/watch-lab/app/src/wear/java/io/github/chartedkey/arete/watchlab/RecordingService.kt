package io.github.chartedkey.arete.watchlab

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

internal class RecordingService : Service() {
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var runtime: WatchRuntime
    private var recorder: Recorder? = null
    private var running: Job? = null

    override fun onCreate() {
        super.onCreate()
        runtime = WatchRuntime.get(this)
        runtime.diagnostics.emit("service_created", "service")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            recorder?.stop()
            if (running?.isActive != true) stopSelf()
            return START_NOT_STICKY
        }
        if (running?.isActive == true) return START_NOT_STICKY
        val request = intent?.getStringExtra("source")?.let { runCatching { Source.valueOf(it) }.getOrNull() }
        if (request == null) { stopSelf(); return START_NOT_STICKY }
        try {
            val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH else 0
            ServiceCompat.startForeground(this, 7, notification(request), type)
        } catch (error: Exception) {
            runtime.diagnostics.emit("foreground_start_failed", "service", error = error)
            runtime.state.value = RecordingStatus(message = "Android отклонил фоновую запись. Проверьте разрешения.")
            stopSelf()
            return START_NOT_STICKY
        }

        val plan = if (request == Source.HEALTH_SERVICES) RecordingPlan.measure else try {
            RecordingPlan.samsung(intent.getLongExtra("minutes", 15L), intent.getBooleanExtra("until_stopped", false))
        } catch (_: IllegalArgumentException) {
            runtime.state.value = RecordingStatus(message = "Допустимая длительность: от 1 минуты до 12 часов.")
            stopSelf()
            return START_NOT_STICKY
        }
        val active = Recorder(runtime.source(request), runtime.journal, runtime.diagnostics, ::now, { battery() },
            { isGranted(Manifest.permission.BODY_SENSORS) }, { runtime.state.value = it },
            { onScreenChanged(it) })
        recorder = active
        runtime.state.value = RecordingStatus(active = true, source = request, message = "Подготовка записи")
        running = worker.launch {
            try {
                runtime.recovering.await()
                active.record(request, plan)
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (error: Exception) {
                runtime.diagnostics.emit("session_start_failed", "service", error = error)
                runtime.state.value = RecordingStatus(message = if (error is StorageLimit) stopMessage("storage_limit")
                    else "Не удалось открыть хранилище записи.")
            } finally {
                recorder = null
                ServiceCompat.stopForeground(this@RecordingService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun onScreenChanged(update: (Boolean) -> Unit): AutoCloseable {
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val screen = getSystemService(android.os.PowerManager::class.java).isInteractive
                update(screen)
            }
        }
        val filter = android.content.IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        androidx.core.content.ContextCompat.registerReceiver(this, receiver, filter,
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        update(getSystemService(android.os.PowerManager::class.java).isInteractive)
        return AutoCloseable { unregisterReceiver(receiver) }
    }

    private fun notification(source: Source): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("recording", "Активная запись", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 1, Intent(this, WatchActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 2, Intent(this, RecordingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "recording").setContentTitle("ARETE Watch Lab · запись")
            .setContentText(if (source == Source.SAMSUNG) "Samsung HR + IBI" else "Health Services · ЧСС")
            .setSmallIcon(android.R.drawable.ic_menu_recent_history).setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Остановить", stop).build())
            .setOngoing(true).setOnlyAlertOnce(true).build()
    }

    override fun onDestroy() {
        recorder?.stop("service_interrupted")
        worker.cancel()
        runtime.diagnostics.emit("service_destroyed", "service")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_STOP = "io.github.chartedkey.arete.watchlab.STOP"
        fun intent(context: Context, source: Source, minutes: Long, untilStopped: Boolean) = Intent(context, RecordingService::class.java)
            .putExtra("source", source.name).putExtra("minutes", minutes).putExtra("until_stopped", untilStopped)
    }
}
