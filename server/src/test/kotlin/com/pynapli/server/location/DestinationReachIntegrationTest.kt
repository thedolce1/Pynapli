package com.pynapli.server.location

import com.pynapli.server.activity.ActivityException
import com.pynapli.server.activity.ActivityService
import com.pynapli.server.activity.JdbcActivityRepository
import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.grid.grantTestPlan
import com.pynapli.server.grid.insertActiveProfileLink
import com.pynapli.server.grid.insertActiveTravelLocation
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.grid.insertMatch
import com.pynapli.server.messaging.JdbcMessagingRepository
import com.pynapli.server.messaging.MessagingException
import com.pynapli.server.messaging.MessagingService
import com.pynapli.server.safety.RateLimitCounter
import com.pynapli.server.safety.RateLimitRepository
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.subscriptions.SubscriptionRecord
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.testsupport.StaticSubscriptionRepository
import com.pynapli.shared.network.dto.CreateDirectConversationRequestDto
import com.pynapli.shared.network.dto.SendMessageRequestDto
import com.pynapli.shared.network.dto.SubscriptionTier
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * G3-C "what stays Select": on Free and Social, starting a chat, a Spark or an album request toward
 * someone beyond the actor's real reach (100 km from where they really are, or from their own Travel
 * point) is refused with DESTINATION_SELECT_REQUIRED, while every tie the actor can see still works
 * and Select is unchanged. Nothing the target sent the actor (a view, Spark, album request, like) is a
 * tie: allowing a far action for it would reveal the paid Viewed Me / Likes You lists. Profile views
 * from beyond reach are not recorded on any plan, so browsing a destination never announces the
 * browser there.
 */
class DestinationReachIntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        val freeViewer = UUID.fromString("00000000-0000-0000-0000-00000000c401")
        val selectViewer = UUID.fromString("00000000-0000-0000-0000-00000000c402")
        val socialViewer = UUID.fromString("00000000-0000-0000-0000-00000000c403")
        val nycLocal = UUID.fromString("00000000-0000-0000-0000-00000000c404")
        val sfLocal = UUID.fromString("00000000-0000-0000-0000-00000000c405")
        val subscriptions = mutableMapOf<UUID, SubscriptionRecord>()

        fun reachSubscription(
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
            subscriptions[selectViewer] = reachSubscription(selectViewer, SubscriptionTier.SELECT)
            subscriptions[socialViewer] = reachSubscription(socialViewer, SubscriptionTier.SOCIAL)
            // Three viewers at home in San Francisco, one local there, one local in New York.
            dataSource.insertDiscoverableUser(freeViewer, "Free", age = 38, longitude = -122.4194, latitude = 37.7749)
            dataSource.insertDiscoverableUser(selectViewer, "Select", age = 39, longitude = -122.4195, latitude = 37.7750)
            dataSource.insertDiscoverableUser(socialViewer, "Social", age = 40, longitude = -122.4196, latitude = 37.7751)
            dataSource.insertDiscoverableUser(sfLocal, "Sam", age = 33, longitude = -122.4197, latitude = 37.7752)
            dataSource.insertDiscoverableUser(nycLocal, "Maya", age = 34, longitude = -74.0060, latitude = 40.7128)
        }

        fun policy(rateLimitService: RateLimitService? = null): DestinationReachPolicy =
            DestinationReachPolicy(
                repository = JdbcDestinationReachRepository(dataSource),
                subscriptionService = SubscriptionService(StaticSubscriptionRepository(own = subscriptions), entitlementCacheTtl = Duration.ZERO),
                rateLimitService = rateLimitService,
                // G3-G, as in production. This sparse test area reaches 500 km; every far fixture here
                // (Los Angeles ~560 km, New York ~4,100 km) is past it, so each answer is unchanged.
                homeSparseRadius = JdbcHomeSparseRadius(dataSource),
            )

        fun messaging(): MessagingService =
            MessagingService(
                repository = JdbcMessagingRepository(dataSource, contactBlockTokens = ContactBlockTokens.localDevelopment()),
                destinationReachPolicy = policy(),
            )

        fun activity(): ActivityService =
            ActivityService(
                repository = JdbcActivityRepository(dataSource, contactBlockTokens = ContactBlockTokens.localDevelopment()),
                destinationReachPolicy = policy(),
            )

        "Free can't start a chat, a Spark or an album request with someone in another city" {
            runBlocking {
                val chat =
                    assertFailsWith<MessagingException> {
                        messaging().createDirectConversation(freeViewer, CreateDirectConversationRequestDto(targetUserId = nycLocal.toString()))
                    }
                assertEquals("DESTINATION_SELECT_REQUIRED", chat.code)
                val spark = assertFailsWith<ActivityException> { activity().sendFlirt(freeViewer, nycLocal) }
                assertEquals("DESTINATION_SELECT_REQUIRED", spark.code)
                val album = assertFailsWith<ActivityException> { activity().requestAlbumAccess(freeViewer, nycLocal) }
                assertEquals("DESTINATION_SELECT_REQUIRED", album.code)
                assertEquals(0, dataSource.reachTestEventCount(actor = freeViewer, recipient = nycLocal))
            }
        }

        "Free reaches people nearby exactly as before" {
            runBlocking {
                messaging().createDirectConversation(freeViewer, CreateDirectConversationRequestDto(targetUserId = sfLocal.toString()))
                assertTrue(activity().sendFlirt(freeViewer, sfLocal).sent)
            }
        }

        "Select reaches people anywhere, and Social reaches people where its Travel preview is" {
            runBlocking {
                messaging().createDirectConversation(selectViewer, CreateDirectConversationRequestDto(targetUserId = nycLocal.toString()))
                assertTrue(activity().sendFlirt(selectViewer, nycLocal).sent)

                assertTrue(policy().requiresSelect(socialViewer, nycLocal))
                dataSource.insertActiveTravelLocation(userId = socialViewer, city = "New York", latitude = 40.7128, longitude = -74.0060)
                assertFalse(policy().requiresSelect(socialViewer, nycLocal))
            }
        }

        "a tie the actor can see is never refused: a thread in their inbox, a match, a profile link, a trip" {
            runBlocking {
                // A match.
                val nycSecond = UUID.fromString("00000000-0000-0000-0000-00000000c406")
                dataSource.insertDiscoverableUser(nycSecond, "Jo", age = 35, longitude = -74.0061, latitude = 40.7129)
                assertTrue(policy().requiresSelect(freeViewer, nycSecond))
                dataSource.insertMatch(freeViewer, nycSecond)
                assertFalse(policy().requiresSelect(freeViewer, nycSecond))

                // A thread a Select member in New York opened: no tie while it is empty (the Free viewer's
                // inbox doesn't show it), a tie once it holds a message the Free viewer can read.
                val nycThird = UUID.fromString("00000000-0000-0000-0000-00000000c407")
                dataSource.insertDiscoverableUser(nycThird, "Riley", age = 36, longitude = -74.0062, latitude = 40.7130)
                subscriptions[nycThird] = reachSubscription(nycThird, SubscriptionTier.SELECT)
                val opened = messaging().createDirectConversation(nycThird, CreateDirectConversationRequestDto(targetUserId = freeViewer.toString()))
                assertTrue(policy().requiresSelect(freeViewer, nycThird), "an empty thread the target opened is invisible to the actor")
                messaging().sendMessage(nycThird, opened.conversation.conversationId, SendMessageRequestDto(body = "Hi from New York"))
                assertFalse(policy().requiresSelect(freeViewer, nycThird))
                messaging().createDirectConversation(freeViewer, CreateDirectConversationRequestDto(targetUserId = nycThird.toString()))

                // Linked partners.
                val nycFourth = UUID.fromString("00000000-0000-0000-0000-00000000c408")
                dataSource.insertDiscoverableUser(nycFourth, "Kim", age = 31, longitude = -74.0063, latitude = 40.7131)
                dataSource.insertActiveProfileLink(freeViewer, nycFourth)
                assertFalse(policy().requiresSelect(freeViewer, nycFourth))

                // A "Visiting soon" trip the target announced into the Free viewer's area.
                val nycFifth = UUID.fromString("00000000-0000-0000-0000-00000000c409")
                dataSource.insertDiscoverableUser(nycFifth, "Lee", age = 32, longitude = -74.0064, latitude = 40.7132)
                assertTrue(policy().requiresSelect(freeViewer, nycFifth))
                dataSource.reachTestInsertAnnouncedTrip(nycFifth, longitude = -122.4194, latitude = 37.7749)
                assertFalse(policy().requiresSelect(freeViewer, nycFifth))
                assertTrue(activity().sendFlirt(freeViewer, nycFifth).sent)
            }
        }

        "nothing the target sent is a tie: a view, Spark, album request, like or rewound like never unlocks a far action" {
            runBlocking {
                // A Select member in New York Sparks the Free viewer (Select is never refused), and their
                // view, album request and like are in the Free viewer's Activity (paid to reveal).
                subscriptions[nycLocal] = reachSubscription(nycLocal, SubscriptionTier.SELECT)
                assertTrue(activity().sendFlirt(nycLocal, freeViewer).sent)
                for (eventType in listOf("profile_view", "album_request", "swipe_like")) {
                    dataSource.reachTestExec(
                        "INSERT INTO activity_events (id, recipient_user_id, actor_user_id, event_type) VALUES (?, ?, ?, '$eventType')",
                        UUID.randomUUID(),
                        freeViewer,
                        nycLocal,
                    )
                }
                dataSource.reachTestExec(
                    "INSERT INTO swipe_actions (id, actor_user_id, target_user_id, action) VALUES (?, ?, ?, 'like')",
                    UUID.randomUUID(),
                    nycLocal,
                    freeViewer,
                )
                // Another New Yorker liked the Free viewer and rewound it.
                val rewoundLiker = UUID.fromString("00000000-0000-0000-0000-00000000c40a")
                dataSource.insertDiscoverableUser(rewoundLiker, "Rewound", age = 37, longitude = -74.0065, latitude = 40.7133)
                dataSource.reachTestExec(
                    "INSERT INTO swipe_actions (id, actor_user_id, target_user_id, action, rewound_at) VALUES (?, ?, ?, 'like', now())",
                    UUID.randomUUID(),
                    rewoundLiker,
                    freeViewer,
                )

                for (target in listOf(nycLocal, rewoundLiker)) {
                    assertTrue(policy().requiresSelect(freeViewer, target), "target $target")
                    val chat =
                        assertFailsWith<MessagingException> {
                            messaging().createDirectConversation(freeViewer, CreateDirectConversationRequestDto(targetUserId = target.toString()))
                        }
                    assertEquals("DESTINATION_SELECT_REQUIRED", chat.code, "chat to $target")
                    val spark = assertFailsWith<ActivityException> { activity().sendFlirt(freeViewer, target) }
                    assertEquals("DESTINATION_SELECT_REQUIRED", spark.code, "Spark to $target")
                    val album = assertFailsWith<ActivityException> { activity().requestAlbumAccess(freeViewer, target) }
                    assertEquals("DESTINATION_SELECT_REQUIRED", album.code, "album request to $target")
                }
                // Only a Swipe like may use the target's LIVE like, because it matches on the spot; a
                // rewound like never counts. Chat, Spark and album requests never ask for it.
                assertEquals(DestinationReachDecision.ALLOWED_IF_MATCH, policy().decide(freeViewer, nycLocal, allowMutualLike = true))
                assertEquals(DestinationReachDecision.SELECT_REQUIRED, policy().decide(freeViewer, nycLocal))
                assertEquals(DestinationReachDecision.SELECT_REQUIRED, policy().decide(freeViewer, rewoundLiker, allowMutualLike = true))
                // Social is metered the same way; Select is never refused.
                assertTrue(policy().requiresSelect(socialViewer, nycLocal))
                assertEquals(DestinationReachDecision.ALLOWED, policy().decide(selectViewer, rewoundLiker))
                assertEquals(DestinationReachDecision.ALLOWED, policy().decide(selectViewer, nycLocal, allowMutualLike = true))
            }
        }

        "a view from beyond reach is not recorded on any plan, so browsing never announces the browser" {
            runBlocking {
                activity().recordProfileView(selectViewer, nycLocal)
                activity().recordProfileView(freeViewer, nycLocal)
                assertEquals(0, dataSource.reachTestEventCount(actor = selectViewer, recipient = nycLocal))
                assertEquals(0, dataSource.reachTestEventCount(actor = freeViewer, recipient = nycLocal))
                // Nearby views are recorded as before.
                activity().recordProfileView(freeViewer, sfLocal)
                assertEquals(1, dataSource.reachTestEventCount(actor = freeViewer, recipient = sfLocal))
            }
        }

        "an incognito target answers identically at 50 km and at 500 km (no location oracle)" {
            runBlocking {
                val near = UUID.fromString("00000000-0000-0000-0000-00000000c411")
                val far = UUID.fromString("00000000-0000-0000-0000-00000000c412")
                // About 50 km south of the viewer, and Los Angeles (about 560 km).
                dataSource.insertDiscoverableUser(near, "Near", age = 30, longitude = -122.4194, latitude = 37.3249)
                dataSource.insertDiscoverableUser(far, "Far", age = 31, longitude = -118.2437, latitude = 34.0522)
                dataSource.reachTestSetIncognito(near)
                dataSource.reachTestSetIncognito(far)

                assertEquals(policy().requiresSelect(freeViewer, near), policy().requiresSelect(freeViewer, far))
                assertFalse(policy().requiresSelect(freeViewer, far), "never judged for a hidden target")
                val nearOutcome = runCatching { activity().sendFlirt(freeViewer, near).sent.toString() }.getOrElse { (it as? ActivityException)?.code ?: "error" }
                val farOutcome = runCatching { activity().sendFlirt(freeViewer, far).sent.toString() }.getOrElse { (it as? ActivityException)?.code ?: "error" }
                assertEquals(nearOutcome, farOutcome)
                val nearChat =
                    runCatching {
                        messaging().createDirectConversation(freeViewer, CreateDirectConversationRequestDto(targetUserId = near.toString()))
                        "ok"
                    }.getOrElse { (it as? MessagingException)?.code ?: "error" }
                val farChat =
                    runCatching {
                        messaging().createDirectConversation(freeViewer, CreateDirectConversationRequestDto(targetUserId = far.toString()))
                        "ok"
                    }.getOrElse { (it as? MessagingException)?.code ?: "error" }
                assertEquals(nearChat, farChat)
            }
        }

        "far attempts are capped per actor; past the cap a near target is still allowed (S2-2)" {
            runBlocking {
                val limiter = RateLimitService(ReachTestCountingRateLimitRepository())
                val capped = policy(limiter)
                // Before the cap: nearby is allowed and never spends it.
                repeat(40) { assertEquals(DestinationReachDecision.ALLOWED, capped.decide(freeViewer, sfLocal)) }
                repeat(30) { attempt ->
                    assertEquals(DestinationReachDecision.SELECT_REQUIRED, capped.decide(freeViewer, nycLocal), "attempt ${attempt + 1}")
                }
                // Past it: far answers RATE_LIMITED; near and hidden targets stay allowed (before S2-2 a
                // Free member who swiped a city browse was locked out of every like, near ones too).
                val hidden = UUID.fromString("00000000-0000-0000-0000-00000000c413")
                dataSource.insertDiscoverableUser(hidden, "Hidden", age = 30, longitude = -118.2437, latitude = 34.0522)
                dataSource.reachTestSetIncognito(hidden)
                assertEquals(DestinationReachDecision.RATE_LIMITED, capped.decide(freeViewer, nycLocal))
                assertEquals(DestinationReachDecision.ALLOWED, capped.decide(freeViewer, sfLocal))
                assertEquals(DestinationReachDecision.ALLOWED, capped.decide(freeViewer, hidden))
                // A tie never consults distance, so it is still allowed.
                dataSource.insertMatch(freeViewer, nycLocal)
                assertEquals(DestinationReachDecision.ALLOWED, capped.decide(freeViewer, nycLocal))
            }
        }

        "beyondReachAmong agrees with requiresSelect on distance and ties; a live like is only the Swipe like's exception" {
            runBlocking {
                val hidden = UUID.fromString("00000000-0000-0000-0000-00000000c415")
                val tied = UUID.fromString("00000000-0000-0000-0000-00000000c416")
                dataSource.insertDiscoverableUser(hidden, "Hidden", age = 30, longitude = -74.0062, latitude = 40.7130)
                dataSource.reachTestSetIncognito(hidden)
                dataSource.insertDiscoverableUser(tied, "Tied", age = 31, longitude = -74.0063, latitude = 40.7131)
                dataSource.insertMatch(freeViewer, tied)
                val targets = listOf(sfLocal, nycLocal, hidden, tied, UUID.randomUUID())
                val reach = policy().contactReachMetersFor(freeViewer) ?: error("Free is metered")
                val batch = policy().beyondReachAmong(freeViewer, targets, reach)
                assertEquals(setOf(nycLocal), batch)
                // Near, far, not discoverable, unknown and a match tie: the batch and the like rule agree.
                targets.forEach { target -> assertEquals(policy().requiresSelect(freeViewer, target), target in batch, "target $target") }

                // A far person who LIKED the viewer is no tie: the card stays locked and the rule agrees, so
                // nothing reveals who liked a Free member. Only a Swipe like toward them goes through
                // (ALLOWED_IF_MATCH), because it matches on the spot.
                val farLiker = UUID.fromString("00000000-0000-0000-0000-00000000c417")
                dataSource.insertDiscoverableUser(farLiker, "Far Liker", age = 32, longitude = -74.0064, latitude = 40.7132)
                dataSource.reachTestExec(
                    "INSERT INTO swipe_actions (id, actor_user_id, target_user_id, action) VALUES (?, ?, ?, 'like')",
                    UUID.randomUUID(),
                    farLiker,
                    freeViewer,
                )
                assertTrue(policy().requiresSelect(freeViewer, farLiker), "a like received is not a tie")
                assertTrue(farLiker in policy().beyondReachAmong(freeViewer, listOf(farLiker), reach), "and the card stays locked")
                assertEquals(DestinationReachDecision.ALLOWED_IF_MATCH, policy().decide(freeViewer, farLiker, allowMutualLike = true))
                // Select is never metered: no reach, nothing beyond it.
                assertEquals(null, policy().contactReachMetersFor(selectViewer))
            }
        }

        "a far conversation unlocks the card only when the actor can see it in their inbox" {
            runBlocking {
                // Both far people are on Select so they can open a chat from New York; the actor is the
                // Select viewer in San Francisco (beyondReachAmong never reads the plan: reach is passed).
                val openedByTarget = UUID.fromString("00000000-0000-0000-0000-00000000c418")
                val openedByActor = UUID.fromString("00000000-0000-0000-0000-00000000c419")
                dataSource.insertDiscoverableUser(openedByTarget, "Opener", age = 33, longitude = -74.0065, latitude = 40.7133)
                dataSource.insertDiscoverableUser(openedByActor, "Opened", age = 34, longitude = -74.0066, latitude = 40.7134)
                subscriptions[openedByTarget] = reachSubscription(openedByTarget, SubscriptionTier.SELECT)
                // An empty conversation the TARGET opened: invisible to the actor until written in, so
                // it must not unlock the card ("this person opened a chat with you").
                messaging().createDirectConversation(openedByTarget, CreateDirectConversationRequestDto(targetUserId = selectViewer.toString()))
                // An empty conversation the ACTOR opened: in their own inbox, a tie they already know.
                messaging().createDirectConversation(selectViewer, CreateDirectConversationRequestDto(targetUserId = openedByActor.toString()))

                val batch = policy().beyondReachAmong(selectViewer, listOf(openedByTarget, openedByActor), DestinationReachPolicy.REACH_METERS)
                assertEquals(setOf(openedByTarget), batch)
            }
        }

        "an actor with no location of their own is refused; a target with none stays reachable" {
            runBlocking {
                dataSource.reachTestDeleteLocation(freeViewer)
                assertTrue(policy().requiresSelect(freeViewer, sfLocal))
                assertTrue(policy().requiresSelect(freeViewer, nycLocal))
                // Unless a tie exists.
                dataSource.insertMatch(freeViewer, sfLocal)
                assertFalse(policy().requiresSelect(freeViewer, sfLocal))
                // A target without a location: nothing to judge.
                dataSource.reachTestRestoreLocation(freeViewer, longitude = -122.4194, latitude = 37.7749)
                dataSource.reachTestDeleteLocation(nycLocal)
                assertFalse(policy().requiresSelect(freeViewer, nycLocal))
            }
        }

        "a traveller's home never changes the answer: only their Travel point is judged" {
            runBlocking {
                // Sam lives in San Francisco and is in New York in Travel mode. One Free viewer sits next
                // to Sam's home, another ~560 km away in Los Angeles; both are far from the Travel point.
                val farFromHome = UUID.fromString("00000000-0000-0000-0000-00000000c414")
                dataSource.insertDiscoverableUser(farFromHome, "LA", age = 36, longitude = -118.2437, latitude = 34.0522)
                dataSource.insertActiveTravelLocation(userId = sfLocal, city = "New York", latitude = 40.7128, longitude = -74.0060)

                val nearHome = policy().requiresSelect(freeViewer, sfLocal)
                val awayFromHome = policy().requiresSelect(farFromHome, sfLocal)
                assertEquals(nearHome, awayFromHome, "the home location must not change the answer")
                assertTrue(nearHome, "judged at the Travel point, as the Grid does")
                val nearOutcome = runCatching { activity().sendFlirt(freeViewer, sfLocal).sent.toString() }.getOrElse { (it as? ActivityException)?.code ?: "error" }
                val awayOutcome = runCatching { activity().sendFlirt(farFromHome, sfLocal).sent.toString() }.getOrElse { (it as? ActivityException)?.code ?: "error" }
                assertEquals(nearOutcome, awayOutcome)
                // A Free viewer in New York, at the Travel point, reaches them.
                assertFalse(policy().requiresSelect(nycLocal, sfLocal))
            }
        }
    })

