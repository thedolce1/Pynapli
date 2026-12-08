package com.pynapli.server.discovery

import com.pynapli.shared.network.dto.TonightMemberKinds

/**
 * Member kinds in SQL (the Tonight T2 kinds, [TonightMemberKinds]), shared by Playing Tonight
 * (TonightKindSql) and Swipe mutual match (S2-4a, SWIPE_IMPLEMENTATION_SPEC "Mutual match (S2-4a)").
 * Generated from [TonightMemberKinds.singleKindsByGender] in `:shared`, so the server's SQL, the
 * client's chips and the documented mapping can never drift. Every expression is a `text[]`; none has
 * binds.
 *
 * A member's kinds are always derived here, from their own profile and partner link, never sent by a
 * client about itself.
 */
object MemberKindSql {
    /** The single kinds of [profile]'s declared gender; empty while a member has not picked one (or for an unknown key). */
    fun singleKinds(profile: String): String {
        val branches =
            TonightMemberKinds.singleKindsByGender.entries.joinToString("\n") { (gender, kinds) ->
                "WHEN '$gender' THEN ARRAY[${kinds.joinToString { "'$it'" }}]::text[]"
            }
        return "(CASE $profile.gender\n$branches\nELSE ARRAY[]::text[]\nEND)"
    }

    /**
     * `EXISTS`: [userId] (an SQL expression) has an active link, in either direction, to a partner who
     * STANDS ([partnerStands]). The member's OWN kind (`couple`): what a viewer is, never what a viewer
     * may know about someone else (that is [LinkedPartnerFilterSql.visiblePartnerExists]).
     *
     * RT-3 (red team C1): a hidden, incognito or quarantined partner no longer makes a member a couple,
     * so a throwaway second account can't carry "couple" through own-kind matching, "Matches you", the
     * liker side of "Who can like me" or a Psync like. No binds.
     */
    fun hasActivePartner(userId: String): String =
        """
        EXISTS (
            SELECT 1
            FROM user_profile_links mk_l
            WHERE (mk_l.user_id = $userId OR mk_l.linked_user_id = $userId)
              AND mk_l.status = 'active'
              AND mk_l.unlinked_at IS NULL
              AND ${partnerStands("(CASE WHEN mk_l.user_id = $userId THEN mk_l.linked_user_id ELSE mk_l.user_id END)")}
        )
        """.trimIndent()

    /**
     * RT-3 (C1): `EXISTS`: the partner ([partnerUserId], an SQL expression) passes the VIEWER-FREE half of
     * the partner-mini gate ([CoupleVerifiedFilterSql.partnerShownToViewer]): active, not deleted, profile
     * visible, not incognito, risk tier not quarantine/terminate. The viewer half (blocks, hides, the
     * owner's partner_visibility) is about what one viewer may know, so it never decides what a member
     * IS. A missing profile or settings row counts as the column defaults (visible, not incognito), as
     * Swipe's own eligibility treats them; a link can't activate without a profile anyway (RT-3 C1, gender
     * and photo at accept). No binds.
     */
    fun partnerStands(partnerUserId: String): String =
        """
        EXISTS (
            SELECT 1
            FROM users mk_pu
            LEFT JOIN profiles mk_pp ON mk_pp.user_id = mk_pu.id
            LEFT JOIN discovery_settings mk_pds ON mk_pds.user_id = mk_pu.id
            LEFT JOIN account_risk_states mk_prisk ON mk_prisk.user_id = mk_pu.id
            WHERE mk_pu.id = $partnerUserId
              AND mk_pu.status = 'active'
              AND mk_pu.deleted_at IS NULL
              AND COALESCE(mk_pp.visibility_status, 'visible') = 'visible'
              AND COALESCE(mk_pds.incognito, false) = false
              AND COALESCE(mk_prisk.tier, 'clean') NOT IN ('quarantine', 'terminate')
        )
        """.trimIndent()

    /**
     * `EXISTS`: [userId] has an active link row in either direction, whatever the partner's state. A
     * viewer-free SUPERSET of both [hasActivePartner] and [LinkedPartnerFilterSql.visiblePartnerExists]
     * (S2-5 pool: a candidate outside it can never count as `couple` for any viewer).
     */
    fun hasAnyActiveLink(userId: String): String =
        """
        EXISTS (
            SELECT 1
            FROM user_profile_links mk_any
            WHERE (mk_any.user_id = $userId OR mk_any.linked_user_id = $userId)
              AND mk_any.status = 'active'
              AND mk_any.unlinked_at IS NULL
        )
        """.trimIndent()

    /**
     * A member's OWN kinds ([userId] an SQL expression): `couple` with an active partner
     * ([hasActivePartner]), else their gender's single kinds (from a `profiles` lookup, empty without
     * a profile or a structured gender). The kinds Tonight's viewer and Swipe's viewer are.
     */
    fun ownKinds(userId: String): String =
        """
        (CASE
            WHEN ${hasActivePartner(userId)} THEN ARRAY['${TonightMemberKinds.COUPLE}']::text[]
            ELSE COALESCE((SELECT ${singleKinds("mk_p")} FROM profiles mk_p WHERE mk_p.user_id = $userId), ARRAY[]::text[])
        END)
        """.trimIndent()
}
