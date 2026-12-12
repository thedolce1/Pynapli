package com.pynapli.server.favorites

import com.pynapli.server.discovery.DiscoveryCursorCodec
import com.pynapli.server.discovery.DiscoveryCursorException
import com.pynapli.server.grid.GridCardRecord
import com.pynapli.server.grid.GridCursorAnchor
import com.pynapli.server.grid.GridException
import com.pynapli.server.grid.GridHydration
import com.pynapli.server.grid.toGridCardDto
import com.pynapli.server.media.MediaAssetUrlResolver
import com.pynapli.server.media.forAssetsOrOriginals
import com.pynapli.server.presence.PresenceService
import com.pynapli.server.safety.BlockRepository
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.RateLimitedAction
import com.pynapli.shared.network.dto.FavoriteStatusDto
import com.pynapli.shared.network.dto.GridQueryResponseDto
import java.util.UUID

/**
 * Grid Favorites (GRID_IMPLEMENTATION_SPEC "Favorites"). A private star: adding or removing one never
 * creates activity, a notification or a push, and nothing the other person can read reveals it. The
 * list returns the same minimal Grid card, online first and then coarse distance, and drops anyone the
 * Grid would not show the viewer right now (blocked either way, hidden, incognito, banned, deleted).
 * Free for every tier, capped at [MAX_FAVORITES].
 */
