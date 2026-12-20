package com.synkro.server.feature.connectivity

import android.os.ParcelFileDescriptor
import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.RadioType
import com.synkro.server.core.server.http.SynkroApiException
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import java.util.concurrent.TimeUnit

/**
 * Executes `svc wifi enable|disable` or `svc data enable|disable` through Shizuku 13.x
 * `IShizukuService.newProcess(...)` (uid 2000 shell privilege) (Task S-14).
 */
class ShizukuRadioCommandExecutor(
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) : RadioCommandExecutor {

    override suspend fun setRadioEnabled(radio: RadioType, enabled: Boolean) = withContext(Dispatchers.IO) {
        val binder = Shizuku.getBinder()
            ?: throw SynkroApiException(
                httpStatus = HttpStatusCode.NotImplemented,
                code = ErrorCodes.PRIVILEGE_REQUIRED,
                category = ErrorCategory.PRIVILEGE,
                message = "Shizuku binder is not connected.",
                retryable = false,
            )
        val service = IShizukuService.Stub.asInterface(binder)
            ?: throw SynkroApiException(
                httpStatus = HttpStatusCode.NotImplemented,
                code = ErrorCodes.PRIVILEGE_REQUIRED,
                category = ErrorCategory.PRIVILEGE,
                message = "Failed to obtain IShizukuService interface from Shizuku binder.",
                retryable = false,
            )

        val cmd = buildSvcCommand(radio = radio, enabled = enabled)
        var process: IRemoteProcess? = null
        try {
            process = service.newProcess(cmd, null, null)
                ?: throw SynkroApiException(
                    httpStatus = HttpStatusCode.InternalServerError,
                    code = ErrorCodes.COMMAND_EXECUTION_FAILED,
                    category = ErrorCategory.INTERNAL,
                    message = "IShizukuService.newProcess returned null for radio toggle.",
                    retryable = false,
                )

            val finished = process.waitForTimeout(timeoutMs, TimeUnit.MILLISECONDS.name)
            if (!finished) {
                runCatching { process.destroy() }
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.GatewayTimeout,
                    code = ErrorCodes.COMMAND_TIMEOUT,
                    category = ErrorCategory.INTERNAL,
                    message = "Radio toggle command timed out after ${timeoutMs}ms.",
                    retryable = true,
                )
            }

            val exitCode = process.exitValue()
            val stderrText = runCatching {
                process.errorStream?.let { pfd ->
                    ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes().decodeToString().trim() }
                }.orEmpty()
            }.getOrDefault("")

            if (exitCode != 0) {
                throw SynkroApiException(
                    httpStatus = HttpStatusCode.InternalServerError,
                    code = ErrorCodes.COMMAND_EXECUTION_FAILED,
                    category = ErrorCategory.INTERNAL,
                    message = "Radio toggle command failed with exit code $exitCode${if (stderrText.isNotEmpty()) ": $stderrText" else "."}",
                    retryable = false,
                )
            }
        } catch (ex: SynkroApiException) {
            throw ex
        } catch (ex: Throwable) {
            runCatching { process?.destroy() }
            throw SynkroApiException(
                httpStatus = HttpStatusCode.InternalServerError,
                code = ErrorCodes.COMMAND_EXECUTION_FAILED,
                category = ErrorCategory.INTERNAL,
                message = "Failed to execute Shizuku radio toggle: ${ex.message ?: "unknown error"}",
                retryable = false,
                cause = ex,
            )
        } finally {
            runCatching { process?.destroy() }
        }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 5_000L

        internal fun buildSvcCommand(radio: RadioType, enabled: Boolean): Array<String> {
            val target = when (radio) {
                RadioType.WIFI -> "wifi"
                RadioType.MOBILE_DATA -> "data"
            }
            val action = if (enabled) "enable" else "disable"
            return arrayOf("/system/bin/svc", target, action)
        }
    }
}
