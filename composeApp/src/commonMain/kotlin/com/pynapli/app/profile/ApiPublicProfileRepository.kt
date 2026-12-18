package com.pynapli.app.profile

import com.pynapli.app.media.MediaAlbumItemUi
import com.pynapli.app.media.MediaAlbumKindUi
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.core.result.map
import com.pynapli.shared.network.PynapliApiClient
import com.pynapli.shared.network.dto.BlockSummaryDto
import com.pynapli.shared.network.dto.BlockUserRequestDto
import com.pynapli.shared.network.dto.CreateReportRequestDto
import com.pynapli.shared.network.dto.HiddenProfileSummaryDto
import com.pynapli.shared.network.dto.MediaAlbumItemDto
import com.pynapli.shared.network.dto.PublicProfileDto
import com.pynapli.shared.network.dto.ReportDto
import com.pynapli.shared.network.dto.RequestAlbumAccessRequestDto
import com.pynapli.shared.network.dto.RequestAlbumAccessResponseDto
import com.pynapli.shared.network.dto.SendFlirtRequestDto
import com.pynapli.shared.network.dto.SendFlirtResponseDto

class ApiPublicProfileRepository(
    private val apiClient: PynapliApiClient,
) : PublicProfileRepository {
    override suspend fun loadProfile(userId: String): AppResult<PublicProfileDto> = apiClient.getPublicProfile(userId)

    override suspend fun loadProfileFromSwipe(userId: String): AppResult<PublicProfileDto> = apiClient.getPublicProfileFromSwipe(userId)

    override suspend fun likeBack(userId: String) = apiClient.likeBack(userId)

    override suspend fun sendFlirt(
        userId: String,
        source: String?,
    ): AppResult<SendFlirtResponseDto> = apiClient.sendFlirt(SendFlirtRequestDto(targetUserId = userId, source = source))

    override suspend fun requestAlbumAccess(userId: String): AppResult<RequestAlbumAccessResponseDto> = apiClient.requestAlbumAccess(RequestAlbumAccessRequestDto(targetUserId = userId))

    override suspend fun loadPrivateAlbum(userId: String): AppResult<List<MediaAlbumItemUi>> =
        apiClient.listUserPrivateAlbum(userId).map { value ->
            value.items.map { item ->
                // The server signs a URL only after its grant check (SEC-3): never build one here.
                item.toPrivateAlbumUi(mediaUrl = item.mediaAsset.contentUrl, thumbnailUrl = item.mediaAsset.thumbnailUrl)
            }
        }

    override suspend fun blockUser(
        userId: String,
        reason: String?,
        alsoBlockLinkedPartner: Boolean,
    ): AppResult<BlockSummaryDto> = apiClient.blockUser(userId, BlockUserRequestDto(reason = reason, alsoBlockLinkedPartner = alsoBlockLinkedPartner))

    override suspend fun hideProfile(userId: String): AppResult<HiddenProfileSummaryDto> = apiClient.hideProfile(userId)

    override suspend fun setFavorite(
        userId: String,
        favorite: Boolean,
    ): AppResult<com.pynapli.shared.network.dto.FavoriteStatusDto> = if (favorite) apiClient.addFavorite(userId) else apiClient.removeFavorite(userId)

    override suspend fun submitReport(
        userId: String,
        targetType: String,
        category: String,
        note: String?,
        targetId: String?,
    ): AppResult<ReportDto> =
        apiClient.submitReport(
            CreateReportRequestDto(
                reportedUserId = userId,
                targetType = targetType,
                targetId = targetId,
                category = category,
                note = note,
            ),
        )
}

internal fun MediaAlbumItemDto.toPrivateAlbumUi(
    mediaUrl: String? = null,
    thumbnailUrl: String? = null,
): MediaAlbumItemUi =
    MediaAlbumItemUi(
        mediaAssetId = mediaAsset.mediaAssetId,
        albumId = albumId,
        albumKind = MediaAlbumKindUi.Private,
        mediaType = mediaAsset.mediaType,
        contentType = mediaAsset.contentType,
        processingStatus = mediaAsset.processingStatus,
        moderationStatus = mediaAsset.moderationStatus,
        sortOrder = sortOrder,
        createdAt = addedAt,
        mediaUrl = mediaUrl,
        thumbnailUrl = thumbnailUrl,
    )
