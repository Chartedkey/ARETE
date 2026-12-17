package io.github.chartedkey.arete.research

import android.app.*
import android.content.Context
import android.content.Intent
import android.net.*
import android.os.IBinder
import android.os.Build
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import javax.jmdns.JmDNS
import java.util.concurrent.Semaphore
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.net.*
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking

internal data class HomeLink(val network: Network, val address: Inet4Address, val prefix: Int) {
    val http get() = "http://${address.hostAddress}:$HOME_PORT"
    val url get() = "https://${address.hostAddress}:$HOME_PORT"
    fun accepts(peer: InetAddress) = peer is Inet4Address && peer.isSiteLocalAddress &&
        ((java.nio.ByteBuffer.wrap(address.address).int xor java.nio.ByteBuffer.wrap(peer.address).int) ushr (32 - prefix)) == 0
}

@Suppress("DEPRECATION")
internal fun Context.homeLink(): HomeLink? {
    val manager = getSystemService(ConnectivityManager::class.java)
    return manager.allNetworks.mapNotNull { network ->
        val caps = manager.getNetworkCapabilities(network) ?: return@mapNotNull null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return@mapNotNull null
        val props = manager.getLinkProperties(network) ?: return@mapNotNull null
        val link = props.linkAddresses.singleOrNull {
            it.address is Inet4Address && it.address.isSiteLocalAddress && it.prefixLength in 8..30
        } ?: return@mapNotNull null
        HomeLink(network, link.address as Inet4Address, link.prefixLength)
    }.singleOrNull()
}

internal fun appleKeySpec(alias: String) = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512).build()

internal class ApplePairing(context: Context) {
    private val settings = context.getSharedPreferences("apple.home", Context.MODE_PRIVATE)
    private val alias get() = settings.getString("alias", null) ?: "arete.apple.https"
    val simple get() = settings.getBoolean("http", false)
    val active get() = settings.contains("hash")
    val url get() = settings.getString("url", null)
    val groups get() = AppleGroup.entries.filter { settings.getBoolean(it.name, false) }.toSet()
    private fun bytes(name: String) = Base64.getUrlDecoder().decode(checkNotNull(settings.getString(name, null)))
    val root get() = bytes("root")
    val hash get() = bytes("hash")
    private fun keys() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    fun revoke() {
        val old = alias
        check(settings.edit().clear().commit())
        keys().deleteEntry(old)
    }

    fun pair(home: HomeLink, allowed: Set<AppleGroup>, http: Boolean): String {
        require(allowed.isNotEmpty())
        val old = alias.takeIf { active && !simple }
        val edit = settings.edit().clear()
        if (http) edit.putBoolean("http", true).putString("url", SIMPLE_URL)
        else {
            val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
            // Keep the previous certificate usable until replacement succeeds.
            val next = "arete.apple.https." + java.util.UUID.randomUUID()
            try {
                generator.initialize(appleKeySpec(next))
                val chain = AppleIdentity.issue(home.address, generator.generateKeyPair().public)
                edit.putString("alias", next).putString("url", home.url)
                    .putString("root", chain[1].encoded.b64()).putString("leaf", chain[0].encoded.b64())
            } catch (failure: Exception) {
                runCatching { keys().deleteEntry(next) }
                throw failure
            }
        }
        val token = ByteArray(24).also { SecureRandom().nextBytes(it) }.b64()
        edit.putString("hash", sha256().digest(token.toByteArray()).b64())
        for (group in allowed) edit.putBoolean(group.name, true)
        check(edit.commit())
        if (old != null) runCatching { keys().deleteEntry(old) }
        return token
    }

    fun tls() = AppleIdentity.context(arrayOf(AppleIdentity.decode(bytes("leaf")), AppleIdentity.decode(root)),
        keys().getKey(alias, null) as PrivateKey)
}

/** Only while the user explicitly runs the optional foreground home watcher. No coordinates. */
@Suppress("DEPRECATION")
internal fun Context.homeAccessPoint(): String? = runCatching {
    accessPointKey(applicationContext.getSystemService(WifiManager::class.java).connectionInfo?.bssid)
}.getOrNull()

internal data class ReceiverState(
    val active: Boolean = false, val text: String = "Приём остановлен",
    val address: String? = null, val local: String? = null, val automatic: Boolean = false,
    val attempts: Map<AppleFeed, String> = emptyMap(),
)

