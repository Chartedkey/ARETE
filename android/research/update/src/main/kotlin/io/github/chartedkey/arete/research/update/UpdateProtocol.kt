package io.github.chartedkey.arete.research.update

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.net.URI
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.time.Duration
import java.time.Instant
import java.util.Base64

enum class UpdateChannel(val wire: String) { STABLE("stable"), TEST("test") }
enum class UpdateError {
    TRUST_UNCONFIGURED, OFFLINE, WIFI_REQUIRED, HTTP, BAD_INDEX, UNKNOWN_KEY, BAD_SIGNATURE,
    EXPIRED, WRONG_CHANNEL, ROLLBACK, UNSUPPORTED_ANDROID, NO_SPACE, INVALID_APK, INSTALL_ACCESS,
    INSTALL_REJECTED, INSTALL_FAILED, INTERRUPTED, STORAGE, BUSY
}

internal class UpdateFailure(val reason: UpdateError) : RuntimeException(reason.name)

data class InstalledBuild(val versionName: String, val versionCode: Long)
data class ReleaseInfo(val version: InstalledBuild, val size: Long, val notes: String)

internal data class SignedRelease(
    val info: ReleaseInfo,
    val minSdk: Int,
    val sha256: String,
    val signerSha256: String,
    val uri: URI,
    val expiresAt: Instant,
    val sequence: Long,
    val payloadDigest: String,
) {
    fun watermark() = Watermark(sequence, payloadDigest, info.version.versionCode, sha256)
}

internal data class Watermark(val sequence: Long, val digest: String, val version: Long, val apkDigest: String) {
    fun accept(next: Watermark): Boolean = next.sequence >= sequence && next.version >= version &&
        (next.sequence != sequence || next.digest == digest) &&
        (next.version != version || next.apkDigest == apkDigest)
}

internal object GitHubRoutes {
    private const val repository = "Chartedkey/ARETE"
    private const val publishedAssets = "/github-production-release-asset"
    private val redirectPath = Regex("$publishedAssets(?:-2e65be)?/[0-9]+/[a-fA-F0-9-]+")
    private val versionPattern = Regex("[0-9]+\\.[0-9]+\\.[0-9]+(?:-[A-Za-z0-9.-]+)?")

    fun index(channel: UpdateChannel): URI = URI("https://raw.githubusercontent.com/$repository/research-update-index/${channel.wire}.json")

    fun apk(channel: UpdateChannel, version: String): URI {
        require(versionPattern.matches(version))
        return URI("https://github.com/$repository/releases/download/research-${channel.wire}-v$version/ARETE-Research-$version.apk")
    }

    fun assetRedirect(uri: URI): Boolean = uri.scheme == "https" && uri.userInfo == null &&
        uri.port == -1 && uri.fragment == null && uri.host in setOf("release-assets.githubusercontent.com", "objects.githubusercontent.com") &&
        redirectPath.matches(uri.rawPath.orEmpty())
}

internal object UpdateTrust {
    // Configured with public material only during the approved signing and release setup.
    val metadataKeys: Map<String, ECPublicKey> = emptyMap()
    val apkCertificateSha256: String? = null
}

