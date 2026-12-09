package com.pynapli.server.discovery

import java.sql.Connection
import java.sql.PreparedStatement
import java.util.UUID

/**
 * The "Verified couples only" predicate shared by the Grid rank and Swipe deck rank queries. It means
 * exactly what the couple-verified badge means for this viewer, so a card that passes always shows
 * the badge and a card that shows the badge always passes:
 *
 *  - RT-5 D1: they have an active partner link that holds an approved joint couple selfie
 *    (`user_profile_links.couple_verified_at`, cleared on unlink, relink or either main photo change);
 *  - that partner is the one the card's partner mini would show
 *    this viewer: the hydration LATERAL in JdbcGridHydrationSql / JdbcSwipeDeckHydrationSql (active,
 *    not deleted, visible, not incognito, not quarantined/terminated, no block either way with the
 *    viewer, and the owner's partner_visibility lets this viewer see them), and not someone the
 *    viewer hid (GridService / JdbcSwipeDeckQueryActions strip a hidden partner from the card).
 *
 * Individual photo verification plays no part: a couple is verified by the selfie they took together.
 *
 * A user has at most one active link (V16/V17 unique indexes), so EXISTS here and the badge's
 * `LIMIT 1` LATERAL pick the same partner. The predicate is viewer-specific, so a filter carrying it
 * is never served from the shared rank cache (`isGridRankCacheEligible` / `isRankCacheEligible`).
 *
 * [user] and [settings] are the candidate's `users` and `discovery_settings` aliases in the calling
 * query. Leads with `?::boolean = false` so the default path costs nothing.
 */
object CoupleVerifiedFilterSql {
    fun predicate(
        user: String,
        settings: String,
        // A Psync deck has two viewers (LinkedPartnerFilterSql): the partner must be shown to each.
        viewerCount: Int = 1,
    ): String {
        require(viewerCount >= 1)
        val partnerShown =
            partnerShownToViewer(
                partnerUser = "cv_user",
                partnerProfile = "cv_profile",
                partnerSettings = "cv_ds",
                partnerRisk = "cv_risk",
                ownerSettings = settings,
                owner = "$user.id",
            )
        val everyViewer = List(viewerCount) { "AND $partnerShown" }.joinToString("\n")
        return """
            AND (
                ?::boolean = false
                OR (
                    EXISTS (
                        SELECT 1
                        FROM user_profile_links cv_upl
                        JOIN users cv_user ON cv_user.id = cv_upl.linked_user_id
                        JOIN profiles cv_profile ON cv_profile.user_id = cv_user.id
                        JOIN discovery_settings cv_ds ON cv_ds.user_id = cv_user.id
                        LEFT JOIN account_risk_states cv_risk ON cv_risk.user_id = cv_user.id
                        WHERE cv_upl.user_id = $user.id
                          AND cv_upl.status = 'active'
                          AND cv_upl.unlinked_at IS NULL
                          AND cv_upl.couple_verified_at IS NOT NULL
                          -- Contact blocks: a partner hiding from a viewer is never shown to them, so
                          -- never earns the badge (union of both partners' sets on a Psync deck).
                          AND cv_user.id <> ALL(?::uuid[])
                          $everyViewer
                    )
                )
            )
            """.trimIndent()
    }

