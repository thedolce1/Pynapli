package com.pynapli.server.notifications

import java.util.UUID

class NotificationException(
    val code: String,
) : RuntimeException(code)

object NotificationKind {
    const val MESSAGE = "message"
    const val MATCH = "match"

    // S2-6a: someone liked / sent a Pineapple Like to the recipient (Swipe or Psync). Never a name, and
    // never the liker's id on the device (Likes You identity is paid): see [ANONYMOUS_ACTOR_KINDS].
    const val LIKE = "like"
    const val PINEAPPLE_LIKE = "pineapple_like"
    const val FLIRT = "flirt"
    const val PROFILE_VIEW = "profile_view"
    const val ALBUM_REQUEST = "album_request"
    const val ALBUM_GRANTED = "album_granted"
    const val PROFILE_LINK_INVITE = "profile_link_invite"
    const val PROFILE_LINK_ACCEPTED = "profile_link_accepted"
    const val PARTNER_CHAT_INVITE = "partner_chat_invite"
    const val TONIGHT_INVITE = "tonight_invite"
    const val TONIGHT_REMINDER = "tonight_reminder"

    // A together session's other partner answered or ended it (sent to the one who didn't act).
    const val TONIGHT_ACCEPTED = "tonight_accepted"
    const val TONIGHT_DECLINED = "tonight_declined"
    const val TONIGHT_ENDED = "tonight_ended"

    // Tonight T4b venue check-in, partner only and neutral: the payload never names the venue, and
    // members checked in at the same venue are never pushed anything.
    const val TONIGHT_CHECK_IN_PROPOSED = "tonight_check_in_proposed"
    const val TONIGHT_CHECK_IN_DECLINED = "tonight_check_in_declined"
    const val PSYNC_INVITE = "psync_invite"

    // P-3 Psync session pushes to the partners. Neutral on purpose: never a target's name or photo (lock
    // screens are public); the deck and the recap show who.
    const val PSYNC_DECK_READY = "psync_deck_ready"
    const val PSYNC_PARTNER_FINISHED = "psync_partner_finished"
    const val PSYNC_RESULTS = "psync_results"
    const val SYSTEM_SAFETY = "system_safety"

    // Safety check-in (TRUST_AND_SAFETY_SPEC "Safety check-in"). Self kinds go to the member who set
    // the timer; partner kinds to the linked partner they chose to share the night with.
    const val SAFETY_CHECK_IN_DUE = "safety_check_in_due"
    const val SAFETY_OVERDUE_SELF = "safety_overdue_self"
    const val SAFETY_PARTNER_SHARED = "safety_partner_shared"
    const val SAFETY_PARTNER_OVERDUE = "safety_partner_overdue"
    const val SAFETY_PARTNER_OK = "safety_partner_ok"

    /**
     * Kinds whose actor is used server-side only (gates, throttles, the notification row) and never sent
     * to the device: who liked, flirted with or viewed the recipient is a paid Likes You / Viewed Me
     * reveal, and an album request sits beside them (AC-1), so the push carries no actor and no subject.
     */
    val ANONYMOUS_ACTOR_KINDS: Set<String> = setOf(LIKE, PINEAPPLE_LIKE, FLIRT, PROFILE_VIEW, ALBUM_REQUEST)

    /** Safety check-in pushes: never held or dropped by quiet hours (like [SYSTEM_SAFETY]). */
    val SAFETY_CHECK_IN_KINDS: Set<String> =
        setOf(
            SAFETY_CHECK_IN_DUE,
            SAFETY_OVERDUE_SELF,
            SAFETY_PARTNER_SHARED,
            SAFETY_PARTNER_OVERDUE,
            SAFETY_PARTNER_OK,
        )
}

data class NotificationEventDraft(
    val recipientUserId: UUID,
    val actorUserId: UUID?,
    val kind: String,
    val subjectId: UUID?,
    val idempotencyKey: String,
    val payload: Map<String, String> = emptyMap(),
    // False: [idempotencyKey] is kept as given instead of being replaced by the kind's throttle bucket key.
    // The throttle still applies. P-3: a Psync session's one push per target, keyed by session and target,
    // so a second like or match from the same session finds the first push's row.
    val bucketed: Boolean = true,
)

internal data class NotificationCopy(
    val title: String,
    val body: String,
)

internal data class NotificationThrottlePolicy(
    val key: String,
    val windowSeconds: Long,
)

internal fun NotificationThrottlePolicy.bucketedIdempotencyKey(epochSecond: Long): String = "$key:${epochSecond / windowSeconds}"
