package com.pynapli.server.messaging

import com.pynapli.server.contactblocks.ContactBlockSql
import com.pynapli.server.contactblocks.ContactBlockTokens
import java.sql.Connection
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

internal fun Connection.deleteOwnVisibleMessage(
    userId: UUID,
    messageId: UUID,
): MessageRecord? =
    prepareStatement(
        """
        UPDATE messages
        SET deleted_at = now()
        WHERE id = ?
          AND sender_user_id = ?
          AND deleted_at IS NULL
          AND moderation_status = 'visible'
          AND EXISTS (
              SELECT 1
              FROM conversation_participants cp
              WHERE cp.conversation_id = messages.conversation_id
                AND cp.user_id = ?
                AND cp.left_at IS NULL
                AND cp.invitation_status IN ('active', 'invited')
          )
        RETURNING id,
                  conversation_id,
                  sender_user_id,
                  '' AS body,
                  created_at,
                  moderation_status,
                  deleted_at,
                  message_type,
                  media_asset_id,
                  client_idempotency_key
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, messageId)
        statement.setObject(2, userId)
        statement.setObject(3, userId)
        statement.executeQuery().use { rs ->
            if (rs.next()) rs.toMessageRecord(deliveryStatus = MESSAGE_DELIVERY_DELETED) else null
        }
    }

/**
 * MC-1 (M2): soft-deletes the media asset of a photo message its sender just deleted for everyone, so the
 * media cleanup sweep (JdbcMediaCleanupRepository, soft-deleted branch) deletes its storage objects after the
 * soft-delete retention and stamps `storage_purged_at` (the row stays while the message references it).
 * Nothing happens while the asset is still shown somewhere: a live album placement, or another message that
 * still shows it (pre-V171 rows could share an asset). Evidence holds (an open review in
 * `message_review_queue`, an open report on the message or the media) are not checked here: the sweep checks
 * them at purge time, so a reported photo is soft-deleted now and its bytes are kept until the hold ends, then
 * purged. Returns rows updated.
 */
internal fun Connection.softDeleteDeletedMessageMediaAsset(mediaAssetId: UUID): Int =
    prepareStatement(
        """
        UPDATE media_assets a
        SET deleted_at = now(),
            updated_at = now()
        WHERE a.id = ?
          AND a.deleted_at IS NULL
          AND NOT EXISTS (
              SELECT 1 FROM media_album_items i
              WHERE i.media_asset_id = a.id
                AND i.removed_at IS NULL
          )
          AND NOT EXISTS (
              SELECT 1 FROM messages live
              WHERE live.media_asset_id = a.id
                AND live.deleted_at IS NULL
          )
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, mediaAssetId)
        statement.executeUpdate()
    }

/**
 * MC-VO: soft-deletes the asset of a view-once photo [messageId] that every eligible recipient has now opened
 * (the caller checked it, in the claim transaction). It is [softDeleteDeletedMessageMediaAsset] without that
 * function's live-message clause, since the view-once message itself stays live: only another live message
 * (none since V171) or a live album placement keeps the asset. MC-1's purge then deletes the bytes after the
 * soft-delete retention unless an evidence hold (an open review or report on the message) applies. Returns
 * rows updated.
 */
