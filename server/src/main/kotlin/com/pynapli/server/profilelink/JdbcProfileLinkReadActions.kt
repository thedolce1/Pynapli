package com.pynapli.server.profilelink

import com.pynapli.server.db.withConnection
import com.pynapli.shared.network.dto.ProfileLinkDirection
import com.pynapli.shared.profile.ProfileTaxonomies
import java.sql.Connection
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

internal class JdbcProfileLinkReadActions(
    private val dataSource: DataSource,
) {
    suspend fun recentUnlinkTimes(
        userId: UUID,
        since: Instant,
    ): List<Instant> = recentUnlinkTimesImpl(dataSource, userId, since)

    suspend fun linkReadiness(userId: UUID): ProfileLinkReadiness = linkReadinessImpl(dataSource, userId)

    suspend fun accountsShareDevice(
        userIdA: UUID,
        userIdB: UUID,
    ): Boolean = accountsShareDeviceImpl(dataSource, userIdA, userIdB)

    suspend fun distinctPartnersActivatedSince(
        userId: UUID,
        since: Instant,
    ): Int = distinctPartnersActivatedSinceImpl(dataSource, userId, since)

    suspend fun getSummary(viewerUserId: UUID): ProfileLinksSummaryRecord =
        dataSource.withConnection { connection ->
            ProfileLinksSummaryRecord(
                current =
                    connection
                        .queryProfileLinks(viewerUserId, JdbcProfileLinkQueryKind.Current)
                        .firstOrNull(),
                incomingInvites =
                    connection.queryProfileLinks(viewerUserId, JdbcProfileLinkQueryKind.Incoming),
                outgoingInvites =
                    connection.queryProfileLinks(viewerUserId, JdbcProfileLinkQueryKind.Outgoing),
            )
        }

    suspend fun isLinkableUser(userId: UUID): Boolean =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT EXISTS (
                        SELECT 1
                        FROM users u
                        JOIN profiles p ON p.user_id = u.id
                        JOIN discovery_settings ds ON ds.user_id = u.id
                        WHERE u.id = ?
                          AND u.status = 'active'
                          AND u.deleted_at IS NULL
                          AND p.visibility_status = 'visible'
                          AND ds.incognito = false
                    )
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, userId)
                    statement.executeQuery().use { rs ->
                        rs.next()
                        rs.getBoolean(1)
                    }
                }
        }

    suspend fun hasActiveLink(userId: UUID): Boolean =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT EXISTS (
                        SELECT 1
                        FROM user_profile_links
                        WHERE status = 'active'
                          AND unlinked_at IS NULL
                          AND (user_id = ? OR linked_user_id = ?)
                    )
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, userId)
                    statement.setObject(2, userId)
                    statement.executeQuery().use { rs ->
                        rs.next()
                        rs.getBoolean(1)
                    }
                }
        }

    suspend fun getPendingInvitationForRecipient(
        recipientUserId: UUID,
        linkId: UUID,
    ): PendingProfileLinkInvitationRecord? =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT id, user_id, linked_user_id
                    FROM user_profile_links
                    WHERE id = ?
                      AND linked_user_id = ?
                      AND status = 'pending'
                      AND unlinked_at IS NULL
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, linkId)
                    statement.setObject(2, recipientUserId)
                    statement.executeQuery().use { rs ->
                        if (!rs.next()) null else rs.toJdbcPendingInvitationRecord()
                    }
                }
        }

    suspend fun findPendingBetween(
        userIdA: UUID,
        userIdB: UUID,
    ): PendingProfileLinkInvitationRecord? =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT id, user_id, linked_user_id
                    FROM user_profile_links
                    WHERE status = 'pending'
                      AND unlinked_at IS NULL
                      AND (
                          (user_id = ? AND linked_user_id = ?)
                          OR (user_id = ? AND linked_user_id = ?)
                      )
                    ORDER BY created_at DESC, id ASC
                    LIMIT 1
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, userIdA)
                    statement.setObject(2, userIdB)
                    statement.setObject(3, userIdB)
                    statement.setObject(4, userIdA)
                    statement.executeQuery().use { rs ->
                        if (!rs.next()) null else rs.toJdbcPendingInvitationRecord()
                    }
                }
        }

    suspend fun hasRecentDeclinedInvite(
        requesterUserId: UUID,
        targetUserId: UUID,
        since: Instant,
    ): Boolean =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT EXISTS (
                        SELECT 1
                        FROM user_profile_links
                        WHERE user_id = ?
                          AND linked_user_id = ?
                          AND status = 'declined'
                          -- RT-3 review: only the target's own decline; a system decline (an accept
                          -- refused for an inviter-side cause, deletion, a link made elsewhere) has none.
                          AND declined_by_user_id = linked_user_id
                          AND updated_at >= ?
                    )
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, requesterUserId)
                    statement.setObject(2, targetUserId)
                    statement.setTimestamp(3, Timestamp.from(since))
                    statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
                }
        }

    suspend fun findRecentUnlinkForEitherUser(
        userIdA: UUID,
        userIdB: UUID,
        since: Instant,
    ): ProfileLinkCooldownRecord? =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT user_id,
                           linked_user_id,
                           unlinked_at
                    FROM user_profile_links
                    WHERE status = 'unlinked'
                      AND unlinked_at IS NOT NULL
                      -- RT-3 (R4): only a link that was actually active is an unlink. A pending invite
                      -- that ended (legacy deletion rows) never puts anyone in a cooldown.
                      AND accepted_at IS NOT NULL
                      AND unlinked_at >= ?
                      AND (
                          user_id IN (?, ?)
                          OR linked_user_id IN (?, ?)
                      )
                    ORDER BY unlinked_at DESC, id ASC
                    LIMIT 1
                    """.trimIndent(),
                ).use { statement ->
                    statement.setTimestamp(1, Timestamp.from(since))
                    statement.setObject(2, userIdA)
                    statement.setObject(3, userIdB)
                    statement.setObject(4, userIdA)
                    statement.setObject(5, userIdB)
                    statement.executeQuery().use { rs ->
                        if (!rs.next()) null else rs.toJdbcProfileLinkCooldownRecord()
                    }
                }
        }
}

/** RT-3 (C1): declared gender keys, generated from the shared taxonomy (SQL literals, no binds). */
private val LINK_GENDER_KEYS_SQL: String = ProfileTaxonomies.genderKeys.joinToString { "'$it'" }

internal suspend fun recentUnlinkTimesImpl(
    dataSource: DataSource,
    userId: UUID,
    since: Instant,
): List<Instant> =
    dataSource.withConnection { connection ->
        connection
            .prepareStatement(
                """
                SELECT unlinked_at
                FROM profile_link_unlinks
                WHERE user_id = ?
                  AND unlinked_at >= ?
                ORDER BY unlinked_at DESC
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, userId)
                statement.setTimestamp(2, Timestamp.from(since))
                statement.executeQuery().use { rs ->
                    buildList { while (rs.next()) add(rs.getTimestamp(1).toInstant()) }
                }
            }
    }

