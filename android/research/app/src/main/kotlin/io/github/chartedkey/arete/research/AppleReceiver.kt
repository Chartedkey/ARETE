package io.github.chartedkey.arete.research

import android.app.*
import android.content.Context
import android.content.Intent
import android.net.*
import android.os.IBinder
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
    private val alias = "arete.apple.https"
    val active get() = settings.contains("hash")
    val url get() = settings.getString("url", null)
    val groups get() = AppleGroup.entries.filter { settings.getBoolean(it.name, false) }.toSet()
    private fun bytes(name: String) = Base64.getUrlDecoder().decode(checkNotNull(settings.getString(name, null)))
    val root get() = bytes("root")
    val hash get() = bytes("hash")
    private fun keys() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    fun revoke() {
        check(settings.edit().clear().commit())
        keys().deleteEntry(alias)
    }

    fun pair(home: HomeLink, allowed: Set<AppleGroup>): String {
        require(allowed.isNotEmpty())
        revoke()
        val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
        generator.initialize(appleKeySpec(alias))
        val chain = AppleIdentity.issue(home.address, generator.generateKeyPair().public)
        val token = ByteArray(24).also { SecureRandom().nextBytes(it) }.b64()
        val edit = settings.edit().putString("hash", sha256().digest(token.toByteArray()).b64())
            .putString("url", home.url).putString("root", chain[1].encoded.b64()).putString("leaf", chain[0].encoded.b64())
        for (group in allowed) edit.putBoolean(group.name, true)
        check(edit.commit())
        return token
    }

    fun tls() = AppleIdentity.context(arrayOf(AppleIdentity.decode(bytes("leaf")), AppleIdentity.decode(root)),
        keys().getKey(alias, null) as PrivateKey)
}

internal data class ReceiverState(val active: Boolean = false, val text: String = "Приём остановлен")
private const val STOP = "arete.apple.stop"

class AppleReceiver : Service() {
    companion object {
        internal val state = MutableStateFlow(ReceiverState())
    }

    @Volatile private var running = false
    @Volatile private var server: SSLServerSocket? = null
    @Volatile private var client: Socket? = null
    private val deadline = Executors.newSingleThreadScheduledExecutor()
    private val manager by lazy { getSystemService(ConnectivityManager::class.java) }
    private var callback: ConnectivityManager.NetworkCallback? = null

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            stop("Приём остановлен")
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY
        val home = homeLink()
        val pairing = ApplePairing(this)
        if (home == null || home.network.networkHandle != intent?.getLongExtra("network", 0) || home.url != pairing.url) {
            stop("Проверьте домашний Wi-Fi и адрес")
            return START_NOT_STICKY
        }
        try {
            val channel = "apple-home"
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(channel, "Apple Health дома", NotificationManager.IMPORTANCE_LOW))
            val action = PendingIntent.getService(this, 0, Intent(this, AppleReceiver::class.java).setAction(STOP),
                PendingIntent.FLAG_IMMUTABLE)
            val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            startForeground(8743, Notification.Builder(this, channel).setSmallIcon(R.drawable.research_launcher)
                .setContentTitle("ARETE · приём Apple Health").setContentText("Домашний Wi-Fi · HTTPS")
                .setContentIntent(open).setOngoing(true)
                .addAction(Notification.Action.Builder(null, "Остановить", action).build()).build())
            running = true
            state.value = ReceiverState(true, "Запуск HTTPS…")
            val watch = object : ConnectivityManager.NetworkCallback() {
                override fun onLost(network: Network) {
                    if (network == home.network) stop("Wi-Fi отключён. Дома включите приём снова.")
                }
                override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                    if (network == home.network && properties.linkAddresses.none { it.address == home.address })
                        stop("Изменился адрес Wi-Fi. Проверьте подключение.")
                }
            }
            manager.registerNetworkCallback(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), watch)
            callback = watch
            Thread({ listen(home, pairing) }, "arete-home").start()
        } catch (_: Exception) { stop("Android не разрешил запуск приёма") }
        return START_NOT_STICKY
    }

    private fun listen(home: HomeLink, pairing: ApplePairing) {
        try {
            val expected = pairing.hash
            val allowed = pairing.groups
            val app = application as ResearchApplication
            fun valid() = running && home == homeLink() && pairing.active && expected.contentEquals(pairing.hash)
            (pairing.tls().serverSocketFactory.createServerSocket() as SSLServerSocket).use { socket ->
                server = socket
                check(valid())
                socket.enabledProtocols = socket.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
                socket.bind(InetSocketAddress(home.address, HOME_PORT), 4)
                socket.soTimeout = 15000
                status("Приём включён · ожидание iPhone")
                while (valid()) {
                    val peer = try { socket.accept() as SSLSocket } catch (_: SocketTimeoutException) { continue }
                    client = peer
                    peer.use clientUse@ {
                        if (!home.accepts(peer.inetAddress) || !valid()) return@clientUse
                        val timer = deadline.schedule({ runCatching { peer.close() } }, 60, TimeUnit.SECONDS)
                        try {
                            peer.soTimeout = 12000
                            peer.startHandshake()
                            var result = "HTTPS доступен · ожидание пакета"
                            val code = AppleHttp.serve(peer.inputStream, peer.outputStream, expected) { body ->
                                check(valid())
                                status("Получение и проверка JSON…")
                                val receipt = runBlocking {
                                    app.updateEngine.coordinatedWrite {
                                        app.apple.ingest(body, allowed, false, valid = ::valid)
                                    }
                                }
                                result = if (receipt.parts.isEmpty()) "Нет разрешённых записей. " + receipt.summary
                                    else "Сохранено · " + receipt.summary
                            }
                            status(when (code) {
                                200 -> result
                                401 -> "Ключ не подошёл · проверьте Authorization"
                                503 -> "Хранилище занято · повторите позже"
                                else -> "Запрос отклонён · HTTP $code · проверьте JSON v2"
                            })
                        } catch (_: Exception) { status("Связь прервана · проверьте доверие сертификату и журнал iPhone") }
                        finally { timer.cancel(false) }
                    }
                    client = null
                }
            }
        } catch (_: Exception) {
            if (running) stop("Приём недоступен. Проверьте Wi-Fi, адрес и срок сертификата.")
        } finally {
            if (running) stop("Приём остановлен · подключитесь к домашней сети")
        }
    }

    @Synchronized private fun status(text: String) {
        if (running) state.value = ReceiverState(true, text)
    }

    @Synchronized private fun stop(reason: String) {
        running = false
        state.value = ReceiverState(false, reason)
        runCatching { server?.close() }
        runCatching { client?.close() }
        stopSelf()
    }

    override fun onDestroy() {
        if (running) stop("Приём остановлен")
        callback?.let { runCatching { manager.unregisterNetworkCallback(it) } }
        deadline.shutdownNow()
        super.onDestroy()
    }
}
