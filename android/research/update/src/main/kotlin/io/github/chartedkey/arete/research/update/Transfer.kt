package io.github.chartedkey.arete.research.update

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.StatFs
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

internal interface UpdateTransport {
    suspend fun index(channel: UpdateChannel): ByteArray
    suspend fun download(release: SignedRelease, directory: File, wifiOnly: Boolean, progress: (Long) -> Unit): File
}

internal class GitHubTransport(private val context: Context) : UpdateTransport {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    override suspend fun index(channel: UpdateChannel): ByteArray {
        confirmConnection(false)
        return request(GitHubRoutes.index(channel), redirect = false) { stream, length ->
            if (length > INDEX_LIMIT) fail(UpdateError.BAD_INDEX)
            val bytes = ByteArrayOutputStream()
            transfer(stream, bytes, INDEX_LIMIT.toLong(), UpdateError.BAD_INDEX, 30)
            bytes.toByteArray()
        }
    }

    override suspend fun download(release: SignedRelease, directory: File, wifiOnly: Boolean, progress: (Long) -> Unit): File {
        confirmConnection(wifiOnly)
        checkSpace(directory, release.info.size * 2 + RESERVE)
        val file = File.createTempFile("research-", ".part", directory)
        var verified = false
        try {
            request(release.uri, redirect = true) { input, contentLength ->
                if (contentLength >= 0 && contentLength != release.info.size) fail(UpdateError.INVALID_APK)
                FileOutputStream(file).use { output ->
                    var nextUpdate = 0L
                    val (size, digest) = transfer(input, output, release.info.size, UpdateError.INVALID_APK, 600) { written ->
                        if (written >= nextUpdate || written == release.info.size) {
                            confirmConnection(wifiOnly)
                            checkSpace(directory, release.info.size + (release.info.size - written) + RESERVE)
                            progress(written)
                            nextUpdate = written + 512 * 1024
                        }
                    }
                    if (size != release.info.size || digest != release.sha256) fail(UpdateError.INVALID_APK)
                    output.fd.sync()
                }
            }
            verified = true
            return file
        } catch (failure: IOException) {
            confirmConnection(wifiOnly)
            checkSpace(directory, release.info.size + RESERVE)
            throw failure
        } finally {
            if (!verified) file.delete()
        }
    }

    private fun confirmConnection(wifiOnly: Boolean) {
        val caps = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        requireNetwork(caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true,
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true, wifiOnly)
    }

    private suspend fun <T> request(uri: URI, redirect: Boolean, consume: suspend (InputStream, Long) -> T): T {
        var next = uri
        repeat(if (redirect) 3 else 1) {
            currentCoroutineContext().ensureActive()
            val connection = next.toURL().openConnection() as HttpsURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.connectTimeout = 8000
                connection.readTimeout = 8000
                connection.setRequestProperty("Accept-Encoding", "identity")
                val status = connection.responseCode
                if (status == 200) {
                    if (connection.contentEncoding?.equals("identity", true) == false) fail(UpdateError.HTTP)
                    return connection.inputStream.use { consume(it, connection.contentLengthLong) }
                }
                if (!redirect || status !in setOf(301, 302, 303, 307, 308)) fail(UpdateError.HTTP)
                val location = connection.getHeaderField("Location") ?: fail(UpdateError.HTTP)
                next = try { URI(location) } catch (_: java.net.URISyntaxException) { fail(UpdateError.HTTP) }
                if (!GitHubRoutes.assetRedirect(next)) fail(UpdateError.HTTP)
            } finally {
                connection.disconnect()
            }
        }
        fail(UpdateError.HTTP)
    }
}

internal const val RESERVE = 32L * 1024 * 1024
internal fun checkSpace(directory: File, required: Long) {
    requireSpace(StatFs(directory.path).availableBytes, required)
}

internal fun requireNetwork(connected: Boolean, wifi: Boolean, wifiOnly: Boolean) {
    if (!connected) fail(UpdateError.OFFLINE)
    if (wifiOnly && !wifi) fail(UpdateError.WIFI_REQUIRED)
}

internal fun requireSpace(available: Long, required: Long) {
    if (available < required) fail(UpdateError.NO_SPACE)
}

/** Ported the size and SHA-256 streaming guarantees from the Collector update path. */
internal suspend fun transfer(
    input: InputStream,
    output: OutputStream,
    limit: Long,
    overflowError: UpdateError,
    seconds: Long,
    progress: (Long) -> Unit = {},
): Pair<Long, String> {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    val started = System.nanoTime()
    var size = 0L
    while (true) {
        currentCoroutineContext().ensureActive()
        if (System.nanoTime() - started >= seconds * 1_000_000_000L) fail(UpdateError.INTERRUPTED)
        val count = input.read(buffer)
        currentCoroutineContext().ensureActive()
        if (count < 0) break
        size += count
        if (size > limit) fail(overflowError)
        output.write(buffer, 0, count)
        digest.update(buffer, 0, count)
        progress(size)
    }
    return size to digest.digest().hex()
}
