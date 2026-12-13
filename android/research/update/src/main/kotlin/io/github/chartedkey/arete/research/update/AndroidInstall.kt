package io.github.chartedkey.arete.research.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

interface UpdateEngineOwner {
    val updateEngine: ResearchUpdateEngine
}

internal class AndroidInstall(private val context: Context) {
    private val installer get() = context.packageManager.packageInstaller

    fun allowed(): Boolean = context.packageManager.canRequestPackageInstalls()

    fun create(packageName: String, size: Long): Int {
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(packageName)
        params.setSize(size)
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
        return installer.createSession(params)
    }

    suspend fun stage(id: Int, apk: File, release: SignedRelease) {
        installer.openSession(id).use { session ->
            session.openWrite("base.apk", 0, release.info.size).use { output ->
                val (size, digest) = apk.inputStream().use {
                    transfer(it, output, release.info.size, UpdateError.INVALID_APK, 180)
                }
                if (size != release.info.size || digest != release.sha256) fail(UpdateError.INVALID_APK)
                session.fsync(output)
            }
        }
    }

    fun commit(record: PendingInstall, receiver: Class<out BroadcastReceiver> = InstallResultReceiver::class.java) {
        val result = Intent(context, receiver).setAction(INSTALL_RESULT)
            .putExtra(INSTALL_NONCE, record.nonce)
        val sender = PendingIntent.getBroadcast(context, record.sessionId, result,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
        installer.openSession(record.sessionId).use { it.commit(sender.intentSender) }
    }

    fun abandonUntracked(tracked: Int?) {
        installer.mySessions.filter { it.sessionId != tracked }.forEach { abandon(it.sessionId) }
    }

    fun abandon(id: Int) {
        if (installer.getSessionInfo(id) != null) {
            try {
                installer.abandonSession(id)
            } catch (_: SecurityException) {
                if (installer.getSessionInfo(id) != null) fail(UpdateError.INSTALL_FAILED)
            }
        }
    }

    companion object {
        const val INSTALL_RESULT = "io.github.chartedkey.arete.research.update.INSTALL_RESULT"
        const val INSTALL_NONCE = "research_update_nonce"
    }
}

class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AndroidInstall.INSTALL_RESULT) return
        val owner = context.applicationContext as? UpdateEngineOwner ?: return
        val receive = goAsync()
        CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
            try {
                owner.updateEngine.onInstallerResult(intent)
            } finally {
                receive.finish()
            }
        }
    }
}

internal fun Intent.confirmationIntent(): Intent? = if (Build.VERSION.SDK_INT >= 33) {
    getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
} else {
    @Suppress("DEPRECATION")
    getParcelableExtra(Intent.EXTRA_INTENT)
}

internal fun installerError(status: Int): UpdateError = when (status) {
    PackageInstaller.STATUS_FAILURE_ABORTED, PackageInstaller.STATUS_FAILURE_BLOCKED -> UpdateError.INSTALL_REJECTED
    PackageInstaller.STATUS_FAILURE_STORAGE -> UpdateError.NO_SPACE
    else -> UpdateError.INSTALL_FAILED
}
