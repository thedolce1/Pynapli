package com.pynapli.server.tonight

import com.pynapli.server.discovery.LinkedPartnerFilterSql
import com.pynapli.shared.network.dto.TonightMemberKinds

/**
 * Tonight T2 member kinds in SQL (PLAYING_TONIGHT_SPEC "T2"). Generated from
 * [TonightMemberKinds.singleKindsByGender] in `:shared`, so the server's SQL, the client's chips and
 * the documented mapping can never drift. Every expression is a `text[]`.
 */
internal object TonightKindSql {
    /** The single kinds of [profile]'s declared gender; empty for self-describe or no gender. */
    fun singleKinds(profile: String): String {
        val branches =
            TonightMemberKinds.singleKindsByGender.entries.joinToString("\n") { (gender, kinds) ->
                "WHEN '$gender' THEN ARRAY[${kinds.joinToString { "'$it'" }}]::text[]"
            }
        return "(CASE $profile.gender\n$branches\nELSE ARRAY[]::text[]\nEND)"
    }

    /**
     * A session OWNER's kinds as THIS viewer may know them: `couple` for a together session, or when
     * the owner's linked partner is shown to the viewer ([LinkedPartnerFilterSql.visiblePartnerExists],
     * the exact gate behind the partner mini, so a filter never reveals a hidden partner); otherwise
     * the owner's single kinds. Placeholders are [LinkedPartnerFilterSql.visiblePartnerExists]'s for
     * one viewer; bind with [LinkedPartnerFilterSql.bindVisiblePartner].
     */
    fun ownerKinds(
        session: String,
        user: String,
        profile: String,
        settings: String,
    ): String =
        """
        (CASE
            WHEN $session.mode = 'together' THEN ARRAY['${TonightMemberKinds.COUPLE}']::text[]
            WHEN ${LinkedPartnerFilterSql.visiblePartnerExists(user = user, settings = settings)}
                THEN ARRAY['${TonightMemberKinds.COUPLE}']::text[]
            ELSE ${singleKinds(profile)}
        END)
        """.trimIndent()
}
