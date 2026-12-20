package com.synkro.server.feature.screen.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import com.synkro.server.core.privileges.AccessibilityBinding
import com.synkro.server.core.server.stream.SbspMessage
import com.synkro.server.core.server.stream.SbspProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference

/** One per projection session. Only the authenticated stream adapter supplies input. */
class AccessibilityInput {
    // The owner must start a new session after enabling or re-enabling remote input.
    private val binding = WeakReference(AccessibilityBinding.service.value)
    private val currentService: AccessibilityService?
        get() = binding.get()?.takeIf { it === AccessibilityBinding.service.value }

    @Volatile private var gestures = PointerGestures()

    val capabilities: Int
        get() = if (currentService == null) 0 else
            SbspProtocol.CAP_TOUCH or SbspProtocol.CAP_SCROLL or SbspProtocol.CAP_TEXT_UTF8

    fun reset() {
        // Invalidate queued actions as well as partially assembled strokes.
        gestures = PointerGestures()
    }

    suspend fun inject(input: SbspMessage, displayWidth: Int, displayHeight: Int): Int {
        val pending = gestures
        return withContext(Dispatchers.Main.immediate) {
            val service = currentService
            if (service == null || pending !== gestures) {
                return@withContext SbspProtocol.INPUT_ACK_INPUT_DISABLED
            }
            try {
                when (input) {
                    is SbspMessage.InputTouch ->
                        pending.touch(input, displayWidth, displayHeight, SystemClock.uptimeMillis(), service::swipe)
                    is SbspMessage.InputScroll ->
                        pending.scroll(input, displayWidth, displayHeight, service::swipe)
                    is SbspMessage.InputGlobalAction -> {
                        reset()
                        service.navigate(input.actionId)
                    }
                    is SbspMessage.InputText -> service.insertText(input.text).toAck()
                    else -> SbspProtocol.INPUT_ACK_UNSUPPORTED_IN_FALLBACK
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: RuntimeException) {
                // Revoked binding, stale focused node or vendor policy. Never log text or view contents.
                reset()
                SbspProtocol.INPUT_ACK_INJECT_FAILED
            }
        }
    }
}

private fun AccessibilityService.swipe(points: List<Pixel>, duration: Long): Boolean {
    val path = Path().apply {
        moveTo(points.first().x, points.first().y)
        for (index in 1 until points.size) lineTo(points[index].x, points[index].y)
    }
    val stroke = GestureDescription.StrokeDescription(path, 0L, duration)
    return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
}

private fun AccessibilityService.navigate(action: Int): Int {
    val globalAction = when (action) {
        SbspProtocol.GLOBAL_ACTION_BACK -> AccessibilityService.GLOBAL_ACTION_BACK
        SbspProtocol.GLOBAL_ACTION_HOME -> AccessibilityService.GLOBAL_ACTION_HOME
        SbspProtocol.GLOBAL_ACTION_RECENTS -> AccessibilityService.GLOBAL_ACTION_RECENTS
        SbspProtocol.GLOBAL_ACTION_NOTIFICATIONS_SHADE -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
        SbspProtocol.GLOBAL_ACTION_QUICK_SETTINGS -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
        SbspProtocol.GLOBAL_ACTION_VOLUME_UP, SbspProtocol.GLOBAL_ACTION_VOLUME_DOWN -> {
            val audio = getSystemService(AudioManager::class.java)
            if (audio == null || audio.isVolumeFixed) return SbspProtocol.INPUT_ACK_INJECT_FAILED
            val direction = if (action == SbspProtocol.GLOBAL_ACTION_VOLUME_UP) {
                AudioManager.ADJUST_RAISE
            } else AudioManager.ADJUST_LOWER
            audio.adjustVolume(direction, AudioManager.FLAG_SHOW_UI)
            return SbspProtocol.INPUT_ACK_OK
        }
        else -> return SbspProtocol.INPUT_ACK_UNSUPPORTED_IN_FALLBACK
    }
    return performGlobalAction(globalAction).toAck()
}

private fun Boolean.toAck(): Int =
    if (this) SbspProtocol.INPUT_ACK_OK else SbspProtocol.INPUT_ACK_INJECT_FAILED

@Suppress("DEPRECATION") // recycle is necessary below API 33.
private fun AccessibilityService.insertText(input: String): Boolean {
    val root = rootInActiveWindow ?: return false
    var field: AccessibilityNodeInfo? = null
    try {
        field = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        if (!field.isEditable || !field.isEnabled || !field.isFocused || field.isPassword ||
            (Build.VERSION.SDK_INT >= 34 && field.isAccessibilityDataSensitive)
        ) return false
        val current = if (field.isShowingHintText) "" else field.text?.toString().orEmpty()
        val edit = insertAtSelection(current, field.textSelectionStart, field.textSelectionEnd, input)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, edit.text)
        }
        if (!field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return false
        if (edit.caret != edit.text.length) {
            // ACTION_SET_TEXT moves the cursor to the end. Restore it after a mid-field edit.
            field.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, edit.caret)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, edit.caret)
            })
        }
        return true
    } finally {
        if (Build.VERSION.SDK_INT < 33) {
            if (field !== root) field?.recycle()
            root.recycle()
        }
    }
}

internal data class TextEdit(val text: String, val caret: Int)

internal fun insertAtSelection(current: String, start: Int, end: Int, input: String): TextEdit {
    val valid = start in 0..current.length && end in 0..current.length
    val from = if (valid) minOf(start, end) else current.length
    val to = if (valid) maxOf(start, end) else current.length
    return TextEdit(current.replaceRange(from, to, input), from + input.length)
}