internal fun Connection.softDeleteSpentViewOnceMediaAsset(
    mediaAssetId: UUID,
    messageId: UUID,
): Int =
    prepareStatement(
        """
        UPDATE media_assets a
        SET deleted_at = now(),
            updated_at = now()
        WHERE a.id = ?
          AND a.deleted_at IS NULL
          AND NOT EXISTS (
              SELECT 1 FROM media_album_items i
              WHERE i.media_asset_id = a.id
                AND i.removed_at IS NULL
          )
          AND NOT EXISTS (
              SELECT 1 FROM messages live
              WHERE live.media_asset_id = a.id
                AND live.deleted_at IS NULL
                AND live.id <> ?
          )
          AND EXISTS (SELECT 1 FROM messages vo WHERE vo.id = ? AND vo.media_asset_id = a.id AND vo.view_once)
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, mediaAssetId)
        statement.setObject(2, messageId)
        statement.setObject(3, messageId)
        statement.executeUpdate()
    }

/**
 * MC-VO: the guards on a view-once open, correlated on `m` (a `messages` alias) and the participant `cp` of
 * the viewer: a live, visible view-once photo someone else sent, to an active participant who joined at or
 * before it (RT-1), and not a disappeared legacy message. "Hide from people you know": never a photo the thread
 * read leaves out for this viewer (the sender hides from them), the same rule as the thread. Binds ONE
 * parameter: the viewer's contact token ([ContactBlockSql.NO_VIEWER_TOKEN] when no tokens are wired).
 */
private val VIEW_ONCE_OPEN_GUARDS =
    """
          m.view_once
          AND m.media_asset_id IS NOT NULL
          AND m.deleted_at IS NULL
          AND m.moderation_status = 'visible'
          AND m.sender_user_id <> cp.user_id
          -- LEGACY (MC-VO): drop with expires_at (MESSAGE_EXPIRY_FILTER's rule).
          AND (m.message_type <> 'user' OR m.expires_at IS NULL OR m.expires_at > now())
          AND ${ContactBlockSql.actNotHiddenFromViewer("m.sender_user_id", "m.created_at")}
    """

private const val VIEW_ONCE_VIEWER_JOIN =
    """
        JOIN conversation_participants cp
          ON cp.conversation_id = m.conversation_id
         AND cp.user_id = ?
         AND cp.left_at IS NULL
         AND cp.invitation_status = 'active'
         AND (cp.invited_at IS NULL OR m.created_at >= cp.joined_at)
    """

/** MC-VO: the grace window in which the same viewer may be served the same bytes again (a lost response). */
internal const val VIEW_ONCE_GRACE_SECONDS = 30

/** MC-VO: [userId]'s view-once photo [messageId] as they may open it (see [MessagingRepository.findViewOnceOpenTarget]). */
internal fun Connection.loadViewOnceOpenTarget(
    userId: UUID,
    messageId: UUID,
    viewerContactToken: String = ContactBlockSql.NO_VIEWER_TOKEN,
): ViewOnceOpenTarget? =
    prepareStatement(
        """
        SELECT m.id,
               m.conversation_id,
               m.sender_user_id,
               m.media_asset_id,
               r.revealed_at,
               (r.revealed_at IS NOT NULL AND r.revealed_at > now() - make_interval(secs => $VIEW_ONCE_GRACE_SECONDS))
                   AS within_grace,
               (a.id IS NULL OR a.deleted_at IS NOT NULL OR a.storage_purged_at IS NOT NULL) AS asset_unavailable,
               (a.id IS NULL OR a.storage_purged_at IS NOT NULL) AS asset_purged
        FROM messages m
        $VIEW_ONCE_VIEWER_JOIN
        LEFT JOIN media_assets a ON a.id = m.media_asset_id
        LEFT JOIN message_media_reveals r ON r.message_id = m.id AND r.user_id = cp.user_id
        WHERE m.id = ?
          AND $VIEW_ONCE_OPEN_GUARDS
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userId)
        statement.setObject(2, messageId)
        statement.setString(3, viewerContactToken) // open guards: hidden-from rule
        statement.executeQuery().use { rs ->
            if (!rs.next()) {
                null
            } else {
                ViewOnceOpenTarget(
                    messageId = rs.getObject("id", UUID::class.java),
                    conversationId = rs.getObject("conversation_id", UUID::class.java),
                    senderUserId = rs.getObject("sender_user_id", UUID::class.java),
                    mediaAssetId = rs.getObject("media_asset_id", UUID::class.java),
                    openedAt = rs.getTimestamp("revealed_at")?.toInstant(),
                    withinGrace = rs.getBoolean("within_grace"),
                    assetUnavailable = rs.getBoolean("asset_unavailable"),
                    assetPurged = rs.getBoolean("asset_purged"),
                )
            }
        }
    }

/**
 * MC-VO: records [userId]'s single open of [messageId]. A first open also needs the asset live (not soft-deleted
 * or purged). True when this call wrote the ledger row.
 */
internal fun Connection.insertViewOnceOpen(
    userId: UUID,
    messageId: UUID,
    viewerContactToken: String = ContactBlockSql.NO_VIEWER_TOKEN,
): Boolean =
    prepareStatement(
        """
        INSERT INTO message_media_reveals (message_id, user_id)
        SELECT m.id, cp.user_id
        FROM messages m
        $VIEW_ONCE_VIEWER_JOIN
        WHERE m.id = ?
          AND $VIEW_ONCE_OPEN_GUARDS
          AND EXISTS (
              SELECT 1 FROM media_assets a
              WHERE a.id = m.media_asset_id
                AND a.deleted_at IS NULL
                AND a.storage_purged_at IS NULL
          )
        ON CONFLICT (message_id, user_id) DO NOTHING
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userId)
        statement.setObject(2, messageId)
        statement.setString(3, viewerContactToken) // open guards: hidden-from rule
        statement.executeUpdate() == 1
    }

/** MC-VO: whether [userId]'s existing open of [messageId] is inside the grace window; null when they have none. */
internal fun Connection.viewOnceOpenWithinGrace(
    userId: UUID,
    messageId: UUID,
): Boolean? =
    prepareStatement(
        """
        SELECT revealed_at > now() - make_interval(secs => $VIEW_ONCE_GRACE_SECONDS) AS within_grace
        FROM message_media_reveals
        WHERE message_id = ? AND user_id = ?
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, messageId)
        statement.setObject(2, userId)
        statement.executeQuery().use { rs -> if (rs.next()) rs.getBoolean("within_grace") else null }
    }

