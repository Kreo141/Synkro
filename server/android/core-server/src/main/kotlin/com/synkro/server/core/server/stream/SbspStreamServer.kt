package com.synkro.server.core.server.stream

import com.synkro.server.core.server.contract.ContractConstants
import com.synkro.server.core.server.tls.Tls13Config
import com.synkro.server.core.server.tls.TlsCertificateProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.io.EOFException
import java.io.OutputStream
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/**
 * Congestion-aware outbound sink for a single active SBSP/1 stream session (Task S-07).
 *
 * Enforces STREAM_BINARY_PROTOCOL.md Section 6.2:
 * - Non-keyframe `VIDEO_FRAME` writes blocked > `congestionDropTimeoutMs` (50 ms) are dropped,
 *   incrementing `droppedFrames`, setting `FLAG_DISCONTINUITY` (0x02) on the next transmitted
 *   `VIDEO_FRAME`, and requesting an IDR keyframe from the backend once backpressure clears.
 * - `VIDEO_CONFIG`, control frames, and `STREAM_ERROR` are NEVER dropped.
 */
class SbspOutboundSink(
    private val session: ActiveStreamSession,
    private val scope: CoroutineScope,
    private val writeFrameBytes: suspend (ByteArray) -> Unit,
    private val closeConnection: () -> Unit,
    private val congestionDropTimeoutMs: Long = DEFAULT_CONGESTION_DROP_TIMEOUT_MS,
    private val queueCapacity: Int = DEFAULT_QUEUE_CAPACITY,
) : StreamFrameSink {
    private val downlinkSeq = AtomicLong(1L)
    private val latestWidth = AtomicInteger(session.width)
    private val latestHeight = AtomicInteger(session.height)
    private val pendingDiscontinuity = AtomicBoolean(false)
    private val keyframeRequestedOnCongestion = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    private val queue = Channel<ByteArray>(capacity = queueCapacity)

    private val writerJob = scope.launch(Dispatchers.IO) {
        try {
            for (frameBytes in queue) {
                writeFrameBytes(frameBytes)
            }
        } catch (ex: CancellationException) {
            throw ex
        } catch (_: Throwable) {
            close()
        }
    }

    val currentVideoWidth: Int
        get() = latestWidth.get()

    val currentVideoHeight: Int
        get() = latestHeight.get()

    override suspend fun sendVideoConfig(config: SbspMessage.VideoConfig) {
        if (closed.get()) return
        latestWidth.set(config.width)
        latestHeight.set(config.height)
        session.width = config.width
        session.height = config.height
        session.rotation = config.rotation
        val seq = downlinkSeq.getAndIncrement()
        val encoded = SbspCodec.encodeMessage(config, seq = seq)
        // VIDEO_CONFIG must NEVER be dropped.
        runCatching { queue.send(encoded) }
    }

    override suspend fun sendVideoFrame(frame: SbspMessage.VideoFrame) {
        if (closed.get()) return

        if (frame.isKeyframe) {
            val discontinuity = pendingDiscontinuity.getAndSet(false)
            keyframeRequestedOnCongestion.set(false)
            val effective = if (discontinuity && !frame.hasDiscontinuity) {
                frame.copy(hasDiscontinuity = true)
            } else {
                frame
            }
            val seq = downlinkSeq.getAndIncrement()
            val encoded = SbspCodec.encodeMessage(effective, seq = seq)
            val sent = runCatching { queue.send(encoded) }.isSuccess
            if (sent) {
                session.encodedFrames.incrementAndGet()
            }
            return
        }

        // Non-keyframe delta frame: apply 50ms congestion frame-dropper.
        val hadDiscontinuity = pendingDiscontinuity.get()
        val effective = if (hadDiscontinuity && !frame.hasDiscontinuity) {
            frame.copy(hasDiscontinuity = true)
        } else {
            frame
        }
        val seq = downlinkSeq.getAndIncrement()
        val encoded = SbspCodec.encodeMessage(effective, seq = seq)

        val enqueued = withTimeoutOrNull(congestionDropTimeoutMs) {
            runCatching { queue.send(encoded) }.isSuccess
        }

        if (enqueued == true) {
            if (hadDiscontinuity) {
                pendingDiscontinuity.compareAndSet(true, false)
            }
            session.encodedFrames.incrementAndGet()
            if (keyframeRequestedOnCongestion.compareAndSet(true, false)) {
                runCatching { session.adapter.requestKeyframe(session.sessionId) }
            }
        } else {
            // Congestion detected: drop delta frame cleanly & request IDR keyframe.
            session.droppedFrames.incrementAndGet()
            pendingDiscontinuity.set(true)
            if (keyframeRequestedOnCongestion.compareAndSet(false, true)) {
                runCatching { session.adapter.requestKeyframe(session.sessionId) }
            }
        }
    }

    override suspend fun sendDisplayState(state: SbspMessage.DisplayState) {
        if (closed.get()) return
        latestWidth.set(state.width)
        latestHeight.set(state.height)
        val encoded = SbspCodec.encodeMessage(state, seq = downlinkSeq.getAndIncrement())
        runCatching { queue.send(encoded) }
    }

    override suspend fun sendClipboardEvent(event: SbspMessage.ClipboardEvent) {
        if (closed.get()) return
        val encoded = SbspCodec.encodeMessage(event, seq = downlinkSeq.getAndIncrement())
        runCatching { queue.send(encoded) }
    }

    suspend fun sendKeepalivePong(clientTsUs: Long, serverTsUs: Long) {
        if (closed.get()) return
        val pong = SbspMessage.KeepalivePong(
            clientTsUs = clientTsUs,
            serverTsUs = serverTsUs,
            droppedFramesTotal = session.droppedFrames.get(),
            currentBitrateBps = session.currentBitrateBps.get().toLong(),
        )
        val encoded = SbspCodec.encodeMessage(pong, seq = downlinkSeq.getAndIncrement())
        runCatching { queue.send(encoded) }
    }

    suspend fun sendInputAck(inputSeq: Long, status: Int) {
        if (closed.get()) return
        val ack = SbspMessage.InputAck(inputSeq = inputSeq, status = status)
        val encoded = SbspCodec.encodeMessage(ack, seq = downlinkSeq.getAndIncrement())
        runCatching { queue.send(encoded) }
    }

    override suspend fun sendStreamErrorAndClose(errorCode: Int, reason: String) {
        if (!closed.compareAndSet(false, true)) return
        val errorBytes = SbspCodec.encodeMessage(
            SbspMessage.StreamError(errorCode = errorCode, reason = reason),
            seq = downlinkSeq.getAndIncrement(),
        )
        queue.close()
        writerJob.cancel()
        runCatching { writeFrameBytes(errorBytes) }
        runCatching { closeConnection() }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        queue.close()
        writerJob.cancel()
        runCatching { closeConnection() }
    }

    companion object {
        const val DEFAULT_CONGESTION_DROP_TIMEOUT_MS: Long = 50L
        const val DEFAULT_QUEUE_CAPACITY: Int = 2
    }
}

