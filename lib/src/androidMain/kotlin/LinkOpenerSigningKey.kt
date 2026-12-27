package dev.brahmkshatriya.linkopener

import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec

/**
 * Persistent RSA-2048 signing key and self-signed X.509v3 certificate used to sign on-device
 * helper APKs so updates preserve the same signer identity across installs.
 */
public class LinkOpenerSigningKey(
    public val privateKey: PrivateKey,
    public val certificate: X509Certificate,
) {
    public companion object {
        /**
         * Loads an existing PKCS#8 private key and DER X.509 certificate from [privateKeyFile] and
         * [certFile], or generates and persists a new RSA-2048 pair if either file is missing or unreadable.
         */
        public fun loadOrCreate(
            privateKeyFile: File,
            certFile: File,
            commonName: String = "Link Opener",
        ): LinkOpenerSigningKey {
            loadExisting(privateKeyFile, certFile)?.let { return it }

            val generator = KeyPairGenerator.getInstance("RSA")
            generator.initialize(2048)
            val keyPair = generator.generateKeyPair()
            val certDer = buildSelfSignedX509CertificateDer(
                publicKeySpki = keyPair.public.encoded,
                privateKey = keyPair.private,
                commonName = commonName,
            )
            val cert = certDer.inputStream().use { input ->
                CertificateFactory.getInstance("X.509").generateCertificate(input) as X509Certificate
            }

            privateKeyFile.parentFile?.mkdirs()
            certFile.parentFile?.mkdirs()
            privateKeyFile.writeBytes(keyPair.private.encoded)
            certFile.writeBytes(cert.encoded)
            return LinkOpenerSigningKey(keyPair.private, cert)
        }

        private fun loadExisting(privateKeyFile: File, certFile: File): LinkOpenerSigningKey? {
            if (!privateKeyFile.isFile || !certFile.isFile) return null
            return try {
                val keySpec = PKCS8EncodedKeySpec(privateKeyFile.readBytes())
                val privateKey = KeyFactory.getInstance("RSA").generatePrivate(keySpec)
                val cert = certFile.inputStream().use { input ->
                    CertificateFactory.getInstance("X.509").generateCertificate(input) as X509Certificate
                }
                LinkOpenerSigningKey(privateKey, cert)
            } catch (_: Throwable) {
                null
            }
        }
    }
}

private fun buildSelfSignedX509CertificateDer(
    publicKeySpki: ByteArray,
    privateKey: PrivateKey,
    commonName: String,
): ByteArray {
    // OID 1.2.840.113549.1.1.11 (sha256WithRSAEncryption)
    val algId = derSeq(
        derOid(0x2A, 0x86, 0x48, 0x86, 0xF7, 0x0D, 0x01, 0x01, 0x0B),
        byteArrayOf(0x05, 0x00), // NULL
    )
    // CN=<commonName> (OID 2.5.4.3)
    val name = derSeq(
        derTag(
            0x31,
            derSeq(
                derOid(0x55, 0x04, 0x03),
                derTag(0x0C, commonName.toByteArray(Charsets.UTF_8)),
            ),
        ),
    )
    val validity = derSeq(
        derTag(0x17, "240101000000Z".toByteArray(Charsets.US_ASCII)), // UTCTime 2024-01-01
        derTag(0x18, "20990101000000Z".toByteArray(Charsets.US_ASCII)), // GeneralizedTime 2099-01-01
    )
    val serial = derInteger(BigInteger.ONE)
    val version = derTag(0xA0, derInteger(BigInteger.valueOf(2))) // v3

    val tbsCert = derSeq(
        version,
        serial,
        algId,
        name, // issuer
        validity,
        name, // subject
        publicKeySpki,
    )

    val signature = Signature.getInstance("SHA256withRSA").run {
        initSign(privateKey)
        update(tbsCert)
        sign()
    }
    val bitStringSig = derTag(0x03, byteArrayOf(0x00) + signature)
    return derSeq(tbsCert, algId, bitStringSig)
}

private fun derSeq(vararg items: ByteArray): ByteArray {
    val body = ByteArrayOutputStream()
    for (item in items) body.write(item)
    return derTag(0x30, body.toByteArray())
}

private fun derOid(vararg bytes: Int): ByteArray =
    derTag(0x06, ByteArray(bytes.size) { bytes[it].toByte() })

private fun derInteger(value: BigInteger): ByteArray =
    derTag(0x02, value.toByteArray())

private fun derTag(tag: Int, content: ByteArray): ByteArray {
    val out = ByteArrayOutputStream(2 + content.size)
    out.write(tag)
    val len = content.size
    when {
        len < 0x80 -> out.write(len)
        len <= 0xFF -> {
            out.write(0x81)
            out.write(len)
        }
        len <= 0xFFFF -> {
            out.write(0x82)
            out.write(len ushr 8)
            out.write(len and 0xFF)
        }
        else -> {
            out.write(0x83)
            out.write(len ushr 16)
            out.write((len ushr 8) and 0xFF)
            out.write(len and 0xFF)
        }
    }
    out.write(content)
    return out.toByteArray()
}
