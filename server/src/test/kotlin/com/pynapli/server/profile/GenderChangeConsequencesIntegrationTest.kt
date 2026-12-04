package com.pynapli.server.profile

import com.pynapli.server.activity.ActivityFeedQuery
import com.pynapli.server.activity.JdbcActivityRepository
import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.psync.JdbcPsyncSessionRepository
import com.pynapli.server.psync.PsyncSessionRepository.CompleteOutcome
import com.pynapli.server.swipe.JdbcMatchSideEffectLiveness
import com.pynapli.server.swipe.MatchSideEffect
import com.pynapli.server.swipe.MatchSideEffectKind
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.tonight.venues.insertVenue
import com.pynapli.server.verification.insertVerificationUser
import com.pynapli.shared.network.dto.UpdateProfileRequestDto
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * S2-4c review, "bank likes, then flip": a real gender change (editor or support) retires the member's
 * unanswered likes and Pineapple Likes (out of the targets' Likes You, no refund), cancels their live
 * Psync session (its likes are never delivered) and ends their live Playing Tonight session (deleting
 * only that session's check-in); a matched pair is untouched, and a free first set retires nothing.
 */
class GenderChangeConsequencesIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val activity = JdbcActivityRepository(dataSource, contactBlockTokens = ContactBlockTokens.localDevelopment())

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
    }

    private fun profiles() = ProfileService(JdbcProfileRepository(dataSource))

    private fun execute(
        sql: String,
        vararg params: Any,
    ) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                statement.executeUpdate()
            }
        }
    }

    private fun string(
        sql: String,
        vararg params: Any,
    ): String? =
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                statement.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }
        }

    private suspend fun like(
        actor: UUID,
        target: UUID,
        action: String,
    ) {
        execute("INSERT INTO swipe_actions (id, actor_user_id, target_user_id, action) VALUES (?, ?, ?, ?)", UUID.randomUUID(), actor, target, action)
        activity.recordSwipeInterest(actor, target, if (action == "pineapple_like") "pineapple_like" else "swipe_like")
    }

    private fun match(
        a: UUID,
        b: UUID,
    ) {
        // Postgres orders uuids by their hex text, as the matches check constraint does.
        val (first, second) = listOf(a, b).sortedBy { it.toString() }
        execute("INSERT INTO matches (id, user_a, user_b) VALUES (?, ?, ?)", UUID.randomUUID(), first, second)
    }

    private suspend fun likesYou(recipient: UUID): List<UUID> =
        activity
            .listActivity(ActivityFeedQuery(recipient, setOf("swipe_like", "pineapple_like"), 50, null))
            .map { it.actorUserId }

    private fun liveTonightSession(userId: UUID): UUID {
        val sessionId = UUID.randomUUID()
        execute(
            "INSERT INTO tonight_sessions (id, created_by_user_id, mode, intent, host_mode, status, expires_at) " +
                "VALUES (?, ?, 'solo', 'solo', 'hosting', 'active', now() + interval '2 hours')",
            sessionId,
            userId,
        )
        execute("INSERT INTO tonight_session_participants (session_id, user_id, role, approval_status) VALUES (?, ?, 'owner', 'approved')", sessionId, userId)
        return sessionId
    }

    private fun count(
        sql: String,
        vararg params: Any,
    ): Int = string(sql, *params)?.toInt() ?: 0

    private fun tonightSession(
        owner: UUID,
        status: String,
        vararg others: UUID,
    ): UUID {
        val sessionId = UUID.randomUUID()
        execute(
            "INSERT INTO tonight_sessions (id, created_by_user_id, mode, intent, host_mode, status, expires_at) " +
                "VALUES (?, ?, 'solo', 'solo', 'hosting', ?, now() + interval '2 hours')",
            sessionId,
            owner,
            status,
        )
        execute("INSERT INTO tonight_session_participants (session_id, user_id, role, approval_status) VALUES (?, ?, 'owner', 'approved')", sessionId, owner)
        for (other in others) {
            execute("INSERT INTO tonight_session_participants (session_id, user_id, role, approval_status) VALUES (?, ?, 'partner', 'approved')", sessionId, other)
        }
        return sessionId
    }

    /** A venue check-in on [sessionId] (inserted directly: V141's trigger fires on status UPDATEs only). */
    private fun checkIn(
        sessionId: UUID,
        venueId: UUID,
        owner: UUID,
    ) {
        execute(
            "INSERT INTO tonight_venue_check_ins (session_id, venue_id, owner_user_id, status, checked_in_at, visible_from, hard_expires_at) " +
                "VALUES (?, ?, ?, 'live', now(), now() + interval '15 minutes', now() + interval '6 hours')",
            sessionId,
            venueId,
            owner,
        )
    }

    @Test
    fun anEditorChangeRetiresUnansweredLikesAndEndsTonightButLeavesMatches() =
        runBlocking {
            val member = dataSource.insertVerificationUser("Flipper")
            val liked = dataSource.insertVerificationUser("Liked")
            val pineappled = dataSource.insertVerificationUser("Pineappled")
            val matched = dataSource.insertVerificationUser("Matched")
            val stranger = dataSource.insertVerificationUser("Stranger")
            profiles().updateProfile(member, UpdateProfileRequestDto(gender = "man", genderSource = "onboarding"))

            like(member, liked, "like")
            like(member, pineappled, "pineapple_like")
            like(member, matched, "like")
            like(matched, member, "like")
            match(member, matched)
            // Someone else's like toward the member is theirs: untouched.
            like(stranger, member, "like")
            val session = liveTonightSession(member)
            assertEquals(listOf(member), likesYou(liked))
            assertEquals(listOf(member), likesYou(pineappled))

            profiles().updateProfile(member, UpdateProfileRequestDto(gender = "woman"))

            for (target in listOf(liked, pineappled)) {
                assertEquals(
                    "gender_changed",
                    string("SELECT retired_reason FROM swipe_actions WHERE actor_user_id = ? AND target_user_id = ?", member, target),
                )
                assertTrue(likesYou(target).isEmpty(), "the retired like left $target's Likes You")
            }
            assertNull(
                string("SELECT retired_reason FROM swipe_actions WHERE actor_user_id = ? AND target_user_id = ?", member, matched),
                "a like that became a match is untouched",
            )
            assertNull(string("SELECT rewound_at::text FROM swipe_actions WHERE actor_user_id = ? AND target_user_id = ?", member, matched))
            assertEquals(setOf(stranger, matched), likesYou(member).toSet(), "likes toward the member stay")
            assertEquals("ended", string("SELECT status FROM tonight_sessions WHERE id = ?", session))

            // A side effect claimed before the change can't write the Likes You row afterwards.
            val stale =
                MatchSideEffect(
                    id = UUID.randomUUID(),
                    kind = MatchSideEffectKind.SWIPE_INTEREST,
                    actorUserId = member,
                    targetUserId = liked,
                    eventType = "swipe_like",
                )
            assertFalse(JdbcMatchSideEffectLiveness(dataSource).isLive(stale))
        }

    @Test
    fun aFirstSetRetiresNothingAndASupportChangeRetiresLikeAnEditorOne() =
        runBlocking {
            val member = dataSource.insertVerificationUser("First")
            val target = dataSource.insertVerificationUser("Target")
            like(member, target, "like")
            val session = liveTonightSession(member)

            // From none: a free first set, nothing retired, Tonight untouched.
            profiles().updateProfile(member, UpdateProfileRequestDto(gender = "non_binary", genderSource = "gate"))
            assertNull(string("SELECT retired_reason FROM swipe_actions WHERE actor_user_id = ?", member))
            assertEquals(listOf(member), likesYou(target))
            assertEquals("active", string("SELECT status FROM tonight_sessions WHERE id = ?", session))

            // The same gender again: still nothing.
            profiles().updateProfile(member, UpdateProfileRequestDto(gender = "non_binary"))
            assertNull(string("SELECT retired_reason FROM swipe_actions WHERE actor_user_id = ?", member))

            // Support's change is a real change too.
            requireNotNull(JdbcProfileRepository(dataSource).adminSetGender(member, "trans_woman", adminActorId = "ops-1", reason = "ticket"))
            assertEquals("gender_changed", string("SELECT retired_reason FROM swipe_actions WHERE actor_user_id = ?", member))
            assertTrue(likesYou(target).isEmpty())
            assertEquals("ended", string("SELECT status FROM tonight_sessions WHERE id = ?", session))
        }

    @Test
    fun aLivePsyncSessionIsCancelledSoItsUndeliveredLikesAreNeverDelivered() =
        runBlocking {
            val member = dataSource.insertVerificationUser("PsyncFlipper")
            val partner = dataSource.insertVerificationUser("PsyncPartner")
            val target = dataSource.insertVerificationUser("PsyncTarget")
            profiles().updateProfile(member, UpdateProfileRequestDto(gender = "man", genderSource = "onboarding"))
            val linkId = UUID.randomUUID()
            execute(
                "INSERT INTO user_profile_links (id, user_id, linked_user_id, status, accepted_at) VALUES (?, ?, ?, 'active', now())",
                linkId,
                member,
                partner,
            )
            val sessionId = UUID.randomUUID()
            execute(
                "INSERT INTO psync_sessions (id, partner_link_id, initiator_user_id, status, deck_size, expires_at, started_at) " +
                    "VALUES (?, ?, ?, 'active', 10, now() + interval '1 hour', now())",
                sessionId,
                linkId,
                member,
            )
            execute(
                "INSERT INTO psync_session_participants (session_id, user_id, role, consent_status, approved) " +
                    "VALUES (?, ?, 'initiator', 'accepted', true), (?, ?, 'partner', 'accepted', true)",
                sessionId,
                member,
                sessionId,
                partner,
            )
            execute(
                "INSERT INTO psync_session_cards (id, session_id, position, target_user_id, card_token_hash, card_snapshot) " +
                    "VALUES (?, ?, 0, ?, 'card-token-hash', '{}'::jsonb)",
                UUID.randomUUID(),
                sessionId,
                target,
            )
            // The member's like, swiped in the session and still undelivered (delivery happens at completion).
            execute(
                "INSERT INTO psync_session_actions (id, session_id, actor_user_id, target_user_id, action) VALUES (?, ?, ?, ?, 'like')",
                UUID.randomUUID(),
                sessionId,
                member,
                target,
            )

            profiles().updateProfile(member, UpdateProfileRequestDto(gender = "woman"))

            assertEquals("cancelled", string("SELECT status FROM psync_sessions WHERE id = ?", sessionId))
            assertTrue(string("SELECT ended_at::text FROM psync_sessions WHERE id = ?", sessionId) != null)
            // Finishing it later resolves nothing: the like never reaches the target.
            val outcome = JdbcPsyncSessionRepository(dataSource).complete(sessionId, partner, Instant.now())
            assertIs<CompleteOutcome.InvalidState>(outcome)
            assertEquals(0, count("SELECT count(*) FROM swipe_actions WHERE psync_session_id = ?", sessionId))
            assertEquals(0, count("SELECT count(*) FROM swipe_actions WHERE actor_user_id = ? AND target_user_id = ?", member, target))
            assertEquals(0, count("SELECT count(*) FROM psync_session_matches WHERE session_id = ?", sessionId))
            assertTrue(likesYou(target).isEmpty())
        }

    @Test
    fun onlyTheCheckInOnASessionEndingNowIsDeleted() =
        runBlocking {
            val member = dataSource.insertVerificationUser("CheckInFlipper")
            val other = dataSource.insertVerificationUser("OtherGuest")
            val stranger = dataSource.insertVerificationUser("Stranger")
            profiles().updateProfile(member, UpdateProfileRequestDto(gender = "man", genderSource = "onboarding"))
            val venue = dataSource.insertVenue("Club", 52.37, 4.89, "active")
            val venueTwo = dataSource.insertVenue("Club Two", 52.36, 4.88, "active")
            val venueThree = dataSource.insertVenue("Club Three", 52.35, 4.87, "active")

            // The member's live session with their check-in: ends, and its check-in goes.
            val live = tonightSession(member, "active")
            checkIn(live, venue, member)
            // An older session the member was part of, already ended, carrying the other guest's check-in.
            val ended = tonightSession(other, "ended", member)
            checkIn(ended, venueTwo, other)
            // A stranger's live session: nothing to do with the member.
            val unrelated = tonightSession(stranger, "active")
            checkIn(unrelated, venueThree, stranger)

            profiles().updateProfile(member, UpdateProfileRequestDto(gender = "woman"))

            assertEquals("ended", string("SELECT status FROM tonight_sessions WHERE id = ?", live))
            assertEquals(0, count("SELECT count(*) FROM tonight_venue_check_ins WHERE session_id = ?", live))
            assertEquals(1, count("SELECT count(*) FROM tonight_venue_check_ins WHERE session_id = ?", ended), "another participant's check-in survives")
            assertEquals(1, count("SELECT count(*) FROM tonight_venue_check_ins WHERE session_id = ?", unrelated))
            assertEquals("active", string("SELECT status FROM tonight_sessions WHERE id = ?", unrelated))
        }
}
