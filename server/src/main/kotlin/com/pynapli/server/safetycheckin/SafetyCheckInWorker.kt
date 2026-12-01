package com.pynapli.server.safetycheckin

import com.pynapli.server.db.JobLock
import com.pynapli.server.db.UnlockedJobs
import com.pynapli.server.notifications.NotificationEventDraft
import com.pynapli.server.notifications.NotificationKind
import com.pynapli.server.notifications.NotificationPublisher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant

/** Counts from one [SafetyCheckInAlerts.tick]; numbers only, never who. */
internal data class SafetyTickSummary(
    val reminded: Int = 0,
    val overdue: Int = 0,
    val expired: Int = 0,
    val purged: Int = 0,
) {
    val changed: Boolean get() = reminded + overdue + expired + purged > 0
}

/**
 * The due/overdue transitions for the safety check-in. Every step is a claim in the database (a latch
 * per due time), so a tick is idempotent, a restart resumes where it stopped, and two replicas never
 * send the same push twice. Pushes only: nothing leaves the app.
 */
internal class SafetyCheckInAlerts(
    private val repository: SafetyCheckInRepository,
    private val notificationPublisher: NotificationPublisher?,
    private val clock: Clock = Clock.systemUTC(),
) {
    suspend fun tick(): SafetyTickSummary {
        val now = clock.instant()
        val reminded = sendReminders(now)
        val overdue = raiseOverdue(now)
        val expired = repository.expireEnded(now)
        val purged = repository.purgeFinished(now.minus(SafetyCheckInRules.PURGE_AFTER))
        return SafetyTickSummary(reminded = reminded, overdue = overdue, expired = expired, purged = purged)
    }

    private suspend fun sendReminders(now: Instant): Int {
        val claims = repository.claimReminders(now, SafetyCheckInRules.REMINDER_LEAD, BATCH)
        claims.forEach { claim ->
            notificationPublisher?.enqueue(
                NotificationEventDraft(
                    recipientUserId = claim.userId,
                    actorUserId = null,
                    kind = NotificationKind.SAFETY_CHECK_IN_DUE,
                    subjectId = claim.shareId,
                    // Per due time: every new check-in re-arms the reminder.
                    idempotencyKey = "${NotificationKind.SAFETY_CHECK_IN_DUE}:${claim.shareId}:${claim.dueAt.toEpochMilli()}",
                    payload = selfPayload(claim),
                ),
            )
        }
        return claims.size
    }

    private suspend fun raiseOverdue(now: Instant): Int {
        // The pushes go to the notification outbox, another store, so the claim leaves a durable
        // "pushes owed" marker (overdue_notified_for ahead of overdue_pushed_for): every tick queues
        // the pushes for every marked share and clears the marker only after both writes succeeded.
        // A crash in between loses nothing, and a repeat is a no-op (idempotency keys).
        val claims = repository.claimOverdue(now, SafetyCheckInRules.GRACE, BATCH)
        repository.listOverduePushesOwed(BATCH).forEach { owed ->
            val queued =
                runCatching { queueOverduePushes(owed) }
                    .onFailure { error ->
                        if (error is CancellationException) throw error
                        logger.warn("Safety overdue push not queued yet, retrying next tick: {}", error.javaClass.simpleName)
                    }.isSuccess
            if (queued) repository.markOverduePushed(owed.shareId, owed.dueAt)
        }
        return claims.size
    }

    /** Both overdue pushes for one claim; throws when an outbox write fails, so the marker stays. */
    private suspend fun queueOverduePushes(claim: SafetyDueClaim) {
        val publisher = notificationPublisher ?: return
        val due = claim.dueAt.toEpochMilli()
        publisher.enqueueOrThrow(
            NotificationEventDraft(
                recipientUserId = claim.userId,
                actorUserId = null,
                kind = NotificationKind.SAFETY_OVERDUE_SELF,
                subjectId = claim.shareId,
                idempotencyKey = "${NotificationKind.SAFETY_OVERDUE_SELF}:${claim.shareId}:$due",
                payload = selfPayload(claim),
            ),
        )
        // Resolved now, not at start: a partner unlinked since then is not told.
        repository.findActivePartner(claim.userId)?.let { partner ->
            publisher.enqueueOrThrow(
                NotificationEventDraft(
                    recipientUserId = partner,
                    actorUserId = claim.userId,
                    kind = NotificationKind.SAFETY_PARTNER_OVERDUE,
                    subjectId = claim.shareId,
                    idempotencyKey = "${NotificationKind.SAFETY_PARTNER_OVERDUE}:${claim.shareId}:$due",
                    payload = mapOf("target" to SafetyCheckInService.SAFETY_DEEP_LINK_TARGET, "shareId" to claim.shareId.toString()),
                ),
            )
        }
    }

    private fun selfPayload(claim: SafetyDueClaim): Map<String, String> =
        mapOf(
            "target" to SafetyCheckInService.SAFETY_DEEP_LINK_TARGET,
            "shareId" to claim.shareId.toString(),
            "dueAt" to claim.dueAt.toString(),
        )

    private companion object {
        const val BATCH = 100
        val logger = LoggerFactory.getLogger(SafetyCheckInAlerts::class.java)
    }
}

/**
 * Runs [SafetyCheckInAlerts] every [intervalMillis] (30 s: the grace is 10 minutes, so an alert is at
 * most a tick late). One replica per tick ([JobLock]). Mirrors `TonightSessionExpiryWorker`.
 */
class SafetyCheckInWorker internal constructor(
    private val alerts: SafetyCheckInAlerts,
    private val intervalMillis: Long,
    private val jobLock: JobLock = UnlockedJobs,
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(SafetyCheckInWorker::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null

    fun start() {
        if (job != null) return
        job =
            scope.launch {
                while (isActive) {
                    runCatching {
                        jobLock.runExclusive("safety-check-in") {
                            val summary = alerts.tick()
                            if (summary.changed) {
                                logger.info(
                                    "Safety check-in: {} reminded, {} overdue, {} expired, {} purged",
                                    summary.reminded,
                                    summary.overdue,
                                    summary.expired,
                                    summary.purged,
                                )
                            }
                        }
                    }.onFailure { error ->
                        // Type only: a JDBC message could quote a parameter.
                        logger.warn("Safety check-in tick failed: {}", error.javaClass.simpleName)
                    }
                    delay(intervalMillis)
                }
            }
    }

    override fun close() {
        scope.cancel()
    }
}
