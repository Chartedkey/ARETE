package io.github.chartedkey.arete.research

import java.io.*

internal const val MAX_APPLE_ROWS = 1_000_000

// Only fixed descriptions and recognized metric names can reach the UI.
internal open class AppleInput(val reason: String) : IllegalArgumentException(reason)
internal class AppleLimit(reason: String) : AppleInput(reason)
internal class AppleStorageFailure : IOException()

/** For data-before-name only. Open both descriptors in the app's private
 * temporary directory, then unlink before writing the first measurement. */
internal class PendingRows : Closeable {
    private val input: DataInputStream
    private val output: DataOutputStream
    private var size = 0

    init {
        val file = File.createTempFile("arete-rows-", ".tmp")
        try {
            input = DataInputStream(FileInputStream(file).buffered())
            try {
                output = DataOutputStream(FileOutputStream(file).buffered())
                if (!file.delete()) {
                    output.close()
                    throw AppleStorageFailure()
                }
            } catch (e: Exception) {
                input.close()
                throw e
            }
        } finally {
            if (file.exists()) file.delete()
        }
    }

    fun add(row: AppleRow?) = with(output) {
        size++
        writeBoolean(row != null)
        if (row != null) {
            writeUTF(row.date)
            writeUTF(row.start)
            writeUTF(row.end)
            writeUTF(row.source)
            writeUTF(row.id)
            writeDouble(row.amount)
            writeUTF(row.detail)
            writeUTF(row.context)
        }
    }

    fun replay(accept: (AppleRow?) -> Unit) {
        output.flush()
        with(input) {
            repeat(size) {
                accept(if (!readBoolean()) null else AppleRow(readUTF(), readUTF(), readUTF(),
                    readUTF(), readUTF(), readDouble(), readUTF(), readUTF()))
            }
        }
    }

    override fun close() {
        try { output.close() } finally { input.close() }
    }
}
