package com.pynapli.server.swipe

import com.pynapli.server.discovery.DiscoveryFilters

/**
 * S2-5 Swipe scale: the SHARED, VIEWER-FREE candidate pool of a dense deck (SWIPE_IMPLEMENTATION_SPEC
 * "Shared candidate pool (S2-5)").
 *
 * Since S2-3 every deck's order is per viewer (keyed daily tiebreak), so the old cross-viewer window
 * cache could not serve it. What IS shared by every viewer in one cell with one filter set is the
 * expensive part of the rank: the radius scan and the eligibility joins, and each candidate's
 * viewer-free sort keys (rung, tier, the verified half of the soft score, the public distance band).
 * The pool holds exactly that, for the COMPLETE set the uncached rank would consider (every rung of the
 * ladder), and nothing about any viewer: no tiebreak, no swipes, no blocks, no Pineapple Likes.
 *
 * Per viewer, after the pool (JdbcSwipeCandidatePoolSql.selectFromSwipePool): self, the viewer's live
 * decisions (pass recycling), the deck's exclusion set (dealt, blocks both ways, hides, contact blocks,
 * unmatches), the couple half of "Prefer verified", the keyed tiebreak and order, and the Pineapple
 * lookup. The top of that order is then re-ranked through the ordinary forced-id rank, so every card
 * that ships passed every rule on live data (a profile hidden, a ban or a block within the TTL never
 * ships).
 */
data class SwipePoolRow(
    val userId: java.util.UUID,
    /** The first relaxation rung this candidate passes (0 = the key's own filters). */
    val relaxLevel: Int,
    /** 0 boosted, 1 active with an approved public photo, 2 dormant or photo-less (GridActivitySql). */
    val rankTier: Int,
    /** "Prefer verified": +1 for a photo-verified candidate when the key's filters prefer verified. */
    val baseScore: Int,
    /** The public distance band from the key's cell (hidden distance: the keyed pseudo-band of the cell). */
    val orderBand: Int,
    val isBoosted: Boolean,
    /**
     * Photo-verified with an active link to a photo-verified partner (only when the key prefers
     * verified): a viewer-free superset of the couple-verified badge, whose viewer half (the partner
     * shown to THIS viewer) is tested per viewer after the pool.
     */
    val coupleCandidate: Boolean,
    /**
     * S2-4a: an active partner link in either direction, whatever the partner's state: a viewer-free
     * superset of "their partner is shown to this viewer", the only way a candidate counts as `couple`
     * for "Matches you". Decided per viewer after the pool, only when it changes the answer.
     */
    val linked: Boolean = false,
    /**
     * S2-4a: the key's looking-for is empty or meets this candidate's gender single kinds (viewer-free:
     * the looking-for is in the key). The candidate's answer when no partner is shown.
     */
    val singleMatch: Boolean = true,
    /**
     * S2-4a "Who can like me": this candidate's likes_from is empty or admits the key's liker kinds (the
     * viewer's gender single kinds). The answer for an unlinked viewer, or a linked viewer whose partner
     * is not shown to this candidate.
     */
    val admitsSingle: Boolean = true,
    /**
     * S2-4a "Who can like me": this candidate's likes_from is empty or admits couples. The answer for a
     * linked viewer whose partner is shown to this candidate (decided per viewer, only when it differs
     * from [admitsSingle]).
     */
    val admitsCouple: Boolean = true,
) {
    init {
        require(relaxLevel in 0..MAX_RELAX_LEVEL) { "relaxLevel out of range" }
        require(rankTier in 0..2) { "rankTier out of range" }
        require(baseScore in 0..1) { "baseScore out of range" }
    }

    companion object {
        // The ladder has at most six rungs (SwipeDeckRelaxation); room to spare.
        const val MAX_RELAX_LEVEL = 15
    }
}

/**
 * One pool: every candidate of the key, or [oversize] (more than the configured cap, nothing kept: that
 * key ranks uncached until the marker expires). [loadedAtMillis] is when the pool was read from the
 * database, so a copy taken from Redis expires with the original, not a TTL later.
 */
data class SwipeCandidatePool(
    val rows: List<SwipePoolRow>,
    val oversize: Boolean,
    val loadedAtMillis: Long,
)

/**
 * The pool's key: everything the pool SQL reads, and nothing about any viewer. The pool loader takes
 * ONLY this key (JdbcSwipeCandidatePoolSql.loadSwipeCandidatePool), so a viewer-specific input cannot
 * reach the shared value by construction.
 *
 * - [cellLongitude] / [cellLatitude]: the deck's effective cell (Travel point or browsed city when set,
 *   else home), in hundredths of a degree, exactly as `pynapli_location_cell` snaps it. Everything the
 *   rank measures is from this cell's centre, and the hidden-distance pseudo-band is seeded from it.
 * - [radiusMeters]: the snapped strict radius (radius membership of rung 0, and the hidden pseudo-band span).
 * - [filters]: the viewer's canonical filters, "Prefer verified" included. Only filters that read the
 *   candidate alone are ever pooled ([isSwipePoolEligible]).
 * - [relaxation]: the ladder rungs (filters and snapped radius each). The radius rung is capped by the
 *   viewer's reach, which differs by plan and Travel, so two viewers share a pool only with one ladder.
 * - [mutual] (S2-4a): the viewer's kinds, looking-for and "Everyone" switch, each a tiny enumeration of
 *   the four member kinds (looking-for blanked under Everyone), so most viewers still share a pool.
 *   They are facts the viewer is, never who they are: the pool rows stay viewer-free. "Who can like me"
 *   and "Matches you" as far as they read only the candidate and these sets are applied in the pool
 *   load; whether a linked candidate's partner is shown to THIS viewer is decided per viewer.
 *
 * Equality is the data-class equality (sets compare as sets). [canonical] is the same identity as text,
 * for the Redis key.
 */
