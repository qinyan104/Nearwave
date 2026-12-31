package com.hx.phonesync.security

import android.content.Context
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayInputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

data class LocalIdentity(
    val deviceId: String,
    val fingerprint: String,
    val certificate: X509Certificate,
    val privateKey: PrivateKey,
    val certPem: String
)

/**
 * Manages the phone's ECDSA P-256 identity certificate and pinned PC certificate.
 */
class DeviceIdentityManager(private val context: Context) {
    private val dir = File(context.filesDir, "phonesync_certs").apply { mkdirs() }
    private val certFile = File(dir, "device.crt.pem")
    private val keyFile = File(dir, "device.key.der")
    private val peerCertFile = File(dir, "pc.crt.pem")

    fun ensureLocalIdentity(commonName: String = "Redmi-K60"): LocalIdentity {
        if (certFile.exists() && keyFile.exists()) {
            val certPem = certFile.readText(Charsets.UTF_8)
            val cert = parseCertPem(certPem)
            val keyBytes = keyFile.readBytes()
            val priv = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(keyBytes))
            val fp = fingerprint(cert.encoded)
            return LocalIdentity(fp.take(12), fp, cert, priv, certPem)
        }

        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        val kp = kpg.generateKeyPair()

        val now = System.currentTimeMillis()
        val notBefore = Date(now - 5 * 60_000L)
        val notAfter = Date(now + 5L * 365 * 24 * 60 * 60_000L)
        val serial = BigInteger(128, SecureRandom())
        val subject = X500Name("CN=$commonName,O=PhoneSync-Local")

        val bcProvider = BouncyCastleProvider()
        val builder = JcaX509v3CertificateBuilder(subject, serial, notBefore, notAfter, subject, kp.public)
        val signer = JcaContentSignerBuilder("SHA256withECDSA").setProvider(bcProvider).build(kp.private)
        val cert = JcaX509CertificateConverter().setProvider(bcProvider).getCertificate(builder.build(signer))

        val certPem = toPem(cert.encoded)
        certFile.writeText(certPem, Charsets.UTF_8)
        keyFile.writeBytes(kp.private.encoded)

        val fp = fingerprint(cert.encoded)
        return LocalIdentity(fp.take(12), fp, cert, kp.private, certPem)
    }

    fun saveTrustedPcCert(certPem: String) {
        // Validate before persisting.
        parseCertPem(certPem)
        peerCertFile.writeText(certPem, Charsets.UTF_8)
    }

    fun loadTrustedPcCert(): X509Certificate? {
        if (!peerCertFile.exists()) return null
        return runCatching { parseCertPem(peerCertFile.readText(Charsets.UTF_8)) }.getOrNull()
    }

    fun clearTrustedPcCert() {
        if (peerCertFile.exists()) {
            peerCertFile.delete()
        }
    }

    fun buildPinnedSSLContext(local: LocalIdentity, trustedPcCert: X509Certificate): Pair<SSLContext, X509TrustManager> {
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        ks.setKeyEntry("device", local.privateKey, charArrayOf(), arrayOf(local.certificate))
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(ks, charArrayOf())
        }
        val expectedFp = fingerprint(trustedPcCert.encoded)
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) {
                verifyPinned(chain, expectedFp)
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
                verifyPinned(chain, expectedFp)
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf(trustedPcCert)
        }
        val ctx = SSLContext.getInstance("TLSv1.3").apply {
            init(kmf.keyManagers, arrayOf(tm), SecureRandom())
        }
        return ctx to tm
    }

    fun buildPairingSSLContext(): Pair<SSLContext, X509TrustManager> {
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val ctx = SSLContext.getInstance("TLSv1.3").apply {
            init(null, arrayOf(tm), SecureRandom())
        }
        return ctx to tm
    }

    private fun verifyPinned(chain: Array<out X509Certificate>, expectedFp: String) {
        if (chain.isEmpty()) throw SecurityException("Peer presented no certificate")
        val got = fingerprint(chain[0].encoded)
        if (got != expectedFp) {
            throw SecurityException("Peer fingerprint mismatch: got ${got.take(12)} want ${expectedFp.take(12)}")
        }
    }

    private fun parseCertPem(pem: String): X509Certificate {
        val cf = CertificateFactory.getInstance("X.509")
        return cf.generateCertificate(ByteArrayInputStream(pem.toByteArray(Charsets.UTF_8))) as X509Certificate
    }

    private fun toPem(der: ByteArray): String {
        val b64 = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der)
        return "-----BEGIN CERTIFICATE-----\n$b64\n-----END CERTIFICATE-----\n"
    }

    private fun fingerprint(der: ByteArray): String {
        return MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02x".format(it) }
    }
}
