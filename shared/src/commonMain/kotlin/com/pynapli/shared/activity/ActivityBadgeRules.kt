package com.pynapli.shared.activity

/**
 * AC-2 badges (Activity comb A16): the ONE list of Activity event types that light the nav badge
 * (ACTIVITY_SPEC "Badge and seen rules"). The server's summary SQL (JdbcActivitySummarySql) and
 * the client's unread marker (ActivityFeedRowFormatting.isUnreadBadgeActivity) both read it, so a
 * row never renders as new without badging, or badges without a way to clear it.
 *
 * An unseen row of one of these types counts, except the [PENDING_ONLY_EVENT_TYPES], which count
 * only while still actionable: an album request while pending, a Psync invite while the invite is
 * still open (the invitee has not answered, the session has not lapsed).
 *
 * Matches are not here: Activity has no Matches tab (new matches live in the Messages rail).
 * Profile views are not here: Viewed Me is listed, never badged (as Grindr).
 */
object ActivityBadgeRules {
    const val FLIRT = "flirt"
    const val SWIPE_LIKE = "swipe_like"
    const val PINEAPPLE_LIKE = "pineapple_like"

    /** Pre-V92 Intro Notes: a like with a note; badged as a like, cleared by opening Flirts. */
    const val INTRO_NOTE = "intro_note"
    const val ALBUM_REQUEST = "album_request"
    const val ALBUM_GRANTED = "album_granted"
    const val PARTNER_CHAT_INVITE = "partner_chat_invite"
    const val PSYNC_INVITE = "psync_invite"

    /** Every type that can light the badge. */
    val BADGE_EVENT_TYPES: Set<String> =
        setOf(
            FLIRT,
            SWIPE_LIKE,
            PINEAPPLE_LIKE,
            INTRO_NOTE,
            ALBUM_REQUEST,
            ALBUM_GRANTED,
            PARTNER_CHAT_INVITE,
            PSYNC_INVITE,
        )

    /**
     * The realtime delta type sent to a member's own Activity sockets after they mark seen or dismiss on any device.
     * Content-free (no ids, no counts): clients refetch the summary only, and it never banners.
     */
    const val SEEN_DELTA_TYPE = "seen"

    /** Badge types counted only while still actionable (see the class comment). */
    val PENDING_ONLY_EVENT_TYPES: Set<String> = setOf(ALBUM_REQUEST, PSYNC_INVITE)
}