private const val STOP = "arete.apple.stop"
private const val NOTIFICATION = 8743

class AppleReceiver : Service() {
    companion object {
        internal val state = MutableStateFlow(ReceiverState())
    }

    @Volatile private var running = false
    @Volatile private var server: ServerSocket? = null
    @Volatile private var client: Socket? = null
    @Volatile private var listening: HomeLink? = null
    private val changed = Semaphore(0)
    private val deadline = Executors.newSingleThreadScheduledExecutor()
    private val manager by lazy { getSystemService(ConnectivityManager::class.java) }
    private var callback: ConnectivityManager.NetworkCallback? = null
    private val channel = "apple-home"

    private fun notification(text: String): Notification {
        val action = PendingIntent.getService(this, 0, Intent(this, AppleReceiver::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, channel).setSmallIcon(R.drawable.research_launcher)
            .setContentTitle("ARETE · Apple Health").setContentText(text)
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "Остановить", action).build()).build()
    }

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            stop("Приём остановлен")
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY
        val home = homeLink()
        val pairing = ApplePairing(this)
        val target = intent?.getStringExtra("home")
        if (home == null || home.network.networkHandle != intent?.getLongExtra("network", 0) ||
            !pairing.active || (!pairing.simple && home.url != pairing.url) ||
            (target != null && !sameHome(target, homeAccessPoint()))) {
            stop("Проверьте домашнюю сеть, адрес и доступ к Wi-Fi")
            return START_NOT_STICKY
        }
        try {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(channel, "Apple Health дома", NotificationManager.IMPORTANCE_LOW))
            val notice = notification("Подключение к домашней сети")
            if (Build.VERSION.SDK_INT >= 29) {
                val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                    (if (target != null) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)
                startForeground(NOTIFICATION, notice, type)
            } else startForeground(NOTIFICATION, notice)
            running = true
            state.value = ReceiverState(true, "Запуск приёма…", automatic = target != null)
            val watch = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { changed.release() }
                override fun onLost(network: Network) {
                    if (network == listening?.network) disconnect()
                    changed.release()
                }
                override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                    val link = listening
                    if (link?.network == network && properties.linkAddresses.none { it.address == link.address }) disconnect()
                    changed.release()
                }
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                    if (target != null && listening?.network == network && !sameHome(target, homeAccessPoint())) disconnect()
                    changed.release()
                }
            }
            manager.registerNetworkCallback(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), watch)
            callback = watch
            Thread({ monitor(home, pairing, target) }, "arete-home").start()
        } catch (_: Exception) { stop("Android не разрешил запуск. Попробуйте без автовозврата.") }
        return START_NOT_STICKY
    }

    private fun monitor(initial: HomeLink, pairing: ApplePairing, target: String?) {
        fun current(): HomeLink? {
            val link = homeLink() ?: return null
            if (target == null && link != initial) return null
            if (target != null && !sameHome(target, homeAccessPoint())) return null
            if (!pairing.simple && link.url != pairing.url) return null
            return link
        }
        try {
            val expected = pairing.hash
            while (running) {
                changed.drainPermits()
                val home = current()
                if (home == null) {
                    if (target == null) break
                    networkStatus("Ожидание домашней точки Wi-Fi · приём приостановлен", null, null)
                    changed.tryAcquire(30, TimeUnit.SECONDS)
                    continue
                }
                listening = home
                try {
                    listen(home, pairing, expected) {
                        running && current() == home && pairing.active && expected.contentEquals(pairing.hash)
                    }
                } finally {
                    listening = null
                    disconnect()
                    server = null
                }
                if (target == null) break
                changed.tryAcquire(2, TimeUnit.SECONDS)
            }
        } catch (_: Exception) {
            if (running) stop("Приём недоступен. Проверьте Wi-Fi, адрес и настройки подключения.")
        } finally {
            if (running) stop("Сеть изменилась · включите приём дома")
        }
    }

    private fun listen(home: HomeLink, pairing: ApplePairing, expected: ByteArray, valid: () -> Boolean) {
        val allowed = pairing.groups
        val plain = pairing.simple
        val mode = if (plain) "HTTP" else "HTTPS"
        val base = if (plain) home.http else home.url
        val socket = if (plain) ServerSocket() else pairing.tls().serverSocketFactory.createServerSocket()
        socket.use {
            server = socket
            if (!valid()) return
            if (socket is SSLServerSocket) {
                socket.enabledProtocols = socket.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
            }
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(home.address, HOME_PORT), 4)
            socket.soTimeout = 10000
            val wifi = applicationContext.getSystemService(WifiManager::class.java)
            val lock = if (plain) wifi.createMulticastLock("ARETE:Home") else null
            var dns: JmDNS? = null
            try {
                networkStatus("Приём включён · $mode", base, null)
                if (plain) dns = runCatching {
                    lock?.acquire()
                    JmDNS.create(home.address, "arete")
                }.getOrNull()
                while (valid() && !socket.isClosed) {
                    val local = dns?.hostName?.removeSuffix(".")?.takeIf {
                        it.matches(Regex("[A-Za-z0-9-]+\\.local"))
                    }?.let { "http://$it:$HOME_PORT" }
                    if (local != state.value.local) networkStatus("Приём включён · $mode", base, local)
                    val peer = try { socket.accept() } catch (_: SocketTimeoutException) { continue }
                    catch (e: SocketException) { if (socket.isClosed) break else throw e }
                    client = peer
                    peer.use {
                        if (home.accepts(peer.inetAddress) && valid()) receive(peer, expected, allowed, valid)
                    }
                    client = null
                }
            } finally {
                runCatching { dns?.close() }
                if (lock?.isHeld == true) lock.release()
            }
        }
    }

    private fun receive(peer: Socket, expected: ByteArray, groups: Set<AppleGroup>, valid: () -> Boolean) {
        val app = application as ResearchApplication
        val timer = deadline.schedule({ runCatching { peer.close() } }, 180, TimeUnit.SECONDS)
        var route: AppleFeed? = null
        try {
            peer.soTimeout = 12000
            if (peer is SSLSocket) peer.startHandshake()
            var result = "Связь проверена · ожидание пакета"
            var reason: String? = null
            val code = AppleHttp.serve(peer.getInputStream(), peer.getOutputStream(), expected, { route = it }) { body ->
                check(valid())
                status("Получение и проверка JSON…", route)
                val receipt = try {
                    runBlocking {
                        app.updateEngine.coordinatedWrite {
                            app.apple.ingestWithProgress(body, groups, false, route = route,
                                progress = { status(it, route) }) { !peer.isClosed && valid() }
                        }
                    }
                } catch (e: AppleInput) {
                    reason = e.reason
                    throw e
                } catch (_: android.database.sqlite.SQLiteException) {
                    reason = "Ошибка записи · проверьте свободное место"
                    throw AppleStorageFailure()
                }
                result = when {
                    receipt.parts.isEmpty() -> "Нет выбранных записей."
                    receipt.partial -> "Пакет сохранён частично."
                    else -> "Пакет сохранён."
                } + "\n" + receipt.summary
            }
            status(when (code) {
                200 -> result
                401 -> "Проверьте ключ Authorization"
                408 -> "Пауза при получении · повторите отправку"
                413 -> "HTTP 413 · " + (reason ?: "Пакет больше 96 МиБ") + " · отправьте по дням"
                415 -> "HTTP 415 · нужен JSON v2 без сжатия или gzip"
                503 -> reason ?: "Хранилище недоступно · повторите позже"
                else -> "HTTP $code · " + (reason ?: "Проверьте адрес и параметры запроса")
            }, route)
        } catch (_: Exception) { status("Связь прервана · проверьте журнал iPhone", route) }
        finally { timer.cancel(false) }
    }

    @Synchronized private fun status(text: String, route: AppleFeed?) {
        if (!running) return
        val old = state.value
        val attempts = if (route == null) old.attempts else old.attempts + (route to text)
        state.value = old.copy(text = text, attempts = attempts)
    }

    @Synchronized private fun networkStatus(text: String, address: String?, local: String?) {
        if (!running) return
        state.value = state.value.copy(text = text, address = address, local = local)
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(text)) }
    }

    private fun disconnect() {
        runCatching { server?.close() }
        runCatching { client?.close() }
        client = null
    }

    @Synchronized private fun stop(reason: String) {
        running = false
        state.value = ReceiverState(false, reason)
        changed.release()
        disconnect()
        stopSelf()
    }

    override fun onDestroy() {
        if (running) stop("Приём остановлен")
        callback?.let { runCatching { manager.unregisterNetworkCallback(it) } }
        deadline.shutdownNow()
        super.onDestroy()
    }
}
