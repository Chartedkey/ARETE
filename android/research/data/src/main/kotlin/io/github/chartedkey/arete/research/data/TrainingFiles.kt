package io.github.chartedkey.arete.research.data

import io.github.chartedkey.arete.research.core.OriginalStatus
import io.github.chartedkey.arete.research.core.TrainingOriginal
import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipFile

const val TRAINING_DOWNLOAD_LIMIT = 40L * 1024 * 1024
internal const val FIT_FILE_LIMIT = 24L * 1024 * 1024
private const val FIT_TOTAL_LIMIT = 64L * 1024 * 1024
private const val ENTRY_LIMIT = 64

class TrainingStorageException : IOException("Unable to write training original")

class TrainingFileException : IOException("Invalid training archive or size limit exceeded")

/** A synchronous, bounded copy used on the IO dispatcher. Filenames never become storage paths. */
internal class TrainingFiles(private val directory: File) {
    private val digestPattern = Regex("[0-9a-f]{64}")

    fun staging(): File {
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) throw TrainingStorageException()
        return Files.createTempDirectory(directory.toPath(), "stage-").toFile()
    }

    fun extract(download: File, stage: File): List<Pair<TrainingOriginal, File>> {
        ensureArchive(download.length() in 14..TRAINING_DOWNLOAD_LIMIT)
        val header = ByteArray(12)
        DataInputStream(download.inputStream()).use { it.readFully(header) }
        if (header.copyOfRange(8, 12).contentEquals(".FIT".encodeToByteArray())) {
            ensureArchive(download.length() <= FIT_FILE_LIMIT)
            return listOf(TrainingOriginal(digest(download) ?: throw TrainingStorageException(), download.length(), "application/fit") to download)
        }
        ensureArchive(header[0] == 80.toByte() && header[1] == 75.toByte())
        return ZipFile(download).use { zip ->
            ensureArchive(zip.size() in 1..ENTRY_LIMIT)
            var extracted = 0L
            val names = mutableSetOf<String>()
            val files = mutableListOf<Pair<TrainingOriginal, File>>()
            for (entry in zip.entries()) {
                val name = entry.name
                ensureArchive(name.length in 1..512 && !name.startsWith("/") && '\\' !in name && ':' !in name &&
                    '\u0000' !in name && name.trimEnd('/').split('/').none { it in setOf("", ".", "..") } && names.add(name))
                if (entry.isDirectory || !name.endsWith(".fit", ignoreCase = true)) continue
                ensureArchive(entry.size in 14..FIT_FILE_LIMIT && entry.crc >= 0 && extracted + entry.size <= FIT_TOTAL_LIMIT)
                val target = writeOriginal { File.createTempFile("fit-", ".tmp", stage) }
                val checksum = CRC32()
                val hash = MessageDigest.getInstance("SHA-256")
                val count = zip.getInputStream(entry).use { input ->
                    copy(input, target, minOf(entry.size, FIT_TOTAL_LIMIT - extracted)) { bytes, length ->
                        hash.update(bytes, 0, length)
                        checksum.update(bytes, 0, length)
                    }
                }
                ensureArchive(count == entry.size && checksum.value == entry.crc)
                extracted += count
                files += TrainingOriginal(hash.digest().hex(), count, "application/fit") to target
            }
            ensureArchive(files.isNotEmpty())
            files.distinctBy { it.first.digest }
        }
    }

    fun publish(original: TrainingOriginal, staged: File) {
        val target = file(original.digest)
        if (target.isFile && target.length() == original.size && digest(target) == original.digest) return
        ensureArchive(staged.length() == original.size && digest(staged) == original.digest)
        Files.move(staged.toPath(), target.toPath(), ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }

    fun inspect(original: TrainingOriginal): OriginalStatus {
        if (!digestPattern.matches(original.digest)) return OriginalStatus.CORRUPT
        val target = file(original.digest)
        return when {
            !target.isFile -> OriginalStatus.MISSING
            target.length() != original.size || digest(target) != original.digest -> OriginalStatus.CORRUPT
            else -> OriginalStatus.AVAILABLE
        }
    }

    fun verified(original: TrainingOriginal): File? =
        if (inspect(original) == OriginalStatus.AVAILABLE) file(original.digest) else null

    fun valid(digest: String): Boolean = digestPattern.matches(digest) && digest(file(digest)) == digest

    private fun file(digest: String): File {
        require(digestPattern.matches(digest))
        return File(directory, digest)
    }
}

internal fun copy(input: InputStream, target: File, max: Long, onChunk: (ByteArray, Int) -> Unit): Long {
    val output = writeOriginal { FileOutputStream(target) }
    try {
        var total = 0L
        val buffer = ByteArray(32 * 1024)
        while (true) {
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
            val length = input.read(buffer)
            if (length < 0) break
            total += length
            ensureArchive(total <= max)
            onChunk(buffer, length)
            writeOriginal { output.write(buffer, 0, length) }
        }
        writeOriginal { output.fd.sync() }
        return total
    } finally {
        writeOriginal { output.close() }
    }
}

private inline fun <T> writeOriginal(write: () -> T): T = try {
    write()
} catch (_: IOException) {
    throw TrainingStorageException()
}

internal fun digest(file: File): String? = try {
    if (!file.isFile || file.length() !in 14..FIT_FILE_LIMIT) null else file.inputStream().use { input ->
        val sha = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(32 * 1024)
        while (true) {
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
            val length = input.read(buffer)
            if (length < 0) break
            sha.update(buffer, 0, length)
        }
        sha.digest().hex()
    }
} catch (_: IOException) { null }

internal fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 255) }
private fun ensureArchive(valid: Boolean) { if (!valid) throw TrainingFileException() }
