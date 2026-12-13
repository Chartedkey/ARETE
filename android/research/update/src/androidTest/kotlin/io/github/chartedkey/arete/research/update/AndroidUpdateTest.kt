package io.github.chartedkey.arete.research.update

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidUpdateTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun signedSyntheticApkIsVerifiedOnAndroidAndCorruptionIsRejected() {
        val verifier = AndroidApks(context)
        val installed = verifier.installed()
        val signer = checkNotNull(installed.signerDigest)
        val original = File(context.applicationInfo.sourceDir)
        assertEquals(installed, verifier.readVerified(original, signer))
        assertEquals(UpdateError.INVALID_APK, assertThrows(UpdateFailure::class.java) {
            verifier.readVerified(original, "e".repeat(64))
        }.reason)
        val changed = File.createTempFile("tampered-", ".apk", context.cacheDir)
        try {
            original.copyTo(changed, overwrite = true)
            RandomAccessFile(changed, "rw").use {
                it.seek(128)
                val byte = it.read()
                it.seek(128)
                it.write(byte xor 1)
            }
            assertEquals(UpdateError.INVALID_APK, assertThrows(UpdateFailure::class.java) {
                verifier.readVerified(changed, signer)
            }.reason)
        } finally {
            changed.delete()
        }
    }

    @Test fun durableStateKeepsPerChannelWatermarksAndInstallationBarrier() = runBlocking {
        val settings = UpdateSettings(context)
        val mark = Watermark(5, "index", 2, "apk")
        val pending = PendingInstall(1, 2, "synthetic", "nonce")
        try {
            settings.acceptIndex(UpdateChannel.TEST, mark, byteArrayOf(3, 5), 10)
            settings.pending(pending)
            val reopened = UpdateSettings(context)
            assertEquals(mark, reopened.watermark(UpdateChannel.TEST))
            assertNull(reopened.watermark(UpdateChannel.STABLE))
            assertArrayEquals(byteArrayOf(3, 5), reopened.acceptedIndex(UpdateChannel.TEST))
            assertEquals(pending, reopened.pending())
            reopened.finishInstall(false, pending.version)
            assertNull(settings.pending())
            assertTrue(settings.storageBlocked)
            reopened.finishInstall(true, pending.version)
            assertFalse(settings.storageBlocked)
            assertTrue(settings.takeInstalledNotice(pending.version))
            assertFalse(settings.takeInstalledNotice(pending.version))

            // Simulate process recreation after PackageInstaller replaced the app.
            val installed = AndroidApks(context).installed()
            settings.pending(pending.copy(version = installed.version.versionCode, signer = checkNotNull(installed.signerDigest)))
            var checked = false
            val restarted = ResearchUpdateEngine(context, validateStorage = {
                checked = true
                true
            })
            restarted.start()
            assertTrue(checked)
            assertEquals(UpdatePhase.INSTALLED, restarted.state.value.phase)
            assertEquals(installed.version, restarted.state.value.installed)
            assertNull(settings.pending())
            assertEquals("write permitted", restarted.coordinatedWrite { "write permitted" })
        } finally {
            assertTrue(context.getSharedPreferences("research_update", 0).edit().clear().commit())
        }
    }
}
