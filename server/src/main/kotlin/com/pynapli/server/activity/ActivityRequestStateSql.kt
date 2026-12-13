package com.pynapli.server.activity

/**
 * AC-6 (plan AC-9; A17, founder Q2): a Requests row is served, and badges, only while what it asks about is still
 * open. Resolved invites simply stop being served: no status field, no write-time cleanup. The feed
 * (JdbcActivityFeedSql) and the badge summary (JdbcActivitySummarySql) read this same fragment, so a row and its
 * badge never disagree. Each uuid cast sits inside its own CASE branch: only that type's rows carry the id, always
 * one the server wrote.
 *
 * - tonight_invite: the actor's together proposal is still `proposed`, unexpired, and the recipient hasn't answered
 *   (approve, decline, the owner's end or quick exit, expiry, unlink and block all leave it).
 * - psync_invite: the session is still invited/configuring, unexpired, and the invitee hasn't answered.
 * - partner_chat_invite: the actor's invite into that thread is still open for the recipient.
 * - psync_recap: only while the two still hold an active link to each other (never naming an ex-partner).
 * - album_granted: only while the actor's live private album is still shared with the recipient.
 * - album_request: only with a request status the row can show (pending, approved, denied): a canceled request, a
 *   deleted album or no request at all is not served, so it never badges forever.
 * - psync_started, psync_expired, playing_tonight: retired (V193), never served.
 */
internal object ActivityRequestStateSql {
    /** True while the row [ae] (an activity_events alias) is still open, or is not a Requests row at all. */
    fun requestRowLive(ae: String = "ae"): String =
        """
        (CASE $ae.event_type
            WHEN 'tonight_invite' THEN EXISTS (
                SELECT 1
                FROM tonight_sessions ts
                JOIN tonight_session_participants tp
                  ON tp.session_id = ts.id
                 AND tp.user_id = $ae.recipient_user_id
                 AND tp.approval_status = 'pending'
                WHERE ts.id = ($ae.metadata->>'sessionId')::uuid
                  AND ts.created_by_user_id = $ae.actor_user_id
                  AND ts.status = 'proposed'
                  AND ts.expires_at > now()
            )
            WHEN 'psync_invite' THEN EXISTS (
                SELECT 1
                FROM psync_sessions ps
                JOIN psync_session_participants invitee
                  ON invitee.session_id = ps.id
                 AND invitee.user_id = $ae.recipient_user_id
                 AND invitee.consent_status = 'pending'
                WHERE ps.id = ($ae.metadata->>'sessionId')::uuid
                  AND ps.status IN ('invited', 'configuring')
                  AND ps.expires_at > now()
            )
            WHEN 'psync_recap' THEN EXISTS (
                SELECT 1
                FROM user_profile_links l
                WHERE l.status = 'active'
                  AND l.unlinked_at IS NULL
                  AND (
                      (l.user_id = $ae.recipient_user_id AND l.linked_user_id = $ae.actor_user_id)
                      OR (l.user_id = $ae.actor_user_id AND l.linked_user_id = $ae.recipient_user_id)
                  )
            )
            WHEN 'partner_chat_invite' THEN EXISTS (
                SELECT 1
                FROM partner_chat_invites pci
                WHERE pci.thread_id = ($ae.metadata->>'conversationId')::uuid
                  AND pci.invited_partner_user_id = $ae.recipient_user_id
                  AND pci.inviter_user_id = $ae.actor_user_id
                  AND pci.resolved_at IS NULL
                  AND pci.partner_status = 'pending'
            )
            WHEN 'album_granted' THEN EXISTS (
                SELECT 1
                FROM media_albums a
                JOIN media_album_access_grants g
                  ON g.album_id = a.id
                 AND g.owner_user_id = a.owner_user_id
                WHERE a.owner_user_id = $ae.actor_user_id
                  AND a.kind = 'private'
                  AND a.deleted_at IS NULL
                  AND g.grantee_user_id = $ae.recipient_user_id
                  AND g.revoked_at IS NULL
            )
            WHEN 'psync_started' THEN false
            WHEN 'psync_expired' THEN false
            WHEN 'playing_tonight' THEN false
            ELSE true
        END)
        """.trimIndent()

    /**
     * An album_request row is served only with a status it can show; [albumRequestStatus] is the latest request's
     * status from the album_request LATERAL both queries join (NULL: album deleted or no request).
     */
    fun albumRequestShowable(
        ae: String = "ae",
        albumRequestStatus: String = "album_request.status",
    ): String = "($ae.event_type <> 'album_request' OR $albumRequestStatus IN ('pending', 'approved', 'denied'))"
}
