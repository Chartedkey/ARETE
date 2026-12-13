package io.github.chartedkey.arete.research.update

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.URI
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

class NoticeFixtureActivity : Activity()

@RunWith(AndroidJUnit4::class)
class UpdateOfferTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val now = Instant.parse("2026-12-13T12:00:00Z")
    private val signer = checkNotNull(AndroidApks(context).installed().signerDigest)
    private val key = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val keys = mapOf("fixture" to key.public as ECPublicKey)
    private val settings = UpdateSettings(context)
    private val transport = FixtureTransport()

    @Before fun reset() = clear()
    @After fun cleanup() = clear()

    @Test fun initialTestAndExplicitChannelSurviveADifferentBuildDefault() {
        assertEquals(UpdateChannel.TEST, settings.channel)
        settings.rememberInitialChannel()
        assertEquals(UpdateChannel.TEST, UpdateSettings(context, UpdateChannel.STABLE).channel)
        settings.channel = UpdateChannel.STABLE
        assertEquals(UpdateChannel.STABLE, UpdateSettings(context, UpdateChannel.TEST).channel)
    }

    @Test fun metadataFailuresInvalidateAcrossRestartUntilSuccess() = runBlocking {
        var client = engine()
        transport.envelope = envelope(sequence = 10)
        client.check(true)
        assertEquals(UpdatePhase.AVAILABLE, client.state.value.phase)
        val failures = listOf(
            UpdateError.BAD_SIGNATURE to envelope(sequence = 11, corruptSignature = true),
            UpdateError.UNKNOWN_KEY to envelope(sequence = 11, keyId = "unknown"),
            UpdateError.ROLLBACK to envelope(sequence = 9),
            UpdateError.EXPIRED to envelope(sequence = 11, expires = now),
            UpdateError.BAD_INDEX to "{}".toByteArray(),
        )
        for ((reason, bytes) in failures) {
            transport.envelope = bytes
            client.check(true)
            assertEquals(reason, client.state.value.error)
            assertNull(client.state.value.release)
            assertNull(settings.acceptedIndex(UpdateChannel.TEST))
            assertEquals(10L, settings.watermark(UpdateChannel.TEST)?.sequence)
            client.downloadAndInstall()
            client = engine()
            // Changing channels must not restore a rejected offer from disk.
            client.selectChannel(UpdateChannel.STABLE)
            client.selectChannel(UpdateChannel.TEST)
            assertNull(client.state.value.release)
            client.downloadAndInstall()
            assertEquals(0, transport.downloadCalls)
            transport.envelope = envelope(sequence = 10)
            client.check(true)
            assertEquals(UpdatePhase.AVAILABLE, client.state.value.phase)
        }
    }

    @Test fun notificationUsesSystemPermissionAndSnoozeDoesNotRepeat() {
        val notices = UpdateNotifications(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        val release = SignedRelease(ReleaseInfo(InstalledBuild("0.2.0", 2), 128, ""), 28, "", "",
            URI("https://example.invalid"), now.plusSeconds(86400), 1, "")
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED) {
            assertFalse(notices.post(release, now))
            assertTrue(manager.activeNotifications.isEmpty())
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        assertTrue(notices.post(release, now))
        val deadline = SystemClock.elapsedRealtime() + 3000
        while (manager.activeNotifications.isEmpty() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(50)
        val notification = manager.activeNotifications.single().notification
        assertEquals(context.packageName, notification.contentIntent.creatorPackage)
        assertEquals("Версия 0.2.0", notification.extras.getCharSequence("android.text").toString())
        assertTrue(settings.noticeDue(UpdateChannel.TEST, 2, now))
        settings.recordNotice(UpdateChannel.TEST, 2)
        assertFalse(UpdateSettings(context).noticeDue(UpdateChannel.TEST, 2, now))
        val until = now.plusSeconds(100)
        settings.defer(UpdateChannel.TEST, 2, until)
        notices.cancel()
        val cancelledBy = SystemClock.elapsedRealtime() + 3000
        while (manager.activeNotifications.isNotEmpty() && SystemClock.elapsedRealtime() < cancelledBy) SystemClock.sleep(50)
        assertTrue(manager.activeNotifications.isEmpty())
        assertFalse(settings.noticeDue(UpdateChannel.TEST, 2, until.minusSeconds(1)))
        assertTrue(settings.noticeDue(UpdateChannel.TEST, 2, until))
        settings.recordNotice(UpdateChannel.TEST, 2)
        assertFalse(settings.noticeDue(UpdateChannel.TEST, 2, until.plusSeconds(1)))
        assertTrue(settings.noticeDue(UpdateChannel.TEST, 3, now))
    }

    private fun engine() = ResearchUpdateEngine(context, { true }, transport, keys, signer, Clock.fixed(now, ZoneOffset.UTC))

    private fun clear() {
        UpdateNotifications(context).cancel()
        assertTrue(context.getSharedPreferences("research_update", Context.MODE_PRIVATE).edit().clear().commit())
    }

    private fun envelope(sequence: Int, keyId: String = "fixture", expires: Instant = now.plusSeconds(86400),
                         corruptSignature: Boolean = false): ByteArray {
        val payload = """
            {"schemaVersion":1,"applicationId":"${context.packageName}","channel":"test","versionName":"0.2.0","versionCode":2,
            "sourceCommit":"${"a".repeat(40)}","feedSequence":$sequence,"issuedAt":"${now.minusSeconds(10)}",
            "expiresAt":"$expires","publishedAt":"${now.minusSeconds(20)}","byteSize":128,
            "sha256":"${"a".repeat(64)}","apkSignerSha256":"$signer","minSdk":28,
            "artifact":{"id":"research/test/2","uri":"${GitHubRoutes.apk(UpdateChannel.TEST, "0.2.0")}"},
            "releaseNotes":{"ru":"Fixture"}}
        """.trimIndent().toByteArray()
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(key.private)
            update(payload)
            sign()
        }
        if (corruptSignature) signature[signature.lastIndex] = (signature.last().toInt() xor 1).toByte()
        val encoder = Base64.getUrlEncoder().withoutPadding()
        return """
            {"envelopeVersion":1,"keyId":"$keyId","payloadBase64Url":"${encoder.encodeToString(payload)}",
            "signatureBase64Url":"${encoder.encodeToString(signature)}"}
        """.trimIndent().toByteArray()
    }

    private class FixtureTransport : UpdateTransport {
        lateinit var envelope: ByteArray
        var downloadCalls = 0
        override suspend fun index(channel: UpdateChannel) = envelope
        override suspend fun download(release: SignedRelease, directory: File, wifiOnly: Boolean, progress: (Long) -> Unit): File {
            downloadCalls++
            error("A rejected offer must not reach download.")
        }
    }
}
