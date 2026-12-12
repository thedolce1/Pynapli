package com.pynapli.server.profilelink

import com.pynapli.server.db.inTransaction
import com.pynapli.server.db.lockForTransaction
import com.pynapli.server.db.withConnection
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID
import javax.sql.DataSource

internal class JdbcProfileLinkMutationActions(
    private val dataSource: DataSource,
) {
    suspend fun createInvitation(
        requesterUserId: UUID,
        targetUserId: UUID,
        linkIdFactory: () -> UUID,
        maxPendingOutgoing: Int,
    ): ProfileLinkRecord =
        dataSource.withConnection { connection ->
            connection.inTransaction {
                // SEC-5 (#43): the requester's own recent pending invites are capped. The lock serialises one
                // requester's concurrent invites so the count can't be raced past.
                connection.lockForTransaction("profile_link_invite", requesterUserId.toString())
                // SEC-5 review #10: an expired invite either way between the pair is ended first (a system
                // decline, so no re-invite wait), so the upsert below can reuse the row and the V71
                // pending-pair index never refuses a fresh invite over one nobody can answer any more.
                connection.expirePendingInvitesBetween(requesterUserId, targetUserId)
                val pending = connection.countLivePendingOutgoing(requesterUserId, excludingTargetUserId = targetUserId)
                if (pending >= maxPendingOutgoing) throw ProfileLinkException(PROFILE_LINK_PENDING_LIMIT)
                insertInvitation(connection, requesterUserId, targetUserId, linkIdFactory)
            }
        }

    /** SEC-5 review #4: the requester's live pending invites to people other than the target (read-only). */
    suspend fun countLivePendingOutgoing(
        requesterUserId: UUID,
        excludingTargetUserId: UUID,
    ): Int = dataSource.withConnection { connection -> connection.countLivePendingOutgoing(requesterUserId, excludingTargetUserId) }

    private fun Connection.countLivePendingOutgoing(
        requesterUserId: UUID,
        excludingTargetUserId: UUID,
    ): Int =
        prepareStatement(
            """
            SELECT count(*)
            FROM user_profile_links
            WHERE user_id = ?
              AND linked_user_id <> ?
              AND ${livePendingInviteSql()}
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, requesterUserId)
            statement.setObject(2, excludingTargetUserId)
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }

    private fun Connection.expirePendingInvitesBetween(
        userIdA: UUID,
        userIdB: UUID,
    ) {
        prepareStatement(
            """
            UPDATE user_profile_links
            SET status = 'declined',
                declined_by_user_id = NULL,
                updated_at = now()
            WHERE status = 'pending'
              AND unlinked_at IS NULL
              AND NOT (${livePendingInviteSql()})
              AND ((user_id = ? AND linked_user_id = ?) OR (user_id = ? AND linked_user_id = ?))
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, userIdA)
            statement.setObject(2, userIdB)
            statement.setObject(3, userIdB)
            statement.setObject(4, userIdA)
            statement.executeUpdate()
        }
    }

    private fun insertInvitation(
        connection: Connection,
        requesterUserId: UUID,
        targetUserId: UUID,
        linkIdFactory: () -> UUID,
    ): ProfileLinkRecord {
        try {
            connection
                .prepareStatement(
                    """
                    INSERT INTO user_profile_links (id, user_id, linked_user_id, status, accepted_at, unlinked_at)
                    VALUES (?, ?, ?, 'pending', NULL, NULL)
                    ON CONFLICT (user_id, linked_user_id) DO UPDATE
                    SET status = 'pending',
                        accepted_at = NULL,
                        unlinked_at = NULL,
                        -- RT-3 review: a fresh invite carries no earlier decline.
                        declined_by_user_id = NULL,
                        updated_at = now()
                    WHERE user_profile_links.status IN ('declined', 'unlinked')
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, linkIdFactory())
                    statement.setObject(2, requesterUserId)
                    statement.setObject(3, targetUserId)
                    statement.executeUpdate()
                }
        } catch (error: SQLException) {
            // A reverse-direction invite won the pending-pair unique-index race
            // (V71): surface the same code the sequential duplicate check uses
            // instead of a 500.
            if (error.sqlState == UNIQUE_VIOLATION_SQLSTATE) {
                throw ProfileLinkException("PROFILE_LINK_INVITE_EXISTS")
            }
            throw error
        }

        return connection
            .queryProfileLinks(requesterUserId, JdbcProfileLinkQueryKind.Outgoing)
            .firstOrNull { it.otherUserId == targetUserId }
            ?: throw ProfileLinkException("PROFILE_LINK_INVITE_NOT_FOUND")
    }

    suspend fun acceptInvitation(
        recipientUserId: UUID,
        linkId: UUID,
        reciprocalLinkIdFactory: () -> UUID,
    ): ProfileLinkAcceptOutcome =
        dataSource.withConnection { connection ->
            connection.inTransaction {
                val invitation =
                    connection.lockPendingInvitationForRecipient(recipientUserId, linkId)
                        ?: run {
                            connection.rollback()
                            return@withConnection ProfileLinkAcceptOutcome.NotFound
                        }

                // SEC-7 (#8, #9): re-checked under the invite's row lock, so a block, an unmatch or the inviter
                // hiding the acceptor that landed after the invite (or during this accept) ends it instead of
                // activating it. Ended as a system decline; the caller answers with the neutral refusal.
                if (connection.pairBarredFromLinking(invitation.requesterUserId, invitation.recipientUserId)) {
                    connection.systemDeclineLockedInvite(linkId)
                    return@inTransaction ProfileLinkAcceptOutcome.Unavailable
                }

                if (connection.hasActiveLinkInPair(invitation.requesterUserId, invitation.recipientUserId)) {
                    connection.rollback()
                    return@withConnection ProfileLinkAcceptOutcome.AlreadyLinked
                }

                connection
                    .prepareStatement(
                        """
                        UPDATE user_profile_links
                        SET status = 'active',
                            -- D3 (RT-5): every (re)accept is a fresh activation; the partner's
                            -- included allowance waits 7 days from it. The first acceptance stays
                            -- in profile_link_history (V124).
                            accepted_at = now(),
                            unlinked_at = NULL,
                            -- RT-3 (C2): a relink reuses the row; the overlap is computed afresh.
                            device_overlap = false,
                            -- RT-5 D1: a relink starts without couple verification (a new joint selfie).
                            couple_verified_at = NULL,
                            couple_verified_photo_id = NULL,
                            updated_at = now()
                        WHERE id = ?
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setObject(1, linkId)
                        statement.executeUpdate()
                    }

                connection
                    .prepareStatement(
                        """
                        INSERT INTO user_profile_links (id, user_id, linked_user_id, status, accepted_at, unlinked_at)
                        VALUES (?, ?, ?, 'active', now(), NULL)
                        ON CONFLICT (user_id, linked_user_id) DO UPDATE
                        SET status = 'active',
                            accepted_at = EXCLUDED.accepted_at,
                            unlinked_at = NULL,
                            device_overlap = false,
                            couple_verified_at = NULL,
                            couple_verified_photo_id = NULL,
                            updated_at = now()
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setObject(1, reciprocalLinkIdFactory())
                        statement.setObject(2, invitation.recipientUserId)
                        statement.setObject(3, invitation.requesterUserId)
                        statement.executeUpdate()
                    }

                connection.declineOtherPendingInvites(invitation.requesterUserId, invitation.recipientUserId)
                connection.commit()
                ProfileLinkAcceptOutcome.Accepted
            }
        }

    /**
     * Declines a pending invite addressed to [recipientUserId]. [byRecipient]: the person declined it
     * themselves (`declined_by_user_id` = them, V170), which is what RT-1's 7-day re-invite rule reads;
     * false for a system decline (an accept refused for an inviter-side cause), which leaves it null.
     */
    suspend fun declineInvitation(
        recipientUserId: UUID,
        linkId: UUID,
        byRecipient: Boolean = true,
    ): Boolean =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    UPDATE user_profile_links
                    SET status = 'declined',
                        declined_by_user_id = CASE WHEN ? THEN linked_user_id END,
                        updated_at = now()
                    WHERE id = ?
                      AND linked_user_id = ?
                      AND ${livePendingInviteSql()}
                    """.trimIndent(),
                ).use { statement ->
                    statement.setBoolean(1, byRecipient)
                    statement.setObject(2, linkId)
                    statement.setObject(3, recipientUserId)
                    statement.executeUpdate() > 0
                }
        }

    /** Ends [userId]'s active link and everything tied to it ([severActiveLink], SEC-7). */
    suspend fun unlinkCurrent(userId: UUID): Boolean =
        dataSource.withConnection { connection ->
            connection.inTransaction { severActiveLink(userId) != null }
        }

    /** RT-3 (C2): flags both directed rows of the pair's active link as activated on a shared device. */
    suspend fun markDeviceOverlap(
        userIdA: UUID,
        userIdB: UUID,
    ) {
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    UPDATE user_profile_links
                    SET device_overlap = true,
                        updated_at = now()
                    WHERE status = 'active'
                      AND unlinked_at IS NULL
                      AND ((user_id = ? AND linked_user_id = ?) OR (user_id = ? AND linked_user_id = ?))
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, userIdA)
                    statement.setObject(2, userIdB)
                    statement.setObject(3, userIdB)
                    statement.setObject(4, userIdA)
                    statement.executeUpdate()
                }
        }
    }

    private fun Connection.lockPendingInvitationForRecipient(
        recipientUserId: UUID,
        linkId: UUID,
    ): PendingProfileLinkInvitationRecord? =
        prepareStatement(
            """
            SELECT id, user_id, linked_user_id
            FROM user_profile_links
            WHERE id = ?
              AND linked_user_id = ?
              AND ${livePendingInviteSql()}
            FOR UPDATE
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, linkId)
            statement.setObject(2, recipientUserId)
            statement.executeQuery().use { rs ->
                if (!rs.next()) null else rs.toJdbcPendingInvitationRecord()
            }
        }

    /**
     * SEC-7 (#8, #9): a block either way, an unmatch either way, or the inviter hiding the acceptor. The
     * acceptor hiding the inviter does not count: accepting is their own choice.
     */
    private fun Connection.pairBarredFromLinking(
        inviterUserId: UUID,
        acceptorUserId: UUID,
    ): Boolean =
        prepareStatement(
            """
            SELECT EXISTS (
                SELECT 1 FROM user_blocks
                WHERE (blocker_user_id = ? AND blocked_user_id = ?) OR (blocker_user_id = ? AND blocked_user_id = ?)
            ) OR EXISTS (
                SELECT 1 FROM swipe_unmatches
                WHERE (user_a = ? AND user_b = ?) OR (user_a = ? AND user_b = ?)
            ) OR EXISTS (
                SELECT 1 FROM user_hidden_profiles
                WHERE hider_user_id = ? AND hidden_user_id = ?
            )
            """.trimIndent(),
        ).use { statement ->
            var index = 1
            repeat(2) {
                statement.setObject(index++, inviterUserId)
                statement.setObject(index++, acceptorUserId)
                statement.setObject(index++, acceptorUserId)
                statement.setObject(index++, inviterUserId)
            }
            statement.setObject(index++, inviterUserId)
            statement.setObject(index, acceptorUserId)
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getBoolean(1)
            }
        }

    private fun Connection.systemDeclineLockedInvite(linkId: UUID) {
        prepareStatement(
            """
            UPDATE user_profile_links
            SET status = 'declined',
                declined_by_user_id = NULL,
                updated_at = now()
            WHERE id = ?
              AND status = 'pending'
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, linkId)
            statement.executeUpdate()
        }
    }

    private fun Connection.hasActiveLinkInPair(
        userIdA: UUID,
        userIdB: UUID,
    ): Boolean =
        prepareStatement(
            """
            SELECT EXISTS (
                SELECT 1
                FROM user_profile_links
                WHERE status = 'active'
                  AND unlinked_at IS NULL
                  AND (user_id IN (?, ?) OR linked_user_id IN (?, ?))
            )
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, userIdA)
            statement.setObject(2, userIdB)
            statement.setObject(3, userIdA)
            statement.setObject(4, userIdB)
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getBoolean(1)
            }
        }

    private fun Connection.declineOtherPendingInvites(
        userIdA: UUID,
        userIdB: UUID,
    ) {
        prepareStatement(
            """
            UPDATE user_profile_links
            SET status = 'declined',
                updated_at = now()
            WHERE status = 'pending'
              AND unlinked_at IS NULL
              AND (user_id IN (?, ?) OR linked_user_id IN (?, ?))
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, userIdA)
            statement.setObject(2, userIdB)
            statement.setObject(3, userIdA)
            statement.setObject(4, userIdB)
            statement.executeUpdate()
        }
    }

    private companion object {
        private const val UNIQUE_VIOLATION_SQLSTATE = "23505"
    }
}
