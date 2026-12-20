package com.synkro.server.feature.notifications

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import java.io.ByteArrayOutputStream

/**
 * Loads Android launcher/app icons via [android.content.pm.PackageManager] and encodes them
 * as bounded PNG bytes (max 96x96 px) for `GET /api/v1/notifications/icons/{packageName}`.
 */
class AndroidAppIconLoader(
    private val context: Context,
    private val maxSizePx: Int = DEFAULT_MAX_ICON_SIZE_PX,
) : AppIconLoader {

    override fun loadPngBytes(packageName: String): ByteArray? {
        val drawable = runCatching {
            context.packageManager.getApplicationIcon(packageName)
        }.getOrNull() ?: return null

        val bitmap = drawableToBitmap(drawable, maxSizePx)
        val out = ByteArrayOutputStream()
        return try {
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                null
            } else {
                out.toByteArray()
            }
        } finally {
            if (drawable !is BitmapDrawable || drawable.bitmap !== bitmap) {
                bitmap.recycle()
            }
        }
    }

    private fun drawableToBitmap(drawable: Drawable, maxSize: Int): Bitmap {
        val intrinsicWidth = drawable.intrinsicWidth.takeIf { it > 0 } ?: maxSize
        val intrinsicHeight = drawable.intrinsicHeight.takeIf { it > 0 } ?: maxSize
        val scale = minOf(
            1f,
            maxSize.toFloat() / maxOf(intrinsicWidth, intrinsicHeight).toFloat(),
        )
        val targetW = (intrinsicWidth * scale).toInt().coerceIn(1, maxSize)
        val targetH = (intrinsicHeight * scale).toInt().coerceIn(1, maxSize)

        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            val src = drawable.bitmap
            if (src.width <= maxSize && src.height <= maxSize) {
                return src
            }
            return Bitmap.createScaledBitmap(src, targetW, targetH, true)
        }

        val bitmap = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, targetW, targetH)
        drawable.draw(canvas)
        return bitmap
    }

    companion object {
        const val DEFAULT_MAX_ICON_SIZE_PX: Int = 96
    }
}