/**
 * MC-VO: the view-once photo [messageId]'s asset when it is spent, else null. Spent = at least one recipient
 * opened it and no eligible recipient is outstanding. Eligible = [VIEW_ONCE_ALL_OPENED]'s rule (an active
 * participant other than the sender who joined at or before it), minus anyone the sender hides from ("Hide from
 * people you know", the thread read's rule: an active bound row, or a tombstone released after the photo), since
 * the thread never shows them the photo. The hidden-from part needs each participant's keyed target token, so it
 * runs here in Kotlin and not in the bind-free SQL fragment; without [tokens] (a caller with none wired) it is
 * [VIEW_ONCE_ALL_OPENED]'s rule alone.
 */
internal fun Connection.spentViewOnceAssetId(
    messageId: UUID,
    tokens: ContactBlockTokens?,
): UUID? {
    val photo = loadViewOnceSpendFacts(messageId) ?: return null
    if (!photo.anyOpen) return null
    val stillOutstanding =
        photo.outstanding.any { recipient -> tokens == null || !senderHidesFrom(photo.senderUserId, recipient, photo.createdAt, tokens) }
    return if (stillOutstanding) null else photo.mediaAssetId
}

/**
 * MC-VO: soft-deletes the asset of every live view-once photo in [conversationId] that is now spent. Run when
 * eligibility shrinks without an open (a participant leaves: the thread's Leave, or the unmatch transaction making
 * one of the pair leave), in that transaction and under its [lockConversationRow], so a photo whose last
 * outstanding recipient walked out is never left "Opened" with its bytes kept. DataRetentionService's sweep runs
 * the same check for every other shrink (the sender later hiding from the last one outstanding), but checks each
 * candidate before taking the lock and locks only to re-check and spend the ones that came out spent.
 * Returns assets soft-deleted.
 */
internal fun Connection.softDeleteSpentViewOnceAssetsIn(
    conversationId: UUID,
    tokens: ContactBlockTokens?,
): Int = openedLiveViewOncePhotosIn(conversationId).sumOf { messageId -> softDeleteViewOnceAssetIfSpent(messageId, tokens) }

/** MC-VO: the live view-once photos in [conversationId] with a live asset that someone has opened (spend candidates). */
internal fun Connection.openedLiveViewOncePhotosIn(conversationId: UUID): List<UUID> =
    prepareStatement(
        """
        SELECT m.id
        FROM messages m
        JOIN media_assets a ON a.id = m.media_asset_id
        WHERE m.conversation_id = ?
          AND m.view_once
          AND m.deleted_at IS NULL
          AND a.deleted_at IS NULL
          AND EXISTS (SELECT 1 FROM message_media_reveals r WHERE r.message_id = m.id)
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, conversationId)
        statement.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getObject(1, UUID::class.java)) } }
    }

/**
 * MC-VO: soft-deletes view-once photo [messageId]'s asset when it is spent ([spentViewOnceAssetId]); 0 when not.
 * Callers hold [lockConversationRow] for its conversation, so the check and the delete can't race an open's claim.
 */
internal fun Connection.softDeleteViewOnceAssetIfSpent(
    messageId: UUID,
    tokens: ContactBlockTokens?,
): Int = spentViewOnceAssetId(messageId, tokens)?.let { softDeleteSpentViewOnceMediaAsset(it, messageId) } ?: 0

private class ViewOnceSpendFacts(
    val senderUserId: UUID,
    val createdAt: Timestamp,
    val mediaAssetId: UUID,
    val anyOpen: Boolean,
    // Eligible by the SQL rule and not opened yet.
    val outstanding: List<UUID>,
)

private fun Connection.loadViewOnceSpendFacts(messageId: UUID): ViewOnceSpendFacts? =
    prepareStatement(
        """
        SELECT m.sender_user_id,
               m.created_at,
               m.media_asset_id,
               EXISTS (SELECT 1 FROM message_media_reveals r WHERE r.message_id = m.id) AS any_open,
               cp.user_id AS outstanding_user_id
        FROM messages m
        LEFT JOIN conversation_participants cp
          ON cp.conversation_id = m.conversation_id
         AND cp.user_id <> m.sender_user_id
         AND cp.left_at IS NULL
         AND cp.invitation_status = 'active'
         AND (cp.invited_at IS NULL OR m.created_at >= cp.joined_at)
         AND NOT EXISTS (
             SELECT 1 FROM message_media_reveals r2
             WHERE r2.message_id = m.id AND r2.user_id = cp.user_id
         )
        WHERE m.id = ?
          AND m.view_once
          AND m.media_asset_id IS NOT NULL
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, messageId)
        statement.executeQuery().use { rs ->
            var facts: ViewOnceSpendFacts? = null
            val outstanding = mutableListOf<UUID>()
            while (rs.next()) {
                if (facts == null) {
                    facts =
                        ViewOnceSpendFacts(
                            senderUserId = rs.getObject("sender_user_id", UUID::class.java),
                            createdAt = rs.getTimestamp("created_at"),
                            mediaAssetId = rs.getObject("media_asset_id", UUID::class.java),
                            anyOpen = rs.getBoolean("any_open"),
                            outstanding = outstanding,
                        )
                }
                rs.getObject("outstanding_user_id", UUID::class.java)?.let(outstanding::add)
            }
            facts
        }
    }

