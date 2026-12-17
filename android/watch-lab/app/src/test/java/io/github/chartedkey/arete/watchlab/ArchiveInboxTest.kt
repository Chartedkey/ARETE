package io.github.chartedkey.arete.watchlab

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ArchiveInboxTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun matchingArchiveCanBeReceivedTwiceWithoutDuplication() {
        val source = folder.newFile()
        ZipOutputStream(source.outputStream()).use { zip ->
            for (name in listOf("manifest.json", "checksums.sha256")) {
                zip.putNextEntry(ZipEntry(name))
                zip.write("synthetic".toByteArray())
                zip.closeEntry()
            }
        }
        val destination = folder.newFolder()
        val envelope = ArchiveRequest(source.sha256(), source.length())
        assertEquals(envelope, ArchiveRequest.fromPath(envelope.channelPath))
        repeat(2) {
            val result = source.inputStream().use { ArchiveInbox(destination).receive(envelope, it) }
            assertEquals(source.sha256(), result.sha256())
        }
        assertEquals(1, destination.listFiles()!!.size)
    }

    @Test fun wrongHashTruncatedStreamAndInvalidPathAreRejected() {
        val destination = folder.newFolder()
        val inbox = ArchiveInbox(destination)
        val digest = "0".repeat(64)
        assertThrows(IllegalArgumentException::class.java) {
            inbox.receive(ArchiveRequest(digest, 4), "test".byteInputStream())
        }
        assertThrows(IllegalStateException::class.java) {
            inbox.receive(ArchiveRequest(digest, 5), "test".byteInputStream())
        }
        assertNull(ArchiveRequest.fromPath("$CHANNEL_PREFIX$digest/${ZIP_LIMIT + 1}"))
        assertNull(ArchiveRequest.fromPath("$CHANNEL_PREFIX../100"))
        assertTrue(destination.listFiles()!!.isEmpty())
    }
}
