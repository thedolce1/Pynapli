package com.pynapli.server.swipe

import com.pynapli.server.discovery.DiscoveryFilters
import com.pynapli.server.presence.PresenceService
import com.pynapli.server.profiling.profile
import com.pynapli.server.safety.BlockRepository
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.RateLimitedAction
import com.pynapli.server.safety.RiskPolicyService
import com.pynapli.server.subscriptions.EntitlementPolicy
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.shared.network.dto.SubscriptionTier
import com.pynapli.shared.network.dto.SwipeAction
import com.pynapli.shared.network.dto.SwipeRewindResponseDto
import java.time.Clock
import java.util.UUID

internal class SwipeRewindAction(
    private val repository: SwipeRepository,
    private val dtoMapper: SwipeDtoMapper,
    private val blockRepository: BlockRepository?,
    private val rateLimitService: RateLimitService?,
    private val riskPolicyService: RiskPolicyService?,
    private val subscriptionService: SubscriptionService?,
    private val presenceService: PresenceService?,
    private val deckTokenCodec: SwipeDeckTokenCodec,
    private val clock: Clock,
    private val contactBlockVisibility: com.pynapli.server.contactblocks.ContactBlockVisibility? = null,
    // The viewer's own hides: the rewound card drops a partner the viewer hid, as Grid and Favorites do.
    private val hiddenProfileRepository: com.pynapli.server.safety.HiddenProfileRepository? = null,
    // S2-2: the rewound card says whether liking it needs Select, as every dealt card does.
    private val destinationReachPolicy: com.pynapli.server.location.DestinationReachPolicy? = null,
    // S2-7: dots only for members the Swipe deck could show (onlineSwipeUserIdsFor).
    private val presenceVisibility: com.pynapli.server.presence.PresenceVisibility? = null,
) {
    suspend fun rewind(viewerUserId: UUID): SwipeRewindResponseDto {
        if (profile("swipe.rewind.risk") { riskPolicyService?.isSocialActionRestricted(viewerUserId) == true }) {
            throw SwipeException("RISK_RESTRICTED")
        }
        val policy =
            profile("swipe.rewind.policy") {
                subscriptionService?.getPolicy(viewerUserId) ?: EntitlementPolicy.unrestricted()
            }
        if (policy.tier == SubscriptionTier.FREE) {
            throw SwipeException("ENTITLEMENT_REQUIRED")
        }
        if (profile("swipe.rewind.rateLimit") {
                rateLimitService?.check(viewerUserId, RateLimitedAction.SWIPE_ACTION)?.allowed == false
            }
        ) {
            throw SwipeException("RATE_LIMITED")
        }

        // S2-4a "Who can like me": a rewind never re-deals someone the deck would not deal, by the deck's
        // rule (the viewer is a couple to a target only when their partner is shown to that target).
        // S2-4a "Who can like me", the reversed partner gate: contact blocks are deliberately NOT read here
        // (always empty). Reading the partner's contact blocks would let a couple confirm whose email an
        // address is by watching this member's deck (ContactBlockVisibility: nothing the blocker observes may
        // depend on a block). Accepted residual: a target the partner contact-blocks still reads them as a couple.
        val likerPartnerHidesFrom = emptySet<UUID>()
        val candidate =
            profile("swipe.rewind.findCandidate") {
                repository.findLatestRewindableAction(
                    viewerUserId = viewerUserId,
                    radiusMeters = SWIPE_MAX_RADIUS_METERS,
                    likerPartnerHidesFrom = likerPartnerHidesFrom,
                )
            } ?: return SwipeRewindResponseDto(rewound = false, code = NOTHING_TO_REWIND)
        if (profile("swipe.rewind.blocks") {
                blockRepository?.isBlockedEitherWay(viewerUserId, candidate.targetUserId) == true
            }
        ) {
            return SwipeRewindResponseDto(rewound = false, code = NOTHING_TO_REWIND)
        }
        // "Hide from people you know": never deal back someone hiding from the viewer (a pass isn't an
        // interaction, so a pass from before the block can be the latest one), nor their partner mini.
        val hiddenFromViewerIds = contactBlockVisibility?.hiddenFrom(viewerUserId).orEmpty()
        if (candidate.targetUserId in hiddenFromViewerIds) return SwipeRewindResponseDto(rewound = false, code = NOTHING_TO_REWIND)
        // The partner mini also drops a partner the viewer hid (G2-4 partner strip parity with the Grid).
        val partnerHiddenIds =
            if (candidate.card.linkedPartnerUserId == null) {
                hiddenFromViewerIds
            } else {
                hiddenFromViewerIds + hiddenProfileRepository?.listHiddenProfileIds(viewerUserId).orEmpty()
            }
        val card = candidate.card.withoutPartnerIn(partnerHiddenIds)

        val now = clock.instant()
        val filters = DiscoveryFilters()
        val scopeHash =
            SwipeDeckTokenCodec.deckScopeHash(
                viewerUserId = viewerUserId,
                radiusMeters = SWIPE_MAX_RADIUS_METERS,
                limit = 1,
                filters = filters,
            )
        val deckSession =
            deckTokenCodec.issueDeckSession(
                viewerUserId = viewerUserId,
                scopeHash = scopeHash,
                now = now,
            )
        val cardToken =
            deckTokenCodec.issueCardToken(
                deckSessionId = deckSession.deckSessionId,
                viewerUserId = viewerUserId,
                targetUserId = candidate.targetUserId,
                scopeHash = scopeHash,
                generatedAt = deckSession.generatedAt,
                expiresAt = deckSession.expiresAt,
                position = 0,
            )
        val rewound =
            profile("swipe.rewind.record") {
                repository.rewindSwipeAction(
                    actionId = candidate.actionId,
                    actorUserId = viewerUserId,
                    targetUserId = candidate.targetUserId,
                    session =
                        deckSession.toSwipeDeckSessionRecord(
                            viewerUserId = viewerUserId,
                            scopeHash = scopeHash,
                            radiusMeters = SWIPE_MAX_RADIUS_METERS,
                            pageLimit = 1,
                            filterPayload = filters.toPersistedJson(),
                        ),
                    card =
                        SwipeDeckSessionCardRecord(
                            cardId = UUID.randomUUID(),
                            sessionId = deckSession.sessionId,
                            viewerUserId = viewerUserId,
                            targetUserId = candidate.targetUserId,
                            cardTokenHash = deckTokenCodec.tokenHash(cardToken),
                            position = 0,
                            dealtAt = now,
                            shownPartnerUserId = card.linkedPartnerUserId,
                        ),
                    rewoundAt = now,
                )
            }

        return if (rewound) {
            val presenceLookupIds =
                buildSet {
                    add(candidate.targetUserId)
                    card.linkedPartnerUserId?.let { add(it) }
                }
            val online =
                profile("swipe.rewind.presence") {
                    onlineSwipeUserIdsFor(presenceService, presenceLookupIds, presenceVisibility)
                }
            // S2-2: a rewound pass on someone beyond reach (a city browse, a wide step) comes back
            // marked, so the app shows the Select upsell instead of a refused like.
            val beyondReach =
                profile("swipe.rewind.beyondReach") {
                    val reachPolicy = destinationReachPolicy
                    val reach = reachPolicy?.contactReachMetersFor(viewerUserId)
                    reachPolicy != null &&
                        reach != null &&
                        candidate.targetUserId in reachPolicy.beyondReachAmong(viewerUserId, listOf(candidate.targetUserId), reach)
                }
            SwipeRewindResponseDto(
                rewound = true,
                deckSessionId = deckSession.deckSessionId,
                // RT-4 review (R7): a noted Pineapple Like was delivered when recorded, so its unit stays
                // spent; the app says so once. Null for anything that isn't a Pineapple Like.
                pineappleRefunded = if (candidate.action == SwipeAction.PINEAPPLE_LIKE) !candidate.hadNote else null,
                card =
                    dtoMapper.cardToDto(
                        card = card,
                        rankToken = cardToken,
                        online = candidate.targetUserId in online,
                        onlineUserIds = online,
                        images = dtoMapper.imagesFor(listOf(card)),
                        beyondReach = beyondReach,
                    ),
            )
        } else {
            SwipeRewindResponseDto(rewound = false, code = NOTHING_TO_REWIND)
        }
    }
}

/** Rewind (S2-1): the viewer's most recent decision can't come back (SwipeRewindResponseDto.code). */
internal const val NOTHING_TO_REWIND = "NOTHING_TO_REWIND"
