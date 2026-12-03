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
 *  - the VIEWER's own kinds ([viewerKinds]): `couple` with an active link to an active partner (either
 *    direction), else their gender's single kinds; none for self-describe or no gender
 *    ([MemberKindSql.ownKinds]). A Psync deck's viewer is the couple: `couple` ([psync]).
 *  - a TARGET's kinds as THIS viewer may know them: `couple` only when their linked partner is shown to
 *    this viewer ([LinkedPartnerFilterSql.visiblePartnerExists], the gate behind the partner mini, so
 *    matching never reveals a hidden partner), else their gender's single kinds.
 *
 * Rules, both hard filters that are never relaxed and never set `outsideYourFilters`:
 *  - "Who can like me" (always, every plan, solo and Psync): a target whose `likes_from` is non-empty
 *    and shares no kind with [viewerKinds] is never dealt.
 *  - "Matches you" (unless [showEveryone]): the target's `looking_for` is empty or shares a kind with
 *    [viewerKinds], AND [viewerLookingFor] is empty or shares a kind with the target's kinds.
 *
 * Everything here is a tiny enumeration (four kinds), so the shared candidate pool keys on it
 * ([keyText]) and stays shared by most viewers. [viewerLookingFor] is normalized to empty under
 * [showEveryone], so every "Everyone" viewer with the same kinds shares one pool. Never logged.
 */
internal data class SwipeMutualMatch(
    val viewerKinds: Set<String>,
    val viewerLookingFor: Set<String>,
    val showEveryone: Boolean,
) {
    /** "Matches you" is on. */
    val applies: Boolean get() = !showEveryone

    /** The viewer looks for couples (decides a linked target whose partner gate matters). */
    val coupleWanted: Boolean get() = TonightMemberKinds.COUPLE in viewerLookingFor

    /** Canonical text for the pool key: sorted sets, the switch. */
    fun keyText(): String =
        "kinds=${viewerKinds.sorted().joinToString(",")};lookingFor=${viewerLookingFor.sorted().joinToString(",")};everyone=$showEveryone"

    companion object {
        /** No kinds, looking for anyone, "Matches you": what a member with an empty profile is. */
        val NONE = SwipeMutualMatch(emptySet(), emptySet(), showEveryone = false)

        fun of(
            viewerKinds: Collection<String>,
            viewerLookingFor: Collection<String>,
            showEveryone: Boolean,
        ): SwipeMutualMatch =
            SwipeMutualMatch(
                viewerKinds = viewerKinds.toSortedSet(),
                viewerLookingFor = if (showEveryone) emptySet() else viewerLookingFor.toSortedSet(),
                showEveryone = showEveryone,
            )

        /**
         * A Psync deck: the viewer is the couple (kind `couple`), so "Who can like me" admits only targets
         * open to couples. "Matches you" is off on Psync (it has no Everyone control and its persisted
         * filters predate the field; the couple's own Psync filters say who they want).
         */
        fun psync(): SwipeMutualMatch = of(listOf(TonightMemberKinds.COUPLE), emptyList(), showEveryone = true)
    }
}

