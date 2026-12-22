package com.synkro.server.core.server.http

import com.synkro.server.core.server.TestEd25519KeyPair
import com.synkro.server.core.server.contract.ClientOs
import com.synkro.server.core.server.contract.CommandCatalogResponse
import com.synkro.server.core.server.contract.CommandJob
import com.synkro.server.core.server.contract.CommandJobStatus
import com.synkro.server.core.server.contract.CompleteUploadResponse
import com.synkro.server.core.server.contract.ExecuteCommandRequest
import com.synkro.server.core.server.contract.FileEntry
import com.synkro.server.core.server.contract.FileEntryType
import com.synkro.server.core.server.contract.FileListResponse
import com.synkro.server.core.server.contract.InitUploadRequest
import com.synkro.server.core.server.contract.MkdirRequest
import com.synkro.server.core.server.contract.MoveFileRequest
import com.synkro.server.core.server.contract.PairRequest
import com.synkro.server.core.server.contract.StorageRootListResponse
import com.synkro.server.core.server.contract.SynkroJson
import com.synkro.server.core.server.contract.UploadSession
import com.synkro.server.core.server.createTestServerHarness
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/**
 * Contract fixture parity, RFC 9110 Range parser, and HTTP route tests for Milestone 5 (`S-18`, `S-19`, `S-20`).
 */
class M5ContractFixturesAndRoutesTest {

    private fun readValidFixture(filename: String): String {
        val candidates = buildList {
            System.getProperty("synkro.fixtures.dir")?.let { add(File(it)) }
            add(File("../../../shared/fixtures/json"))
            add(File("../../shared/fixtures/json"))
        }
        val baseDir = candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate shared/fixtures/json")
        return File(baseDir, "valid/$filename").readText()
    }

    @Test
    fun goldenM5FixturesDeserializeAndByteRangeParserFollowsRfc9110() {
        val roots = SynkroJson.instance.decodeFromString<StorageRootListResponse>(readValidFixture("file-roots.json"))
        assertEquals("primary_shared", roots.items[0].rootId)

        val list = SynkroJson.instance.decodeFromString<FileListResponse>(readValidFixture("file-list.json"))
        assertEquals("/Download", list.path)

        val initReq = SynkroJson.instance.decodeFromString<InitUploadRequest>(readValidFixture("file-upload-init.json"))
        initReq.validate()

        val catalog = SynkroJson.instance.decodeFromString<CommandCatalogResponse>(readValidFixture("command-catalog.json"))
        assertTrue(catalog.policy.readonlyEnabled)

        val execReq = SynkroJson.instance.decodeFromString<ExecuteCommandRequest>(readValidFixture("command-execute-template.json"))
        execReq.validate()

        val job = SynkroJson.instance.decodeFromString<CommandJob>(readValidFixture("command-job.json"))
        assertEquals(CommandJobStatus.COMPLETED, job.status)

        // RFC 9110 Range parsing
        assertEquals(0L..9L, parseHttpByteRange("bytes=0-9", 100L))
        assertEquals(10L..99L, parseHttpByteRange("bytes=10-", 100L))
        assertEquals(95L..99L, parseHttpByteRange("bytes=-5", 100L))
        assertEquals(0L..99L, parseHttpByteRange("bytes=0-500", 100L))
        assertThrows(SynkroApiException::class.java) {
            parseHttpByteRange("bytes=100-120", 100L)
        }
    }

