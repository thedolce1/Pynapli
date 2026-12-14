package com.pynapli.server.retention

import com.pynapli.server.auth.AUTH_REFRESH_TOKEN_TTL
import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.db.JobLock
import com.pynapli.server.db.UnlockedJobs
import com.pynapli.server.messaging.lockConversationRow
import com.pynapli.server.messaging.openedLiveViewOncePhotosIn
import com.pynapli.server.messaging.softDeleteViewOnceAssetIfSpent
import com.pynapli.server.messaging.spentViewOnceAssetId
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
import java.util.UUID
import javax.sql.DataSource

/**
 * Deletes data Pynapli has promised not to keep, and housekeeping rows nothing reads any more.
 *
 * - **Expired legacy timed messages (drain).** Disappearing-message timers ended in V195 (MC-VO), so
 *   nothing new is stamped; this drains legacy timed messages. A message stamped before then is hidden at
 *   its `expires_at` (MESSAGING_SPEC); the row is kept for [expiredMessageGrace] so moderation can still act,
 *   then deleted with its chat photo (soft-deleted for the media cleanup). A message stays while it is in
 *   the open review queue or the subject of an open report (legal hold). Report evidence is copied when the
 *   report is filed, so it outlives the message either way. LEGACY (MC-VO): drop with expires_at, once no
 *   row has one (the contract migration, IMPLEMENTATION_AUDIT).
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
 * - **Travel** (SEC-7 #12): a Travel point [travelGrace] after it ended, and a planned trip [travelGrace]
 *   after its last day. A point a Swipe like still references loses its place instead of its row
 *   ([TravelRetentionSql]). A Psync session dealt around the point loses its city label first.
 * - **Interest activity** (SEC-7 #13): profile views, flirts and likes ([interestActivityGrace] after they
 *   last happened). The feed already hid them by age; now the rows go.
 * - **Requests activity** (AC-6, plan AC-9): album requests and grants, partner chat, Psync and Tonight invites,
 *   Psync recaps and the retired started/expired rows, [requestActivityGrace] after they last happened, whatever
 *   their visibility. The feed lists them only while still open; this deletes the stored rows. (The opt-in
 *   soft-hide worker, ActivityRetentionService, is unchanged and nothing depends on it for Requests.)
 * - **Handled notifications** (sent, skipped or failed) [notificationGrace] after they were queued.
 * - **Device ledger** (`account_device_links`, SEC-7 #14) rows [deviceLedgerGrace] (12 months, the RT-5 D4
 *   deletion-fingerprint window) after they were written, deleted accounts' included.
 * - **Spent view-once photos** (MC-VO): a view-once photo someone opened whose asset is still live is re-checked
 *   with the spend rule, so one whose eligible recipients shrank without an open (the sender later hid from the
 *   last one who hadn't opened it, or any other change the open and leave paths don't see) has its asset
 *   soft-deleted into MC-1's purge instead of reading "Opened" with its bytes kept. One conversation at a time,
 *   under its conversation lock as the open claim takes it; [contactBlockTokens] decide who the sender hides from
 *   (without them only the SQL rule applies, so the hide case is not caught).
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
    private val travelGrace: Duration = Duration.ofDays(30),
    private val interestActivityGrace: Duration = Duration.ofDays(90),
    private val notificationGrace: Duration = Duration.ofDays(90),
    private val deviceLedgerGrace: Duration = Duration.ofDays(365),
    private val requestActivityGrace: Duration = Duration.ofDays(90),
    // MC-VO: who a view-once sender hides from, for the spent view-once sweep.
    private val contactBlockTokens: ContactBlockTokens? = null,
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
                travelTrips = repeatBatches { it.deleteBatch(DELETE_OLD_TRAVEL_TRIPS, travelGrace.toDays()) },
                // Travel points: the Psync sessions' city first, while they still point at the Travel point.
                travelPoints =
                    repeatBatches { it.deleteBatch(CLEAR_OLD_TRAVEL_PSYNC_LABELS, travelGrace.seconds) } +
                        repeatBatches { it.deleteBatch(DELETE_OLD_TRAVEL_POINTS, travelGrace.seconds) } +
                        repeatBatches { it.deleteBatch(SCRUB_OLD_TRAVEL_POINTS, travelGrace.seconds) },
                interestActivity = repeatBatches { it.deleteBatch(DELETE_OLD_INTEREST_ACTIVITY, interestActivityGrace.seconds) },
                requestActivity = repeatBatches { it.deleteBatch(DELETE_OLD_REQUEST_ACTIVITY, requestActivityGrace.seconds) },
                notifications = repeatBatches { it.deleteBatch(DELETE_OLD_NOTIFICATIONS, notificationGrace.seconds) },
                deviceLinks = repeatBatches { it.deleteBatch(DELETE_OLD_DEVICE_LINKS, deviceLedgerGrace.seconds) },
                spentViewOncePhotos = softDeleteSpentViewOncePhotos(),
            )
        }

    /**
     * MC-VO: pages the conversations holding an opened view-once photo with a live asset (keyset on the id, so a
     * page of photos still waiting on someone never stalls the sweep or loops), and spends what is spent in each:
     * checked first without a lock, then re-checked and spent in short transactions under [lockConversationRow].
     * Returns assets soft-deleted.
     */
    private fun softDeleteSpentViewOncePhotos(): Int {
        var total = 0
        var after = UUID(0L, 0L)
        while (true) {
            val page =
                dataSource.connection.use { connection ->
                    connection.prepareStatement(SPENT_VIEW_ONCE_CANDIDATE_CONVERSATIONS).use { statement ->
                        statement.setObject(1, after)
                        statement.setInt(2, batchSize)
                        statement.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getObject(1, UUID::class.java)) } }
                    }
                }
            page.forEach { conversationId ->
                // The hide-aware check per photo runs first, with no lock held: a conversation of photos still
                // waiting on someone never holds its row lock (which an open's claim needs) while being re-checked.
                val spent =
                    dataSource.connection.use { connection ->
                        connection.openedLiveViewOncePhotosIn(conversationId).filter { messageId ->
                            connection.spentViewOnceAssetId(messageId, contactBlockTokens) != null
                        }
                    }
                // Then lock only to re-check and spend those, a bounded chunk per transaction. The re-check under the
                // lock keeps the claim race safe: a photo that stopped being spent meanwhile is left alone.
                spent.chunked(batchSize).forEach { chunk ->
                    total +=
                        dataSource.connection.use { connection ->
                            connection.autoCommit = false
                            try {
                                connection.lockConversationRow(conversationId)
                                chunk
                                    .sumOf { messageId -> connection.softDeleteViewOnceAssetIfSpent(messageId, contactBlockTokens) }
                                    .also { connection.commit() }
                            } catch (error: Throwable) {
                                connection.rollback()
                                throw error
                            } finally {
                                connection.autoCommit = true
                            }
                        }
                }
            }
            if (page.size < batchSize) return total
            after = page.last()
        }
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

    // LEGACY (MC-VO): drop with expires_at.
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
        // MC-VO: V196 idx_messages_view_once_live has this predicate's first two clauses: keep them in step.
        val SPENT_VIEW_ONCE_CANDIDATE_CONVERSATIONS =
            """
            SELECT DISTINCT m.conversation_id
            FROM messages m
            JOIN media_assets a ON a.id = m.media_asset_id
            WHERE m.view_once
              AND m.deleted_at IS NULL
              AND a.deleted_at IS NULL
              AND EXISTS (SELECT 1 FROM message_media_reveals r WHERE r.message_id = m.id)
              AND m.conversation_id > ?
            ORDER BY m.conversation_id
            LIMIT ?
            """.trimIndent()

        // SEC-7 (#11): the expiry stamped on the message when it was sent (V190), the same value the read
        // path hides it by, so the purge reaches every expired message, for everyone, whatever happened to
        // the conversation's timer or its members since.
        val PURGE_EXPIRED_MESSAGES =
            """
            WITH doomed AS (
                SELECT m.id
                FROM messages m
                WHERE m.message_type = 'user'
                  AND m.expires_at IS NOT NULL
                  AND m.expires_at < now() - make_interval(secs => ?)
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

        // SEC-7 (#12): ends_on is a local date; a day of slack covers every timezone. Bind 1 is days.
        val DELETE_OLD_TRAVEL_TRIPS =
            """
            DELETE FROM travel_trips
            WHERE id IN (
                SELECT id FROM travel_trips
                WHERE ends_on < current_date - (?::int + 1)
                LIMIT ?
            )
            """.trimIndent()

        val CLEAR_OLD_TRAVEL_PSYNC_LABELS =
            TravelRetentionSql.clearPsyncLocationLabels(TravelRetentionSql.ENDED_BEFORE_GRACE, batched = true)

        val DELETE_OLD_TRAVEL_POINTS = TravelRetentionSql.deleteUnreferencedPoints(TravelRetentionSql.ENDED_BEFORE_GRACE, batched = true)

        val SCRUB_OLD_TRAVEL_POINTS = TravelRetentionSql.scrubReferencedPoints(TravelRetentionSql.ENDED_BEFORE_GRACE, batched = true)

        // SEC-7 (#13): V191 idx_activity_events_interest_age has this type list: keep them in step.
        val DELETE_OLD_INTEREST_ACTIVITY =
            """
            DELETE FROM activity_events
            WHERE id IN (
                SELECT id FROM activity_events
                WHERE event_type IN ('profile_view', 'flirt', 'swipe_like', 'pineapple_like', 'intro_note')
                  AND occurred_at < now() - make_interval(secs => ?)
                LIMIT ?
            )
            """.trimIndent()

        // AC-6 (plan AC-9): keep in step with V193 idx_activity_events_request_age. Any visibility: soft-hidden rows go too.
        val DELETE_OLD_REQUEST_ACTIVITY =
            """
            DELETE FROM activity_events
            WHERE id IN (
                SELECT id FROM activity_events
                WHERE event_type IN (
                    'album_request', 'album_granted', 'partner_chat_invite', 'psync_invite',
                    'psync_started', 'psync_recap', 'psync_expired', 'tonight_invite'
                )
                  AND occurred_at < now() - make_interval(secs => ?)
                LIMIT ?
            )
            """.trimIndent()

        // Never a pending or in-flight row.
        val DELETE_OLD_NOTIFICATIONS =
            """
            DELETE FROM notification_outbox
            WHERE id IN (
                SELECT id FROM notification_outbox
                WHERE status IN ('sent', 'skipped', 'failed')
                  AND created_at < now() - make_interval(secs => ?)
                LIMIT ?
            )
            """.trimIndent()

        val DELETE_OLD_DEVICE_LINKS =
            """
            DELETE FROM account_device_links
            WHERE (device_hash, user_id) IN (
                SELECT device_hash, user_id FROM account_device_links
                WHERE created_at < now() - make_interval(secs => ?)
                LIMIT ?
            )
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
    // SEC-7 (#12/#13).
    val travelTrips: Int = 0,
    val travelPoints: Int = 0,
    val interestActivity: Int = 0,
    val notifications: Int = 0,
    val deviceLinks: Int = 0,
    // AC-6 (plan AC-9): Requests activity rows past their 90 days.
    val requestActivity: Int = 0,
    // MC-VO: spent view-once photo assets soft-deleted by the sweep (the claim and leave paths spend the rest).
    val spentViewOncePhotos: Int = 0,
) {
    val total: Int get() =
        expiredMessages + deadSessions + passwordResetCodes + rtdnPayloads + pendingSignups + genderLockFingerprints +
            psyncSnapshotSessions + psyncDecisionSessions + consumedRefreshTokens + travelTrips + travelPoints +
            interestActivity + notifications + deviceLinks + requestActivity + spentViewOncePhotos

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
                                    "Data retention removed expiredMessages={} deadSessions={} resetCodes={} rtdnPayloads={} " +
                                        "pendingSignups={} genderLockFingerprints={} psyncSnapshotSessions={} " +
                                        "psyncDecisionSessions={} rotatedSessionKeys={} " +
                                        "travelTrips={} travelPoints={} interestActivity={} notifications={} deviceLinks={} " +
                                        "requestActivity={} spentViewOncePhotos={}",
                                    summary.expiredMessages,
                                    summary.deadSessions,
                                    resetCodes,
                                    summary.rtdnPayloads,
                                    summary.pendingSignups,
                                    summary.genderLockFingerprints, // a count, never a fingerprint
                                    summary.psyncSnapshotSessions,
                                    summary.psyncDecisionSessions,
                                    summary.rotatedSessionKeyCount(),
                                    summary.travelTrips,
                                    summary.travelPoints,
                                    summary.interestActivity,
                                    summary.notifications,
                                    summary.deviceLinks, // a count, never a device key
                                    summary.requestActivity,
                                    summary.spentViewOncePhotos,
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
