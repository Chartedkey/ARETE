package io.github.chartedkey.arete.datalab

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.FileProvider
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

internal const val RELEASE_PACKAGE = "io.github.chartedkey.arete.datalab"
internal const val RELEASES = "https://github.com/Chartedkey/ARETE/releases/download"
private const val RELEASE_API = "https://api.github.com/repos/Chartedkey/ARETE/releases"
private const val MAX_APK = 100L * 1024 * 1024
private const val MAX_METADATA = 4 * 1024 * 1024
private const val STANDARD_TAG = "data-lab-v"
private const val SAMSUNG_TAG = "data-lab-samsung-v"
private val versionPattern = Regex("(0|[1-9][0-9]{0,5})\\.(0|[1-9][0-9]{0,5})\\.(0|[1-9][0-9]{0,5})")
private fun validTag(tag: String, prefix: String) = tag.startsWith(prefix) &&
    versionPattern.matches(tag.removePrefix(prefix))
private val hexDigest = Regex("[0-9a-f]{64}")

internal data class UpdateManifest(
    val versionCode: Long,
    val versionName: String,
    val minSdk: Int,
    val notes: String,
    val url: URI,
    val size: Long,
    val sha256: String
) {
    companion object {
        fun parse(json: JSONObject, tag: String, prefix: String = STANDARD_TAG): UpdateManifest {
            require(validTag(tag, prefix))
            require(json.getInt("schemaVersion") == 1)
            require(json.getString("applicationId") == RELEASE_PACKAGE)
            val name = json.getString("versionName")
            require("$prefix$name" == tag)
            val version = json.getLong("versionCode")
            val minSdk = json.getInt("minSdk")
            val size = json.getLong("byteSize")
            val digest = json.getString("sha256")
            val notes = json.getString("releaseNotes")
            val url = json.getString("apkUrl")
            require(version in 1..Int.MAX_VALUE.toLong() && minSdk >= (if (prefix == SAMSUNG_TAG) 29 else 28))
            require(size in 1..MAX_APK)
            require(hexDigest.matches(digest) && notes.length <= 8_000)
            require(url == "$RELEASES/$tag/arete-data-lab.apk")
            return UpdateManifest(version, name, minSdk, notes, URI(url), size, digest)
        }
    }
}

internal data class ApkIdentity(
    val packageName: String, val versionCode: Long, val versionName: String?,
    val minSdk: Int, val signers: Set<String>
)

internal fun verifyIdentity(apk: ApkIdentity, installed: ApkIdentity, update: UpdateManifest, sdk: Int) {
    require(apk.packageName == installed.packageName && apk.packageName == RELEASE_PACKAGE) { "Чужой пакет APK" }
    require(apk.versionCode == update.versionCode && apk.versionCode > installed.versionCode &&
        apk.versionName == update.versionName) { "Неожиданная версия APK или попытка отката" }
    require(apk.minSdk == update.minSdk && apk.minSdk <= sdk) { "Несовместимая версия Android" }
    require(apk.signers.isNotEmpty() && apk.signers == installed.signers) { "Сертификат APK не совпадает" }
}

internal fun verifyDownload(size: Long, digest: String, update: UpdateManifest) {
    require(size == update.size && digest == update.sha256) { "Размер или SHA-256 APK не совпадает" }
}

internal suspend fun copyVerifiedApk(
    input: InputStream,
    output: OutputStream,
    update: UpdateManifest,
    progress: (Int) -> Unit = {}
) {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    val started = System.nanoTime()
    var bytes = 0L
    while (true) {
        currentCoroutineContext().ensureActive()
        check(System.nanoTime() - started < 5 * 60 * 1_000_000_000L) { "Время загрузки APK истекло" }
        val count = input.read(buffer)
        if (count < 0) break
        bytes += count
        require(bytes <= update.size) { "APK превышает объявленный размер" }
        digest.update(buffer, 0, count)
        output.write(buffer, 0, count)
        progress((bytes * 100 / update.size).toInt())
    }
    verifyDownload(bytes, digest.digest().hex(), update)
}

internal fun allowedRedirect(from: URI, to: URI): Boolean {
    if (to.scheme != "https" || to.port != -1 || to.userInfo != null || to.fragment != null) return false
    return from.host == "github.com" && to.host == "release-assets.githubusercontent.com" &&
        to.path.startsWith("/github-production-release-asset/")
}

internal fun manifestAssets(releases: JSONArray, prefix: String = STANDARD_TAG): List<Pair<String, URI>> = buildList {
    for (index in 0 until releases.length()) {
        val release = releases.getJSONObject(index)
        val tag = release.optString("tag_name")
        if (!validTag(tag, prefix) || release.optBoolean("draft", true) ||
            release.optBoolean("prerelease", true)) continue
        val assets = release.optJSONArray("assets") ?: continue
        val assetUrl = "$RELEASES/$tag/data-lab-update.json"
        if ((0 until assets.length()).any { i ->
                assets.optJSONObject(i)?.optString("browser_download_url") == assetUrl
            }) add(tag to URI(assetUrl))
    }
}

