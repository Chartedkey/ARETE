package io.github.chartedkey.arete.research.update

import android.content.pm.PackageInstaller
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class TransferTest {
    @Test fun digestSizeAndAlteredBytes() = runBlocking {
        val bytes = "synthetic apk bytes".toByteArray()
        val destination = ByteArrayOutputStream()
        val (size, sha) = transfer(bytes.inputStream(), destination, 100, UpdateError.INVALID_APK, 10)
        assertEquals(bytes.size.toLong(), size)
        assertEquals(bytes.sha256(), sha)
        assertArrayEquals(bytes, destination.toByteArray())
        val changed = transfer("altered apk bytes".byteInputStream(), ByteArrayOutputStream(), 100, UpdateError.INVALID_APK, 10)
        assertNotEquals(sha, changed.second)
        expect(UpdateError.INVALID_APK) {
            runBlocking { transfer(bytes.inputStream(), ByteArrayOutputStream(), 4, UpdateError.INVALID_APK, 10) }
        }
    }

    @Test fun networkSpaceAndInstallerRefusal() {
        expect(UpdateError.OFFLINE) { requireNetwork(connected = false, wifi = false, wifiOnly = false) }
        expect(UpdateError.WIFI_REQUIRED) { requireNetwork(connected = true, wifi = false, wifiOnly = true) }
        requireNetwork(connected = true, wifi = false, wifiOnly = false)
        expect(UpdateError.NO_SPACE) { requireSpace(9, 10) }
        requireSpace(10, 10)
        assertEquals(UpdateError.INSTALL_REJECTED, installerError(PackageInstaller.STATUS_FAILURE_ABORTED))
        assertEquals(UpdateError.INSTALL_REJECTED, installerError(PackageInstaller.STATUS_FAILURE_BLOCKED))
        assertEquals(UpdateError.NO_SPACE, installerError(PackageInstaller.STATUS_FAILURE_STORAGE))
    }

    @Test fun interruptedStreamIsNotAccepted() {
        assertThrows(IOException::class.java) {
            runBlocking {
                val input = object : InputStream() {
                    override fun read(): Int = throw IOException("synthetic interrupt")
                }
                transfer(input, ByteArrayOutputStream(), 100, UpdateError.INVALID_APK, 10)
            }
        }
    }

    @Test fun cancellationStopsReadingFurtherBytes() = runTest {
        val output = ByteArrayOutputStream()
        val job = launch {
            val input = ByteArray(100_000).inputStream()
            try {
                transfer(input, output, 100_000, UpdateError.INVALID_APK, 10) { cancel() }
                fail("An interrupted transfer was accepted.")
            } catch (_: CancellationException) {
                assertEquals(65_536, output.size())
                throw CancellationException()
            }
        }
        job.join()
        assertTrue(job.isCancelled)
    }
}
