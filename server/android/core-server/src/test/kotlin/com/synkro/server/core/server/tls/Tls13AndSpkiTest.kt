package com.synkro.server.core.server.tls

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.InetAddress
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Unit tests for Task S-02: SPKI fingerprint determinism/format and strict TLS 1.3 enforcement.
 */
class Tls13AndSpkiTest {

    @Test
    fun `SPKI fingerprint matches canonical sha256 base64url format and is deterministic`() {
        val provider = JvmEphemeralTlsProvider()
        val first = provider.spkiSha256
        val second = SpkiFingerprint.compute(provider.serverCertificate)

        assertTrue(SpkiFingerprint.isValidFormat(first), "Invalid SPKI format: $first")
        assertEquals(first, second)
        assertEquals(50, first.length) // "sha256:" (7) + 43 unpadded base64url chars
    }

    @Test
    fun `TLS 1_3 server accepts TLS 1_3 client and presents pinned SPKI certificate`() {
        val provider = JvmEphemeralTlsProvider()
        val serverSocket = Tls13Config.createServerSocket(
            provider = provider,
            bindAddress = InetAddress.getLoopbackAddress(),
            port = 0,
        )
        val executor = Executors.newSingleThreadExecutor()
        try {
            val serverFuture = executor.submit<String> {
                serverSocket.accept().use { accepted ->
                    val ssl = accepted as SSLSocket
                    ssl.startHandshake()
                    ssl.session.protocol
                }
            }

            val clientContext = trustAllClientContext("TLSv1.3")
            val clientSocket = clientContext.socketFactory.createSocket(
                InetAddress.getLoopbackAddress(),
                serverSocket.localPort,
            ) as SSLSocket
            clientSocket.enabledProtocols = arrayOf("TLSv1.3")
            clientSocket.use { ssl ->
                ssl.startHandshake()
                assertEquals("TLSv1.3", ssl.session.protocol)
                val peerCert = ssl.session.peerCertificates.first() as X509Certificate
                assertEquals(provider.spkiSha256, SpkiFingerprint.compute(peerCert))
            }

            assertEquals("TLSv1.3", serverFuture.get(5, TimeUnit.SECONDS))
        } finally {
            serverSocket.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `TLS 1_3 server strictly rejects TLS 1_2 client handshakes`() {
        val provider = JvmEphemeralTlsProvider()
        val serverSocket = Tls13Config.createServerSocket(
            provider = provider,
            bindAddress = InetAddress.getLoopbackAddress(),
            port = 0,
        )
        // Verify protocol is strictly TLSv1.3 while retaining ECDSA discovery suites for Conscrypt
        assertArrayEquals(arrayOf(Tls13Config.PROTOCOL_TLS_1_3), serverSocket.enabledProtocols)
        val enabledCiphers = serverSocket.enabledCipherSuites.toSet()
        assertTrue(Tls13Config.ALLOWED_CIPHER_SUITES.any { it in enabledCiphers })
        assertTrue(Tls13Config.CONSCRYPT_ECDSA_KEYTYPE_CIPHERS.any { it in enabledCiphers })

        val executor = Executors.newSingleThreadExecutor()
        try {
            executor.submit {
                runCatching {
                    serverSocket.accept().use { accepted ->
                        (accepted as SSLSocket).startHandshake()
                    }
                }
            }

            val clientContext = trustAllClientContext("TLSv1.2")
            val clientSocket = clientContext.socketFactory.createSocket(
                InetAddress.getLoopbackAddress(),
                serverSocket.localPort,
            ) as SSLSocket
            clientSocket.enabledProtocols = arrayOf("TLSv1.2")
            clientSocket.soTimeout = 3000

            assertThrows(IOException::class.java) {
                clientSocket.use { ssl ->
                    ssl.startHandshake()
                }
            }
        } finally {
            serverSocket.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `SingleAliasX509ExtendedKeyManager completes live TLS 1_3 handshake with pinned SPKI`() {
        val base = JvmEphemeralTlsProvider("Synkro SingleAlias Test")
        val alias = "synkro_tls"
        val keyManager = SingleAliasX509ExtendedKeyManager(
            alias = alias,
            privateKey = base.privateKey,
            certificateChain = arrayOf(base.serverCertificate),
        )

        // Verify key-type matching (including Android Conscrypt "GENERIC" & SunJSSE "UNKNOWN") and alias isolation
        assertEquals(alias, keyManager.chooseServerAlias("GENERIC", null, null))
        assertEquals(alias, keyManager.chooseEngineServerAlias("GENERIC", null, null))
        assertArrayEquals(arrayOf(alias), keyManager.getServerAliases("GENERIC", null))
        assertEquals(alias, keyManager.chooseServerAlias("UNKNOWN", null, null))
        assertEquals(alias, keyManager.chooseServerAlias("EC", null, null))
        assertEquals(alias, keyManager.chooseServerAlias("EC_EC", null, null))
        assertEquals(alias, keyManager.chooseEngineServerAlias("ECDSA", null, null))
        assertArrayEquals(arrayOf(alias), keyManager.getServerAliases("EC", null))
        assertNull(keyManager.chooseServerAlias("RSA", null, null))
        assertNull(keyManager.getServerAliases("RSA", null))
        assertNull(keyManager.getPrivateKey("other_alias"))
        assertNull(keyManager.getCertificateChain("other_alias"))
        assertNull(keyManager.chooseClientAlias(arrayOf("EC"), null, null))

        val singleAliasProvider = object : TlsCertificateProvider {
            override val keyManagers: Array<KeyManager> = arrayOf(keyManager)
            override val serverCertificate: X509Certificate = base.serverCertificate
            override val spkiSha256: String = base.spkiSha256
        }

        val serverSocket = Tls13Config.createServerSocket(
            provider = singleAliasProvider,
            bindAddress = InetAddress.getLoopbackAddress(),
            port = 0,
        )
        val executor = Executors.newSingleThreadExecutor()
        try {
            val serverFuture = executor.submit<String> {
                serverSocket.accept().use { accepted ->
                    val ssl = accepted as SSLSocket
                    ssl.startHandshake()
                    ssl.session.protocol
                }
            }

            val clientContext = trustAllClientContext("TLSv1.3")
            val clientSocket = clientContext.socketFactory.createSocket(
                InetAddress.getLoopbackAddress(),
                serverSocket.localPort,
            ) as SSLSocket
            clientSocket.enabledProtocols = arrayOf("TLSv1.3")
            clientSocket.use { ssl ->
                ssl.startHandshake()
                assertEquals("TLSv1.3", ssl.session.protocol)
                val peerCert = ssl.session.peerCertificates.first() as X509Certificate
                assertEquals(singleAliasProvider.spkiSha256, SpkiFingerprint.compute(peerCert))
            }

            assertEquals("TLSv1.3", serverFuture.get(5, TimeUnit.SECONDS))
        } finally {
            serverSocket.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `EcSelfSignedCertGenerator PKCS12 round-trip preserves SPKI and completes TLS 1_3 handshake`() {
        val generated = EcSelfSignedCertGenerator.generate(
            commonName = "Synkro RoundTrip Test",
            validityDays = 365L,
            alias = "synkro_tls",
        )
        val reloaded = EcSelfSignedCertGenerator.loadFromPkcs12(
            bytes = generated.pkcs12Bytes,
            alias = "synkro_tls",
        )

        assertTrue(SpkiFingerprint.isValidFormat(generated.spkiSha256))
        assertEquals(generated.spkiSha256, reloaded.spkiSha256)
        assertEquals(generated.certificate, reloaded.certificate)

        val keyManager = SingleAliasX509ExtendedKeyManager(
            alias = "synkro_tls",
            privateKey = reloaded.privateKey,
            certificateChain = arrayOf(reloaded.certificate),
        )
        val provider = object : TlsCertificateProvider {
            override val keyManagers: Array<KeyManager> = arrayOf(keyManager)
            override val serverCertificate: X509Certificate = reloaded.certificate
            override val spkiSha256: String = reloaded.spkiSha256
        }

        val serverSocket = Tls13Config.createServerSocket(
            provider = provider,
            bindAddress = InetAddress.getLoopbackAddress(),
            port = 0,
        )
        val executor = Executors.newSingleThreadExecutor()
        try {
            val serverFuture = executor.submit<String> {
                serverSocket.accept().use { accepted ->
                    val ssl = accepted as SSLSocket
                    ssl.startHandshake()
                    ssl.session.protocol
                }
            }

            val clientContext = trustAllClientContext("TLSv1.3")
            val clientSocket = clientContext.socketFactory.createSocket(
                InetAddress.getLoopbackAddress(),
                serverSocket.localPort,
            ) as SSLSocket
            clientSocket.enabledProtocols = arrayOf("TLSv1.3")
            clientSocket.use { ssl ->
                ssl.startHandshake()
                assertEquals("TLSv1.3", ssl.session.protocol)
                val peerCert = ssl.session.peerCertificates.first() as X509Certificate
                assertEquals(generated.spkiSha256, SpkiFingerprint.compute(peerCert))
            }

            assertEquals("TLSv1.3", serverFuture.get(5, TimeUnit.SECONDS))
        } finally {
            serverSocket.close()
            executor.shutdownNow()
        }
    }

    private fun trustAllClientContext(protocol: String): SSLContext {
        val trustAll = arrayOf<TrustManager>(
            object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) = Unit
                override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            },
        )
        return SSLContext.getInstance(protocol).apply {
            init(null, trustAll, SecureRandom())
        }
    }
}
