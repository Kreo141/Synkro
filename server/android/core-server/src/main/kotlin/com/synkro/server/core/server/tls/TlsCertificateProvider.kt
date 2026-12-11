package com.synkro.server.core.server.tls

import java.net.InetAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.X509ExtendedKeyManager

/**
 * Pure-JVM abstraction supplying the server's persistent ECDSA P-256 X.509 certificate,
 * KeyManagers, and canonical SPKI SHA-256 fingerprint for TLS 1.3 pinning.
 */
interface TlsCertificateProvider {
    val keyManagers: Array<KeyManager>
    val serverCertificate: X509Certificate
    val spkiSha256: String
}

/**
 * Single-alias X509ExtendedKeyManager pinned strictly to one ECDSA server keypair and certificate
 * chain. Avoids `KeyManagerFactory.init(androidKeyStore, null)` ambiguities and handles both
 * Conscrypt TLS 1.3 ("GENERIC"), SunJSSE ("EC", "EC_EC", "ECDSA", "UNKNOWN"), and standard EC
 * key-type identifiers.
 */
class SingleAliasX509ExtendedKeyManager(
    private val alias: String,
    private val privateKey: PrivateKey,
    certificateChain: Array<X509Certificate>,
) : X509ExtendedKeyManager() {
    init {
        require(alias.isNotBlank()) { "TLS key alias must not be blank" }
        require(certificateChain.isNotEmpty()) { "TLS certificate chain must not be empty" }
    }

    private val chain: Array<X509Certificate> = certificateChain.clone()

    override fun chooseClientAlias(
        keyType: Array<out String>?,
        issuers: Array<out Principal>?,
        socket: Socket?,
    ): String? = null

    override fun chooseEngineClientAlias(
        keyType: Array<out String>?,
        issuers: Array<out Principal>?,
        engine: SSLEngine?,
    ): String? = null

    override fun getClientAliases(
        keyType: String?,
        issuers: Array<out Principal>?,
    ): Array<String>? = null

    override fun getServerAliases(
        keyType: String?,
        issuers: Array<out Principal>?,
    ): Array<String>? = if (matchesServerKeyType(keyType)) arrayOf(alias) else null

    override fun chooseServerAlias(
        keyType: String?,
        issuers: Array<out Principal>?,
        socket: Socket?,
    ): String? = if (matchesServerKeyType(keyType)) alias else null

    override fun chooseEngineServerAlias(
        keyType: String?,
        issuers: Array<out Principal>?,
        engine: SSLEngine?,
    ): String? = if (matchesServerKeyType(keyType)) alias else null

    override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
        if (alias == this.alias) chain.clone() else null

    override fun getPrivateKey(alias: String?): PrivateKey? =
        if (alias == this.alias) privateKey else null

    private fun matchesServerKeyType(keyType: String?): Boolean {
        val normalized = keyType?.trim()?.uppercase() ?: return false
        return normalized.startsWith("EC") || normalized == "GENERIC" || normalized == "UNKNOWN"
    }
}

/**
 * Computes and validates canonical Synkro SPKI certificate fingerprints:
 * `"sha256:" + base64url_nopad(SHA-256(SubjectPublicKeyInfo DER))`.
 */
object SpkiFingerprint {
    private const val PREFIX = "sha256:"
    private val FORMAT_REGEX = Regex("^sha256:[A-Za-z0-9_-]{43}$")

    fun compute(certificate: X509Certificate): String =
        compute(certificate.publicKey.encoded)

    fun compute(subjectPublicKeyInfoDer: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(subjectPublicKeyInfoDer)
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        return "$PREFIX$encoded"
    }

    fun isValidFormat(fingerprint: String): Boolean = FORMAT_REGEX.matches(fingerprint)
}

/**
 * Strict TLS 1.3-only SSLContext and SSLServerSocket builder (rejects TLS 1.2 and below).
 */
object Tls13Config {
    const val PROTOCOL_TLS_1_3: String = "TLSv1.3"

    val ALLOWED_CIPHER_SUITES: List<String> = listOf(
        "TLS_AES_256_GCM_SHA384",
        "TLS_CHACHA20_POLY1305_SHA256",
        "TLS_AES_128_GCM_SHA256",
    )

    /**
     * Retained in `enabledCipherSuites` solely so Android Conscrypt's `NativeSsl.getCipherKeyTypes()`
     * resolves `"EC"` and loads the server's ECDSA certificate during TLS 1.3 handshakes.
     * In Conscrypt/BoringSSL, `SSL_get_ciphers()` omits TLS 1.3 suites (`TLS_AES_*`, `TLS_CHACHA20_*`),
     * so passing ONLY TLS 1.3 suite names makes `getCipherKeyTypes()` return empty and aborts every
     * handshake with `internal_error (80)`. Because `enabledProtocols` is strictly `["TLSv1.3"]`,
     * TLS 1.2 and below can never be negotiated.
     */
    internal val CONSCRYPT_ECDSA_KEYTYPE_CIPHERS: List<String> = listOf(
        "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384",
        "TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256",
        "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256",
    )

    fun createServerSslContext(provider: TlsCertificateProvider): SSLContext {
        val context = SSLContext.getInstance(PROTOCOL_TLS_1_3)
        context.init(provider.keyManagers, null, SecureRandom())
        return context
    }

    fun createServerSocket(
        provider: TlsCertificateProvider,
        bindAddress: InetAddress,
        port: Int,
        backlog: Int = 64,
    ): SSLServerSocket {
        val sslContext = createServerSslContext(provider)
        val socket = sslContext.serverSocketFactory
            .createServerSocket(port, backlog, bindAddress) as SSLServerSocket
        configureStrictTls13(socket)
        return socket
    }

    /**
     * Enforces TLS 1.3 exclusively via `enabledProtocols = arrayOf("TLSv1.3")` while keeping
     * ECDSA key-type discovery suites enabled for Conscrypt `NativeSsl.configureServerCertificate()`.
     */
    fun configureStrictTls13(socket: SSLServerSocket) {
        socket.enabledProtocols = arrayOf(PROTOCOL_TLS_1_3)
        val supported = socket.supportedCipherSuites.toSet()
        val tls13Ciphers = ALLOWED_CIPHER_SUITES.filter { it in supported }
        require(tls13Ciphers.isNotEmpty()) {
            "No required TLS 1.3 cipher suites supported by JSSE provider."
        }
        val enabledCiphers = (ALLOWED_CIPHER_SUITES + CONSCRYPT_ECDSA_KEYTYPE_CIPHERS)
            .filter { it in supported }
        socket.enabledCipherSuites = enabledCiphers.toTypedArray()
        socket.needClientAuth = false
        socket.wantClientAuth = false
    }
}
