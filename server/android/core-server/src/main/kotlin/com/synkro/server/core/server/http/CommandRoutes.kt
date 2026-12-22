package com.synkro.server.core.server.http

import com.synkro.server.core.server.auth.TokenService
import com.synkro.server.core.server.auth.authenticateBearer
import com.synkro.server.core.server.auth.authenticatedClient
import com.synkro.server.core.server.contract.CommandCatalogResponse
import com.synkro.server.core.server.contract.CommandJob
import com.synkro.server.core.server.contract.CommandJobStatus
import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.ExecuteCommandRequest
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

/**
 * Pure-JVM controller interface for `/api/v1/commands*` routes (Task S-20).
 */
interface CommandsController {
    suspend fun getCatalog(): CommandCatalogResponse

    suspend fun executeCommand(clientId: String, request: ExecuteCommandRequest): CommandJob

    suspend fun getCommandJob(commandId: String): CommandJob

    suspend fun cancelCommandJob(clientId: String, commandId: String)
}

fun Route.configureCommandRoutes(
    tokenService: TokenService,
    commandsController: CommandsController,
) {
    authenticateBearer(tokenService) {
        route("/commands") {
            get("/catalog") {
                call.respond(HttpStatusCode.OK, commandsController.getCatalog())
            }

            post("/execute") {
                val clientId = call.authenticatedClient.clientId
                val request = call.receive<ExecuteCommandRequest>()
                request.validate()
                val job = commandsController.executeCommand(clientId = clientId, request = request)
                val status = if (request.streamOutput || job.status == CommandJobStatus.RUNNING) {
                    HttpStatusCode.Accepted
                } else {
                    HttpStatusCode.OK
                }
                call.respond(status, job)
            }

            get("/{commandId}") {
                val commandId = call.parameters["commandId"]?.trim().orEmpty()
                if (commandId.isEmpty()) {
                    throw SynkroApiException(
                        httpStatus = HttpStatusCode.BadRequest,
                        code = ErrorCodes.VALIDATION_ERROR,
                        category = ErrorCategory.VALIDATION,
                        message = "Missing commandId path parameter.",
                        details = buildJsonObject {
                            put("fields", buildJsonArray { add(JsonPrimitive("commandId")) })
                        },
                        retryable = false,
                    )
                }
                call.respond(HttpStatusCode.OK, commandsController.getCommandJob(commandId))
            }

            post("/{commandId}/cancel") {
                val clientId = call.authenticatedClient.clientId
                val commandId = call.parameters["commandId"]?.trim().orEmpty()
                if (commandId.isEmpty()) {
                    throw SynkroApiException(
                        httpStatus = HttpStatusCode.BadRequest,
                        code = ErrorCodes.VALIDATION_ERROR,
                        category = ErrorCategory.VALIDATION,
                        message = "Missing commandId path parameter.",
                        details = buildJsonObject {
                            put("fields", buildJsonArray { add(JsonPrimitive("commandId")) })
                        },
                        retryable = false,
                    )
                }
                commandsController.cancelCommandJob(clientId = clientId, commandId = commandId)
                call.respond(HttpStatusCode.Accepted)
            }
        }
    }
}
