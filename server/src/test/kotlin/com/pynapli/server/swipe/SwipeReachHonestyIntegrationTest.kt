package com.pynapli.server.swipe

import com.pynapli.server.grid.insertActiveTravelLocation
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.location.BrowseTokenCodec
import com.pynapli.server.location.DestinationBrowseService
import com.pynapli.server.location.DestinationReachPolicy
import com.pynapli.server.location.HomeSparseRadius
import com.pynapli.server.location.JdbcDestinationReachRepository
import com.pynapli.server.location.JdbcHomeSparseRadius
import com.pynapli.server.location.JdbcTravelLocationRepository
import com.pynapli.server.location.TravelLocationService
import com.pynapli.server.location.asResolver
import com.pynapli.server.safety.RateLimitCounter
import com.pynapli.server.safety.RateLimitRepository
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.subscriptions.SubscriptionRecord
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.testsupport.StaticSubscriptionRepository
import com.pynapli.shared.network.dto.LikeBackRequestDto
import com.pynapli.shared.network.dto.SetTravelLocationRequestDto
import com.pynapli.shared.network.dto.SubscriptionTier
import com.pynapli.shared.network.dto.SwipeAction
import com.pynapli.shared.network.dto.SwipeActionRequestDto
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import com.pynapli.shared.network.dto.SwipeDeckResponseDto
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * S2-2 Swipe reach honesty. The deck tells the app, before any swipe, how far the viewer may like
 * (`contactReachMeters`, the Grid's value) and which dealt cards need Select (`beyondReach`: the like
 * rule's distance, counting only the ties the viewer can already see). The app still sends a like on a
 * marked card (founder decision 2026-12-02, "try it, match if mutual"): the server records it only
 * when it matches on the spot (the target's live like) or a tie the viewer can see exists, and refuses
 * it otherwise, before any Pineapple Like is spent. Far attempts are capped
 * without ever blocking a near like, a thin home deck relaxes no farther than the viewer's reach, and a
 * rewound far card comes back marked.
 *
 * Geography: the viewers live in San Francisco; "near" is in Oakland (~13 km), "far" in Sacramento
 * (~120 km: inside the 250 km step, beyond a 100 km reach), and New York is a browsed city.
 */
class SwipeReachHonestyIntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        val freeViewer = UUID.fromString("00000000-0000-0000-0000-00000000d201")
        val socialViewer = UUID.fromString("00000000-0000-0000-0000-00000000d202")
        val selectViewer = UUID.fromString("00000000-0000-0000-0000-00000000d203")
        val near = UUID.fromString("00000000-0000-0000-0000-00000000d204")
        val far = UUID.fromString("00000000-0000-0000-0000-00000000d205")
        val nycLocal = UUID.fromString("00000000-0000-0000-0000-00000000d206")
        val nyc = SetTravelLocationRequestDto(latitude = 40.7128, longitude = -74.0060, city = "New York")
        val subscriptions = mutableMapOf<UUID, SubscriptionRecord>()
        val browse =
            DestinationBrowseService(
                travelLocationService = TravelLocationService(JdbcTravelLocationRepository(dataSource)),
                tokenCodec = BrowseTokenCodec("swipe-reach-test-secret"),
            )

        fun subscription(
            userId: UUID,
            tier: String,
        ): SubscriptionRecord =
            SubscriptionRecord(
                subscriptionId = UUID.randomUUID(),
                userId = userId,
                tier = tier,
                status = "active",
                currentPeriodStart = Instant.now().minusSeconds(86_400),
                currentPeriodEnd = Instant.now().plusSeconds(30 * 86_400L),
            )

        beforeTest {
            PynapliTestDatabase.reset()
            subscriptions.clear()
            subscriptions[socialViewer] = subscription(socialViewer, SubscriptionTier.SOCIAL)
            subscriptions[selectViewer] = subscription(selectViewer, SubscriptionTier.SELECT)
            dataSource.insertDiscoverableUser(freeViewer, "Free", age = 38, longitude = -122.4194, latitude = 37.7749)
            dataSource.insertDiscoverableUser(socialViewer, "Social", age = 39, longitude = -122.4195, latitude = 37.7750)
            dataSource.insertDiscoverableUser(selectViewer, "Select", age = 40, longitude = -122.4196, latitude = 37.7751)
            dataSource.insertDiscoverableUser(near, "Near", age = 33, longitude = -122.2711, latitude = 37.8044)
            dataSource.insertDiscoverableUser(far, "Far", age = 34, longitude = -121.4944, latitude = 38.5816)
            dataSource.insertDiscoverableUser(nycLocal, "Maya", age = 35, longitude = -74.0060, latitude = 40.7128)
        }

        /**
         * [homeSparseMeters] stands in for the viewer's home sparse radius: 100 km is a town or city
         * member; null uses the real JdbcHomeSparseRadius (this near-empty test area is sparse: 500 km).
         */
        fun service(
            homeSparseMeters: Int? = 100_000,
            rateLimitService: RateLimitService? = null,
            repository: SwipeRepository = JdbcSwipeRepository(dataSource),
        ): SwipeService {
            val subscriptionService = SubscriptionService(StaticSubscriptionRepository(own = subscriptions), entitlementCacheTtl = Duration.ZERO)
            val sparse: HomeSparseRadius =
                if (homeSparseMeters == null) {
                    JdbcHomeSparseRadius(dataSource)
                } else {
                    object : HomeSparseRadius {
                        override suspend fun reachMetersFor(actorUserId: UUID): Int = homeSparseMeters
                    }
                }
            return SwipeService(
                repository = repository,
                subscriptionService = subscriptionService,
                // Likes write Likes You rows, so a Free viewer's like-back finds its revealed liker (S2-6a review).
                activityService =
                    com.pynapli.server.activity.ActivityService(
                        com.pynapli.server.activity.JdbcActivityRepository(
                            dataSource,
                            contactBlockTokens =
                                com.pynapli.server.contactblocks.ContactBlockTokens
                                    .localDevelopment(),
                        ),
                        subscriptionService = subscriptionService,
                    ),
                rateLimitService = rateLimitService,
                travelLocationRepository = JdbcTravelLocationRepository(dataSource),
                browseCenters = browse.asResolver(),
                destinationReachPolicy =
                    DestinationReachPolicy(
                        JdbcDestinationReachRepository(dataSource),
                        subscriptionService,
                        rateLimitService = rateLimitService,
                        homeSparseRadius = sparse,
                    ),
            )
        }

        fun SwipeDeckResponseDto.beyond(target: UUID): Boolean = items.single { it.userId == target.toString() }.beyondReach

        fun SwipeDeckResponseDto.actionOn(
            target: UUID,
            action: String,
            token: String? = null,
        ): SwipeActionRequestDto {
            val card = items.single { it.userId == target.toString() }
            return SwipeActionRequestDto(
                actionId = UUID.randomUUID().toString(),
                deckSessionId = deckSessionId,
                cardToken = card.rankToken,
                targetUserId = target.toString(),
                action = action,
                browseToken = token,
            )
        }

        "a Free or Social home deck at the 250 km step says its reach and marks the far card" {
            runBlocking {
                val swipe = service()
                for (viewer in listOf(freeViewer, socialViewer)) {
                    val deck = swipe.queryDeck(viewer, SwipeDeckRequestDto(radiusMeters = 250_000, limit = 20))
                    assertEquals(100_000, deck.contactReachMeters, "viewer $viewer")
                    assertFalse(deck.beyond(near), "near is within reach for $viewer")
                    assertTrue(deck.beyond(far), "far is beyond reach for $viewer")
                }
            }
        }

        "the far like is refused and recorded nowhere; the near like goes through" {
            runBlocking {
                val swipe = service()
                val deck = swipe.queryDeck(freeViewer, SwipeDeckRequestDto(radiusMeters = 250_000, limit = 20))
                val refused = assertFailsWith<SwipeException> { swipe.submitAction(freeViewer, deck.actionOn(far, SwipeAction.LIKE)) }
                assertEquals(DestinationReachPolicy.SELECT_REQUIRED_CODE, refused.code)
                assertEquals(0, dataSource.reachTestSwipeCount(freeViewer, far))
                // Pass stays free on the far card.
                assertTrue(swipe.submitAction(freeViewer, deck.actionOn(far, SwipeAction.PASS)).recorded)
                assertTrue(swipe.submitAction(freeViewer, deck.actionOn(near, SwipeAction.LIKE)).recorded)
            }
        }

        "Select has no reach line and no locked card, and likes the far card" {
            runBlocking {
                val swipe = service()
                val deck = swipe.queryDeck(selectViewer, SwipeDeckRequestDto(radiusMeters = 250_000, limit = 20))
                assertNull(deck.contactReachMeters)
                assertTrue(deck.items.none { it.beyondReach })
                assertTrue(swipe.submitAction(selectViewer, deck.actionOn(far, SwipeAction.LIKE)).recorded)
            }
        }

        "a rural member's reach is their home sparse radius: the far card is not locked" {
            runBlocking {
                val swipe = service(homeSparseMeters = null)
                val deck = swipe.queryDeck(freeViewer, SwipeDeckRequestDto(radiusMeters = 250_000, limit = 20))
                assertEquals(500_000, deck.contactReachMeters)
                assertFalse(deck.beyond(far))
            }
        }

        "a browse deck marks everyone in the browsed city" {
            runBlocking {
                val swipe = service()
                val token = browse.start(freeViewer, nyc).browseToken
                val deck = swipe.queryDeck(freeViewer, SwipeDeckRequestDto(radiusMeters = 5_000, limit = 10, browseToken = token))
                assertEquals(100_000, deck.contactReachMeters)
                assertTrue(deck.beyond(nycLocal))
            }
        }

        "a Travel deck measures reach from the Travel point: people there are not locked" {
            runBlocking {
                dataSource.insertActiveTravelLocation(userId = socialViewer, city = "New York", latitude = 40.7128, longitude = -74.0060)
                val deck = service(homeSparseMeters = null).queryDeck(socialViewer, SwipeDeckRequestDto(radiusMeters = 5_000, limit = 10))
                // JdbcHomeSparseRadius: 100 km for anyone in Travel mode.
                assertEquals(100_000, deck.contactReachMeters)
                assertFalse(deck.beyond(nycLocal))
            }
        }

        "31 far like attempts are capped but never block a near like" {
            runBlocking {
                val swipe = service(rateLimitService = RateLimitService(SwipeReachCountingRateLimitRepository()))
                val deck = swipe.queryDeck(freeViewer, SwipeDeckRequestDto(radiusMeters = 250_000, limit = 20))
                repeat(30) { attempt ->
                    val refused = assertFailsWith<SwipeException> { swipe.submitAction(freeViewer, deck.actionOn(far, SwipeAction.LIKE)) }
                    assertEquals(DestinationReachPolicy.SELECT_REQUIRED_CODE, refused.code, "attempt ${attempt + 1}")
                }
                // The 31st far attempt is capped...
                val capped = assertFailsWith<SwipeException> { swipe.submitAction(freeViewer, deck.actionOn(far, SwipeAction.LIKE)) }
                assertEquals("RATE_LIMITED", capped.code)
                // ...and a like within reach still goes through.
                assertTrue(swipe.submitAction(freeViewer, deck.actionOn(near, SwipeAction.LIKE)).recorded)
            }
        }

        "a thin home deck relaxes no farther than the viewer's reach" {
            runBlocking {
                // Free in a city (reach 100 km) asks for 100 km and gets three people, under the low-water
                // mark of a 30-card page: the deck is thin, but it no longer relaxes to 250 km and deals
                // someone they can't like.
                val city = service().queryDeck(freeViewer, SwipeDeckRequestDto(radiusMeters = 100_000, limit = 30))
                assertTrue(city.items.none { it.userId == far.toString() })
                assertTrue(city.items.none { it.beyondReach })
                // Select has no reach rule: the thin deck relaxes to 250 km as before.
                val select = service().queryDeck(selectViewer, SwipeDeckRequestDto(radiusMeters = 100_000, limit = 30))
                assertTrue(select.items.any { it.userId == far.toString() })
                // A rural Free member (home sparse radius 500 km) relaxes to their reach, and can like.
                val rural = service(homeSparseMeters = null).queryDeck(freeViewer, SwipeDeckRequestDto(radiusMeters = 100_000, limit = 30))
                assertTrue(rural.items.any { it.userId == far.toString() && !it.beyondReach })
            }
        }

        "a rewound pass on a far card comes back marked" {
            runBlocking {
                val swipe = service()
                val deck = swipe.queryDeck(socialViewer, SwipeDeckRequestDto(radiusMeters = 250_000, limit = 20))
                assertTrue(swipe.submitAction(socialViewer, deck.actionOn(far, SwipeAction.PASS)).recorded)
                val rewound = swipe.rewind(socialViewer)
                assertTrue(rewound.rewound)
                val card = assertNotNull(rewound.card)
                assertEquals(far.toString(), card.userId)
                assertTrue(card.beyondReach)
            }
        }

        "someone far who liked the viewer stays locked on the card (never reveals the paid Likes You), and liking back is never refused" {
            runBlocking {
                subscriptions[far] = subscription(far, SubscriptionTier.SELECT)
                val swipe = service()
                val theirDeck = swipe.queryDeck(far, SwipeDeckRequestDto(radiusMeters = 250_000, limit = 20))
                assertTrue(swipe.submitAction(far, theirDeck.actionOn(freeViewer, SwipeAction.LIKE)).recorded)

                val deck = swipe.queryDeck(freeViewer, SwipeDeckRequestDto(radiusMeters = 250_000, limit = 20))
                // Shown locked: an unlocked far card would reveal who liked a Free member (S2-2 review).
                assertTrue(deck.beyond(far))
                val likeBack = swipe.likeBack(freeViewer, LikeBackRequestDto(targetUserId = far.toString()))
                assertTrue(likeBack.recorded)
                assertNotNull(likeBack.match)
            }
        }

        "at 0 likes, a far person who liked the viewer and one who did not both answer OUT_OF_LIKES (S2-6a review)" {
            runBlocking {
                val farStranger = UUID.randomUUID()
                dataSource.insertDiscoverableUser(farStranger, "FarStranger", age = 36, longitude = -121.4954, latitude = 38.5826)
                subscriptions[far] = subscription(far, SubscriptionTier.SELECT)
                val swipe = service()
                val theirDeck = swipe.queryDeck(far, SwipeDeckRequestDto(radiusMeters = 250_000, limit = 20))
                assertTrue(swipe.submitAction(far, theirDeck.actionOn(freeViewer, SwipeAction.LIKE)).recorded)
                dataSource.setLikeWindow(freeViewer, Instant.now().minus(Duration.ofHours(1)), used = 50)

                val deck = swipe.queryDeck(freeViewer, SwipeDeckRequestDto(radiusMeters = 250_000, limit = 20))
                for (target in listOf(far, farStranger)) {
                    val refused =
                        assertFailsWith<SwipeException> { swipe.submitAction(freeViewer, deck.actionOn(target, SwipeAction.LIKE)) }
                    assertEquals("OUT_OF_LIKES", refused.code, "toward $target")
                }
                assertEquals(0, dataSource.reachTestSwipeCount(freeViewer, far))
            }
        }

        "a far like allowed only if it matches that loses the last like to a race answers as any far like (S2-6a review)" {
            runBlocking {
                subscriptions[far] = subscription(far, SubscriptionTier.SELECT)
                val theirSwipe = service()
                val theirDeck = theirSwipe.queryDeck(far, SwipeDeckRequestDto(radiusMeters = 250_000, limit = 20))
                assertTrue(theirSwipe.submitAction(far, theirDeck.actionOn(freeViewer, SwipeAction.LIKE)).recorded)
                // The window is used up, but the pre-check still sees one like left: a racing like took it
                // between the check and the record.
                dataSource.setLikeWindow(freeViewer, Instant.now().minus(Duration.ofHours(1)), used = 50)
                val jdbc = JdbcSwipeRepository(dataSource)
                val racing =
                    object : SwipeRepository by jdbc {
                        override suspend fun findLikeAllowance(
                            actorUserId: UUID,
                            cap: SwipeLikeCap,
                            now: Instant,
                        ): SwipeLikeAllowance = SwipeLikeAllowance(remaining = 1, resetsAt = null)
                    }
                val swipe = service(repository = racing)

                val deck = swipe.queryDeck(freeViewer, SwipeDeckRequestDto(radiusMeters = 250_000, limit = 20))
                val refused = assertFailsWith<SwipeException> { swipe.submitAction(freeViewer, deck.actionOn(far, SwipeAction.LIKE)) }

                assertEquals(DestinationReachPolicy.SELECT_REQUIRED_CODE, refused.code)
                assertEquals(0, dataSource.reachTestSwipeCount(freeViewer, far))
            }
        }

        "a like sent on a locked far card that liked the viewer is recorded and matches (try it, match if mutual)" {
            runBlocking {
                subscriptions[far] = subscription(far, SubscriptionTier.SELECT)
                val swipe = service()
                val theirDeck = swipe.queryDeck(far, SwipeDeckRequestDto(radiusMeters = 250_000, limit = 20))
                assertTrue(swipe.submitAction(far, theirDeck.actionOn(freeViewer, SwipeAction.LIKE)).recorded)

                val deck = swipe.queryDeck(freeViewer, SwipeDeckRequestDto(radiusMeters = 250_000, limit = 20))
                assertTrue(deck.beyond(far), "the card still says needs Select")
                val liked = swipe.submitAction(freeViewer, deck.actionOn(far, SwipeAction.LIKE))
                assertTrue(liked.recorded)
                assertNotNull(liked.match)
            }
        }

        "a refused far Pineapple Like spends nothing; a tied far one spends exactly one" {
            runBlocking {
                dataSource.grantInventory(freeViewer, "pineapple_like", 3)
                val swipe = service()
                val deck = swipe.queryDeck(freeViewer, SwipeDeckRequestDto(radiusMeters = 250_000, limit = 20))
                // Reach is decided before the spend: the refusal leaves the inventory untouched.
                val refused = assertFailsWith<SwipeException> { swipe.submitAction(freeViewer, deck.actionOn(far, SwipeAction.PINEAPPLE_LIKE)) }
                assertEquals(DestinationReachPolicy.SELECT_REQUIRED_CODE, refused.code)
                assertEquals(3, dataSource.inventoryQuantity(freeViewer, "pineapple_like"))
                assertEquals(0, dataSource.reachTestSwipeCount(freeViewer, far))

                // Control: once far has liked the viewer, the same card's Pineapple Like matches on the
                // spot, so it lands and spends one.
                subscriptions[far] = subscription(far, SubscriptionTier.SELECT)
                val theirDeck = swipe.queryDeck(far, SwipeDeckRequestDto(radiusMeters = 250_000, limit = 20))
                assertTrue(swipe.submitAction(far, theirDeck.actionOn(freeViewer, SwipeAction.LIKE)).recorded)
                val pineapple = swipe.submitAction(freeViewer, deck.actionOn(far, SwipeAction.PINEAPPLE_LIKE))
                assertTrue(pineapple.recorded)
                assertNotNull(pineapple.match)
                assertEquals(2, dataSource.inventoryQuantity(freeViewer, "pineapple_like"))
            }
        }

        "a rewound like from the far person unlocks nothing: the far like is refused and recorded nowhere" {
            runBlocking {
                subscriptions[far] = subscription(far, SubscriptionTier.SELECT)
                val swipe = service()
                val theirDeck = swipe.queryDeck(far, SwipeDeckRequestDto(radiusMeters = 250_000, limit = 20))
                assertTrue(swipe.submitAction(far, theirDeck.actionOn(freeViewer, SwipeAction.LIKE)).recorded)
                dataSource.reachTestRewindAll(actor = far)

                val deck = swipe.queryDeck(freeViewer, SwipeDeckRequestDto(radiusMeters = 250_000, limit = 20))
                val refused = assertFailsWith<SwipeException> { swipe.submitAction(freeViewer, deck.actionOn(far, SwipeAction.LIKE)) }
                assertEquals(DestinationReachPolicy.SELECT_REQUIRED_CODE, refused.code)
                assertEquals(0, dataSource.reachTestSwipeCount(freeViewer, far))
            }
        }

        "a far Pineapple Like with nothing to spend answers the same, before reach, whether or not they liked the viewer" {
            runBlocking {
                // The Free viewer holds no Pineapple Like. The inventory is answered before the reach
                // decision, so a far liker and a far non-liker get the same code after the same work
                // (no record transaction, no rollback): neither a code nor a timing Likes You oracle.
                val farNonLiker = UUID.fromString("00000000-0000-0000-0000-00000000d208")
                dataSource.insertDiscoverableUser(farNonLiker, "Far Stranger", age = 36, longitude = -121.4945, latitude = 38.5817)
                subscriptions[far] = subscription(far, SubscriptionTier.SELECT)
                val swipe = service()
                val theirDeck = swipe.queryDeck(far, SwipeDeckRequestDto(radiusMeters = 250_000, limit = 20))
                assertTrue(swipe.submitAction(far, theirDeck.actionOn(freeViewer, SwipeAction.LIKE)).recorded)

                val deck = swipe.queryDeck(freeViewer, SwipeDeckRequestDto(radiusMeters = 250_000, limit = 20))
                val toLiker = assertFailsWith<SwipeException> { swipe.submitAction(freeViewer, deck.actionOn(far, SwipeAction.PINEAPPLE_LIKE)) }
                val toStranger =
                    assertFailsWith<SwipeException> { swipe.submitAction(freeViewer, deck.actionOn(farNonLiker, SwipeAction.PINEAPPLE_LIKE)) }
                assertEquals("PINEAPPLE_LIKE_INVENTORY_REQUIRED", toLiker.code)
                assertEquals(toLiker.code, toStranger.code)
                assertEquals(0, dataSource.reachTestSwipeCount(freeViewer, far))
                assertEquals(0, dataSource.reachTestSwipeCount(freeViewer, farNonLiker))
            }
        }

        "a far Pineapple Like note to someone with notes off answers the same whether or not they liked the viewer" {
            runBlocking {
                val farLiker = UUID.fromString("00000000-0000-0000-0000-00000000d207")
                dataSource.insertDiscoverableUser(farLiker, "Far Liker", age = 36, longitude = -121.4945, latitude = 38.5817)
                subscriptions[farLiker] = subscription(farLiker, SubscriptionTier.SELECT)
                dataSource.reachTestSetNotesAllowed(far, allowed = false)
                dataSource.reachTestSetNotesAllowed(farLiker, allowed = false)
                dataSource.grantInventory(freeViewer, "pineapple_like", 3)
                val swipe = service()
                val theirDeck = swipe.queryDeck(farLiker, SwipeDeckRequestDto(radiusMeters = 250_000, limit = 20))
                assertTrue(swipe.submitAction(farLiker, theirDeck.actionOn(freeViewer, SwipeAction.LIKE)).recorded)

                val deck = swipe.queryDeck(freeViewer, SwipeDeckRequestDto(radiusMeters = 250_000, limit = 20))
                val codes =
                    listOf(far, farLiker).map { target ->
                        assertFailsWith<SwipeException> {
                            swipe.submitAction(freeViewer, deck.actionOn(target, SwipeAction.PINEAPPLE_LIKE).copy(noteText = "Hi"))
                        }.code
                    }
                assertEquals(codes[0], codes[1])
                assertEquals(0, dataSource.reachTestSwipeCount(freeViewer, far))
                assertEquals(0, dataSource.reachTestSwipeCount(freeViewer, farLiker))
                assertEquals(3, dataSource.inventoryQuantity(freeViewer, "pineapple_like"))
            }
        }

        "a like allowed only if it matches is never recorded or paid for without the match" {
            runBlocking {
                // The record step re-checks under the pair lock: if the target's like went between the
                // reach check and the record (here it never existed), the like rolls back, unit included.
                dataSource.grantInventory(freeViewer, "pineapple_like", 3)
                val result =
                    JdbcSwipeRepository(dataSource).recordSwipeActionAndMarkCard(
                        actionId = UUID.randomUUID(),
                        actorUserId = freeViewer,
                        targetUserId = far,
                        action = SwipeAction.PINEAPPLE_LIKE,
                        sessionId = UUID.randomUUID(),
                        cardTokenHash = "unused",
                        now = Instant.now(),
                        spendInventory = SwipeInventorySpend.PINEAPPLE_LIKE,
                        requireMatch = true,
                    )
                assertTrue(result.requiredMatchMissing)
                assertFalse(result.recorded)
                assertNull(result.match)
                assertEquals(0, dataSource.reachTestSwipeCount(freeViewer, far))
                assertEquals(3, dataSource.inventoryQuantity(freeViewer, "pineapple_like"))
            }
        }
    })

