package com.pynapli.server.swipe

import com.pynapli.shared.network.dto.SwipeCardDto
import java.time.Instant
import java.util.UUID

internal class SwipeDeckPageBuilder(
    private val deckTokenCodec: SwipeDeckTokenCodec,
    private val dtoMapper: SwipeDtoMapper,
) {
    suspend fun buildPageItems(
        pageCards: List<SwipeCardRecord>,
        deckSession: IssuedSwipeDeckSession,
        viewerUserId: UUID,
        scopeHash: String,
        startPosition: Int,
        onlineUserIds: Set<UUID>,
        dealtAt: Instant,
        // S2-2: the cards whose like would be refused for this viewer (DestinationReachPolicy).
        beyondReachUserIds: Set<UUID> = emptySet(),
    ): List<SwipeDeckPageItem> {
        val images = dtoMapper.imagesFor(pageCards)
        return pageCards.mapIndexed { index, card ->
            val position = startPosition + index
            val cardToken =
                deckTokenCodec.issueCardToken(
                    deckSessionId = deckSession.deckSessionId,
                    viewerUserId = viewerUserId,
                    targetUserId = card.userId,
                    scopeHash = scopeHash,
                    generatedAt = deckSession.generatedAt,
                    expiresAt = deckSession.expiresAt,
                    position = position,
                )
            SwipeDeckPageItem(
                dto =
                    dtoMapper.cardToDto(
                        card = card,
                        rankToken = cardToken,
                        online = card.userId in onlineUserIds,
                        onlineUserIds = onlineUserIds,
                        images = images,
                        beyondReach = card.userId in beyondReachUserIds,
                    ),
                persistedCard =
                    SwipeDeckSessionCardRecord(
                        cardId = UUID.randomUUID(),
                        sessionId = deckSession.sessionId,
                        viewerUserId = viewerUserId,
                        targetUserId = card.userId,
                        cardTokenHash = deckTokenCodec.tokenHash(cardToken),
                        position = position,
                        dealtAt = dealtAt,
                        // Exactly the partner mini this viewer is shown (Viewed Me from Swipe).
                        shownPartnerUserId = card.linkedPartnerUserId,
                    ),
            )
        }
    }
}

internal data class SwipeDeckPageItem(
    val dto: SwipeCardDto,
    val persistedCard: SwipeDeckSessionCardRecord,
)
