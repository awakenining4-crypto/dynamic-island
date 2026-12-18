package com.mai.dynamicisland

import com.android.apksig.ApkSigner
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec

/**
 * Generates and persists a local RSA-2048 signing keypair + self-signed X.509 v3 certificate
 * in app-private storage (no hardcoded keys), and signs APKs with v1 + v2 + v3 via apksig.
 */
object LocalSigner {
    data class SigningIdentity(val privateKey: PrivateKey, val certificate: X509Certificate)

    @Synchronized
    fun getOrCreateIdentity(dir: File): SigningIdentity {
        dir.mkdirs()
        val keyFile = File(dir, "cloner_key.pk8")
        val certFile = File(dir, "cloner_cert.der")
        if (keyFile.exists() && certFile.exists()) {
            try {
                val kf = KeyFactory.getInstance("RSA")
                val priv = kf.generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
                val cf = CertificateFactory.getInstance("X.509")
                val cert = cf.generateCertificate(ByteArrayInputStream(certFile.readBytes())) as X509Certificate
                return SigningIdentity(priv, cert)
            } catch (_: Exception) {
                keyFile.delete()
                certFile.delete()
            }
        }
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048, SecureRandom())
        val kp = kpg.generateKeyPair()
        val certDer = buildSelfSignedX509Der(kp, "Dynamic Island Cloner")
        val cf = CertificateFactory.getInstance("X.509")
        val cert = cf.generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
        keyFile.writeBytes(kp.private.encoded)
        certFile.writeBytes(certDer)
        return SigningIdentity(kp.private, cert)
    }

    fun signApk(inputApk: File, outputApk: File, identity: SigningIdentity) {
        val signerConfig = ApkSigner.SignerConfig.Builder(
            "CLONER",
            identity.privateKey,
            listOf(identity.certificate)
        ).build()

        ApkSigner.Builder(listOf(signerConfig))
            .setInputApk(inputApk)
            .setOutputApk(outputApk)
            .setMinSdkVersion(21)
            .setV1SigningEnabled(true)
            .setV2SigningEnabled(true)
            .setV3SigningEnabled(true)
            .setV4SigningEnabled(false)
            .setAlignmentPreserved(true)
            .setLibraryPageAlignmentBytes(16384)
            .setCreatedBy("Dynamic Island Cloner")
            .build()
            .sign()
    }

    /**
     * Pure-Kotlin DER/ASN.1 self-signed X.509 v3 certificate builder (works on Android 6-16 & JVM).
     */
    internal fun buildSelfSignedX509Der(kp: KeyPair, commonName: String): ByteArray {
        val sha256WithRsaOid = derOid(intArrayOf(1, 2, 840, 113549, 1, 1, 11))
        val algId = derSeq(sha256WithRsaOid, derNull())

        val serial = BigInteger(64, SecureRandom()).abs().let { if (it == BigInteger.ZERO) BigInteger.ONE else it }
        val cnOid = derOid(intArrayOf(2, 5, 4, 3))
        val name = derSeq(derSet(derSeq(cnOid, derUtf8(commonName))))

        // Validity: 2024-01-01 to 2074-01-01 (GeneralizedTime for >=2050, UTCTime for <2050)
        val validity = derSeq(
            derTag(0x17, "240101000000Z".toByteArray(StandardCharsets.US_ASCII)),
            derTag(0x18, "20740101000000Z".toByteArray(StandardCharsets.US_ASCII))
        )

        val versionV3 = derTag(0xA0, derInt(BigInteger.valueOf(2)))
        val spki = kp.public.encoded // Already a DER SubjectPublicKeyInfo SEQUENCE

        val tbs = derSeq(
            versionV3,
            derInt(serial),
            algId,
            name,
            validity,
            name,
            spki
        )

        val sig = Signature.getInstance("SHA256withRSA")
        sig.initSign(kp.private)
        sig.update(tbs)
        val sigBytes = sig.sign()

        return derSeq(tbs, algId, derBitString(sigBytes))
    }

    private fun derLen(len: Int): ByteArray = when {
        len < 0x80 -> byteArrayOf(len.toByte())
        len < 0x100 -> byteArrayOf(0x81.toByte(), len.toByte())
        len < 0x10000 -> byteArrayOf(0x82.toByte(), (len shr 8).toByte(), len.toByte())
        else -> byteArrayOf(0x83.toByte(), (len shr 16).toByte(), (len shr 8).toByte(), len.toByte())
    }

    private fun derTag(tag: Int, content: ByteArray): ByteArray {
        val l = derLen(content.size)
        return ByteArray(1 + l.size + content.size).also {
            it[0] = tag.toByte()
            System.arraycopy(l, 0, it, 1, l.size)
            System.arraycopy(content, 0, it, 1 + l.size, content.size)
        }
    }

    private fun derSeq(vararg items: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (i in items) out.write(i)
        return derTag(0x30, out.toByteArray())
    }

    private fun derSet(vararg items: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (i in items) out.write(i)
        return derTag(0x31, out.toByteArray())
    }

    private fun derNull(): ByteArray = byteArrayOf(0x05, 0x00)

    private fun derInt(v: BigInteger): ByteArray = derTag(0x02, v.toByteArray())

    private fun derUtf8(s: String): ByteArray = derTag(0x0C, s.toByteArray(StandardCharsets.UTF_8))

    private fun derBitString(bytes: ByteArray): ByteArray {
        val content = ByteArray(bytes.size + 1)
        content[0] = 0 // 0 unused bits
        System.arraycopy(bytes, 0, content, 1, bytes.size)
        return derTag(0x03, content)
    }

    private fun derOid(nodes: IntArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(nodes[0] * 40 + nodes[1])
        for (i in 2 until nodes.size) {
            var v = nodes[i]
            val stack = IntArray(6)
            var n = 0
            stack[n++] = v and 0x7F
            v = v ushr 7
            while (v > 0) {
                stack[n++] = (v and 0x7F) or 0x80
                v = v ushr 7
            }
            for (j in n - 1 downTo 0) out.write(stack[j])
        }
        return derTag(0x06, out.toByteArray())
    }
}
