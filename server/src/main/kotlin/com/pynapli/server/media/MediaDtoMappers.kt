package com.pynapli.server.media

import com.pynapli.shared.network.dto.MediaAlbumDto
import com.pynapli.shared.network.dto.MediaAlbumItemDto
import com.pynapli.shared.network.dto.MediaAssetDto
import java.util.UUID

internal fun MediaAlbumItemRecord.toDto(
    mediaAssetUrlResolver: MediaAssetUrlResolver?,
    viewerUserId: UUID,
): MediaAlbumItemDto =
    MediaAlbumItemDto(
        albumId = albumId.toString(),
        mediaAsset = mediaAsset.toDto(mediaAssetUrlResolver, viewerUserId),
        sortOrder = sortOrder,
        addedAt = addedAt.toString(),
    )

internal fun MediaAlbumRecord.toDto(): MediaAlbumDto =
    MediaAlbumDto(
        albumId = albumId.toString(),
        ownerUserId = ownerUserId.toString(),
        kind = kind,
        title = title,
        visibilityStatus = visibilityStatus,
        createdAt = createdAt.toString(),
        updatedAt = updatedAt.toString(),
    )

/**
 * [viewerUserId] is who the DTO is for. Slice 3: once a private album photo's renditions are ready
 * ([MediaAssetRecord.privateRenditionsReady], only ever set for private/chat photos, so profile photos
 * are unchanged), the original is owner-only: anyone else gets the 1080 px copy as [MediaAssetDto.contentUrl],
 * and everyone the 480 px copy as [MediaAssetDto.thumbnailUrl]. Until then the original, as before.
 */
internal fun MediaAssetRecord.toDto(
    mediaAssetUrlResolver: MediaAssetUrlResolver?,
    viewerUserId: UUID,
): MediaAssetDto =
    MediaAssetDto(
        mediaAssetId = mediaAssetId.toString(),
        ownerUserId = ownerUserId.toString(),
        mediaType = mediaType,
        contentType = contentType,
        byteSize = byteSize,
        pixelWidth = pixelWidth,
        pixelHeight = pixelHeight,
        moderationStatus = moderationStatus,
        processingStatus = processingStatus,
        createdAt = createdAt.toString(),
        updatedAt = updatedAt.toString(),
        // Authorized callers only: album items are returned after grant checks, so attaching a
        // signed content URL here does not leak access. Clients use only this URL (SEC-3: they never
        // build one; local storage signs its route too).
        contentUrl =
            if (privateRenditionsReady && viewerUserId != ownerUserId) {
                mediaAssetUrlResolver?.privateViewContentUrl(mediaAssetId)
            } else {
                mediaAssetUrlResolver?.publicContentUrl(mediaAssetId)
            },
        thumbnailUrl = if (privateRenditionsReady) mediaAssetUrlResolver?.privateThumbnailContentUrl(mediaAssetId) else null,
    )
