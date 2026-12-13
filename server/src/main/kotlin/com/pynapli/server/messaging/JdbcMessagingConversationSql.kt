package com.pynapli.server.messaging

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
 * SEC-7 (#11): the `expires_at` value for a user message sent now in the conversation bound to the
 * single `?`: now plus the conversation's timer, or NULL when it has none.
 */
internal const val MESSAGE_EXPIRES_AT_FOR_NEW_MESSAGE =
    "(SELECT now() + make_interval(secs => c.message_expiry_seconds) FROM conversations c WHERE c.id = ?)"

/**
 * SELECT columns for per-recipient media reveal. Correlated subqueries avoid `media_assets` vs
 * `messages` column-name clashes. The single bind param is the viewer; sender-sees-own is applied
 * in the DTO mapper. Place after the message columns, before delivery_status. MC-1 (M2): a message
 * deleted for everyone reads with no media at all (the mapper drops it too).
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
    EXISTS (
        SELECT 1 FROM message_media_reveals mr
        WHERE mr.message_id = messages.id AND mr.user_id = ?
    ) AS media_revealed,
    """

internal fun java.sql.ResultSet.enrichMessageMedia(base: MessageRecord): MessageRecord =
    base.copy(
        mediaContentType = getString("media_content_type"),
        mediaWidth = getInt("media_width").takeUnless { wasNull() },
        mediaHeight = getInt("media_height").takeUnless { wasNull() },
        mediaRevealedByViewer = getBoolean("media_revealed"),
    )
