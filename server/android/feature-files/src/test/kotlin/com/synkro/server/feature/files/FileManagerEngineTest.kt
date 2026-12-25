package com.synkro.server.feature.files

import com.synkro.server.core.privileges.InMemoryOwnerMasterSwitchesStore
import com.synkro.server.core.privileges.OwnerSwitchesSnapshot
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.InitUploadRequest
import com.synkro.server.core.server.contract.MkdirRequest
import com.synkro.server.core.server.contract.MoveFileRequest
import com.synkro.server.core.server.contract.StorageAccessMode
import com.synkro.server.core.server.http.SynkroApiException
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/**
 * Pure-JVM unit tests for `:feature-files` (Tasks S-18 & S-19):
 * - Canonical path traversal & symlink escape rejection (`403 PATH_OUTSIDE_ROOT`)
 * - OS-sealed `Android/data` & `Android/obb` flagging & rejection (`403 PATH_RESTRICTED_BY_OS`)
 * - Resumable chunked upload across simulated disconnect, `409 UPLOAD_OFFSET_MISMATCH`,
 *   `422 CHECKSUM_MISMATCH`, atomic commit, full SHA-256 verification, and MediaStore scan
 * - Streaming byte-range downloads + mkdir/move/delete
 */
class FileManagerEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun pathTraversalSymlinkEscapeAndAndroidDataRestrictionAreBlocked() = runTest {
        val rootDir = tempFolder.newFolder("shared_root")
        val outsideDir = tempFolder.newFolder("outside_secret")
        val secretFile = File(outsideDir, "secret.txt").apply { writeText("TOP_SECRET") }
        val stagingDir = tempFolder.newFolder("staging")

        // Create /Android/data and a symlink escaping outside rootDir
        File(rootDir, "Android/data/com.other.app").mkdirs()
        val symlinkEscape = File(rootDir, "escape_link.txt")
        Files.createSymbolicLink(symlinkEscape.toPath(), secretFile.toPath())

        val engine = FileManagerEngine(
            rootProvider = {
                listOf(
                    StorageRootDescriptor(
                        rootId = "primary_shared",
                        label = "Internal Shared Storage",
                        baseDir = rootDir,
                        accessMode = StorageAccessMode.ALL_FILES,
                        writable = true,
                        totalBytes = 10_000_000L,
                        freeBytes = 5_000_000L,
                        restrictedPaths = listOf("/Android/data", "/Android/obb"),
                    ),
                )
            },
            stagingDir = stagingDir,
            ownerSwitches = InMemoryOwnerMasterSwitchesStore(OwnerSwitchesSnapshot(filesRead = true, filesWrite = true)),
        )

        // 1. Classic .. traversal -> 403 PATH_OUTSIDE_ROOT
        for (attack in listOf("/../outside_secret/secret.txt", "/Download/../../etc/passwd", "/a\\..\\b", "/bad\u0000path")) {
            try {
                engine.statFile("primary_shared", attack, computeSha256 = false)
                fail("Expected PATH_OUTSIDE_ROOT for $attack")
            } catch (ex: SynkroApiException) {
                assertEquals(HttpStatusCode.Forbidden, ex.httpStatus)
                assertEquals(ErrorCodes.PATH_OUTSIDE_ROOT, ex.code)
            }
        }

        // 2. Symlink escape outside root -> 403 PATH_OUTSIDE_ROOT
        try {
            engine.openDownload("primary_shared", "/escape_link.txt")
            fail("Expected PATH_OUTSIDE_ROOT for symlink escape")
        } catch (ex: SynkroApiException) {
            assertEquals(HttpStatusCode.Forbidden, ex.httpStatus)
            assertEquals(ErrorCodes.PATH_OUTSIDE_ROOT, ex.code)
        }

        // 3. Listing /Android marks 'data' as os_restricted = true, and direct entry throws PATH_RESTRICTED_BY_OS
        val androidListing = engine.listFiles("primary_shared", "/Android", 50, null, "name")
        val dataEntry = androidListing.items.first { it.name == "data" }
        assertTrue(dataEntry.osRestricted)
        assertFalse(dataEntry.readable)