/** Counts every call per key, so the hourly cap is reached exactly at its limit. */
private class ReachTestCountingRateLimitRepository : RateLimitRepository {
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

private fun DataSource.reachTestSetIncognito(userId: UUID) {
    connection.use { connection ->
        connection.prepareStatement("UPDATE discovery_settings SET incognito = true WHERE user_id = ?").use { statement ->
            statement.setObject(1, userId)
            statement.executeUpdate()
        }
    }
}

private fun DataSource.reachTestExec(
    sql: String,
    vararg params: Any?,
) {
    connection.use { connection ->
        connection.prepareStatement(sql).use { statement ->
            params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeUpdate()
        }
    }
}

/** A "Visiting soon" trip announced to locals, starting today, at the given point. */
private fun DataSource.reachTestInsertAnnouncedTrip(
    userId: UUID,
    longitude: Double,
    latitude: Double,
) {
    grantTestPlan(userId, "select")
    connection.use { connection ->
        connection
            .prepareStatement(
                "INSERT INTO travel_trips (id, user_id, city, latitude, longitude, starts_on, ends_on, timezone, announce_to_locals) " +
                    "VALUES (?, ?, 'Trip', ?, ?, current_date, current_date + 3, 'UTC', true)",
            ).use { statement ->
                statement.setObject(1, UUID.randomUUID())
                statement.setObject(2, userId)
                statement.setDouble(3, latitude)
                statement.setDouble(4, longitude)
                statement.executeUpdate()
            }
    }
}

private fun DataSource.reachTestDeleteLocation(userId: UUID) {
    connection.use { connection ->
        connection.prepareStatement("DELETE FROM user_locations WHERE user_id = ?").use { statement ->
            statement.setObject(1, userId)
            statement.executeUpdate()
        }
    }
}

private fun DataSource.reachTestEventCount(
    actor: UUID,
    recipient: UUID,
): Int =
    connection.use { connection ->
        connection
            .prepareStatement("SELECT COUNT(*) FROM activity_events WHERE actor_user_id = ? AND recipient_user_id = ?")
            .use { statement ->
                statement.setObject(1, actor)
                statement.setObject(2, recipient)
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }
    }

private fun DataSource.reachTestRestoreLocation(
    userId: UUID,
    longitude: Double,
    latitude: Double,
) {
    connection.use { connection ->
        connection
            .prepareStatement(
                "INSERT INTO user_locations (user_id, geom, location_source, accuracy_meters) " +
                    "VALUES (?, ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography, 'gps', 12)",
            ).use { statement ->
                statement.setObject(1, userId)
                statement.setDouble(2, longitude)
                statement.setDouble(3, latitude)
                statement.executeUpdate()
            }
    }
}
