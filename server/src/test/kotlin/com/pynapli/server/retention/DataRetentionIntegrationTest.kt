package com.pynapli.server.retention

import com.pynapli.server.auth.AuthService
import com.pynapli.server.auth.JdbcAuthRepository
import com.pynapli.server.auth.security.PasswordHasher
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.testsupport.signUpVerified
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DataRetentionIntegrationTest {
    private val dataSource = PynapliTestDatabase.dataSource
    private val auth = AuthService(JdbcAuthRepository(dataSource), passwordHasher = PasswordHasher(iterations = 1_000))
    private val retention = DataRetentionService(dataSource, expiredMessageGrace = Duration.ofDays(30), batchSize = 2)

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
    }

    private suspend fun user(email: String) = UUID.fromString(auth.signUpVerified(email, "retention-pass-1", platform = "android", appVersion = "1.0").user.userId)

    private fun execute(
        sql: String,
        vararg args: Any?,
    ) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                args.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                statement.executeUpdate()
            }
        }
    }

    private fun exists(
        sql: String,
        vararg args: Any?,
    ): Boolean =
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                args.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                statement.executeQuery().use { it.next() }
            }
        }

    private fun chat(
        a: UUID,
        b: UUID,
        timerSeconds: Int?,
    ): UUID {
        val id = UUID.randomUUID()
        execute(
            "INSERT INTO conversations (id, kind, origin, created_by_user_id, message_expiry_seconds) VALUES (?, 'direct', 'grid', ?, ?)",
            id,
            a,
            timerSeconds,
        )
        listOf(a, b).forEach { member ->
            execute("INSERT INTO conversation_participants (conversation_id, user_id, message_expiry_seconds) VALUES (?, ?, ?)", id, member, timerSeconds)
        }
        return id
    }

    private fun message(
        chat: UUID,
        sender: UUID,
        ageDays: Long,
        type: String = "user",
        photo: UUID? = null,
    ): UUID {
        val id = UUID.randomUUID()
        execute(
            // SEC-7 (#11): a user message carries its expiry from the conversation's timer when it was sent (V190).
            "INSERT INTO messages (id, conversation_id, sender_user_id, body, message_type, media_asset_id, created_at, expires_at) " +
                "VALUES (?, ?, ?, 'hello', ?, ?, now() - make_interval(days => ?), " +
                "CASE WHEN ? = 'user' THEN now() - make_interval(days => ?) + " +
                "(SELECT make_interval(secs => c.message_expiry_seconds) FROM conversations c WHERE c.id = ?) END)",
            id,
            chat,
            sender,
            type,
            photo,
            ageDays.toInt(),
            type,
            ageDays.toInt(),
            chat,
        )
        return id
    }

    private fun photo(owner: UUID): UUID {
        val id = UUID.randomUUID()
        execute(
            "INSERT INTO media_assets (id, owner_user_id, media_type, storage_provider, storage_bucket, storage_object_key, content_type, byte_size) " +
                "VALUES (?, ?, 'image', 'local', 'test', ?, 'image/jpeg', 10)",
            id,
            owner,
            "key-$id",
        )
        return id
    }

    private fun messageExists(id: UUID) = exists("SELECT 1 FROM messages WHERE id = ?", id)

    @Test
    fun expiredDisappearingMessagesAreDeletedAfterTheGraceUnlessHeldForModeration() =
        runBlocking<Unit> {
            val me = user("me@example.com")
            val them = user("them@example.com")
            // 24h timer: a message older than 1 day + 30 days grace goes.
            val timed = chat(me, them, timerSeconds = 86_400)
            val untimed = chat(me, them, timerSeconds = null)
            val chatPhoto = photo(them)
            val gone = listOf(message(timed, them, ageDays = 40), message(timed, me, ageDays = 35), message(timed, them, ageDays = 32, photo = chatPhoto))
            val stillInGrace = message(timed, them, ageDays = 10)
            val systemNotice = message(timed, them, ageDays = 40, type = "system")
            val noTimer = message(untimed, them, ageDays = 400)
            val reported = message(timed, them, ageDays = 40)
            execute(
                "INSERT INTO safety_reports (id, reporter_user_id, reported_user_id, target_type, target_id, category, status) VALUES (?, ?, ?, 'message', ?, 'harassment_or_threats', 'open')",
                UUID.randomUUID(),
                me,
                them,
                reported.toString(),
            )

            val summary = retention.runOnce()

            assertEquals(3, summary.expiredMessages, "batches of 2 must keep going until the backlog is done")
            gone.forEach { assertFalse(messageExists(it)) }
            listOf(stillInGrace, systemNotice, noTimer, reported).forEach { assertTrue(messageExists(it)) }
            assertTrue(exists("SELECT 1 FROM media_assets WHERE id = ? AND deleted_at IS NOT NULL", chatPhoto), "the chat photo goes with it")
        }

    @Test
    fun deadSessionsAndUsedResetCodesAreRemovedButLiveOnesStay() =
        runBlocking<Unit> {
            val me = user("me@example.com")
            val liveSession = UUID.randomUUID()
            val deadSession = UUID.randomUUID()
            execute(
                "INSERT INTO user_sessions (id, user_id, access_token_hash, refresh_token_hash, access_expires_at, refresh_expires_at, revoked_at) " +
                    "VALUES (?, ?, 'a-live', 'r-live', now() + interval '1 hour', now() + interval '30 days', NULL), " +
                    "(?, ?, 'a-dead', 'r-dead', now() - interval '60 days', now() - interval '40 days', now() - interval '45 days')",
                liveSession,
                me,
                deadSession,
                me,
            )
            execute(
                "INSERT INTO password_reset_codes (id, user_id, code_hash, expires_at, consumed_at) VALUES (?, ?, 'h1', now() - interval '3 days', NULL), (?, ?, 'h2', now() + interval '10 minutes', NULL)",
                UUID.randomUUID(),
                me,
                UUID.randomUUID(),
                me,
            )

            val summary = retention.runOnce()

            assertEquals(1, summary.deadSessions)
            assertNotNull(liveSession.takeIf { exists("SELECT 1 FROM user_sessions WHERE id = ?", it) })
            assertNull(deadSession.takeIf { exists("SELECT 1 FROM user_sessions WHERE id = ?", it) })
            assertEquals(1, summary.passwordResetCodes)
            assertTrue(exists("SELECT 1 FROM password_reset_codes WHERE code_hash = 'h2'"))
        }

    @Test
    fun consumedRefreshTokensOlderThanTheRefreshLifetimeArePrunedEvenForALiveSession() =
        runBlocking<Unit> {
            val me = user("rotating@example.com")
            val liveSession = UUID.randomUUID()
            execute(
                "INSERT INTO user_sessions (id, user_id, access_token_hash, refresh_token_hash, access_expires_at, refresh_expires_at, revoked_at) " +
                    "VALUES (?, ?, 'a-rotating', 'r-rotating', now() + interval '1 hour', now() + interval '30 days', NULL)",
                liveSession,
                me,
            )
            // SEC-1 review: a session that keeps rotating never dies, so its spent tokens must age out on
            // their own. Three are past the 30-day refresh lifetime (more than one batch of 2), one is recent.
            listOf("old-1" to 31, "old-2" to 45, "old-3" to 90, "recent" to 2).forEach { (hash, days) ->
                execute(
                    "INSERT INTO consumed_refresh_tokens (token_hash, session_id, grace_ends_at, consumed_at) " +
                        "VALUES (?, ?, now() - make_interval(days => ?), now() - make_interval(days => ?))",
                    hash,
                    liveSession,
                    days,
                    days,
                )
            }

            val summary = retention.runOnce()

            assertEquals(3, summary.consumedRefreshTokens)
            assertTrue(exists("SELECT 1 FROM consumed_refresh_tokens WHERE token_hash = 'recent'"))
            assertFalse(exists("SELECT 1 FROM consumed_refresh_tokens WHERE token_hash LIKE 'old-%'"))
            assertTrue(exists("SELECT 1 FROM user_sessions WHERE id = ?", liveSession), "the live session itself stays")
        }

    private fun travelPoint(
        owner: UUID,
        endedDaysAgo: Int?,
    ): UUID {
        val id = UUID.randomUUID()
        execute(
            "INSERT INTO travel_locations (id, user_id, city, region, country, geom, own_geom, status, active_from, active_until) " +
                "VALUES (?, ?, 'Lisbon', 'Lisboa', 'PT', ST_SetSRID(ST_MakePoint(-9.14, 38.72), 4326), " +
                "ST_SetSRID(ST_MakePoint(-9.15, 38.71), 4326), CASE WHEN ?::int IS NULL THEN 'active' ELSE 'cleared' END, " +
                "now() - interval '60 days', CASE WHEN ?::int IS NULL THEN NULL ELSE now() - make_interval(days => ?::int) END)",
            id,
            owner,
            endedDaysAgo,
            endedDaysAgo,
            endedDaysAgo,
        )
        return id
    }

    private fun count(
        sql: String,
        vararg args: Any?,
    ): Int =
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                args.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }
        }

    /** SEC-7 (#12): Travel points and trips go 30 days after they ended; a liked-from point keeps no place. */
    @Test
    fun travelPointsAndTripsArePrunedThirtyDaysAfterTheyEnd() =
        runBlocking<Unit> {
            val me = user("traveller@example.com")
            val them = user("local@example.com")
            val live = travelPoint(me, endedDaysAgo = null)
            val recent = travelPoint(me, endedDaysAgo = 10)
            val old = travelPoint(me, endedDaysAgo = 40)
            val likedFrom = travelPoint(me, endedDaysAgo = 40)
            execute(
                "INSERT INTO swipe_actions (id, actor_user_id, target_user_id, action, travel_location_id, created_at) " +
                    "VALUES (?, ?, ?, 'like', ?, now() - interval '45 days')",
                UUID.randomUUID(),
                me,
                them,
                likedFrom,
            )
            listOf(70 to "old", 5 to "recent").forEach { (endedDaysAgo, label) ->
                execute(
                    "INSERT INTO travel_trips (id, user_id, city, latitude, longitude, starts_on, ends_on, timezone, status) " +
                        "VALUES (?, ?, ?, 38.72, -9.14, current_date - (?::int + 3), current_date - ?::int, 'UTC', 'done')",
                    UUID.randomUUID(),
                    me,
                    label,
                    endedDaysAgo,
                    endedDaysAgo,
                )
            }

            val summary = retention.runOnce()

            assertEquals(1, summary.travelTrips)
            assertEquals(0, count("SELECT COUNT(*) FROM travel_trips WHERE city = 'old'"))
            assertEquals(1, count("SELECT COUNT(*) FROM travel_trips WHERE city = 'recent'"))
            assertFalse(exists("SELECT 1 FROM travel_locations WHERE id = ?", old))
            assertTrue(exists("SELECT 1 FROM travel_locations WHERE id = ?", live))
            assertTrue(exists("SELECT 1 FROM travel_locations WHERE id = ?", recent))
            // The liked-from point keeps its row (so that like stays dead) but no place.
            assertTrue(
                exists(
                    "SELECT 1 FROM travel_locations WHERE id = ? AND city = 'Travel' AND region IS NULL AND country IS NULL " +
                        "AND own_geom IS NULL AND location_scrubbed_at IS NOT NULL",
                    likedFrom,
                ),
            )
            assertEquals(1, count("SELECT COUNT(*) FROM swipe_actions WHERE travel_location_id = ?", likedFrom))
            // Idempotent: a second run touches nothing.
            assertEquals(0, retention.runOnce().travelPoints)
        }

    /**
     * SEC-7 review: a Psync session dealt around a Travel point loses its city ("Lisbon") with the point, whether
     * the point is deleted or scrubbed; a session around a recent trip keeps it. The session row stays.
     */
    @Test
    fun aPsyncSessionLosesItsTravelCityWithTheTravelPoint() =
        runBlocking<Unit> {
            val me = user("psync-traveller@example.com")
            val partner = user("psync-partner@example.com")
            val them = user("psync-local@example.com")
            val linkId = UUID.randomUUID()
            execute(
                "INSERT INTO user_profile_links (id, user_id, linked_user_id, status, accepted_at) VALUES (?, ?, ?, 'active', now())",
                linkId,
                me,
                partner,
            )

            fun session(point: UUID): UUID {
                val sessionId = UUID.randomUUID()
                execute(
                    "INSERT INTO psync_sessions (id, partner_link_id, initiator_user_id, status, deck_size, expires_at, " +
                        "travel_location_id, location_label) VALUES (?, ?, ?, 'expired', 10, now(), ?, 'Lisbon, Lisboa')",
                    sessionId,
                    linkId,
                    me,
                    point,
                )
                return sessionId
            }
            val deletedPoint = travelPoint(me, endedDaysAgo = 40)
            val scrubbedPoint = travelPoint(me, endedDaysAgo = 40)
            val recentPoint = travelPoint(me, endedDaysAgo = 10)
            execute(
                "INSERT INTO swipe_actions (id, actor_user_id, target_user_id, action, travel_location_id, created_at) " +
                    "VALUES (?, ?, ?, 'like', ?, now() - interval '45 days')",
                UUID.randomUUID(),
                me,
                them,
                scrubbedPoint,
            )
            val aroundDeleted = session(deletedPoint)
            val aroundScrubbed = session(scrubbedPoint)
            val aroundRecent = session(recentPoint)

            retention.runOnce()

            listOf(aroundDeleted, aroundScrubbed).forEach { sessionId ->
                assertTrue(exists("SELECT 1 FROM psync_sessions WHERE id = ? AND location_label IS NULL", sessionId), "the city is gone")
            }
            assertTrue(exists("SELECT 1 FROM psync_sessions WHERE id = ? AND location_label = 'Lisbon, Lisboa'", aroundRecent))
            assertEquals(0, retention.runOnce().travelPoints)
        }

    /** SEC-7 (#13): views, flirts and likes, and handled notifications, are deleted after 90 days. */
    @Test
    fun interestActivityAndHandledNotificationsArePrunedAfterNinetyDays() =
        runBlocking<Unit> {
            val me = user("seen@example.com")
            val them = user("viewer@example.com")
            val events = listOf("profile_view" to 100, "swipe_like" to 100, "flirt" to 95, "profile_view" to 10, "match" to 200)
            events.forEachIndexed { index, (type, days) ->
                execute(
                    "INSERT INTO activity_events " +
                        "(id, recipient_user_id, actor_user_id, event_type, target_user_id, first_occurred_at, occurred_at) " +
                        "VALUES (?, ?, ?, ?, ?, now() - make_interval(days => ?), now() - make_interval(days => ?))",
                    UUID.randomUUID(),
                    me,
                    them,
                    type,
                    if (index == 3) me else null,
                    days,
                    days,
                )
            }
            listOf("sent" to 100, "failed" to 120, "pending" to 100, "sent" to 10).forEachIndexed { index, (status, days) ->
                execute(
                    "INSERT INTO notification_outbox (id, recipient_user_id, kind, idempotency_key, title, body, status, created_at) " +
                        "VALUES (?, ?, 'match', ?, 'Pynapli', 'x', ?, now() - make_interval(days => ?))",
                    UUID.randomUUID(),
                    me,
                    "retention-$index",
                    status,
                    days,
                )
            }

            val summary = retention.runOnce()

            assertEquals(3, summary.interestActivity)
            val kept = count("SELECT COUNT(*) FROM activity_events WHERE recipient_user_id = ?", me)
            assertEquals(2, kept, "the recent view and the match stay")
            assertEquals(2, summary.notifications)
            assertEquals(1, count("SELECT COUNT(*) FROM notification_outbox WHERE status = 'pending'"), "never a pending one")
        }

    /**
     * AC-6 (plan AC-9): Requests rows (album, partner chat, Psync and Tonight invites, recaps, the retired Psync rows) are
     * deleted 90 days after they last happened, hidden ones too; younger ones and interest deletion are untouched.
     */
    @Test
    fun requestActivityIsDeletedAfterNinetyDays() =
        runBlocking<Unit> {
            val me = user("requests@example.com")
            val oldActor = user("old-requester@example.com")
            val youngActor = user("young-requester@example.com")
            val types =
                listOf(
                    "album_request",
                    "album_granted",
                    "partner_chat_invite",
                    "psync_invite",
                    "psync_started",
                    "psync_recap",
                    "psync_expired",
                    "tonight_invite",
                )

            fun insert(
                type: String,
                actor: UUID,
                days: Int,
                hidden: Boolean = false,
            ) = execute(
                "INSERT INTO activity_events " +
                    "(id, recipient_user_id, actor_user_id, event_type, first_occurred_at, occurred_at, visibility_status, deleted_at) " +
                    "VALUES (?, ?, ?, ?, now() - make_interval(days => ?), now() - make_interval(days => ?), ?, " +
                    "CASE WHEN ? THEN now() ELSE NULL END)",
                UUID.randomUUID(),
                me,
                actor,
                type,
                days,
                days,
                if (hidden) "hidden" else "visible",
                hidden,
            )
            types.forEach { type ->
                insert(type, oldActor, days = 100)
                insert(type, youngActor, days = 10)
            }
            // Soft-hidden by the opt-in worker long ago: deleted all the same.
            insert("album_request", oldActor, days = 200, hidden = true)
            insert("flirt", oldActor, days = 100)

            val summary = retention.runOnce()

            assertEquals(types.size + 1, summary.requestActivity)
            assertEquals(1, summary.interestActivity, "interest deletion is unchanged")
            assertEquals(0, count("SELECT COUNT(*) FROM activity_events WHERE actor_user_id = ?", oldActor))
            assertEquals(types.size, count("SELECT COUNT(*) FROM activity_events WHERE actor_user_id = ?", youngActor), "younger rows stay")
            assertEquals(0, retention.runOnce().requestActivity, "idempotent")
        }

    /** SEC-7 (#14): device ledger rows go 12 months after they were written. */
    @Test
    fun deviceLedgerRowsArePrunedAfterTwelveMonths() =
        runBlocking<Unit> {
            val me = user("device@example.com")
            execute(
                "INSERT INTO account_device_links (device_hash, user_id, created_at) " +
                    "VALUES ('old-key', ?, now() - interval '400 days'), ('new-key', ?, now() - interval '30 days')",
                me,
                me,
            )

            assertEquals(1, retention.runOnce().deviceLinks)
            assertFalse(exists("SELECT 1 FROM account_device_links WHERE device_hash = 'old-key'"))
            assertTrue(exists("SELECT 1 FROM account_device_links WHERE device_hash = 'new-key'"))
        }
}
