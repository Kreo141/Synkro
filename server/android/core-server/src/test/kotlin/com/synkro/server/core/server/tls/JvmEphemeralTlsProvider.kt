package com.synkro.server.core.server.tls

import java.io.ByteArrayInputStream
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory

/**
 * Pure-JVM ephemeral ECDSA P-256 self-signed TLS certificate provider for unit & integration tests,
 * sharing the exact `EcSelfSignedCertGenerator` code path used by Android.
 */
class JvmEphemeralTlsProvider(
    commonName: String = "Synkro Test Server",
) : TlsCertificateProvider {
    private val keyPassword = CharArray(0)
    private val identity: EcTlsIdentity = EcSelfSignedCertGenerator.generate(
        commonName = commonName,
        validityDays = 365L,
        alias = TEST_ALIAS,
        password = keyPassword,
    )
    private val kmf: KeyManagerFactory

    internal val privateKey: PrivateKey
        get() = identity.privateKey

    init {
        val keyStore = KeyStore.getInstance("PKCS12").apply {
            ByteArrayInputStream(identity.pkcs12Bytes).use { input ->
                load(input, keyPassword)
            }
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
        get() = identity.certificate

    override val spkiSha256: String by lazy {
        SpkiFingerprint.compute(identity.certificate)
    }

    companion object {
        private const val TEST_ALIAS: String = "synkro-test-tls"
    }
}
