package com.synkro.server.feature.screen.shizuku

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin framing protocol used between the Synkro app process and the `UserService`-free
 * `uid 2000` (`shell`) `app_process` bridge (`SynkroScrcpyBridgeMain`).
 *
 * - App -> Bridge (`stdin`): big-endian length-prefixed binary frames starting with [REQUEST_MAGIC].
 *   Binary framing carries raw `scrcpy-server.jar` bytes, 16-byte bridge nonces, and arbitrary
 *   CLI arguments without shell quoting or Base64 overhead.
 * - Bridge -> App (`stdout`): single-line UTF-8 messages prefixed with [RESPONSE_PREFIX]. Any
 *   non-prefixed lines emitted by ART, native libraries, or linker diagnostics are ignored by the
 *   parser instead of corrupting the control channel.
 */
object ScrcpyBridgeProtocol {
    const val REQUEST_MAGIC: Int = 0x53594B42 // "SYKB"
    const val RESPONSE_PREFIX: String = "SYNKRO_BRIDGE_V1 "

    const val OP_START_SESSION: Byte = 0x01
    const val OP_SET_DISPLAY_POWER: Byte = 0x02
    const val OP_STOP_SESSION: Byte = 0x03
    const val OP_IS_RUNNING: Byte = 0x04
    const val OP_SHUTDOWN: Byte = 0x05

    const val NONCE_BYTES: Int = 16
    const val MAX_JAR_BYTES: Int = 16 * 1024 * 1024
    const val MAX_ARGS_COUNT: Int = 128
    const val MAX_STRING_BYTES: Int = 4 * 1024

    sealed class BridgeRequest {
        abstract val reqId: Int

        data class StartSession(
            override val reqId: Int,
            val expectedSha256: String,
            val scidHex: String,
            val videoBridgePort: Int,
            val videoNonce: ByteArray,
            val controlBridgePort: Int,
            val controlNonce: ByteArray,
            val scrcpyArgs: Array<String>,
            val serverJarBytes: ByteArray,
        ) : BridgeRequest() {
            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (other !is StartSession) return false
                return reqId == other.reqId &&
                    expectedSha256 == other.expectedSha256 &&
                    scidHex == other.scidHex &&
                    videoBridgePort == other.videoBridgePort &&
                    videoNonce.contentEquals(other.videoNonce) &&
                    controlBridgePort == other.controlBridgePort &&
                    controlNonce.contentEquals(other.controlNonce) &&
                    scrcpyArgs.contentEquals(other.scrcpyArgs) &&
                    serverJarBytes.contentEquals(other.serverJarBytes)
            }

            override fun hashCode(): Int {
                var result = reqId
                result = 31 * result + expectedSha256.hashCode()
                result = 31 * result + scidHex.hashCode()
                result = 31 * result + videoBridgePort
                result = 31 * result + videoNonce.contentHashCode()
                result = 31 * result + controlBridgePort
                result = 31 * result + controlNonce.contentHashCode()
                result = 31 * result + scrcpyArgs.contentHashCode()
                result = 31 * result + serverJarBytes.contentHashCode()
                return result
            }
        }

        data class SetDisplayPower(
            override val reqId: Int,
            val on: Boolean,
        ) : BridgeRequest()

        data class StopSession(
            override val reqId: Int,
        ) : BridgeRequest()

        data class IsRunning(
            override val reqId: Int,
        ) : BridgeRequest()

