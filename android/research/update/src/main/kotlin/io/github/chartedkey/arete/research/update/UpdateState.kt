package io.github.chartedkey.arete.research.update

import android.content.Context
import android.content.SharedPreferences
import java.time.Instant
import java.util.Base64

enum class UpdatePhase { IDLE, CHECKING, CURRENT, AVAILABLE, DOWNLOADING, VERIFYING, INSTALLING, CONFIRMATION, DEFERRED, INSTALLED, CANCELLED, ERROR }

data class UpdateState(
    val installed: InstalledBuild,
    val channel: UpdateChannel,
    val automatic: Boolean,
    val wifiOnly: Boolean,
    val phase: UpdatePhase = UpdatePhase.IDLE,
    val lastCheck: Instant? = null,
    val release: ReleaseInfo? = null,
    val bytes: Long = 0,
    val error: UpdateError? = null,
    val canOpenConfirmation: Boolean = false,
)

internal data class PendingInstall(val sessionId: Int, val version: Long, val signer: String, val nonce: String)

internal class UpdateSettings(context: Context, private val initialChannel: UpdateChannel = UpdateChannel.TEST) {
    private val values = context.getSharedPreferences("research_update", Context.MODE_PRIVATE)

    var channel: UpdateChannel
        get() = UpdateChannel.entries.firstOrNull { it.wire == values.getString("channel", null) } ?: initialChannel
        set(value) = save { putString("channel", value.wire) }
    fun rememberInitialChannel() {
        if (!values.contains("channel")) channel = initialChannel
    }

    var automatic: Boolean
        get() = values.getBoolean("automatic", true)
        set(value) = save { putBoolean("automatic", value) }
    var wifiOnly: Boolean
        get() = values.getBoolean("wifi", true)
        set(value) = save { putBoolean("wifi", value) }
    var storageBlocked: Boolean
        get() = values.getBoolean("storageBlocked", false)
        set(value) = save { putBoolean("storageBlocked", value) }

    fun attempt(channel: UpdateChannel) = values.getLong("attempt.${channel.wire}", 0)
    fun checked(channel: UpdateChannel) = values.getLong("checked.${channel.wire}", 0)
    fun attempt(channel: UpdateChannel, now: Long) = save { putLong("attempt.${channel.wire}", now) }

    fun watermark(channel: UpdateChannel): Watermark? =
        values.getString("watermark.${channel.wire}", null)?.split('|')?.let {
            check(it.size == 4)
            Watermark(it[0].toLong(), it[1], it[2].toLong(), it[3])
        }

    fun acceptedIndex(channel: UpdateChannel): ByteArray? =
        values.getString("index.${channel.wire}", null)?.let(Base64.getDecoder()::decode)

    // Keep the rollback watermark and clock when an offer can no longer be trusted.
    fun invalidateIndex(channel: UpdateChannel) = save { remove("index.${channel.wire}") }

    fun acceptIndex(channel: UpdateChannel, next: Watermark, envelope: ByteArray, now: Long) = save {
        putString("watermark.${channel.wire}", "${next.sequence}|${next.digest}|${next.version}|${next.apkDigest}")
        putString("index.${channel.wire}", Base64.getEncoder().encodeToString(envelope))
        putLong("checked.${channel.wire}", now)
    }

    fun defer(channel: UpdateChannel, version: Long, until: Instant) = save {
        putLong("deferVersion.${channel.wire}", version)
        putLong("deferUntil.${channel.wire}", until.epochSecond)
    }

    fun deferred(channel: UpdateChannel, version: Long, now: Instant): Boolean =
        values.getLong("deferVersion.${channel.wire}", 0) == version &&
            values.getLong("deferUntil.${channel.wire}", 0) > now.epochSecond

    fun reminder(channel: UpdateChannel, version: Long): Long =
        if (values.getLong("deferVersion.${channel.wire}", 0) == version)
            values.getLong("deferUntil.${channel.wire}", 0) else 0

    fun noticeDue(channel: UpdateChannel, version: Long, now: Instant): Boolean {
        val notifiedVersion = values.getLong("notifiedVersion.${channel.wire}", 0)
        val reminder = reminder(channel, version)
        return now.epochSecond >= reminder && (version > notifiedVersion ||
            (version == notifiedVersion && reminder > values.getLong("notifiedReminder.${channel.wire}", 0)))
    }

    fun recordNotice(channel: UpdateChannel, version: Long) = save {
        putLong("notifiedVersion.${channel.wire}", version)
        putLong("notifiedReminder.${channel.wire}", reminder(channel, version))
    }

    fun pending(): PendingInstall? = values.getString("pending", null)?.split('|')?.let {
        check(it.size == 4)
        PendingInstall(it[0].toInt(), it[1].toLong(), it[2], it[3])
    }

    fun pending(install: PendingInstall?) = save {
        if (install == null) remove("pending")
        else putString("pending", "${install.sessionId}|${install.version}|${install.signer}|${install.nonce}")
    }

    /** Persist the verified outcome and release the barrier together. */
    fun finishInstall(storageHealthy: Boolean, version: Long) = save {
        putBoolean("storageBlocked", !storageHealthy)
        if (storageHealthy) putLong("installedNotice", version) else remove("installedNotice")
        remove("pending")
    }

    fun takeInstalledNotice(version: Long): Boolean {
        val notice = values.getLong("installedNotice", 0)
        if (notice != 0L) save { remove("installedNotice") }
        return notice != 0L && notice == version
    }

    private fun save(change: SharedPreferences.Editor.() -> Unit) {
        if (!values.edit().apply(change).commit()) fail(UpdateError.STORAGE)
    }
}
