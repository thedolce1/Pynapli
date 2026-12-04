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
     * `EXISTS`: [userId] (an SQL expression) has an active link, in either direction, to an active,
     * undeleted partner. The member's OWN kind (`couple`): what a viewer is, never what a viewer may
     * know about someone else (that is [LinkedPartnerFilterSql.visiblePartnerExists]).
     */
    fun hasActivePartner(userId: String): String =
        """
        EXISTS (
            SELECT 1
            FROM user_profile_links mk_l
            JOIN users mk_lu
              ON mk_lu.id = CASE WHEN mk_l.user_id = $userId THEN mk_l.linked_user_id ELSE mk_l.user_id END
            WHERE (mk_l.user_id = $userId OR mk_l.linked_user_id = $userId)
              AND mk_l.status = 'active'
              AND mk_l.unlinked_at IS NULL
              AND mk_lu.status = 'active'
              AND mk_lu.deleted_at IS NULL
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
