package com.pynapli.server.activity

internal object JdbcActivityMutationSql {
    /**
     * AC-2 badges (A7): a couple's "liked you together" card carries its lead event's id only, so a lead id also
     * reaches the folded partner event: same recipient, actor = the lead's pairUserId, same pairSessionId, and
     * pointing back at the lead's actor (the SQL twin of ActivityEventRecord.isFoldedPartnerOf). [lead] is the
     * lead row's alias, [ae] the row updated.
     */
    private const val FOLDED_PARTNER_OF_LEAD =
        """
            lead.metadata->>'pairSessionId' IS NOT NULL
            AND lead.metadata->>'pairUserId' IS NOT NULL
            AND ae.actor_user_id = (lead.metadata->>'pairUserId')::uuid
            AND ae.metadata->>'pairSessionId' = lead.metadata->>'pairSessionId'
            AND ae.metadata->>'pairUserId' = lead.actor_user_id::text
        """

    // Params: recipient, ids. RETURNING the ids marked, so the id form reports only the ids it sent.
    val MARK_ACTIVITY_EVENTS_SEEN_QUERY =
        """
        UPDATE activity_events ae
        SET seen_at = now(),
            updated_at = now()
        WHERE ae.recipient_user_id = ?
          AND ae.visibility_status = 'visible'
          AND ae.deleted_at IS NULL
          AND ae.seen_at IS NULL
          AND EXISTS (
              SELECT 1
              FROM activity_events lead
              WHERE lead.recipient_user_id = ae.recipient_user_id
                AND lead.id = ANY (?::uuid[])
                AND (lead.id = ae.id OR ($FOLDED_PARTNER_OF_LEAD))
          )
        RETURNING ae.id
        """.trimIndent()

    /**
     * AC-2 badges (A5), the tab watermark: every row of the tab's types up to `through` (clamped to now), gated
     * rows included. Params: recipient, types, through.
     */
    val MARK_ACTIVITY_TAB_SEEN_QUERY =
        """
        UPDATE activity_events
        SET seen_at = now(),
            updated_at = now()
        WHERE recipient_user_id = ?
          AND event_type = ANY (?::text[])
          AND occurred_at <= LEAST(?::timestamptz, now())
          AND visibility_status = 'visible'
          AND deleted_at IS NULL
          AND seen_at IS NULL
        """.trimIndent()

    /**
     * AC-2 badges (A5): the feed's seenThrough, the database clock (rows are stamped with the same now()), read before
     * the page, less a 2-second grace: a row's occurred_at is its transaction's START time, so an insert that began
     * before the read but committed after it (not on the page) still lands after the watermark and stays unseen; the
     * next open or silent refresh marks it. Never a stored row's time: that would time gated, blocked and hidden actors.
     */
    const val DATABASE_NOW_QUERY = "SELECT now() - interval '2 seconds' AS now"

    // Params: event id, recipient. The lead row and, for a couple card, its folded partner (A7).
    val DISMISS_ACTIVITY_EVENT_QUERY =
        """
        UPDATE activity_events ae
        SET deleted_at = now(),
            updated_at = now()
        FROM activity_events lead
        WHERE lead.id = ?
          AND lead.recipient_user_id = ?
          AND lead.deleted_at IS NULL
          AND ae.recipient_user_id = lead.recipient_user_id
          AND ae.deleted_at IS NULL
          AND (ae.id = lead.id OR ($FOLDED_PARTNER_OF_LEAD))
        """.trimIndent()

    val GET_ALBUM_REQUEST_EVENT_QUERY =
        """
        SELECT id, recipient_user_id, actor_user_id
        FROM activity_events
        WHERE id = ?
          AND recipient_user_id = ?
          AND event_type = 'album_request'
          AND visibility_status = 'visible'
          AND deleted_at IS NULL
        LIMIT 1
        """.trimIndent()
}
