package io.github.chartedkey.arete.watchlab

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.atomic.AtomicBoolean

internal val isWatchVisible = AtomicBoolean()

internal class WatchRuntime(private val context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val journal = Journal(context.filesDir)
    val diagnostics = Diagnostics(scope, journal.diagnostics, ::now)
    val state = MutableStateFlow(RecordingStatus())
    val capabilities = MutableStateFlow<List<Capability>>(emptyList())
    val samsung = SamsungSource(context)
    val health = WearServicesSource(context)
    val recovering = scope.async {
        try {
            journal.clearAbandonedExports()
            journal.recover().forEach { diagnostics.emit("interrupted_recovered", "storage", it) }
            val manager = context.getSystemService(ActivityManager::class.java)
            val exit = manager.getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull()
            if (exit != null) diagnostics.emit("previous_process_exit", "process", fields = org.json.JSONObject()
                .put("reason", exit.reason).put("status", exit.status))
        } catch (error: Exception) {
            diagnostics.emit("recovery_failed", "storage", error = error)
            throw error
        }
    }

    init {
        val existing = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            diagnostics.recordCrash(error)
            existing?.uncaughtException(thread, error)
        }
    }

    fun source(source: Source) = when (source) {
        Source.SAMSUNG -> samsung
        Source.HEALTH_SERVICES -> health
    }

    fun permissions() = org.json.JSONObject().put("bodySensors", context.isGranted(Manifest.permission.BODY_SENSORS))
        .put("activityRecognition", context.isGranted(Manifest.permission.ACTIVITY_RECOGNITION))
        .put("bluetoothConnect", context.isGranted(Manifest.permission.BLUETOOTH_CONNECT))
        .put("postNotifications", if (Build.VERSION.SDK_INT >= 33) context.isGranted(Manifest.permission.POST_NOTIFICATIONS)
            else org.json.JSONObject.NULL)

    @Suppress("DEPRECATION")
    fun serviceVersion(pkg: String): String? = try {
        context.packageManager.getPackageInfo(pkg, 0).versionName
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    companion object {
        @Volatile private var instance: WatchRuntime? = null
        fun get(context: Context): WatchRuntime = instance ?: synchronized(this) {
            instance ?: WatchRuntime(context.applicationContext).also { instance = it }
        }
    }
}

internal fun Context.battery(): Battery {
    val state = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    val power = getSystemService(PowerManager::class.java)
    val manager = getSystemService(BatteryManager::class.java)
    val level = state?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)?.takeIf { it >= 0 }
    val scale = state?.getIntExtra(BatteryManager.EXTRA_SCALE, 0)?.takeIf { it > 0 }
    val current = manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
    val charge = manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
    val status = state?.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
    return Battery(
        if (level != null && scale != null) (100L * level / scale).toInt() else null,
        when (status) {
            BatteryManager.BATTERY_STATUS_CHARGING, BatteryManager.BATTERY_STATUS_FULL -> true
            BatteryManager.BATTERY_STATUS_NOT_CHARGING, BatteryManager.BATTERY_STATUS_DISCHARGING -> false
            else -> null
        },
        state?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)?.takeIf { it != Int.MIN_VALUE },
        current.takeIf { it != Int.MIN_VALUE }, charge.takeIf { it != Int.MIN_VALUE },
        power.isInteractive, power.isPowerSaveMode, power.currentThermalStatus, Process.getElapsedCpuTime()
    )
}
