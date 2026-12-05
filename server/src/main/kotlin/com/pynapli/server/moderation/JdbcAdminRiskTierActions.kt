package com.pynapli.server.moderation

import com.pynapli.server.db.inTransaction
import com.pynapli.server.psync.cancelLivePsyncSessionsOf
import com.pynapli.server.safety.RiskPolicyService
import java.sql.Connection
import java.util.UUID

internal fun Connection.setRiskTierWithAudit(
    userId: UUID,
    tier: String,
    actorId: String,
    reason: String,
): AdminRiskActionRecord? {
    inTransaction {
        if (!activeOrPausedUserExists(userId)) {
            rollback()
            return null
        }
        val previousScore = lockRiskScore(userId) ?: 0
        val nextScore = tier.adminRiskDefaultScore()
        val state = upsertRiskState(userId, score = nextScore, tier = tier, reviewed = true)
        // H2 (P-1): a member moved into a restricted tier can't keep a live Psync session (as on a ban).
        // No users row lock is held here (activeOrPausedUserExists is a plain read), so waiting on a session
        // row a completion holds can't deadlock with that completion's FK checks on users (lockUserStatus).
        if (state.tier in RiskPolicyService.SOCIAL_ACTION_RESTRICTED_TIERS) cancelLivePsyncSessionsOf(userId)
        insertRiskEvent(
            userId = userId,
            source = ADMIN_RISK_SOURCE_REVIEW,
            reason = "admin_review.set_$tier",
            delta = nextScore - previousScore,
            state = state,
            metadataJson =
                """
                {
                  "adminActorId":"${actorId.jsonEscapedForAdminMetadata()}",
                  "reason":"${reason.jsonEscapedForAdminMetadata()}",
                  "action":"set_tier"
                }
                """.trimIndent(),
        )
        insertAdminAuditLog(
            actorId = actorId,
            action = "risk.set_$tier",
            targetType = "user",
            targetId = userId,
            reason = reason,
            metadataJson =
                """
                {
                  "previousScore":$previousScore,
                  "score":${state.score},
                  "tier":"${state.tier}"
                }
                """.trimIndent(),
        )
        commit()
        return state
    }
}
