package com.synkro.server.feature.screen.projection

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Display
import com.synkro.server.core.privileges.ProjectionEncoders
import com.synkro.server.core.server.contract.CreateStreamSessionRequest
import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.PatchStreamSessionRequest
import com.synkro.server.core.server.contract.StreamBackendMode
import com.synkro.server.core.server.contract.StreamSessionState
import com.synkro.server.core.server.http.SynkroApiException
import com.synkro.server.core.server.stream.PreparedStreamBackend
import com.synkro.server.core.server.stream.ReconfiguredStreamParams
import com.synkro.server.core.server.stream.SbspMessage
import com.synkro.server.core.server.stream.SbspProtocol
import com.synkro.server.core.server.stream.StreamBackendAdapter
import com.synkro.server.core.server.stream.StreamBackendCallbacks
import com.synkro.server.core.server.stream.StreamFrameSink
import com.synkro.server.feature.screen.accessibility.AccessibilityInput
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

internal fun requireScreenOn(turnOff: Boolean?) {
    if (turnOff == true) {
        throw SynkroApiException(
            HttpStatusCode.NotImplemented, ErrorCodes.PRIVILEGE_REQUIRED, ErrorCategory.PRIVILEGE,
            "MediaProjection cannot turn off the physical display.",
            remediation = "Leave the phone screen on, or authorize Shizuku.",
        )
    }
}

internal data class PhoneDisplay(
    val size: FrameSize,
    val rotation: Int,
    val densityDpi: Int,
    val screenOn: Boolean,
) {
    fun matches(content: FrameSize?, target: PhoneDisplay?) =
        screenOn && (content == null || content == size) && this == target
}

/**
 * One adapter per REST session. Consent is acquired before the SBSP handshake, but pixels
 * are only captured after token redemption. A session never creates a second VirtualDisplay.
 */