/**
 * Dedicated strict TLS 1.3 binary stream server for `SBSP/1` on port `8444` (Task S-07).
 * Reuses the exact same `TlsCertificateProvider` + `Tls13Config` (SPKI pin & Conscrypt cipher
 * compatibility) as `:8443`.
 */
class SbspStreamServer(
    private val tlsProvider: TlsCertificateProvider,
    private val sessionManager: StreamSessionManager,
    private val bindHost: String = "0.0.0.0",
    private val port: Int = ContractConstants.DEFAULT_STREAM_PORT,
    private val sendBufferSizeBytes: Int = DEFAULT_SEND_BUFFER_SIZE_BYTES,
    private val handshakeReadTimeoutMs: Int = DEFAULT_HANDSHAKE_TIMEOUT_MS,
    private val congestionDropTimeoutMs: Long = SbspOutboundSink.DEFAULT_CONGESTION_DROP_TIMEOUT_MS,
    private val onTlsHandshakeFailure: (Throwable) -> Unit = {},
) {
    private val logger = LoggerFactory.getLogger(SbspStreamServer::class.java)
    private val running = AtomicBoolean(false)

    private var serverSocket: SSLServerSocket? = null
    private var serverScope: CoroutineScope? = null

    @Volatile
    var boundPort: Int = -1
        private set

    val isRunning: Boolean
        get() = running.get()

    fun start(): Int {
        if (!running.compareAndSet(false, true)) {
            return boundPort
        }

        try {
            val bindAddress = InetAddress.getByName(bindHost)
            val sslServer = Tls13Config.createServerSocket(
                provider = tlsProvider,
                bindAddress = bindAddress,
                port = port,
            )
            serverSocket = sslServer
            boundPort = sslServer.localPort

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            serverScope = scope
            scope.launch {
                acceptLoop(sslServer, scope)
            }

            logger.info("Synkro SBSP/1 TLS 1.3 stream server listening on {}:{}", bindHost, boundPort)
            return boundPort
        } catch (ex: Throwable) {
            stop()
            throw ex
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false) && serverSocket == null) {
            return
        }
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { serverScope?.cancel() }
        serverScope = null
        boundPort = -1
    }

    private fun acceptLoop(sslServer: SSLServerSocket, scope: CoroutineScope) {
        while (running.get() && scope.isActive && !sslServer.isClosed) {
            val client = try {
                sslServer.accept() as SSLSocket
            } catch (_: Throwable) {
                if (!running.get() || sslServer.isClosed) break
                continue
            }
            scope.launch {
                handleClient(client, scope)
            }
        }
    }

    private suspend fun handleClient(socket: SSLSocket, parentScope: CoroutineScope) {
        socket.use { tlsSocket ->
            runCatching {
                tlsSocket.tcpNoDelay = true
                tlsSocket.sendBufferSize = sendBufferSizeBytes.coerceIn(MIN_SEND_BUFFER_BYTES, MAX_SEND_BUFFER_BYTES)
                tlsSocket.soTimeout = handshakeReadTimeoutMs
                tlsSocket.startHandshake()
            }.onFailure { ex ->
                logger.warn("SBSP/1 TLS 1.3 handshake failed from {}: {}", tlsSocket.remoteSocketAddress, ex.toString(), ex)
                runCatching { onTlsHandshakeFailure(ex) }
                return
            }

            val input = tlsSocket.inputStream
            val output = tlsSocket.outputStream

            val clientHello = runCatching { SbspCodec.readClientHello(input) }.getOrNull() ?: return

            if (clientHello.protocolMajor != SbspProtocol.PROTOCOL_MAJOR) {
                writeServerHelloAndFlush(
                    output,
                    SbspServerHello(
                        protocolMajor = SbspProtocol.PROTOCOL_MAJOR,
                        status = SbspProtocol.STATUS_VERSION_UNSUPPORTED,
                        serverTimeUs = monotonicMicros(),
                    ),
                )
                return
            }

            val claimed = when (val result = sessionManager.claimStreamToken(clientHello.streamToken)) {
                TokenClaimResult.InvalidToken -> {
                    writeServerHelloAndFlush(
                        output,
                        SbspServerHello(
                            protocolMajor = SbspProtocol.PROTOCOL_MAJOR,
                            status = SbspProtocol.STATUS_INVALID_TOKEN,
                            serverTimeUs = monotonicMicros(),
                        ),
                    )
                    return
                }

                TokenClaimResult.Expired -> {
                    writeServerHelloAndFlush(
                        output,
                        SbspServerHello(
                            protocolMajor = SbspProtocol.PROTOCOL_MAJOR,
                            status = SbspProtocol.STATUS_SESSION_EXPIRED,
                            serverTimeUs = monotonicMicros(),
                        ),
                    )
                    return
                }

                is TokenClaimResult.Claimed -> result.session
            }

            val negotiatedFlags = clientHello.clientFlags and claimed.adapter.supportedFlags
            val inputCaps = if (claimed.effectiveInputEnabled) claimed.adapter.inputCapabilities else 0
            writeServerHelloAndFlush(
                output,
                SbspServerHello(
                    protocolMajor = SbspProtocol.PROTOCOL_MAJOR,
                    status = SbspProtocol.STATUS_OK,
                    negotiatedFlags = negotiatedFlags,
                    codecId = claimed.codec.sbspCodecId,
                    backendMode = claimed.adapter.mode.sbspBackendId,
                    initialWidth = claimed.width,
                    initialHeight = claimed.height,
                    initialRotation = claimed.rotation,
                    inputCapabilities = inputCaps,
                    serverTimeUs = monotonicMicros(),
                ),
            )

            // Disable handshake read timeout for active streaming session.
            runCatching { tlsSocket.soTimeout = 0 }

            val writeLock = Any()
            val connectionScope = CoroutineScope(SupervisorJob(parentScope.coroutineContext[kotlinx.coroutines.Job]) + Dispatchers.IO)
            val sink = SbspOutboundSink(
                session = claimed,
                scope = connectionScope,
                writeFrameBytes = { bytes ->
                    synchronized(writeLock) {
                        output.write(bytes)
                        output.flush()
                    }
                },
                closeConnection = { runCatching { tlsSocket.close() } },
                congestionDropTimeoutMs = congestionDropTimeoutMs,
            )

            sessionManager.attachSink(claimed, sink)

            val captureJob = connectionScope.launch {
                runCatching {
                    claimed.adapter.startCapture(claimed.sessionId, sink)
                }.onFailure { ex ->
                    if (ex !is CancellationException) {
                        logger.warn("Capture backend error for session={}: {}", claimed.sessionId, ex.toString())
                        sink.sendStreamErrorAndClose(SbspProtocol.ERR_ENCODER_FAILED, ex.message ?: "Capture backend failed")
                    }
                }
            }

            try {
                while (running.get() && connectionScope.isActive && !tlsSocket.isClosed) {
                    val envelope = try {
                        SbspCodec.readEnvelope(input)
                    } catch (_: EOFException) {
                        break
                    } catch (ex: SbspProtocolException) {
                        logger.warn("SBSP/1 frame protocol error on session={}: {}", claimed.sessionId, ex.message)
                        break
                    } catch (_: Throwable) {
                        break
                    }

                    handleUplinkEnvelope(claimed, sink, envelope)
                }
            } finally {
                captureJob.cancel()
                sink.close()
                connectionScope.cancel()
                withContext(NonCancellable) {
                    sessionManager.onConnectionClosed(claimed)
                }
            }
        }
    }

    private suspend fun handleUplinkEnvelope(
        session: ActiveStreamSession,
        sink: SbspOutboundSink,
        envelope: SbspEnvelope,
    ) {
        when (val msg = envelope.message) {
            is SbspMessage.KeepalivePing -> {
                sink.sendKeepalivePong(
                    clientTsUs = msg.clientTsUs,
                    serverTsUs = monotonicMicros(),
                )
            }

            SbspMessage.RequestKeyframe -> {
                runCatching { session.adapter.requestKeyframe(session.sessionId) }
            }

            is SbspMessage.InputTouch -> {
                // Rotation Race Guard (Section 5): discard stale coordinates cleanly.
                if (msg.width != sink.currentVideoWidth || msg.height != sink.currentVideoHeight) {
                    return
                }
                dispatchInput(session, sink, envelope.seq, msg)
            }

            is SbspMessage.InputScroll -> {
                // Rotation Race Guard (Section 5): discard stale coordinates cleanly.
                if (msg.width != sink.currentVideoWidth || msg.height != sink.currentVideoHeight) {
                    return
                }
                dispatchInput(session, sink, envelope.seq, msg)
            }

            is SbspMessage.InputKey,
            is SbspMessage.InputText,
            is SbspMessage.InputGlobalAction,
            -> {
                dispatchInput(session, sink, envelope.seq, msg)
            }

            is SbspMessage.SetClipboard -> {
                val status = runCatching {
                    session.adapter.injectInput(session.sessionId, msg)
                }.getOrDefault(SbspProtocol.INPUT_ACK_INJECT_FAILED)
                sink.sendInputAck(envelope.seq, status)
            }

            else -> {
                // Ignore unexpected downlink message types received on uplink.
            }
        }
    }

    private suspend fun dispatchInput(
        session: ActiveStreamSession,
        sink: SbspOutboundSink,
        inputSeq: Long,
        msg: SbspMessage,
    ) {
        if (!session.effectiveInputEnabled) {
            sink.sendInputAck(inputSeq, SbspProtocol.INPUT_ACK_INPUT_DISABLED)
            return
        }
        val status = runCatching {
            session.adapter.injectInput(session.sessionId, msg)
        }.getOrDefault(SbspProtocol.INPUT_ACK_INJECT_FAILED)
        sink.sendInputAck(inputSeq, status)
    }

    private fun writeServerHelloAndFlush(output: OutputStream, hello: SbspServerHello) {
        runCatching {
            output.write(SbspCodec.encodeServerHello(hello))
            output.flush()
        }
    }

    private fun monotonicMicros(): Long = System.nanoTime() / 1_000L

    companion object {
        const val MIN_SEND_BUFFER_BYTES: Int = 256 * 1024 // 256 KiB
        const val MAX_SEND_BUFFER_BYTES: Int = 512 * 1024 // 512 KiB
        const val DEFAULT_SEND_BUFFER_SIZE_BYTES: Int = MIN_SEND_BUFFER_BYTES
        const val DEFAULT_HANDSHAKE_TIMEOUT_MS: Int = 5_000
    }
}
