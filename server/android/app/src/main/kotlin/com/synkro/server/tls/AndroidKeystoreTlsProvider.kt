package com.synkro.server.tls

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.synkro.server.core.server.tls.SingleAliasX509ExtendedKeyManager
import com.synkro.server.core.server.tls.SpkiFingerprint
import com.synkro.server.core.server.tls.TlsCertificateProvider
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Calendar
import java.util.Date
import javax.inject.Inject
import javax.inject.Singleton
import javax.net.ssl.KeyManager
import javax.security.auth.x500.X500Principal

/**
 * Android Keystore-backed ECDSA P-256 TLS 1.3 certificate manager (Task S-02 + IG-1 fix).
 *
 * Includes `KeyProperties.DIGEST_NONE` alongside SHA-256/384/512 so Android Conscrypt/BoringSSL
 * can perform raw `NONEwithECDSA` CertificateVerify signing during TLS 1.3 handshakes, and pins
 * `SingleAliasX509ExtendedKeyManager` strictly to `KEY_ALIAS` without calling
 * `KeyManagerFactory.init(androidKeyStore, null)`.
 */
@Singleton
class AndroidKeystoreTlsProvider @Inject constructor() : TlsCertificateProvider {
    private val keyStore: KeyStore by lazy { loadOrGenerateKeystore() }

    override val keyManagers: Array<KeyManager> by lazy {
        val privateKey = keyStore.getKey(KEY_ALIAS, null) as? PrivateKey
            ?: error("AndroidKeyStore missing PrivateKey for alias '$KEY_ALIAS'")
        val chain = keyStore.getCertificateChain(KEY_ALIAS)
            ?.mapNotNull { it as? X509Certificate }
            ?.takeIf { it.isNotEmpty() }
            ?.toTypedArray()
            ?: arrayOf(serverCertificate)
        arrayOf(
            SingleAliasX509ExtendedKeyManager(
                alias = KEY_ALIAS,
                privateKey = privateKey,
                certificateChain = chain,
            ),
        )
    }

    override val serverCertificate: X509Certificate by lazy {
        val cert = keyStore.getCertificate(KEY_ALIAS) as? X509Certificate
            ?: error("AndroidKeyStore missing X.509 certificate for alias '$KEY_ALIAS'")
        cert
    }

    override val spkiSha256: String by lazy {
        SpkiFingerprint.compute(serverCertificate)
    }

    @Synchronized
    private fun loadOrGenerateKeystore(): KeyStore {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        runCatching {
            if (ks.containsAlias(LEGACY_KEY_ALIAS_V1)) {
                ks.deleteEntry(LEGACY_KEY_ALIAS_V1)
            }
        }
        if (!ks.containsAlias(KEY_ALIAS)) {
            generateSelfSignedEcKeyPair()
            ks.load(null)
        }
        return ks
    }

    private fun generateSelfSignedEcKeyPair() {
        val now = Calendar.getInstance()
        val notBefore = Date(now.timeInMillis - ONE_DAY_MS)
        now.add(Calendar.YEAR, CERT_VALIDITY_YEARS)
        val notAfter = now.time

        val serial = BigInteger(128, SecureRandom()).abs()
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
        )
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(
                KeyProperties.DIGEST_NONE,
                KeyProperties.DIGEST_SHA256,
                KeyProperties.DIGEST_SHA384,
                KeyProperties.DIGEST_SHA512,
            )
            .setCertificateSubject(X500Principal("CN=Synkro Android Server"))
            .setCertificateSerialNumber(serial)
            .setCertificateNotBefore(notBefore)
            .setCertificateNotAfter(notAfter)
            .build()

        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
        kpg.initialize(spec)
        kpg.generateKeyPair()
    }

    companion object {
        const val ANDROID_KEYSTORE: String = "AndroidKeyStore"
        const val KEY_ALIAS: String = "synkro_server_tls_p256_v2"
        private const val LEGACY_KEY_ALIAS_V1: String = "synkro_server_tls_p256_v1"
        private const val CERT_VALIDITY_YEARS: Int = 10
        private const val ONE_DAY_MS: Long = 24L * 60L * 60L * 1000L
    }
}
