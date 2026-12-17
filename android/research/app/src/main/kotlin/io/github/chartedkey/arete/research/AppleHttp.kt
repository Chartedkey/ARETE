package io.github.chartedkey.arete.research

import java.io.*
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

internal const val HOME_PORT = 8743
internal const val HOME_PATH = "/apple"

/** Single request per connection. Never reflect headers, exceptions or user data. */
internal object AppleHttp {
    private fun InputStream.line(limit: Int): String = buildString {
        while (true) {
            val ch = read()
            if (ch == 13) { require(read() == 10); break }
            require(ch in 32..126 && length < limit)
            append(ch.toChar())
        }
    }

    private class Body(val source: InputStream, length: Int?) : InputStream() {
        private val chunked = length == null
        private var remaining = length ?: 0
        private var done = false
        private var total = 0
        private var chunks = 0
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one) < 0) -1 else one[0].toInt() and 255
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (done) return -1
            if (remaining == 0 && chunked) {
                if (chunks > 0) require(source.line(0).isEmpty())
                require(++chunks <= 65536)
                remaining = source.line(12).toInt(16)
                require(remaining >= 0)
                if (remaining > MAX_EXPORT - total) throw AppleLimit("Размер запроса")
                if (remaining == 0) require(source.line(0).isEmpty())
            }
            if (remaining == 0) { done = true; return -1 }
            val n = source.read(b, off, minOf(len, remaining))
            require(n > 0)
            total += n
            remaining -= n
            return n
        }
    }

    fun serve(input: InputStream, output: OutputStream, secretHash: ByteArray, route: (AppleFeed?) -> Unit = {},
              save: (InputStream) -> Unit): Int {
        fun reply(status: String): Int {
            val body = if (status == "200 OK") """{"ok":true}""" else """{"ok":false}"""
            output.write(("HTTP/1.1 $status\r\nConnection: close\r\nContent-Type: application/json\r\n" +
                "Cache-Control: no-store\r\nContent-Length: ${body.length}\r\n\r\n$body").toByteArray())
            output.flush()
            return status.take(3).toInt()
        }
        val source = input.buffered()
        val status = try {
            val path = source.line(512)
            if (path == "GET /check HTTP/1.1") return reply("200 OK")
            val feed = AppleFeed.entries.find { path == "POST $HOME_PATH/${it.path} HTTP/1.1" }
            if (path != "POST $HOME_PATH HTTP/1.1" && feed == null) return reply("404 Not Found")
            val headers = mutableMapOf<String, String>()
            var left = 16384
            while (true) {
                val pair = source.line(minOf(left, 4096))
                if (pair.isEmpty()) break
                left -= pair.length + 2
                require(':' in pair && headers.size < 64)
                val name = pair.substringBefore(':').lowercase()
                require(name.matches(Regex("[a-z0-9_-]+")))
                require(headers.put(name, pair.substringAfter(':').trim()) == null)
            }
            val auth = headers["authorization"].orEmpty()
            if (!auth.startsWith("Bearer ") || !MessageDigest.isEqual(secretHash,
                    sha256().digest(auth.removePrefix("Bearer ").toByteArray()))) return reply("401 Unauthorized")
            route(feed)
            val type = headers["content-type"]?.substringBefore(';')?.trim()
            if (!"application/json".equals(type, true)) return reply("415 Unsupported Media Type")
            val length = headers["content-length"]?.toInt()
            val encoding = headers["transfer-encoding"]
            require(if (length == null) "chunked".equals(encoding, true) else encoding == null && length > 0)
            if (length != null && length > MAX_EXPORT) return reply("413 Content Too Large")
            val stream = Body(source, length)
            if (headers["expect"].equals("100-continue", true)) {
                output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray())
                output.flush()
            }
            val json = when (headers["content-encoding"]?.lowercase()) {
                null, "identity" -> stream
                "gzip" -> GZIPInputStream(stream)
                else -> return reply("415 Unsupported Media Type")
            }
            save(json)
            "200 OK"
        } catch (_: AppleLimit) {
            "413 Content Too Large"
        } catch (_: java.net.SocketTimeoutException) {
            "408 Request Timeout"
        } catch (_: AppleStorageFailure) {
            "503 Service Unavailable"
        } catch (_: IllegalStateException) {
            "503 Service Unavailable"
        } catch (_: Exception) {
            "400 Bad Request"
        }
        return reply(status)
    }
}