/** Counts every call per key, so the hourly caps are reached exactly at their limits. */
private class SwipeReachCountingRateLimitRepository : RateLimitRepository {
    private val counts = mutableMapOf<String, Long>()

    override suspend fun increment(
        key: String,
        windowSeconds: Long,
    ): RateLimitCounter {
        val next = (counts[key] ?: 0L) + 1
        counts[key] = next
        return RateLimitCounter(count = next, ttlSeconds = windowSeconds)
    }

    override suspend fun current(key: String): RateLimitCounter? = counts[key]?.let { RateLimitCounter(count = it, ttlSeconds = 3_600) }
}

private fun DataSource.reachTestSetNotesAllowed(
    userId: UUID,
    allowed: Boolean,
) {
    connection.use { connection ->
        connection.prepareStatement("UPDATE discovery_settings SET allow_intro_notes = ? WHERE user_id = ?").use { statement ->
            statement.setBoolean(1, allowed)
            statement.setObject(2, userId)
            statement.executeUpdate()
        }
    }
}

private fun DataSource.reachTestRewindAll(actor: UUID) {
    connection.use { connection ->
        connection.prepareStatement("UPDATE swipe_actions SET rewound_at = now() WHERE actor_user_id = ? AND rewound_at IS NULL").use { statement ->
            statement.setObject(1, actor)
            statement.executeUpdate()
        }
    }
}

private fun DataSource.reachTestSwipeCount(
    actor: UUID,
    target: UUID,
): Int =
    connection.use { connection ->
        connection
            .prepareStatement("SELECT COUNT(*) FROM swipe_actions WHERE actor_user_id = ? AND target_user_id = ?")
            .use { statement ->
                statement.setObject(1, actor)
                statement.setObject(2, target)
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }
    }
