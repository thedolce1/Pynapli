package com.pynapli.server.boosts

import com.pynapli.server.contactblocks.ContactBlockSql
import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.contactblocks.viewerTokenIfTargeted
import com.pynapli.server.db.withConnection
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

class JdbcBoostReportRepository(
    private val dataSource: DataSource,
    private val contactBlockTokens: ContactBlockTokens,
) : BoostReportRepository {
    override suspend fun findLatestBoost(userId: UUID): BoostReportRow? =
        dataSource.withConnection { connection ->
            connection.prepareStatement(JdbcBoostReportSql.FIND_LATEST_BOOST).use { statement ->
                statement.setObject(1, userId)
                statement.executeQuery().use { rs -> if (rs.next()) rs.toBoostReportRow() else null }
            }
        }

    override suspend fun findBoost(
        userId: UUID,
        activationId: UUID,
    ): BoostReportRow? =
        dataSource.withConnection { connection ->
            connection.prepareStatement(JdbcBoostReportSql.FIND_OWN_BOOST).use { statement ->
                statement.setObject(1, activationId)
                statement.setObject(2, userId)
                statement.executeQuery().use { rs -> if (rs.next()) rs.toBoostReportRow() else null }
            }
        }

    override suspend fun countResults(
        boosterId: UUID,
        startsAt: Instant,
        endsAt: Instant,
    ): BoostResultCounts =
        dataSource.withConnection { connection ->
            val viewerToken = connection.viewerTokenIfTargeted(contactBlockTokens, boosterId)
            connection.prepareStatement(JdbcBoostReportSql.COUNT_BOOST_RESULTS).use { statement ->
                statement.setObject(1, boosterId)
                statement.setTimestamp(2, Timestamp.from(startsAt))
                statement.setTimestamp(3, Timestamp.from(endsAt))
                statement.setString(4, viewerToken) // hidden-from rule, activity events
                statement.setString(5, viewerToken) // hidden-from rule, first messages
                statement.executeQuery().use { rs ->
                    rs.next()
                    BoostResultCounts(
                        profileViews = rs.getInt("profile_views"),
                        sparks = rs.getInt("sparks"),
                        likes = rs.getInt("likes"),
                        newConversations = rs.getInt("new_conversations"),
                    )
                }
            }
        }

    override suspend fun freezeReport(
        activationId: UUID,
        counts: BoostResultCounts,
        now: Instant,
    ): BoostResultCounts =
        dataSource.withConnection { connection ->
            connection.prepareStatement(JdbcBoostReportSql.FREEZE_REPORT).use { statement ->
                statement.setTimestamp(1, Timestamp.from(now))
                statement.setInt(2, counts.profileViews)
                statement.setInt(3, counts.sparks)
                statement.setInt(4, counts.likes)
                statement.setInt(5, counts.newConversations)
                statement.setObject(6, activationId)
                statement.executeUpdate()
            }
            // A concurrent first read may have frozen it first: the stored report wins.
            connection.prepareStatement(JdbcBoostReportSql.READ_FROZEN_REPORT).use { statement ->
                statement.setObject(1, activationId)
                statement.executeQuery().use { rs ->
                    if (rs.next()) rs.frozenCountsOrNull() ?: counts else counts
                }
            }
        }

    override suspend fun markReportSeen(
        userId: UUID,
        activationId: UUID,
        now: Instant,
    ): Boolean =
        dataSource.withConnection { connection ->
            connection.prepareStatement(JdbcBoostReportSql.MARK_REPORT_SEEN).use { statement ->
                statement.setTimestamp(1, Timestamp.from(now))
                statement.setObject(2, activationId)
                statement.setObject(3, userId)
                statement.executeUpdate() > 0
            }
        }

    private fun ResultSet.toBoostReportRow(): BoostReportRow =
        BoostReportRow(
            activationId = getObject("id", UUID::class.java),
            userId = getObject("user_id", UUID::class.java),
            startsAt = getTimestamp("starts_at").toInstant(),
            endsAt = getTimestamp("ends_at").toInstant(),
            frozenCounts = frozenCountsOrNull(),
            reportSeenAt = getTimestamp("report_seen_at")?.toInstant(),
        )

    private fun ResultSet.frozenCountsOrNull(): BoostResultCounts? {
        if (getTimestamp("report_frozen_at") == null) return null
        return BoostResultCounts(
            profileViews = getInt("report_profile_views"),
            sparks = getInt("report_sparks"),
            likes = getInt("report_likes"),
            newConversations = getInt("report_new_conversations"),
        )
    }
}