data class SwipePoolKey(
    val cellLongitude: Int,
    val cellLatitude: Int,
    val radiusMeters: Int,
    val filters: DiscoveryFilters,
    val relaxation: List<SwipeRelaxationStep>,
    val mutual: SwipeMutualMatch = SwipeMutualMatch.NONE,
) {
    /** The keyed cell string the rank seeds the hidden pseudo-band from ("lon:lat"). */
    val cellKey: String get() = "$cellLongitude:$cellLatitude"

    fun canonical(): String =
        buildString {
            append(VERSION)
            append("|cell=").append(cellKey)
            append("|r=").append(radiusMeters)
            append("|f={").append(filters.swipePoolFilterKey()).append('}')
            append("|ladder=[")
            relaxation.forEachIndexed { i, step ->
                if (i > 0) append(',')
                append(step.key)
                    .append('@')
                    .append(step.radiusMeters)
                    .append('{')
                    .append(step.filters.swipePoolFilterKey())
                    .append('}')
            }
            append(']')
            append("|mm={").append(mutual.keyText()).append('}')
        }

    /**
     * `swipe:pool:v3:<hmac>`: the canonical key, keyed (SwipeRankingKey), so no cell or filter is
     * readable in Redis key names.
     */
    fun redisKey(): String = "$REDIS_PREFIX${SwipeRankingKey.hmacHex(canonical()).take(REDIS_KEY_HASH_CHARS)}"

    companion object {
        // v2 (S2-4a): the key gained the mutual match and the rows `linked` / `single_match`; a v1 pool
        // (which applied neither rule) is never read. v3 (S2-4a review): the key gained the liker kinds
        // and liker-linked switch and the rows `admits_single` / `admits_couple`; a v2 pool (whose
        // eligibility read a linked viewer as a couple toward everyone) is never read.
        const val VERSION = "v3"
        const val REDIS_PREFIX = "swipe:pool:$VERSION:"
        private const val REDIS_KEY_HASH_CHARS = 40
    }
}

/**
 * Cache of [SwipeCandidatePool]s. Implementations: [InMemorySwipeCandidatePoolCache] (tests, single
 * instance; per-instance single-flight) and [RedisSwipeCandidatePoolCache] (production; shared across
 * instances, a decoded per-instance copy in front, fails open to the loader). [DisabledSwipeCandidatePoolCache]
 * is the kill switch (TTL 0).
 */
interface SwipeCandidatePoolCache {
    fun isEnabled(): Boolean

    fun load(
        key: SwipePoolKey,
        loader: () -> SwipeCandidatePool,
    ): SwipeCandidatePool
}

/** No shared pool: every deck ranks uncached (the constructor default, and TTL 0 in config). */
object DisabledSwipeCandidatePoolCache : SwipeCandidatePoolCache {
    override fun isEnabled(): Boolean = false

    override fun load(
        key: SwipePoolKey,
        loader: () -> SwipeCandidatePool,
    ): SwipeCandidatePool = loader()
}

/**
 * Whether a deck with these filters and ladder may be served from the shared pool. Filters that test the
 * candidate's linked partner AGAINST THIS VIEWER (the partner gate: blocks, hides, contact blocks,
 * partner visibility, matches) are never pooled: "Linked" / Singles, "Verified couples only", the
 * partner filters and "No single men" (isRankCacheEligible). Relaxation only ever widens or clears a
 * filter, but every rung is checked anyway.
 */
internal fun isSwipePoolEligible(
    filters: DiscoveryFilters,
    relaxation: List<SwipeRelaxationStep>,
): Boolean = filters.isRankCacheEligible() && relaxation.all { it.filters.isRankCacheEligible() }

/**
 * Canonical text of EVERY DiscoveryFilters field (sets sorted), for the pool key. Over-keys on purpose:
 * fields the Swipe SQL ignores (Grid-only Presence filters, "All of") still split the key, so a future
 * use of one can never let two filter sets share a pool.
 */
internal fun DiscoveryFilters.swipePoolFilterKey(): String =
    buildString {
        append(rankCacheKey())
        append(";activeToday=").append(activeTodayOnly)
        append(";fresh=").append(freshOnly)
        append(";travelingHere=").append(travelingHereOnly)
        append(";haventChatted=").append(haventChattedOnly)
        append(";lifestyleAllOf=").append(lifestyleMatchAll)
        append(";excludeSingleMen=").append(excludeSingleMen)
    }
