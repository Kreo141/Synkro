package com.synkro.server.core.server.http

import com.synkro.server.core.server.auth.TokenService
import com.synkro.server.core.server.auth.authenticateBearer
import com.synkro.server.core.server.auth.authenticatedClient
import com.synkro.server.core.server.contract.ErrorCategory
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.SendSmsRequest
import com.synkro.server.core.server.contract.SendSmsResponse
import com.synkro.server.core.server.contract.SmsConversationListResponse
import com.synkro.server.core.server.contract.SmsMessageListResponse
import com.synkro.server.core.server.contract.SmsSubscriptionListResponse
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
 * Pure-JVM controller interface for `/api/v1/sms*` routes (Tasks S-15 & S-16).
 */
interface SmsController {
    suspend fun listConversations(limit: Int, cursor: String?): SmsConversationListResponse

    suspend fun listMessages(threadId: String, limit: Int, cursor: String?): SmsMessageListResponse

    suspend fun sendSms(clientId: String, request: SendSmsRequest): SendSmsResponse

    suspend fun listSubscriptions(): SmsSubscriptionListResponse
}

fun Route.configureSmsRoutes(
    tokenService: TokenService,
    smsController: SmsController,
) {
    authenticateBearer(tokenService) {
        route("/sms") {
            get("/conversations") {
                val limit = CursorCodec.parseLimit(call.request.queryParameters["limit"], defaultLimit = 50)
                val cursor = call.request.queryParameters["cursor"]
                call.respond(HttpStatusCode.OK, smsController.listConversations(limit = limit, cursor = cursor))
            }

            get("/conversations/{threadId}/messages") {
                val threadId = call.parameters["threadId"]?.trim().orEmpty()
                if (threadId.isEmpty()) {
                    throw SynkroApiException(
                        httpStatus = HttpStatusCode.BadRequest,
                        code = ErrorCodes.VALIDATION_ERROR,
                        category = ErrorCategory.VALIDATION,
                        message = "Missing threadId path parameter.",
                        details = buildJsonObject {
                            put("fields", buildJsonArray { add(JsonPrimitive("threadId")) })
                        },
                        retryable = false,
                    )
                }
                val limit = CursorCodec.parseLimit(call.request.queryParameters["limit"], defaultLimit = 50)
                val cursor = call.request.queryParameters["cursor"]
                call.respond(
                    HttpStatusCode.OK,
                    smsController.listMessages(threadId = threadId, limit = limit, cursor = cursor),
                )
            }

            post("/send") {
                val clientId = call.authenticatedClient.clientId
                val request = call.receive<SendSmsRequest>()
                request.validate()
                val response = smsController.sendSms(clientId = clientId, request = request)
                call.respond(HttpStatusCode.Accepted, response)
            }

            get("/subscriptions") {
                call.respond(HttpStatusCode.OK, smsController.listSubscriptions())
            }
        }
    }
}
