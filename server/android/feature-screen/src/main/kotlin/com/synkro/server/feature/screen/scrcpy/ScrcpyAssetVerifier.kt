package com.synkro.server.feature.screen.scrcpy

import android.content.Context
import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.http.SynkroApiException
import io.ktor.http.HttpStatusCode
import java.io.IOException
import java.security.MessageDigest

/**
 * Loads and cryptographically verifies the pinned `scrcpy-server` v3.3.4 binary asset
 * (Genymobile scrcpy, Apache-2.0 License) before passing it to the Shizuku UserService
 * (Task S-08).
 */
fun interface ScrcpyJarLoader {
    fun loadVerifiedJar(): ByteArray
}

object ScrcpyAssetVerifier {
    const val SCRCPY_VERSION: String = "3.3.4"
    const val SCRCPY_ASSET_NAME: String = "scrcpy-server.jar"
    const val SCRCPY_EXPECTED_SHA256: String =
        "8588238c9a5a00aa542906b6ec7e6d5541d9ffb9b5d0f6e1bc0e365e2303079e"
    const val SCRCPY_LICENSE_ATTRIBUTION: String =
        "Includes Genymobile scrcpy-server v3.3.4 licensed under Apache-2.0."

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(HEX_CHARS[(b.toInt() ushr 4) and 0x0F])
            sb.append(HEX_CHARS[b.toInt() and 0x0F])
        }
        return sb.toString()
    }

    fun verifyBytes(
        bytes: ByteArray,
        expectedSha256: String = SCRCPY_EXPECTED_SHA256,
    ): ByteArray {
        if (bytes.isEmpty()) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.ServiceUnavailable,
                code = ErrorCodes.ENCODER_UNAVAILABLE,
                category = ErrorCategory.INTERNAL,
                message = "Bundled $SCRCPY_ASSET_NAME (v$SCRCPY_VERSION) is empty.",
                retryable = false,
                remediation = "Rebuild the Android APK with the pinned scrcpy-server v$SCRCPY_VERSION asset.",
            )
        }
        val actual = sha256Hex(bytes)
        val normalizedExpected = expectedSha256.lowercase()
        if (!MessageDigest.isEqual(actual.toByteArray(), normalizedExpected.toByteArray())) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.ServiceUnavailable,
                code = ErrorCodes.ENCODER_UNAVAILABLE,
                category = ErrorCategory.INTERNAL,
                message = "SHA-256 verification failed for $SCRCPY_ASSET_NAME (expected $normalizedExpected, got $actual).",
                retryable = false,
                remediation = "Reinstall an official Synkro APK containing verified scrcpy-server v$SCRCPY_VERSION.",
            )
        }
        return bytes
    }

    fun loadFromAssets(
        context: Context,
        assetName: String = SCRCPY_ASSET_NAME,
        expectedSha256: String = SCRCPY_EXPECTED_SHA256,
    ): ByteArray {
        val raw = try {
            context.assets.open(assetName).use { it.readBytes() }
        } catch (ex: IOException) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.ServiceUnavailable,
                code = ErrorCodes.ENCODER_UNAVAILABLE,
                category = ErrorCategory.INTERNAL,
                message = "Missing bundled asset '$assetName' for scrcpy-server v$SCRCPY_VERSION: ${ex.message}",
                retryable = false,
                remediation = "Build the APK via CI or place verified scrcpy-server v$SCRCPY_VERSION in feature-screen/src/main/assets/$assetName.",
            )
        }
        return verifyBytes(raw, expectedSha256)
    }

    private const val HEX_CHARS: String = "0123456789abcdef"
}
