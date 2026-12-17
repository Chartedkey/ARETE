package io.github.chartedkey.arete.watchlab

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.zip.ZipFile

internal data class ArchiveRequest(val sha256: String, val size: Long) {
    val channelPath get() = "$CHANNEL_PREFIX$sha256/$size"

    companion object {
        fun fromPath(path: String): ArchiveRequest? {
            if (!path.startsWith(CHANNEL_PREFIX)) return null
            val parts = path.removePrefix(CHANNEL_PREFIX).split('/')
            if (parts.size != 2 || !digestPattern.matches(parts.first())) return null
            val size = parts[1].toLongOrNull()?.takeIf { it in 1..ZIP_LIMIT } ?: return null
            return ArchiveRequest(parts[0], size)
        }
    }
}

internal class ArchiveInbox(private val directory: File) {
    fun receive(request: ArchiveRequest, input: InputStream): File {
        require(digestPattern.matches(request.sha256) && request.size in 1..ZIP_LIMIT)
        check(directory.usableSpace > request.size + 8L * 1024 * 1024)
        val stored = File(directory, "${request.sha256}.zip")
        val staging = File.createTempFile("receive-", ".part", directory)
        try {
            FileOutputStream(staging).use { output ->
                val buffer = ByteArray(32_768)
                var remaining = request.size
                while (remaining > 0) {
                    val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                    check(count > 0) { "incomplete_archive" }
                    remaining -= count
                    output.write(buffer, 0, count)
                }
                output.fd.sync()
            }
            require(staging.sha256() == request.sha256) { "digest_mismatch" }
            ZipFile(staging).use { zip ->
                require(zip.getEntry("manifest.json") != null && zip.getEntry("checksums.sha256") != null)
            }
            if (!stored.isFile) {
                val used = directory.listFiles().orEmpty().filter { it.extension == "zip" }.sumOf(File::length)
                check(used + staging.length() <= 96L * 1024 * 1024) { "inbox_limit" }
                Files.move(staging.toPath(), stored.toPath(), ATOMIC_MOVE)
            } else check(stored.sha256() == request.sha256)
            return stored
        } finally {
            staging.delete()
        }
    }
}
