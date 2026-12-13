package io.github.chartedkey.arete.research.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.URI
import java.time.Instant
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

class FixtureInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        results.offer(intent)
    }

    companion object { internal val results = LinkedBlockingQueue<Intent>() }
}

@RunWith(AndroidJUnit4::class)
class InstallerConfirmationTest {
    @Test fun androidConfirmationReportsUserDecision() = runBlocking {
        val decision = InstrumentationRegistry.getArguments().getString("confirmFixture")
        assumeTrue(decision in setOf("accept", "decline"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val installer = AndroidInstall(context)
        assertTrue("Fixture installer permission must be granted in Android Settings", installer.allowed())
        val file = File(context.filesDir, "confirmation.apk")
        assertTrue(file.isFile)
        val apk = context.packageManager.getPackageArchiveInfo(file.path, 0) ?: error("Fixture APK could not be read")
        val release = SignedRelease(ReleaseInfo(InstalledBuild(apk.versionName.orEmpty(), apk.longVersionCode), file.length(), "Fixture"),
            28, file.readBytes().sha256(), "fixture", URI("https://example.invalid"), Instant.MAX, 1, "fixture")
        val id = installer.create(apk.packageName, file.length())
        val pending = PendingInstall(id, apk.longVersionCode, "fixture", UUID.randomUUID().toString())
        try {
            installer.stage(id, file, release)
            installer.commit(pending, FixtureInstallReceiver::class.java)
            val requested = nextStatus(pending)
            assertEquals(PackageInstaller.STATUS_PENDING_USER_ACTION, status(requested))
            val confirmation = requireNotNull(requested.confirmationIntent()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(confirmation)
            val result = status(nextStatus(pending))
            if (decision == "accept") assertEquals(PackageInstaller.STATUS_SUCCESS, result)
            else assertEquals(UpdateError.INSTALL_REJECTED, installerError(result))
        } finally {
            installer.abandon(id)
        }
    }

    private fun nextStatus(pending: PendingInstall): Intent {
        val result = requireNotNull(FixtureInstallReceiver.results.poll(120, TimeUnit.SECONDS)) { "Android installer did not respond" }
        assertEquals(pending.nonce, result.getStringExtra(AndroidInstall.INSTALL_NONCE))
        assertEquals(pending.sessionId, result.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1))
        return result
    }

    private fun status(intent: Intent) = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
}
