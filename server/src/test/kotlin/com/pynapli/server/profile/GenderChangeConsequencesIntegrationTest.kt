package com.pynapli.server.profile

import com.pynapli.server.activity.ActivityFeedQuery
import com.pynapli.server.activity.JdbcActivityRepository
import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.swipe.JdbcMatchSideEffectLiveness
import com.pynapli.server.swipe.MatchSideEffect
import com.pynapli.server.swipe.MatchSideEffectKind
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.verification.insertVerificationUser
import com.pynapli.shared.network.dto.UpdateProfileRequestDto
import kotlinx.coroutines.runBlocking
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * S2-4c review, "bank likes, then flip": a real gender change (editor or support) retires the member's
 * unanswered likes and Pineapple Likes (out of the targets' Likes You, no refund) and ends their live
 * Playing Tonight session; a matched pair is untouched, and a free first set retires nothing.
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
}
