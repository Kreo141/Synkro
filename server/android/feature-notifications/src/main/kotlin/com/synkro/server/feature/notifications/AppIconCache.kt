package com.synkro.server.feature.notifications

import com.synkro.server.core.server.http.NotificationIcon
import java.security.MessageDigest
import java.util.Collections
import java.util.LinkedHashMap

/**
 * Pure-JVM bounded LRU cache for PNG app icons with deterministic quoted SHA-256 ETags
 * for `GET /api/v1/notifications/icons/{packageName}` (Task S-12).
 */
fun interface AppIconLoader {
    fun loadPngBytes(packageName: String): ByteArray?
}

class AppIconCache(
    private val loader: AppIconLoader,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    private val lock = Any()
    private val cache: MutableMap<String, NotificationIcon> = Collections.synchronizedMap(
        object : LinkedHashMap<String, NotificationIcon>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, NotificationIcon>?): Boolean =
                size > maxEntries
        },
    )

    fun getOrLoad(packageName: String): NotificationIcon? {
        if (packageName.isBlank()) return null
        synchronized(lock) {
            cache[packageName]?.let { return it }
        }
        val bytes = runCatching { loader.loadPngBytes(packageName) }.getOrNull() ?: return null
        if (bytes.isEmpty()) return null
        val icon = NotificationIcon(
            bytes = bytes,
            etag = computeEtag(bytes),
        )
        synchronized(lock) {
            cache[packageName] = icon
        }
        return icon
    }

    fun invalidate(packageName: String) {
        synchronized(lock) {
            cache.remove(packageName)
        }
    }

    fun clear() {
        synchronized(lock) {
            cache.clear()
        }
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES: Int = 128

        fun computeEtag(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val hex = digest.take(16).joinToString("") { "%02x".format(it) }
            return "\"$hex\""
        }
    }
}
