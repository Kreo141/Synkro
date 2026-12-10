package com.synkro.server.core.server.auth

import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/**
 * Abstraction for ES256 (ECDSA P-256 + SHA-256) JWT signing and verification.
 * Implemented by AndroidKeystoreJwtKeyProvider in :app and JvmEphemeralJwtKeyProvider on JVM.
 */
interface JwtSigningKeyProvider {
    /** Returns a 64-byte IEEE P1363 (r || s) ES256 signature over [signingInput]. */
    fun signEs256(signingInput: ByteArray): ByteArray

    /** Verifies a 64-byte IEEE P1363 (r || s) ES256 signature over [signingInput]. */
    fun verifyEs256(signingInput: ByteArray, p1363Signature: ByteArray): Boolean
}

/**
 * Pure-JVM ECDSA P-256 signing key provider (used in unit tests and non-Android JVM harnesses).
 */
class JvmEphemeralJwtKeyProvider(
    private val keyPair: KeyPair = generateP256KeyPair(),
) : JwtSigningKeyProvider {
    override fun signEs256(signingInput: ByteArray): ByteArray {
        val signature = Signature.getInstance("SHA256withECDSA")
        signature.initSign(keyPair.private)
        signature.update(signingInput)
        return AuthCrypto.ecdsaDerToP1363(signature.sign(), componentSizeBytes = 32)
    }

    override fun verifyEs256(signingInput: ByteArray, p1363Signature: ByteArray): Boolean {
        if (p1363Signature.size != 64) return false
        return runCatching {
            val der = AuthCrypto.ecdsaP1363ToDer(p1363Signature)
            val signature = Signature.getInstance("SHA256withECDSA")
            signature.initVerify(keyPair.public)
            signature.update(signingInput)
            signature.verify(der)
        }.getOrDefault(false)
    }

    companion object {
        fun generateP256KeyPair(): KeyPair {
            val kpg = KeyPairGenerator.getInstance("EC")
            kpg.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
            return kpg.generateKeyPair()
        }
    }
}

/**
 * Pure-JVM / Android API 29+ compatible Ed25519 signature verifier backed by BouncyCastle
 * (works identically on Android API 29-32 where Conscrypt lacks JCA Ed25519 as well as API 33+/JVM).
 */
object Ed25519Verifier {
    // Canonical 12-byte ASN.1 DER SubjectPublicKeyInfo prefix for Ed25519 (OID 1.3.101.112)
    private val ED25519_SPKI_PREFIX = byteArrayOf(
        0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00,
    )

    /**
     * Decodes a client Ed25519 public key accepting both:
     * - Raw 32-byte key encoded in base64url (canonical contract format), and
     * - 44-byte X.509 SPKI DER key encoded in base64/base64url (e.g., JCA / OpenSSL fixtures).
     */
    fun extractRawPublicKey32(encodedKey: String): ByteArray? {
        val raw = AuthCrypto.decodeFlexibleBase64(encodedKey) ?: return null
        return when {
            raw.size == 32 -> raw
            raw.size == 44 && raw.copyOfRange(0, 12).contentEquals(ED25519_SPKI_PREFIX) ->
                raw.copyOfRange(12, 44)
            else -> null
        }
    }

    fun isValidPublicKey(encodedKey: String): Boolean = extractRawPublicKey32(encodedKey) != null

    fun verify(
        encodedPublicKey: String,
        messageBytes: ByteArray,
        signatureB64Url: String,
    ): Boolean {
        val rawPub = extractRawPublicKey32(encodedPublicKey) ?: return false
        val sigBytes = AuthCrypto.decodeFlexibleBase64(signatureB64Url) ?: return false
        if (sigBytes.size != 64) return false

        return runCatching {
            val signer = Ed25519Signer()
            signer.init(false, Ed25519PublicKeyParameters(rawPub, 0))
            signer.update(messageBytes, 0, messageBytes.size)
            signer.verifySignature(sigBytes)
        }.getOrDefault(false)
    }
}

object AuthCrypto {
    private val secureRandom = SecureRandom()
    private val base32Alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789" // Crockford-safe 32 chars

    fun randomBytes(length: Int): ByteArray = ByteArray(length).also { secureRandom.nextBytes(it) }

    fun randomBase64Url(numBytes: Int): String = encodeBase64Url(randomBytes(numBytes))

