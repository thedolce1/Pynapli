package com.pynapli.server.safety

import com.pynapli.server.db.inTransaction
import com.pynapli.server.db.withConnection
import com.pynapli.server.profilelink.accountsShareDevice
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/**
 * Risk state and the risk event ledger. Decay (RiskDecayPolicy) is applied lazily: every write first
 * applies whatever decay is due under the account's row lock, and [getState] applies it when due, so
 * the stored score and tier are current whenever this repository hands them out.
 */
class JdbcRiskRepository(
    private val dataSource: DataSource,
    private val clock: Clock = Clock.systemUTC(),
) : RiskRepository {
    override suspend fun recordEvent(
        userId: UUID,
        actorUserId: UUID?,
        source: String,
        reason: String,
        delta: Int,
        metadataJson: String,
        eventIdFactory: () -> UUID,
    ): RiskMutationRecord =
        dataSource.withConnection { connection ->
            connection.inTransaction {
                val now = clock.instant()
                connection.applyDueDecay(userId, now)
                val change = connection.applyDelta(userId, delta, RiskDecayPolicy.isDecayable(source), metadataJson, now)
                val event =
                    connection.insertRiskEvent(
                        id = eventIdFactory(),
                        userId = userId,
                        actorUserId = actorUserId,
                        source = source,
                        reason = reason,
                        delta = change.ledgerDelta,
                        state = change.state,
                        metadataJson = change.metadataJson,
                    )
                connection.commit()
                RiskMutationRecord(event = event, state = change.state)
            }
        }

    override suspend fun recordEventOnce(
        userId: UUID,
        actorUserId: UUID?,
        source: String,
        reason: String,
        delta: Int,
        metadataJson: String,
        eventIdFactory: () -> UUID,
    ): RiskMutationRecord? =
        dataSource.withConnection { connection ->
            connection.inTransaction {
                // The row lock serializes concurrent callers, so the "already recorded?" check below
                // and the insert can't interleave for the same account.
                connection.lockRiskScore(userId)
                if (connection.hasEventWithReason(userId, reason)) {
                    null
                } else {
                    val now = clock.instant()
                    connection.applyDueDecay(userId, now)
                    val change = connection.applyDelta(userId, delta, RiskDecayPolicy.isDecayable(source), metadataJson, now)
                    val event =
                        connection.insertRiskEvent(
                            id = eventIdFactory(),
                            userId = userId,
                            actorUserId = actorUserId,
                            source = source,
                            reason = reason,
                            delta = change.ledgerDelta,
                            state = change.state,
                            metadataJson = change.metadataJson,
                        )
                    RiskMutationRecord(event = event, state = change.state)
                }
            }
        }

    override suspend fun recordEventUnlessRecorded(
        userId: UUID,
        actorUserId: UUID?,
        source: String,
        reason: String,
        delta: Int,
        metadataJson: String,
        metadataKey: String?,
        metadataValue: String?,
        within: Duration?,
        eventIdFactory: () -> UUID,
    ): RiskMutationRecord? =
        dataSource.withConnection { connection ->
            connection.inTransaction {
                // The row lock serializes concurrent callers, as in recordEventOnce.
                connection.lockRiskScore(userId)
                val now = clock.instant()
                if (connection.hasMatchingEvent(userId, reason, metadataKey, metadataValue, within?.let { now.minus(it) })) {
                    null
                } else {
                    connection.applyDueDecay(userId, now)
                    val change = connection.applyDelta(userId, delta, RiskDecayPolicy.isDecayable(source), metadataJson, now)
                    val event =
                        connection.insertRiskEvent(
                            id = eventIdFactory(),
                            userId = userId,
                            actorUserId = actorUserId,
                            source = source,
                            reason = reason,
                            delta = change.ledgerDelta,
                            state = change.state,
                            metadataJson = change.metadataJson,
                        )
                    RiskMutationRecord(event = event, state = change.state)
                }
            }
        }

    private fun Connection.hasMatchingEvent(
        userId: UUID,
        reason: String,
        metadataKey: String?,
        metadataValue: String?,
        since: Instant?,
    ): Boolean =
        prepareStatement(
            """
            SELECT EXISTS (
                SELECT 1
                FROM account_risk_events
                WHERE user_id = ?
                  AND reason = ?
                  AND (CAST(? AS text) IS NULL OR metadata ->> CAST(? AS text) = CAST(? AS text))
                  AND (CAST(? AS timestamptz) IS NULL OR created_at >= CAST(? AS timestamptz))
            )
            """.trimIndent(),
        ).use { statement ->
            val sinceTs = since?.let { Timestamp.from(it) }
            statement.setObject(1, userId)
            statement.setString(2, reason)
            statement.setString(3, metadataKey)
            statement.setString(4, metadataKey)
            statement.setString(5, metadataValue)
            statement.setTimestamp(6, sinceTs)
            statement.setTimestamp(7, sinceTs)
            statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
        }

    /** The new state, and the delta and metadata the ledger row should carry for it. */
    private class AppliedChange(
        val state: AccountRiskStateRecord,
        val ledgerDelta: Int,
        val metadataJson: String,
    )

    /**
     * Applies [delta] through [upsertRiskState]. The ledger keeps the requested delta, as it always
     * has, unless the admin floor limited a reduction: then it records the delta actually applied
     * (possibly 0), so `delta` and `score_after` agree, and the metadata carries the requested delta
     * and the floor. Must run inside a transaction: the row is locked before it is read.
     */
    private fun Connection.applyDelta(
        userId: UUID,
        delta: Int,
        decayable: Boolean,
        metadataJson: String,
        now: Instant,
    ): AppliedChange {
        val before = if (delta < 0) selectStoredRiskState(userId, forUpdate = true) else null
        val state = upsertRiskState(userId, delta, decayable, now)
        val floor = before?.adminFloorScore
        if (before == null || floor == null) return AppliedChange(state, delta, metadataJson)
        val applied = state.score - before.record.score
        val withoutFloor = maxOf(delta, -before.record.score)
        if (applied == withoutFloor) return AppliedChange(state, delta, metadataJson)
        return AppliedChange(
            state = state,
            ledgerDelta = applied,
            metadataJson =
                metadataJson.withJsonFields(
                    "\"requestedDelta\":$delta,\"adminFloorScore\":$floor,\"limitedByAdminFloor\":true",
                ),
        )
    }

    private fun Connection.hasEventWithReason(
        userId: UUID,
        reason: String,
    ): Boolean =
        prepareStatement("SELECT EXISTS (SELECT 1 FROM account_risk_events WHERE user_id = ? AND reason = ?)").use { statement ->
            statement.setObject(1, userId)
            statement.setString(2, reason)
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getBoolean(1)
            }
        }

    override suspend fun recordReportEvent(
        userId: UUID,
        reporterUserId: UUID,
        reason: String,
        requestedDelta: Int,
        metadataJson: String,
        policy: ReportScoringPolicy,
        eventIdFactory: () -> UUID,
    ): RiskMutationRecord =
        dataSource.withConnection { connection ->
            connection.inTransaction {
                // Decay first, so the policy judges the report against the current score.
                val now = clock.instant()
                connection.applyDueDecay(userId, now)
                // Lock the account's risk row first so concurrent reports are judged one at a time.
                val currentScore = connection.lockRiskScore(userId)
                val windowSeconds = policy.window.seconds
                val duplicate = connection.hasRecentReportEvent(userId, reporterUserId, reason, windowSeconds)
                // RT-4 (R8): only a qualified reporter's report adds points (an underage report always does),
                // and reporters on one device count once.
                val qualification = connection.reporterQualification(reporterUserId, userId, policy.reporterMinTenure.seconds)
                val qualifiedReporter = qualification != ReporterQualification.NONE
                val countsTowardRisk = policy.countsTowardRisk(reason, qualifiedReporter)
                // RT-4 review: a report that counts only through the tenure path (no contact, not underage).
                // At most one such reporter counts toward the quarantine minimum.
                val tenureOnly =
                    countsTowardRisk && qualification == ReporterQualification.TENURE && reason !in policy.alwaysCountedReasons
                val distinctReporters =
                    connection.distinctRecentReporters(
                        userId = userId,
                        countingReporterUserId = reporterUserId.takeIf { countsTowardRisk },
                        countingReporterTenureOnly = tenureOnly,
                        windowSeconds = windowSeconds,
                        policy = policy,
                    )
                val policyCounted = policy.countedDelta(currentScore, requestedDelta, duplicate, distinctReporters, countsTowardRisk)
                // RT-4 review: one reporter's points against one person stop at their largest single report.
                val reporterPriorCounted = connection.reporterCountedPoints(userId, reporterUserId, windowSeconds)
                val counted = policy.reporterCapped(policyCounted, reporterPriorCounted)
                val state =
                    connection.upsertRiskState(userId, counted, RiskDecayPolicy.isDecayable(RiskService.SOURCE_REPORT), now)
                val event =
                    connection.insertRiskEvent(
                        id = eventIdFactory(),
                        userId = userId,
                        actorUserId = reporterUserId,
                        source = RiskService.SOURCE_REPORT,
                        reason = reason,
                        delta = counted,
                        state = state,
                        metadataJson =
                            metadataJson.withJsonFields(
                                "\"requestedDelta\":$requestedDelta,\"countedDelta\":$counted," +
                                    "\"duplicate\":$duplicate,\"distinctReporters\":$distinctReporters," +
                                    "\"qualifiedReporter\":$qualifiedReporter,\"$COUNTS_TOWARD_RISK_KEY\":$countsTowardRisk," +
                                    "\"qualifiedBy\":\"${qualification.metadataValue}\",\"$TENURE_ONLY_KEY\":$tenureOnly," +
                                    "\"reporterPriorCounted\":$reporterPriorCounted",
                            ),
                    )
                connection.commit()
                RiskMutationRecord(event = event, state = state)
            }
        }

    private fun Connection.lockRiskScore(userId: UUID): Int {
        prepareStatement("INSERT INTO account_risk_states (user_id) VALUES (?) ON CONFLICT (user_id) DO NOTHING").use { statement ->
            statement.setObject(1, userId)
            statement.executeUpdate()
        }
        return prepareStatement("SELECT score FROM account_risk_states WHERE user_id = ? FOR UPDATE").use { statement ->
            statement.setObject(1, userId)
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }
    }

    private fun Connection.hasRecentReportEvent(
        userId: UUID,
        reporterUserId: UUID,
        reason: String,
        windowSeconds: Long,
    ): Boolean =
        prepareStatement(
            """
            SELECT EXISTS (
                SELECT 1
                FROM account_risk_events
                WHERE user_id = ?
                  AND source = '${RiskService.SOURCE_REPORT}'
                  AND actor_user_id = ?
                  AND reason = ?
                  AND created_at > now() - make_interval(secs => ?::double precision)
            )
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, userId)
            statement.setObject(2, reporterUserId)
            statement.setString(3, reason)
            statement.setLong(4, windowSeconds)
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getBoolean(1)
            }
        }

    /**
     * Distinct reporters whose reports of [userId] in the window count toward risk, plus
     * [countingReporterUserId] (this report, when it counts), as the quarantine minimum sees them. RT-4
     * (R8): a report event that did not count (`countsTowardRisk` false in its metadata) is left out;
     * events from before RT-4 carry no flag and count, as they did. RT-4 review: reporters are grouped
     * before counting, and a group counts once:
     * - reporters that share a device (signup device hash or session device id, [accountsShareDevice]);
     * - reporters with an active partner link between them (a "couple" one person may run);
     * - every reporter with no device record at all (no signup device hash, no session device id), as one
     *   bucket: a client that sends no device id can't make a new reporter per account.
     * A group whose reporters all counted only through the tenure path is tenure-only, and at most
     * [ReportScoringPolicy.maxTenureOnlyReporters] of those count.
     */
    private fun Connection.distinctRecentReporters(
        userId: UUID,
        countingReporterUserId: UUID?,
        countingReporterTenureOnly: Boolean,
        windowSeconds: Long,
        policy: ReportScoringPolicy,
    ): Int {
        // Reporter -> whether every counting report of theirs in the window was tenure-only.
        val reporters =
            prepareStatement(
                """
                SELECT actor_user_id,
                       bool_and(COALESCE(metadata ->> '$TENURE_ONLY_KEY', 'false') = 'true') AS tenure_only
                FROM account_risk_events
                WHERE user_id = ?
                  AND source = '${RiskService.SOURCE_REPORT}'
                  AND actor_user_id IS NOT NULL
                  AND created_at > now() - make_interval(secs => ?::double precision)
                  AND COALESCE(metadata ->> '$COUNTS_TOWARD_RISK_KEY', 'true') = 'true'
                GROUP BY actor_user_id
                ORDER BY actor_user_id
                LIMIT $MAX_REPORTERS_COMPARED
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, userId)
                statement.setLong(2, windowSeconds)
                statement.executeQuery().use { rs ->
                    val byReporter = linkedMapOf<UUID, Boolean>()
                    while (rs.next()) byReporter[rs.getObject(1, UUID::class.java)] = rs.getBoolean(2)
                    byReporter
                }
            }
        if (countingReporterUserId != null) {
            reporters[countingReporterUserId] = (reporters[countingReporterUserId] ?: true) && countingReporterTenureOnly
        }
        if (reporters.isEmpty()) return 0

        val ids = reporters.keys.toList()
        val withDevice = reportersWithDeviceRecord(ids)
        val linkedPairs = activelyLinkedPairs(ids)
        val parent = IntArray(ids.size) { it }

        fun root(index: Int): Int {
            var current = index
            while (parent[current] != current) current = parent[current]
            return current
        }
        for (i in ids.indices) {
            for (j in i + 1 until ids.size) {
                val a = ids[i]
                val b = ids[j]
                val sameGroup =
                    when {
                        a !in withDevice && b !in withDevice -> true
                        (a to b) in linkedPairs || (b to a) in linkedPairs -> true
                        a in withDevice && b in withDevice -> accountsShareDevice(a, b)
                        else -> false
                    }
                if (sameGroup) parent[root(i)] = root(j)
            }
        }
        val groups = ids.indices.groupBy { root(it) }.values
        val tenureOnlyGroups = groups.count { members -> members.all { reporters.getValue(ids[it]) } }
        return policy.quarantineReporterCount(fullReporters = groups.size - tenureOnlyGroups, tenureOnlyReporters = tenureOnlyGroups)
    }

    /** RT-4 review: which of [userIds] have any device record (a signup device hash or a session device id). */
    private fun Connection.reportersWithDeviceRecord(userIds: List<UUID>): Set<UUID> =
        prepareStatement(
            """
            SELECT u.id
            FROM unnest(?::uuid[]) AS u(id)
            WHERE EXISTS (SELECT 1 FROM account_device_links d WHERE d.user_id = u.id)
               OR EXISTS (
                      SELECT 1
                      FROM user_sessions s
                      WHERE s.user_id = u.id
                        AND s.device_id IS NOT NULL
                        AND btrim(s.device_id) <> ''
                  )
            """.trimIndent(),
        ).use { statement ->
            statement.setArray(1, createArrayOf("uuid", userIds.toTypedArray()))
            statement.executeQuery().use { rs ->
                buildSet {
                    while (rs.next()) add(rs.getObject(1, UUID::class.java))
                }
            }
        }

    /** RT-4 review: active partner links among [userIds], as (user, linked user) pairs. */
    private fun Connection.activelyLinkedPairs(userIds: List<UUID>): Set<Pair<UUID, UUID>> {
        if (userIds.size < 2) return emptySet()
        return prepareStatement(
            """
            SELECT user_id, linked_user_id
            FROM user_profile_links
            WHERE status = 'active'
              AND unlinked_at IS NULL
              AND user_id = ANY(?::uuid[])
              AND linked_user_id = ANY(?::uuid[])
            """.trimIndent(),
        ).use { statement ->
            val array = createArrayOf("uuid", userIds.toTypedArray())
            statement.setArray(1, array)
            statement.setArray(2, array)
            statement.executeQuery().use { rs ->
                buildSet {
                    while (rs.next()) add(rs.getObject(1, UUID::class.java) to rs.getObject(2, UUID::class.java))
                }
            }
        }
    }

    /** RT-4 review: the points [reporterUserId]'s reports of [userId] already added in the window. */
    private fun Connection.reporterCountedPoints(
        userId: UUID,
        reporterUserId: UUID,
        windowSeconds: Long,
    ): Int =
        prepareStatement(
            """
            SELECT COALESCE(sum(delta), 0)
            FROM account_risk_events
            WHERE user_id = ?
              AND source = '${RiskService.SOURCE_REPORT}'
              AND actor_user_id = ?
              AND created_at > now() - make_interval(secs => ?::double precision)
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, userId)
            statement.setObject(2, reporterUserId)
            statement.setLong(3, windowSeconds)
            statement.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }

    /**
     * RT-4 (R8): how [reporterUserId] may move [reportedUserId]'s risk score with a report.
     * [ReporterQualification.CONTACT]: prior contact that the reported person took part in (a match; a
     * message from them, visible, that the reporter could read as a participant: never as a pending or
     * declined invitee, never from before an invited reporter joined or after they left, RT-4 review; a
     * like, Pineapple Like, Spark, album request or grant, or match event from them to the reporter).
     * [ReporterQualification.TENURE]: an account at least [minTenureSeconds] old with photo verification,
     * not itself in quarantine or terminate (RT-4 review). The reporter's own message, like or profile view
     * doesn't count: a throwaway can make those alone.
     */
    private fun Connection.reporterQualification(
        reporterUserId: UUID,
        reportedUserId: UUID,
        minTenureSeconds: Long,
    ): ReporterQualification =
        prepareStatement(
            """
            SELECT EXISTS (
                       SELECT 1
                       FROM users u
                       JOIN profiles p ON p.user_id = u.id
                       WHERE u.id = ?
                         AND u.created_at <= now() - make_interval(secs => ?::double precision)
                         AND p.face_photo_verified_at IS NOT NULL
                         AND NOT EXISTS (
                                 SELECT 1
                                 FROM account_risk_states rs
                                 WHERE rs.user_id = u.id
                                   AND rs.tier IN ('quarantine', 'terminate')
                             )
                   ) AS tenure,
                   EXISTS (
                       SELECT 1
                       FROM matches m
                       WHERE (m.user_a = ? AND m.user_b = ?)
                          OR (m.user_a = ? AND m.user_b = ?)
                   )
                OR EXISTS (
                       SELECT 1
                       FROM messages msg
                       JOIN conversation_participants cp
                         ON cp.conversation_id = msg.conversation_id
                        AND cp.user_id = ?
                       JOIN conversation_participants tp
                         ON tp.conversation_id = msg.conversation_id
                        AND tp.user_id = msg.sender_user_id
                       WHERE msg.sender_user_id = ?
                         AND msg.message_type = 'user'
                         AND msg.moderation_status = 'visible'
                         -- The reporter could read it (RT-1's history window, but keeping contact that
                         -- already happened before they left).
                         AND cp.invitation_status NOT IN ('invited', 'declined')
                         AND (cp.invited_at IS NULL OR msg.created_at >= cp.joined_at)
                         AND (cp.left_at IS NULL OR msg.created_at < cp.left_at)
                         -- The reported person sent it as a participant, never as a pending invitee.
                         AND tp.invitation_status NOT IN ('invited', 'declined')
                   )
                OR EXISTS (
                       SELECT 1
                       FROM activity_events ae
                       WHERE ae.actor_user_id = ?
                         AND ae.recipient_user_id = ?
                         -- Allow-list: only acts the reported person aimed at the reporter. Never a profile
                         -- view, a Tonight or Psync broadcast, or anything a stranger can trigger alone.
                         AND ae.event_type IN (
                             'flirt', 'swipe_like', 'pineapple_like', 'intro_note', 'album_request', 'album_granted', 'match'
                         )
                   ) AS contact
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, reporterUserId)
            statement.setLong(2, minTenureSeconds)
            statement.setObject(3, reporterUserId)
            statement.setObject(4, reportedUserId)
            statement.setObject(5, reportedUserId)
            statement.setObject(6, reporterUserId)
            statement.setObject(7, reporterUserId)
            statement.setObject(8, reportedUserId)
            statement.setObject(9, reportedUserId)
            statement.setObject(10, reporterUserId)
            statement.executeQuery().use { rs ->
                when {
                    !rs.next() -> ReporterQualification.NONE
                    rs.getBoolean("contact") -> ReporterQualification.CONTACT
                    rs.getBoolean("tenure") -> ReporterQualification.TENURE
                    else -> ReporterQualification.NONE
                }
            }
        }

    /** RT-4 review: how a reporter qualified (contact wins over tenure), written to the event metadata. */
    private enum class ReporterQualification(
        val metadataValue: String,
    ) {
        CONTACT("contact"),
        TENURE("tenure"),
        NONE("none"),
    }

    override suspend fun getState(userId: UUID): AccountRiskStateRecord? =
        dataSource.withConnection { connection ->
            val now = clock.instant()
            val stored = connection.selectStoredRiskState(userId, forUpdate = false) ?: return@withConnection null
            if (stored.decayStep(now) == null) {
                // Hot path: nothing due, one plain read and no lock.
                stored.record
            } else {
                connection.inTransaction {
                    connection.applyDueDecay(userId, now)
                    connection.selectStoredRiskState(userId, forUpdate = false)?.record
                }
            }
        }

    /** The stored row plus its decay bookkeeping, which stays inside this repository. */
    private class StoredRiskState(
        val record: AccountRiskStateRecord,
        val decayablePoints: Int,
        val decayAnchorAt: Instant?,
        val adminFloorScore: Int?,
    ) {
        // Clamped to the score: some writers (and test fixtures) set the score directly.
        val usableDecayablePoints: Int get() = minOf(decayablePoints, record.score).coerceAtLeast(0)

        fun decayStep(now: Instant): RiskDecayPolicy.Step? = RiskDecayPolicy.step(usableDecayablePoints, decayAnchorAt, now)
    }

    private fun Connection.selectStoredRiskState(
        userId: UUID,
        forUpdate: Boolean,
    ): StoredRiskState? =
        prepareStatement(
            """
            SELECT user_id,
                   score,
                   tier,
                   last_event_at,
                   last_reviewed_at,
                   updated_at,
                   decayable_points,
                   decay_anchor_at,
                   admin_floor_score
            FROM account_risk_states
            WHERE user_id = ?
            ${if (forUpdate) "FOR UPDATE" else ""}
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, userId)
            statement.executeQuery().use { rs ->
                if (rs.next()) {
                    StoredRiskState(
                        record = rs.toRiskStateRecord(),
                        decayablePoints = rs.getInt("decayable_points"),
                        decayAnchorAt = rs.getTimestampOrNull("decay_anchor_at")?.toInstant(),
                        adminFloorScore = rs.getInt("admin_floor_score").takeUnless { rs.wasNull() },
                    )
                } else {
                    null
                }
            }
        }

    /**
     * Applies the decay due at [now] to the decayable part of the score, recomputes the tier from the
     * new score and writes a `decay.minor` ledger event. Must run inside a transaction: the row is
     * locked first, so concurrent callers apply each interval's decay exactly once (the second one
     * waits, then reads the advanced anchor and finds nothing due). A no-op when nothing is due.
     */
    private fun Connection.applyDueDecay(
        userId: UUID,
        now: Instant,
    ) {
        val stored = selectStoredRiskState(userId, forUpdate = true) ?: return
        val step = stored.decayStep(now) ?: return
        val decayedScore = "(account_risk_states.score - payload.points)"
        val state =
            prepareStatement(
                """
                WITH payload AS (
                    SELECT ?::integer AS points
                )
                UPDATE account_risk_states
                SET score = $decayedScore,
                    decayable_points = LEAST(account_risk_states.decayable_points, account_risk_states.score) - payload.points,
                    tier = ${riskTierCase(decayedScore)},
                    decay_anchor_at = ?::timestamptz,
                    updated_at = now()
                FROM payload
                WHERE account_risk_states.user_id = ?
                RETURNING account_risk_states.user_id,
                          account_risk_states.score,
                          account_risk_states.tier,
                          account_risk_states.last_event_at,
                          account_risk_states.last_reviewed_at,
                          account_risk_states.updated_at
                """.trimIndent(),
            ).use { statement ->
                statement.setInt(1, step.points)
                statement.setTimestamp(2, step.nextAnchor?.let { Timestamp.from(it) })
                statement.setObject(3, userId)
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.toRiskStateRecord()
                }
            }
        insertRiskEvent(
            id = UUID.randomUUID(),
            userId = userId,
            actorUserId = null,
            source = RiskDecayPolicy.SOURCE_DECAY,
            reason = RiskDecayPolicy.REASON_DECAY,
            delta = -step.points,
            state = state,
            metadataJson =
                "{\"decayedPoints\":${step.points}," +
                    "\"decayablePointsAfter\":${stored.usableDecayablePoints - step.points}," +
                    "\"pointIntervalSeconds\":${RiskDecayPolicy.POINT_INTERVAL.seconds}}",
        )
    }

    /**
     * Applies [delta] to the score (clamped to 0..100) and keeps the decayable part in step:
     * - a positive delta from a decayable source adds the points actually applied after the clamp;
     * - a positive delta from any other source leaves the decayable part alone, except where the 100
     *   cap leaves no room for it (the non-decayable part takes precedence);
     * - a negative delta (verification) comes off the decayable part first, then the rest, and never
     *   takes the score below the admin floor (`admin_floor_score`, written by admin set-tier, lock
     *   and ban) or below 0;
     * The decay clock starts at [now] when the decayable part goes from zero to positive and is
     * cleared when it returns to zero.
     */
    private fun Connection.upsertRiskState(
        userId: UUID,
        delta: Int,
        decayable: Boolean,
        now: Instant,
    ): AccountRiskStateRecord {
        val insertScore = "GREATEST(0, LEAST(100, payload.delta))"
        val insertDecayable = "(CASE WHEN payload.decayable AND payload.delta > 0 THEN $insertScore ELSE 0 END)"
        val payloadDelta = "(SELECT delta FROM payload)"
        val payloadDecayable = "(SELECT decayable FROM payload)"
        // A negative delta stops at the admin floor (or at the current score if it is already below
        // the floor, so a reduction never raises it). With no admin floor this is GREATEST(0, score + delta).
        val adminFloor = "COALESCE(account_risk_states.admin_floor_score, 0)"
        val updateScore =
            """
            (CASE
                WHEN $payloadDelta < 0
                    THEN GREATEST(0, LEAST(account_risk_states.score, $adminFloor), account_risk_states.score + $payloadDelta)
                ELSE GREATEST(0, LEAST(100, account_risk_states.score + $payloadDelta))
            END)
            """.trimIndent()
        val oldDecayable = "GREATEST(0, LEAST(account_risk_states.decayable_points, account_risk_states.score))"
        val updateDecayable =
            """
            (CASE
                WHEN $payloadDelta < 0 THEN GREATEST(0, $oldDecayable + ($updateScore - account_risk_states.score))
                WHEN $payloadDelta > 0 AND $payloadDecayable THEN $oldDecayable + ($updateScore - account_risk_states.score)
                WHEN $payloadDelta > 0
                    THEN GREATEST(0, LEAST($oldDecayable, 100 - LEAST(100, account_risk_states.score - $oldDecayable + $payloadDelta)))
                ELSE $oldDecayable
            END)
            """.trimIndent()
        return prepareStatement(
            """
            WITH payload AS (
                SELECT ?::uuid AS user_id,
                       ?::integer AS delta,
                       ?::boolean AS decayable,
                       ?::timestamptz AS clock_now
            )
            INSERT INTO account_risk_states (
                user_id,
                score,
                tier,
                decayable_points,
                decay_anchor_at,
                last_event_at,
                updated_at
            )
            SELECT payload.user_id,
                   $insertScore,
                   ${riskTierCase(insertScore)},
                   $insertDecayable,
                   CASE WHEN $insertDecayable > 0 THEN payload.clock_now ELSE NULL END,
                   now(),
                   now()
            FROM payload
            ON CONFLICT (user_id) DO UPDATE
            SET score = $updateScore,
                tier = ${riskTierCase(updateScore)},
                decayable_points = $updateDecayable,
                decay_anchor_at =
                    CASE
                        WHEN $updateDecayable = 0 THEN NULL
                        WHEN $oldDecayable = 0 OR account_risk_states.decay_anchor_at IS NULL THEN (SELECT clock_now FROM payload)
                        ELSE account_risk_states.decay_anchor_at
                    END,
                last_event_at = now(),
                updated_at = now()
            RETURNING user_id,
                      score,
                      tier,
                      last_event_at,
                      last_reviewed_at,
                      updated_at
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, userId)
            statement.setInt(2, delta)
            statement.setBoolean(3, decayable)
            statement.setTimestamp(4, Timestamp.from(now))
            statement.executeQuery().use { rs ->
                rs.next()
                return rs.toRiskStateRecord()
            }
        }
    }

    private fun Connection.insertRiskEvent(
        id: UUID,
        userId: UUID,
        actorUserId: UUID?,
        source: String,
        reason: String,
        delta: Int,
        state: AccountRiskStateRecord,
        metadataJson: String,
    ): RiskEventRecord =
        prepareStatement(
            """
            INSERT INTO account_risk_events (
                id,
                user_id,
                actor_user_id,
                source,
                reason,
                delta,
                score_after,
                tier_after,
                metadata
            )
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb))
            RETURNING id,
                      user_id,
                      actor_user_id,
                      source,
                      reason,
                      delta,
                      score_after,
                      tier_after,
                      metadata::text AS metadata_json,
                      created_at
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, id)
            statement.setObject(2, userId)
            statement.setObject(3, actorUserId)
            statement.setString(4, source)
            statement.setString(5, reason)
            statement.setInt(6, delta)
            statement.setInt(7, state.score)
            statement.setString(8, state.tier)
            statement.setString(9, metadataJson)
            statement.executeQuery().use { rs ->
                rs.next()
                rs.toRiskEventRecord()
            }
        }

    private fun ResultSet.toRiskStateRecord(): AccountRiskStateRecord =
        AccountRiskStateRecord(
            userId = getObject("user_id", UUID::class.java),
            score = getInt("score"),
            tier = getString("tier"),
            lastEventAt = getTimestampOrNull("last_event_at")?.toInstant(),
            lastReviewedAt = getTimestampOrNull("last_reviewed_at")?.toInstant(),
            updatedAt = getTimestamp("updated_at").toInstant(),
        )

    private fun ResultSet.toRiskEventRecord(): RiskEventRecord =
        RiskEventRecord(
            id = getObject("id", UUID::class.java),
            userId = getObject("user_id", UUID::class.java),
            actorUserId = getObject("actor_user_id", UUID::class.java),
            source = getString("source"),
            reason = getString("reason"),
            delta = getInt("delta"),
            scoreAfter = getInt("score_after"),
            tierAfter = getString("tier_after"),
            metadataJson = getString("metadata_json"),
            createdAt = getTimestamp("created_at").toInstant(),
        )

    private fun ResultSet.getTimestampOrNull(column: String): Timestamp? = getTimestamp(column).takeUnless { wasNull() }

    /** Adds already-encoded `"key":value` pairs to a JSON object string. */
    private fun String.withJsonFields(fields: String): String {
        val body = trim().removePrefix("{").removeSuffix("}").trim()
        return if (body.isEmpty()) "{$fields}" else "{$body,$fields}"
    }

    private companion object {
        // RT-4 (R8): the report event's metadata flag that says whether it counted toward risk.
        const val COUNTS_TOWARD_RISK_KEY = "countsTowardRisk"

        // RT-4 review: the report counted only through the tenure path (see ReportScoringPolicy).
        const val TENURE_ONLY_KEY = "tenureOnly"

        // Bounds the per-report device comparison; a target with more distinct counting reporters in the
        // window is far past the two-reporter ceiling anyway.
        const val MAX_REPORTERS_COMPARED = 20
    }

    private fun riskTierCase(scoreExpression: String): String =
        """
        CASE
            WHEN $scoreExpression >= 90 THEN 'terminate'
            WHEN $scoreExpression >= 70 THEN 'quarantine'
            WHEN $scoreExpression >= 50 THEN 'friction'
            WHEN $scoreExpression >= 30 THEN 'watch'
            ELSE 'clean'
        END
        """.trimIndent()
}
