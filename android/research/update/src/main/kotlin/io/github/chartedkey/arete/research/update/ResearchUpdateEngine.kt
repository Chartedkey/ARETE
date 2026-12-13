package io.github.chartedkey.arete.research.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.io.File
import java.io.IOException
import java.security.interfaces.ECPublicKey
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class ResearchUpdateEngine internal constructor(
    private val context: Context,
    private val validateStorage: suspend () -> Boolean,
    private val transport: UpdateTransport,
    keys: Map<String, ECPublicKey>,
    private val trustedSigner: String?,
    private val clock: Clock,
    initialChannel: UpdateChannel = UpdateChannel.TEST,
) {
    constructor(context: Context, validateStorage: suspend () -> Boolean, initialChannel: UpdateChannel = UpdateChannel.TEST) :
        this(context.applicationContext, validateStorage, initialChannel, UpdateTrust.read(context.applicationContext))

    private constructor(context: Context, validateStorage: suspend () -> Boolean, initialChannel: UpdateChannel, trust: UpdateTrust) :
        this(context, validateStorage, GitHubTransport(context), trust.keys, trust.signer, Clock.systemUTC(), initialChannel)

    private val apks = AndroidApks(context)
    private val installer = AndroidInstall(context)
    private val settings = UpdateSettings(context, initialChannel)
    private val notices = UpdateNotifications(context)
    private val index = SignedIndex(context.packageName, keys)
    private val configured = keys.isNotEmpty() && trustedSigner != null
    private val directory = File(context.cacheDir, "research-update")
    private val operation = Mutex()
    private val writes = Mutex()
    private val initialization = Mutex()
    private var initialized = false
    private var latest: SignedRelease? = null
    private var confirmation: Intent? = null
    private val initial = UpdateState(apks.installed().version, settings.channel, settings.automatic, settings.wifiOnly)
    private val mutableState = MutableStateFlow(initial)
    val state = mutableState.asStateFlow()

    /** All Research writes pass here. A staged update holds a durable barrier until its outcome is known. */
    suspend fun <T> coordinatedWrite(action: suspend () -> T): T {
        initialize()
        return writes.withLock {
            if (settings.pending() != null || settings.storageBlocked) throw IllegalStateException("Research storage is paused")
            action()
        }
    }

    suspend fun start() {
        try {
            initialize()
            schedule()
            if (state.value.phase != UpdatePhase.INSTALLED) check(manual = false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            publish(UpdatePhase.ERROR, UpdateError.STORAGE)
        }
    }

    suspend fun check(manual: Boolean) = exclusive {
        if (settings.pending() != null || settings.storageBlocked) return@exclusive
        val channel = settings.channel
        val now = clock.instant()
        val attempt = settings.attempt(channel)
        val cooldown = if (attempt <= settings.checked(channel)) 6 * 3600 else 30 * 60
        if (!manual && (!settings.automatic || now.epochSecond - attempt in 0L until cooldown.toLong())) return@exclusive
        if (!configured) fail(UpdateError.TRUST_UNCONFIGURED)
        // A terminated or failed verification must never make the preceding offer usable again.
        latest = null
        settings.invalidateIndex(channel)
        checkedTime(channel)
        settings.attempt(channel, now.epochSecond)
        publish(UpdatePhase.CHECKING)
        val envelope = transport.index(channel)
        val release = index.verify(envelope, channel, checkedTime(channel))
        val previous = settings.watermark(channel)
        if (previous != null && !previous.accept(release.watermark())) fail(UpdateError.ROLLBACK)
        if (release.signerSha256 != trustedSigner || apks.installed().signerDigest != trustedSigner) fail(UpdateError.INVALID_APK)
        settings.acceptIndex(channel, release.watermark(), envelope, clock.instant().epochSecond)
        if (release.info.version.versionCode <= state.value.installed.versionCode) {
            latest = null
            notices.cancel()
            publish(UpdatePhase.CURRENT)
        } else {
            if (release.minSdk > Build.VERSION.SDK_INT) fail(UpdateError.UNSUPPORTED_ANDROID)
            latest = release
            val deferred = !manual && settings.deferred(channel, release.info.version.versionCode, now)
            publish(if (deferred) UpdatePhase.DEFERRED else UpdatePhase.AVAILABLE)
            syncNotification()
        }
    }

    suspend fun selectChannel(channel: UpdateChannel) = exclusive {
        if (settings.pending() != null) return@exclusive
        if (settings.channel == channel) return@exclusive
        settings.channel = channel
        notices.cancel()
        restoreCachedRelease()
        syncNotification()
    }

    suspend fun setAutomatic(automatic: Boolean) = exclusive {
        settings.automatic = automatic
        schedule()
        mutableState.update { it.copy(automatic = automatic) }
    }

    suspend fun setWifiOnly(wifiOnly: Boolean) = exclusive {
        settings.wifiOnly = wifiOnly
        mutableState.update { it.copy(wifiOnly = wifiOnly) }
    }

    suspend fun remindLater() = exclusive {
        val version = latest?.info?.version?.versionCode ?: return@exclusive
        if (settings.pending() != null) return@exclusive
        settings.defer(settings.channel, version, clock.instant().plus(Duration.ofDays(1)))
        notices.cancel()
        publish(UpdatePhase.DEFERRED)
    }

    suspend fun downloadAndInstall() = exclusive {
        if (settings.pending() != null || settings.storageBlocked) return@exclusive
        val release = latest ?: return@exclusive
        val signer = trustedSigner ?: fail(UpdateError.TRUST_UNCONFIGURED)
        if (checkedTime(settings.channel) >= release.expiresAt) fail(UpdateError.EXPIRED)
        if (!installer.allowed()) fail(UpdateError.INSTALL_ACCESS)
        notices.cancel()
        if (!directory.exists() && !directory.mkdirs()) fail(UpdateError.STORAGE)
        var file: File? = null
        var sessionId: Int? = null
        var committed = false
        try {
            publish(UpdatePhase.DOWNLOADING)
            file = transport.download(release, directory, settings.wifiOnly) { bytes ->
                mutableState.update { it.copy(bytes = bytes) }
            }
            publish(UpdatePhase.VERIFYING)
            apks.verify(file, release, signer)
            checkSpace(directory, release.info.size + RESERVE)
            val id = installer.create(context.packageName, release.info.size)
            sessionId = id
            installer.stage(id, file, release)
            val pending = PendingInstall(id, release.info.version.versionCode, signer, UUID.randomUUID().toString())
            // Staging is finished before pausing database writes. No install can commit without this record.
            val gated = withTimeoutOrNull(12_000) {
                writes.withLock { settings.pending(pending) }
                true
            }
            if (gated != true) fail(UpdateError.BUSY)
            if (checkedTime(settings.channel) >= release.expiresAt) fail(UpdateError.EXPIRED)
            if (!installer.allowed()) fail(UpdateError.INSTALL_ACCESS)
            publish(UpdatePhase.INSTALLING)
            installer.commit(pending)
            committed = true
        } finally {
            file?.delete()
            if (!committed) withContext(NonCancellable) {
                sessionId?.let { installer.abandon(it) }
                writes.withLock {
                    if (settings.pending()?.sessionId == sessionId && sessionId != null) settings.pending(null)
                }
            }
        }
    }

    suspend fun takeConfirmation(): Intent? = withContext(Dispatchers.IO) {
        writes.withLock {
            val intent = confirmation ?: return@withLock null
            val pending = settings.pending() ?: return@withLock null
            val channel = settings.channel
            confirmation = null
            try {
                val envelope = settings.acceptedIndex(channel) ?: fail(UpdateError.BAD_INDEX)
                val release = verifiedCachedRelease(channel, envelope)
                if (release.info.version.versionCode != pending.version || release.signerSha256 != pending.signer) {
                    fail(UpdateError.INVALID_APK)
                }
                publish(UpdatePhase.INSTALLING)
                intent
            } catch (failure: UpdateFailure) {
                latest = null
                notices.cancel()
                installer.abandon(pending.sessionId)
                settings.pending(null)
                settings.invalidateIndex(channel)
                publish(UpdatePhase.ERROR, failure.reason)
                null
            }
        }
    }

    suspend fun cancelInstall() = exclusive {
        writes.withLock {
            val pending = settings.pending() ?: return@withLock
            installer.abandon(pending.sessionId)
            confirmation = null
            settings.pending(null)
            publish(UpdatePhase.CANCELLED)
        }
    }

    internal suspend fun onInstallerResult(intent: Intent) = withContext(Dispatchers.IO) {
        try {
            // Callback may launch a new process. Consume a result before startup abandons an orphaned session.
            initialization.withLock {
                writes.withLock result@ {
                    val pending = settings.pending() ?: return@result
                    if (intent.getStringExtra(AndroidInstall.INSTALL_NONCE) != pending.nonce ||
                        intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1) != pending.sessionId) return@result
                    val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
                    when (status) {
                        PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                            if (!initialized) {
                                initialized = true
                                directory.listFiles()?.filter { it.name.endsWith(".part") }?.forEach { it.delete() }
                            }
                            confirmation = intent.confirmationIntent()
                            if (confirmation == null) {
                                installer.abandon(pending.sessionId)
                                settings.pending(null)
                                publish(UpdatePhase.ERROR, UpdateError.INSTALL_FAILED)
                            } else {
                                publish(UpdatePhase.CONFIRMATION)
                            }
                        }
                        PackageInstaller.STATUS_SUCCESS -> finishInstalled(pending)
                        else -> {
                            confirmation = null
                            settings.pending(null)
                            publish(UpdatePhase.ERROR, installerError(status))
                        }
                    }
                }
            }
        } catch (_: Exception) {
            publish(UpdatePhase.ERROR, UpdateError.STORAGE)
        }
    }

    private suspend fun initialize() = withContext(Dispatchers.IO) {
        initialization.withLock {
            if (initialized) return@withLock
            settings.rememberInitialChannel()
            directory.listFiles()?.filter { it.name.endsWith(".part") }?.forEach { it.delete() }
            writes.withLock {
                val pending = settings.pending()
                installer.abandonUntracked(pending?.sessionId)
                when {
                    pending != null -> {
                        if (isInstalled(pending)) finishInstalled(pending) else {
                            installer.abandon(pending.sessionId)
                            settings.pending(null)
                            publish(UpdatePhase.ERROR, UpdateError.INTERRUPTED)
                        }
                    }
                    settings.storageBlocked -> publish(UpdatePhase.ERROR, UpdateError.STORAGE)
                    settings.takeInstalledNotice(apks.installed().version.versionCode) -> publish(UpdatePhase.INSTALLED)
                    !configured -> publish(UpdatePhase.ERROR, UpdateError.TRUST_UNCONFIGURED)
                    else -> {
                        restoreCachedRelease()
                        syncNotification()
                    }
                }
            }
            initialized = true
        }
    }

    private fun restoreCachedRelease() {
        latest = null
        if (!configured) {
            publish(UpdatePhase.ERROR, UpdateError.TRUST_UNCONFIGURED)
            return
        }
        val channel = settings.channel
        val envelope = settings.acceptedIndex(channel)
        if (envelope == null) {
            publish(UpdatePhase.IDLE)
            return
        }
        try {
            val cached = verifiedCachedRelease(channel, envelope)
            if (cached.info.version.versionCode <= state.value.installed.versionCode) {
                publish(UpdatePhase.CURRENT)
                return
            }
            if (cached.minSdk > Build.VERSION.SDK_INT) fail(UpdateError.UNSUPPORTED_ANDROID)
            latest = cached
            val deferred = settings.deferred(channel, cached.info.version.versionCode, clock.instant())
            publish(if (deferred) UpdatePhase.DEFERRED else UpdatePhase.AVAILABLE)
        } catch (failure: UpdateFailure) {
            settings.invalidateIndex(channel)
            publish(UpdatePhase.ERROR, failure.reason)
        }
    }

    private fun verifiedCachedRelease(channel: UpdateChannel, envelope: ByteArray): SignedRelease {
        val cached = index.verify(envelope, channel, checkedTime(channel))
        if (settings.watermark(channel) != cached.watermark()) fail(UpdateError.ROLLBACK)
        if (cached.signerSha256 != trustedSigner || apks.installed().signerDigest != trustedSigner) fail(UpdateError.INVALID_APK)
        return cached
    }

    private fun checkedTime(channel: UpdateChannel): Instant {
        val now = clock.instant()
        if (now.epochSecond < settings.checked(channel) - 300) fail(UpdateError.EXPIRED)
        return now
    }

    private fun isInstalled(pending: PendingInstall): Boolean = apks.installed().let {
        it.version.versionCode == pending.version && it.signerDigest == pending.signer
    }

    private suspend fun finishInstalled(pending: PendingInstall) {
        confirmation = null
        if (!isInstalled(pending)) {
            // Android can report success before this process can see the replacement. Recheck on startup.
            publish(UpdatePhase.INSTALLING)
            return
        }
        val healthy = try {
            validateStorage()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        latest = null
        notices.cancel()
        settings.finishInstall(healthy, pending.version)
        publish(if (healthy) UpdatePhase.INSTALLED else UpdatePhase.ERROR, if (healthy) null else UpdateError.STORAGE)
    }

    fun notificationsAllowed(): Boolean = notices.allowed()

    suspend fun refreshNotification() = exclusive { syncNotification() }

    private fun syncNotification() {
        val release = latest
        val now = clock.instant()
        val channel = settings.channel
        if (release == null || now >= release.expiresAt || settings.pending() != null ||
            settings.storageBlocked || settings.deferred(channel, release.info.version.versionCode, now)) {
            notices.cancel()
            return
        }
        val version = release.info.version.versionCode
        if (settings.noticeDue(channel, version, now) && notices.post(release, now)) {
            settings.recordNotice(channel, version)
        }
    }

    private fun schedule() {
        val manager = WorkManager.getInstance(context)
        if (!settings.automatic || !configured || settings.storageBlocked) {
            manager.cancelUniqueWork(WORK_NAME)
            return
        }
        val periodic = PeriodicWorkRequestBuilder<ResearchUpdateWorker>(24, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(24, TimeUnit.HOURS).build()
        manager.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, periodic)
    }

    private suspend fun exclusive(action: suspend () -> Unit) = withContext(Dispatchers.IO) {
        if (!operation.tryLock()) return@withContext
        try {
            initialize()
            action()
        } catch (cancelled: CancellationException) {
            if (state.value.phase == UpdatePhase.CHECKING) {
                notices.cancel()
                publish(UpdatePhase.CANCELLED)
            }
            if (state.value.phase in setOf(UpdatePhase.DOWNLOADING, UpdatePhase.VERIFYING, UpdatePhase.INSTALLING)) {
                publish(UpdatePhase.CANCELLED)
            }
            throw cancelled
        } catch (failure: UpdateFailure) {
            if (failure.reason in setOf(UpdateError.EXPIRED, UpdateError.ROLLBACK, UpdateError.INVALID_APK,
                    UpdateError.UNSUPPORTED_ANDROID, UpdateError.WRONG_CHANNEL, UpdateError.BAD_SIGNATURE,
                    UpdateError.BAD_INDEX, UpdateError.UNKNOWN_KEY)) {
                latest = null
                notices.cancel()
                settings.invalidateIndex(settings.channel)
            }
            if (latest == null) notices.cancel()
            publish(UpdatePhase.ERROR, failure.reason)
        } catch (_: IOException) {
            if (latest == null) notices.cancel()
            publish(UpdatePhase.ERROR, UpdateError.HTTP)
        } catch (_: Exception) {
            if (latest == null) notices.cancel()
            publish(UpdatePhase.ERROR, UpdateError.INSTALL_FAILED)
        } finally {
            operation.unlock()
        }
    }

    private fun publish(phase: UpdatePhase, error: UpdateError? = null) {
        val channel = settings.channel
        val lastCheck = settings.checked(channel).takeIf { it > 0 }?.let(Instant::ofEpochSecond)
        mutableState.value = UpdateState(apks.installed().version, channel, settings.automatic, settings.wifiOnly,
            phase, lastCheck, latest?.info, error = error, canOpenConfirmation = confirmation != null)
    }

    companion object { private const val WORK_NAME = "research-update-daily" }
}

class ResearchUpdateWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val owner = applicationContext as? UpdateEngineOwner ?: return Result.failure()
        owner.updateEngine.check(manual = false)
        return Result.success()
    }
}
