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
import java.time.Duration
import java.time.Instant

/** Counts from one [SafetyCheckInAlerts.tick]; numbers only, never who. */
internal data class SafetyTickSummary(
    val reminded: Int = 0,
    val overdue: Int = 0,
    val expired: Int = 0,
    val purged: Int = 0,
    val emailsSent: Int = 0,
    val emailsSkipped: Int = 0,
    val emailsRetried: Int = 0,
) {
    val changed: Boolean get() = reminded + overdue + expired + purged + emailsSent + emailsSkipped + emailsRetried > 0
}

/**
 * The due/overdue transitions and contact emails for the safety check-in. Every step is a claim in the
 * database (a latch per due time, an email outbox row per contact and kind), so a tick is idempotent,
 * a restart resumes where it stopped, and two replicas never send the same thing twice.
 */
internal class SafetyCheckInAlerts(
    private val repository: SafetyCheckInRepository,
    private val crypto: SafetyContactCrypto,
    private val mailer: SafetyMailer,
    private val notificationPublisher: NotificationPublisher?,
    private val linkBaseUrl: String?,
    private val clock: Clock = Clock.systemUTC(),
    private val senderName: String = DEFAULT_SAFETY_SENDER_NAME,
) {
    suspend fun tick(): SafetyTickSummary {
        val now = clock.instant()
        val reminded = sendReminders(now)
        val overdue = raiseOverdue(now)
        val expired = repository.expireEnded(now)
        val purged = repository.purgeFinished(now.minus(SafetyCheckInRules.PURGE_AFTER))
        val emails = drainEmails(now)
        return SafetyTickSummary(
            reminded = reminded,
            overdue = overdue,
            expired = expired,
            purged = purged,
            emailsSent = emails.sent,
            emailsSkipped = emails.skipped,
            emailsRetried = emails.retried,
        )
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
        // The contacts' emails are queued in the same transaction as the claim (repository). The
        // pushes go to the notification outbox, another store, so the claim also leaves a durable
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
        run {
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
            if (claim.shareWithPartner) {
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
        }
    }

    private data class EmailCounts(
        val sent: Int,
        val skipped: Int,
        val retried: Int,
    )

    private suspend fun drainEmails(now: Instant): EmailCounts {
        if (!mailer.isConfigured || linkBaseUrl == null) return EmailCounts(0, 0, 0)
        var sent = 0
        var skipped = 0
        var retried = 0
        val jobs = repository.claimEmailJobs(now, staleBefore = now.minus(STALE_SENDING), limit = BATCH)
        for (job in jobs) {
            val email = render(job, now)
            if (email == null) {
                repository.markEmail(job.id, "skipped", now)
                skipped++
                continue
            }
            try {
                mailer.send(email)
                repository.markEmail(job.id, "sent", now)
                sent++
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (job.attempts >= MAX_EMAIL_ATTEMPTS) {
                    repository.markEmail(job.id, "failed", now)
                } else {
                    repository.retryEmail(job.id, now.plus(retryDelay(job.attempts)))
                }
                retried++
                // Kind and error type only: never the address, link or body.
                logger.warn("Safety contact email {} failed: {}", job.kind, error.javaClass.simpleName)
            }
        }
        return EmailCounts(sent, skipped, retried)
    }

    /** The email for [job] as of now, or null when it should no longer go out. */
    private fun render(
        job: SafetyEmailJob,
        now: Instant,
    ): SafetyEmail? {
        val share = job.share
        if (!job.contactActive) return null
        // "They're OK" still goes out after the night ended; nothing else does.
        if (job.kind != SafetyEmailKind.RESOLVED && !share.isLive(now)) return null
        // An overdue email is stale once they checked in for that due time.
        if (job.kind == SafetyEmailKind.OVERDUE && job.dueFor != share.checkInDueAt) return null
        val to = crypto.open(job.contactId, SafetyContactCrypto.FIELD_EMAIL, job.emailSealed, job.keyVersion) ?: return null
        val token = crypto.open(job.contactId, SafetyContactCrypto.FIELD_TOKEN, job.tokenSealed, job.keyVersion) ?: return null
        val link = "$linkBaseUrl/safety/$token"
        val zone = share.zone
        return when (job.kind) {
            SafetyEmailKind.INVITE ->
                SafetyEmail(
                    to = to,
                    subject = SafetyEmailWording.inviteSubject(share.displayName),
                    body =
                        SafetyEmailWording.inviteBody(
                            name = share.displayName,
                            dueLabel = SafetyCheckInRules.timeLabel(share.checkInDueAt, zone),
                            link = link,
                            areaShared = share.shareArea,
                        ),
                )
            SafetyEmailKind.OVERDUE ->
                SafetyEmail(
                    to = to,
                    subject = SafetyEmailWording.overdueSubject(share.displayName),
                    body =
                        SafetyEmailWording.overdueBody(
                            name = share.displayName,
                            dueLabel = SafetyCheckInRules.timeLabel(share.checkInDueAt, zone),
                            message = SafetyCheckInRules.MESSAGE_KEYS[share.messageKey] ?: return null,
                            link = link,
                        ),
                )
            SafetyEmailKind.RESOLVED ->
                SafetyEmail(
                    to = to,
                    subject = SafetyEmailWording.resolvedSubject(share.displayName),
                    body = SafetyEmailWording.resolvedBody(share.displayName, SafetyCheckInRules.timeLabel(share.lastCheckInAt, zone), link),
                )
            else -> null
        }?.copy(fromName = senderName)
    }

    private fun selfPayload(claim: SafetyDueClaim): Map<String, String> =
        mapOf(
            "target" to SafetyCheckInService.SAFETY_DEEP_LINK_TARGET,
            "shareId" to claim.shareId.toString(),
            "dueAt" to claim.dueAt.toString(),
        )

    private fun retryDelay(attempts: Int): Duration = Duration.ofSeconds(minOf(300L, 15L * (1L shl (attempts - 1).coerceIn(0, 5))))

    private companion object {
        const val BATCH = 100
        const val MAX_EMAIL_ATTEMPTS = 5
        val STALE_SENDING: Duration = Duration.ofMinutes(5)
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
                                    "Safety check-in: {} reminded, {} overdue, {} expired, {} purged, emails {} sent / {} skipped / {} retried",
                                    summary.reminded,
                                    summary.overdue,
                                    summary.expired,
                                    summary.purged,
                                    summary.emailsSent,
                                    summary.emailsSkipped,
                                    summary.emailsRetried,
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