/** Loads [viewerUserId]'s own kinds and "Looking for" (one row, no location). */
internal fun Connection.loadSwipeMutualMatch(
    viewerUserId: UUID,
    showEveryone: Boolean,
): SwipeMutualMatch =
    prepareStatement(
        """
        SELECT ${MemberKindSql.ownKinds("me.id")} AS kinds,
               COALESCE(p.looking_for, ARRAY[]::text[]) AS looking_for
        FROM (SELECT ?::uuid AS id) me
        LEFT JOIN profiles p ON p.user_id = me.id
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, viewerUserId)
        statement.executeQuery().use { rs ->
            if (rs.next()) {
                SwipeMutualMatch.of(rs.textList("kinds"), rs.textList("looking_for"), showEveryone)
            } else {
                SwipeMutualMatch.of(emptyList(), emptyList(), showEveryone)
            }
        }
    }

private fun java.sql.ResultSet.textList(column: String): List<String> = (getArray(column)?.array as? Array<*>)?.mapNotNull { it as? String }.orEmpty()

/** SQL of the mutual-match rules. Placeholders are documented per function; bind with the matching `bind*`. */
internal object SwipeMutualMatchSql {
    /**
     * The VIEWER-FREE part (depends only on the viewer's kinds and looking-for, which the pool key
     * carries), appended to the deck eligibility shared by the uncached rank and the S2-5 pool
     * (deckCandidateEligibilitySql), so both apply the same text. Over the `u` / `p` / `ds` aliases.
     * Placeholders (7): kinds; applies, kinds; applies, looking-for, looking-for, couple wanted.
     *
     * The last clause is a SUPERSET of the viewer's side of "Matches you": a candidate with an active
     * link at all may be a couple to someone; [exactViewerSideSql] (rank) and [poolPerViewerSql] (pool)
     * then decide it per viewer.
     */
    fun eligibilitySql(): String =
        """
        -- S2-4a "Who can like me": the target admits the viewer's kinds. Never relaxed, every plan.
        AND (cardinality(ds.likes_from) = 0 OR ds.likes_from && ?::text[])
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
        statement.setArray(index++, kinds)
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
     * only for a linked target whose two answers differ. Over `u` / `p` / `ds`. Placeholders: applies,
     * looking-for, looking-for, couple wanted, looking-for, the gate's (hidden-from array, six viewer ids
     * per viewer), couple wanted, looking-for. Bind with [bindExactViewerSide].
     */
    fun exactViewerSideSql(viewerCount: Int): String =
        """
        AND (
            ?::boolean = false
            OR cardinality(?::text[]) = 0
            OR (CASE
                WHEN NOT ${MemberKindSql.hasAnyActiveLink("u.id")}
                     OR (${MemberKindSql.singleKinds("p")} && ?::text[]) = ?::boolean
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
     * S2-5 pool columns (viewer-free given the key): `linked` (any active link: a superset of a partner
     * shown to anyone) and `single_match` (the key's looking-for is empty or meets the candidate's
     * single kinds). Leading comma. Placeholders: looking-for twice.
     */
    fun poolColumnsSql(): String =
        """,
                   ${MemberKindSql.hasAnyActiveLink("u.id")} AS linked,
                   (cardinality(?::text[]) = 0 OR ${MemberKindSql.singleKinds("p")} && ?::text[]) AS single_match"""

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
        return index
    }

    /**
     * S2-5, per viewer over the pool's `pool` rows: the exact viewer's side of "Matches you", the same
     * decision as [exactViewerSideSql] from the pool's `linked` / `single_match` (the partner gate only
     * for a linked row whose two answers differ). Placeholders: applies, looking-for, couple wanted, the
     * gate's (hidden-from array, six viewer ids), couple wanted. Bind with [bindPoolPerViewer].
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
        """.trimIndent()

    fun bindPoolPerViewer(
        statement: PreparedStatement,
        connection: Connection,
        startIndex: Int,
        mutual: SwipeMutualMatch,
        viewerUserId: UUID,
        hiddenFromViewerIds: Set<UUID>,
    ): Int {
        var index = startIndex
        statement.setBoolean(index++, mutual.applies)
        statement.setArray(index++, connection.createArrayOf("text", mutual.viewerLookingFor.toTypedArray()))
        statement.setBoolean(index++, mutual.coupleWanted)
        index = LinkedPartnerFilterSql.bindVisiblePartner(statement, connection, index, listOf(viewerUserId), hiddenFromViewerIds)
        statement.setBoolean(index++, mutual.coupleWanted)
        return index
    }

    /**
     * "Who can like me" for a LIKE (no binds): [settings] is the target's `discovery_settings` alias,
     * [targetId] / [viewerId] SQL expressions. The target admits the viewer's own kinds (derived live,
     * [MemberKindSql.ownKinds]), or the target already holds a live like or Pineapple Like on the viewer
     * (they acted first: liking back is always allowed, as from Likes You). Used in the target-eligibility
     * checks, so a refusal is the same INVALID_SWIPE_TARGET as any ineligible target.
     */
    fun likesFromAdmitsSql(
        settings: String,
        targetId: String,
        viewerId: String,
    ): String =
        """
        (
            cardinality($settings.likes_from) = 0
            OR $settings.likes_from && ${MemberKindSql.ownKinds(viewerId)}
            OR ${SwipeLiveLikeSql.liveLikeExists(likerExpr = targetId, likedExpr = viewerId)}
        )
        """.trimIndent()
}
