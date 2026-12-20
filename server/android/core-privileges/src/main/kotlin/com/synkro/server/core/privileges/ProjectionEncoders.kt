package com.synkro.server.core.privileges

import android.app.NotificationManager
import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat

/** Shared by the capability probe and encoder selection. Profile/size limits are checked at launch. */
object ProjectionEncoders {
    private val codecs by lazy {
        val available = runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        }.getOrElse { emptyArray() }

        mapOf("h264" to MediaFormat.MIMETYPE_VIDEO_AVC, "h265" to MediaFormat.MIMETYPE_VIDEO_HEVC)
            .mapValues { (_, mime) ->
                available.filter { info ->
                    // A single broken vendor capability query must not hide other usable encoders.
                    runCatching {
                        info.isEncoder && info.isHardwareAccelerated && !info.isAlias &&
                            mime in info.supportedTypes &&
                            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface in
                            info.getCapabilitiesForType(mime).colorFormats
                    }.getOrDefault(false)
                }
            }.filterValues { it.isNotEmpty() }
    }

    fun hardware(): Map<String, List<MediaCodecInfo>> = codecs

    fun canNotify(context: Context): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        return manager.areNotificationsEnabled() &&
            manager.getNotificationChannel("screen_consent")?.importance != NotificationManager.IMPORTANCE_NONE
    }
}
