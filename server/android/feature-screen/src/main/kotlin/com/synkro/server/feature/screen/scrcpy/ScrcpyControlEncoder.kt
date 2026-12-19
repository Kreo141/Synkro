package com.synkro.server.feature.screen.scrcpy

import com.synkro.server.core.server.contract.StreamCodec
import com.synkro.server.core.server.stream.SbspMessage
import com.synkro.server.core.server.stream.SbspProtocol
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin big-endian control-message encoder and CLI argument builder for `scrcpy-server`
 * v3.3.4 (Tasks S-08 & S-09).
 */
object ScrcpyControlEncoder {
    // scrcpy v3.3.4 control message opcodes
    const val TYPE_INJECT_KEYCODE: Byte = 0x00
    const val TYPE_INJECT_TEXT: Byte = 0x01
    const val TYPE_INJECT_TOUCH_EVENT: Byte = 0x02
    const val TYPE_INJECT_SCROLL_EVENT: Byte = 0x03
    const val TYPE_EXPAND_NOTIFICATION_PANEL: Byte = 0x05
    const val TYPE_EXPAND_SETTINGS_PANEL: Byte = 0x06
    const val TYPE_SET_CLIPBOARD: Byte = 0x09
    const val TYPE_SET_DISPLAY_POWER: Byte = 0x0A
    const val TYPE_ROTATE_DEVICE: Byte = 0x0B
    const val TYPE_RESET_VIDEO: Byte = 0x11

    // Android MotionEvent actions
    const val ACTION_DOWN: Int = 0
    const val ACTION_UP: Int = 1
    const val ACTION_MOVE: Int = 2
    const val ACTION_CANCEL: Int = 3

    // Android KeyEvent keycodes used by SBSP INPUT_GLOBAL_ACTION
    const val KEYCODE_HOME: Int = 3
    const val KEYCODE_BACK: Int = 4
    const val KEYCODE_VOLUME_UP: Int = 24
    const val KEYCODE_VOLUME_DOWN: Int = 25
    const val KEYCODE_POWER: Int = 26
    const val KEYCODE_APP_SWITCH: Int = 187

    fun buildScrcpyServerArgs(
        scidHex: String,
        codec: StreamCodec,
        maxDimension: Int,
        maxFps: Int,
        bitrateBps: Int,
    ): Array<String> {
        val codecArg = when (codec) {
            StreamCodec.H264 -> "h264"
            StreamCodec.H265 -> "h265"
            StreamCodec.AV1 -> "av1"
        }
        return arrayOf(
            "scid=$scidHex",
            "log_level=info",
            "tunnel_forward=true",
            "audio=false",
            "video=true",
            "control=true",
            "video_codec=$codecArg",
            "max_size=$maxDimension",
            "max_fps=$maxFps",
            "video_bit_rate=$bitrateBps",
            // Override scrcpy-server's 10s i-frame-interval default so MediaCodec emits clean
            // periodic IDRs every 2s without destructive 0x11 VirtualDisplay teardowns.
            // Note: scrcpy-server v3.3.4 sets MediaFormat KEY_COLOR_RANGE = COLOR_RANGE_LIMITED (2).
            "video_codec_options=i-frame-interval=2",
            "stay_awake=true",
            "power_off_on_close=false",
            "cleanup=true",
            "clipboard_autosync=true",
            "send_device_meta=true",
            "send_frame_meta=true",
            "send_codec_meta=true",
            "send_dummy_byte=true",
        )
    }

    fun encodeKey(msg: SbspMessage.InputKey): ByteArray =
        encodeKey(msg.action, msg.androidKeycode, msg.repeat, msg.metaState)

    fun encodeKey(action: Int, keycode: Int, repeat: Int = 0, metaState: Int = 0): ByteArray =
        ByteBuffer.allocate(14).order(ByteOrder.BIG_ENDIAN).apply {
            put(TYPE_INJECT_KEYCODE)
            put(action.toByte())
            putInt(keycode)
            putInt(repeat)
            putInt(metaState)
        }.array()

    fun encodeText(msg: SbspMessage.InputText): ByteArray {
        val utf8 = msg.text.toByteArray(StandardCharsets.UTF_8)
        return ByteBuffer.allocate(5 + utf8.size).order(ByteOrder.BIG_ENDIAN).apply {
            put(TYPE_INJECT_TEXT)
            putInt(utf8.size)
            put(utf8)
        }.array()
    }

