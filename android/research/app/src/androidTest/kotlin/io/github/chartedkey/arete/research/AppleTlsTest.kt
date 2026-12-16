package io.github.chartedkey.arete.research

import android.security.keystore.KeyProperties
import java.net.Inet4Address
import java.net.InetAddress
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.util.UUID
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class AppleTlsTest {
    @Test fun androidKeystoreHandshakeWithLocalTrust() {
        val alias = "fixture-" + UUID.randomUUID()
        val ip = InetAddress.getByName("127.0.0.1") as Inet4Address
        try {
            val pair = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                initialize(appleKeySpec(alias))
            }.generateKeyPair()
            val chain = AppleIdentity.issue(ip, pair.public)
            val roots = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null)
                setCertificateEntry("test", chain[1])
            }
            val client = SSLContext.getInstance("TLS").apply {
                init(null, TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                    init(roots)
                }.trustManagers, null)
            }
            val server = AppleIdentity.context(chain, pair.private).serverSocketFactory.createServerSocket(0, 1, ip)
            server.use {
                it.soTimeout = 10000
                val worker = thread(isDaemon = true) {
                    runCatching {
                        server.accept().use { peer ->
                            peer.soTimeout = 10000
                            AppleHttp.serve(peer.getInputStream(), peer.getOutputStream(), byteArrayOf()) { error("No POST") }
                        }
                    }
                }
                (client.socketFactory.createSocket(ip, it.localPort) as SSLSocket).use { peer ->
                    peer.soTimeout = 10000
                    peer.sslParameters = peer.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                    peer.outputStream.write("GET /check HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                    assertEquals("HTTP/1.1 200 OK", peer.inputStream.bufferedReader().readLine())
                }
                worker.join(10000)
            }
        } finally {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
        }
    }
}
