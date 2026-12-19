package com.synkro.server.core.server.stream

import com.synkro.server.core.events.InMemorySynkroEventBus
import com.synkro.server.core.server.MutableClock
import com.synkro.server.core.server.auth.AuthCrypto
import com.synkro.server.core.server.contract.CreateStreamSessionRequest
import com.synkro.server.core.server.contract.PatchStreamSessionRequest
import com.synkro.server.core.server.contract.StreamBackendMode
import com.synkro.server.core.server.contract.StreamSessionState
import com.synkro.server.core.server.tls.JvmEphemeralTlsProvider
import com.synkro.server.core.server.tls.SpkiFingerprint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.InetAddress
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Live TLS 1.3 SBSP/1 server, handshake, rotation race guard, keepalive, and congestion
 * frame-dropper tests (Task S-07).
 */
class SbspStreamServerTest {

    private class FakeStreamBackendAdapter(
        override val mode: StreamBackendMode = StreamBackendMode.SHIZUKU_SCRCPY,
        private val initialState: StreamSessionState = StreamSessionState.READY,
        private val onStartCapture: suspend (String, StreamFrameSink) -> Unit = { _, _ -> },
    ) : StreamBackendAdapter {
        override val supportedFlags: Int = SbspProtocol.FEATURE_H265 or SbspProtocol.FEATURE_CLIPBOARD
        override val inputCapabilities: Int = SbspProtocol.CAP_ALL_SHIZUKU

        val injectedInputs = CopyOnWriteArrayList<SbspMessage>()
        val keyframeRequests = AtomicInteger(0)
        val stoppedSessions = CopyOnWriteArrayList<String>()

        override suspend fun prepareSession(
            sessionId: String,
            request: CreateStreamSessionRequest,
            callbacks: StreamBackendCallbacks,
        ): PreparedStreamBackend = PreparedStreamBackend(
            initialState = initialState,
            codec = request.codec,
            width = 1080,
            height = 2400,
            rotation = 0,
            maxFps = request.maxFps,
            bitrateBps = request.bitrateBps,
            turnScreenOff = request.turnScreenOff,
        )

        override suspend fun startCapture(sessionId: String, frameSink: StreamFrameSink) {
            onStartCapture(sessionId, frameSink)
        }

        override suspend fun reconfigure(
            sessionId: String,
            patch: PatchStreamSessionRequest,
        ): ReconfiguredStreamParams = ReconfiguredStreamParams(
            width = patch.maxDimension ?: 1080,
            height = 2400,
            maxFps = patch.maxFps ?: 30,
            bitrateBps = patch.bitrateBps ?: 4_000_000,
            turnScreenOff = patch.turnScreenOff ?: false,
        )

        override suspend fun injectInput(sessionId: String, input: SbspMessage): Int {
            injectedInputs.add(input)
            return SbspProtocol.INPUT_ACK_OK
        }

        override suspend fun requestKeyframe(sessionId: String) {
            keyframeRequests.incrementAndGet()
        }

        override suspend fun stopSession(sessionId: String) {
            stoppedSessions.add(sessionId)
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

    @Test
    fun `TLS 1_3 SBSP handshake succeeds, enforces single-use token, keepalive pong, and rotation race guard`() = runBlocking {
        val clock = MutableClock()
        val tlsProvider = JvmEphemeralTlsProvider("Synkro SBSP Test")
        val bus = InMemorySynkroEventBus(clock = clock)
        val backend = FakeStreamBackendAdapter(
            onStartCapture = { _, sink ->
                sink.sendVideoConfig(
                    SbspMessage.VideoConfig(
                        width = 1080,
                        height = 2400,
                        rotation = 0,
                        codecId = SbspProtocol.CODEC_H264,
                        extradata = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67),
                    ),
                )
                sink.sendVideoFrame(
                    SbspMessage.VideoFrame(
                        ptsUs = 1000L,
                        encodedBytes = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65),
                        isKeyframe = true,
                    ),
                )
            },
        )

        var serverRef: SbspStreamServer? = null
        val manager = StreamSessionManager(
            eventBus = bus,
            backendProvider = { backend },
            streamPortProvider = { serverRef?.boundPort?.takeIf { it > 0 } ?: 8444 },
            clock = clock,
        )
        val server = SbspStreamServer(
            tlsProvider = tlsProvider,
            sessionManager = manager,
            bindHost = "127.0.0.1",
            port = 0,
        )
        serverRef = server
        val port = server.start()

        try {
            val created = manager.createSession("cli_01", CreateStreamSessionRequest())
            val rawToken = AuthCrypto.decodeBase64Url(created.response.streamToken!!)!!

            // 1. TLS 1.2 client is rejected
            val tls12Socket = trustAllClientContext("TLSv1.2").socketFactory.createSocket(
                InetAddress.getLoopbackAddress(),
                port,
            ) as SSLSocket
            tls12Socket.enabledProtocols = arrayOf("TLSv1.2")
            tls12Socket.soTimeout = 3000
            assertThrows(IOException::class.java) {
                tls12Socket.use { it.startHandshake() }
            }

            // 2. Unsupported protocol_major=2 returns STATUS_VERSION_UNSUPPORTED (0x03)
            openTls13Socket(port).use { sock ->
                sock.outputStream.write(
                    SbspCodec.encodeClientHello(
                        SbspClientHello(protocolMajor = 2, streamToken = rawToken),
                    ),
                )
                sock.outputStream.flush()
                val hello = SbspCodec.readServerHello(sock.inputStream)
                assertEquals(SbspProtocol.STATUS_VERSION_UNSUPPORTED, hello.status)
            }

            // 3. Valid single-use token succeeds + streams VIDEO_CONFIG, VIDEO_FRAME, KEEPALIVE_PONG, and enforces rotation guard
            openTls13Socket(port).use { sock ->
                val peerCert = sock.session.peerCertificates.first() as X509Certificate
                assertEquals(tlsProvider.spkiSha256, SpkiFingerprint.compute(peerCert))

                sock.outputStream.write(
                    SbspCodec.encodeClientHello(
                        SbspClientHello(
                            clientFlags = SbspProtocol.FEATURE_H265 or SbspProtocol.FEATURE_AV1,
                            streamToken = rawToken,
                        ),
                    ),
                )
                sock.outputStream.flush()

                val hello = SbspCodec.readServerHello(sock.inputStream)
                assertEquals(SbspProtocol.STATUS_OK, hello.status)
                assertEquals(SbspProtocol.FEATURE_H265, hello.negotiatedFlags)
                assertEquals(1080, hello.initialWidth)
                assertEquals(2400, hello.initialHeight)

                val cfgEnv = SbspCodec.readEnvelope(sock.inputStream)
                assertTrue(cfgEnv.message is SbspMessage.VideoConfig)

                val frameEnv = SbspCodec.readEnvelope(sock.inputStream)
                val frame = frameEnv.message as SbspMessage.VideoFrame
                assertTrue(frame.isKeyframe)

                // Token replay on a second connection MUST be rejected with STATUS_INVALID_TOKEN (0x01)
                openTls13Socket(port).use { replaySock ->
                    replaySock.outputStream.write(
                        SbspCodec.encodeClientHello(SbspClientHello(streamToken = rawToken)),
                    )
                    replaySock.outputStream.flush()
                    val replayHello = SbspCodec.readServerHello(replaySock.inputStream)
                    assertEquals(SbspProtocol.STATUS_INVALID_TOKEN, replayHello.status)
                }

                // Stale rotation coordinates (2400x1080 vs current 1080x2400) MUST be discarded cleanly
                SbspCodec.writeMessage(
                    sock.outputStream,
                    SbspMessage.InputTouch(0, 1L, 500, 500, width = 2400, height = 1080, pressure = 65535, buttons = 1),
                    seq = 1L,
                )

                // Matching coordinates (1080x2400) MUST be injected and ACKed
                SbspCodec.writeMessage(
                    sock.outputStream,
                    SbspMessage.InputTouch(0, 1L, 540, 1200, width = 1080, height = 2400, pressure = 65535, buttons = 1),
                    seq = 2L,
                )
                val ackEnv = SbspCodec.readEnvelope(sock.inputStream)
                val ack = ackEnv.message as SbspMessage.InputAck
                assertEquals(2L, ack.inputSeq)
                assertEquals(SbspProtocol.INPUT_ACK_OK, ack.status)
                assertEquals(1, backend.injectedInputs.size)

                // KEEPALIVE_PING -> KEEPALIVE_PONG
                SbspCodec.writeMessage(sock.outputStream, SbspMessage.KeepalivePing(clientTsUs = 123456L), seq = 3L)
                val pongEnv = SbspCodec.readEnvelope(sock.inputStream)
                val pong = pongEnv.message as SbspMessage.KeepalivePong
                assertEquals(123456L, pong.clientTsUs)
                assertTrue(pong.serverTsUs > 0L)
                assertEquals(0L, pong.droppedFramesTotal)
                assertEquals(4_000_000L, pong.currentBitrateBps)
            }

            // 4. Expired token (> 30s TTL) returns STATUS_SESSION_EXPIRED (0x02)
            val created2 = manager.createSession("cli_01", CreateStreamSessionRequest(replaceExisting = true))
            val expiredToken = AuthCrypto.decodeBase64Url(created2.response.streamToken!!)!!
            clock.advanceSeconds(31L)

            openTls13Socket(port).use { sock ->
                sock.outputStream.write(
                    SbspCodec.encodeClientHello(SbspClientHello(streamToken = expiredToken)),
                )
                sock.outputStream.flush()
                val hello = SbspCodec.readServerHello(sock.inputStream)
                assertEquals(SbspProtocol.STATUS_SESSION_EXPIRED, hello.status)
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun `congestion frame dropper drops blocked delta frames, sets FLAG_DISCONTINUITY, requests keyframe, and never drops VIDEO_CONFIG`() = runBlocking {
        val clock = MutableClock()
        val bus = InMemorySynkroEventBus(clock = clock)
        val backend = FakeStreamBackendAdapter()
        val manager = StreamSessionManager(eventBus = bus, backendProvider = { backend }, clock = clock)
        val created = manager.createSession("cli_01", CreateStreamSessionRequest())
        val claimed = (manager.claimStreamToken(AuthCrypto.decodeBase64Url(created.response.streamToken!!)!!) as TokenClaimResult.Claimed).session

        val gate = CompletableDeferred<Unit>()
        val writtenFrames = CopyOnWriteArrayList<SbspEnvelope>()
        val firstWriteStarted = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val sink = SbspOutboundSink(
            session = claimed,
            scope = scope,
            writeFrameBytes = { bytes ->
                val env = SbspCodec.decodeFrameBytes(bytes)
                if (!firstWriteStarted.isCompleted) {
                    firstWriteStarted.complete(Unit)
                    gate.await() // Simulate stalled TLS socket write
                }
                writtenFrames.add(env)
            },
            closeConnection = {},
            congestionDropTimeoutMs = 50L,
            queueCapacity = 1,
        )

        try {
            // Frame 1: Initial VIDEO_CONFIG (blocks inside writer on gate)
            sink.sendVideoConfig(
                SbspMessage.VideoConfig(1080, 2400, 0, SbspProtocol.CODEC_H264, extradata = byteArrayOf(1, 2)),
            )
            firstWriteStarted.await()

            // Fill the single queue slot with a keyframe
            sink.sendVideoFrame(
                SbspMessage.VideoFrame(ptsUs = 100L, encodedBytes = byteArrayOf(0x65), isKeyframe = true),
            )

            // Queue is now full while writer is stalled -> delta P-frame MUST drop after 50ms!
            sink.sendVideoFrame(
                SbspMessage.VideoFrame(ptsUs = 200L, encodedBytes = byteArrayOf(0x41), isKeyframe = false),
            )
            assertEquals(1L, claimed.droppedFrames.get())
            assertTrue(backend.keyframeRequests.get() >= 1)

            // Unblock stalled writer -> queue drains
            gate.complete(Unit)

            // VIDEO_CONFIG must NEVER be dropped
            sink.sendVideoConfig(
                SbspMessage.VideoConfig(1280, 720, 1, SbspProtocol.CODEC_H264, extradata = byteArrayOf(3, 4)),
            )

            // Next VIDEO_FRAME after drop MUST carry FLAG_DISCONTINUITY (0x02)
            sink.sendVideoFrame(
                SbspMessage.VideoFrame(ptsUs = 300L, encodedBytes = byteArrayOf(0x65), isKeyframe = true),
            )

            // Wait briefly for writer to flush remaining queued items
            var waited = 0
            while (writtenFrames.size < 4 && waited < 50) {
                delay(20)
                waited++
            }

            assertEquals(4, writtenFrames.size)
            val configs = writtenFrames.map { it.message }.filterIsInstance<SbspMessage.VideoConfig>()
            assertEquals(2, configs.size)
            assertEquals(1280, configs[1].width)
            assertEquals(720, configs[1].height)

            val recoveryFrame = writtenFrames[3].message as SbspMessage.VideoFrame
            assertEquals(300L, recoveryFrame.ptsUs)
            assertTrue(recoveryFrame.isKeyframe)
            assertTrue(recoveryFrame.hasDiscontinuity)
            assertFalse(writtenFrames.any { (it.message as? SbspMessage.VideoFrame)?.ptsUs == 200L })
        } finally {
            sink.close()
            scope.cancel()
        }
    }

    @Test
    fun `congestion frame dropper fires requestKeyframe only once per episode across multiple drops and delta recovery`() = runBlocking {
        assertEquals(8, SbspOutboundSink.DEFAULT_QUEUE_CAPACITY)
        assertEquals(50L, SbspOutboundSink.DEFAULT_CONGESTION_DROP_TIMEOUT_MS)

        val clock = MutableClock()
        val bus = InMemorySynkroEventBus(clock = clock)
        val backend = FakeStreamBackendAdapter()
        val manager = StreamSessionManager(eventBus = bus, backendProvider = { backend }, clock = clock)
        val created = manager.createSession("cli_02", CreateStreamSessionRequest())
        val claimed = (manager.claimStreamToken(AuthCrypto.decodeBase64Url(created.response.streamToken!!)!!) as TokenClaimResult.Claimed).session

        val gate = CompletableDeferred<Unit>()
        val firstWriteStarted = CompletableDeferred<Unit>()
        val writtenFrames = CopyOnWriteArrayList<SbspEnvelope>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val sink = SbspOutboundSink(
            session = claimed,
            scope = scope,
            writeFrameBytes = { bytes ->
                val env = SbspCodec.decodeFrameBytes(bytes)
                if (!firstWriteStarted.isCompleted) {
                    firstWriteStarted.complete(Unit)
                    gate.await()
                }
                writtenFrames.add(env)
            },
            closeConnection = {},
            congestionDropTimeoutMs = 40L,
            queueCapacity = 1,
        )

        try {
            sink.sendVideoConfig(
                SbspMessage.VideoConfig(848, 1920, 0, SbspProtocol.CODEC_H264, extradata = byteArrayOf(1, 2)),
            )
            firstWriteStarted.await()
            sink.sendVideoFrame(SbspMessage.VideoFrame(ptsUs = 10L, encodedBytes = byteArrayOf(0x65), isKeyframe = true))

            // Drop 2 consecutive delta frames during congestion -> MUST request keyframe ONLY ONCE
            sink.sendVideoFrame(SbspMessage.VideoFrame(ptsUs = 20L, encodedBytes = byteArrayOf(0x41), isKeyframe = false))
            sink.sendVideoFrame(SbspMessage.VideoFrame(ptsUs = 30L, encodedBytes = byteArrayOf(0x41), isKeyframe = false))
            assertEquals(2L, claimed.droppedFrames.get())
            assertEquals(1, backend.keyframeRequests.get())

            // Unblock writer and enqueue a delta frame -> MUST NOT trigger a duplicate second requestKeyframe
            gate.complete(Unit)
            var waited = 0
            while (writtenFrames.size < 2 && waited < 50) {
                delay(10)
                waited++
            }
            sink.sendVideoFrame(SbspMessage.VideoFrame(ptsUs = 40L, encodedBytes = byteArrayOf(0x41), isKeyframe = false))
            assertEquals(1, backend.keyframeRequests.get())

            // Next IDR keyframe arrives and clears the congestion episode cleanly
            sink.sendVideoFrame(SbspMessage.VideoFrame(ptsUs = 50L, encodedBytes = byteArrayOf(0x65), isKeyframe = true))
            waited = 0
            while (writtenFrames.size < 4 && waited < 50) {
                delay(10)
                waited++
            }
            assertEquals(4, writtenFrames.size)
            val deltaAfterDrop = writtenFrames[2].message as SbspMessage.VideoFrame
            assertEquals(40L, deltaAfterDrop.ptsUs)
            assertTrue(deltaAfterDrop.hasDiscontinuity)
            assertEquals(1, backend.keyframeRequests.get())
        } finally {
            sink.close()
            scope.cancel()
        }
    }

    private fun openTls13Socket(port: Int): SSLSocket {
        val ctx = trustAllClientContext("TLSv1.3")
        return (ctx.socketFactory.createSocket(InetAddress.getLoopbackAddress(), port) as SSLSocket).apply {
            enabledProtocols = arrayOf("TLSv1.3")
            soTimeout = 5000
            startHandshake()
        }
    }
}
