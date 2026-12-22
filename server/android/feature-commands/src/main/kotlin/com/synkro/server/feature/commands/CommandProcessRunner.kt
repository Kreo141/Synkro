package com.synkro.server.feature.commands

import android.os.ParcelFileDescriptor
import com.synkro.server.core.server.contract.CommandPrivilege
import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.http.SynkroApiException
import io.ktor.http.HttpStatusCode
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * Process handle abstraction so `RemoteCommandEngine` can execute and cancel both
 * standard JVM/Android processes and Shizuku `uid 2000` `IRemoteProcess` instances (Task S-20).
 */
interface RunningCommandProcess {
    val stdout: InputStream
    val stderr: InputStream

    /**
     * Waits up to `timeoutMs` for process termination. Returns exit code or `null` if timed out.
     */
    fun waitForExit(timeoutMs: Long): Int?

    fun destroyForcibly()
}

fun interface CommandProcessRunner {
    fun start(argv: List<String>, privilege: CommandPrivilege): RunningCommandProcess
}

/**
 * Production Android process runner:
 * - `CommandPrivilege.STANDARD` -> `ProcessBuilder(argv)`
 * - `CommandPrivilege.SHIZUKU` -> `IShizukuService.newProcess(argv, null, null)` (`uid 2000`)
 */
class AndroidCommandProcessRunner : CommandProcessRunner {

    override fun start(argv: List<String>, privilege: CommandPrivilege): RunningCommandProcess {
        return when (privilege) {
            CommandPrivilege.STANDARD -> startStandard(argv)
            CommandPrivilege.SHIZUKU -> startShizuku(argv)
        }
    }

    private fun startStandard(argv: List<String>): RunningCommandProcess {
        val process = try {
            ProcessBuilder(argv).start()
        } catch (ex: Exception) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.InternalServerError,
                code = ErrorCodes.COMMAND_EXECUTION_FAILED,
                category = ErrorCategory.INTERNAL,
                message = "Failed to spawn process '${argv.firstOrNull()}': ${ex.message ?: "unknown error"}",
                retryable = false,
                cause = ex,
            )
        }
        return object : RunningCommandProcess {
            override val stdout: InputStream = process.inputStream
            override val stderr: InputStream = process.errorStream

            override fun waitForExit(timeoutMs: Long): Int? {
                val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
                return if (finished) process.exitValue() else null
            }

            override fun destroyForcibly() {
                runCatching { process.destroy() }
                runCatching {
                    if (!process.waitFor(2, TimeUnit.SECONDS)) {
                        process.destroyForcibly()
                    }
                }
            }
        }
    }

    private fun startShizuku(argv: List<String>): RunningCommandProcess {
        val binder = Shizuku.getBinder()
            ?: throw SynkroApiException(
                httpStatus = HttpStatusCode.NotImplemented,
                code = ErrorCodes.PRIVILEGE_REQUIRED,
                category = ErrorCategory.PRIVILEGE,
                message = "Shizuku binder is not connected.",
                retryable = false,
                remediation = "Start Shizuku via Wireless Debugging and authorize Synkro.",
            )
        val service = IShizukuService.Stub.asInterface(binder)
            ?: throw SynkroApiException(
                httpStatus = HttpStatusCode.NotImplemented,
                code = ErrorCodes.PRIVILEGE_REQUIRED,
                category = ErrorCategory.PRIVILEGE,
                message = "Failed to bind IShizukuService interface.",
                retryable = false,
            )

        val remote: IRemoteProcess = try {
            service.newProcess(argv.toTypedArray(), null, null)
                ?: throw SynkroApiException(
                    httpStatus = HttpStatusCode.InternalServerError,
                    code = ErrorCodes.COMMAND_EXECUTION_FAILED,
                    category = ErrorCategory.INTERNAL,
                    message = "IShizukuService.newProcess returned null.",
                    retryable = false,
                )
        } catch (ex: SynkroApiException) {
            throw ex
        } catch (ex: Throwable) {
            throw SynkroApiException(
                httpStatus = HttpStatusCode.InternalServerError,
                code = ErrorCodes.COMMAND_EXECUTION_FAILED,
                category = ErrorCategory.INTERNAL,
                message = "Failed to start Shizuku command process: ${ex.message ?: "unknown error"}",
                retryable = false,
                cause = ex,
            )
        }

        val stdoutStream = remote.inputStream?.let { ParcelFileDescriptor.AutoCloseInputStream(it) }
            ?: ByteArrayInputStream(ByteArray(0))
        val stderrStream = remote.errorStream?.let { ParcelFileDescriptor.AutoCloseInputStream(it) }
            ?: ByteArrayInputStream(ByteArray(0))

        return object : RunningCommandProcess {
            override val stdout: InputStream = stdoutStream
            override val stderr: InputStream = stderrStream

            override fun waitForExit(timeoutMs: Long): Int? {
                val finished = remote.waitForTimeout(timeoutMs, TimeUnit.MILLISECONDS.name)
                return if (finished) remote.exitValue() else null
            }

            override fun destroyForcibly() {
                runCatching { remote.destroy() }
            }
        }
    }
}
