package com.pynapli.server.messaging

// LEGACY (MC-VO): drop with expires_at. Timers ended in V195 (nothing new is stamped); this keeps the promise
// of rows already stamped until the drain migration (MESSAGING_SPEC "View-Once Photos", legacy drain).

/**
 * Hides expired `user` messages from delivery while leaving the rows intact for moderation/legal
 * retention (MESSAGING_SPEC). SEC-7 (#11): the expiry is stamped on the message when it is sent
 * (`expires_at`, V190), so nothing that happens later (the setter leaving, an unmatch, a timer turned
 * off) brings a disappeared message back. No bind params. System messages never expire from view, so
 * the timer-change history stays legible.
 */
internal const val MESSAGE_EXPIRY_FILTER =
    "(message_type <> 'user' OR expires_at IS NULL OR expires_at > now())"

/**
 * MC-VO: every eligible recipient of the `messages` row has opened its view-once photo. Eligible = an active
 * participant other than the sender who could read it (RT-1: joined at or before it). At least one open is
 * required, so a photo whose only recipient left never reads as "Opened". No bind params; the query must
 * name the table `messages` (no alias). It can't leave out the members the sender hides from ("Hide from people
 * you know" matches keyed tokens), so the spend ([spentViewOnceAssetId]) and the sender's thread read
 * ([spentOwnViewOncePhotoIds]) re-check in Kotlin whatever this still reads as outstanding.
 */
internal const val VIEW_ONCE_ALL_OPENED =
    """(
        EXISTS (SELECT 1 FROM message_media_reveals vo_any WHERE vo_any.message_id = messages.id)
        AND NOT EXISTS (
            SELECT 1 FROM conversation_participants vo_cp
            WHERE vo_cp.conversation_id = messages.conversation_id
              AND vo_cp.user_id <> messages.sender_user_id
              AND vo_cp.left_at IS NULL
              AND vo_cp.invitation_status = 'active'
              AND (vo_cp.invited_at IS NULL OR messages.created_at >= vo_cp.joined_at)
              AND NOT EXISTS (
                  SELECT 1 FROM message_media_reveals vo_r
                  WHERE vo_r.message_id = messages.id AND vo_r.user_id = vo_cp.user_id
              )
        )
    )"""

/**
 * SELECT columns for per-recipient media reveal. Correlated subqueries avoid `media_assets` vs
 * `messages` column-name clashes. The single bind param is the viewer; sender-sees-own is applied
 * in the DTO mapper. Place after the message columns, before delivery_status. MC-1 (M2): a message
 * deleted for everyone reads with no media at all (the mapper drops it too). MC-VO: the view-once flag and
 * the sender-side "every recipient opened" fact add no bind param. MC-6: the send's idempotency key, which the mapper
 * shows to its sender only. Slice 3: whether the photo's private renditions are ready (no bind param).
 */
internal const val MESSAGE_MEDIA_SELECT_COLUMNS =
    """
    CASE WHEN messages.deleted_at IS NULL THEN messages.media_asset_id END AS media_asset_id,
    (SELECT ma.content_type FROM media_assets ma WHERE ma.id = messages.media_asset_id AND messages.deleted_at IS NULL)
        AS media_content_type,
    (SELECT ma.pixel_width FROM media_assets ma WHERE ma.id = messages.media_asset_id AND messages.deleted_at IS NULL)
        AS media_width,
    (SELECT ma.pixel_height FROM media_assets ma WHERE ma.id = messages.media_asset_id AND messages.deleted_at IS NULL)
        AS media_height,
    (SELECT ma.private_renditions_ready_at IS NOT NULL FROM media_assets ma
        WHERE ma.id = messages.media_asset_id AND messages.deleted_at IS NULL) AS media_renditions_ready,
    EXISTS (
        SELECT 1 FROM message_media_reveals mr
        WHERE mr.message_id = messages.id AND mr.user_id = ?
    ) AS media_revealed,
    (messages.view_once AND messages.deleted_at IS NULL) AS view_once,
    (messages.view_once AND messages.deleted_at IS NULL AND $VIEW_ONCE_ALL_OPENED) AS view_once_all_opened,
    messages.client_idempotency_key AS client_idempotency_key,
    """

internal fun java.sql.ResultSet.enrichMessageMedia(base: MessageRecord): MessageRecord =
    base.copy(
        mediaContentType = getString("media_content_type"),
        mediaWidth = getInt("media_width").takeUnless { wasNull() },
        mediaHeight = getInt("media_height").takeUnless { wasNull() },
        mediaRevealedByViewer = getBoolean("media_revealed"),
        viewOnce = getBoolean("view_once"),
        viewOnceAllOpened = getBoolean("view_once_all_opened"),
        mediaRenditionsReady = getBoolean("media_renditions_ready"),
    )
