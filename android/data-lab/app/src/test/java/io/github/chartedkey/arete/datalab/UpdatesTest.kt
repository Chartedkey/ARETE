package io.github.chartedkey.arete.datalab

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.URI
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import kotlinx.coroutines.test.runTest

class UpdatesTest {
    private val tag = "data-lab-v0.1.1"
    private val digest = "a".repeat(64)
    private val url = "$RELEASES/$tag/arete-data-lab.apk"
    private val installed = ApkIdentity(RELEASE_PACKAGE, 1, "0.1.0", 28, setOf("owner-cert"))
    private val next = installed.copy(versionCode = 2, versionName = "0.1.1")

    @Test fun parsesDedicatedManifestAndRejectsMismatches() {
        val manifest = UpdateManifest.parse(json(), tag)
        assertEquals(2L, manifest.versionCode)
        assertEquals(url, manifest.url.toString())
        reject { UpdateManifest.parse(json(), "v0.1.1") }
        reject { UpdateManifest.parse(json().put("apkUrl", "https://example.net/file.apk"), tag) }
        reject { UpdateManifest.parse(json().put("applicationId", "some.app"), tag) }
        reject { UpdateManifest.parse(json().put("byteSize", Long.MAX_VALUE), tag) }
        reject { UpdateManifest.parse(json().put("schemaVersion", 2), tag) }
    }

    @Test fun rejectsBadHashAndIncompleteDownload() {
        val manifest = UpdateManifest.parse(json(), tag)
        verifyDownload(1234L, digest, manifest)
        reject { verifyDownload(1233L, digest, manifest) }
        reject { verifyDownload(1234L, "b".repeat(64), manifest) }
    }

    @Test fun verifiesStreamBytesAndRejectsOversizeOrModifiedPayload() = runTest {
        val bytes = "synthetic apk bytes".encodeToByteArray()
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val manifest = UpdateManifest.parse(json().put("sha256", sha).put("byteSize", bytes.size), tag)
        val output = ByteArrayOutputStream()
        val progress = mutableListOf<Int>()
        copyVerifiedApk(bytes.inputStream(), output, manifest, progress::add)
        assertArrayEquals(bytes, output.toByteArray())
        assertEquals(100, progress.last())
        for (invalid in listOf(bytes + 0.toByte(), bytes.copyOf().apply { set(0, 0) }, bytes.copyOf(4))) {
            try {
                copyVerifiedApk(invalid.inputStream(), ByteArrayOutputStream(), manifest)
                fail("Invalid stream passed validation")
            } catch (_: IllegalArgumentException) {
                // Expected.
            }
        }
    }

    @Test fun rejectsWrongIdentitySignatureDowngradeAndUnsupportedAndroid() {
        val update = UpdateManifest.parse(json(), tag)
        verifyIdentity(next, installed, update, 35)
        reject { verifyIdentity(next.copy(signers = setOf("other")), installed, update, 35) }
        reject { verifyIdentity(next.copy(packageName = "wrong.app"), installed, update, 35) }
        reject { verifyIdentity(next.copy(versionName = "wrong"), installed, update, 35) }
        reject { verifyIdentity(next, next, update, 35) }
        reject { verifyIdentity(next.copy(versionCode = 0), installed, update, 35) }
        reject { verifyIdentity(next, installed, update, 27) }
        reject { verifyIdentity(next.copy(signers = emptySet()), installed, update, 35) }
    }

    @Test fun ignoresNonDataLabDraftsAndPrereleasesAndValidatesRedirects() {
        val uri = URI(url)
        val github = "https://release-assets.githubusercontent.com/github-production-release-asset/a/b"
        assertTrue(allowedRedirect(uri, URI(github)))
        assertFalse(allowedRedirect(uri, URI(github.replace("https:", "http:"))))
        assertFalse(allowedRedirect(uri, URI(github.replace("githubusercontent.com", "example.net"))))
        assertFalse(allowedRedirect(URI(github), URI(github)))
        val asset = JSONObject().put("browser_download_url", "$RELEASES/$tag/data-lab-update.json")
        fun release(name: String, draft: Boolean = false, pre: Boolean = false) =
            JSONObject().put("tag_name", name).put("draft", draft).put("prerelease", pre)
                .put("assets", JSONArray().put(asset))
        val releases = JSONArray().put(release("v9.0.0")).put(release(tag, draft = true))
            .put(release(tag, pre = true)).put(release(tag))
        assertEquals(listOf(tag to URI("$RELEASES/$tag/data-lab-update.json")), manifestAssets(releases))
    }

    @Test fun samsungReleaseCannotCrossTheHealthConnectChannel() {
        val prefix = "data-lab-samsung-v"
        val samsungTag = "${prefix}0.1.1"
        val apkUrl = "$RELEASES/$samsungTag/arete-data-lab.apk"
        val metadata = json().put("apkUrl", apkUrl).put("minSdk", 29)
        assertEquals(29, UpdateManifest.parse(metadata, samsungTag, prefix).minSdk)
        reject { UpdateManifest.parse(metadata, samsungTag) }
        reject { UpdateManifest.parse(json(), tag, prefix) }
        reject { UpdateManifest.parse(metadata.put("minSdk", 28), samsungTag, prefix) }
        val release = JSONObject().put("tag_name", samsungTag).put("draft", false)
            .put("prerelease", false).put("assets", JSONArray().put(JSONObject()
                .put("browser_download_url", "$RELEASES/$samsungTag/data-lab-update.json")))
        assertTrue(manifestAssets(JSONArray().put(release)).isEmpty())
        assertEquals(samsungTag, manifestAssets(JSONArray().put(release), prefix).single().first)
    }

    private fun json() = JSONObject().put("schemaVersion", 1).put("applicationId", RELEASE_PACKAGE)
        .put("versionCode", 2).put("versionName", "0.1.1").put("minSdk", 28).put("releaseNotes", "Updates")
        .put("apkUrl", url).put("byteSize", 1234).put("sha256", digest)

    private fun reject(action: () -> Unit) {
        try {
            action()
            fail("Expected validation failure")
        } catch (_: IllegalArgumentException) {
            // Expected.
        }
    }
}
