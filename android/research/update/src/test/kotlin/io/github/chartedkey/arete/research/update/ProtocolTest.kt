package io.github.chartedkey.arete.research.update

import java.net.URI
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class ProtocolTest {
    private val app = "io.github.chartedkey.arete.research"
    private val now = Instant.parse("2026-12-13T18:00:00Z")
    private val key = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val checker = SignedIndex(app, mapOf("fixture" to key.public as ECPublicKey))
    private val sha = "a".repeat(64)

    private fun payload(channel: UpdateChannel = UpdateChannel.STABLE, code: Long = 2, sequence: Long = 4) = """
        {"schemaVersion":1,"applicationId":"$app","channel":"${channel.wire}","versionName":"0.2.0","versionCode":$code,
        "sourceCommit":"${"b".repeat(40)}","feedSequence":$sequence,"issuedAt":"2026-12-13T17:00:00Z",
        "expiresAt":"2026-12-20T17:00:00Z","publishedAt":"2026-12-13T16:00:00Z","byteSize":2460,
        "sha256":"$sha","apkSignerSha256":"$sha","minSdk":28,
        "artifact":{"id":"research/${channel.wire}/$code","uri":"${GitHubRoutes.apk(channel, "0.2.0")}"},
        "releaseNotes":{"ru":"Синтетический выпуск"}}
    """.trimIndent()

    private fun envelope(original: String, keyId: String = "fixture", actual: String = original): ByteArray {
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(key.private)
            update(original.toByteArray())
            sign()
        }
        val encoder = Base64.getUrlEncoder().withoutPadding()
        return """
            {"envelopeVersion":1,"keyId":"$keyId","payloadBase64Url":"${encoder.encodeToString(actual.toByteArray())}",
            "signatureBase64Url":"${encoder.encodeToString(signature)}"}
        """.trimIndent().toByteArray()
    }

    private fun read(payload: String = payload(), channel: UpdateChannel = UpdateChannel.STABLE): SignedRelease =
        checker.verify(envelope(payload), channel, now)

    @Test fun signedIndexAndExactPayload() {
        val release = read()
        assertEquals(InstalledBuild("0.2.0", 2), release.info.version)
        assertEquals(2460L, release.info.size)
        assertEquals("Синтетический выпуск", release.info.notes)
        assertEquals(payload().toByteArray().sha256(), release.payloadDigest)
    }

    @Test fun modifiedPayloadAndUnknownKey() {
        expect(UpdateError.BAD_SIGNATURE) {
            checker.verify(envelope(payload(), actual = payload().replace("2460", "2461")), UpdateChannel.STABLE, now)
        }
        expect(UpdateError.UNKNOWN_KEY) { checker.verify(envelope(payload(), "unknown"), UpdateChannel.STABLE, now) }
    }

    @Test fun validityWindowAndChannelAreSigned() {
        expect(UpdateError.EXPIRED) { checker.verify(envelope(payload()), UpdateChannel.STABLE, now.plusSeconds(8 * 86400)) }
        expect(UpdateError.EXPIRED) { checker.verify(envelope(payload()), UpdateChannel.STABLE, now.minusSeconds(7200)) }
        expect(UpdateError.WRONG_CHANNEL) { read(channel = UpdateChannel.TEST) }
        assertEquals(4L, read(payload(UpdateChannel.TEST), UpdateChannel.TEST).sequence)
    }

    @Test fun strictSchemaAndFixedRepositoryRoutes() {
        expect(UpdateError.BAD_INDEX) { read(payload().replace("\"byteSize\":2460", "\"byteSize\":2460,\"byteSize\":2460")) }
        expect(UpdateError.BAD_INDEX) { read(payload().replace("\"versionCode\":2", "\"versionCode\":\"2\"")) }
        expect(UpdateError.BAD_INDEX) { read(payload().replace("github.com", "example.invalid")) }
        expect(UpdateError.BAD_INDEX) { read(payload().replace(app, "different.app")) }
        expect(UpdateError.BAD_INDEX) { read(payload() + "{}") }
        expect(UpdateError.BAD_INDEX) { checker.verify(ByteArray(INDEX_LIMIT + 1), UpdateChannel.STABLE, now) }
        val asset = "https://release-assets.githubusercontent.com/github-production-release-asset/123/aaaa?signature=fixture"
        assertTrue(GitHubRoutes.assetRedirect(URI(asset)))
        assertFalse(GitHubRoutes.assetRedirect(URI(asset.replace("https:", "http:"))))
        assertFalse(GitHubRoutes.assetRedirect(URI(asset.replace("release-assets.githubusercontent.com", "github.com"))))
        assertFalse(GitHubRoutes.assetRedirect(URI(asset.replace("/123/", "/123/%2f"))))
        assertFalse(GitHubRoutes.assetRedirect(URI(asset.replace("https://", "https://name@"))))
        assertEquals("https://raw.githubusercontent.com/Chartedkey/ARETE/research-update-index/stable.json",
            GitHubRoutes.index(UpdateChannel.STABLE).toString())
    }

    @Test fun replayRollbackAndImmutableArtifact() {
        val marks = read().watermark()
        assertTrue(marks.accept(read().watermark()))
        assertFalse(marks.accept(read(payload(sequence = 3)).watermark()))
        assertFalse(marks.accept(read(payload(code = 1, sequence = 5)).watermark()))
        assertFalse(marks.accept(read(payload().replace("2460", "2461")).watermark()))
        assertFalse(marks.accept(read(payload(sequence = 5).replace(sha, "c".repeat(64))).watermark()))
        assertTrue(marks.accept(read(payload(sequence = 5)).watermark()))
    }

    @Test fun apkIdentityRequiresNewVersionPackageAndSigner() {
        val release = read()
        val installed = ApkIdentity(app, InstalledBuild("0.1.0", 1), 28, sha)
        val candidate = installed.copy(version = release.info.version)
        validateCandidate(candidate, installed, release, sha, 35)
        expect(UpdateError.INVALID_APK) { validateCandidate(candidate.copy(packageId = "different.app"), installed, release, sha, 35) }
        expect(UpdateError.INVALID_APK) { validateCandidate(candidate.copy(signerDigest = "d".repeat(64)), installed, release, sha, 35) }
        expect(UpdateError.INVALID_APK) { validateCandidate(candidate, installed.copy(version = candidate.version), release, sha, 35) }
        expect(UpdateError.INVALID_APK) { validateCandidate(candidate, installed.copy(version = InstalledBuild("3", 3)), release, sha, 35) }
        expect(UpdateError.INVALID_APK) { validateCandidate(candidate.copy(minSdk = 29), installed, release, sha, 35) }
        expect(UpdateError.UNSUPPORTED_ANDROID) { validateCandidate(candidate, installed, release, sha, 27) }
    }
}

internal fun expect(reason: UpdateError, action: () -> Unit) {
    assertEquals(reason, assertThrows(UpdateFailure::class.java, action).reason)
}
