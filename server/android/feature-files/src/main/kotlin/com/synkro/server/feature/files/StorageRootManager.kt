package com.synkro.server.feature.files

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.StatFs
import com.synkro.server.core.privileges.PermissionProbe
import com.synkro.server.core.server.contract.StorageAccessMode
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Authorized storage root descriptor resolved on Android (Task S-18).
 */
data class StorageRootDescriptor(
    val rootId: String,
    val label: String,
    val baseDir: File,
    val accessMode: StorageAccessMode,
    val writable: Boolean,
    val totalBytes: Long,
    val freeBytes: Long,
    val restrictedPaths: List<String>,
)

fun interface StorageRootProvider {
    fun listAuthorizedRoots(): List<StorageRootDescriptor>
}

fun interface MediaStoreScanner {
    fun scanFile(file: File)
}

@Singleton
class AndroidMediaStoreScanner @Inject constructor(
    @ApplicationContext private val context: Context,
) : MediaStoreScanner {
    override fun scanFile(file: File) {
        runCatching {
            MediaScannerConnection.scanFile(
                context,
                arrayOf(file.absolutePath),
                null,
                null,
            )
        }
    }
}

/**
 * Resolves authorized shared storage roots across Android 10–15 (`MANAGE_EXTERNAL_STORAGE`,
 * Android 10 legacy storage, and app-accessible SAF/external storage fallback) with
 * `StatFs` capacity probes and OS-restricted `Android/data` + `Android/obb` markers (Task S-18).
 */
@Singleton
class AndroidStorageRootProvider @Inject constructor(
    @ApplicationContext private val context: Context,
    private val permissionProbe: PermissionProbe,
) : StorageRootProvider {

    override fun listAuthorizedRoots(): List<StorageRootDescriptor> {
        val perms = permissionProbe.probe()
        val roots = mutableListOf<StorageRootDescriptor>()
        val restricted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            listOf("/Android/data", "/Android/obb")
        } else {
            emptyList()
        }

        if (perms.allFilesAccessGranted || perms.legacyStorageGranted) {
            val primaryDir = runCatching { Environment.getExternalStorageDirectory() }.getOrNull()
            if (primaryDir != null && primaryDir.exists()) {
                val (total, free) = queryStatFs(primaryDir)
                val accessMode = if (perms.allFilesAccessGranted) {
                    StorageAccessMode.ALL_FILES
                } else {
                    StorageAccessMode.LEGACY
                }
                roots.add(
                    StorageRootDescriptor(
                        rootId = "primary_shared",
                        label = "Internal Shared Storage",
                        baseDir = primaryDir,
                        accessMode = accessMode,
                        writable = perms.allFilesAccessGranted || Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q,
                        totalBytes = total,
                        freeBytes = free,
                        restrictedPaths = restricted,
                    ),
                )
            }
        }

        // Expose app-scoped external storage fallback (SAF-compatible directory when All Files is not yet granted)
        val appExternal = runCatching { context.getExternalFilesDir(null) }.getOrNull()
        if (appExternal != null && appExternal.exists()) {
            val (total, free) = queryStatFs(appExternal)
            roots.add(
                StorageRootDescriptor(
                    rootId = "synkro_sandbox",
                    label = "Synkro Shared Folder",
                    baseDir = appExternal,
                    accessMode = StorageAccessMode.SAF,
                    writable = true,
                    totalBytes = total,
                    freeBytes = free,
                    restrictedPaths = emptyList(),
                ),
            )
        }

        return roots
    }

    private fun queryStatFs(dir: File): Pair<Long, Long> = runCatching {
        val stat = StatFs(dir.absolutePath)
        stat.totalBytes.coerceAtLeast(0L) to stat.availableBytes.coerceAtLeast(0L)
    }.getOrDefault(0L to 0L)
}
