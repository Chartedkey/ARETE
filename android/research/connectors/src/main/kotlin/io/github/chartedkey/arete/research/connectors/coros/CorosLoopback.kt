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

/** One browser response, on the official IPv4 loopback port. Called on Dispatchers.IO. */
internal class CorosLoopback(private val now: () -> Long) {
    private val redirect = URI(CALLBACK)

    suspend fun receive(pending: Pending, openBrowser: suspend () -> Unit): String {
        val remaining = pending.expires - now()
        expect(remaining in 1..600, CorosProblem.CALLBACK_TIMEOUT)
        try {
            return withTimeoutOrNull(remaining * 1000) {
                ServerSocketChannel.open().use { listener ->
                    listener.configureBlocking(false)
                    val address = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
                    listener.socket().reuseAddress = true
                    listener.socket().bind(InetSocketAddress(address, redirect.port), 1)
                    openBrowser()
                    var peer = listener.accept()
                    while (peer == null) {
                        delay(50)
                        peer = listener.accept()
                    }
                    peer.use { socket ->
                        socket.configureBlocking(false)
                        val target = withTimeoutOrNull(3_000) { request(socket) }
                            ?: throw CorosFailure(CorosProblem.CALLBACK)
                        val callback = "http://${redirect.rawAuthority}$target"
                        try {
                            pending.code(callback, now())
                        } catch (failure: CorosFailure) {
                            respond(socket, false)
                            throw failure
                        }
                        respond(socket, true)
                        callback
                    }
                }
            } ?: throw CorosFailure(CorosProblem.CALLBACK_TIMEOUT)
        } catch (_: BindException) {
            throw CorosFailure(CorosProblem.LOOPBACK_UNAVAILABLE)
        } catch (_: IOException) {
            throw CorosFailure(CorosProblem.CALLBACK)
        }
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
                if (headers.endsWith("\r\n\r\n")) {
                    val lines = headers.toString().split("\r\n")
                    val parts = lines.first().split(' ')
                    expect(parts.size == 3 && parts.first() == "GET" && parts.last() == "HTTP/1.1" &&
                        parts[1].substringBefore('?') == redirect.rawPath, CorosProblem.CALLBACK)
                    val host = lines.filter { it.startsWith("Host:", ignoreCase = true) }.singleOrNull()
                    expect(host?.substringAfter(':')?.trim() == redirect.rawAuthority, CorosProblem.CALLBACK)
                    return parts[1]
                }
            }
        }
        throw CorosFailure(CorosProblem.CALLBACK)
    }

    private suspend fun respond(socket: SocketChannel, valid: Boolean) {
        val status = if (valid) "200 OK" else "400 Bad Request"
        val message = if (valid) "Ответ получен. Вернитесь в ARETE Research." else "Вход не выполнен. Вернитесь в ARETE Research."
        val reply = ByteBuffer.wrap(("HTTP/1.1 $status\r\nConnection: close\r\nCache-Control: no-store\r\n" +
            "Content-Type: text/plain; charset=utf-8\r\nReferrer-Policy: no-referrer\r\n\r\n$message").encodeToByteArray())
        try {
            withTimeoutOrNull(500) {
                while (reply.hasRemaining()) if (socket.write(reply) == 0) delay(10)
            }
        } catch (_: IOException) {
            // Browser already closed. Never retry the received callback.
        }
    }
}
