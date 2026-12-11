package com.synkro.server.tls

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import com.synkro.server.core.server.tls.EcSelfSignedCertGenerator
import com.synkro.server.core.server.tls.EcTlsIdentity
import com.synkro.server.core.server.tls.SingleAliasX509ExtendedKeyManager
import com.synkro.server.core.server.tls.SpkiFingerprint
import com.synkro.server.core.server.tls.TlsCertificateProvider
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyStore
import java.security.cert.X509Certificate
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton
import javax.net.ssl.KeyManager

/**
 * Hardware-backed AndroidKeyStore AES-256-GCM wrapped ECDSA P-256 TLS 1.3 certificate provider
 * (Task S-02 + IG-1 real-device hardening).
 *
 * Generates a standard ECDSA P-256 PKCS12 identity and encrypts it at rest inside
 * `context.noBackupFilesDir` using a persistent hardware-backed AES-256-GCM master wrapping key
 * in `AndroidKeyStore`. On startup, unwraps the PKCS12 blob into memory and serves it to
 * Android Conscrypt via `SingleAliasX509ExtendedKeyManager`, eliminating OEM KeyMint/StrongBox
 * `CryptoUpcalls` TLS 1.3 handshake incompatibilities while keeping zero plaintext private keys
 * on disk and maintaining a stable SPKI fingerprint across app restarts and device reboots.
 */
@Singleton
class AndroidKeystoreTlsProvider @Inject constructor(
    @ApplicationContext private val context: Context,
) : TlsCertificateProvider {
    private val identity: EcTlsIdentity by lazy { loadOrGenerateIdentity() }

    override val keyManagers: Array<KeyManager> by lazy {
        arrayOf(
            SingleAliasX509ExtendedKeyManager(
                alias = TLS_ALIAS,
                privateKey = identity.privateKey,
                certificateChain = arrayOf(identity.certificate),
            ),
        )
    }

    override val serverCertificate: X509Certificate
        get() = identity.certificate

    override val spkiSha256: String by lazy {
        SpkiFingerprint.compute(identity.certificate)
    }

    @Synchronized
    private fun loadOrGenerateIdentity(): EcTlsIdentity {
        cleanupLegacyKeystoreEntries()
        val wrappingKey = getOrCreateWrappingKey()
        val encryptedFile = File(context.noBackupFilesDir, ENCRYPTED_PKCS12_FILENAME)

        if (encryptedFile.isFile) {
            val loaded = runCatching {
                val blob = encryptedFile.readBytes()
                val plaintextPkcs12 = decryptEnvelope(wrappingKey, blob)
                EcSelfSignedCertGenerator.loadFromPkcs12(
                    bytes = plaintextPkcs12,
                    alias = TLS_ALIAS,
                    password = CharArray(0),
                )
            }.onFailure { ex ->
                Log.w(TAG, "Encrypted TLS identity unreadable or corrupt; regenerating", ex)
            }.getOrNull()

            if (loaded != null) {
                return loaded
            }
        }

        val fresh = EcSelfSignedCertGenerator.generate(
            commonName = "Synkro Android Server",
            validityDays = CERT_VALIDITY_DAYS,
            alias = TLS_ALIAS,
            password = CharArray(0),
        )
        val envelope = encryptEnvelope(wrappingKey, fresh.pkcs12Bytes)
        writeAtomically(encryptedFile, envelope)
        return fresh
    }

    private fun cleanupLegacyKeystoreEntries() {
        runCatching {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            for (legacyAlias in LEGACY_KEY_ALIASES) {
                if (ks.containsAlias(legacyAlias)) {
                    ks.deleteEntry(legacyAlias)
                }
            }
        }
    }

    private fun getOrCreateWrappingKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(WRAP_KEY_ALIAS, null) as? SecretKey
        if (existing != null) {
            return existing
        }

        val spec = KeyGenParameterSpec.Builder(
            WRAP_KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    private fun encryptEnvelope(wrappingKey: SecretKey, plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, wrappingKey)
        val iv = cipher.iv
        require(iv.size in 1..255) { "Unexpected AES-GCM IV length: ${iv.size}" }
        val ciphertextWithTag = cipher.doFinal(plaintext)

        return ByteArrayOutputStream(2 + iv.size + ciphertextWithTag.size).use { out ->
            out.write(ENVELOPE_FORMAT_VERSION)
            out.write(iv.size)
            out.write(iv)
            out.write(ciphertextWithTag)
            out.toByteArray()
        }
    }

    private fun decryptEnvelope(wrappingKey: SecretKey, blob: ByteArray): ByteArray {
        require(blob.size > 2 + GCM_TAG_BYTES) { "Encrypted TLS identity blob too short" }
        val version = blob[0].toInt() and 0xFF
        require(version == ENVELOPE_FORMAT_VERSION) { "Unsupported TLS envelope version: $version" }
        val ivLen = blob[1].toInt() and 0xFF
        require(ivLen in 12..32 && blob.size > 2 + ivLen + GCM_TAG_BYTES) {
            "Invalid AES-GCM IV length in TLS envelope: $ivLen"
        }

        val iv = blob.copyOfRange(2, 2 + ivLen)
        val ciphertextWithTag = blob.copyOfRange(2 + ivLen, blob.size)
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, wrappingKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(ciphertextWithTag)
    }

    private fun writeAtomically(target: File, data: ByteArray) {
        val parent = target.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeBytes(data)
        if (!tmp.renameTo(target)) {
            target.writeBytes(data)
            runCatching { tmp.delete() }
        }
    }

    companion object {
        private const val TAG: String = "AndroidKeystoreTls"
        const val ANDROID_KEYSTORE: String = "AndroidKeyStore"
        const val WRAP_KEY_ALIAS: String = "synkro_server_tls_wrap_aes256_v1"
        const val TLS_ALIAS: String = "synkro_tls"
        const val ENCRYPTED_PKCS12_FILENAME: String = "synkro_server_tls_p256_v3.p12.enc"
        private val LEGACY_KEY_ALIASES: List<String> = listOf(
            "synkro_server_tls_p256_v1",
            "synkro_server_tls_p256_v2",
        )
        private const val CERT_VALIDITY_DAYS: Long = 3650L
        private const val AES_GCM_TRANSFORMATION: String = "AES/GCM/NoPadding"
        private const val ENVELOPE_FORMAT_VERSION: Int = 1
        private const val GCM_TAG_BITS: Int = 128
        private const val GCM_TAG_BYTES: Int = 16
    }
}
