package com.pynapli.server.swipe

import java.sql.Connection
import java.util.UUID

/**
 * The one rule for "may this member be swiped on right now", shared by solo Swipe's action-time checks
 * (JdbcSwipeActionEligibilitySql) and Psync (deck read, submit, resolution: PSYNC_SPEC "Eligibility and enforcement (P-1)").
 * Placeholder-free fragments, so interpolating them never shifts a caller's positional binds.
 */
internal object SwipeTargetEligibilitySql {
    /** Member account standing: an active, undeleted account outside the restricted risk tiers. */
    fun accountStandingSql(
        user: String,
        risk: String,
    ): String =
        """
        $user.status = 'active'
          AND $user.deleted_at IS NULL
          AND COALESCE($risk.tier, 'clean') NOT IN ('quarantine', 'terminate')
        """.trimIndent()

    /** The member shows on Swipe: visible profile, Swipe visible, not incognito, not hidden while traveling. */
    fun swipeVisibilitySql(
        profile: String,
        settings: String,
        travel: String,
    ): String =
        """
        $profile.visibility_status = 'visible'
          AND $settings.swipe_visible = true
          AND $settings.incognito = false
          AND ($travel.id IS NULL OR $settings.visible_while_traveling = true)
        """.trimIndent()
}

/**
 * Of [targetUserIds], those swipeable right now by [SwipeTargetEligibilitySql]: account standing and Swipe
 * visibility. No radius, location or decision clauses: those belong to the deal and the solo action. A
 * member with no `discovery_settings` row has the column defaults (all visible), as everywhere else that
 * reads settings optionally. Anyone not returned (no user or profile row included) is not eligible.
 * Solo's action checks (JdbcSwipeActionEligibilitySql) inner-JOIN `discovery_settings` instead; the LEFT
 * JOIN here is deliberate (Psync test fixtures seed no settings row) and harmless, as signup always creates it.
 */
internal fun Connection.swipeEligibleTargetsAmong(targetUserIds: Collection<UUID>): Set<UUID> {
    val ids = targetUserIds.distinct()
    if (ids.isEmpty()) return emptySet()
    return prepareStatement(
        """
        SELECT target.id
        FROM unnest(?::uuid[]) AS asked(id)
        JOIN users target
          ON target.id = asked.id
        JOIN profiles target_profile
          ON target_profile.user_id = target.id
        LEFT JOIN discovery_settings target_settings
          ON target_settings.user_id = target.id
        LEFT JOIN travel_locations target_travel
          ON target_travel.user_id = target.id
         AND target_travel.status = 'active'
         AND target_travel.active_until IS NULL
         AND pynapli_travel_held(target_travel.user_id)
        LEFT JOIN account_risk_states target_risk
          ON target_risk.user_id = target.id
        WHERE ${SwipeTargetEligibilitySql.accountStandingSql(user = "target", risk = "target_risk")}
          AND (
              target_settings.user_id IS NULL
                -- No settings row: the defaults, and the profile still has to be visible.
                AND target_profile.visibility_status = 'visible'
              OR (${SwipeTargetEligibilitySql.swipeVisibilitySql(profile = "target_profile", settings = "target_settings", travel = "target_travel")})
          )
        """.trimIndent(),
    ).use { statement ->
        statement.setArray(1, createArrayOf("uuid", ids.toTypedArray()))
        statement.executeQuery().use { rs ->
            buildSet { while (rs.next()) add(rs.getObject(1, UUID::class.java)) }
        }
    }
}

/**
 * Of [userIds], those whose account standing ([SwipeTargetEligibilitySql.accountStandingSql]) still lets
 * them act: a Psync like from anyone else is not delivered (PSYNC_SPEC "Eligibility and enforcement (P-1)").
 */
internal fun Connection.membersInGoodStandingAmong(userIds: Collection<UUID>): Set<UUID> {
    val ids = userIds.distinct()
    if (ids.isEmpty()) return emptySet()
    return prepareStatement(
        """
        SELECT member.id
        FROM unnest(?::uuid[]) AS asked(id)
        JOIN users member
          ON member.id = asked.id
        LEFT JOIN account_risk_states member_risk
          ON member_risk.user_id = member.id
        WHERE ${SwipeTargetEligibilitySql.accountStandingSql(user = "member", risk = "member_risk")}
        """.trimIndent(),
    ).use { statement ->
        statement.setArray(1, createArrayOf("uuid", ids.toTypedArray()))
        statement.executeQuery().use { rs ->
            buildSet { while (rs.next()) add(rs.getObject(1, UUID::class.java)) }
        }
    }
}
