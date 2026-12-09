package com.pynapli.server.swipe

import com.pynapli.server.distance.toPublicDistanceLabel
import com.pynapli.server.distance.toPublicDistanceMeters
import com.pynapli.server.media.MediaAssetUrlResolver
import com.pynapli.server.media.MediaImageResolver
import com.pynapli.server.media.MediaImageSet
import com.pynapli.server.media.forAssetsOrOriginals
import com.pynapli.shared.network.dto.LinkedPartnerMiniDto
import com.pynapli.shared.network.dto.MatchDto
import com.pynapli.shared.network.dto.SwipeActionResponseDto
import com.pynapli.shared.network.dto.SwipeCardDto
import java.util.UUID

internal class SwipeDtoMapper(
    private val mediaAssetUrlResolver: MediaAssetUrlResolver?,
    // G2-2: partner minis use the Grid thumbnail when ready; every photo carries a stable cache key.
    // S2-5b: card photos use the card-size rendition when ready.
    private val mediaImages: MediaImageResolver? = null,
) {
    /** One readiness lookup for a page of cards (every photo they show, and their partner minis). */
    suspend fun imagesFor(cards: List<SwipeCardRecord>): MediaImageSet =
        mediaImages.forAssetsOrOriginals(
            mediaAssetUrlResolver,
            cards.flatMap { card -> card.photoSourceIds().take(MAX_VISIBLE_PHOTOS) + card.linkedPartnerThumbnailMediaAssetId },
        )

    fun cardToDto(
        card: SwipeCardRecord,
        rankToken: String,
        online: Boolean,
        onlineUserIds: Set<UUID>,
        images: MediaImageSet = MediaImageSet.originalsOnly(mediaAssetUrlResolver),
        // S2-2: a like on this card would be refused (needs Select); decided by the caller.
        beyondReach: Boolean = false,
    ): SwipeCardDto {
        // A Swipe card is full-bleed: the 1080 px card rendition when ready, else the original (a
        // 480 px thumbnail would be soft there). S2-5b.
        val photos =
            if (mediaAssetUrlResolver == null) {
                emptyList()
            } else {
                card.photoSourceIds().take(MAX_VISIBLE_PHOTOS).mapNotNull { images.card(it) }
            }
        val resolvedPhotoUrls = photos.map { it.url }
        val partnerTile = images.tile(card.linkedPartnerThumbnailMediaAssetId)
        return SwipeCardDto(
            userId = card.userId.toString(),
            displayName = card.displayName,
            displayAge = card.displayAge,
            distanceLabel = if (card.showDistance) card.distanceMeters.toPublicDistanceLabel() else null,
            distanceMeters = if (card.showDistance) card.distanceMeters.toPublicDistanceMeters() else null,
            photoUrl = resolvedPhotoUrls.firstOrNull(),
            photoUrls = resolvedPhotoUrls,
            photoCacheKeys = photos.map { it.cacheKey },
            photoThumbnailCacheKey = images.thumbnailCacheKey(card.photoSourceIds().firstOrNull()),
            linkedPartner =
                card.linkedPartnerUserId?.let { partnerUserId ->
                    LinkedPartnerMiniDto(
                        userId = partnerUserId.toString(),
                        displayName = card.linkedPartnerDisplayName,
                        thumbnailUrl = partnerTile?.url,
                        thumbnailCacheKey = partnerTile?.cacheKey,
                        online = partnerUserId in onlineUserIds,
                        // Only inside the shown mini: a stripped partner takes these with it.
                        age = card.linkedPartnerAge,
                        gender = card.linkedPartnerGender,
                    )
                },
            rankToken = rankToken,
            online = online,
            shortBio = card.bio.toShortBio(),
            verified = card.verified,
            // RT-5 D1: the link's joint couple selfie, with the partner shown.
            coupleVerified = card.linkedPartnerUserId != null && card.linkedPartnerVerified,
            visiting = card.visiting,
            beyondReach = beyondReach,
            outsideYourFilters = card.outsideYourFilters,
            // S2-3b: disclosed by the sender (SwipeDeckPineapple); the note only with the badge.
            pineappleLike = card.pineappleLikedAt != null,
            pineappleNote = card.pineappleNote?.takeIf { card.pineappleLikedAt != null },
            // S2-4b (SwipeCardIdentity): per viewer, hydrated for the page; tags are never logged.
            gender = card.gender,
            fresh = card.fresh,
            tonightActive = card.tonightActive,
            visitingFrom = card.visitingFrom?.toString(),
            visitingUntil = card.visitingFrom?.let { (card.visitingUntil ?: it).toString() },
            lifestyleTags = card.lifestyleTags,
            experienceLevel = card.experienceLevel,
            logisticsTags = card.logisticsTags,
            intents = card.intents,
        )
    }
}

private fun SwipeCardRecord.photoSourceIds(): List<UUID> = thumbnailMediaAssetIds.ifEmpty { listOfNotNull(thumbnailMediaAssetId) }

internal fun SwipeActionRecord.toResponseDto(viewerUserId: UUID): SwipeActionResponseDto =
    SwipeActionResponseDto(
        recorded = true,
        match = match?.toDto(viewerUserId),
    )

internal fun MatchRecord.toDto(viewerUserId: UUID): MatchDto =
    MatchDto(
        matchId = matchId.toString(),
        matchedUserId = if (userA == viewerUserId) userB.toString() else userA.toString(),
        matchedDisplayName = null,
        matchedPhotoUrl = null,
        createdAt = createdAt.toString(),
    )

private fun String?.toShortBio(): String? {
    val trimmed = this?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    return if (trimmed.length <= MAX_SHORT_BIO_CHARS) trimmed else trimmed.take(MAX_SHORT_BIO_CHARS)
}

private const val MAX_SHORT_BIO_CHARS = 120
private const val MAX_VISIBLE_PHOTOS = 5
