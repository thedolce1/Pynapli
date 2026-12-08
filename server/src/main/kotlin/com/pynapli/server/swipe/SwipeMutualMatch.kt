package com.pynapli.server.swipe

import com.pynapli.server.discovery.LinkedPartnerFilterSql
import com.pynapli.server.discovery.MemberKindSql
import com.pynapli.shared.network.dto.TonightMemberKinds
import java.sql.Connection
import java.sql.PreparedStatement
import java.util.UUID

/**
 * S2-4a Swipe mutual match (SWIPE_IMPLEMENTATION_SPEC "Mutual match (S2-4a)"), for ONE deck viewer.
 *
 * Kinds are the Tonight T2 kinds ([TonightMemberKinds]), always derived server-side:
 *  - the VIEWER's own kinds ([viewerKinds]): `couple` with an active link (either direction) to a partner
 *    who stands (active, visible, not incognito, not quarantined: [MemberKindSql.partnerStands], RT-3 C1),
 *    else their gender's single kinds; none while they have not picked a gender
 *    ([MemberKindSql.ownKinds]). A Psync deck's viewer is the couple: `couple` ([psync]).
 *  - a TARGET's kinds as THIS viewer may know them: `couple` only when their linked partner is shown to
 *    this viewer ([LinkedPartnerFilterSql.visiblePartnerExists], the gate behind the partner mini, so
 *    matching never reveals a hidden partner), else their gender's single kinds.
 *
 * Rules, both hard filters that are never relaxed and never set `outsideYourFilters`:
 *  - "Who can like me" (always, every plan, solo and Psync): a target whose `likes_from` is non-empty
 *    and shares no kind with the viewer's kinds AS THAT TARGET MAY KNOW THEM is never dealt, and the
 *    viewer's like is refused. A linked viewer counts as `couple` toward a target only when their
 *    partner is shown to that target (the same partner gate, roles reversed:
 *    [SwipeMutualMatchSql.partnerShownToTargetSql]), else as their gender's single kinds
 *    ([likerKinds]), so a target's rule can never tell them the viewer has a hidden partner.
 *  - "Matches you" (unless [showEveryone]): the target's `looking_for` is empty or shares a kind with
 *    [viewerKinds], AND [viewerLookingFor] is empty or shares a kind with the target's kinds.
 *
 * Everything here is a tiny enumeration (four kinds and two switches), so the shared candidate pool
 * keys on it ([keyText]) and stays shared by most viewers. [viewerLookingFor] is normalized to empty
 * under [showEveryone], so every "Everyone" viewer with the same kinds shares one pool. Never logged.
 */
data class SwipeMutualMatch(
    val viewerKinds: Set<String>,
    val viewerLookingFor: Set<String>,
    val showEveryone: Boolean,
    /**
     * "Who can like me": the kinds a target's `likes_from` is checked against when [likerLinked] is
     * false, or when it is true and the viewer's partner is NOT shown to that target. The viewer's
     * gender single kinds (solo); `couple` on a Psync deck (the couple swiping together).
     */
    val likerKinds: Set<String> = viewerKinds,
    /**
     * "Who can like me": the viewer has an active partner, so toward a target whose partner gate
     * shows that partner they count as `couple` instead of [likerKinds] (decided per target row).
     * False on a Psync deck (always the couple) and for an unlinked viewer.
     */
    val likerLinked: Boolean = false,
) {
    /** "Matches you" is on. */
    val applies: Boolean get() = !showEveryone

    /** The viewer looks for couples (decides a linked target whose partner gate matters). */
    val coupleWanted: Boolean get() = TonightMemberKinds.COUPLE in viewerLookingFor

    /** Canonical text for the pool key: sorted sets, the switches. */
    fun keyText(): String =
        "kinds=${viewerKinds.sorted().joinToString(",")};lookingFor=${viewerLookingFor.sorted().joinToString(",")};everyone=$showEveryone" +
            ";likerKinds=${likerKinds.sorted().joinToString(",")};likerLinked=$likerLinked"

    companion object {
        /** No kinds, looking for anyone, "Matches you": what a member with an empty profile is. */
        val NONE = SwipeMutualMatch(emptySet(), emptySet(), showEveryone = false)

        fun of(
            viewerKinds: Collection<String>,
            viewerLookingFor: Collection<String>,
            showEveryone: Boolean,
            likerKinds: Collection<String> = viewerKinds,
            likerLinked: Boolean = false,
        ): SwipeMutualMatch =
            SwipeMutualMatch(
                viewerKinds = viewerKinds.toSortedSet(),
                viewerLookingFor = if (showEveryone) emptySet() else viewerLookingFor.toSortedSet(),
                showEveryone = showEveryone,
                likerKinds = likerKinds.toSortedSet(),
                likerLinked = likerLinked,
            )

        /**
         * A Psync deck: the viewer is the couple (kind `couple`), so "Who can like me" admits only targets
         * open to couples (no partner gate: the two of them are swiping together, a documented choice). "Matches you" is off on Psync (it has no Everyone control and its persisted
         * filters predate the field; the couple's own Psync filters say who they want).
         */
        fun psync(): SwipeMutualMatch = of(listOf(TonightMemberKinds.COUPLE), emptyList(), showEveryone = true)
    }
}

