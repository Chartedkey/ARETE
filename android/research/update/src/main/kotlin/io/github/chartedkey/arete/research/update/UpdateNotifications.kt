package io.github.chartedkey.arete.research.update

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import java.time.Duration
import java.time.Instant

const val OPEN_RESEARCH_UPDATES = "io.github.chartedkey.arete.research.OPEN_UPDATES"

internal class UpdateNotifications(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    fun allowed(): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
        return manager.areNotificationsEnabled() && manager.getNotificationChannel(CHANNEL)?.importance !=
            NotificationManager.IMPORTANCE_NONE
    }

    @SuppressLint("MissingPermission") // The check also covers app and channel settings, and permission can change before notify.
    fun post(release: SignedRelease, now: Instant): Boolean {
        if (!allowed()) return false
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return false
        launch.action = OPEN_RESEARCH_UPDATES
        launch.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        val openUpdates = PendingIntent.getActivity(context, ID, launch, PendingIntent.FLAG_IMMUTABLE)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Обновления Research", NotificationManager.IMPORTANCE_DEFAULT))
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Доступна новая версия ARETE Research")
            .setContentText("Версия ${release.info.version.versionName}")
            .setContentIntent(openUpdates)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setTimeoutAfter(Duration.between(now, release.expiresAt).toMillis().coerceAtLeast(1))
            .build()
        return try {
            manager.notify(ID, notification)
            true
        } catch (_: SecurityException) {
            false
        }
    }

    fun cancel() = manager.cancel(ID)

    private companion object {
        const val CHANNEL = "research_updates"
        const val ID = 940
    }
}
