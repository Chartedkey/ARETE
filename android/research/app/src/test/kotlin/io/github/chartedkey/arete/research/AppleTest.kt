package io.github.chartedkey.arete.research

import java.io.*
import java.net.*
import java.security.*
import java.time.LocalDate
import java.util.zip.*
import javax.net.ssl.*
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class AppleTest {
    private val json = """{"data":{"metrics":[{"data":[{"date":"2025-04-02 09:00:00 +0200","qty":0.25,
        "source":"Demo"}],"units":"count","name":"step_count"}],"workouts":[
        {"name":"Walk","id":"demo","source":{"name":"Simulator"},"duration":120,
        "start":"2025-04-02 23:59:00 +0200","end":"2025-04-03 00:01:00 +0200",
        "route":[{"stub":"discard"}],"heartRateData":[{"Avg":123}]}]}}""".trimIndent()

    private fun archive(count: Int) = ByteArrayOutputStream().apply {
        ZipOutputStream(this).use { out ->
            repeat(count) {
                out.putNextEntry(ZipEntry("data$it.json"))
                out.write(json.toByteArray())
                out.closeEntry()
            }
        }
    }.toByteArray()

    @Test fun formatsAndBounds() {
        fun parse(input: InputStream) = buildList {
            AppleExport { _, _, _, row -> add(row) }.read(input, true)
        }
        val rows = parse(json.byteInputStream())
        assertEquals(2, rows.size)
        assertEquals(0.25, rows[0].amount, 0.0)
        assertFalse(rows.toString().contains("discard"))
        assertEquals(rows, parse(archive(1).inputStream()))
        assertThrows(IllegalArgumentException::class.java) { parse(archive(2).inputStream()) }
        assertThrows(Exception::class.java) { parse(archive(1).dropLast(14).toByteArray().inputStream()) }
        assertThrows(IllegalArgumentException::class.java) { parse(LimitedInput(json.byteInputStream(), 64)) }
        assertThrows(Exception::class.java) { parse(json.dropLast(1).byteInputStream()) }
        assertThrows(Exception::class.java) { parse(json.replace("04-02", "04-31").byteInputStream()) }
        assertThrows(Exception::class.java) { parse("""{"data":{"other":[]}}""".byteInputStream()) }
    }

    @Test fun authBeforeBodyAndReplyAfterCommit() {
        val token = "test-only"
        val hash = sha256().digest(token.toByteArray())
        var attempts = 0
        fun test(headers: String, body: String = json, commit: Boolean = true): Int {
            val wire = "POST /apple HTTP/1.1\r\nContent-Type: application/json\r\n$headers\r\n\r\n$body"
            val out = ByteArrayOutputStream()
            return AppleHttp.serve(wire.byteInputStream(), out, hash) {
                assertEquals(0, out.size())
                assertEquals(json, it.reader().readText())
                attempts++
                check(commit)
            }.also { assertFalse(out.toString().contains(token)) }
        }
        val auth = "Authorization: Bearer $token\r\n"
        val size = "Content-Length: ${json.toByteArray().size}"
        assertEquals(401, test(size))
        assertEquals(401, test("Authorization: Bearer old\r\n$size"))
        assertEquals(413, test(auth + "Content-Length: 999999999"))
        assertEquals(400, test(auth + "Transfer-Encoding: chunked\r\n$size"))
        assertEquals(400, test(auth + auth + size))
        assertEquals(400, test(auth + size, json.dropLast(1)))
        assertEquals(0, attempts)
        assertEquals(503, test(auth + size, commit = false))
        assertEquals(200, test(auth + size))
        assertEquals(200, test(auth + "Transfer-Encoding: chunked", "${json.length.toString(16)}\r\n$json\r\n0\r\n\r\n"))
        assertEquals(3, attempts)
    }

    @Test fun tlsChainAndIpVerification() {
        val ip = InetAddress.getByName("127.0.0.1") as Inet4Address
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val chain = AppleIdentity.issue(ip, pair.public)
        val trust = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            setCertificateEntry("home", chain.last())
        }
        val client = SSLContext.getInstance("TLS").apply {
            init(null, TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }.trustManagers, null)
        }
        val server = AppleIdentity.context(chain, pair.private).serverSocketFactory.createServerSocket(0, 1, ip)
        server.use {
            it.soTimeout = 5000
            val worker = thread(isDaemon = true) {
                server.accept().use { peer -> peer.outputStream.write(77) }
            }
            (client.socketFactory.createSocket(ip, it.localPort) as SSLSocket).use { peer ->
                peer.soTimeout = 5000
                peer.sslParameters = peer.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                assertEquals(77, peer.inputStream.read())
            }
            worker.join(5000)
        }
    }

    @Test fun dailyGoogleWindowsIncludeYesterdayOnceAndRotateHistory() {
        val today = LocalDate.of(2025, 4, 10)
        var schedule = SyncCalendar(today.minusDays(4))
        assertEquals(SyncRange(today.minusDays(1), today), schedule.fresh(today, true))
        schedule = schedule.afterFresh(today, true)
        assertEquals(SyncRange(today, today), schedule.fresh(today, true))
        val history = checkNotNull(schedule.older(today, true))
        assertEquals(SyncRange(today.minusDays(4), today.minusDays(2)), history)
        schedule = schedule.afterOlder(history, today)
        assertNull(schedule.older(today, true))
        val review = checkNotNull(schedule.older(today.plusDays(1), true))
        assertEquals(review.first, review.last)
    }
}
