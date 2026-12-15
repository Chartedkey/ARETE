package io.github.chartedkey.arete.research.connectors.coros

import java.io.IOException
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

private const val MAX_INVALID_CONNECTIONS = 8
private const val READ_TIMEOUT_MS = 3_000L
private val headerName = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")

/** Accept a single validated browser response within the original PKCE lifetime. */
internal class CorosLoopback(private val now: () -> Long) {
    private val redirect = URI(CALLBACK)
    private val address = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    suspend fun receive(pending: Pending, openBrowser: suspend () -> Unit): String {
        val remaining = pending.expires - now()
        expect(remaining in 1..600, CorosProblem.CALLBACK_TIMEOUT)
        try {
            return withTimeoutOrNull(remaining * 1000) {
                ServerSocketChannel.open().use { listener ->
                    listener.configureBlocking(false)
                    listener.socket().reuseAddress = true
                    listener.socket().bind(InetSocketAddress(address, redirect.port), MAX_INVALID_CONNECTIONS)
                    openBrowser()
                    repeat(MAX_INVALID_CONNECTIONS) {
                        var peer = listener.accept()
                        while (peer == null) {
                            delay(50)
                            peer = listener.accept()
                        }
                        val callback = peer.use { handle(it, pending) }
                        if (callback != null) return@withTimeoutOrNull callback
                    }
                    throw CorosFailure(CorosProblem.CALLBACK_LIMIT)
                }
            } ?: throw CorosFailure(CorosProblem.CALLBACK_TIMEOUT)
        } catch (_: BindException) {
            throw CorosFailure(CorosProblem.LOOPBACK_UNAVAILABLE)
        } catch (_: IOException) {
            throw CorosFailure(CorosProblem.CALLBACK)
        }
    }

    // A malformed request, incomplete read or peer reset consumes only this connection.
    private suspend fun handle(socket: SocketChannel, pending: Pending): String? {
        val callback = try {
            socket.configureBlocking(false)
            expect(socket.socket().inetAddress == address, CorosProblem.CALLBACK)
            val target = withTimeoutOrNull(READ_TIMEOUT_MS) { request(socket) }
                ?: throw CorosFailure(CorosProblem.CALLBACK)
            val url = "http://${redirect.rawAuthority}$target"
            val time = now()
            expect(time < pending.expires, CorosProblem.CALLBACK_TIMEOUT)
            pending.code(url, time)
            url
        } catch (failure: CorosFailure) {
            when (failure.problem) {
                CorosProblem.CONSENT_DENIED -> {
                    respond(socket, Response.DENIED)
                    throw failure
                }
                CorosProblem.CALLBACK -> null
                else -> throw failure
            }
        } catch (_: IOException) {
            null
        }
        respond(socket, if (callback == null) Response.INVALID else Response.ACCEPTED)
        return callback
    }

    private suspend fun request(socket: SocketChannel): String {
        val buffer = ByteBuffer.allocate(16 * 1024)
        val headers = StringBuilder()
        while (buffer.hasRemaining()) {
            val offset = buffer.position()
            val count = socket.read(buffer)
            expect(count >= 0, CorosProblem.CALLBACK)
            if (count == 0) delay(10)
            for (index in offset until buffer.position()) {
                val char = buffer.get(index).toInt().toChar()
                expect(char in ' '..'~' || char == '\r' || char == '\n', CorosProblem.CALLBACK)
                headers.append(char)
                if (headers.endsWith("\r\n\r\n")) return target(headers.dropLast(4).toString())
            }
        }
        throw CorosFailure(CorosProblem.CALLBACK)
    }

    private fun target(headers: String): String {
        val lines = headers.split("\r\n")
        val parts = lines.first().split(' ')
        expect(parts.size == 3 && parts.first() == "GET" && parts.last() == "HTTP/1.1" &&
            parts[1].substringBefore('?') == redirect.rawPath, CorosProblem.CALLBACK)
        var hostSeen = false
        for (line in lines.drop(1)) {
            val name = line.substringBefore(':')
            expect(':' in line && headerName.matches(name) && '\r' !in line && '\n' !in line, CorosProblem.CALLBACK)
            when (name.lowercase()) {
                "host" -> {
                    expect(!hostSeen && line.substringAfter(':').trim() == redirect.rawAuthority, CorosProblem.CALLBACK)
                    hostSeen = true
                }
                "transfer-encoding" -> throw CorosFailure(CorosProblem.CALLBACK)
                "content-length" -> expect(line.substringAfter(':').trim() == "0", CorosProblem.CALLBACK)
            }
        }
        expect(hostSeen, CorosProblem.CALLBACK)
        return parts[1]
    }

    private enum class Response(val status: String, val message: String) {
        INVALID("400 Bad Request", "Некорректный запрос."),
        ACCEPTED("200 OK", "Ответ получен. Вернитесь в ARETE Research."),
        DENIED("200 OK", "Авторизация COROS отменена. Вернитесь в ARETE Research."),
    }

    private suspend fun respond(socket: SocketChannel, response: Response) {
        val reply = ByteBuffer.wrap(("HTTP/1.1 ${response.status}\r\nConnection: close\r\nCache-Control: no-store\r\n" +
            "Content-Type: text/plain; charset=utf-8\r\nReferrer-Policy: no-referrer\r\n\r\n${response.message}").encodeToByteArray())
        try {
            withTimeoutOrNull(500) {
                while (reply.hasRemaining()) if (socket.write(reply) == 0) delay(10)
            }
        } catch (_: IOException) {
            // Browser already closed. Never retry the received callback.
        }
    }
}
