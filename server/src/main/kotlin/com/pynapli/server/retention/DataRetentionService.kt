package com.pynapli.server.retention

import com.pynapli.server.auth.AUTH_REFRESH_TOKEN_TTL
import com.pynapli.server.db.JobLock
import com.pynapli.server.db.UnlockedJobs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.time.Duration
import javax.sql.DataSource

/**
 * Deletes data Pynapli has promised not to keep, and housekeeping rows nothing reads any more.
 *
 * - **Expired disappearing messages.** A conversation timer hides `user` messages at once
 *   (MESSAGING_SPEC); the rows are kept for [expiredMessageGrace] so moderation can still act, then
 *   deleted with their chat photo (soft-deleted for the media cleanup). A message stays while it
 *   is in the open review queue or the subject of an open report (legal hold). Report evidence is
 *   copied when the report is filed, so it outlives the message either way.
 * - **Dead sessions** revoked or past refresh expiry for [deadSessionGrace] (kept that long so the
 *   signed-in-devices history and abuse investigations still see them).
 * - **Password reset codes** expired or used more than a day ago.
 * - **Consumed refresh tokens** (V175, SEC-1 reuse detection) older than the refresh-token lifetime: a
 *   token that old would be refused as expired anyway, so detection loses nothing. Without this a
 *   session that keeps rotating kept every token it ever spent (V178 indexes `consumed_at`).
 * - **Pending email sign-ups** past their 24 hours (V118; sign-up writes also sweep a batch).
 * - **Gender lock fingerprints** (V154, S2-4c) past their 12 months: never read once expired.
 * - **Play notification payloads** (`raw_payload`) older than [rtdnPayloadGrace]: the processed
 *   result is kept, the raw purchase JSON is not needed after that.
 * - **Psync card snapshots** (P-5 M11): [psyncCardSnapshotGrace] after a session ended (completed,
 *   expired or cancelled), each dealt card's stored `SwipeCardDto` (name, photos, bio, partner mini) is
 *   cut down to the target id. Nothing reads a snapshot once the session has ended: the recap lists
 *   together matches from `psync_session_matches` and current profiles, and the M12 exclusion, the
 *   refund sweep and P-3b like-back read ids and decisions only.
 * - **Psync decisions and cards** (P-5 M11): [psyncDecisionGrace] after a session ended, its
 *   `psync_session_actions` and `psync_session_cards` rows are deleted. The recap reads the counts
 *   frozen at completion (V163); the M12 exclusion looks back 30 days; P-3b like-back reads the
 *   delivered `swipe_actions` rows, which stay. A session holding a Pineapple Like still owed back
 *   (never delivered, not yet refunded) waits for the refund sweep. The session row, its participants
 *   and its `psync_session_matches` stay (recap, Activity, the together-match pairing).
 *
 * Every step deletes in batches of [batchSize] so a backlog never holds long locks.
 */
