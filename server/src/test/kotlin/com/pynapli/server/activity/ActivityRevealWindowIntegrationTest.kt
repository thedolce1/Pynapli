package com.pynapli.server.activity

import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.contactblocks.JdbcContactBlockVisibility
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.safety.BlockService
import com.pynapli.server.safety.HiddenProfileService
import com.pynapli.server.safety.JdbcBlockRepository
import com.pynapli.server.safety.JdbcHiddenProfileRepository
import com.pynapli.server.subscriptions.JdbcSubscriptionRepository
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.server.swipe.JdbcLikeBackOfferLookup
import com.pynapli.server.swipe.JdbcMatchSideEffectLiveness
import com.pynapli.server.swipe.JdbcSwipeRepository
import com.pynapli.server.swipe.SwipeException
import com.pynapli.server.swipe.SwipeService
import com.pynapli.server.swipe.dealtRequest
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.ActivityFeedResponseDto
import com.pynapli.shared.network.dto.LikeBackRequestDto
import com.pynapli.shared.network.dto.SwipeAction
import com.pynapli.shared.network.dto.UnmatchRequestDto
import kotlinx.coroutines.runBlocking
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * AC-2 review (findings 1, 2, 6, 10): one window rule for the Free/Social reveal. The window is the member's
 * newest interest rows counting every row they removed themself (dismissed, unmatched, an actor they blocked
 * or hid); those rows keep their slot and are never shown, so no action of the member's walks the reveal to
 * the next liker. Only what the member doesn't control (here: the actor's risk suppression) frees a slot.
 * Like back follows the same window. Real Swipe likes, like back, unmatch, block and hide paths throughout,
 * so a refused Like back is refused by the reveal, not by a missing like.
 */
class ActivityRevealWindowIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val contactTokens = ContactBlockTokens.localDevelopment()

    @BeforeTest
    fun resetDatabase() {
        PynapliTestDatabase.reset()
    }

    // No subscription row: Free (Likes You reveal 1).
    private val subscriptions get() = SubscriptionService(JdbcSubscriptionRepository(dataSource))

    private val activity: ActivityService
        get() =
            ActivityService(
                repository = JdbcActivityRepository(dataSource, contactBlockTokens = contactTokens),
                subscriptionService = subscriptions,
            )

    private val swipe: SwipeService
        get() =
            SwipeService(
                repository = JdbcSwipeRepository(dataSource),
                blockRepository = JdbcBlockRepository(dataSource),
                subscriptionService = subscriptions,
                activityService = activity,
                matchSideEffectLiveness = JdbcMatchSideEffectLiveness(dataSource),
                contactBlockVisibility = JdbcContactBlockVisibility(dataSource, contactTokens),
            )

    private val lookup: JdbcLikeBackOfferLookup
        get() = JdbcLikeBackOfferLookup(dataSource = dataSource, activityService = activity, subscriptionService = subscriptions)

    private val blocks get() = BlockService(JdbcBlockRepository(dataSource))
    private val hides get() = HiddenProfileService(JdbcHiddenProfileRepository(dataSource))

    @Test
    fun blockingTheRevealedLikerRevealsNobodyAndUnblockingBringsThemBack() {
        runBlocking {
            val (viewer, older, newer) = membersWhoLike("Bea", "Bo")
            assertEquals(newer.toString(), flirts(viewer).items.single().actorUserId)

            blocks.blockUser(viewer, newer.toString(), reason = null)

            assertNothingNewRevealed(viewer, nextLiker = older)

            blocks.unblockUser(viewer, newer.toString())
            val back = flirts(viewer)
            assertEquals(listOf(newer.toString()), back.items.map { it.actorUserId }, "the unblocked liker holds the slot again")
            assertEquals(1, back.gatedCount)
            // Positive control: the revealed liker can be answered.
            swipe.likeBack(viewer, LikeBackRequestDto(newer.toString()))
            assertEquals(1, matchesBetween(viewer, newer))
        }
    }

    @Test
    fun hidingTheRevealedLikerRevealsNobody() {
        runBlocking {
            val (viewer, older, newer) = membersWhoLike("Hal", "Hope")
            assertEquals(newer.toString(), flirts(viewer).items.single().actorUserId)
            assertTrue(lookup.likeBackOffered(viewer, newer), "positive control: the revealed liker is offered")

            hides.hideProfile(viewer, newer.toString())

            assertNothingNewRevealed(viewer, nextLiker = older)

            hides.unhideProfile(viewer, newer.toString())
            assertEquals(listOf(newer.toString()), flirts(viewer).items.map { it.actorUserId })
        }
    }

    @Test
    fun likingBackThenUnmatchingTheRevealedLikerRevealsNobody() {
        runBlocking {
            val (viewer, older, newer) = membersWhoLike("Una", "Uli")
            swipe.likeBack(viewer, LikeBackRequestDto(newer.toString()))
            assertEquals(1, matchesBetween(viewer, newer), "positive control: the revealed liker was answered")

            swipe.unmatch(viewer, UnmatchRequestDto(newer.toString()))
            assertEquals(0, matchesBetween(viewer, newer))

            assertNothingNewRevealed(viewer, nextLiker = older)
        }
    }

    @Test
    fun aRiskSuppressedLikerHoldsNoSlot() {
        runBlocking {
            // Not something the member controls, so it frees the slot: the window matches the feed.
            val viewer = member("Rae")
            val (oldest, middle, newest) = listOf("Ria", "Rob", "Rex").map { member(it) }
            listOf(oldest, middle, newest).forEach { like(it, viewer) }
            exec("INSERT INTO account_risk_states (user_id, score, tier, last_event_at, updated_at) VALUES (?, 90, 'quarantine', now(), now())", newest)

            val feed = flirts(viewer)

            assertEquals(listOf(middle.toString()), feed.items.map { it.actorUserId }, "the next liker takes the suppressed one's slot")
            assertEquals(1, feed.gatedCount)
            assertTrue(lookup.likeBackOffered(viewer, middle))
            assertFalse(lookup.likeBackOffered(viewer, oldest))
            val refused = assertFailsWith<SwipeException> { swipe.likeBack(viewer, LikeBackRequestDto(oldest.toString())) }
            assertEquals("LIKE_BACK_NOT_AVAILABLE", refused.code)
            assertEquals(0, matchesBetween(viewer, oldest))
        }
    }

    /** Free shows no row and the gate, and the next liker is neither offered nor answerable. */
    private suspend fun assertNothingNewRevealed(
        viewer: UUID,
        nextLiker: UUID,
    ) {
        val feed = flirts(viewer)
        assertTrue(feed.items.isEmpty(), "the removed liker still holds Free's one reveal: ${feed.items.map { it.actorUserId }}")
        assertEquals(1, feed.gatedCount, "the next liker still waits behind the gate")
        assertFalse(lookup.likeBackOffered(viewer, nextLiker))
        val refused = assertFailsWith<SwipeException> { swipe.likeBack(viewer, LikeBackRequestDto(nextLiker.toString())) }
        assertEquals("LIKE_BACK_NOT_AVAILABLE", refused.code)
        assertEquals(0, matchesBetween(viewer, nextLiker))
    }

    /** A Free member and two likers through the real Swipe path, the newer one last. */
    private suspend fun membersWhoLike(
        older: String,
        newer: String,
    ): Triple<UUID, UUID, UUID> {
        val viewer = member("Vic")
        val olderLiker = member(older)
        val newerLiker = member(newer)
        like(olderLiker, viewer)
        like(newerLiker, viewer)
        return Triple(viewer, olderLiker, newerLiker)
    }

    private suspend fun like(
        liker: UUID,
        target: UUID,
    ) {
        swipe.submitAction(liker, swipe.dealtRequest(liker, target, SwipeAction.LIKE, UUID.randomUUID()))
    }

    private suspend fun flirts(viewer: UUID): ActivityFeedResponseDto = activity.listActivity(viewer, tabText = "flirts")

    private var members = 0

    private fun member(name: String): UUID =
        UUID.randomUUID().also { id ->
            dataSource.insertDiscoverableUser(id, name, 30 + members, -79.38 + members * 0.001, 43.65)
            members += 1
        }

    private fun matchesBetween(
        one: UUID,
        two: UUID,
    ): Int =
        dataSource.connection.use { connection ->
            connection
                .prepareStatement("SELECT COUNT(*) FROM matches WHERE (user_a = ? AND user_b = ?) OR (user_a = ? AND user_b = ?)")
                .use { statement ->
                    listOf(one, two, two, one).forEachIndexed { index, id -> statement.setObject(index + 1, id) }
                    statement.executeQuery().use { rs ->
                        rs.next()
                        rs.getInt(1)
                    }
                }
        }

    private fun exec(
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
}