internal object JdbcBoostReportSql {
    private const val BOOST_COLUMNS =
        "id, user_id, starts_at, ends_at, report_frozen_at, report_profile_views, report_sparks, " +
            "report_likes, report_new_conversations, report_seen_at"

    // Canceled rows are the duplicates V101 cleaned up: never a Boost the person saw.
    val FIND_LATEST_BOOST =
        """
        SELECT $BOOST_COLUMNS
        FROM boost_activations
        WHERE user_id = ?
          AND status <> 'canceled'
        ORDER BY starts_at DESC, id DESC
        LIMIT 1
        """.trimIndent()

    val FIND_OWN_BOOST =
        """
        SELECT $BOOST_COLUMNS
        FROM boost_activations
        WHERE id = ?
          AND user_id = ?
          AND status <> 'canceled'
        """.trimIndent()

    val FREEZE_REPORT =
        """
        UPDATE boost_activations
        SET report_frozen_at = ?,
            report_profile_views = ?,
            report_sparks = ?,
            report_likes = ?,
            report_new_conversations = ?,
            updated_at = now()
        WHERE id = ?
          AND report_frozen_at IS NULL
        """.trimIndent()

    val READ_FROZEN_REPORT =
        """
        SELECT report_frozen_at, report_profile_views, report_sparks, report_likes, report_new_conversations
        FROM boost_activations
        WHERE id = ?
        """.trimIndent()

    val MARK_REPORT_SEEN =
        """
        UPDATE boost_activations
        SET report_seen_at = COALESCE(report_seen_at, ?),
            updated_at = now()
        WHERE id = ?
          AND user_id = ?
        """.trimIndent()