class DataRetentionService(
    private val dataSource: DataSource,
    private val expiredMessageGrace: Duration = Duration.ofDays(30),
    private val deadSessionGrace: Duration = Duration.ofDays(30),
    private val rtdnPayloadGrace: Duration = Duration.ofDays(90),
    private val batchSize: Int = 500,
    private val psyncCardSnapshotGrace: Duration = Duration.ofDays(7),
    private val psyncDecisionGrace: Duration = Duration.ofDays(90),
    private val consumedRefreshTokenGrace: Duration = AUTH_REFRESH_TOKEN_TTL,
) {
    suspend fun runOnce(): DataRetentionSummary =
        withContext(Dispatchers.IO) {
            DataRetentionSummary(
                expiredMessages = repeatBatches { it.purgeExpiredMessages() },
                deadSessions = repeatBatches { it.deleteBatch(DELETE_DEAD_SESSIONS, deadSessionGrace.seconds) },
                passwordResetCodes = repeatBatches { it.deleteBatch(DELETE_OLD_RESET_CODES, Duration.ofDays(1).seconds) },
                consumedRefreshTokens = repeatBatches { it.deleteBatch(DELETE_OLD_CONSUMED_REFRESH_TOKENS, consumedRefreshTokenGrace.seconds) },
                rtdnPayloads = repeatBatches { it.deleteBatch(CLEAR_OLD_RTDN_PAYLOADS, rtdnPayloadGrace.seconds) },
                pendingSignups = repeatBatches { it.deleteBatch(DELETE_EXPIRED_PENDING_SIGNUPS, 0L) },
                genderLockFingerprints = repeatBatches { it.deleteBatch(DELETE_EXPIRED_GENDER_LOCK_FINGERPRINTS, 0L) },
                // Decisions first: a session past both windows is purged whole, never minimised first.
                psyncDecisionSessions = repeatBatches { it.deleteBatch(PURGE_OLD_PSYNC_DECISIONS, psyncDecisionGrace.seconds) },
                psyncSnapshotSessions = repeatBatches { it.deleteBatch(MINIMISE_OLD_PSYNC_CARD_SNAPSHOTS, psyncCardSnapshotGrace.seconds) },
            )
        }

    /** Runs [step] until a batch comes back short; each batch is its own transaction. */
    private fun repeatBatches(step: (Connection) -> Int): Int {
        var total = 0
        while (true) {
            val count =
                dataSource.connection.use { connection ->
                    connection.autoCommit = false
                    try {
                        step(connection).also { connection.commit() }
                    } catch (error: Throwable) {
                        connection.rollback()
                        throw error
                    } finally {
                        connection.autoCommit = true
                    }
                }
            total += count
            if (count < batchSize) return total
        }
    }

    private fun Connection.purgeExpiredMessages(): Int {
        val purged =
            prepareStatement(PURGE_EXPIRED_MESSAGES).use { statement ->
                statement.setLong(1, expiredMessageGrace.seconds)
                statement.setInt(2, batchSize)
                statement.executeQuery().use { rs ->
                    buildList { while (rs.next()) add(rs.getObject("media_asset_id") as java.util.UUID?) }
                }
            }
        val photos = purged.filterNotNull().distinct()
        if (photos.isNotEmpty()) {
            prepareStatement(SOFT_DELETE_ORPHANED_CHAT_PHOTOS).use { statement ->
                statement.setArray(1, createArrayOf("uuid", photos.toTypedArray()))
                statement.executeUpdate()
            }
        }
        return purged.size
    }

    private fun Connection.deleteBatch(
        sql: String,
        graceSeconds: Long,
    ): Int =
        prepareStatement(sql).use { statement ->
            statement.setLong(1, graceSeconds)
            statement.setInt(2, batchSize)
            statement.executeUpdate()
        }

    private companion object {
        // The conversation's effective timer is the strictest one among active participants, the
        // same rule the read path uses to hide messages (effectiveExpirySeconds).
        val PURGE_EXPIRED_MESSAGES =
            """
            WITH timers AS (
                SELECT conversation_id, MIN(message_expiry_seconds) AS seconds
                FROM conversation_participants
                WHERE left_at IS NULL
                  AND invitation_status = 'active'
                  AND message_expiry_seconds IS NOT NULL
                GROUP BY conversation_id
            ),
            doomed AS (
                SELECT m.id
                FROM messages m
                JOIN timers t ON t.conversation_id = m.conversation_id
                WHERE m.message_type = 'user'
                  AND m.created_at < now() - make_interval(secs => t.seconds) - make_interval(secs => ?)
                  AND NOT EXISTS (
                      SELECT 1 FROM message_review_queue q
                      WHERE q.message_id = m.id AND q.status = 'open'
                  )
                  AND NOT EXISTS (
                      SELECT 1 FROM safety_reports r
                      WHERE r.target_type = 'message'
                        AND r.target_id = m.id::text
                        AND r.status IN ('open', 'under_review')
                  )
                LIMIT ?
            )
            DELETE FROM messages
            WHERE id IN (SELECT id FROM doomed)
            RETURNING media_asset_id
            """.trimIndent()

        // A chat photo goes with its message unless something else still shows it.
        val SOFT_DELETE_ORPHANED_CHAT_PHOTOS =
            """
            UPDATE media_assets a
            SET deleted_at = now(), updated_at = now()
            WHERE a.id = ANY(?)
              AND a.deleted_at IS NULL
              AND NOT EXISTS (SELECT 1 FROM messages m WHERE m.media_asset_id = a.id)
              AND NOT EXISTS (
                  SELECT 1 FROM media_album_items i
                  WHERE i.media_asset_id = a.id AND i.removed_at IS NULL
              )
            """.trimIndent()

        val DELETE_DEAD_SESSIONS =
            """
            DELETE FROM user_sessions
            WHERE id IN (
                SELECT id FROM user_sessions
                WHERE COALESCE(revoked_at, refresh_expires_at) < now() - make_interval(secs => ?)
                LIMIT ?
            )
            """.trimIndent()

        val DELETE_OLD_RESET_CODES =
            """
            DELETE FROM password_reset_codes
            WHERE id IN (
                SELECT id FROM password_reset_codes
                WHERE COALESCE(consumed_at, expires_at) < now() - make_interval(secs => ?)
                LIMIT ?
            )
            """.trimIndent()

        val DELETE_OLD_CONSUMED_REFRESH_TOKENS =
            """
            DELETE FROM consumed_refresh_tokens
            WHERE token_hash IN (
                SELECT token_hash FROM consumed_refresh_tokens
                WHERE consumed_at < now() - make_interval(secs => ?)
                LIMIT ?
            )
            """.trimIndent()

        val DELETE_EXPIRED_PENDING_SIGNUPS =
            """
            DELETE FROM pending_email_signups
            WHERE id IN (
                SELECT id FROM pending_email_signups
                WHERE expires_at < now() - make_interval(secs => ?)
                LIMIT ?
            )
            """.trimIndent()

        val DELETE_EXPIRED_GENDER_LOCK_FINGERPRINTS =
            """
            DELETE FROM gender_lock_fingerprints
            WHERE id IN (
                SELECT id FROM gender_lock_fingerprints
                WHERE expires_at < now() - make_interval(secs => ?)
                LIMIT ?
            )
            """.trimIndent()

        // Psync P-5 M11, one batch of ended sessions at a time (V163 idx_psync_sessions_retention_minimise and
        // _purge, whose predicates are these WHERE clauses: keep them in step). Each
        // session is marked, so a rerun skips it: idempotent.
        val MINIMISE_OLD_PSYNC_CARD_SNAPSHOTS =
            """
            WITH batch AS (
                SELECT s.id
                FROM psync_sessions s
                WHERE s.status IN ('completed', 'expired', 'cancelled')
                  AND s.decisions_purged_at IS NULL
                  AND s.cards_minimised_at IS NULL
                  AND COALESCE(s.ended_at, s.expires_at) < now() - make_interval(secs => ?)
                ORDER BY COALESCE(s.ended_at, s.expires_at)
                LIMIT ?
                FOR UPDATE OF s SKIP LOCKED
            ),
            minimised AS (
                UPDATE psync_session_cards c
                SET card_snapshot = jsonb_build_object('userId', c.target_user_id::text, 'displayName', '')
                WHERE c.session_id IN (SELECT id FROM batch)
                RETURNING c.id
            )
            UPDATE psync_sessions s
            SET cards_minimised_at = now()
            WHERE s.id IN (SELECT id FROM batch)
            """.trimIndent()

        val PURGE_OLD_PSYNC_DECISIONS =
            """
            WITH batch AS (
                SELECT s.id
                FROM psync_sessions s
                WHERE s.status IN ('completed', 'expired', 'cancelled')
                  AND s.decisions_purged_at IS NULL
                  AND COALESCE(s.ended_at, s.expires_at) < now() - make_interval(secs => ?)
                  -- A spent Pineapple Like never delivered and not yet refunded keeps its row for the refund
                  -- sweep (claimUndeliveredPsyncPineappleRefunds).
                  AND NOT EXISTS (
                      SELECT 1
                      FROM psync_session_actions a
                      WHERE a.session_id = s.id
                        AND a.consumed_inventory_id IS NOT NULL
                        AND NOT EXISTS (
                            SELECT 1 FROM swipe_actions sa
                            WHERE sa.psync_session_id = a.session_id
                              AND sa.actor_user_id = a.actor_user_id
                              AND sa.target_user_id = a.target_user_id
                        )
                  )
                ORDER BY COALESCE(s.ended_at, s.expires_at)
                LIMIT ?
                FOR UPDATE OF s SKIP LOCKED
            ),
            decisions AS (
                DELETE FROM psync_session_actions a
                WHERE a.session_id IN (SELECT id FROM batch)
                RETURNING a.id
            ),
            cards AS (
                DELETE FROM psync_session_cards c
                WHERE c.session_id IN (SELECT id FROM batch)
                RETURNING c.id
            )
            UPDATE psync_sessions s
            SET decisions_purged_at = now(),
                cards_minimised_at = COALESCE(s.cards_minimised_at, now())
            WHERE s.id IN (SELECT id FROM batch)
            """.trimIndent()

        val CLEAR_OLD_RTDN_PAYLOADS =
            """
            UPDATE play_store_rtdn_events
            SET raw_payload = ''
            WHERE id IN (
                SELECT id FROM play_store_rtdn_events
                WHERE raw_payload <> ''
                  AND processing_status NOT IN ('received', 'retry')
                  AND created_at < now() - make_interval(secs => ?)
                LIMIT ?
            )
            """.trimIndent()
    }
}

