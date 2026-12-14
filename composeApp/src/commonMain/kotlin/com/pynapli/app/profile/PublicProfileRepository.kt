package com.pynapli.app.profile

import com.pynapli.app.media.MediaAlbumItemUi
import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.BlockSummaryDto
import com.pynapli.shared.network.dto.FavoriteStatusDto
import com.pynapli.shared.network.dto.HiddenProfileSummaryDto
import com.pynapli.shared.network.dto.PublicProfileDto
import com.pynapli.shared.network.dto.ReportDto
import com.pynapli.shared.network.dto.RequestAlbumAccessResponseDto
import com.pynapli.shared.network.dto.SendFlirtResponseDto

interface PublicProfileRepository {
    suspend fun loadProfile(userId: String): AppResult<PublicProfileDto>

    /** The same profile opened from Swipe: no Viewed Me row (S2-1, founder decision 2026-12-01). */
    suspend fun loadProfileFromSwipe(userId: String): AppResult<PublicProfileDto> = loadProfile(userId)

    suspend fun sendFlirt(
        userId: String,
        source: String? = null,
    ): AppResult<SendFlirtResponseDto>

    suspend fun requestAlbumAccess(userId: String): AppResult<RequestAlbumAccessResponseDto>

    suspend fun loadPrivateAlbum(userId: String): AppResult<List<MediaAlbumItemUi>>

    // MC-2: [alsoBlockLinkedPartner] asks the server to block the visible linked partner too (it decides).
    suspend fun blockUser(
        userId: String,
        reason: String?,
        alsoBlockLinkedPartner: Boolean = false,
    ): AppResult<BlockSummaryDto>

    suspend fun hideProfile(userId: String): AppResult<HiddenProfileSummaryDto>

    suspend fun submitReport(
        userId: String,
        targetType: String,
        category: String,
        note: String?,
        targetId: String? = null,
    ): AppResult<ReportDto>

    /** Stars or un-stars [userId] (private Favorites). Idempotent on the server. */
    suspend fun setFavorite(
        userId: String,
        favorite: Boolean,
    ): AppResult<FavoriteStatusDto> = AppResult.Failure(AppError(code = "NOT_SUPPORTED", message = "Not available."))

    /** P-3b R6: an individual like-back from the profile (the server's like-back, same rules as Likes You). */
    suspend fun likeBack(userId: String): AppResult<com.pynapli.shared.network.dto.SwipeActionResponseDto> = AppResult.Failure(AppError(code = "NOT_SUPPORTED", message = "Not available."))
}
