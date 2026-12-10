package com.synkro.server.tls

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.synkro.server.core.server.auth.AuthCrypto
import com.synkro.server.core.server.auth.JwtSigningKeyProvider
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Android Keystore-backed ECDSA P-256 JWT signing key provider (ES256) for Task S-04.
 * Kept separate from the TLS certificate key alias for cryptographic key separation.
 */
@Singleton
class AndroidKeystoreJwtKeyProvider @Inject constructor() : JwtSigningKeyProvider {
    private val keyStore: KeyStore by lazy { loadOrGenerate() }

    private val privateKey: PrivateKey
        get() = keyStore.getKey(KEY_ALIAS, null) as? PrivateKey
            ?: error("AndroidKeyStore missing JWT signing private key '$KEY_ALIAS'")

    private val publicKey: PublicKey
        get() = keyStore.getCertificate(KEY_ALIAS)?.publicKey
            ?: error("AndroidKeyStore missing JWT signing public key '$KEY_ALIAS'")

    override fun signEs256(signingInput: ByteArray): ByteArray {
        val signature = Signature.getInstance("SHA256withECDSA")
        signature.initSign(privateKey)
        signature.update(signingInput)
        return AuthCrypto.ecdsaDerToP1363(signature.sign(), componentSizeBytes = 32)
    }

    override fun verifyEs256(signingInput: ByteArray, p1363Signature: ByteArray): Boolean {
        if (p1363Signature.size != 64) return false
        return runCatching {
            val der = AuthCrypto.ecdsaP1363ToDer(p1363Signature)
            val signature = Signature.getInstance("SHA256withECDSA")
            signature.initVerify(publicKey)
            signature.update(signingInput)
            signature.verify(der)
        }.getOrDefault(false)
    }

    @Synchronized
    private fun loadOrGenerate(): KeyStore {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (!ks.containsAlias(KEY_ALIAS)) {
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
            )
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .build()
            val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
            kpg.initialize(spec)
            kpg.generateKeyPair()
            ks.load(null)
        }
        return ks
    }

    companion object {
        private const val ANDROID_KEYSTORE: String = "AndroidKeyStore"
        const val KEY_ALIAS: String = "synkro_jwt_es256_v1"
    }
}
