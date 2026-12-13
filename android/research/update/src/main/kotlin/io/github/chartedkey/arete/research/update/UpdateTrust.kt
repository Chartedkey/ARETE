package io.github.chartedkey.arete.research.update

import android.content.Context
import org.json.JSONObject
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

internal data class UpdateTrust(val keys: Map<String, ECPublicKey>, val signer: String?) {
    companion object {
        const val ASSET = "research-update-trust.json"
        const val KEY_ID = "research-index-1"

        fun read(context: Context): UpdateTrust = try {
            context.assets.open(ASSET).bufferedReader(Charsets.UTF_8).use { parse(it.readText()) }
        } catch (_: Exception) {
            UpdateTrust(emptyMap(), null)
        }

        fun parse(source: String): UpdateTrust {
            require(source.length <= 2048)
            val json = JSONObject(source)
            require(json.keys().asSequence().toSet() == setOf("keyId", "metadataSpkiBase64", "apkCertificateSha256"))
            require(json.getString("keyId") == KEY_ID)
            val signer = json.getString("apkCertificateSha256")
            require(signer.matches(Regex("[0-9a-f]{64}")))
            val der = Base64.getDecoder().decode(json.getString("metadataSpkiBase64"))
            val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(der)) as ECPublicKey
            val p256 = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
                .getParameterSpec(ECParameterSpec::class.java)
            require(key.params.let { it.curve == p256.curve && it.generator == p256.generator &&
                it.order == p256.order && it.cofactor == p256.cofactor })
            return UpdateTrust(mapOf(KEY_ID to key), signer)
        }
    }
}