internal class MediaProjectionAdapter(
    private val context: Context,
    private val ownerAllowsInput: Boolean,
) : StreamBackendAdapter {
    private val encoders = ProjectionEncoders.hardware()
    private val displays = checkNotNull(context.getSystemService(DisplayManager::class.java))
    private val accessibility = AccessibilityInput()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private val stopped = AtomicBoolean(false)
    private val failed = AtomicBoolean(false)
    private lateinit var callbacks: StreamBackendCallbacks
    internal lateinit var sessionId: String
        private set

    override val mode = StreamBackendMode.MEDIA_PROJECTION
    override val supportedFlags = if ("h265" in encoders) SbspProtocol.FEATURE_H265 else 0
    private var inputAllowed = false
    override val inputCapabilities: Int get() = if (inputAllowed) accessibility.capabilities else 0

    private lateinit var plan: EncodingPlan
    private var service: ScreenCaptureForegroundService? = null // main thread
    @Volatile private var projection: MediaProjection? = null
    @Volatile private var capturedSize: FrameSize? = null
    @Volatile private var inputTarget: PhoneDisplay? = null
    @Volatile private var encoder: ProjectionEncoder? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var sink: StreamFrameSink? = null
    private var drain: Job? = null

    private val listener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) = Unit
        override fun onDisplayRemoved(id: Int) {
            if (id == Display.DEFAULT_DISPLAY) projectionStopped()
        }

        override fun onDisplayChanged(id: Int) {
            if (id == Display.DEFAULT_DISPLAY) displayChanged()
        }
    }

    @Suppress("DEPRECATION")
    private fun phone(): PhoneDisplay {
        val display = checkNotNull(displays.getDisplay(Display.DEFAULT_DISPLAY))
        val metrics = DisplayMetrics()
        display.getRealMetrics(metrics)
        return PhoneDisplay(
            FrameSize(metrics.widthPixels, metrics.heightPixels), display.rotation,
            metrics.densityDpi, display.state == Display.STATE_ON,
        )
    }

    override suspend fun prepareSession(
        sessionId: String,
        request: CreateStreamSessionRequest,
        callbacks: StreamBackendCallbacks,
    ): PreparedStreamBackend {
        this.sessionId = sessionId
        this.callbacks = callbacks
        requireScreenOn(request.turnScreenOff)
        val phone = phone()
        plan = selectEncoder(encoders, request, phone.size, phone.rotation)
        inputAllowed = ownerAllowsInput && request.inputEnabled && accessibility.capabilities != 0
        ProjectionConsent.request(context, sessionId, this, inputAllowed)
        return PreparedStreamBackend(
            StreamSessionState.AWAITING_DEVICE_CONSENT, request.codec, plan.size.width, plan.size.height,
            phone.rotation, request.maxFps, request.bitrateBps, false,
        )
    }

    fun denied() {
        scope.launch { callbacks.onConsentDenied(sessionId, ErrorCodes.STREAM_CONSENT_DENIED) }
    }

    fun granted(service: ScreenCaptureForegroundService, grant: MediaProjection) {
        if (stopped.get()) return service.finishCapture(this)
        this.service = service
        projection = grant
        scope.launch {
            val ready = lock.withLock {
                if (stopped.get()) return@launch
                plan
            }
            callbacks.onConsentApproved(sessionId, ready.size.width, ready.size.height, ready.rotation)
        }
    }

    fun projectionStopped() = fail(SbspProtocol.ERR_MEDIA_PROJECTION_STOPPED, "media_projection_stopped")

    private fun fail(code: Int, reason: String) {
        if (!stopped.get() && failed.compareAndSet(false, true)) {
            inputTarget = null
            scope.launch { callbacks.onFatalError(sessionId, code, reason) }
        }
    }

    fun contentResized(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        capturedSize = FrameSize(width, height)
        displayChanged()
    }

    private fun displayChanged() {
        scope.launch {
            lock.withLock {
                if (sink == null || stopped.get() || failed.get()) return@launch
                try {
                    update(plan.settings)
                } catch (e: Exception) {
                    fail(SbspProtocol.ERR_ENCODER_FAILED, "encoder_failed")
                }
            }
        }
    }

    override suspend fun startCapture(sessionId: String, frameSink: StreamFrameSink) {
        withContext(Dispatchers.IO + NonCancellable) {
            lock.withLock {
                if (sessionId != this@MediaProjectionAdapter.sessionId || stopped.get() || failed.get()) return@withLock
                try {
                    sink = frameSink
                    displays.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
                    update(plan.settings)
                } catch (e: Exception) {
                    fail(SbspProtocol.ERR_ENCODER_FAILED, "encoder_failed")
                }
            }
        }
    }

    override suspend fun reconfigure(
        sessionId: String,
        patch: PatchStreamSessionRequest,
    ): ReconfiguredStreamParams = withContext(Dispatchers.IO + NonCancellable) {
        lock.withLock {
            requireScreenOn(patch.turnScreenOff)
            if (sessionId != this@MediaProjectionAdapter.sessionId || stopped.get() || failed.get()) {
                throw SynkroApiException(
                    HttpStatusCode.NotFound, ErrorCodes.RESOURCE_NOT_FOUND, ErrorCategory.NOT_FOUND,
                    "Screen sharing has ended.",
                )
            }
            val settings = plan.settings.copy(
                maxDimension = patch.maxDimension ?: plan.settings.maxDimension,
                maxFps = patch.maxFps ?: plan.settings.maxFps,
                bitrateBps = patch.bitrateBps ?: plan.settings.bitrateBps,
            )
            try {
                update(settings)
            } catch (e: SynkroApiException) {
                throw e // Unsupported settings were rejected before touching the live encoder.
            } catch (e: Exception) {
                fail(SbspProtocol.ERR_ENCODER_FAILED, "encoder_failed")
                throw encoderUnavailable()
            }
            ReconfiguredStreamParams(plan.size.width, plan.size.height, settings.maxFps, settings.bitrateBps, false)
        }
    }

    /** Called under lock for both rotation and PATCH. Swap surfaces on the original display. */
    private suspend fun update(settings: CreateStreamSessionRequest) {
        val phone = phone()
        val next = selectEncoder(encoders, settings, capturedSize ?: phone.size, phone.rotation)
        val output = sink
        if (output == null) {
            plan = next
            return
        }
        if (encoder != null && next == plan && phone == inputTarget) return
        inputTarget = null
        accessibility.reset()
        virtualDisplay?.surface = null
        closeEncoder()
        plan = next
        val current = ProjectionEncoder.start(next)
        encoder = current
        val (width, height) = next.size
        val display = virtualDisplay
        if (display == null) {
            // No VIRTUAL_DISPLAY_FLAG_SECURE. Android redacts protected content.
            virtualDisplay = checkNotNull(
                checkNotNull(projection).createVirtualDisplay(
                    "Synkro", width, height, phone.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    current.surface, null, null,
                ),
            )
        } else {
            display.resize(width, height, phone.densityDpi)
            display.surface = current.surface
        }
        inputTarget = phone
        drain = scope.launch {
            try {
                output.sendDisplayState(SbspMessage.DisplayState(width, height, next.rotation, phone.screenOn))
                current.drain(output)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(SbspProtocol.ERR_ENCODER_FAILED, "encoder_failed")
            }
        }
    }

    override suspend fun injectInput(sessionId: String, input: SbspMessage): Int {
        val phone = phone()
        if (sessionId != this.sessionId || stopped.get() || failed.get() ||
            encoder?.configured != true || inputCapabilities == 0 || !phone.matches(capturedSize, inputTarget)
        ) {
            return SbspProtocol.INPUT_ACK_INPUT_DISABLED
        }
        return accessibility.inject(input, phone.size.width, phone.size.height)
    }

    override suspend fun requestKeyframe(sessionId: String) {
        if (sessionId == this.sessionId) encoder?.syncRequested?.set(true)
    }

    private suspend fun closeEncoder() {
        drain?.cancelAndJoin()
        drain = null
        encoder?.close()
        encoder = null
    }

    override suspend fun stopSession(sessionId: String) {
        if (sessionId != this.sessionId || !stopped.compareAndSet(false, true)) return
        withContext(Dispatchers.IO + NonCancellable) {
            runCatching { ProjectionConsent.cancel(context, sessionId) }
            lock.withLock {
                sink = null
                inputTarget = null
                accessibility.reset()
                runCatching { displays.unregisterDisplayListener(listener) }
                runCatching { virtualDisplay?.release() }
                virtualDisplay = null
                closeEncoder()
            }
            scope.cancel()
            withContext(Dispatchers.Main.immediate) {
                service?.finishCapture(this@MediaProjectionAdapter)
                service = null
                projection = null
            }
        }
    }
}
