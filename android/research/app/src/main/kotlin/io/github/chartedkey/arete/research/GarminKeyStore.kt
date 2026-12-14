package io.github.chartedkey.arete.research

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import io.github.chartedkey.arete.research.connectors.garmin.GarminCredentials
import io.github.chartedkey.arete.research.connectors.garmin.GarminFailure
import io.github.chartedkey.arete.research.connectors.garmin.validGarminKey
import io.github.chartedkey.arete.research.core.ConnectionId
import io.github.chartedkey.arete.research.core.SourceFailure
import java.security.KeyStore
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Adapted from Collector's GarminKeyStore. Files are outside all backup transports. */
internal class GarminKeyStore(context: Context, id: ConnectionId) : GarminCredentials {
    private val name = UUID.fromString(id.value).toString().also { require(it == id.value) }
    private val alias = "arete.research.garmin.$name"
    private val file = AtomicFile(context.noBackupFilesDir.resolve("garmin/$name.key"))
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    override suspend fun save(key: String) = withContext(Dispatchers.IO) {
        require(validGarminKey(key))
        val handle = store().getKey(alias, null) as? SecretKey ?: KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build())
            }.generateKey()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, handle) }
        val value = key.encodeToByteArray()
        try {
            val encoded = Base64.getEncoder()
            val envelope = JSONObject().put("version", 1).put("iv", encoded.encodeToString(cipher.iv))
                .put("ciphertext", encoded.encodeToString(cipher.doFinal(value)))
            val stream = file.startWrite()
            try {
                stream.write(envelope.toString().encodeToByteArray())
                file.finishWrite(stream)
            } catch (failure: Exception) {
                file.failWrite(stream)
                throw failure
            }
        } finally {
            value.fill(0)
        }
    }

    override suspend fun read(): String? = withContext(Dispatchers.IO) {
        if (!file.baseFile.isFile) return@withContext null
        try {
            val envelope = JSONObject(file.openRead().use { input ->
                check(input.channel.size() in 1..24576)
                input.readBytes().decodeToString()
            })
            check(envelope.getInt("version") == 1)
            val decoder = Base64.getDecoder()
            val iv = decoder.decode(envelope.getString("iv"))
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, store().getKey(alias, null) as SecretKey, GCMParameterSpec(128, iv))
            val plaintext = cipher.doFinal(decoder.decode(envelope.getString("ciphertext")))
            try { plaintext.decodeToString().also { check(validGarminKey(it)) } } finally { plaintext.fill(0) }
        } catch (_: Exception) {
            throw GarminFailure(SourceFailure.AuthorizationRequired)
        }
    }

    override suspend fun remove() = withContext(Dispatchers.IO) {
        store().deleteEntry(alias)
        file.delete()
        check(!file.baseFile.exists())
    }
}
