package com.synkro.server.core.server.tls

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Collections
import java.util.Date

/**
 * In-memory ECDSA P-256 TLS server identity and its serialized PKCS12 representation.
 */
data class EcTlsIdentity(
    val privateKey: PrivateKey,
    val certificate: X509Certificate,
    val pkcs12Bytes: ByteArray,
) {
    val spkiSha256: String
        get() = SpkiFingerprint.compute(certificate)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EcTlsIdentity) return false
        return privateKey == other.privateKey &&
            certificate == other.certificate &&
            pkcs12Bytes.contentEquals(other.pkcs12Bytes)
    }

    override fun hashCode(): Int {
        var result = privateKey.hashCode()
        result = 31 * result + certificate.hashCode()
        result = 31 * result + pkcs12Bytes.contentHashCode()
        return result
    }
}

/**
 * Pure-JVM & Android-safe ECDSA P-256 self-signed X.509 certificate and PKCS12 generator.
 *
 * Intentionally avoids `.setProvider("BC")` so platform JCA (OpenJDK SunEC on JVM,
 * Conscrypt/AndroidOpenSSL on Android API 29-35) performs signing cleanly without
 * conflicting with Android's stripped internal BouncyCastle provider.
 */
object EcSelfSignedCertGenerator {
    const val DEFAULT_ALIAS: String = "synkro_tls"
    private const val KEYSTORE_TYPE_PKCS12: String = "PKCS12"

    fun generate(
        commonName: String = "Synkro Android Server",
        validityDays: Long = 3650L,
        alias: String = DEFAULT_ALIAS,
        password: CharArray = CharArray(0),
    ): EcTlsIdentity {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        val keyPair = kpg.generateKeyPair()

        val now = Instant.now()
        val subject = X500Name("CN=$commonName")
        val serial = BigInteger(128, SecureRandom()).abs()
        val certBuilder = JcaX509v3CertificateBuilder(
            subject,
            serial,
            Date.from(now.minus(1, ChronoUnit.DAYS)),
            Date.from(now.plus(validityDays, ChronoUnit.DAYS)),
            subject,
            keyPair.public,
        )
        val signer = JcaContentSignerBuilder("SHA256withECDSA").build(keyPair.private)
        val certificate = JcaX509CertificateConverter().getCertificate(certBuilder.build(signer))

        val keyStore = KeyStore.getInstance(KEYSTORE_TYPE_PKCS12).apply {
            load(null, null)
            setKeyEntry(alias, keyPair.private, password, arrayOf(certificate))
        }
        val pkcs12Bytes = ByteArrayOutputStream().use { out ->
            keyStore.store(out, password)
            out.toByteArray()
        }

        return EcTlsIdentity(
            privateKey = keyPair.private,
            certificate = certificate,
            pkcs12Bytes = pkcs12Bytes,
        )
    }

    fun loadFromPkcs12(
        bytes: ByteArray,
        alias: String = DEFAULT_ALIAS,
        password: CharArray = CharArray(0),
    ): EcTlsIdentity {
        val keyStore = KeyStore.getInstance(KEYSTORE_TYPE_PKCS12)
        ByteArrayInputStream(bytes).use { input ->
            keyStore.load(input, password)
        }
        val resolvedAlias = if (keyStore.containsAlias(alias)) {
            alias
        } else {
            Collections.list(keyStore.aliases()).firstOrNull { keyStore.isKeyEntry(it) }
                ?: error("PKCS12 store contains no key entries")
        }

        val privateKey = keyStore.getKey(resolvedAlias, password) as? PrivateKey
            ?: error("PKCS12 store missing PrivateKey for alias '$resolvedAlias'")
        val certificate = keyStore.getCertificate(resolvedAlias) as? X509Certificate
            ?: error("PKCS12 store missing X509Certificate for alias '$resolvedAlias'")

        return EcTlsIdentity(
            privateKey = privateKey,
            certificate = certificate,
            pkcs12Bytes = bytes.copyOf(),
        )
    }
}
