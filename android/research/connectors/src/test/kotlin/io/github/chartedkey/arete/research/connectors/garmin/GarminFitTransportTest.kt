package io.github.chartedkey.arete.research.connectors.garmin

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.security.cert.Certificate
import java.util.zip.GZIPOutputStream
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GarminFitTransportTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun negotiatesGarminZipAndCopiesBinaryWithoutChangingIt() = runBlocking {
        val binary = byteArrayOf(80, 75, 3, 4, -1, 0, -128)
        val server = Reply(200, binary, mapOf(
            "Content-Type" to "application/x-zip-compressed; charset=utf-8",
            "Content-Length" to binary.size.toString(),
            "ETag" to "\"synthetic\"",
        ))
        val result = fetch(server)
        assertEquals(200, result.status)
        assertEquals("\"synthetic\"", result.etag)
        assertEquals("application/zip, application/x-zip-compressed, application/octet-stream", server.accept)
        assertEquals("identity", server.wantsEncoding)
        assertEquals("\"previous\"", server.validator)
        assertEquals("GET", server.requestMethod)
        assertEquals(1, server.inputOpens)
        assertTrue(server.closed)
        assertArrayEquals(binary, result.file.readBytes())
        assertEquals(FitDownloadDiagnostic(FitDownloadStage.RECEIVED, 200, FitMediaType.LEGACY_ZIP,
            FitContentEncoding.IDENTITY, binary.size.toLong(), binary.size.toLong()), result.diagnostic)
    }

    @Test fun streamsGzipUsingWireLengthAndNeverChangesArchiveBytes() = runBlocking {
        val binary = ByteArray(1000) { (it % 32).toByte() }
        val gzip = compressed(binary)
        val result = fetch(Reply(200, gzip, mapOf("Content-Length" to gzip.size.toString(),
            "Content-Encoding" to "gzip", "Content-Type" to "application/zip")))
        assertArrayEquals(binary, result.file.readBytes())
        assertEquals(FitDownloadStage.RECEIVED, result.diagnostic.stage)
        assertEquals(FitContentEncoding.GZIP, result.diagnostic.encoding)
        assertEquals(gzip.size.toLong(), result.diagnostic.receivedBytes)
        assertEquals(gzip.size.toLong(), result.diagnostic.declaredBytes)
    }

    @Test fun acceptsUnknownLengthAndDiagnosesTruncatedTransfer() = runBlocking {
        val bytes = byteArrayOf(0, -1, 2)
        val chunked = fetch(Reply(200, bytes, mapOf("Transfer-Encoding" to "chunked")))
        assertArrayEquals(bytes, chunked.file.readBytes())
        assertNull(chunked.diagnostic.declaredBytes)
        assertEquals(3L, chunked.diagnostic.receivedBytes)
        val truncated = fetch(Reply(200, bytes, mapOf("Content-Length" to "5")))
        assertNull(truncated.status)
        assertEquals(FitDownloadStage.TRANSFER, truncated.diagnostic.stage)
        assertEquals(200, truncated.diagnostic.status)
        assertEquals(3L, truncated.diagnostic.receivedBytes)
        assertEquals(FitDownloadStage.TRANSFER, fetch(Reply(200)).diagnostic.stage)
    }

    @Test fun boundsEncodedAndDecodedBodiesAndRejectsUnsupportedEncoding() = runBlocking {
        val announced = Reply(200, byteArrayOf(1), mapOf("Content-Length" to "1001"))
        assertEquals(FitDownloadStage.SIZE_LIMIT, fetch(announced, limit = 1000).diagnostic.stage)
        assertEquals(0, announced.inputOpens)
        assertEquals(FitDownloadStage.SIZE_LIMIT, fetch(Reply(200, ByteArray(1001)), limit = 1000).diagnostic.stage)
        val gzip = compressed(ByteArray(1001))
        assertEquals(FitDownloadStage.SIZE_LIMIT, fetch(Reply(200, gzip,
            mapOf("Content-Encoding" to "gzip")), limit = 1000).diagnostic.stage)
        assertEquals(FitDownloadStage.CONTENT_ENCODING, fetch(Reply(200, gzip,
            mapOf("Content-Encoding" to "br"))).diagnostic.stage)
    }

    @Test fun reportsStatusWithoutFollowingRedirectsOpeningErrorBodyOrExposingHeaders() = runBlocking {
        val sensitive = "https://other.invalid/private?signature=synthetic-secret"
        val response = Reply(302, byteArrayOf(3), mapOf(
            "Location" to sensitive, "Content-Type" to sensitive, "Content-Encoding" to sensitive))
        val result = fetch(response)
        assertEquals(302, result.status)
        assertEquals(FitDownloadDiagnostic(FitDownloadStage.REDIRECT, 302, FitMediaType.OTHER,
            FitContentEncoding.OTHER, null, 0L), result.diagnostic)
        assertFalse(result.diagnostic.toString().contains(sensitive))
        assertFalse(response.instanceFollowRedirects)
        assertEquals(0, response.inputOpens)
        assertEquals(FitDownloadStage.UNCHANGED, fetch(Reply(304)).diagnostic.stage)
        assertEquals(FitDownloadStage.HTTP, fetch(Reply(403)).diagnostic.stage)
        assertEquals(429, fetch(Reply(429, headers = mapOf("Retry-After" to "60"))).status)
    }

    @Test fun distinguishesLocalWriteFailureFromWireFailure() = runBlocking {
        val directory = folder.newFolder()
        val result = fetch(Reply(200, byteArrayOf(1)), target = directory)
        assertEquals(FitDownloadStage.STORAGE, result.diagnostic.stage)
        assertEquals(200, result.diagnostic.status)
        val interrupted = fetch(Reply(200, failure = true))
        assertEquals(FitDownloadStage.TRANSFER, interrupted.diagnostic.stage)
        assertEquals(200, interrupted.diagnostic.status)
    }

    private data class Result(val status: Int?, val etag: String?, val file: File, val diagnostic: FitDownloadDiagnostic)

    private suspend fun fetch(reply: Reply, limit: Long = 1024, target: File = folder.newFile()): Result {
        var opens = 0
        val transport = GarminHttpsTransport { url ->
            assertEquals("https://personal.connectapi.garmin.com/download-service/files/activity/123", url.toString())
            assertEquals(1, ++opens)
            reply
        }
        var diagnostic: FitDownloadDiagnostic? = null
        val response = try {
            transport.download("/download-service/files/activity/123", "Bearer synthetic", target, limit, "\"previous\"") {
                diagnostic = it
            }
        } catch (_: IOException) {
            null
        }
        return Result(response?.status, response?.etag, target, checkNotNull(diagnostic))
    }

    private fun compressed(bytes: ByteArray): ByteArray = ByteArrayOutputStream().also { out ->
        GZIPOutputStream(out).use { it.write(bytes) }
    }.toByteArray()

    private class Reply(
        private val status: Int,
        private val bytes: ByteArray = byteArrayOf(),
        private val headers: Map<String, String> = emptyMap(),
        private val failure: Boolean = false,
    ) : HttpsURLConnection(URL("https://personal.connectapi.garmin.com")) {
        var inputOpens = 0
        var closed = false
        val accept: String? get() = getRequestProperty("Accept")
        val wantsEncoding: String? get() = getRequestProperty("Accept-Encoding")
        val validator: String? get() = getRequestProperty("If-None-Match")
        override fun getResponseCode() = status
        override fun getHeaderField(name: String): String? = headers[name]
        override fun getInputStream(): InputStream {
            inputOpens++
            if (failure) throw IOException("Synthetic network failure")
            return bytes.inputStream()
        }

        override fun connect() = Unit
        override fun disconnect() { closed = true }
        override fun usingProxy() = false
        override fun getCipherSuite() = "synthetic"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate>? = null
    }
}