    @Test
    fun fileRangeDownloadChunkUploadAndCommandRoutesWorkEndToEnd() = testApplication {
        val payloadBytes = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ".toByteArray()
        val rootsFixture = SynkroJson.instance.decodeFromString<StorageRootListResponse>(readValidFixture("file-roots.json"))
        val listFixture = SynkroJson.instance.decodeFromString<FileListResponse>(readValidFixture("file-list.json"))
        val catalogFixture = SynkroJson.instance.decodeFromString<CommandCatalogResponse>(readValidFixture("command-catalog.json"))
        val jobFixture = SynkroJson.instance.decodeFromString<CommandJob>(readValidFixture("command-job.json"))
        var receivedChunkBytes = ByteArray(0)

        val filesController = object : FilesController {
            override suspend fun listRoots() = rootsFixture
            override suspend fun listFiles(rootId: String, path: String, limit: Int, cursor: String?, sort: String) = listFixture
            override suspend fun statFile(rootId: String, path: String, computeSha256: Boolean) = listFixture.items[0]
            override suspend fun createDirectory(request: MkdirRequest) = FileEntry(
                rootId = request.rootId,
                path = request.path,
                name = request.path.substringAfterLast('/'),
                type = FileEntryType.DIRECTORY,
                sizeBytes = 0,
                modifiedAt = "2026-12-10T10:00:00Z",
                readable = true,
                writable = true,
                osRestricted = false,
            )

            override suspend fun moveFile(request: MoveFileRequest) = listFixture.items[0].copy(path = request.destinationPath)
            override suspend fun deleteFile(rootId: String, path: String, recursive: Boolean) = Unit
            override suspend fun openDownload(rootId: String, path: String) = object : FileDownloadHandle {
                override val fileName = "demo.txt"
                override val totalSizeBytes = payloadBytes.size.toLong()
                override val mimeType = "text/plain"
                override val etag = "\"demo-etag\""
                override fun streamRange(startInclusive: Long, endInclusive: Long, out: OutputStream) {
                    out.write(payloadBytes, startInclusive.toInt(), (endInclusive - startInclusive + 1).toInt())
                }
            }

            override suspend fun initUpload(request: InitUploadRequest) = UploadSession(
                uploadId = "upl_0123456789abcdef",
                rootId = request.rootId,
                path = request.path,
                totalSize = request.totalSize,
                offset = 0,
                remainingBytes = request.totalSize,
                chunkSizeBytes = 1_048_576,
                expiresAt = "2026-12-11T10:00:00Z",
            )

            override suspend fun getUploadStatus(uploadId: String) = UploadSession(
                uploadId = uploadId,
                rootId = "primary_shared",
                path = "/Download/file.bin",
                totalSize = 10,
                offset = receivedChunkBytes.size.toLong(),
                remainingBytes = (10 - receivedChunkBytes.size).toLong(),
                chunkSizeBytes = 1_048_576,
                expiresAt = "2026-12-11T10:00:00Z",
            )

            override suspend fun uploadChunk(uploadId: String, offset: Long, chunkSha256: String?, body: InputStream): UploadSession {
                receivedChunkBytes = body.readBytes()
                return getUploadStatus(uploadId)
            }

            override suspend fun completeUpload(uploadId: String) = CompleteUploadResponse(
                uploadId = uploadId,
                file = listFixture.items[0],
                verifiedSha256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            )

            override suspend fun abortUpload(uploadId: String) = Unit
        }

        val commandsController = object : CommandsController {
            override suspend fun getCatalog() = catalogFixture
            override suspend fun executeCommand(clientId: String, request: ExecuteCommandRequest): CommandJob =
                if (request.streamOutput) {
                    jobFixture.copy(status = CommandJobStatus.RUNNING, exitCode = null, completedAt = null)
                } else {
                    jobFixture
                }

            override suspend fun getCommandJob(commandId: String) = jobFixture.copy(commandId = commandId)
            override suspend fun cancelCommandJob(clientId: String, commandId: String) = Unit
        }

        val harness = createTestServerHarness()
        val deps = harness.dependencies.copy(
            filesController = filesController,
            commandsController = commandsController,
        )
        application { configureSynkroServer(deps) }

        val clientKey = TestEd25519KeyPair()
        val window = harness.pairingService.openPairingWindow()
        val paired = harness.pairingService.completePairing(
            PairRequest(window.pairingCode, "m5-test", ClientOs.LINUX, clientKey.publicKeyB64Url),
        )
        val auth = "Bearer ${paired.accessToken}"

        // Unauthenticated -> 401
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/files/roots").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/commands/catalog").status)

        // Range 206 Partial Content download
        val partial = client.get("/api/v1/files/download?root_id=primary_shared&path=/demo.txt") {
            header(HttpHeaders.Authorization, auth)
            header(HttpHeaders.Range, "bytes=10-15")
        }
        assertEquals(HttpStatusCode.PartialContent, partial.status)
        assertEquals("bytes 10-15/${payloadBytes.size}", partial.headers[HttpHeaders.ContentRange])
        assertEquals("bytes", partial.headers[HttpHeaders.AcceptRanges])
        assertArrayEquals("ABCDEF".toByteArray(), partial.bodyAsBytes())

        // Chunked upload PATCH
        val patchResp = client.patch("/api/v1/files/uploads/upl_0123456789abcdef") {
            header(HttpHeaders.Authorization, auth)
            header("X-Upload-Offset", "0")
            contentType(ContentType.Application.OctetStream)
            setBody("0123456789".toByteArray())
        }
        assertEquals(HttpStatusCode.OK, patchResp.status)
        assertEquals(10, receivedChunkBytes.size)

        // Commands sync (200) vs streaming (202) + cancel (202)
        val syncCmd = client.post("/api/v1/commands/execute") {
            header(HttpHeaders.Authorization, auth)
            contentType(ContentType.Application.Json)
            setBody("""{"mode":"template","template_id":"logcat_tail","stream_output":false}""")
        }
        assertEquals(HttpStatusCode.OK, syncCmd.status)

        val streamCmd = client.post("/api/v1/commands/execute") {
            header(HttpHeaders.Authorization, auth)
            contentType(ContentType.Application.Json)
            setBody("""{"mode":"template","template_id":"logcat_tail","stream_output":true}""")
        }
        assertEquals(HttpStatusCode.Accepted, streamCmd.status)
        assertTrue(streamCmd.bodyAsText().contains("\"running\""))

        val cancelResp = client.post("/api/v1/commands/cmd_01/cancel") {
            header(HttpHeaders.Authorization, auth)
        }
        assertEquals(HttpStatusCode.Accepted, cancelResp.status)
    }
}
