package com.metrowin.launcher.kdeconnect

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.math.BigInteger
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/**
 * Generates and loads a persistent self-signed RSA-2048 X.509 certificate (`CN=<deviceId>`)
 * in PKCS#12 (`filesDir/kdeconnect_cert.p12`), plus an unconditional [X509ExtendedKeyManager]
 * so Conscrypt/BoringSSL always sends our client certificate during KDE Connect v7 handshakes.
 */
object KdeCerts {
    private const val CERT_FILE = "kdeconnect_cert.p12"
    private const val ALIAS = "kdeconnect"
    private val STORE_PASS = "kdeconnect_local".toCharArray()

    data class IdentityCert(
        val keyStore: KeyStore,
        val certificate: X509Certificate,
        val privateKey: PrivateKey,
    )

    private val certLock = Any()

    fun loadOrCreateFile(certFile: File, deviceId: String): IdentityCert = synchronized(certLock) {
        if (certFile.exists() && certFile.length() > 0L) {
            runCatching {
                val ks = KeyStore.getInstance("PKCS12")
                FileInputStream(certFile).use { ks.load(it, STORE_PASS) }
                val key = ks.getKey(ALIAS, STORE_PASS) as? PrivateKey
                val cert = ks.getCertificate(ALIAS) as? X509Certificate
                if (key != null && cert != null && commonNameOf(cert) == deviceId) {
                    return@synchronized IdentityCert(ks, cert, key)
                }
            }
        }
        val created = generateSelfSignedRsa2048(deviceId)
        val ks = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry(ALIAS, created.second, STORE_PASS, arrayOf(created.first))
        }
        certFile.parentFile?.mkdirs()
        val tmp = File(certFile.parentFile, "${certFile.name}.tmp")
        FileOutputStream(tmp).use { ks.store(it, STORE_PASS) }
        if (certFile.exists()) certFile.delete()
        if (!tmp.renameTo(certFile)) tmp.copyTo(certFile, overwrite = true)
        IdentityCert(ks, created.first, created.second)
    }

    fun loadOrCreate(filesDir: File, deviceId: String): IdentityCert =
        loadOrCreateFile(File(filesDir, CERT_FILE), deviceId)

    fun createSslContext(identity: IdentityCert, expectedSha256: String? = null, onPeerCert: ((X509Certificate) -> Unit)? = null): SSLContext {
        val keyManager = UnconditionalKeyManager(ALIAS, identity.certificate, identity.privateKey)
        val trustManager = KdeTrustManager(expectedSha256, onPeerCert)
        return SSLContext.getInstance("TLSv1.2").apply {
            init(arrayOf(keyManager), arrayOf<TrustManager>(trustManager), SecureRandom())
        }
    }

    fun sha256Hex(cert: X509Certificate): String =
        sha256Hex(cert.encoded)

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString(":") { "%02X".format(it) }
    }

    fun verificationCode(localCert: X509Certificate, peerCert: X509Certificate): String {
        val a = localCert.publicKey.encoded
        val b = peerCert.publicKey.encoded
        val md = MessageDigest.getInstance("SHA-256")
        val first = if (compareUnsigned(a, b) >= 0) a else b
        val second = if (compareUnsigned(a, b) >= 0) b else a
        md.update(first)
        md.update(second)
        val digest = md.digest()
        return digest.take(4).joinToString("") { "%02X".format(it) }
    }

    fun commonNameOf(cert: X509Certificate): String? {
        val dn = cert.subjectX500Principal.name
        val match = Regex("(?:^|,)\\s*CN=([^,]+)").find(dn) ?: return null
        return match.groupValues[1].trim()
    }

    private fun compareUnsigned(a: ByteArray, b: ByteArray): Int {
        val min = minOf(a.size, b.size)
        for (i in 0 until min) {
            val d = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (d != 0) return d
        }
        return a.size - b.size
    }

    /**
     * Generates a genuine X.509 v3 RSA-2048 self-signed certificate using pure ASN.1 DER encoding,
     * requiring no hidden Android SDK classes or BouncyCastle dependency.
     */
    internal fun generateSelfSignedRsa2048(commonName: String): Pair<X509Certificate, PrivateKey> {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048, SecureRandom())
        val pair = kpg.generateKeyPair()

        val now = System.currentTimeMillis() - 86_400_000L
        // Keep expiry within UTCTime (< 2050) for strict X.509 v3 compatibility across all JVMs/OpenSSL builds.
        val notAfter = minOf(now + 20L * 365L * 86_400_000L, 2_493_072_000_000L) // <= ~2049
        val serial = BigInteger(63, SecureRandom()).abs().max(BigInteger.ONE)

        val sigAlgId = derSeq(
            derOid(1, 2, 840, 113549, 1, 1, 11), // sha256WithRSAEncryption
            byteArrayOf(0x05, 0x00), // NULL
        )
        val name = derSeq(
            derSet(
                derSeq(
                    derOid(2, 5, 4, 3), // id-at-commonName
                    derUtf8(commonName),
                ),
            ),
        )
        val validity = derSeq(derUtcTime(Date(now)), derUtcTime(Date(notAfter)))
        val version = derExplicit(0, derInt(BigInteger.valueOf(2))) // v3 = 2

        val tbs = derSeq(
            version,
            derInt(serial),
            sigAlgId,
            name,
            validity,
            name,
            pair.public.encoded,
        )

        val signature = Signature.getInstance("SHA256withRSA").run {
            initSign(pair.private)
            update(tbs)
            sign()
        }

        val fullCert = derSeq(
            tbs,
            sigAlgId,
            derBitString(signature),
        )
        val cf = CertificateFactory.getInstance("X.509")
        val cert = cf.generateCertificate(fullCert.inputStream()) as X509Certificate
        return cert to pair.private
    }

    private class UnconditionalKeyManager(
        private val alias: String,
        private val cert: X509Certificate,
        private val key: PrivateKey,
    ) : X509ExtendedKeyManager() {
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> = arrayOf(alias)
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String = alias
        override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?): String = alias
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> = arrayOf(alias)
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String = alias
        override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?): String = alias
        override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
            if (alias == this.alias) arrayOf(cert) else null
        override fun getPrivateKey(alias: String?): PrivateKey? =
            if (alias == this.alias) key else null
    }

    class PeerCertificateMismatchException(
        val expectedSha256: String,
        val actualSha256: String,
    ) : java.security.cert.CertificateException("Peer certificate mismatch for trusted device")

    private class KdeTrustManager(
        private val expectedSha256: String?,
        private val onPeerCert: ((X509Certificate) -> Unit)?,
    ) : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = check(chain)
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = check(chain)
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

        private fun check(chain: Array<out X509Certificate>?) {
            val leaf = chain?.firstOrNull() ?: throw java.security.cert.CertificateException("Empty peer certificate chain")
            val actual = sha256Hex(leaf)
            if (expectedSha256 != null && !expectedSha256.equals(actual, ignoreCase = true)) {
                throw PeerCertificateMismatchException(expectedSha256, actual)
            }
            onPeerCert?.invoke(leaf)
        }
    }

    // --- minimal ASN.1 DER primitives ---

    private fun derTlv(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val len = content.size
        when {
            len < 128 -> out.write(len)
            len < 256 -> { out.write(0x81); out.write(len) }
            else -> { out.write(0x82); out.write((len shr 8) and 0xFF); out.write(len and 0xFF) }
        }
        out.write(content)
        return out.toByteArray()
    }

    private fun derSeq(vararg items: ByteArray): ByteArray =
        derTlv(0x30, ByteArrayOutputStream().apply { items.forEach(::write) }.toByteArray())

    private fun derSet(vararg items: ByteArray): ByteArray =
        derTlv(0x31, ByteArrayOutputStream().apply { items.forEach(::write) }.toByteArray())

    private fun derExplicit(tagNo: Int, inner: ByteArray): ByteArray =
        derTlv(0xA0 or tagNo, inner)

    private fun derInt(value: BigInteger): ByteArray =
        derTlv(0x02, value.toByteArray())

    private fun derUtf8(text: String): ByteArray =
        derTlv(0x0C, text.toByteArray(StandardCharsets.UTF_8))

    private fun derBitString(bytes: ByteArray): ByteArray =
        derTlv(0x03, ByteArray(bytes.size + 1).also { it[0] = 0; bytes.copyInto(it, 1) })

    private fun derUtcTime(date: Date): ByteArray {
        val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return derTlv(0x17, fmt.format(date).toByteArray(StandardCharsets.US_ASCII))
    }

    private fun derOid(vararg arcs: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(arcs[0] * 40 + arcs[1])
        for (i in 2 until arcs.size) {
            var v = arcs[i]
            val stack = ArrayList<Int>()
            stack.add(v and 0x7F)
            v = v ushr 7
            while (v > 0) {
                stack.add((v and 0x7F) or 0x80)
                v = v ushr 7
            }
            for (j in stack.indices.reversed()) out.write(stack[j])
        }
        return derTlv(0x06, out.toByteArray())
    }
}
