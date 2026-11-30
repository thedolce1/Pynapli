package com.pynapli.server.safetycheckin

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

    /** Inserts the night, its contacts and their invite emails in one transaction. */
    suspend fun insertShare(share: NewSafetyShare): InsertOutcome

    suspend fun findLiveShareForUser(
        userId: UUID,
        now: Instant,
    ): SafetyShareRecord?

    /** "I'm OK": moves the due time; queues "they're OK" emails when the previous alert went out. */
    suspend fun checkIn(
        userId: UUID,
        now: Instant,
        nextDueAt: Instant,
    ): SafetyCheckInOutcome?

    /** Ends the night: links stop working at once, unsent emails are dropped (except "they're OK"). */
    suspend fun endShare(
        userId: UUID,
        now: Instant,
    ): SafetyCheckInOutcome?

    suspend fun revokeContact(
        userId: UUID,
        contactId: UUID,
        now: Instant,
    ): Boolean

    /** Whether any of these (key version, address hash) pairs opted out of [userId]'s emails, or of all. */
    suspend fun anyOptedOut(
        userId: UUID,
        versionedHashes: Collection<Pair<Int, String>>,
    ): Boolean

    suspend fun findActivePartner(userId: UUID): UUID?

    /** Live nights shared with [viewerUserId] as the owner's linked partner. */
    suspend fun findSharesWatchedBy(
        viewerUserId: UUID,
        now: Instant,
    ): List<SafetyShareRecord>

    suspend fun findArea(userId: UUID): SafetyArea?

    // Worker.
    suspend fun claimReminders(
        now: Instant,
        lead: java.time.Duration,
        limit: Int,
    ): List<SafetyDueClaim>

    /** Claims shares past due + grace and queues the overdue email for each active contact. */
    suspend fun claimOverdue(
        now: Instant,
        grace: java.time.Duration,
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

    suspend fun claimEmailJobs(
        now: Instant,
        staleBefore: Instant,
        limit: Int,
    ): List<SafetyEmailJob>

    suspend fun markEmail(
        jobId: UUID,
        status: String,
        now: Instant,
    )

    suspend fun retryEmail(
        jobId: UUID,
        nextAttemptAt: Instant,
    )

    // Public status page.
    suspend fun findLink(tokenHash: String): SafetyLinkView?

    /**
     * "Stop these emails": this link stops, and the member can't add this address again; with
     * [everyone], no member can (a keyed hash that outlives the purge and any account deletion).
     */
    suspend fun unsubscribe(
        tokenHash: String,
        now: Instant,
        everyone: Boolean = false,
    ): Boolean

    /** The member's profile display name and photo verification, or null without a named profile. */
    suspend fun findProfileIdentity(userId: UUID): SafetyProfileIdentity?

    /** Contact reports against [userId]'s links since [since] (the suspension rule). */
    suspend fun countContactReportsSince(
        userId: UUID,
        since: Instant,
    ): Int

    /**
     * "Report abuse": stops this link like [unsubscribe], records a durable report row and a system
     * report in the moderation queue.
     */
    suspend fun report(
        tokenHash: String,
        now: Instant,
    ): Boolean
}