class FavoriteService internal constructor(
    private val repository: FavoriteRepository,
    private val cursorCodec: DiscoveryCursorCodec,
    private val presenceService: PresenceService? = null,
    private val mediaAssetUrlResolver: MediaAssetUrlResolver? = null,
    private val blockRepository: BlockRepository? = null,
    private val rateLimitService: RateLimitService? = null,
    // "Hide from people you know": someone hiding from the viewer can't be starred (same answer as a
    // missing account) and never shows in the viewer's list, nor as a partner mini on a card there.
    private val contactBlockVisibility: com.pynapli.server.contactblocks.ContactBlockVisibility? = null,
    // G2-2: tiles use the Grid thumbnail when ready, with stable cache keys (as on the Grid).
    private val mediaImages: com.pynapli.server.media.MediaImageResolver? = null,
    // The viewer's own hides: a hidden person never shows as a partner mini on a card here either, as
    // on the Grid (the list itself already leaves hidden people out in SQL).
    private val hiddenProfileRepository: com.pynapli.server.safety.HiddenProfileRepository? = null,
    // SEC-5 review (#2, #8): who the viewer may follow live (reach, a visible tie, a favorite). Adding a star
    // needs it at that moment (Grindr: you star people you saw), and the list shows a dot or a last-active
    // time only inside it. Null: no gate (unit tests); production always supplies it.
    private val presenceFollowScope: com.pynapli.server.presence.GridPresenceWatchScope? = null,
    // The Grid's presence gate: a star needs a target the Grid could show (else a reach test would probe
    // where an incognito member is), and the list's dots go through it as everywhere else. Null: no gate.
    private val presenceVisibility: com.pynapli.server.presence.PresenceVisibility? = null,
) {
    suspend fun add(
        viewerUserId: UUID,
        targetUserIdText: String,
    ): FavoriteStatusDto {
        val target = parseTarget(viewerUserId, targetUserIdText)
        requireRateLimit(viewerUserId)
        // Same answer as for a missing account, so a star can't probe who blocked whom.
        if (blockRepository?.isBlockedEitherWay(viewerUserId, target) == true) throw GridException("PROFILE_NOT_FOUND")
        if (contactBlockVisibility?.isHiddenFrom(viewerUserId, target) == true) throw GridException("PROFILE_NOT_FOUND")
        // SEC-5 review #2: only someone the viewer could see and follow right now (their reach, a visible tie,
        // or already a favorite), with the same answer as a missing account, so a remembered id from another
        // city can't be starred to follow it. Stars added before this rule stay.
        if (!canStar(viewerUserId, target)) throw GridException("PROFILE_NOT_FOUND")
        when (repository.add(viewerUserId, target, MAX_FAVORITES)) {
            FavoriteAddResult.ADDED, FavoriteAddResult.ALREADY_FAVORITE -> Unit
            FavoriteAddResult.LIMIT_REACHED -> throw GridException("FAVORITES_LIMIT_REACHED")
            FavoriteAddResult.TARGET_NOT_FOUND -> throw GridException("PROFILE_NOT_FOUND")
        }
        return FavoriteStatusDto(userId = target.toString(), favorite = true)
    }

    suspend fun remove(
        viewerUserId: UUID,
        targetUserIdText: String,
    ): FavoriteStatusDto {
        val target = parseTarget(viewerUserId, targetUserIdText)
        requireRateLimit(viewerUserId)
        repository.remove(viewerUserId, target)
        return FavoriteStatusDto(userId = target.toString(), favorite = false)
    }

    suspend fun isFavorite(
        viewerUserId: UUID,
        targetUserId: UUID,
    ): Boolean = viewerUserId != targetUserId && repository.isFavorite(viewerUserId, targetUserId)

    suspend fun list(
        viewerUserId: UUID,
        cursorText: String?,
        limitParam: Int?,
    ): GridQueryResponseDto {
        val limit = (limitParam ?: DEFAULT_PAGE_SIZE).coerceIn(MIN_PAGE_SIZE, MAX_PAGE_SIZE)
        val cursor =
            cursorText?.takeIf { it.isNotBlank() }?.let { token ->
                try {
                    cursorCodec.decodeFavoritesCursor(token, viewerUserId)
                } catch (_: DiscoveryCursorException) {
                    throw GridException("INVALID_GRID_CURSOR")
                }
            }
        val hiddenFromViewer = contactBlockVisibility?.hiddenFrom(viewerUserId).orEmpty()
        val rows = repository.listVisible(viewerUserId, MAX_FAVORITES).filterNot { it.userId in hiddenFromViewer }
        if (rows.isEmpty()) return GridQueryResponseDto(items = emptyList())

        // SEC-5 review (#2, #8): presence only for rows the viewer may follow (a favorite is in the scope, so
        // this is nearly every row) and the Grid's presence gate admits. Outside it a row is unknown: no dot,
        // no last-active time, never sorted as online.
        val followed = followedAmong(viewerUserId, rows.map { it.userId })
        val online =
            runCatching { if (followed.isEmpty()) emptySet() else presenceService?.onlineUserIds(followed).orEmpty() }
                .getOrDefault(emptySet())
        // Online first, then the coarse order bucket, then the stable tiebreak and id (total order).
        val ordered =
            rows
                .map { row -> row to row.anchor(online) }
                .sortedWith { a, b -> a.second.compareTo(b.second) }
        val remaining = if (cursor == null) ordered else ordered.filter { (_, anchor) -> anchor.compareTo(cursor) > 0 }
        val page = remaining.take(limit)
        val hydration = repository.hydrate(viewerUserId, page.map { it.first.userId })
        val images =
            mediaImages.forAssetsOrOriginals(
                mediaAssetUrlResolver,
                hydration.values.flatMap { listOf(it.thumbnailMediaAssetId, it.linkedPartnerThumbnailMediaAssetId) },
            )
        // Partners never shown on a card: people hiding from the viewer and people the viewer hid.
        val partnerHidden = hiddenFromViewer + hiddenProfileRepository?.listHiddenProfileIds(viewerUserId).orEmpty()
        val cards =
            page.map { (row, _) ->
                val h = hydration[row.userId]?.let { hydrated -> if (hydrated.linkedPartnerUserId in partnerHidden) hydrated.withoutPartner() else hydrated }
                GridCardRecord(
                    userId = row.userId,
                    displayName = row.displayName,
                    thumbnailMediaAssetId = h?.thumbnailMediaAssetId,
                    showDistance = row.showDistance && row.distanceMeters != null,
                    distanceMeters = row.distanceMeters ?: 0.0,
                    linkedPartnerUserId = h?.linkedPartnerUserId,
                    linkedPartnerDisplayName = h?.linkedPartnerDisplayName,
                    linkedPartnerThumbnailMediaAssetId = h?.linkedPartnerThumbnailMediaAssetId,
                    visiting = row.visiting,
                    tonightActive = h?.tonightActive ?: false,
                    verified = h?.verified ?: false,
                    coupleVerified = h?.coupleVerified ?: false,
                    fresh = h?.fresh ?: false,
                    lastActiveAt = h?.lastActiveAt?.takeIf { row.userId in followed },
                    activityHidden = (h?.activityHidden ?: true) || row.userId !in followed,
                ).toGridCardDto(online, mediaAssetUrlResolver, images = images)
            }
        val nextCursor =
            if (remaining.size > limit) {
                cursorCodec.encodeFavoritesCursor(viewerUserId, page.last().second)
            } else {
                null
            }
        return GridQueryResponseDto(items = cards, nextCursor = nextCursor)
    }

    private suspend fun canStar(
        viewerUserId: UUID,
        target: UUID,
    ): Boolean {
        val showable = presenceVisibility?.let { gate -> runCatching { gate.broadcastable(target) }.getOrDefault(false) } ?: true
        if (!showable) return false
        val scope = presenceFollowScope ?: return true
        return runCatching { target in scope.followableAmong(viewerUserId, setOf(target)) }.getOrDefault(false)
    }

    /** The rows whose presence the viewer may see: followable and past the presence gate. Fails closed. */
    private suspend fun followedAmong(
        viewerUserId: UUID,
        ids: List<UUID>,
    ): Set<UUID> =
        runCatching {
            val followable = presenceFollowScope?.followableAmong(viewerUserId, ids.toSet()) ?: ids.toSet()
            if (followable.isEmpty()) emptySet() else presenceVisibility?.broadcastableAmong(followable) ?: followable
        }.getOrDefault(emptySet())

    private fun parseTarget(
        viewerUserId: UUID,
        text: String,
    ): UUID {
        val target = runCatching { UUID.fromString(text.trim()) }.getOrNull() ?: throw GridException("PROFILE_NOT_FOUND")
        if (target == viewerUserId) throw GridException("INVALID_FAVORITE")
        return target
    }

    private suspend fun requireRateLimit(viewerUserId: UUID) {
        val decision = rateLimitService?.check(viewerUserId, RateLimitedAction.FAVORITE_UPDATE) ?: return
        if (!decision.allowed) throw GridException("RATE_LIMITED")
    }

    private fun FavoriteRankRow.anchor(online: Set<UUID>): GridCursorAnchor =
        GridCursorAnchor(
            boostBucket = if (userId in online) 0 else 1,
            orderBucket = orderBucket,
            userId = userId,
            orderTiebreak = orderTiebreak,
        )

    companion object {
        /** Server cap on stored favorites per person (free for every tier). */
        const val MAX_FAVORITES = 500
        private const val DEFAULT_PAGE_SIZE = 60
        private const val MIN_PAGE_SIZE = 12
        private const val MAX_PAGE_SIZE = 120
    }
}

/** Keyset order over (online rank, order bucket, tiebreak, id); ids compare as Postgres does (unsigned). */
private fun GridCursorAnchor.compareTo(other: GridCursorAnchor): Int =
    compareValuesBy(this, other, { it.boostBucket }, { it.orderBucket }, { it.orderTiebreak })
        .takeIf { it != 0 }
        ?: java.lang.Long
            .compareUnsigned(userId.mostSignificantBits, other.userId.mostSignificantBits)
            .takeIf { it != 0 }
        ?: java.lang.Long.compareUnsigned(userId.leastSignificantBits, other.userId.leastSignificantBits)

/** "Hide from people you know": the partner mini (and the couple badge it carries) comes off the card. */
private fun GridHydration.withoutPartner(): GridHydration =
    copy(
        linkedPartnerUserId = null,
        linkedPartnerDisplayName = null,
        linkedPartnerThumbnailMediaAssetId = null,
        linkedPartnerVerified = false,
    )
