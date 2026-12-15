package io.github.chartedkey.arete.research

import android.accounts.Account
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.github.chartedkey.arete.research.connectors.googlehealth.HealthScope
import io.github.chartedkey.arete.research.core.AccountRef
import io.github.chartedkey.arete.research.core.ConnectionId
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal class GoogleHealthAccount(
    val account: Account, val owner: AccountRef, val connection: ConnectionId, val scopes: Set<HealthScope>,
) {
    init {
        require(account.type == "com.google" && account.name.isNotBlank())
        require(scopes.any { it != HealthScope.SETTINGS })
    }
}

/** Room stores only ciphertext. The Android Keystore key stays on this installation. */
internal class GoogleHealthAccountStore {
    companion object {
        const val SETTING = "google-health.selected-account.v1"
        private const val KEY_ALIAS = "arete.google-health.selected-account"
    }

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = store.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        check(create)
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
        }.generateKey()
    }

    suspend fun seal(binding: GoogleHealthAccount): String = withContext(Dispatchers.IO) {
        val plaintext = JSONObject().put("account", binding.account.name).put("owner", binding.owner.value)
            .put("connection", binding.connection.value).put("scopes", JSONArray(binding.scopes.map { it.name }))
            .toString().encodeToByteArray()
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key(true)) }
            val encoder = Base64.getEncoder()
            JSONObject().put("version", 1).put("iv", encoder.encodeToString(cipher.iv))
                .put("ciphertext", encoder.encodeToString(cipher.doFinal(plaintext))).toString()
        } finally {
            plaintext.fill(0)
        }
    }

    suspend fun open(encoded: String?): GoogleHealthAccount? = withContext(Dispatchers.IO) {
        if (encoded.isNullOrEmpty()) return@withContext null
        val envelope = JSONObject(encoded)
        check(envelope.getInt("version") == 1)
        val decoder = Base64.getDecoder()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, decoder.decode(envelope.getString("iv"))))
        }
        val plaintext = cipher.doFinal(decoder.decode(envelope.getString("ciphertext")))
        try {
            val binding = JSONObject(plaintext.decodeToString())
            val scopes = binding.getJSONArray("scopes")
            GoogleHealthAccount(Account(binding.getString("account"), "com.google"), AccountRef(binding.getString("owner")),
                ConnectionId(binding.getString("connection")), (0 until scopes.length())
                    .map { HealthScope.valueOf(scopes.getString(it)) }.toSet())
        } finally {
            plaintext.fill(0)
        }
    }
}
