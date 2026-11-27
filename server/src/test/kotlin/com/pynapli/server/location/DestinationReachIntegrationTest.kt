package com.pynapli.server.location

import com.pynapli.server.activity.ActivityException
import com.pynapli.server.activity.ActivityService
import com.pynapli.server.activity.JdbcActivityRepository
import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.grid.insertActiveProfileLink
import com.pynapli.server.grid.insertActiveTravelLocation
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.grid.insertMatch
import com.pynapli.server.messaging.JdbcMessagingRepository
import com.pynapli.server.messaging.MessagingException
import com.pynapli.server.messaging.MessagingService
import com.pynapli.server.subscriptions.SubscriptionRecord
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.testsupport.StaticSubscriptionRepository
import com.pynapli.shared.network.dto.CreateDirectConversationRequestDto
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
 * point) is refused with DESTINATION_SELECT_REQUIRED, while every existing tie still works and Select
 * is unchanged. Profile views from beyond reach are not recorded on any plan, so browsing a
 * destination never announces the browser there.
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

        fun policy(): DestinationReachPolicy =
            DestinationReachPolicy(
                repository = JdbcDestinationReachRepository(dataSource),
                subscriptionService = SubscriptionService(StaticSubscriptionRepository(own = subscriptions), entitlementCacheTtl = Duration.ZERO),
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

        "an existing tie is never refused: a thread, a match, something they sent, a profile link" {
            runBlocking {
                // A Select member in New York Sparked the Free viewer first: replying is allowed.
                subscriptions[nycLocal] = reachSubscription(nycLocal, SubscriptionTier.SELECT)
                val nycSecond = UUID.fromString("00000000-0000-0000-0000-00000000c406")
                dataSource.insertDiscoverableUser(nycSecond, "Jo", age = 35, longitude = -74.0061, latitude = 40.7129)
                assertTrue(activity().sendFlirt(nycLocal, freeViewer).sent)
                assertFalse(policy().requiresSelect(freeViewer, nycLocal))

                // A match.
                assertTrue(policy().requiresSelect(freeViewer, nycSecond))
                dataSource.insertMatch(freeViewer, nycSecond)
                assertFalse(policy().requiresSelect(freeViewer, nycSecond))

                // A thread that already exists (Select opened it while nearby, say).
                val nycThird = UUID.fromString("00000000-0000-0000-0000-00000000c407")
                dataSource.insertDiscoverableUser(nycThird, "Riley", age = 36, longitude = -74.0062, latitude = 40.7130)
                subscriptions[nycThird] = reachSubscription(nycThird, SubscriptionTier.SELECT)
                messaging().createDirectConversation(nycThird, CreateDirectConversationRequestDto(targetUserId = freeViewer.toString()))
                assertFalse(policy().requiresSelect(freeViewer, nycThird))

                // Linked partners.
                val nycFourth = UUID.fromString("00000000-0000-0000-0000-00000000c408")
                dataSource.insertDiscoverableUser(nycFourth, "Kim", age = 31, longitude = -74.0063, latitude = 40.7131)
                dataSource.insertActiveProfileLink(freeViewer, nycFourth)
                assertFalse(policy().requiresSelect(freeViewer, nycFourth))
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
    })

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