data class DataRetentionSummary(
    val expiredMessages: Int,
    val deadSessions: Int,
    val passwordResetCodes: Int,
    val rtdnPayloads: Int,
    val pendingSignups: Int = 0,
    val genderLockFingerprints: Int = 0,
    // Psync P-5 M11: sessions whose card snapshots were minimised / whose decisions and cards were deleted.
    val psyncSnapshotSessions: Int = 0,
    val psyncDecisionSessions: Int = 0,
    // SEC-1 review: spent refresh tokens older than the refresh-token lifetime.
    val consumedRefreshTokens: Int = 0,
) {
    val total: Int get() =
        expiredMessages + deadSessions + passwordResetCodes + rtdnPayloads + pendingSignups + genderLockFingerprints +
            psyncSnapshotSessions + psyncDecisionSessions + consumedRefreshTokens

    // Count only: keeps the token-named field out of the log call (SensitiveLoggingGuardTest).
    fun rotatedSessionKeyCount(): Int = consumedRefreshTokens
}

class DataRetentionWorker(
    private val service: DataRetentionService,
    private val intervalMillis: Long,
    private val jobLock: JobLock = UnlockedJobs,
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(DataRetentionWorker::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null

    fun start() {
        if (job != null) return
        job =
            scope.launch {
                while (isActive) {
                    runCatching {
                        jobLock.runExclusive("data-retention") {
                            val summary = service.runOnce()
                            if (summary.total > 0) {
                                val resetCodes = summary.passwordResetCodes // a count, not a secret
                                logger.info(
                                    "Data retention removed expiredMessages={} deadSessions={} resetCodes={} rtdnPayloads={} pendingSignups={} genderLockFingerprints={} psyncSnapshotSessions={} psyncDecisionSessions={} rotatedSessionKeys={}",
                                    summary.expiredMessages,
                                    summary.deadSessions,
                                    resetCodes,
                                    summary.rtdnPayloads,
                                    summary.pendingSignups,
                                    summary.genderLockFingerprints, // a count, never a fingerprint
                                    summary.psyncSnapshotSessions,
                                    summary.psyncDecisionSessions,
                                    summary.rotatedSessionKeyCount(),
                                )
                            }
                        }
                    }.onFailure { error ->
                        logger.warn("Data retention failed", error)
                    }
                    delay(intervalMillis)
                }
            }
    }

    override fun close() {
        scope.cancel()
    }
}
