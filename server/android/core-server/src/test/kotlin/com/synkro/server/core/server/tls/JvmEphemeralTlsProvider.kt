package com.synkro.server.core.server.tls

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Date
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory

/**
 * Pure-JVM ephemeral ECDSA P-256 self-signed TLS certificate provider for unit & integration tests.
 */
class JvmEphemeralTlsProvider(
    commonName: String = "Synkro Test Server",
) : TlsCertificateProvider {
    private val keyPassword = CharArray(0)
    private val cert: X509Certificate
    private val kmf: KeyManagerFactory
    internal val privateKey: PrivateKey

    init {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        val keyPair = kpg.generateKeyPair()
        privateKey = keyPair.private

        val now = Instant.now()
        val subject = X500Name("CN=$commonName")
        val serial = BigInteger(128, SecureRandom()).abs()
        val certBuilder = JcaX509v3CertificateBuilder(
            subject,
            serial,
            Date.from(now.minus(1, ChronoUnit.DAYS)),
            Date.from(now.plus(365, ChronoUnit.DAYS)),
            subject,
            keyPair.public,
        )
        val signer = JcaContentSignerBuilder("SHA256withECDSA").build(keyPair.private)
        cert = JcaX509CertificateConverter().getCertificate(certBuilder.build(signer))

        val keyStore = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry("synkro-test-tls", keyPair.private, keyPassword, arrayOf(cert))
        }
        kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore, keyPassword)
        }
    }

    val keyManagerFactory: KeyManagerFactory
        get() = kmf

    override val keyManagers: Array<KeyManager>
        get() = kmf.keyManagers

    override val serverCertificate: X509Certificate
        get() = cert

    override val spkiSha256: String by lazy {
        SpkiFingerprint.compute(cert)
    }
}
