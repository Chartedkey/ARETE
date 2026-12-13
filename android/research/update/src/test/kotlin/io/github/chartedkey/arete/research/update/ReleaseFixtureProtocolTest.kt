package io.github.chartedkey.arete.research.update

import java.io.File
import java.security.KeyFactory
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test

class ReleaseFixtureProtocolTest {
    @Test fun verifiesBothSignedDryRunIndicesAndTheirRenewals() {
        val path = System.getenv("ARETE_DRY_INDEX_DIR")
        assumeNotNull(path)
        val folder = File(checkNotNull(path))
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(File(folder, "spki.der").readBytes()))
        val updater = SignedIndex("io.github.chartedkey.arete.research", mapOf("research-index-1" to key as ECPublicKey))
        for ((channel, code) in listOf(UpdateChannel.TEST to 1L, UpdateChannel.STABLE to 2L)) {
            val first = updater.verify(File(folder, "${channel.wire}.json").readBytes(), channel, Instant.parse("2026-12-14T00:00:00Z"))
            val renewed = updater.verify(File(folder, "${channel.wire}-renewed.json").readBytes(), channel, Instant.parse("2027-01-07T00:00:00Z"))
            assertEquals(code, first.info.version.versionCode)
            assertEquals(first.info.version, renewed.info.version)
            assertEquals(first.sha256, renewed.sha256)
            assertEquals(first.signerSha256, renewed.signerSha256)
            assertEquals(2L, renewed.sequence)
        }
    }
}
