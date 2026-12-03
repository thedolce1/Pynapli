package com.pynapli.server.media

import com.pynapli.server.auth.AuthService
import com.pynapli.server.auth.authenticatedUser
import com.pynapli.shared.network.dto.CompleteMediaUploadRequestDto
import com.pynapli.shared.network.dto.CreateMediaUploadRequestDto
import com.pynapli.shared.network.dto.MEDIA_VIDEO_MAX_BYTES
import com.pynapli.shared.network.dto.ReorderMediaAlbumRequestDto
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing

fun Application.configureMediaRoutes(
    authService: AuthService,
    mediaService: MediaService,
    localUploadStorage: LocalMediaUploadStorage? = null,
) {
    routing {
        route("/v1/media/uploads") {
            localUploadStorage?.let { storage ->
                get("/local/{assetId}") {
                    val assetId = call.parameters["assetId"] ?: throw MediaException("MEDIA_ASSET_NOT_FOUND")
                    val content = storage.loadUpload(assetId)
                    call.respondBytes(
                        bytes = content.bytes,
                        contentType = ContentType.parse(content.contentType),
                    )
                }

                // Local/test only (this block exists only with local storage): the server-made grid
                // thumbnail. Read-only; no route writes it.
                get("/local/{assetId}/thumb") {
                    val assetId = call.parameters["assetId"] ?: throw MediaException("MEDIA_ASSET_NOT_FOUND")
                    call.respondBytes(
                        bytes = storage.loadThumbnail(assetId),
                        contentType = ContentType.Image.JPEG,
                    )
                }

                // Local/test only: the server-made card rendition (S2-5b). Read-only; no route writes it.
                get("/local/{assetId}/card") {
                    val assetId = call.parameters["assetId"] ?: throw MediaException("MEDIA_ASSET_NOT_FOUND")
                    call.respondBytes(
                        bytes = storage.loadCard(assetId),
                        contentType = ContentType.Image.JPEG,
                    )
                }

                put("/local/{assetId}") {
                    val assetId = call.parameters["assetId"] ?: throw MediaException("MEDIA_ASSET_NOT_FOUND")
                    call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()?.let { contentLength ->
                        if (contentLength > MEDIA_VIDEO_MAX_BYTES) {
                            throw MediaException("MEDIA_FILE_TOO_LARGE")
                        }
                    }
                    val bytes = call.receive<ByteArray>()
                    storage.saveUpload(
                        mediaAssetIdText = assetId,
                        contentType = call.request.headers[HttpHeaders.ContentType],
                        bytes = bytes,
                    )
                    call.respond(HttpStatusCode.OK)
                }
            }

            post {
                val user = call.authenticatedUser(authService)
                val request = call.receive<CreateMediaUploadRequestDto>()
                call.respond(mediaService.createUploadSlot(user.id, request))
            }

            post("/{assetId}/complete") {
                val user = call.authenticatedUser(authService)
                val assetId = call.parameters["assetId"] ?: throw MediaException("MEDIA_ASSET_NOT_FOUND")
                val request = call.receive<CompleteMediaUploadRequestDto>()
                call.respond(mediaService.completeUpload(user.id, assetId, request))
            }
        }

        delete("/v1/media/assets/{assetId}") {
            val user = call.authenticatedUser(authService)
            val assetId = call.parameters["assetId"] ?: throw MediaException("MEDIA_ASSET_NOT_FOUND")
            mediaService.deleteAsset(user.id, assetId)
            call.respond(HttpStatusCode.OK)
        }

        route("/v1/media/albums") {
            get("/{kind}") {
                val user = call.authenticatedUser(authService)
                val kind = call.parameters["kind"] ?: throw MediaException("INVALID_MEDIA_ALBUM_KIND")
                call.respond(mediaService.listOwnAlbum(user.id, kind))
            }

            put("/{kind}/order") {
                val user = call.authenticatedUser(authService)
                val kind = call.parameters["kind"] ?: throw MediaException("INVALID_MEDIA_ALBUM_KIND")
                val request = call.receive<ReorderMediaAlbumRequestDto>()
                call.respond(mediaService.reorderAlbum(user.id, kind, request))
            }

            get("/private/grants") {
                val user = call.authenticatedUser(authService)
                call.respond(mediaService.listOwnPrivateAlbumGrants(user.id))
            }

            post("/private/grants/{granteeUserId}/revoke") {
                val user = call.authenticatedUser(authService)
                val granteeUserId = call.parameters["granteeUserId"] ?: throw MediaException("INVALID_ID")
                call.respond(mediaService.revokePrivateAlbumAccess(user.id, granteeUserId))
            }
        }

        get("/v1/media/users/{ownerUserId}/albums/private") {
            val user = call.authenticatedUser(authService)
            val ownerUserId = call.parameters["ownerUserId"] ?: throw MediaException("INVALID_ID")
            call.respond(mediaService.listPrivateAlbumForViewer(user.id, ownerUserId))
        }
    }
}