        try {
            engine.listFiles("primary_shared", "/Android/data", 50, null, "name")
            fail("Expected PATH_RESTRICTED_BY_OS")
        } catch (ex: SynkroApiException) {
            assertEquals(HttpStatusCode.Forbidden, ex.httpStatus)
            assertEquals(ErrorCodes.PATH_RESTRICTED_BY_OS, ex.code)
        }
    }

    @Test
    fun resumableChunkedUploadRangeDownloadAndFileOpsVerifySha256() = runTest {
        val rootDir = tempFolder.newFolder("shared_root_2")
        val stagingDir = tempFolder.newFolder("staging_2")
        val scannedFiles = mutableListOf<File>()

        val engine = FileManagerEngine(
            rootProvider = {
                listOf(
                    StorageRootDescriptor(
                        rootId = "primary_shared",
                        label = "Internal Shared Storage",
                        baseDir = rootDir,
                        accessMode = StorageAccessMode.ALL_FILES,
                        writable = true,
                        totalBytes = 50_000_000L,
                        freeBytes = 25_000_000L,
                        restrictedPaths = listOf("/Android/data", "/Android/obb"),
                    ),
                )
            },
            stagingDir = stagingDir,
            ownerSwitches = InMemoryOwnerMasterSwitchesStore(OwnerSwitchesSnapshot(filesRead = true, filesWrite = true)),
            mediaStoreScanner = { scannedFiles.add(it) },
        )

        // Create directory
        val dirEntry = engine.createDirectory(MkdirRequest("primary_shared", "/Download/Backups"))
        assertEquals("/Download/Backups", dirEntry.path)

        // Prepare 300 KiB payload split into 2 chunks to simulate mid-transfer resume
        val payload = ByteArray(300 * 1024) { i -> ((i * 31 + 7) and 0xFF).toByte() }
        val fullSha = sha256Hex(payload)
        val chunk1 = payload.copyOfRange(0, 128 * 1024)
        val chunk2 = payload.copyOfRange(128 * 1024, payload.size)

        val session = engine.initUpload(
            InitUploadRequest(
                rootId = "primary_shared",
                path = "/Download/Backups/archive.bin",
                totalSize = payload.size.toLong(),
                sha256 = fullSha,
                overwrite = false,
            ),
        )

        // Upload chunk 1 with valid SHA-256
        val afterChunk1 = engine.uploadChunk(
            uploadId = session.uploadId,
            offset = 0L,
            chunkSha256 = sha256Hex(chunk1),
            body = ByteArrayInputStream(chunk1),
        )
        assertEquals(chunk1.size.toLong(), afterChunk1.offset)

        // Simulate disconnect & resume: query persisted status
        val queried = engine.getUploadStatus(session.uploadId)
        assertEquals(chunk1.size.toLong(), queried.offset)

        // Out-of-sync offset -> 409 UPLOAD_OFFSET_MISMATCH
        try {
            engine.uploadChunk(session.uploadId, offset = 0L, chunkSha256 = null, body = ByteArrayInputStream(chunk2))
            fail("Expected UPLOAD_OFFSET_MISMATCH")
        } catch (ex: SynkroApiException) {
            assertEquals(HttpStatusCode.Conflict, ex.httpStatus)
            assertEquals(ErrorCodes.UPLOAD_OFFSET_MISMATCH, ex.code)
        }

        // Bad chunk SHA-256 -> 422 CHECKSUM_MISMATCH
        try {
            engine.uploadChunk(
                session.uploadId,
                offset = chunk1.size.toLong(),
                chunkSha256 = "0".repeat(64),
                body = ByteArrayInputStream(chunk2),
            )
            fail("Expected CHECKSUM_MISMATCH")
        } catch (ex: SynkroApiException) {
            assertEquals(HttpStatusCode.UnprocessableEntity, ex.httpStatus)
            assertEquals(ErrorCodes.CHECKSUM_MISMATCH, ex.code)
        }

        // Resume chunk 2 cleanly and complete upload
        val afterChunk2 = engine.uploadChunk(
            uploadId = session.uploadId,
            offset = chunk1.size.toLong(),
            chunkSha256 = sha256Hex(chunk2),
            body = ByteArrayInputStream(chunk2),
        )
        assertEquals(0L, afterChunk2.remainingBytes)

        val completed = engine.completeUpload(session.uploadId)
        assertEquals(fullSha, completed.verifiedSha256)
        assertEquals(1, scannedFiles.size)

        // Verify Range download returns exact bytes
        val handle = engine.openDownload("primary_shared", "/Download/Backups/archive.bin")
        assertEquals(payload.size.toLong(), handle.totalSizeBytes)
        val rangeOut = ByteArrayOutputStream()
        handle.streamRange(1000L, 1999L, rangeOut)
        assertArrayEquals(payload.copyOfRange(1000, 2000), rangeOut.toByteArray())

        // Stat with compute_sha256=true matches fullSha
        val stat = engine.statFile("primary_shared", "/Download/Backups/archive.bin", computeSha256 = true)
        assertEquals(fullSha, stat.sha256)

        // Move & delete
        val moved = engine.moveFile(
            MoveFileRequest("primary_shared", "/Download/Backups/archive.bin", "/Download/archive_moved.bin"),
        )
        assertEquals("/Download/archive_moved.bin", moved.path)
        engine.deleteFile("primary_shared", "/Download/archive_moved.bin", recursive = false)
        assertFalse(File(rootDir, "Download/archive_moved.bin").exists())
    }

    @Test
    fun recursiveDeleteDoesNotFollowNestedSymlinksAndOsRestrictionIsCaseInsensitive() = runTest {
        val rootDir = tempFolder.newFolder("shared_root_3")
        val externalDir = tempFolder.newFolder("external_keep")
        val externalFile = File(externalDir, "preserve.txt").apply { writeText("MUST_SURVIVE") }
        val stagingDir = tempFolder.newFolder("staging_3")

        val nestedDir = File(rootDir, "Workspace/to_delete").apply { mkdirs() }
        File(nestedDir, "local.txt").writeText("delete me")
        Files.createSymbolicLink(File(nestedDir, "ext_link").toPath(), externalDir.toPath())
        File(rootDir, "Android/data/com.example").mkdirs()

        val engine = FileManagerEngine(
            rootProvider = {
                listOf(
                    StorageRootDescriptor(
                        rootId = "primary_shared",
                        label = "Internal Shared Storage",
                        baseDir = rootDir,
                        accessMode = StorageAccessMode.ALL_FILES,
                        writable = true,
                        totalBytes = 10_000_000L,
                        freeBytes = 5_000_000L,
                        restrictedPaths = listOf("/Android/data", "/Android/obb"),
                    ),
                )
            },
            stagingDir = stagingDir,
            ownerSwitches = InMemoryOwnerMasterSwitchesStore(OwnerSwitchesSnapshot(filesRead = true, filesWrite = true)),
        )

        // QA-003: Recursive delete must unlink nested symlink without deleting symlink target contents.
        engine.deleteFile("primary_shared", "/Workspace/to_delete", recursive = true)
        assertFalse(nestedDir.exists())
        assertTrue("External symlink target must not be deleted", externalFile.exists())
        assertEquals("MUST_SURVIVE", externalFile.readText())

        // QA-004: Case-insensitive OS-restricted path check.
        for (variant in listOf("/android/data", "/ANDROID/DATA/com.example", "/android/OBB")) {
            try {
                engine.statFile("primary_shared", variant, computeSha256 = false)
                fail("Expected PATH_RESTRICTED_BY_OS for $variant")
            } catch (ex: SynkroApiException) {
                assertEquals(HttpStatusCode.Forbidden, ex.httpStatus)
                assertEquals(ErrorCodes.PATH_RESTRICTED_BY_OS, ex.code)
            }
        }
    }

    @Test
    fun concurrentUploadChunksAtSameOffsetIsolateTempFilesAndReturn409ForLoser() = runTest {
        val rootDir = tempFolder.newFolder("shared_root_4")
        val stagingDir = tempFolder.newFolder("staging_4")
        val chunk = ByteArray(16 * 1024) { (it % 251).toByte() }
        val fullSha = sha256Hex(chunk)

        val engine = FileManagerEngine(
            rootProvider = {
                listOf(
                    StorageRootDescriptor(
                        rootId = "primary_shared",
                        label = "Internal Shared Storage",
                        baseDir = rootDir,
                        accessMode = StorageAccessMode.ALL_FILES,
                        writable = true,
                        totalBytes = 10_000_000L,
                        freeBytes = 5_000_000L,
                        restrictedPaths = emptyList(),
                    ),
                )
            },
            stagingDir = stagingDir,
            ownerSwitches = InMemoryOwnerMasterSwitchesStore(OwnerSwitchesSnapshot(filesRead = true, filesWrite = true)),
        )

        val session = engine.initUpload(
            InitUploadRequest(
                rootId = "primary_shared",
                path = "/concurrent.bin",
                totalSize = chunk.size.toLong(),
                sha256 = fullSha,
                overwrite = true,
            ),
        )

        val results = listOf(
            async(Dispatchers.IO) {
                runCatching {
                    engine.uploadChunk(session.uploadId, 0L, fullSha, ByteArrayInputStream(chunk))
                }
            },
            async(Dispatchers.IO) {
                runCatching {
                    engine.uploadChunk(session.uploadId, 0L, fullSha, ByteArrayInputStream(chunk))
                }
            },
        ).awaitAll()

        assertEquals(1, results.count { it.isSuccess })
        val failure = results.single { it.isFailure }.exceptionOrNull() as SynkroApiException
        assertEquals(HttpStatusCode.Conflict, failure.httpStatus)
        assertEquals(ErrorCodes.UPLOAD_OFFSET_MISMATCH, failure.code)

        val completed = engine.completeUpload(session.uploadId)
        assertEquals(fullSha, completed.verifiedSha256)
    }
}
