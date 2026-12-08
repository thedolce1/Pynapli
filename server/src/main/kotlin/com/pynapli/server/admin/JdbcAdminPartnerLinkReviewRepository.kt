package com.pynapli.server.admin

import com.pynapli.server.db.withConnection
import com.pynapli.server.moderation.insertAdminAuditLog
import com.pynapli.server.profilelink.distinctPartnersSince
import java.sql.Connection
import java.util.UUID
import javax.sql.DataSource

internal class JdbcAdminPartnerLinkReviewRepository(
    private val dataSource: DataSource,
) : AdminPartnerLinkReviewRepository {
    override suspend fun review(userId: UUID): AdminPartnerLinkReviewFacts? =
        dataSource.withConnection { connection ->
            if (!connection.userExists(userId)) return@withConnection null

            val links = connection.links(userId)
            val currentPartnerId = links.firstOrNull { it.status == "active" && it.unlinkedAt == null }?.otherUserId
            AdminPartnerLinkReviewFacts(
                partnerVisibility = connection.partnerVisibility(userId),
                links = links,
                reportsAgainstUserCount = connection.reportsAgainst(userId),
                reportsAgainstCurrentPartnerCount = currentPartnerId?.let { connection.reportsAgainst(it) } ?: 0,
                pairHistory = connection.pairHistory(userId),
                unlinkedAts = connection.unlinkedAts(userId),
                unlinks = connection.unlinks(userId),
                // The same survivor-safe count partner_hopping reads (ProfileLinkService, 90 days).
                distinctPartnersLast90Days =
                    connection.distinctPartnersSince(
                        userId,
                        java.time.Instant
                            .now()
                            .minus(java.time.Duration.ofDays(90)),
                    ),
            )
        }

    /** RT-3 (C2, C4): every partner on record (profile_link_history, both directed rows folded per partner). */
    private fun Connection.pairHistory(userId: UUID): List<AdminPartnerLinkHistoryFact> =
        prepareStatement(
            """
            SELECT other_user_id,
                   max(invited_by_user) AS invited_by_user,
                   max(invited_by_other) AS invited_by_other,
                   min(first_accepted_at) AS first_accepted_at
            FROM (
                SELECT linked_user_id AS other_user_id,
                       first_invited_at AS invited_by_user,
                       NULL::timestamptz AS invited_by_other,
                       first_accepted_at
                FROM profile_link_history
                WHERE user_id = ?
                UNION ALL
                SELECT user_id AS other_user_id,
                       NULL::timestamptz AS invited_by_user,
                       first_invited_at AS invited_by_other,
                       first_accepted_at
                FROM profile_link_history
                WHERE linked_user_id = ?
            ) h
            GROUP BY other_user_id
            ORDER BY min(COALESCE(first_accepted_at, invited_by_user, invited_by_other)) DESC NULLS LAST
            LIMIT 50
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, userId)
            statement.setObject(2, userId)
            statement.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(
                            AdminPartnerLinkHistoryFact(
                                otherUserId = rs.getObject("other_user_id", UUID::class.java),
                                firstInvitedByUserAt = rs.getTimestamp("invited_by_user")?.toInstant(),
                                firstInvitedByOtherAt = rs.getTimestamp("invited_by_other")?.toInstant(),
                                firstAcceptedAt = rs.getTimestamp("first_accepted_at")?.toInstant(),
                            ),
                        )
                    }
                }
            }
        }

    /** RT-3 (C4): when this user's active links ended (profile_link_unlinks, V169), newest first. */
    private fun Connection.unlinkedAts(userId: UUID): List<java.time.Instant> =
        prepareStatement(
            "SELECT unlinked_at FROM profile_link_unlinks WHERE user_id = ? ORDER BY unlinked_at DESC LIMIT 50",
        ).use { statement ->
            statement.setObject(1, userId)
            statement.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.getTimestamp(1).toInstant()) }
            }
        }

    /** RT-3 review (C4): each ended active link with its partner (null once they deleted their account), newest first. */
    private fun Connection.unlinks(userId: UUID): List<AdminPartnerUnlinkFact> =
        prepareStatement(
            "SELECT linked_user_id, unlinked_at FROM profile_link_unlinks WHERE user_id = ? ORDER BY unlinked_at DESC LIMIT 50",
        ).use { statement ->
            statement.setObject(1, userId)
            statement.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(
                            AdminPartnerUnlinkFact(
                                otherUserId = rs.getObject("linked_user_id", UUID::class.java),
                                unlinkedAt = rs.getTimestamp("unlinked_at").toInstant(),
                            ),
                        )
                    }
                }
            }
        }

    override suspend fun recordReviewAudit(
        actorId: String,
        userId: UUID,
        reason: String,
    ) {
        dataSource.withConnection { connection ->
            connection.insertAdminAuditLog(
                actorId = actorId,
                action = "partner_link_review",
                targetType = "user",
                targetId = userId,
                reason = reason,
                metadataJson = "{}",
            )
        }
    }

    private fun Connection.userExists(userId: UUID): Boolean =
        prepareStatement("SELECT 1 FROM users WHERE id = ? AND deleted_at IS NULL").use { statement ->
            statement.setObject(1, userId)
            statement.executeQuery().use { it.next() }
        }

    private fun Connection.partnerVisibility(userId: UUID): String =
        prepareStatement("SELECT partner_visibility FROM discovery_settings WHERE user_id = ?").use { statement ->
            statement.setObject(1, userId)
            statement.executeQuery().use { rs ->
                if (rs.next()) rs.getString("partner_visibility") else "public"
            }
        }

    private fun Connection.links(userId: UUID): List<AdminPartnerLinkFact> =
        prepareStatement(
            """
            SELECT id, user_id, linked_user_id, status, created_at, accepted_at, unlinked_at, device_overlap
            FROM user_profile_links
            WHERE user_id = ? OR linked_user_id = ?
            ORDER BY created_at DESC
            LIMIT 50
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, userId)
            statement.setObject(2, userId)
            statement.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        val initiator = rs.getObject("user_id", UUID::class.java)
                        val invitee = rs.getObject("linked_user_id", UUID::class.java)
                        val isInitiator = initiator == userId
                        add(
                            AdminPartnerLinkFact(
                                linkId = rs.getObject("id", UUID::class.java),
                                otherUserId = if (isInitiator) invitee else initiator,
                                status = rs.getString("status"),
                                direction = if (isInitiator) "initiated" else "received",
                                createdAt = rs.getTimestamp("created_at").toInstant(),
                                acceptedAt = rs.getTimestamp("accepted_at")?.toInstant(),
                                unlinkedAt = rs.getTimestamp("unlinked_at")?.toInstant(),
                                deviceOverlap = rs.getBoolean("device_overlap"),
                            ),
                        )
                    }
                }
            }
        }

    private fun Connection.reportsAgainst(userId: UUID): Int =
        prepareStatement("SELECT count(*) FROM safety_reports WHERE reported_user_id = ?").use { statement ->
            statement.setObject(1, userId)
            statement.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }
}