internal class SignedIndex(private val appId: String, private val keys: Map<String, ECPublicKey>) {
    fun verify(bytes: ByteArray, channel: UpdateChannel, now: Instant): SignedRelease {
        if (bytes.size !in 1..INDEX_LIMIT) fail(UpdateError.BAD_INDEX)
        try {
            val envelope = strictObject(bytes).exact("envelopeVersion", "keyId", "payloadBase64Url", "signatureBase64Url")
            require(envelope.number("envelopeVersion") == 1L)
            val key = keys[envelope.string("keyId")] ?: fail(UpdateError.UNKNOWN_KEY)
            require(key.params.curve.field.fieldSize == 256)
            val payload = base64(envelope.string("payloadBase64Url"), INDEX_LIMIT)
            val signature = base64(envelope.string("signatureBase64Url"), 80)
            require(signature.isNotEmpty())
            val verifier = Signature.getInstance("SHA256withECDSA")
            verifier.initVerify(key)
            verifier.update(payload)
            val valid = try { verifier.verify(signature) } catch (_: java.security.SignatureException) { false }
            if (!valid) fail(UpdateError.BAD_SIGNATURE)

            val index = strictObject(payload).exact("schemaVersion", "applicationId", "channel", "versionName", "versionCode",
                "sourceCommit", "feedSequence", "issuedAt", "expiresAt", "publishedAt", "byteSize", "sha256", "apkSignerSha256",
                "minSdk", "artifact", "releaseNotes")
            require(index.number("schemaVersion") == 1L && index.string("applicationId") == appId)
            if (index.string("channel") != channel.wire) fail(UpdateError.WRONG_CHANNEL)
            val issued = Instant.parse(index.string("issuedAt"))
            val expires = Instant.parse(index.string("expiresAt"))
            val published = Instant.parse(index.string("publishedAt"))
            if (now >= expires || issued > now.plusSeconds(300)) fail(UpdateError.EXPIRED)
            require(expires > issued && Duration.between(issued, expires) <= Duration.ofDays(30) && published <= issued)
            require(index.string("sourceCommit").matches(Regex("[0-9a-f]{40}")))
            val version = index.string("versionName").also { require(it.length in 1..48) }
            val code = index.number("versionCode").also { require(it in 1..2_100_000_000) }
            val sequence = index.number("feedSequence").also { require(it > 0) }
            val minSdk = index.number("minSdk").also { require(it in 1..1000) }.toInt()
            val size = index.number("byteSize").also { require(it in 1..APK_LIMIT) }
            val artifact = index.obj("artifact").exact("id", "uri")
            val uri = GitHubRoutes.apk(channel, version)
            require(artifact.string("uri") == uri.toASCIIString() && artifact.string("id") == "research/${channel.wire}/$code")
            val notes = index.obj("releaseNotes").exact("ru").string("ru")
            require(notes.length in 1..4000 && notes.none { it.isISOControl() && it !in "\n\t" })
            return SignedRelease(ReleaseInfo(InstalledBuild(version, code), size, notes), minSdk,
                index.digest("sha256"), index.digest("apkSignerSha256"), uri, expires, sequence, payload.sha256())
        } catch (failure: UpdateFailure) {
            throw failure
        } catch (_: Exception) {
            fail(UpdateError.BAD_INDEX)
        }
    }

    private fun base64(value: String, limit: Int): ByteArray {
        require(value.matches(Regex("[A-Za-z0-9_-]+")) && value.length <= limit * 2)
        return Base64.getUrlDecoder().decode(value).also {
            require(it.size <= limit && Base64.getUrlEncoder().withoutPadding().encodeToString(it) == value)
        }
    }
}

internal const val INDEX_LIMIT = 48 * 1024
internal const val APK_LIMIT = 200L * 1024 * 1024
internal fun fail(reason: UpdateError): Nothing = throw UpdateFailure(reason)
internal fun ByteArray.sha256() = MessageDigest.getInstance("SHA-256").digest(this).hex()
internal fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

private class Fields(private val values: Map<String, Any>) {
    fun exact(vararg keys: String) = apply { require(values.keys == keys.toSet()) }
    fun string(key: String) = values[key] as String
    fun number(key: String) = (values[key] as Long)
    fun obj(key: String) = values[key] as Fields
    fun digest(key: String) = string(key).also { require(it.matches(Regex("[0-9a-f]{64}"))) }
}

private fun strictObject(bytes: ByteArray): Fields {
    val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    return JsonReader(InputStreamReader(ByteArrayInputStream(bytes), decoder)).use { reader ->
        reader.strictness = Strictness.STRICT
        val root = readObject(reader, 0)
        require(reader.peek() == JsonToken.END_DOCUMENT)
        root
    }
}

private fun readObject(reader: JsonReader, depth: Int): Fields {
    require(depth <= 2)
    val values = mutableMapOf<String, Any>()
    reader.beginObject()
    while (reader.hasNext()) {
        val key = reader.nextName()
        require(!values.containsKey(key) && values.size < 24)
        values[key] = when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> readObject(reader, depth + 1)
            JsonToken.STRING -> reader.nextString()
            JsonToken.NUMBER -> reader.nextString().also { require(it.matches(Regex("0|[1-9][0-9]{0,18}"))) }.toLong()
            else -> error("Unsupported JSON value")
        }
    }
    reader.endObject()
    return Fields(values)
}