    // Who reached the booster during the window, as distinct people. The actor rules are the Activity
    // summary's (JdbcActivitySummarySql): active, visible, not quarantined/terminated, no block either
    // way, not hiding from the booster. Views also need Viewed Me's reciprocity: the booster shows in
    // Viewed lists, the viewer is not incognito and shows in Viewed lists. Viewed Me's 7-day cutoff
    // is not applied: it is anchored to the time of reading, and the Boost window already bounds the
    // views, so a first read (the freeze) more than a week after the Boost still counts them.
    // Views and Sparks are one aggregated row per person whose occurred_at
    // moves on each repeat, so a row counts when its first, last-counted or latest time is in the
    // window (a lower bound: someone who viewed in the window and again since may be missed, which
    // is why the report is frozen when the Boost ends). A new conversation is a direct conversation
    // whose first user message was the other person's, sent in the window and not held or removed.
    // Binds: booster id, window start, window end, the booster's contact-block token (twice).
    val COUNT_BOOST_RESULTS =
        """
        WITH win AS (
            SELECT ?::uuid AS booster_id,
                   ?::timestamptz AS starts_at,
                   ?::timestamptz AS ends_at
        ),
        inbound_events AS (
            SELECT ae.event_type,
                   ae.actor_user_id
            FROM win
            JOIN activity_events ae
              ON ae.recipient_user_id = win.booster_id
            JOIN users actor
              ON actor.id = ae.actor_user_id
             AND actor.status = 'active'
             AND actor.deleted_at IS NULL
            JOIN profiles actor_profile
              ON actor_profile.user_id = actor.id
             AND actor_profile.visibility_status = 'visible'
            JOIN discovery_settings actor_settings
              ON actor_settings.user_id = actor.id
            JOIN discovery_settings recipient_settings
              ON recipient_settings.user_id = ae.recipient_user_id
            LEFT JOIN account_risk_states actor_risk
              ON actor_risk.user_id = actor.id
            WHERE ae.actor_user_id <> win.booster_id
              AND ae.event_type IN ('profile_view', 'flirt', 'swipe_like', 'pineapple_like', 'intro_note')
              AND ae.visibility_status = 'visible'
              AND ae.deleted_at IS NULL
              AND COALESCE(actor_risk.tier, 'clean') NOT IN ('quarantine', 'terminate')
              AND ${ContactBlockSql.actNotHiddenFromViewer("ae.actor_user_id", "ae.first_occurred_at")}
              AND NOT EXISTS (
                  SELECT 1
                  FROM user_blocks block
                  WHERE (block.blocker_user_id = win.booster_id AND block.blocked_user_id = ae.actor_user_id)
                     OR (block.blocker_user_id = ae.actor_user_id AND block.blocked_user_id = win.booster_id)
              )
              AND (
                  ae.event_type <> 'profile_view'
                  OR (
                      recipient_settings.show_in_viewed_lists = true
                      AND actor_settings.incognito = false
                      AND actor_settings.show_in_viewed_lists = true
                  )
              )
              AND (
                  ae.first_occurred_at BETWEEN win.starts_at AND win.ends_at
                  OR ae.last_counted_at BETWEEN win.starts_at AND win.ends_at
                  OR ae.occurred_at BETWEEN win.starts_at AND win.ends_at
              )
        ),
        first_inbound AS (
            SELECT first_message.sender_user_id
            FROM win
            JOIN direct_conversations dc
              ON dc.user_a_id = win.booster_id
              OR dc.user_b_id = win.booster_id
            JOIN LATERAL (
                SELECT m.sender_user_id,
                       m.created_at,
                       m.moderation_status,
                       m.deleted_at
                FROM messages m
                WHERE m.conversation_id = dc.conversation_id
                  AND m.message_type = 'user'
                ORDER BY m.created_at ASC, m.id ASC
                LIMIT 1
            ) first_message ON true
            JOIN users sender
              ON sender.id = first_message.sender_user_id
             AND sender.status = 'active'
             AND sender.deleted_at IS NULL
            JOIN profiles sender_profile
              ON sender_profile.user_id = sender.id
             AND sender_profile.visibility_status = 'visible'
            LEFT JOIN account_risk_states sender_risk
              ON sender_risk.user_id = sender.id
            WHERE first_message.sender_user_id <> win.booster_id
              AND first_message.created_at BETWEEN win.starts_at AND win.ends_at
              AND first_message.moderation_status = 'visible'
              AND first_message.deleted_at IS NULL
              AND COALESCE(sender_risk.tier, 'clean') NOT IN ('quarantine', 'terminate')
              AND ${ContactBlockSql.actNotHiddenFromViewer("first_message.sender_user_id", "first_message.created_at")}
              AND NOT EXISTS (
                  SELECT 1
                  FROM user_blocks block
                  WHERE (block.blocker_user_id = win.booster_id AND block.blocked_user_id = first_message.sender_user_id)
                     OR (block.blocker_user_id = first_message.sender_user_id AND block.blocked_user_id = win.booster_id)
              )
        )
        SELECT
            (SELECT COUNT(DISTINCT actor_user_id) FROM inbound_events WHERE event_type = 'profile_view')::integer AS profile_views,
            (SELECT COUNT(DISTINCT actor_user_id) FROM inbound_events WHERE event_type = 'flirt')::integer AS sparks,
            (
                SELECT COUNT(DISTINCT actor_user_id)
                FROM inbound_events
                WHERE event_type IN ('swipe_like', 'pineapple_like', 'intro_note')
            )::integer AS likes,
            (SELECT COUNT(DISTINCT sender_user_id) FROM first_inbound)::integer AS new_conversations
        """.trimIndent()
}
