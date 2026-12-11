package io.github.chartedkey.arete.watchlab

import java.io.File
import java.security.MessageDigest

internal const val PHONE_CAPABILITY = "arete_watch_lab_phone_v1"
internal const val CHANNEL_PREFIX = "/arete-watch-lab/v1/zip/"
internal const val ACK_PATH = "/arete-watch-lab/v1/ack"
internal const val ZIP_LIMIT = 12L * 1024 * 1024
internal val digestPattern = Regex("[a-f0-9]{64}")

internal fun File.sha256(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    inputStream().buffered().use { input ->
        val buffer = ByteArray(32768)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