        data class Shutdown(
            override val reqId: Int,
        ) : BridgeRequest()
    }

    sealed class BridgeResponse {
        data object Ready : BridgeResponse()
        data class Ok(val reqId: Int) : BridgeResponse()
        data class BoolResult(val reqId: Int, val value: Boolean) : BridgeResponse()
        data class Error(val reqId: Int, val message: String) : BridgeResponse()
    }

    fun writeRequest(out: DataOutputStream, request: BridgeRequest) {
        when (request) {
            is BridgeRequest.StartSession -> {
                // Pre-validate all fields and UTF-8 string byte lengths BEFORE writing any bytes
                // to `out` so a validation error never leaves a partial frame in the stream.
                require(request.videoNonce.size == NONCE_BYTES) {
                    "videoNonce must be $NONCE_BYTES bytes"
                }
                require(request.controlNonce.size == NONCE_BYTES) {
                    "controlNonce must be $NONCE_BYTES bytes"
                }
                require(request.scrcpyArgs.size <= MAX_ARGS_COUNT) {
                    "scrcpyArgs count exceeds $MAX_ARGS_COUNT"
                }
                require(request.serverJarBytes.size in 1..MAX_JAR_BYTES) {
                    "serverJarBytes length out of bounds: ${request.serverJarBytes.size}"
                }
                val shaBytes = encodeUtf8Validated(request.expectedSha256)
                val scidBytes = encodeUtf8Validated(request.scidHex)
                val encodedArgs = Array(request.scrcpyArgs.size) { idx ->
                    encodeUtf8Validated(request.scrcpyArgs[idx])
                }

                out.writeInt(REQUEST_MAGIC)
                out.writeByte(OP_START_SESSION.toInt())
                out.writeInt(request.reqId)
                writeBytesPrefixed(out, shaBytes)
                writeBytesPrefixed(out, scidBytes)
                out.writeInt(request.videoBridgePort)
                out.writeInt(request.videoNonce.size)
                out.write(request.videoNonce)
                out.writeInt(request.controlBridgePort)
                out.writeInt(request.controlNonce.size)
                out.write(request.controlNonce)
                out.writeInt(encodedArgs.size)
                for (argBytes in encodedArgs) {
                    writeBytesPrefixed(out, argBytes)
                }
                out.writeInt(request.serverJarBytes.size)
                out.write(request.serverJarBytes)
            }

            is BridgeRequest.SetDisplayPower -> {
                out.writeInt(REQUEST_MAGIC)
                out.writeByte(OP_SET_DISPLAY_POWER.toInt())
                out.writeInt(request.reqId)
                out.writeBoolean(request.on)
            }

            is BridgeRequest.StopSession -> {
                out.writeInt(REQUEST_MAGIC)
                out.writeByte(OP_STOP_SESSION.toInt())
                out.writeInt(request.reqId)
            }

            is BridgeRequest.IsRunning -> {
                out.writeInt(REQUEST_MAGIC)
                out.writeByte(OP_IS_RUNNING.toInt())
                out.writeInt(request.reqId)
            }

            is BridgeRequest.Shutdown -> {
                out.writeInt(REQUEST_MAGIC)
                out.writeByte(OP_SHUTDOWN.toInt())
                out.writeInt(request.reqId)
            }
        }
        out.flush()
    }

    /**
     * Reads the next request from [input]. Returns `null` on clean EOF at a frame boundary; throws
     * [IOException] on malformed magic, truncated frames, or bounds violations.
     */
    fun readRequest(input: DataInputStream): BridgeRequest? {
        val firstByte = input.read()
        if (firstByte < 0) return null
        val b2 = input.read()
        val b3 = input.read()
        val b4 = input.read()
        if ((b2 or b3 or b4) < 0) {
            throw EOFException("Truncated request magic header")
        }
        val magic = (firstByte shl 24) or (b2 shl 16) or (b3 shl 8) or b4
        if (magic != REQUEST_MAGIC) {
            throw IOException("Invalid bridge request magic: 0x%08x".format(magic))
        }

        val opcode = input.readByte()
        val reqId = input.readInt()
        return when (opcode) {
            OP_START_SESSION -> {
                val expectedSha256 = readUtf8(input)
                val scidHex = readUtf8(input)
                val videoBridgePort = input.readInt()
                val videoNonceLen = input.readInt()
                if (videoNonceLen != NONCE_BYTES) {
                    throw IOException("Invalid videoNonce length: $videoNonceLen")
                }
                val videoNonce = ByteArray(NONCE_BYTES).also { input.readFully(it) }

                val controlBridgePort = input.readInt()
                val controlNonceLen = input.readInt()
                if (controlNonceLen != NONCE_BYTES) {
                    throw IOException("Invalid controlNonce length: $controlNonceLen")
                }
                val controlNonce = ByteArray(NONCE_BYTES).also { input.readFully(it) }

                val argsCount = input.readInt()
                if (argsCount !in 0..MAX_ARGS_COUNT) {
                    throw IOException("Invalid scrcpyArgs count: $argsCount")
                }
                val scrcpyArgs = Array(argsCount) { readUtf8(input) }

                val jarLen = input.readInt()
                if (jarLen !in 1..MAX_JAR_BYTES) {
                    throw IOException("Invalid serverJarBytes length: $jarLen")
                }
                val jarBytes = ByteArray(jarLen).also { input.readFully(it) }

                BridgeRequest.StartSession(
                    reqId = reqId,
                    expectedSha256 = expectedSha256,
                    scidHex = scidHex,
                    videoBridgePort = videoBridgePort,
                    videoNonce = videoNonce,
                    controlBridgePort = controlBridgePort,
                    controlNonce = controlNonce,
                    scrcpyArgs = scrcpyArgs,
                    serverJarBytes = jarBytes,
                )
            }

            OP_SET_DISPLAY_POWER -> BridgeRequest.SetDisplayPower(
                reqId = reqId,
                on = input.readBoolean(),
            )

            OP_STOP_SESSION -> BridgeRequest.StopSession(reqId = reqId)
            OP_IS_RUNNING -> BridgeRequest.IsRunning(reqId = reqId)
            OP_SHUTDOWN -> BridgeRequest.Shutdown(reqId = reqId)
            else -> throw IOException("Unknown bridge opcode: 0x%02x".format(opcode.toInt() and 0xFF))
        }
    }

    fun formatResponse(response: BridgeResponse): String = when (response) {
        BridgeResponse.Ready -> "${RESPONSE_PREFIX}READY"
        is BridgeResponse.Ok -> "${RESPONSE_PREFIX}OK ${response.reqId}"
        is BridgeResponse.BoolResult -> "${RESPONSE_PREFIX}BOOL ${response.reqId} ${response.value}"
        is BridgeResponse.Error -> {
            val sanitized = response.message
                .replace('\r', ' ')
                .replace('\n', ' ')
                .trim()
                .ifEmpty { "Unknown bridge error" }
            "${RESPONSE_PREFIX}ERR ${response.reqId} $sanitized"
        }
    }

    /**
     * Parses a single line from bridge `stdout`. Returns `null` if the line does not carry
     * [RESPONSE_PREFIX] (e.g. ART/native diagnostic noise) or is malformed.
     */
    fun parseResponseLine(line: String): BridgeResponse? {
        val trimmed = line.trimEnd('\r')
        if (!trimmed.startsWith(RESPONSE_PREFIX)) return null
        val body = trimmed.substring(RESPONSE_PREFIX.length)
        if (body == "READY") return BridgeResponse.Ready

        val firstSpace = body.indexOf(' ')
        if (firstSpace <= 0) return null
        val kind = body.substring(0, firstSpace)
        val rest = body.substring(firstSpace + 1)

        return when (kind) {
            "OK" -> {
                val reqId = rest.toIntOrNull() ?: return null
                BridgeResponse.Ok(reqId)
            }

            "BOOL" -> {
                val sep = rest.indexOf(' ')
                if (sep <= 0) return null
                val reqId = rest.substring(0, sep).toIntOrNull() ?: return null
                val rawBool = rest.substring(sep + 1)
                val value = when (rawBool) {
                    "true" -> true
                    "false" -> false
                    else -> return null
                }
                BridgeResponse.BoolResult(reqId, value)
            }

            "ERR" -> {
                val sep = rest.indexOf(' ')
                if (sep <= 0) {
                    val reqId = rest.toIntOrNull() ?: return null
                    BridgeResponse.Error(reqId, "Bridge error")
                } else {
                    val reqId = rest.substring(0, sep).toIntOrNull() ?: return null
                    val message = rest.substring(sep + 1)
                    BridgeResponse.Error(reqId, message)
                }
            }

            else -> null
        }
    }

    private fun encodeUtf8Validated(value: String): ByteArray {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        require(bytes.size <= MAX_STRING_BYTES) {
            "UTF-8 string exceeds max length ($MAX_STRING_BYTES): ${bytes.size}"
        }
        return bytes
    }

    private fun writeBytesPrefixed(out: DataOutputStream, bytes: ByteArray) {
        out.writeInt(bytes.size)
        out.write(bytes)
    }

    private fun readUtf8(input: DataInputStream): String {
        val len = input.readInt()
        if (len !in 0..MAX_STRING_BYTES) {
            throw IOException("Invalid UTF-8 string length: $len")
        }
        val bytes = ByteArray(len).also { input.readFully(it) }
        return String(bytes, StandardCharsets.UTF_8)
    }
}
