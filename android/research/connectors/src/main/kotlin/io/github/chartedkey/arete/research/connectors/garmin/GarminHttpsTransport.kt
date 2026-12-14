package io.github.chartedkey.arete.research.connectors.garmin

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.URL
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.zip.GZIPInputStream
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

private const val HOST = "personal.connectapi.garmin.com"
private const val TOKEN_LIMIT = 16 * 1024
private const val DATA_LIMIT = 1024 * 1024
private val ETAG_PATTERN = Regex("""(?:W/)?"[a-zA-Z0-9._:-]{1,128}"""")

enum class FitDownloadStage {
    REQUEST, HTTP, REDIRECT, CONTENT_ENCODING, TRANSFER, SIZE_LIMIT, STORAGE, RECEIVED,
    ARCHIVE, DECODER, COMPLETE, UNCHANGED, CANCELLED
}

enum class FitMediaType(val label: String) {
    ZIP("application/zip"), LEGACY_ZIP("application/x-zip-compressed"), BINARY("application/octet-stream"),
    FIT("application/fit"), JSON("application/json"), HTML("text/html"), TEXT("text/plain"), OTHER("другой")
}

enum class FitContentEncoding { IDENTITY, GZIP, OTHER }

data class FitDownloadDiagnostic(
    val stage: FitDownloadStage,
    val status: Int? = null,
    val mediaType: FitMediaType? = null,
    val encoding: FitContentEncoding? = null,
    val declaredBytes: Long? = null,
    val receivedBytes: Long? = null,
)

private const val FIT_ACCEPT = "application/zip, application/x-zip-compressed, application/octet-stream"

internal class GarminHttpsTransport(
    private val connect: (URL) -> HttpsURLConnection = { it.openConnection() as HttpsURLConnection },
) : GarminTransport {
    override suspend fun request(path: String, authorization: String, tokenExchange: Boolean): GarminResponse =
        open(path, authorization, tokenExchange, if (tokenExchange) "*/*" else "application/json", null) { connection ->
            val response = response(connection)
            if (response.status != 200) return@open response
            val limit = if (tokenExchange) TOKEN_LIMIT else DATA_LIMIT
            val output = ByteArrayOutputStream()
            connection.inputStream.use { transfer(it, limit.toLong(), output::write) }
            GarminResponse(response.status, output.toByteArray().decodeToString(throwOnInvalidSequence = true),
                response.retryAt, etag = response.etag)
        }

    override suspend fun download(path: String, authorization: String, target: File, maxBytes: Long, etag: String?,
                                  diagnostic: (FitDownloadDiagnostic) -> Unit) =
        open(path, authorization, false, FIT_ACCEPT, etag) { connection ->
            diagnostic(FitDownloadDiagnostic(FitDownloadStage.REQUEST))
            // Android may otherwise transparently unzip gzip and strip its wire headers.
            connection.setRequestProperty("Accept-Encoding", "identity")
            val response = response(connection)
            val encoding = when (connection.getHeaderField("Content-Encoding")?.trim()?.lowercase()) {
                null, "identity" -> FitContentEncoding.IDENTITY
                "gzip" -> FitContentEncoding.GZIP
                else -> FitContentEncoding.OTHER
            }
            val mediaType = connection.getHeaderField("Content-Type")?.substringBefore(';')?.trim()?.let { type ->
                FitMediaType.entries.firstOrNull { it.label.equals(type, ignoreCase = true) } ?: FitMediaType.OTHER
            }
            val length = connection.getHeaderField("Content-Length")?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
            var wireBytes = 0L
            fun report(stage: FitDownloadStage) = diagnostic(FitDownloadDiagnostic(
                stage, response.status, mediaType, encoding, length, wireBytes))
            when (response.status) {
                304 -> { report(FitDownloadStage.UNCHANGED); return@open response }
                in 300..399 -> { report(FitDownloadStage.REDIRECT); return@open response }
                200 -> Unit
                else -> { report(FitDownloadStage.HTTP); return@open response }
            }
            if (encoding == FitContentEncoding.OTHER) {
                report(FitDownloadStage.CONTENT_ENCODING)
                return@open GarminResponse(413)
            }
            try {
                if (length != null && length > maxBytes) throw BodyLimit()
                connection.inputStream.use { raw ->
                    val counted = object : FilterInputStream(raw) {
                        private fun add(count: Int) {
                            if (count <= 0) return
                            wireBytes += count
                            if (wireBytes > maxBytes) throw BodyLimit()
                        }

                        override fun read(): Int = super.read().also { if (it >= 0) add(1) }

                        override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                            super.read(bytes, offset, length).also(::add)
                    }
                    val decoded = if (encoding == FitContentEncoding.GZIP) GZIPInputStream(counted) else counted
                    decoded.use { input ->
                        val output = writeDownload { FileOutputStream(target) }
                        try {
                            val copied = transfer(input, maxBytes) { bytes, offset, size ->
                                writeDownload { output.write(bytes, offset, size) }
                            }
                            if (copied == 0L || (length != null && length != wireBytes)) {
                                throw IOException("Empty or incomplete FIT response")
                            }
                            writeDownload { output.fd.sync() }
                        } finally {
                            writeDownload { output.close() }
                        }
                    }
                }
                report(FitDownloadStage.RECEIVED)
                response
            } catch (_: BodyLimit) {
                report(FitDownloadStage.SIZE_LIMIT)
                GarminResponse(413)
            } catch (_: DownloadWriteFailure) {
                report(FitDownloadStage.STORAGE)
                GarminResponse(0)
            } catch (failure: IOException) {
                report(FitDownloadStage.TRANSFER)
                throw failure
            }
        }

    private fun <T> writeDownload(write: () -> T): T = try {
        write()
    } catch (_: IOException) {
        throw DownloadWriteFailure()
    }

    private class DownloadWriteFailure : RuntimeException()

    private fun response(connection: HttpsURLConnection): GarminResponse {
        val status = connection.responseCode
        val retry = connection.getHeaderField("Retry-After")?.trim()?.let { header ->
            header.toLongOrNull()?.takeIf { it >= 0 }?.let { runCatching { Instant.now().plusSeconds(it) }.getOrNull() }
                ?: runCatching { ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant() }.getOrNull()
        }
        val validator = connection.getHeaderField("ETag")?.takeIf { it.matches(ETAG_PATTERN) }
        return GarminResponse(status, retryAt = retry, etag = validator)
    }

    private suspend fun open(path: String, authorization: String, tokenExchange: Boolean, accepts: String, etag: String?,
                             read: (HttpsURLConnection) -> GarminResponse): GarminResponse = runInterruptible(Dispatchers.IO) {
        require(path.startsWith('/') && !path.startsWith("//") && (path == TOKEN_PATH) == tokenExchange)
        val connection = connect(URI("https://$HOST$path").toURL())
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 8000
            connection.readTimeout = 8000
            connection.requestMethod = if (tokenExchange) "POST" else "GET"
            connection.setRequestProperty("Authorization", authorization)
            connection.setRequestProperty("Accept", accepts)
            etag?.let { connection.setRequestProperty("If-None-Match", it) }
            if (tokenExchange) {
                connection.setFixedLengthStreamingMode(0)
                connection.doOutput = true
                connection.outputStream.close()
            }
            read(connection)
        } catch (_: BodyLimit) {
            GarminResponse(413)
        } finally {
            connection.disconnect()
        }
    }

    private fun transfer(input: InputStream, limit: Long, write: (ByteArray, Int, Int) -> Unit): Long {
        val buffer = ByteArray(8192)
        var size = 0L
        while (true) {
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
            val count = input.read(buffer)
            if (count < 0) return size
            size += count
            if (size > limit) throw BodyLimit()
            write(buffer, 0, count)
        }
    }

    private class BodyLimit : RuntimeException()
}