/**
 * Loads [viewerUserId]'s own kinds, gender single kinds, whether they have an active partner, and
 * "Looking for" (one row, no location).
 */
internal fun Connection.loadSwipeMutualMatch(
    viewerUserId: UUID,
    showEveryone: Boolean,
): SwipeMutualMatch =
    prepareStatement(
        """
        SELECT ${MemberKindSql.ownKinds("me.id")} AS kinds,
               ${MemberKindSql.singleKinds("p")} AS single_kinds,
               ${MemberKindSql.hasActivePartner("me.id")} AS linked,
               COALESCE(p.looking_for, ARRAY[]::text[]) AS looking_for
        FROM (SELECT ?::uuid AS id) me
        LEFT JOIN profiles p ON p.user_id = me.id
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, viewerUserId)
        statement.executeQuery().use { rs ->
            if (rs.next()) {
                SwipeMutualMatch.of(
                    viewerKinds = rs.textList("kinds"),
                    viewerLookingFor = rs.textList("looking_for"),
                    showEveryone = showEveryone,
                    likerKinds = rs.textList("single_kinds"),
                    likerLinked = rs.getBoolean("linked"),
                )
            } else {
                SwipeMutualMatch.of(emptyList(), emptyList(), showEveryone)
            }
        }
    }

private fun java.sql.ResultSet.textList(column: String): List<String> = (getArray(column)?.array as? Array<*>)?.mapNotNull { it as? String }.orEmpty()

/** SQL of the mutual-match rules. Placeholders are documented per function; bind with the matching `bind*`. */
internal object SwipeMutualMatchSql {
    private val COUPLE_ARRAY = "ARRAY['${TonightMemberKinds.COUPLE}']::text[]"

    /**
     * The VIEWER-FREE part (depends only on the viewer's kinds, liker kinds, liker-linked switch and
     * looking-for, which the pool key carries), appended to the deck eligibility shared by the uncached
     * rank and the S2-5 pool (deckCandidateEligibilitySql), so both apply the same text. Over the `u` /
     * `p` / `ds` aliases. Placeholders (8): liker kinds, liker linked; applies, kinds; applies,
     * looking-for, looking-for, couple wanted.
     *
     * Two clauses are SUPERSETS decided exactly per viewer later: "Who can like me" for a linked viewer
     * (the target admits their single kinds, or couples: which one applies depends on whether their
     * partner is shown to that target, [exactLikesFromSql] in the rank, [poolPerViewerSql] in the pool),
     * and the viewer's side of "Matches you" (a candidate with an active link at all may be a couple to
     * someone; [exactViewerSideSql] / [poolPerViewerSql]).
     */
    fun eligibilitySql(): String =
        """
        -- S2-4a "Who can like me": the target admits the viewer's single kinds, or (a linked viewer, exact
        -- per viewer later) couples. Never relaxed, every plan.
        AND (
            cardinality(ds.likes_from) = 0
            OR ds.likes_from && ?::text[]
            OR (?::boolean AND ds.likes_from && $COUPLE_ARRAY)
        )
        -- S2-4a "Matches you", the target's side: they look for anyone, or for someone like the viewer.
        AND (?::boolean = false OR cardinality(p.looking_for) = 0 OR p.looking_for && ?::text[])
        -- S2-4a "Matches you", the viewer's side (viewer-free superset; exact per viewer later).
        AND (
            ?::boolean = false
            OR cardinality(?::text[]) = 0
            OR ${MemberKindSql.singleKinds("p")} && ?::text[]
            OR (?::boolean AND ${MemberKindSql.hasAnyActiveLink("u.id")})
        )
        """.trimIndent()

    fun bindEligibility(
        statement: PreparedStatement,
        connection: Connection,
        startIndex: Int,
        mutual: SwipeMutualMatch,
    ): Int {
        var index = startIndex
        val kinds = connection.createArrayOf("text", mutual.viewerKinds.toTypedArray())
        val lookingFor = connection.createArrayOf("text", mutual.viewerLookingFor.toTypedArray())
        statement.setArray(index++, connection.createArrayOf("text", mutual.likerKinds.toTypedArray()))
        statement.setBoolean(index++, mutual.likerLinked)
        statement.setBoolean(index++, mutual.applies)
        statement.setArray(index++, kinds)
        statement.setBoolean(index++, mutual.applies)
        statement.setArray(index++, lookingFor)
        statement.setArray(index++, lookingFor)
        statement.setBoolean(index++, mutual.coupleWanted)
        return index
    }

    /**
     * The viewer's side of "Matches you", EXACT for this viewer (the uncached rank and the forced-id
     * re-rank of a pool deck): the target counts as `couple` only when their partner is shown to every
     * viewer ([LinkedPartnerFilterSql.visiblePartnerExists]), else as their single kinds. The gate runs
     * only for a linked target whose two answers differ (the cheap comparison is tested first). Over
     * `u` / `p` / `ds`. Placeholders: applies, looking-for, looking-for, couple wanted, looking-for, the
     * gate's (hidden-from array, six viewer ids per viewer), couple wanted, looking-for. Bind with
     * [bindExactViewerSide].
     */
    fun exactViewerSideSql(viewerCount: Int): String =
        """
        AND (
            ?::boolean = false
            OR cardinality(?::text[]) = 0
            OR (CASE
                WHEN (${MemberKindSql.singleKinds("p")} && ?::text[]) = ?::boolean
                     OR NOT ${MemberKindSql.hasAnyActiveLink("u.id")}
                    THEN ${MemberKindSql.singleKinds("p")} && ?::text[]
                WHEN ${LinkedPartnerFilterSql.visiblePartnerExists(user = "u", settings = "ds", viewerCount = viewerCount)}
                    THEN ?::boolean
                ELSE ${MemberKindSql.singleKinds("p")} && ?::text[]
            END)
        )
        """.trimIndent()

    fun bindExactViewerSide(
        statement: PreparedStatement,
        connection: Connection,
        startIndex: Int,
        mutual: SwipeMutualMatch,
        viewers: List<UUID>,
        hiddenFromViewerIds: Set<UUID>,
    ): Int {
        var index = startIndex
        val lookingFor = connection.createArrayOf("text", mutual.viewerLookingFor.toTypedArray())
        statement.setBoolean(index++, mutual.applies)
        statement.setArray(index++, lookingFor)
        statement.setArray(index++, lookingFor)
        statement.setBoolean(index++, mutual.coupleWanted)
        statement.setArray(index++, lookingFor)
        index = LinkedPartnerFilterSql.bindVisiblePartner(statement, connection, index, viewers, hiddenFromViewerIds)
        statement.setBoolean(index++, mutual.coupleWanted)
        statement.setArray(index++, lookingFor)
        return index
    }

    /**
     * `EXISTS`: the ACTOR's ([actorId], an SQL expression, `?::uuid` for a bound id) active linked
     * partner is shown to the TARGET ([targetId], an SQL expression, typically a per-row column): the
     * partner gate behind the partner mini (LinkedPartnerFilterSql.visiblePartnerExists over
     * CoupleVerifiedFilterSql.partnerShownToViewer, unforked) with the roles reversed: owner = the actor,
     * viewer = the target. The partner's status, visibility, incognito and risk tier; blocks between
     * the target and the partner; the target hiding the partner; the actor's partner_visibility against
     * the target (verified only: the target is verified; matches only: the actor and the target matched);
     * and one placeholder, an id array the gate treats as hidden from the partner, bound empty by design
     * (contact blocks are never read here; see SwipeDeckQueryAction). An actor without a `discovery_settings` row shows no
     * partner. Placeholders: [actorId]'s if it is one, then that array.
     */
    fun partnerShownToTargetSql(
        actorId: String,
        targetId: String,
    ): String =
        """
        EXISTS (
            SELECT 1
            FROM users mm_actor
            JOIN discovery_settings mm_actor_ds ON mm_actor_ds.user_id = mm_actor.id
            WHERE mm_actor.id = $actorId
              AND ${LinkedPartnerFilterSql.visiblePartnerExists(user = "mm_actor", settings = "mm_actor_ds", viewer = targetId)}
        )
        """.trimIndent()

    /**
     * "Who can like me", EXACT for this viewer as the liker (the uncached rank and the forced-id re-rank):
     * for a linked viewer ([SwipeMutualMatch.likerLinked]) whose two answers differ for this target, the
     * target's `likes_from` is read against `couple` when the viewer's partner is shown to the target
     * ([partnerShownToTargetSql]), else against the viewer's single kinds. Off (the eligibility's clause
     * was already exact) for an unlinked viewer and on a Psync deck. Over `u` / `ds`. Placeholders (6):
     * liker linked, liker kinds, liker kinds, the actor (the viewer), the actor's partner's hidden-from
     * array, liker kinds. Bind with [bindExactLikesFrom].
     */
    fun exactLikesFromSql(): String =
        """
        AND (
            ?::boolean = false
            OR (CASE
                WHEN (cardinality(ds.likes_from) = 0 OR ds.likes_from && ?::text[])
                     = (cardinality(ds.likes_from) = 0 OR ds.likes_from && $COUPLE_ARRAY)
                    THEN (cardinality(ds.likes_from) = 0 OR ds.likes_from && ?::text[])
                WHEN ${partnerShownToTargetSql(actorId = "?::uuid", targetId = "u.id")}
                    THEN (cardinality(ds.likes_from) = 0 OR ds.likes_from && $COUPLE_ARRAY)
                ELSE (cardinality(ds.likes_from) = 0 OR ds.likes_from && ?::text[])
            END)
        )
        """.trimIndent()

    fun bindExactLikesFrom(
        statement: PreparedStatement,
        connection: Connection,
        startIndex: Int,
        mutual: SwipeMutualMatch,
        actorUserId: UUID,
        likerPartnerHidesFrom: Set<UUID>,
    ): Int {
        var index = startIndex
        val likerKinds = connection.createArrayOf("text", mutual.likerKinds.toTypedArray())
        statement.setBoolean(index++, mutual.likerLinked)
        statement.setArray(index++, likerKinds)
        statement.setArray(index++, likerKinds)
        statement.setObject(index++, actorUserId)
        statement.setArray(index++, connection.createArrayOf("uuid", likerPartnerHidesFrom.toTypedArray()))
        statement.setArray(index++, likerKinds)
        return index
    }

    /**
     * S2-5 pool columns (viewer-free given the key): `linked` (any active link: a superset of a partner
     * shown to anyone), `single_match` (the key's looking-for is empty or meets the candidate's single
     * kinds), `admits_single` (the candidate's `likes_from` is empty or admits the key's liker kinds) and
     * `admits_couple` (empty or admits couples). Leading comma. Over `u` / `p` / `ds`. Placeholders (3):
     * looking-for twice, liker kinds.
     */
    fun poolColumnsSql(): String =
        """,
                   ${MemberKindSql.hasAnyActiveLink("u.id")} AS linked,
                   (cardinality(?::text[]) = 0 OR ${MemberKindSql.singleKinds("p")} && ?::text[]) AS single_match,
                   (cardinality(ds.likes_from) = 0 OR ds.likes_from && ?::text[]) AS admits_single,
                   (cardinality(ds.likes_from) = 0 OR ds.likes_from && $COUPLE_ARRAY) AS admits_couple"""

    fun bindPoolColumns(
        statement: PreparedStatement,
        connection: Connection,
        startIndex: Int,
        mutual: SwipeMutualMatch,
    ): Int {
        var index = startIndex
        val lookingFor = connection.createArrayOf("text", mutual.viewerLookingFor.toTypedArray())
        statement.setArray(index++, lookingFor)
        statement.setArray(index++, lookingFor)
        statement.setArray(index++, connection.createArrayOf("text", mutual.likerKinds.toTypedArray()))
        return index
    }

    /**
     * S2-5, per viewer over the pool's `pool` rows, the same decisions as the rank:
     *  - the exact viewer's side of "Matches you" ([exactViewerSideSql]) from `linked` / `single_match`
     *    (the partner gate only for a linked row whose two answers differ);
     *  - the exact "Who can like me" ([exactLikesFromSql]) from `admits_single` / `admits_couple` (the
     *    reversed partner gate only for a linked viewer and a row whose two answers differ).
     * Placeholders: applies, looking-for, couple wanted, the gate's (hidden-from array, six viewer ids),
     * couple wanted; then liker linked, the actor (the viewer), the actor's partner's hidden-from array.
     * Bind with [bindPoolPerViewer].
     */
    fun poolPerViewerSql(): String =
        """
        AND (
            ?::boolean = false
            OR cardinality(?::text[]) = 0
            OR (CASE
                WHEN NOT pool.linked OR pool.single_match = ?::boolean THEN pool.single_match
                WHEN EXISTS (
                    SELECT 1
                    FROM users mm_u
                    JOIN discovery_settings mm_ds ON mm_ds.user_id = mm_u.id
                    WHERE mm_u.id = pool.user_id
                      AND ${LinkedPartnerFilterSql.visiblePartnerExists(user = "mm_u", settings = "mm_ds")}
                ) THEN ?::boolean
                ELSE pool.single_match
            END)
        )
        AND (
            ?::boolean = false
            OR (CASE
                WHEN pool.admits_single = pool.admits_couple THEN pool.admits_single
                WHEN ${partnerShownToTargetSql(actorId = "?::uuid", targetId = "pool.user_id")} THEN pool.admits_couple
                ELSE pool.admits_single
            END)
        )
        """.trimIndent()

    fun bindPoolPerViewer(
        statement: PreparedStatement,
        connection: Connection,
        startIndex: Int,
        mutual: SwipeMutualMatch,
        viewerUserId: UUID,
        hiddenFromViewerIds: Set<UUID>,
        likerPartnerHidesFrom: Set<UUID>,
    ): Int {
        var index = startIndex
        statement.setBoolean(index++, mutual.applies)
        statement.setArray(index++, connection.createArrayOf("text", mutual.viewerLookingFor.toTypedArray()))
        statement.setBoolean(index++, mutual.coupleWanted)
        index = LinkedPartnerFilterSql.bindVisiblePartner(statement, connection, index, listOf(viewerUserId), hiddenFromViewerIds)
        statement.setBoolean(index++, mutual.coupleWanted)
        statement.setBoolean(index++, mutual.likerLinked)
        statement.setObject(index++, viewerUserId)
        statement.setArray(index++, connection.createArrayOf("uuid", likerPartnerHidesFrom.toTypedArray()))
        return index
    }

    /**
     * "Who can like me" for a LIKE toward ONE target and for rewind: [settings] is the target's
     * `discovery_settings` alias, [targetId] / [actorId] SQL expressions. The target admits the actor's
     * kinds as the target may know them: `couple` when the actor's partner is shown to the target
     * ([partnerShownToTargetSql]), else the actor's gender single kinds (from a `profiles` lookup, empty
     * without one). The deck's rule exactly ([exactLikesFromSql]), so a stale card can never answer
     * differently from the deck. NO exemption for a target who already likes the actor: answering such a
     * like is Likes You's like-back, which never reads this (a like-back exemption here made the refusal
     * an oracle for "did X like me"). Used in the target-eligibility checks, so a refusal is the same
     * INVALID_SWIPE_TARGET as any ineligible target. Placeholders: [actorId]'s own if it is a placeholder
     * (it appears twice), then the partner gate's id array (bound empty by design); with column
     * expressions for both ids, just the array.
     */
    fun likesFromAdmitsSql(
        settings: String,
        targetId: String,
        actorId: String,
    ): String =
        """
        (
            cardinality($settings.likes_from) = 0
            OR $settings.likes_from && (CASE
                WHEN ${partnerShownToTargetSql(actorId = actorId, targetId = targetId)} THEN $COUPLE_ARRAY
                ELSE COALESCE(
                    (SELECT ${MemberKindSql.singleKinds("mm_ap")} FROM profiles mm_ap WHERE mm_ap.user_id = $actorId),
                    ARRAY[]::text[]
                )
            END)
        )
        """.trimIndent()

    /**
     * "Who can like me" for a PSYNC like (no binds): the target admits the actor's OWN kinds
     * ([MemberKindSql.ownKinds]: `couple` while linked to a partner who stands, the couple swiping
     * together; no per-target partner gate, a documented choice), with no live-like exemption (PsyncMatchResolution keeps its own explicit
     * "the target already likes this partner" match path).
     */
    fun likesFromAdmitsOwnKindsSql(
        settings: String,
        actorId: String,
    ): String =
        """
        (
            cardinality($settings.likes_from) = 0
            OR $settings.likes_from && ${MemberKindSql.ownKinds(actorId)}
        )
        """.trimIndent()
}