    fun randomBase32Code(length: Int = 8): String {
        val bytes = randomBytes(length)
        return buildString(length) {
            for (b in bytes) {
                append(base32Alphabet[(b.toInt() and 0xFF) % base32Alphabet.length])
            }
        }
    }

    fun encodeBase64Url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun decodeBase64Url(input: String): ByteArray? =
        runCatching { Base64.getUrlDecoder().decode(input) }.getOrNull()

    fun decodeFlexibleBase64(input: String): ByteArray? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return null
        return runCatching { Base64.getUrlDecoder().decode(trimmed) }.getOrNull()
            ?: runCatching { Base64.getDecoder().decode(trimmed) }.getOrNull()
    }

    fun sha256Hex(input: String): String = sha256Hex(input.toByteArray(Charsets.UTF_8))

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return buildString(digest.size * 2) {
            for (b in digest) {
                append("%02x".format(b.toInt() and 0xFF))
            }
        }
    }

    fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(
            a.toByteArray(Charsets.UTF_8),
            b.toByteArray(Charsets.UTF_8),
        )

    /**
     * Converts ASN.1 DER-encoded ECDSA signature into fixed-width IEEE P1363 (r || s)
     * as required by RFC 7518 Section 3.4 for JWS ES256.
     */
    fun ecdsaDerToP1363(der: ByteArray, componentSizeBytes: Int = 32): ByteArray {
        require(der.size >= 8 && der[0] == 0x30.toByte()) { "Invalid DER ECDSA signature" }
        var offset = 2
        if ((der[1].toInt() and 0x80) != 0) {
            val lenBytes = der[1].toInt() and 0x7F
            offset += lenBytes
        }
        require(der[offset] == 0x02.toByte()) { "Expected INTEGER tag for r" }
        val rLen = der[offset + 1].toInt() and 0xFF
        val rStart = offset + 2
        val rBytes = der.copyOfRange(rStart, rStart + rLen)

        val sTagOffset = rStart + rLen
        require(der[sTagOffset] == 0x02.toByte()) { "Expected INTEGER tag for s" }
        val sLen = der[sTagOffset + 1].toInt() and 0xFF
        val sStart = sTagOffset + 2
        val sBytes = der.copyOfRange(sStart, sStart + sLen)

        val output = ByteArray(componentSizeBytes * 2)
        copyUnsignedBigEndian(rBytes, output, 0, componentSizeBytes)
        copyUnsignedBigEndian(sBytes, output, componentSizeBytes, componentSizeBytes)
        return output
    }

    /**
     * Converts fixed-width IEEE P1363 (r || s) signature back into ASN.1 DER format for JCA verify.
     */
    fun ecdsaP1363ToDer(p1363: ByteArray): ByteArray {
        require(p1363.size % 2 == 0 && p1363.isNotEmpty()) { "Invalid P1363 ECDSA signature length" }
        val half = p1363.size / 2
        val rDer = toDerInteger(p1363.copyOfRange(0, half))
        val sDer = toDerInteger(p1363.copyOfRange(half, p1363.size))
        val seqLen = 2 + rDer.size + 2 + sDer.size
        val out = ArrayList<Byte>(2 + seqLen)
        out.add(0x30)
        if (seqLen >= 128) {
            out.add(0x81.toByte())
        }
        out.add(seqLen.toByte())
        out.add(0x02)
        out.add(rDer.size.toByte())
        rDer.forEach { out.add(it) }
        out.add(0x02)
        out.add(sDer.size.toByte())
        sDer.forEach { out.add(it) }
        return out.toByteArray()
    }

    private fun copyUnsignedBigEndian(src: ByteArray, dst: ByteArray, dstOffset: Int, length: Int) {
        var srcStart = 0
        while (srcStart < src.size - 1 && src[srcStart] == 0.toByte()) {
            srcStart++
        }
        val cleanLen = src.size - srcStart
        require(cleanLen <= length) { "ECDSA integer component exceeds $length bytes" }
        System.arraycopy(src, srcStart, dst, dstOffset + (length - cleanLen), cleanLen)
    }

    private fun toDerInteger(unsigned: ByteArray): ByteArray {
        var firstNonZero = 0
        while (firstNonZero < unsigned.size - 1 && unsigned[firstNonZero] == 0.toByte()) {
            firstNonZero++
        }
        val trimmed = unsigned.copyOfRange(firstNonZero, unsigned.size)
        return if ((trimmed[0].toInt() and 0x80) != 0) {
            byteArrayOf(0x00) + trimmed
        } else {
            trimmed
        }
    }
}