    fun encodeTouch(msg: SbspMessage.InputTouch): ByteArray {
        val androidAction = when (msg.action) {
            0 -> ACTION_DOWN
            1 -> ACTION_UP
            2 -> ACTION_MOVE
            3 -> ACTION_CANCEL
            else -> ACTION_CANCEL
        }
        val actionButton = if (androidAction == ACTION_DOWN || androidAction == ACTION_UP) {
            msg.buttons
        } else {
            0
        }
        return ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN).apply {
            put(TYPE_INJECT_TOUCH_EVENT)
            put(androidAction.toByte())
            putLong(msg.pointerId)
            putInt(msg.x)
            putInt(msg.y)
            putShort(msg.width.toShort())
            putShort(msg.height.toShort())
            putShort(msg.pressure.coerceIn(0, 0xFFFF).toShort())
            putInt(actionButton)
            putInt(msg.buttons)
        }.array()
    }

    fun encodeScroll(msg: SbspMessage.InputScroll): ByteArray =
        ByteBuffer.allocate(21).order(ByteOrder.BIG_ENDIAN).apply {
            put(TYPE_INJECT_SCROLL_EVENT)
            putInt(msg.x)
            putInt(msg.y)
            putShort(msg.width.toShort())
            putShort(msg.height.toShort())
            putShort(floatToI16FixedPoint(msg.hScroll))
            putShort(floatToI16FixedPoint(msg.vScroll))
            putInt(0) // buttons
        }.array()

    /**
     * Converts a normalized scroll float (`-1.0f..1.0f`) to scrcpy 3.x signed 16-bit fixed-point
     * (`sc_float_to_i16fp`: `-1.0 -> -32768`, `0.0 -> 0`, `1.0 -> 32767`).
     */
    fun floatToI16FixedPoint(value: Float): Short {
        val clamped = value.coerceIn(-1.0f, 1.0f)
        val scaled = (clamped * 32768.0f).toInt().coerceIn(-32768, 32767)
        return scaled.toShort()
    }

    fun encodeGlobalAction(actionId: Int): List<ByteArray>? = when (actionId) {
        SbspProtocol.GLOBAL_ACTION_BACK -> keyTap(KEYCODE_BACK)
        SbspProtocol.GLOBAL_ACTION_HOME -> keyTap(KEYCODE_HOME)
        SbspProtocol.GLOBAL_ACTION_RECENTS -> keyTap(KEYCODE_APP_SWITCH)
        SbspProtocol.GLOBAL_ACTION_NOTIFICATIONS_SHADE -> listOf(byteArrayOf(TYPE_EXPAND_NOTIFICATION_PANEL))
        SbspProtocol.GLOBAL_ACTION_QUICK_SETTINGS -> listOf(byteArrayOf(TYPE_EXPAND_SETTINGS_PANEL))
        SbspProtocol.GLOBAL_ACTION_POWER_WAKE_OR_LOCK -> keyTap(KEYCODE_POWER)
        SbspProtocol.GLOBAL_ACTION_VOLUME_UP -> keyTap(KEYCODE_VOLUME_UP)
        SbspProtocol.GLOBAL_ACTION_VOLUME_DOWN -> keyTap(KEYCODE_VOLUME_DOWN)
        SbspProtocol.GLOBAL_ACTION_ROTATE_DEVICE -> listOf(byteArrayOf(TYPE_ROTATE_DEVICE))
        else -> null
    }

    fun encodeSetClipboard(msg: SbspMessage.SetClipboard): ByteArray {
        val utf8 = msg.text.toByteArray(StandardCharsets.UTF_8)
        return ByteBuffer.allocate(14 + utf8.size).order(ByteOrder.BIG_ENDIAN).apply {
            put(TYPE_SET_CLIPBOARD)
            putLong(msg.sequence)
            put(if (msg.pasteImmediately) 1.toByte() else 0.toByte())
            putInt(utf8.size)
            put(utf8)
        }.array()
    }

    fun encodeSetDisplayPower(on: Boolean): ByteArray =
        byteArrayOf(TYPE_SET_DISPLAY_POWER, if (on) 1.toByte() else 0.toByte())

    fun encodeResetVideo(): ByteArray = byteArrayOf(TYPE_RESET_VIDEO)

    private fun keyTap(keycode: Int): List<ByteArray> = listOf(
        encodeKey(action = ACTION_DOWN, keycode = keycode),
        encodeKey(action = ACTION_UP, keycode = keycode),
    )
}
