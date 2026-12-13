package io.github.chartedkey.arete.research.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import com.android.apksig.ApkVerifier
import java.io.File

internal data class ApkIdentity(
    val packageId: String,
    val version: InstalledBuild,
    val minSdk: Int,
    val signerDigest: String?,
)

internal fun validateCandidate(candidate: ApkIdentity, installed: ApkIdentity, release: SignedRelease,
                               trustedSigner: String, api: Int) {
    if (candidate.packageId != installed.packageId || candidate.signerDigest != installed.signerDigest ||
        candidate.signerDigest != trustedSigner || candidate.signerDigest != release.signerSha256 ||
        candidate.version != release.info.version || candidate.version.versionCode <= installed.version.versionCode ||
        candidate.minSdk != release.minSdk) fail(UpdateError.INVALID_APK)
    if (candidate.minSdk > api) fail(UpdateError.UNSUPPORTED_ANDROID)
}

internal class AndroidApks(private val context: Context) {
    private val manager = context.packageManager

    fun installed(): ApkIdentity = identity(manager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES))

    fun verify(file: File, release: SignedRelease, trustedSigner: String) {
        validateCandidate(readVerified(file, trustedSigner), installed(), release, trustedSigner, Build.VERSION.SDK_INT)
    }

    fun readVerified(file: File, trustedSigner: String): ApkIdentity {
        val result = try {
            ApkVerifier.Builder(file).setMinCheckedPlatformVersion(Build.VERSION.SDK_INT)
                .setMaxCheckedPlatformVersion(Build.VERSION.SDK_INT).build().verify()
        } catch (_: Exception) {
            fail(UpdateError.INVALID_APK)
        }
        val signer = result.signerCertificates.singleOrNull()?.encoded?.sha256()
        if (!result.isVerified || signer != trustedSigner) fail(UpdateError.INVALID_APK)
        // Android 9 can omit SigningInfo for an archive. The signer comes from the verified APK bytes.
        val archive = manager.getPackageArchiveInfo(file.path, 0) ?: fail(UpdateError.INVALID_APK)
        return identity(archive).copy(signerDigest = signer)
    }

    private fun identity(info: PackageInfo): ApkIdentity {
        val certificates = info.signingInfo?.apkContentsSigners.orEmpty()
        return ApkIdentity(info.packageName, InstalledBuild(info.versionName.orEmpty(), info.longVersionCode),
            checkNotNull(info.applicationInfo).minSdkVersion, certificates.singleOrNull()?.toByteArray()?.sha256())
    }
}
