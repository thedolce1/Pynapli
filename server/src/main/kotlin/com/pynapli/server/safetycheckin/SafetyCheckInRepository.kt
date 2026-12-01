package com.pynapli.server.safetycheckin

import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Storage for the safety check-in. The service enforces every rule; this only reads and writes. */
internal interface SafetyCheckInRepository {
    sealed interface InsertOutcome {
        data class Inserted(
            val share: SafetyShareRecord,
        ) : InsertOutcome

        data object AlreadyActive : InsertOutcome
    }

    suspend fun insertShare(share: NewSafetyShare): InsertOutcome

    suspend fun findLiveShareForUser(
        userId: UUID,
        now: Instant,
    ): SafetyShareRecord?

    /** "I'm OK": moves the due time; reports whether the previous due time's alert had gone out. */
    suspend fun checkIn(
        userId: UUID,
        now: Instant,
        nextDueAt: Instant,
    ): SafetyCheckInOutcome?

    /** Ends the night. Null when there was no live night. */
    suspend fun endShare(
        userId: UUID,
        now: Instant,
    ): SafetyCheckInOutcome?

    /** The member's profile display name, or null without a named profile. */
    suspend fun findProfileName(userId: UUID): String?

    suspend fun findActivePartner(userId: UUID): UUID?

    /** Live nights shared with [viewerUserId] as the owner's linked partner. */
    suspend fun findSharesWatchedBy(
        viewerUserId: UUID,
        now: Instant,
    ): List<SafetyShareRecord>

    suspend fun findArea(userId: UUID): SafetyArea?

    /**
     * Tonight T4b: the venue [userId] is checked in at right now, only while their live check-in shares
     * it with their partner (`share_venue_with_partner`). Read live from the check-in row, never stored
     * here, so it is gone the moment the check-in ends.
     */
    suspend fun findSharedVenue(
        userId: UUID,
        now: Instant,
    ): SafetyVenue?

    // Worker.
    suspend fun claimReminders(
        now: Instant,
        lead: Duration,
        limit: Int,
    ): List<SafetyDueClaim>

    suspend fun claimOverdue(
        now: Instant,
        grace: Duration,
        limit: Int,
    ): List<SafetyDueClaim>

    /** Live shares whose overdue claim's pushes are not known to be queued yet. */
    suspend fun listOverduePushesOwed(limit: Int): List<SafetyDueClaim>

    /** Records that the overdue pushes for [dueAt] are queued (no-op if the share moved on). */
    suspend fun markOverduePushed(
        shareId: UUID,
        dueAt: Instant,
    )

    suspend fun expireEnded(now: Instant): Int

    suspend fun purgeFinished(before: Instant): Int
}
