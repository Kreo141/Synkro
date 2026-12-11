package com.synkro.server.core.server.http

import com.synkro.server.core.server.tls.Tls13Config
import com.synkro.server.core.server.tls.TlsCertificateProvider
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/**
 * Embedded Ktor 3.x CIO server fronted by a strict TLS 1.3-only JSSE/Conscrypt listener
 * (Tasks S-02 & S-03).
 *
 * Ktor's lightweight CIO engine does not natively implement JSSE sslConnector, so this wrapper
 * binds Ktor CIO exclusively on loopback (127.0.0.1:<ephemeral>) and terminates strict TLS 1.3
 * (via Android Keystore or JVM KeyManagerFactory) on `bindHost:port` (default 0.0.0.0:8443).
 */
class SynkroHttpServer(
    private val dependencies: SynkroServerDependencies,
    private val tlsProvider: TlsCertificateProvider,
    private val onTlsHandshakeFailure: (Throwable) -> Unit = {},
) {
    private val logger = LoggerFactory.getLogger(SynkroHttpServer::class.java)
    private val running = AtomicBoolean(false)

    private var ktorServer: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
    private var tlsServerSocket: SSLServerSocket? = null
    private var bridgeScope: CoroutineScope? = null

    @Volatile
    var boundPort: Int = -1
        private set

    val isRunning: Boolean
        get() = running.get()

    suspend fun start(): Int {
        if (!running.compareAndSet(false, true)) {
            return boundPort
        }

        try {
            val engine = embeddedServer(
                factory = CIO,
                host = LOOPBACK_HOST,
                port = 0,
            ) {
                configureSynkroServer(dependencies)
            }
            engine.start(wait = false)
            ktorServer = engine

            val internalPort = engine.engine.resolvedConnectors().first().port
            val bindAddress = InetAddress.getByName(dependencies.config.bindHost)
            val sslServer = Tls13Config.createServerSocket(
                provider = tlsProvider,
                bindAddress = bindAddress,
                port = dependencies.config.port,
            )
            tlsServerSocket = sslServer
            boundPort = sslServer.localPort

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            bridgeScope = scope
            scope.launch {
                acceptLoop(sslServer, internalPort, scope)
            }

            logger.info(
                "Synkro TLS 1.3 server listening on {}:{} (SPKI={})",
                dependencies.config.bindHost,
                boundPort,
                tlsProvider.spkiSha256,
            )
            return boundPort
        } catch (ex: Throwable) {
            stop()
            throw ex
        }
    }

    fun stop(gracePeriodMillis: Long = 1_000L, timeoutMillis: Long = 3_000L) {
        if (!running.compareAndSet(true, false) && ktorServer == null && tlsServerSocket == null) {
            return
        }
        runCatching { tlsServerSocket?.close() }
        tlsServerSocket = null
        runCatching { bridgeScope?.cancel() }
        bridgeScope = null
        runCatching { ktorServer?.stop(gracePeriodMillis, timeoutMillis) }
        ktorServer = null
        boundPort = -1
    }

    private fun acceptLoop(
        serverSocket: SSLServerSocket,
        internalKtorPort: Int,
        scope: CoroutineScope,
    ) {
        while (running.get() && scope.isActive && !serverSocket.isClosed) {
            val clientSocket = try {
                serverSocket.accept() as SSLSocket
            } catch (_: Throwable) {
                if (!running.get() || serverSocket.isClosed) break
                continue
            }

            scope.launch {
                bridgeConnection(clientSocket, internalKtorPort)
            }
        }
    }

    private suspend fun bridgeConnection(tlsClient: SSLSocket, internalKtorPort: Int) {
        tlsClient.use { external ->
            runCatching {
                external.tcpNoDelay = true
                external.startHandshake()
            }.onFailure { ex ->
                logger.warn(
                    "TLS 1.3 handshake failed from {}: {}",
                    external.remoteSocketAddress,
                    ex.toString(),
                    ex,
                )
                runCatching { onTlsHandshakeFailure(ex) }
                return
            }

            val upstream = runCatching {
                Socket(LOOPBACK_HOST, internalKtorPort).apply { tcpNoDelay = true }
            }.getOrNull() ?: return

            upstream.use { local ->
                coroutineScope {
                    val clientToServer = launch(Dispatchers.IO) {
                        pumpStream(external.inputStream, local.outputStream)
                        runCatching { local.shutdownOutput() }
                    }
                    val serverToClient = launch(Dispatchers.IO) {
                        pumpStream(local.inputStream, external.outputStream)
                        runCatching { external.close() }
                    }
                    clientToServer.join()
                    serverToClient.join()
                }
            }
        }
    }

    private fun pumpStream(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(16 * 1024)
        runCatching {
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                output.write(buffer, 0, read)
                output.flush()
            }
        }
    }

    companion object {
        private const val LOOPBACK_HOST: String = "127.0.0.1"
    }
}