internal class UpdateClient(private val context: Context) {
    private val cache = File(context.cacheDir, "updates")
    private val ready get() = File(cache, "arete-data-lab.apk")

    suspend fun check(installed: Long, sdk: Int): UpdateManifest? {
        check(!BuildConfig.PRIVATE_COLLECTOR)
        // Releases are ordered newest first by GitHub. Review a bounded, dedicated tag list.
        for (page in 1..5) {
            val releases = JSONArray(text(URI("$RELEASE_API?per_page=50&page=$page")))
            val prefix = BuildConfig.UPDATE_TAG_PREFIX
            val candidates = manifestAssets(releases, prefix)
            if (candidates.isNotEmpty()) {
                return candidates.map { (tag, url) -> UpdateManifest.parse(JSONObject(text(url)), tag, prefix) }
                    .filter { it.versionCode > installed && it.minSdk <= sdk }
                    .maxByOrNull { it.versionCode }
            }
            if (releases.length() < 50) break
        }
        return null
    }

    suspend fun download(update: UpdateManifest, progress: (Int) -> Unit): File {
        check(!BuildConfig.PRIVATE_COLLECTOR)
        check(cache.isDirectory || cache.mkdirs())
        val partial = File.createTempFile("download-", ".apk", cache)
        try {
            transfer(update.url) { source ->
                partial.outputStream().buffered().use { output ->
                    copyVerifiedApk(source, output, update, progress)
                }
            }
            validateApk(partial, update)
            check(partial.renameTo(ready)) { "Не удалось сохранить проверенный APK" }
            return ready
        } finally {
            partial.delete()
        }
    }

    fun cleanup() {
        cache.listFiles()?.filter { it.name.startsWith("download-") || it == ready }?.forEach { it.delete() }
    }

    @Suppress("DEPRECATION")
    fun installIntent(apk: File, update: UpdateManifest): Intent {
        check(!BuildConfig.PRIVATE_COLLECTOR)
        val digest = MessageDigest.getInstance("SHA-256")
        apk.inputStream().use { file ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = file.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        verifyDownload(apk.length(), digest.digest().hex(), update)
        validateApk(apk, update)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", apk)
        return Intent(Intent.ACTION_INSTALL_PACKAGE, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .putExtra(Intent.EXTRA_RETURN_RESULT, true)
    }

    @Suppress("DEPRECATION")
    private fun validateApk(apk: File, update: UpdateManifest) {
        val pm = context.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val installed = pm.getPackageInfo(context.packageName, flags)
        val archive = pm.getPackageArchiveInfo(apk.absolutePath, flags)
            ?: error("Android не распознал APK")
        fun android.content.pm.PackageInfo.identity() = ApkIdentity(
            packageName, longVersionCode, versionName, applicationInfo?.minSdkVersion ?: -1,
            signingInfo?.apkContentsSigners.orEmpty().map { signature ->
                MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).hex()
            }.toSet()
        )
        verifyIdentity(archive.identity(), installed.identity(), update, android.os.Build.VERSION.SDK_INT)
    }

    private suspend fun text(uri: URI): String = transfer(uri) { input ->
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            require(output.size() + count <= MAX_METADATA) { "Слишком большой манифест" }
            output.write(buffer, 0, count)
        }
        output.toString(Charsets.UTF_8.name())
    }

    private suspend fun <T> transfer(initial: URI, read: suspend (InputStream) -> T): T {
        require(initial.scheme == "https" && initial.port == -1 && initial.userInfo == null &&
            (initial.toString().startsWith("$RELEASE_API?") || initial.toString().startsWith("$RELEASES/")))
        var uri = initial
        repeat(2) {
            currentCoroutineContext().ensureActive()
            val connection = uri.toURL().openConnection() as HttpsURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 12_000
                connection.readTimeout = 12_000
                connection.setRequestProperty("User-Agent", "ARETE-Data-Lab-Updater/1")
                connection.setRequestProperty("Accept-Encoding", "identity")
                connection.setRequestProperty("Accept", if (uri.host == "api.github.com") {
                    "application/vnd.github+json"
                } else "application/octet-stream")
                val status = connection.responseCode
                if (status in setOf(301, 302, 303, 307, 308)) {
                    val redirected = uri.resolve(connection.getHeaderField("Location") ?: error("Пустой редирект"))
                    check(allowedRedirect(uri, redirected)) { "Недоверенный адрес обновления" }
                    uri = redirected
                } else {
                    check(status == 200) { "GitHub вернул HTTP $status" }
                    return connection.inputStream.use { read(it) }
                }
            } finally {
                connection.disconnect()
            }
        }
        error("Слишком много перенаправлений")
    }
}

private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
