package com.pynapli.server.tonight.checkin

import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Storage for Tonight venue check-ins (T4b). The service enforces the rules; this reads and writes.
 * Every end deletes the row outright (no history, ever) and restores nothing: the session keeps the
 * city placement it got at check-in, and its verified-only choice was never touched.
 */
internal interface TonightCheckInRepository {
    /** Whether [userId] is photo-verified and browsing incognito. */
    suspend fun memberState(userId: UUID): TonightCheckInMember

    /** [userId]'s live session (active, not paused, not expired at [now]), with its participants. */
    suspend fun liveSessionFor(
        userId: UUID,
        now: Instant,
    ): TonightLiveSession?

    /** Whether [venueId] is listed and [userId]'s own cell (never a travel point) is within [radiusMeters]. */
    suspend fun venueReach(
        userId: UUID,
        venueId: UUID,
        radiusMeters: Double,
    ): TonightVenueReach

    /**
     * Inserts [checkIn] under the session row's lock, re-checking that the session is still live, has no
     * check-in and that the venue is listed and in reach; sets the session's precision to `city` for
     * the rest of the session (never set back).
     */
    suspend fun insert(checkIn: NewTonightCheckIn): TonightCheckInInsertOutcome

    /** The check-in on [sessionId], with its venue's name and city and the session's end. */
    suspend fun findForSession(sessionId: UUID): TonightCheckInRecord?

    /** A pending check-in on a live session [userId] takes part in but did not propose. */
    suspend fun findPendingForPartner(
        userId: UUID,
        now: Instant,
    ): TonightCheckInRecord?

    /** The partner approves: live from [now], its visibility delay counted again from [now]. */
    suspend fun approve(
        sessionId: UUID,
        userId: UUID,
        now: Instant,
    ): Boolean

    /** The partner declines a pending check-in: deleted. Null when there was none. */
    suspend fun decline(userId: UUID): TonightEndedCheckIn?

    /** Deletes every check-in on a session [userId] takes part in. Returns rows deleted. */
    suspend fun checkOut(userId: UUID): Int

    /** Sets the safety-view toggle on the check-in of a session [userId] takes part in. */
    suspend fun setShareWithPartner(
        userId: UUID,
        share: Boolean,
    ): Boolean

    /**
     * The session id of [userId]'s LIVE check-in at [venueId] when it is past its own visibility delay
     * and cap at [now], on a live session, and [userId] is photo-verified, not incognito, not
     * risk-restricted, and within [radiusMeters] of the venue by their own cell. Else null.
     */
    suspend fun rosterGate(
        userId: UUID,
        venueId: UUID,
        now: Instant,
        radiusMeters: Double,
    ): UUID?

    /**
     * Deletes every check-in that must end: session not live, cap or session end passed, venue not
     * listed, a participant who has to be there (the proposer; both once live) gone past [radiusMeters]
     * or without a usable own cell, no longer photo-verified, incognito or risk-restricted, and pending
     * proposals older than [pendingTtl]. Returns what was deleted.
     */
    suspend fun sweep(
        now: Instant,
        radiusMeters: Double,
        pendingTtl: Duration,
    ): List<TonightEndedCheckIn>
}

internal data class TonightCheckInMember(
    val photoVerified: Boolean,
    val incognito: Boolean,
)

internal data class TonightLiveSession(
    val sessionId: UUID,
    val mode: String,
    val expiresAt: Instant,
    val participantUserIds: List<UUID>,
)

internal enum class TonightVenueReach {
    NOT_FOUND,
    TOO_FAR,
    IN_REACH,
}

internal data class NewTonightCheckIn(
    val sessionId: UUID,
    val venueId: UUID,
    val ownerUserId: UUID,
    val status: String,
    val checkedInAt: Instant,
    val visibleFrom: Instant,
    val hardExpiresAt: Instant,
    val radiusMeters: Double,
)

internal sealed interface TonightCheckInInsertOutcome {
    data object Inserted : TonightCheckInInsertOutcome

    data object NoLiveSession : TonightCheckInInsertOutcome

    data object AlreadyActive : TonightCheckInInsertOutcome

    data object VenueNotFound : TonightCheckInInsertOutcome

    data object TooFar : TonightCheckInInsertOutcome
}

internal data class TonightCheckInRecord(
    val sessionId: UUID,
    val venueId: UUID,
    val venueName: String,
    val venueCityName: String?,
    val ownerUserId: UUID,
    val status: String,
    val checkedInAt: Instant,
    val visibleFrom: Instant,
    val hardExpiresAt: Instant,
    val sessionExpiresAt: Instant,
    val shareVenueWithPartner: Boolean,
)

/** A deleted check-in: enough to tell the proposer a pending one ended. Never the venue. */
internal data class TonightEndedCheckIn(
    val sessionId: UUID,
    val ownerUserId: UUID,
    val status: String,
    val checkedInAt: Instant,
)