    /**
     * The profile's linked-partner rule: the partner the owner's card or profile shows this viewer. The
     * partner is active, not deleted, visible, not incognito, not quarantined/terminated, not blocked
     * either way with the viewer, not hidden by the viewer, and the owner's partner_visibility lets the
     * viewer see them. Aliases are the calling query's; six viewer placeholders, in order: the block check
     * (two), hidden-by-viewer, then [ownerShowsPartnerToViewer]'s three. Shared by the couples filter and
     * the "Met in person" partner tick, so the tick never names a partner the profile would hide.
     *
     * [viewer] is the viewer's id as SQL: the default `?::uuid` is the six placeholders above; an SQL
     * expression instead (S2-4a: the viewer is a per-row target, the owner a fixed actor) makes the text
     * the same rule with NO placeholders.
     */
    fun partnerShownToViewer(
        partnerUser: String,
        partnerProfile: String,
        partnerSettings: String,
        partnerRisk: String,
        ownerSettings: String,
        owner: String,
        viewer: String = VIEWER_PLACEHOLDER,
    ): String =
        """
        $partnerUser.status = 'active'
        AND $partnerUser.deleted_at IS NULL
        AND $partnerProfile.visibility_status = 'visible'
        AND $partnerSettings.incognito = false
        AND COALESCE($partnerRisk.tier, 'clean') NOT IN ('quarantine', 'terminate')
        AND NOT EXISTS (
            SELECT 1
            FROM user_blocks cv_ub
            WHERE (cv_ub.blocker_user_id = $viewer AND cv_ub.blocked_user_id = $partnerUser.id)
               OR (cv_ub.blocker_user_id = $partnerUser.id AND cv_ub.blocked_user_id = $viewer)
        )
        AND NOT EXISTS (
            SELECT 1
            FROM user_hidden_profiles cv_hidden
            WHERE cv_hidden.hider_user_id = $viewer
              AND cv_hidden.hidden_user_id = $partnerUser.id
        )
        AND ${ownerShowsPartnerToViewer(settings = ownerSettings, owner = owner, viewer = viewer)}
        """.trimIndent()

    /**
     * The owner's partner_visibility allows this viewer to see their linked partner: public; verified
     * only when the viewer is photo-verified; matches only when the viewer and the owner have matched;
     * hidden never. [settings] is the owner's `discovery_settings` alias and [owner] the owner's id
     * expression. Three viewer placeholders, in order: verified check, then the match LEAST/GREATEST.
     * Shared with the messaging "Bring your partner" offer (JdbcMessagingPartnerOfferSql). [viewer] as in
     * [partnerShownToViewer]: an SQL expression instead of the default `?::uuid` leaves no placeholders.
     */
    fun ownerShowsPartnerToViewer(
        settings: String,
        owner: String,
        viewer: String = VIEWER_PLACEHOLDER,
    ): String =
        """
        (
            $settings.partner_visibility = 'public'
            OR (
                $settings.partner_visibility = 'verified_only'
                AND EXISTS (
                    SELECT 1 FROM profiles pv_viewer
                    WHERE pv_viewer.user_id = $viewer AND pv_viewer.verified_at IS NOT NULL
                )
            )
            OR (
                $settings.partner_visibility = 'matches_only'
                AND EXISTS (
                    SELECT 1 FROM matches pv_match
                    -- Rows are stored user_a < user_b (matches_canonical_order_check), so this
                    -- reads the unique (user_a, user_b) index instead of scanning matches.
                    WHERE pv_match.user_a = LEAST($viewer, $owner)
                      AND pv_match.user_b = GREATEST($viewer, $owner)
                )
            )
        )
        """.trimIndent()

    /**
     * Binds [predicate] for one viewer starting at [startIndex]; returns the next free index.
     * [hiddenFromViewerIds] are the people hiding from the viewer (contact blocks).
     */
    fun bind(
        statement: PreparedStatement,
        connection: Connection,
        startIndex: Int,
        enabled: Boolean,
        viewerUserId: UUID,
        hiddenFromViewerIds: Set<UUID>,
    ): Int = bind(statement, connection, startIndex, enabled, listOf(viewerUserId), hiddenFromViewerIds)

    /**
     * Binds [predicate] built with `viewerCount = viewers.size`; returns the next free index.
     * [hiddenFromViewerIds] are the people hiding from any of the viewers (contact blocks).
     */
    fun bind(
        statement: PreparedStatement,
        connection: Connection,
        startIndex: Int,
        enabled: Boolean,
        viewers: List<UUID>,
        hiddenFromViewerIds: Set<UUID>,
    ): Int {
        var index = startIndex
        statement.setBoolean(index++, enabled)
        statement.setArray(index++, connection.createArrayOf("uuid", hiddenFromViewerIds.toTypedArray()))
        // Per viewer: block check (both directions), hidden-by-viewer, verified_only gate, matches_only LEAST/GREATEST.
        return LinkedPartnerFilterSql.bindPartnerShown(statement, index, viewers)
    }

    /** The default viewer of [partnerShownToViewer] / [ownerShowsPartnerToViewer]: a bound id. */
    const val VIEWER_PLACEHOLDER = "?::uuid"
}
