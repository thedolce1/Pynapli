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
    localUrlSigner: LocalMediaUrlSigner? = null,
) {
    routing {
        route("/v1/media/uploads") {
            localUploadStorage?.let { storage ->
                // SEC-3 finding 9: local/demo only (this block exists only with local storage). Every
                // request must carry a LocalMediaUrlSigner signature for exactly this asset and
                // rendition (GET) or this asset, content type, size cap and staging flag (PUT), unexpired.
                // Without a signer the routes refuse everything (fail closed).
                get("/local/{assetId}") {
                    val assetId = call.authorizedLocalGet(localUrlSigner, LocalMediaUrlSigner.RENDITION_ORIGINAL)
                    val content = storage.loadUpload(assetId.toString())
                    call.response.headers.append("X-Content-Type-Options", "nosniff")
                    // Private bytes: HttpPlugin leaves local downloads cacheable, so say no-store here (as GCS does).
                    call.response.headers.append(HttpHeaders.CacheControl, MediaCachePolicy.PRIVATE)
                    call.respondBytes(
                        bytes = content.bytes,
                        contentType = ContentType.parse(content.contentType),
                    )
                }

                // The server-made grid thumbnail. Read-only; no route writes it.
                get("/local/{assetId}/thumb") {
                    val assetId = call.authorizedLocalGet(localUrlSigner, LocalMediaUrlSigner.RENDITION_THUMBNAIL)
                    call.response.headers.append("X-Content-Type-Options", "nosniff")
                    call.respondBytes(
                        bytes = storage.loadThumbnail(assetId.toString()),
                        contentType = ContentType.Image.JPEG,
                    )
                }

                // The server-made card rendition (S2-5b). Read-only; no route writes it.
                get("/local/{assetId}/card") {
                    val assetId = call.authorizedLocalGet(localUrlSigner, LocalMediaUrlSigner.RENDITION_CARD)
                    call.response.headers.append("X-Content-Type-Options", "nosniff")
                    call.respondBytes(
                        bytes = storage.loadCard(assetId.toString()),
                        contentType = ContentType.Image.JPEG,
                    )
                }

                // Slice 3: the server-made private album / chat photo renditions. Read-only; no route writes them.
                get("/local/{assetId}/private-thumb") {
                    val assetId = call.authorizedLocalGet(localUrlSigner, LocalMediaUrlSigner.RENDITION_PRIVATE_THUMB)
                    call.response.headers.append("X-Content-Type-Options", "nosniff")
                    // Private bytes: HttpPlugin leaves local downloads cacheable, so say no-store here (as GCS does).
                    call.response.headers.append(HttpHeaders.CacheControl, MediaCachePolicy.PRIVATE)
                    call.respondBytes(
                        bytes = storage.loadPrivateRendition(assetId.toString(), LocalPrivateRendition.THUMB),
                        contentType = ContentType.Image.JPEG,
                    )
                }

                get("/local/{assetId}/private-view") {
                    val assetId = call.authorizedLocalGet(localUrlSigner, LocalMediaUrlSigner.RENDITION_PRIVATE_VIEW)
                    call.response.headers.append("X-Content-Type-Options", "nosniff")
                    // Private bytes: HttpPlugin leaves local downloads cacheable, so say no-store here (as GCS does).
                    call.response.headers.append(HttpHeaders.CacheControl, MediaCachePolicy.PRIVATE)
                    call.respondBytes(
                        bytes = storage.loadPrivateRendition(assetId.toString(), LocalPrivateRendition.VIEW),
                        contentType = ContentType.Image.JPEG,
                    )
                }

                put("/local/{assetId}") {
                    val assetId = call.localAssetIdOrThrow()
                    val query = call.request.queryParameters
                    val grant =
                        localUrlSigner?.verifyPut(
                            mediaAssetId = assetId,
                            contentType = query["ct"],
                            maxBytes = query["max"],
                            stage = query["stage"],
                            expires = query["exp"],
                            signature = query["sig"],
                        ) ?: throw MediaException("MEDIA_URL_NOT_AUTHORIZED")
                    // The signed Content-Type, exactly (GCS refuses a mismatch the same way).
                    val sentType =
                        call.request.headers[HttpHeaders.ContentType]
                            ?.substringBefore(';')
                            ?.trim()
                            ?.lowercase()
                    if (sentType != grant.contentType.lowercase()) throw MediaException("MEDIA_URL_NOT_AUTHORIZED")
                    val cap = minOf(grant.maxBytes, MEDIA_VIDEO_MAX_BYTES)
                    call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()?.let { contentLength ->
                        if (contentLength > cap) throw MediaException("MEDIA_FILE_TOO_LARGE")
                    }
                    val bytes = call.receive<ByteArray>()
                    if (bytes.size > cap) throw MediaException("MEDIA_FILE_TOO_LARGE")
                    storage.saveUpload(
                        mediaAssetIdText = assetId.toString(),
                        contentType = grant.contentType,
                        bytes = bytes,
                        staged = grant.staged,
                        // Create-only, like the GCS precondition: approved bytes can't be replaced.
                        createOnly = true,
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

private fun io.ktor.server.application.ApplicationCall.localAssetIdOrThrow(): java.util.UUID {
    val text = parameters["assetId"] ?: throw MediaException("MEDIA_ASSET_NOT_FOUND")
    return runCatching { java.util.UUID.fromString(text) }.getOrElse { throw MediaException("INVALID_ID") }
}

private fun io.ktor.server.application.ApplicationCall.authorizedLocalGet(
    signer: LocalMediaUrlSigner?,
    rendition: String,
): java.util.UUID {
    val assetId = localAssetIdOrThrow()
    val query = request.queryParameters
    if (signer == null || !signer.verifyGet(assetId, rendition, query["exp"], query["sig"])) {
        throw MediaException("MEDIA_URL_NOT_AUTHORIZED")
    }
    return assetId
}
