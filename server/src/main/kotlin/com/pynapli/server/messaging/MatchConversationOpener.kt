package com.pynapli.server.messaging

import java.util.UUID

/**
 * Opens the direct conversation for a new match, so it shows up in both people's Messages
 * (the server marks it `newMatch` for each person's new-matches rail). Without it a match
 * existed only as a row in `matches` and an Activity item, and appeared in Messages only after one
 * of them tapped "Message". Idempotent. May throw: it runs after the match commits, through the
 * match side-effect outbox, which retries a failure (it never undoes the match).
 */
fun interface MatchConversationOpener {
    suspend fun openForMatch(
        userA: UUID,
        userB: UUID,
    )
}

/**
 * Psync couple group (P-8, founder decision F2): for a match that is half of a recorded Psync together match,
 * get-or-create the ONE group conversation holding the couple's two partners and the target, instead of the
 * 1:1 [MatchConversationOpener] opens. Idempotent and order-independent across the together match's two
 * MATCH side effects. Returns [PsyncGroupOpening.NotTogether] for any other match (the caller opens the 1:1),
 * and [PsyncGroupOpening.Refused] with the pairs that must get their 1:1 instead when the group can't be
 * made. May throw: it runs through the match side-effect outbox, which retries a failure.
 */
fun interface PsyncGroupConversationOpener {
    suspend fun openForTogetherMatch(
        userA: UUID,
        userB: UUID,
    ): PsyncGroupOpening
}

/**
 * P-8: the live Psync couple group of the together match between [viewerUserId] and [otherUserId], when the
 * viewer is an active participant of it (null otherwise). The match moment, the Psync recap and Activity's
 * match row carry it so the client opens the group instead of minting a 1:1 beside it.
 */
fun interface PsyncGroupConversationLookup {
    suspend fun findFor(
        viewerUserId: UUID,
        otherUserId: UUID,
    ): UUID?
}
