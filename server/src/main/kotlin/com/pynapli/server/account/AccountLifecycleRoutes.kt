package com.pynapli.server.account

import com.pynapli.server.auth.AuthService
import com.pynapli.server.auth.authenticatedUserWithoutActivity
import com.pynapli.server.auth.requiredBearerToken
import com.pynapli.shared.network.dto.DataExportRequestDto
import com.pynapli.shared.network.dto.DeleteAccountRequestDto
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.request.receiveNullable
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException

fun Application.configureAccountLifecycleRoutes(
    authService: AuthService,
    accountLifecycleService: AccountLifecycleService,
) {
    routing {
        // Status only (SEC-1 review): never the download link, which a stolen session alone must not get.
        get("/v1/account/data-export") {
            val user = call.authenticatedUserWithoutActivity(authService)
            val latest = accountLifecycleService.latestDataExportRequest(user.id)
            if (latest == null) {
                call.respond(HttpStatusCode.NoContent)
            } else {
                call.respond(latest)
            }
        }

        post("/v1/account/data-export") {
            val user = call.authenticatedUserWithoutActivity(authService)
            // SEC-1 step-up: the archive is the whole account, so a session alone is not enough. The body
            // is optional (older clients send none; they get REAUTH_REQUIRED / RECENT_SIGN_IN_REQUIRED).
            val request = call.optionalBody<DataExportRequestDto>()
            val verifiedAddress = authService.requireRecentAuthentication(call.requiredBearerToken(), user.id, request?.reauth)
            call.respond(accountLifecycleService.requestDataExport(user.id, verifiedAddress))
        }

        // SEC-1 review: the ready export's download link, behind the same step-up as creating it.
        post("/v1/account/data-export/link") {
            val user = call.authenticatedUserWithoutActivity(authService)
            val request = call.optionalBody<DataExportRequestDto>()
            authService.requireRecentAuthentication(call.requiredBearerToken(), user.id, request?.reauth)
            call.respond(accountLifecycleService.dataExportLink(user.id))
        }

        // Capability URL (local storage only): opened in a browser, which sends no bearer token, so the
        // random key in the link authorizes the download, like a GCS signed URL. Only the owner ever
        // sees the link (POST /link, behind the step-up), and it stops working when the export expires.
        get("/v1/account/data-export/{requestId}/download") {
            val requestId = call.parameters["requestId"].orEmpty()
            val key = call.request.queryParameters["key"].orEmpty()
            val archive = accountLifecycleService.downloadExport(requestId, key)
            call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"${archive.filename}\"")
            call.respondBytes(archive.bytes, ContentType.parse(archive.contentType))
        }

        post("/v1/account/delete") {
            val token = call.requiredBearerToken()
            // Deleting the account is not activity, and it ends presence at once (privacy review F3).
            val user = authService.authenticateWithoutActivity(token)
            val request = call.receive<DeleteAccountRequestDto>()
            // SEC-1 step-up: deletion can't be undone, so a session alone is not enough.
            val verifiedAddress = authService.requireRecentAuthentication(token, user.id, request.reauth)
            val response = accountLifecycleService.deleteAccount(user.id, request.confirmation, verifiedAddress)
            authService.invalidateCachedSessionsForUser(user.id)
            authService.endPresence(user.id)
            call.respond(response)
        }
    }
}

/** The JSON body, or null when there is none (or it doesn't parse): for a route whose body is optional. */
private suspend inline fun <reified T : Any> ApplicationCall.optionalBody(): T? =
    try {
        receiveNullable<T>()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        null
    }