internal suspend fun linkReadinessImpl(
    dataSource: DataSource,
    userId: UUID,
): ProfileLinkReadiness =
    dataSource.withConnection { connection ->
        connection
            .prepareStatement(
                """
                SELECT COALESCE(u.status = 'active' AND u.deleted_at IS NULL, false) AS active,
                       EXISTS (
                           SELECT 1
                           FROM media_albums ma
                           JOIN media_album_items mai
                             ON mai.album_id = ma.id
                            AND mai.removed_at IS NULL
                           JOIN media_assets m
                             ON m.id = mai.media_asset_id
                            AND m.owner_user_id = ma.owner_user_id
                            AND m.deleted_at IS NULL
                           WHERE ma.owner_user_id = me.id
                             AND ma.kind = 'profile'
                             AND ma.visibility_status = 'visible'
                             AND ma.deleted_at IS NULL
                             AND m.media_type = 'image'
                             AND m.processing_status = 'ready'
                             AND m.moderation_status = 'approved'
                             AND m.intended_album_kind = 'profile'
                       ) AS has_photo,
                       COALESCE(p.gender IN ($LINK_GENDER_KEYS_SQL), false) AS has_gender
                FROM (SELECT ?::uuid AS id) me
                LEFT JOIN users u ON u.id = me.id
                LEFT JOIN profiles p ON p.user_id = me.id
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, userId)
                statement.executeQuery().use { rs ->
                    rs.next()
                    ProfileLinkReadiness(
                        active = rs.getBoolean("active"),
                        hasApprovedPhoto = rs.getBoolean("has_photo"),
                        hasGender = rs.getBoolean("has_gender"),
                    )
                }
            }
    }

internal suspend fun accountsShareDeviceImpl(
    dataSource: DataSource,
    userIdA: UUID,
    userIdB: UUID,
): Boolean = dataSource.withConnection { connection -> connection.accountsShareDevice(userIdA, userIdB) }

/**
 * Whether the two accounts share a device: a signup device hash or a session device id. Never returns or
 * logs the device value. On an open connection, so a caller inside a transaction (RT-4 report scoring,
 * JdbcRiskRepository) reuses it without a second pooled connection.
 */
internal fun Connection.accountsShareDevice(
    userIdA: UUID,
    userIdB: UUID,
): Boolean =
    prepareStatement(
        """
        SELECT EXISTS (
            SELECT 1
            FROM account_device_links d1
            JOIN account_device_links d2 ON d2.device_hash = d1.device_hash
            WHERE d1.user_id = ?
              AND d2.user_id = ?
        ) OR EXISTS (
            SELECT 1
            FROM user_sessions s1
            JOIN user_sessions s2 ON s2.device_id = s1.device_id
            WHERE s1.user_id = ?
              AND s2.user_id = ?
              AND s1.device_id IS NOT NULL
              AND btrim(s1.device_id) <> ''
        )
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userIdA)
        statement.setObject(2, userIdB)
        statement.setObject(3, userIdA)
        statement.setObject(4, userIdB)
        statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }

/**
 * RT-3 (C4), survivor-safe: account deletion wipes `profile_link_history` for both sides, so this counts
 * from `profile_link_unlinks` (which keeps the survivor's rows, the deleted partner's id cleared): the
 * distinct known partners of links that ended at or after [since], plus each row whose partner was
 * deleted (a distinct partner each: the id is gone, so throwaways can't be told apart, and a deleted
 * account can't relink), plus the current active partner when not already counted.
 */
internal suspend fun distinctPartnersActivatedSinceImpl(
    dataSource: DataSource,
    userId: UUID,
    since: Instant,
): Int = dataSource.withConnection { connection -> connection.distinctPartnersSince(userId, since) }

/** The query behind [distinctPartnersActivatedSinceImpl], on an open connection (admin link review reuses it). */
internal fun Connection.distinctPartnersSince(
    userId: UUID,
    since: Instant,
): Int =
    prepareStatement(
        """
        SELECT (
            SELECT count(*)
            FROM (
                SELECT linked_user_id AS partner_id
                FROM profile_link_unlinks
                WHERE user_id = ?
                  AND unlinked_at >= ?
                  AND linked_user_id IS NOT NULL
                UNION
                SELECT CASE WHEN user_id = ? THEN linked_user_id ELSE user_id END
                FROM user_profile_links
                WHERE (user_id = ? OR linked_user_id = ?)
                  AND status = 'active'
                  AND unlinked_at IS NULL
            ) known
        ) + (
            SELECT count(*)
            FROM profile_link_unlinks
            WHERE user_id = ?
              AND unlinked_at >= ?
              AND linked_user_id IS NULL
        )
        """.trimIndent(),
    ).use { statement ->
        val sinceTs = Timestamp.from(since)
        statement.setObject(1, userId)
        statement.setTimestamp(2, sinceTs)
        statement.setObject(3, userId)
        statement.setObject(4, userId)
        statement.setObject(5, userId)
        statement.setObject(6, userId)
        statement.setTimestamp(7, sinceTs)
        statement.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
    }

internal fun Connection.queryProfileLinks(
    viewerUserId: UUID,
    kind: JdbcProfileLinkQueryKind,
): List<ProfileLinkRecord> {
    val (whereClause, direction) =
        when (kind) {
            JdbcProfileLinkQueryKind.Current ->
                "upl.user_id = ? AND upl.status = 'active' AND upl.unlinked_at IS NULL" to
                    ProfileLinkDirection.CURRENT
            JdbcProfileLinkQueryKind.Incoming ->
                "upl.linked_user_id = ? AND upl.status = 'pending' AND upl.unlinked_at IS NULL" to
                    ProfileLinkDirection.INCOMING
            JdbcProfileLinkQueryKind.Outgoing ->
                "upl.user_id = ? AND upl.status = 'pending' AND upl.unlinked_at IS NULL" to
                    ProfileLinkDirection.OUTGOING
        }
    val otherUserExpression =
        when (kind) {
            JdbcProfileLinkQueryKind.Incoming -> "upl.user_id"
            JdbcProfileLinkQueryKind.Current,
            JdbcProfileLinkQueryKind.Outgoing,
            -> "upl.linked_user_id"
        }

    return prepareStatement(
        """
        SELECT upl.id,
               $otherUserExpression AS other_user_id,
               p.display_name AS other_display_name,
               profile_photo.media_asset_id AS other_photo_media_asset_id,
               upl.status,
               upl.created_at,
               upl.accepted_at,
               upl.unlinked_at
        FROM user_profile_links upl
        JOIN users other_user
          ON other_user.id = $otherUserExpression
        LEFT JOIN profiles p
          ON p.user_id = other_user.id
        LEFT JOIN LATERAL (
            SELECT mai.media_asset_id
            FROM media_albums ma
            JOIN media_album_items mai
              ON mai.album_id = ma.id
             AND mai.removed_at IS NULL
            JOIN media_assets m
              ON m.id = mai.media_asset_id
             AND m.owner_user_id = ma.owner_user_id
             AND m.deleted_at IS NULL
            WHERE ma.owner_user_id = other_user.id
              AND ma.kind = 'profile'
              AND ma.visibility_status = 'visible'
              AND ma.deleted_at IS NULL
              AND m.media_type = 'image'
              AND m.processing_status = 'ready'
              AND m.moderation_status = 'approved'
              AND m.intended_album_kind = 'profile'
            ORDER BY mai.sort_order ASC, mai.added_at DESC, m.id ASC
            LIMIT 1
        ) profile_photo ON true
        WHERE $whereClause
        ORDER BY upl.created_at DESC, upl.id ASC
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, viewerUserId)
        statement.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    add(rs.toJdbcProfileLinkRecord(direction))
                }
            }
        }
    }
}

internal enum class JdbcProfileLinkQueryKind {
    Current,
    Incoming,
    Outgoing,
}