/** The thread read's hidden-from rule ([ContactBlockSql.actNotHiddenFromViewer]), negated, for one recipient. */
private fun Connection.senderHidesFrom(
    senderUserId: UUID,
    recipientUserId: UUID,
    sentAt: Timestamp,
    tokens: ContactBlockTokens,
): Boolean =
    prepareStatement(
        """
        SELECT EXISTS (
            SELECT 1 FROM contact_blocks cb
            WHERE cb.target_token = ?
              AND cb.blocker_user_id = ?
              AND (cb.released_at IS NULL OR ? < cb.released_at)
        )
        """.trimIndent(),
    ).use { statement ->
        statement.setString(1, tokens.targetToken(recipientUserId))
        statement.setObject(2, senderUserId)
        statement.setTimestamp(3, sentAt)
        statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }

/**
 * Records [userId]'s reveal of a media message, but only when the message carries media and the
 * viewer is an active participant (the INSERT...SELECT no-ops otherwise). Idempotent. MC-VO: never a
 * view-once photo (its only way in is the open route, which serves bytes once).
 */
internal fun Connection.insertMessageMediaReveal(
    userId: UUID,
    messageId: UUID,
) {
    prepareStatement(
        """
        INSERT INTO message_media_reveals (message_id, user_id)
        SELECT m.id, ?
        FROM messages m
        JOIN conversation_participants cp
          ON cp.conversation_id = m.conversation_id
         AND cp.user_id = ?
         AND cp.left_at IS NULL
         AND cp.invitation_status = 'active'
         -- RT-1 (D2): never a photo from before the viewer joined (viewerHistoryWindowSql's rule).
         AND (cp.invited_at IS NULL OR m.created_at >= cp.joined_at)
        WHERE m.id = ?
          AND m.media_asset_id IS NOT NULL
          AND m.deleted_at IS NULL
          AND NOT m.view_once
          -- SEC-7 review: no reveal of a disappeared photo (MESSAGE_EXPIRY_FILTER's rule).
          -- LEGACY (MC-VO): drop with expires_at.
          AND (m.message_type <> 'user' OR m.expires_at IS NULL OR m.expires_at > now())
        ON CONFLICT (message_id, user_id) DO NOTHING
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userId)
        statement.setObject(2, userId)
        statement.setObject(3, messageId)
        statement.executeUpdate()
    }
}

internal fun Connection.countRecentMessagesByFingerprint(
    userId: UUID,
    bodyFingerprint: String,
    since: Instant,
): Int =
    prepareStatement(
        """
        SELECT COUNT(*) AS duplicate_count
        FROM messages
        WHERE sender_user_id = ?
          AND body_fingerprint = ?
          AND created_at >= ?
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userId)
        statement.setString(2, bodyFingerprint)
        statement.setTimestamp(3, Timestamp.from(since))
        statement.executeQuery().use { rs ->
            rs.next()
            rs.getInt("duplicate_count")
        }
    }

internal fun Connection.hasSentMessageInConversation(
    userId: UUID,
    conversationId: UUID,
): Boolean =
    prepareStatement(
        """
        SELECT EXISTS (
            SELECT 1
            FROM messages m
            JOIN conversation_participants cp
              ON cp.conversation_id = m.conversation_id
             AND cp.user_id = ?
             AND cp.left_at IS NULL
             AND cp.invitation_status = 'active'
            WHERE m.conversation_id = ?
              AND m.sender_user_id = ?
              AND m.message_type = 'user'
              AND m.moderation_status = 'visible'
        )
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, userId)
        statement.setObject(2, conversationId)
        statement.setObject(3, userId)
        statement.executeQuery().use { rs ->
            rs.next()
            rs.getBoolean(1)
        }
    }
