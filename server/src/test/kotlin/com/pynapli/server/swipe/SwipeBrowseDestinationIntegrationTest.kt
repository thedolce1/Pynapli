package com.pynapli.server.swipe

import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.location.BrowseTokenCodec
import com.pynapli.server.location.DestinationBrowseService
import com.pynapli.server.location.DestinationReachPolicy
import com.pynapli.server.location.JdbcDestinationReachRepository
import com.pynapli.server.location.JdbcTravelLocationRepository
import com.pynapli.server.location.TravelLocationService
import com.pynapli.server.location.asResolver
import com.pynapli.server.subscriptions.SubscriptionRecord
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.testsupport.StaticSubscriptionRepository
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
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * G3-C "Browse a city" on Swipe, at parity with the Grid: any plan is dealt a destination's deck from
 * a browse token and can pass through it; a like toward someone there needs Select
 * (DESTINATION_SELECT_REQUIRED, nothing recorded); Select likes as before; the browser is never
 * dealt to people at the destination; and a browse deck's cursor never continues the nearby deck.
 */
class SwipeBrowseDestinationIntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        val freeViewer = UUID.fromString("00000000-0000-0000-0000-00000000c501")
        val selectViewer = UUID.fromString("00000000-0000-0000-0000-00000000c502")
        val nycLocal = UUID.fromString("00000000-0000-0000-0000-00000000c503")
        val nycSecond = UUID.fromString("00000000-0000-0000-0000-00000000c504")
        val sfLocal = UUID.fromString("00000000-0000-0000-0000-00000000c505")
        val nyc = SetTravelLocationRequestDto(latitude = 40.7128, longitude = -74.0060, city = "New York")
        val subscriptions = mutableMapOf<UUID, SubscriptionRecord>()
        val browse =
            DestinationBrowseService(
                travelLocationService = TravelLocationService(JdbcTravelLocationRepository(dataSource)),
                tokenCodec = BrowseTokenCodec("swipe-browse-test-secret"),
            )

        beforeTest {
            PynapliTestDatabase.reset()
            subscriptions.clear()
            subscriptions[selectViewer] =
                SubscriptionRecord(
                    subscriptionId = UUID.randomUUID(),
                    userId = selectViewer,
                    tier = SubscriptionTier.SELECT,
                    status = "active",
                    currentPeriodStart = Instant.now().minusSeconds(86_400),
                    currentPeriodEnd = Instant.now().plusSeconds(30 * 86_400L),
                )
            dataSource.insertDiscoverableUser(freeViewer, "Free", age = 38, longitude = -122.4194, latitude = 37.7749)
            dataSource.insertDiscoverableUser(selectViewer, "Select", age = 39, longitude = -122.4195, latitude = 37.7750)
            dataSource.insertDiscoverableUser(sfLocal, "Sam", age = 33, longitude = -122.4196, latitude = 37.7751)
            dataSource.insertDiscoverableUser(nycLocal, "Maya", age = 34, longitude = -74.0060, latitude = 40.7128)
            dataSource.insertDiscoverableUser(nycSecond, "Jo", age = 35, longitude = -74.0061, latitude = 40.7129)
        }

        fun service(): SwipeService {
            val subscriptionService = SubscriptionService(StaticSubscriptionRepository(own = subscriptions), entitlementCacheTtl = Duration.ZERO)
            return SwipeService(
                repository = JdbcSwipeRepository(dataSource),
                subscriptionService = subscriptionService,
                browseCenters = browse.asResolver(),
                // G3-G production wiring: San Francisco to New York is past any home sparse radius (500 km cap).
                destinationReachPolicy =
                    DestinationReachPolicy(
                        JdbcDestinationReachRepository(dataSource),
                        subscriptionService,
                        homeSparseRadius =
                            com.pynapli.server.location
                                .JdbcHomeSparseRadius(dataSource),
                    ),
            )
        }

        fun SwipeDeckResponseDto.actionOn(
            target: UUID,
            action: String,
            token: String?,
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

        "Free is dealt the destination's deck, can pass, and can't like people there" {
            runBlocking {
                val swipe = service()
                val token = browse.start(freeViewer, nyc).browseToken
                val deck = swipe.queryDeck(freeViewer, SwipeDeckRequestDto(radiusMeters = 5_000, limit = 10, browseToken = token))
                assertEquals(setOf(nycLocal.toString(), nycSecond.toString()), deck.items.map { it.userId }.toSet())

                assertTrue(swipe.submitAction(freeViewer, deck.actionOn(nycSecond, SwipeAction.PASS, token)).recorded)
                val like =
                    assertFailsWith<SwipeException> {
                        swipe.submitAction(freeViewer, deck.actionOn(nycLocal, SwipeAction.LIKE, token))
                    }
                assertEquals("DESTINATION_SELECT_REQUIRED", like.code)
                assertEquals(0, dataSource.countSwipeActionsBetweenForBrowse(freeViewer, nycLocal))
            }
        }

        "Select likes people at the destination it browses" {
            runBlocking {
                val swipe = service()
                val token = browse.start(selectViewer, nyc).browseToken
                val deck = swipe.queryDeck(selectViewer, SwipeDeckRequestDto(radiusMeters = 5_000, limit = 10, browseToken = token))
                assertTrue(swipe.submitAction(selectViewer, deck.actionOn(nycLocal, SwipeAction.LIKE, token)).recorded)
            }
        }

        "the browser is never dealt to people at the destination, and stays dealt at home" {
            runBlocking {
                val swipe = service()
                val token = browse.start(freeViewer, nyc).browseToken
                swipe.queryDeck(freeViewer, SwipeDeckRequestDto(radiusMeters = 5_000, limit = 10, browseToken = token))

                val local = swipe.queryDeck(nycLocal, SwipeDeckRequestDto(radiusMeters = 100_000, limit = 30))
                assertFalse(local.items.any { it.userId == freeViewer.toString() })
                val home = swipe.queryDeck(sfLocal, SwipeDeckRequestDto(radiusMeters = 5_000, limit = 30))
                assertTrue(home.items.any { it.userId == freeViewer.toString() })
            }
        }

        "a browse deck's cursor never continues the nearby deck" {
            runBlocking {
                repeat(15) { index ->
                    val id = UUID.fromString("00000000-0000-0000-0000-0000000f%04d".format(index))
                    dataSource.insertDiscoverableUser(id, "NY $index", age = 30, longitude = -74.0060 + index * 0.0001, latitude = 40.7128)
                }
                val swipe = service()
                val token = browse.start(freeViewer, nyc).browseToken
                val deck = swipe.queryDeck(freeViewer, SwipeDeckRequestDto(radiusMeters = 5_000, limit = 5, browseToken = token))
                val cursor = deck.nextCursor ?: error("expected a next page")

                val crossed =
                    assertFailsWith<SwipeException> {
                        swipe.queryDeck(freeViewer, SwipeDeckRequestDto(radiusMeters = 5_000, limit = 5, cursor = cursor))
                    }
                assertEquals(SwipeDeckTokenCodec.INVALID_CURSOR, crossed.code)
            }
        }
    })

private fun javax.sql.DataSource.countSwipeActionsBetweenForBrowse(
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
