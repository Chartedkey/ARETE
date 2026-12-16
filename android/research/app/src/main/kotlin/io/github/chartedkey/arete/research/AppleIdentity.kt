package io.github.chartedkey.arete.research

import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.net.Inet4Address
import java.net.Socket
import java.security.*
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import javax.net.ssl.SSLContext
import javax.net.ssl.X509ExtendedKeyManager

/** Minimal X.509 v3 encoding for a single IPv4 HTTPS endpoint. Signing and verification use JCA.
 * Only public certificates leave this function. The issuer key is never persisted or exported. */
internal object AppleIdentity {
    private fun der(type: Int, vararg parts: ByteArray): ByteArray {
        val n = parts.sumOf { it.size }
        require(n < 65536)
        val length = when {
            n < 128 -> byteArrayOf(n.toByte())
            n < 256 -> byteArrayOf(0x81.toByte(), n.toByte())
            else -> byteArrayOf(0x82.toByte(), (n shr 8).toByte(), n.toByte())
        }
        return parts.fold(byteArrayOf(type.toByte()) + length) { data, part -> data + part }
    }
    private fun seq(vararg parts: ByteArray) = der(48, *parts)
    private fun number(n: BigInteger) = der(2, n.toByteArray())
    private fun oid(vararg bytes: Int) = der(6, bytes.map { it.toByte() }.toByteArray())
    private val signature = seq(oid(42,134,72,206,61,4,3,2)) // ecdsa-with-SHA256
    private val yes = der(1, byteArrayOf(-1))
    private fun name(cn: String) = seq(der(49, seq(oid(85,4,3), der(12, cn.toByteArray()))))
    private fun extension(id: Int, value: ByteArray, critical: Boolean = false) =
        seq(oid(85,29,id), if (critical) yes else byteArrayOf(), der(4, value))
    private fun date(t: Instant) = der(23, DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'", java.util.Locale.US)
        .withZone(ZoneOffset.UTC).format(t).toByteArray())

    fun issue(ip: Inet4Address, publicKey: PublicKey): Array<X509Certificate> {
        val random = SecureRandom()
        val issuer = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"), random)
        }.generateKeyPair()
        val issuerName = name("ARETE Home " + BigInteger(64, random).toString(16))
        val identifier = sha256().digest(issuer.public.encoded).copyOf(20)
        val now = Instant.now()
        fun sign(ca: Boolean): X509Certificate {
            val key = if (ca) issuer.public else publicKey
            val extensions = if (ca) seq(
                extension(19, seq(yes, number(BigInteger.ZERO)), true),
                extension(15, der(3, byteArrayOf(1,6)), true),
                extension(14, der(4, identifier))
            ) else seq(
                extension(19, seq(), true),
                extension(15, der(3, byteArrayOf(7, -128)), true),
                extension(37, seq(oid(43,6,1,5,5,7,3,1))),
                extension(17, seq(der(135, ip.address))),
                extension(35, seq(der(128, identifier)))
            )
            val body = seq(der(160, number(BigInteger.valueOf(2))), number(BigInteger(152, random).add(BigInteger.ONE)),
                signature, issuerName, seq(date(now.minusSeconds(3600)), date(now.plusSeconds(180L * 86400))),
                if (ca) issuerName else name("ARETE Research"), key.encoded, der(163, extensions))
            val signed = Signature.getInstance("SHA256withECDSA").run {
                initSign(issuer.private)
                update(body)
                sign()
            }
            return decode(seq(body, signature, der(3, byteArrayOf(0), signed))).also { it.verify(issuer.public) }
        }
        return arrayOf(sign(false), sign(true))
    }

    fun decode(bytes: ByteArray) = CertificateFactory.getInstance("X.509")
        .generateCertificate(ByteArrayInputStream(bytes)) as X509Certificate

    fun context(chain: Array<X509Certificate>, key: PrivateKey): SSLContext {
        chain.forEach { it.checkValidity() }
        val manager = object : X509ExtendedKeyManager() {
            override fun chooseServerAlias(type: String, issuers: Array<out Principal>?, socket: Socket?) =
                if (type == "EC") "home" else null
            override fun getCertificateChain(alias: String?) = chain.clone()
            override fun getPrivateKey(alias: String?) = key
            override fun getServerAliases(type: String?, issuers: Array<out Principal>?) = arrayOf("home")
            override fun getClientAliases(type: String?, issuers: Array<out Principal>?): Array<String>? = null
            override fun chooseClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? = null
        }
        return SSLContext.getInstance("TLS").apply { init(arrayOf(manager), null, SecureRandom()) }
    }
}
