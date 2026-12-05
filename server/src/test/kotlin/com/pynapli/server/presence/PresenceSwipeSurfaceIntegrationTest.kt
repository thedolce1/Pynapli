package com.pynapli.server.presence

import com.pynapli.server.auth.AuthService
import com.pynapli.server.auth.SessionRecord
import com.pynapli.server.auth.security.Sha256
import com.pynapli.server.grid.insertActiveTravelLocation
import com.pynapli.server.grid.insertBlock
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.grid.setVisibleWhileTraveling
import com.pynapli.server.safety.JdbcBlockRepository
import com.pynapli.server.swipe.JdbcRecentlyDealtLookup
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.testsupport.SingleSessionAuthRepository
import com.pynapli.shared.network.dto.PresenceDeltaDto
import com.pynapli.shared.network.dto.PresenceStreamSubscribeDto
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

/**
 * S2-7: live presence on Swipe cards. A Swipe-only member (grid_visible = false) is live on the Swipe
 * surface and never through the Grid surface; an incognito member always reads "offline"; a block
 * either way is filtered; the emission gate admits anyone some surface could show, and each socket
 * keeps only what its own surface could show. Real eligibility queries against the test database.
 */
class PresenceSwipeSurfaceIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val gridGate = JdbcPresenceVisibility(dataSource)
    private val swipeGate = JdbcPresenceVisibility(dataSource, setOf(PresenceSurface.SWIPE))
    private val anySurfaceGate = JdbcPresenceVisibility(dataSource, setOf(PresenceSurface.GRID, PresenceSurface.SWIPE))
    private val emissionGate = JdbcPresenceSurfaceEligibility(dataSource)
    private val streamJson =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
    }

    private fun member(id: UUID = UUID.randomUUID()): UUID = id.also { dataSource.insertDiscoverableUser(it, "Member", age = 30, longitude = -122.08, latitude = 37.42) }

    private fun DataSource.exec(
        sql: String,
        userId: UUID,
    ) {
        connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                statement.setObject(1, userId)
                statement.executeUpdate()
            }
        }
    }

    private fun swipeOnlyMember(): UUID = member().also { dataSource.exec("UPDATE discovery_settings SET grid_visible = false WHERE user_id = ?", it) }

    private fun gridOnlyMember(): UUID = member().also { dataSource.exec("UPDATE discovery_settings SET swipe_visible = false WHERE user_id = ?", it) }

    private fun incognitoMember(): UUID = member().also { dataSource.exec("UPDATE discovery_settings SET incognito = true WHERE user_id = ?", it) }

    private fun travellingHiddenMember(): UUID =
        member().also {
            dataSource.insertActiveTravelLocation(it, "Elsewhere", latitude = 40.71, longitude = -74.0)
            dataSource.setVisibleWhileTraveling(it, false)
        }

    @Test
    fun eachSurfaceGateReadsItsOwnFlagAndSharesEveryOtherRule() =
        runBlocking {
            val both = member()
            val swipeOnly = swipeOnlyMember()
            val gridOnly = gridOnlyMember()
            val incognito = incognitoMember()
            val travelHidden = travellingHiddenMember()
            val asked = listOf(both, swipeOnly, gridOnly, incognito, travelHidden, UUID.randomUUID())

            assertEquals(setOf(both, gridOnly), gridGate.broadcastableAmong(asked))
            assertEquals(setOf(both, swipeOnly), swipeGate.broadcastableAmong(asked))
            assertEquals(setOf(both, swipeOnly, gridOnly), anySurfaceGate.broadcastableAmong(asked))
            for (gate in listOf(gridGate, swipeGate, anySurfaceGate)) {
                assertEquals(asked.filter { gate.broadcastable(it) }.toSet(), gate.broadcastableAmong(asked))
                assertFalse(gate.broadcastable(incognito), "incognito is never broadcastable")
                assertFalse(gate.broadcastable(travelHidden), "hidden while travelling is never broadcastable")
            }
        }

    @Test
    fun theSwipeSnapshotAnswersSwipeOnlyMembersAndTheGridSnapshotNeverDoes() =
        runBlocking {
            val viewer = member()
            val swipeOnly = swipeOnlyMember()
            val gridOnly = gridOnlyMember()
            val incognito = incognitoMember()
            val blocked = member().also { dataSource.insertBlock(blockerUserId = it, blockedUserId = viewer) }
            val everyone = listOf(swipeOnly, gridOnly, incognito, blocked)
            val snapshots = snapshotService(online = everyone.toSet())

            val onSwipe = snapshots.snapshot(viewer, everyone, PresenceSurface.SWIPE).associate { it.userId to it.online }
            assertEquals(
                mapOf(
                    swipeOnly.toString() to true,
                    gridOnly.toString() to false,
                    incognito.toString() to false,
                    blocked.toString() to false,
                ),
                onSwipe,
            )
            val onGrid = snapshots.snapshot(viewer, everyone, PresenceSurface.GRID).associate { it.userId to it.online }
            assertEquals(
                mapOf(
                    swipeOnly.toString() to false,
                    gridOnly.toString() to true,
                    incognito.toString() to false,
                    blocked.toString() to false,
                ),
                onGrid,
            )
        }

    @Test
    fun theEmissionGateEmitsForSwipeOnlyMembersButNeverForIncognitoOnes() =
        runBlocking {
            val swipeOnly = swipeOnlyMember()
            val incognito = incognitoMember()
            val broadcaster = PresenceBroadcaster()
            val service =
                PresenceService(
                    repository = SurfaceEmitPresence(),
                    broadcaster = broadcaster,
                    broadcastSurfaces = emissionGate::surfacesOf,
                )
            coroutineScope {
                val received = mutableListOf<PresenceDeltaDto>()
                val job = broadcaster.deltas.onEach { received += it }.launchIn(this)
                withTimeoutOrNull(2_000) { broadcaster.subscriptionCount.first { it > 0 } }
                service.refreshOnline(incognito)
                service.refreshOnline(swipeOnly)
                withTimeoutOrNull(2_000) { while (received.isEmpty()) delay(5) }
                delay(100)
                job.cancel()
                assertEquals(listOf(swipeOnly.toString()), received.map { it.userId })
            }
        }

    @Test
    fun aGridSocketNeverCarriesASwipeOnlyMembersTransitions() =
        testApplication {
            val viewer = member()
            val swipeOnly = swipeOnlyMember()
            val both = member()
            val broadcaster = PresenceBroadcaster()
            val token = "grid-viewer"
            application {
                configurePresenceStreamRoutes(
                    authService = singleSessionAuthService(token, viewer),
                    broadcaster = broadcaster,
                    blockRepository = JdbcBlockRepository(dataSource),
                    snapshots = snapshotService(online = setOf(swipeOnly, both)),
                    snapshotMinIntervalMillis = 0,
                )
            }
            val client = createClient { install(ClientWebSockets) }
            runBlocking {
                client.webSocket("/v1/presence/stream", request = { header(HttpHeaders.Authorization, "Bearer $token") }) {
                    // A frame without a surface is the Grid, as every client before S2-7 sent it.
                    send(Frame.Text(subscribeJson(listOf(swipeOnly, both), surface = null)))
                    // `map` is inline, so the suspending read is allowed in it (List(n) { } is not).
                    val snapshot = (1..2).map { next() }.associate { it.userId to it.online }
                    assertEquals(mapOf(swipeOnly.toString() to false, both.toString() to true), snapshot)

                    // The swipe-only member's transition is emitted (the Swipe surface may show them) but
                    // this Grid socket drops it: the next frame is the control member's.
                    withTimeout(10_000) { broadcaster.subscriptionCount.first { it > 0 } }
                    broadcaster.emitGated(swipeOnly, online = false)
                    broadcaster.emitGated(both, online = false)
                    val delta = next()
                    assertEquals(both.toString(), delta.userId)
                    assertEquals(false, delta.online)
                }
            }
        }

    @Test
    fun aSwipeSocketCarriesSwipeOnlyMembersAndFiltersIncognitoAndBlocked() =
        testApplication {
            val viewer = member()
            val swipeOnly = swipeOnlyMember()
            val incognito = incognitoMember()
            val blocked = member().also { dataSource.insertBlock(blockerUserId = viewer, blockedUserId = it) }
            val gridOnly = gridOnlyMember()
            // All four were dealt to the viewer, so only the surface and privacy rules decide.
            listOf(swipeOnly, incognito, blocked, gridOnly).forEach { deal(viewer, it) }
            val broadcaster = PresenceBroadcaster()
            val token = "swipe-viewer"
            application {
                configurePresenceStreamRoutes(
                    authService = singleSessionAuthService(token, viewer),
                    broadcaster = broadcaster,
                    blockRepository = JdbcBlockRepository(dataSource),
                    snapshots = snapshotService(online = setOf(swipeOnly, incognito, blocked, gridOnly)),
                    snapshotMinIntervalMillis = 0,
                    swipeWatchScope = dealtScope,
                )
            }
            val client = createClient { install(ClientWebSockets) }
            runBlocking {
                client.webSocket("/v1/presence/stream", request = { header(HttpHeaders.Authorization, "Bearer $token") }) {
                    val watched = listOf(swipeOnly, incognito, blocked, gridOnly)
                    send(Frame.Text(subscribeJson(watched, surface = PresenceStreamSubscribeDto.SURFACE_SWIPE)))
                    val snapshot = watched.map { next() }.associate { it.userId to it.online }
                    assertEquals(
                        mapOf(
                            swipeOnly.toString() to true,
                            incognito.toString() to false,
                            blocked.toString() to false,
                            gridOnly.toString() to false,
                        ),
                        snapshot,
                    )
                    // Transitions for the gated members are dropped; the swipe-only member's arrives.
                    withTimeout(10_000) { broadcaster.subscriptionCount.first { it > 0 } }
                    broadcaster.emitGated(incognito, online = false)
                    broadcaster.emitGated(blocked, online = false)
                    broadcaster.emitGated(gridOnly, online = false)
                    broadcaster.emitGated(swipeOnly, online = false)
                    val delta = next()
                    assertEquals(swipeOnly.toString(), delta.userId)
                    assertEquals(false, delta.online)
                }
            }
        }

    @Test
    fun anUnknownSurfaceIsIgnoredAndASwipeWatchIsCappedTightly() {
        val ids = List(MAX_SWIPE_PRESENCE_SUBSCRIPTION + 10) { UUID.randomUUID().toString() }
        val swipe = presenceWatchFor(PresenceStreamSubscribeDto(userIds = ids, surface = PresenceStreamSubscribeDto.SURFACE_SWIPE))
        assertEquals(PresenceSurface.SWIPE, swipe?.surface)
        assertEquals(ids.take(MAX_SWIPE_PRESENCE_SUBSCRIPTION).map(UUID::fromString).toSet(), swipe?.userIds)

        val grid = presenceWatchFor(PresenceStreamSubscribeDto(userIds = ids))
        assertEquals(PresenceSurface.GRID, grid?.surface)
        assertEquals(ids.size, grid?.userIds?.size)
        assertEquals(PresenceSurface.GRID, presenceWatchFor(PresenceStreamSubscribeDto(userIds = ids, surface = "grid"))?.surface)

        // A Swipe watch starts with nothing live until the dealt cards are resolved (fail closed).
        assertEquals(emptySet(), swipe?.live)
        assertEquals(grid?.userIds, grid?.live)
        assertEquals(null, presenceWatchFor(PresenceStreamSubscribeDto(userIds = ids, surface = "tonight")))
        assertTrue(PresenceSurface.entries.all { PresenceSurface.fromWire(it.wire) == it })
    }

    // --- S2-7 review: a Swipe watch follows only cards dealt to this viewer -------------------------

    @Test
    fun theBatchedDealtLookupCoversOwnersAndShownPartnersWithinTheDay() =
        runBlocking {
            val viewer = member()
            val owner = member()
            val shownPartner = member()
            val stale = member().also { deal(viewer, it, hoursAgo = 25) }
            val dealtToSomeoneElse = member().also { deal(member(), it) }
            val stranger = member()
            deal(viewer, owner, shownPartner = shownPartner)
            val lookup = JdbcRecentlyDealtLookup(dataSource)
            val asked = listOf(owner, shownPartner, stale, dealtToSomeoneElse, stranger)

            assertEquals(setOf(owner, shownPartner), lookup.recentlyDealtAmong(viewer, asked))
            // The batched read and the single read never disagree.
            assertEquals(asked.filter { lookup.wasRecentlyDealt(viewer, it) }.toSet(), lookup.recentlyDealtAmong(viewer, asked))
            assertEquals(emptySet(), lookup.recentlyDealtAmong(viewer, emptyList()))
        }

    @Test
    fun aSwipeWatchOfAnIdNeverDealtReadsOfflineAndCarriesNoTransitions() =
        testApplication {
            val viewer = member()
            val owner = swipeOnlyMember()
            val shownPartner = swipeOnlyMember()
            // Off the Grid and never dealt to the viewer: before the review, any id could be watched here.
            val stranger = swipeOnlyMember()
            val stale = swipeOnlyMember().also { deal(viewer, it, hoursAgo = 25) }
            deal(viewer, owner, shownPartner = shownPartner)
            val broadcaster = PresenceBroadcaster()
            val token = "swipe-dealt-viewer"
            application {
                configurePresenceStreamRoutes(
                    authService = singleSessionAuthService(token, viewer),
                    broadcaster = broadcaster,
                    blockRepository = JdbcBlockRepository(dataSource),
                    snapshots = snapshotService(online = setOf(owner, shownPartner, stranger, stale)),
                    snapshotMinIntervalMillis = 0,
                    swipeWatchScope = dealtScope,
                )
            }
            val client = createClient { install(ClientWebSockets) }
            runBlocking {
                client.webSocket("/v1/presence/stream", request = { header(HttpHeaders.Authorization, "Bearer $token") }) {
                    val watched = listOf(owner, shownPartner, stranger, stale)
                    send(Frame.Text(subscribeJson(watched, surface = PresenceStreamSubscribeDto.SURFACE_SWIPE)))
                    val snapshot = watched.map { next() }.associate { it.userId to it.online }
                    assertEquals(
                        mapOf(
                            owner.toString() to true,
                            shownPartner.toString() to true,
                            // The very same "offline" frame as an ineligible member.
                            stranger.toString() to false,
                            stale.toString() to false,
                        ),
                        snapshot,
                    )
                    withTimeout(10_000) { broadcaster.subscriptionCount.first { it > 0 } }
                    broadcaster.emitGated(stranger, online = false)
                    broadcaster.emitGated(stale, online = false)
                    broadcaster.emitGated(shownPartner, online = false)
                    val delta = next()
                    assertEquals(shownPartner.toString(), delta.userId, "a never-dealt id's transition leaked")
                    assertEquals(false, delta.online)
                }
            }
        }

    @Test
    fun aSwipeWatchWithoutADealtScopeHasNothingLive() =
        testApplication {
            val viewer = member()
            val dealt = swipeOnlyMember().also { deal(viewer, it) }
            val token = "swipe-no-scope"
            application {
                configurePresenceStreamRoutes(
                    authService = singleSessionAuthService(token, viewer),
                    broadcaster = PresenceBroadcaster(),
                    blockRepository = JdbcBlockRepository(dataSource),
                    snapshots = snapshotService(online = setOf(dealt)),
                    snapshotMinIntervalMillis = 0,
                )
            }
            val client = createClient { install(ClientWebSockets) }
            runBlocking {
                client.webSocket("/v1/presence/stream", request = { header(HttpHeaders.Authorization, "Bearer $token") }) {
                    send(Frame.Text(subscribeJson(listOf(dealt), surface = PresenceStreamSubscribeDto.SURFACE_SWIPE)))
                    assertEquals(false, next().online)
                }
            }
        }

    @Test
    fun aFailingDealtLookupLeavesTheSwipeWatchWithNothingLive() =
        runBlocking {
            val id = UUID.randomUUID()
            val requested = presenceWatchFor(PresenceStreamSubscribeDto(listOf(id.toString()), PresenceStreamSubscribeDto.SURFACE_SWIPE))!!
            val failing = SwipePresenceWatchScope { _, _ -> error("db down") }
            assertEquals(emptySet(), resolveSwipeWatch(requested, UUID.randomUUID(), failing).live)
            assertEquals(emptySet(), resolveSwipeWatch(requested, UUID.randomUUID(), null).live)
            // A scope can never widen the watch beyond the ids asked for.
            val greedy = SwipePresenceWatchScope { _, _ -> setOf(id, UUID.randomUUID()) }
            assertEquals(setOf(id), resolveSwipeWatch(requested, UUID.randomUUID(), greedy).live)
            // A Grid watch is untouched by the scope.
            val grid = presenceWatchFor(PresenceStreamSubscribeDto(listOf(id.toString())))!!
            assertEquals(setOf(id), resolveSwipeWatch(grid, UUID.randomUUID(), failing).live)
        }

    @Test
    fun oneSocketSwitchingGridSwipeGridReSnapshotsAndFiltersByItsCurrentSurface() =
        testApplication {
            val viewer = member()
            val gridOnly = gridOnlyMember()
            val swipeOnly = swipeOnlyMember()
            // Both dealt, so on Swipe only the surface flag tells them apart.
            listOf(gridOnly, swipeOnly).forEach { deal(viewer, it) }
            val broadcaster = PresenceBroadcaster()
            val token = "switching-viewer"
            application {
                configurePresenceStreamRoutes(
                    authService = singleSessionAuthService(token, viewer),
                    broadcaster = broadcaster,
                    blockRepository = JdbcBlockRepository(dataSource),
                    snapshots = snapshotService(online = setOf(gridOnly, swipeOnly)),
                    snapshotMinIntervalMillis = 0,
                    swipeWatchScope = dealtScope,
                )
            }
            val client = createClient { install(ClientWebSockets) }
            val watched = listOf(gridOnly, swipeOnly)
            // (surface, the member live on it, the member it must drop), in the order one socket switches.
            val phases =
                listOf(
                    Triple(PresenceStreamSubscribeDto.SURFACE_GRID, gridOnly, swipeOnly),
                    Triple(PresenceStreamSubscribeDto.SURFACE_SWIPE, swipeOnly, gridOnly),
                    Triple(PresenceStreamSubscribeDto.SURFACE_GRID, gridOnly, swipeOnly),
                )
            runBlocking {
                client.webSocket("/v1/presence/stream", request = { header(HttpHeaders.Authorization, "Bearer $token") }) {
                    for ((surface, live, dropped) in phases) {
                        send(Frame.Text(subscribeJson(watched, surface = surface)))
                        // Same ids, new surface: answered again, by the new surface's rules.
                        val snapshot = watched.map { next() }.associate { it.userId to it.online }
                        assertEquals(mapOf(live.toString() to true, dropped.toString() to false), snapshot, "snapshot on $surface")
                        withTimeout(10_000) { broadcaster.subscriptionCount.first { it > 0 } }
                        broadcaster.emitGated(dropped, online = false)
                        broadcaster.emitGated(live, online = false)
                        val delta = next()
                        assertEquals(live.toString(), delta.userId, "transition on $surface")
                    }
                }
            }
        }

    // --- S2-7 second review: the dealt answer is read again on a long-lived socket -----------------

    @Test
    fun theBatchedDealtLookupLeavesOutUnmatchedPairsEitherWay() =
        runBlocking {
            // Fixed ids, so one pair is stored (viewer, other) and the other (other, viewer): SQL that
            // handled only one order fails every run, not a third of them.
            val viewer = member(UUID.fromString("80000000-0000-4000-8000-000000000001"))
            val unmatchedOwner = member(UUID.fromString("f0000000-0000-4000-8000-000000000002"))
            val partnerOnUnmatchedCard = member()
            val owner = member()
            val unmatchedPartner = member(UUID.fromString("10000000-0000-4000-8000-000000000003"))
            val untouched = member()
            deal(viewer, unmatchedOwner, shownPartner = partnerOnUnmatchedCard)
            deal(viewer, owner, shownPartner = unmatchedPartner)
            deal(viewer, untouched)
            // One unmatched by the other side, one by the viewer: both directions count.
            unmatch(viewer, unmatchedOwner, by = unmatchedOwner)
            unmatch(viewer, unmatchedPartner, by = viewer)
            val asked = listOf(unmatchedOwner, partnerOnUnmatchedCard, owner, unmatchedPartner, untouched)

            assertEquals(setOf(owner, untouched), JdbcRecentlyDealtLookup(dataSource).recentlyDealtAmong(viewer, asked))
        }

    @Test
    fun aLongLivedSwipeWatchStopsFollowingACardOnceItsDayRunsOut() =
        liveSwipeWatchDropsACard { viewer, card -> ageDeal(viewer, card, hoursAgo = 25) }

    @Test
    fun aLongLivedSwipeWatchStopsFollowingACardOnceThePairUnmatched() =
        liveSwipeWatchDropsACard { viewer, card -> unmatch(viewer, card, by = card) }

    /**
     * A Swipe socket watches [card] and a control; both are live. [change] makes [card] no longer
     * watchable without any new frame; once the bound has passed, [card]'s next transition is dropped
     * and the socket re-answers it with the ordinary "offline" frame, while the control stays live.
     */
    private fun liveSwipeWatchDropsACard(change: (viewer: UUID, card: UUID) -> Unit) =
        testApplication {
            val viewer = member()
            val card = swipeOnlyMember().also { deal(viewer, it) }
            val control = swipeOnlyMember().also { deal(viewer, it) }
            val broadcaster = PresenceBroadcaster()
            val clock = SwipeWatchTestClock()
            val token = "long-lived-swipe-${UUID.randomUUID()}"
            application {
                configurePresenceStreamRoutes(
                    authService = singleSessionAuthService(token, viewer),
                    broadcaster = broadcaster,
                    blockRepository = JdbcBlockRepository(dataSource),
                    snapshots = snapshotService(online = setOf(card, control)),
                    snapshotMinIntervalMillis = 0,
                    swipeWatchScope = dealtScope,
                    clock = clock,
                    swipeWatchRefreshMillis = BOUND_MILLIS,
                )
            }
            val client = createClient { install(ClientWebSockets) }
            runBlocking {
                client.webSocket("/v1/presence/stream", request = { header(HttpHeaders.Authorization, "Bearer $token") }) {
                    send(Frame.Text(subscribeJson(listOf(card, control), surface = PresenceStreamSubscribeDto.SURFACE_SWIPE)))
                    val snapshot = (1..2).map { next() }.associate { it.userId to it.online }
                    assertEquals(mapOf(card.toString() to true, control.toString() to true), snapshot)

                    change(viewer, card)
                    clock.advance(BOUND_MILLIS)
                    withTimeout(10_000) { broadcaster.subscriptionCount.first { it > 0 } }
                    // No new frame: only the bound makes the socket read the dealt answer again.
                    broadcaster.emitGated(card, online = true)
                    broadcaster.emitGated(control, online = false)
                    val seen =
                        receiveUntil { frames ->
                            frames.any { it.userId == control.toString() && !it.online } &&
                                frames.any { it.userId == card.toString() }
                        }
                    assertFalse(seen.any { it.userId == card.toString() && it.online }, "a card no longer watchable went live: $seen")
                    assertTrue(seen.any { it.userId == card.toString() && !it.online }, "the dropped card was not re-answered offline")
                }
            }
        }

    @Test
    fun theSameFrameResentAfterANewDealGoesLiveOnceTheBoundHasPassed() =
        testApplication {
            val viewer = member()
            val card = swipeOnlyMember()
            val clock = SwipeWatchTestClock()
            val token = "resent-frame-${UUID.randomUUID()}"
            application {
                configurePresenceStreamRoutes(
                    authService = singleSessionAuthService(token, viewer),
                    broadcaster = PresenceBroadcaster(),
                    blockRepository = JdbcBlockRepository(dataSource),
                    snapshots = snapshotService(online = setOf(card)),
                    snapshotMinIntervalMillis = 0,
                    swipeWatchScope = dealtScope,
                    clock = clock,
                    swipeWatchRefreshMillis = BOUND_MILLIS,
                )
            }
            val client = createClient { install(ClientWebSockets) }
            runBlocking {
                client.webSocket("/v1/presence/stream", request = { header(HttpHeaders.Authorization, "Bearer $token") }) {
                    val frame = subscribeJson(listOf(card), surface = PresenceStreamSubscribeDto.SURFACE_SWIPE)
                    send(Frame.Text(frame))
                    val first = next()
                    assertEquals(card.toString(), first.userId)
                    assertFalse(first.online, "never dealt yet: offline")

                    deal(viewer, card)
                    clock.advance(BOUND_MILLIS)
                    // The identical frame, no transition emitted: the re-read answers the card's real state.
                    send(Frame.Text(frame))
                    val answer = next()
                    assertEquals(card.toString(), answer.userId)
                    assertTrue(answer.online, "a card dealt since the last answer never went live")
                }
            }
        }

    @Test
    fun aStaleSwipeWatchIsReadAgainOncePerBoundNotOncePerDelta() =
        testApplication {
            val viewer = member()
            val card = swipeOnlyMember().also { deal(viewer, it) }
            val control = swipeOnlyMember().also { deal(viewer, it) }
            val broadcaster = PresenceBroadcaster()
            val clock = SwipeWatchTestClock()
            val calls = AtomicInteger()
            val counting =
                SwipePresenceWatchScope { viewerId, ids ->
                    calls.incrementAndGet()
                    dealtScope.watchableAmong(viewerId, ids)
                }
            val token = "once-per-bound-${UUID.randomUUID()}"
            application {
                configurePresenceStreamRoutes(
                    authService = singleSessionAuthService(token, viewer),
                    broadcaster = broadcaster,
                    blockRepository = JdbcBlockRepository(dataSource),
                    snapshots = snapshotService(online = setOf(card, control)),
                    snapshotMinIntervalMillis = 0,
                    swipeWatchScope = counting,
                    clock = clock,
                    swipeWatchRefreshMillis = BOUND_MILLIS,
                )
            }
            val client = createClient { install(ClientWebSockets) }
            runBlocking {
                client.webSocket("/v1/presence/stream", request = { header(HttpHeaders.Authorization, "Bearer $token") }) {
                    send(Frame.Text(subscribeJson(listOf(card, control), surface = PresenceStreamSubscribeDto.SURFACE_SWIPE)))
                    (1..2).map { next() }
                    assertEquals(1, calls.get())

                    clock.advance(BOUND_MILLIS)
                    withTimeout(10_000) { broadcaster.subscriptionCount.first { it > 0 } }
                    repeat(3) { broadcaster.emitGated(card, online = it % 2 == 0) }
                    broadcaster.emitGated(control, online = false)
                    // Deltas are forwarded in order, so once the control's arrives every card delta was filtered.
                    receiveUntil { frames -> frames.any { it.userId == control.toString() && !it.online } }
                    assertEquals(2, calls.get(), "the dealt lookup ran per delta instead of once per bound")
                }
            }
        }

    @Test
    fun aFailedReReadLeavesNothingLiveAndIsNotRetriedPerDelta() =
        testApplication {
            val viewer = member()
            val card = swipeOnlyMember().also { deal(viewer, it) }
            val broadcaster = PresenceBroadcaster()
            val clock = SwipeWatchTestClock()
            val calls = AtomicInteger()
            val failingAfterFirst =
                SwipePresenceWatchScope { viewerId, ids ->
                    if (calls.incrementAndGet() == 1) dealtScope.watchableAmong(viewerId, ids) else error("db down")
                }
            val token = "failed-reread-${UUID.randomUUID()}"
            application {
                configurePresenceStreamRoutes(
                    authService = singleSessionAuthService(token, viewer),
                    broadcaster = broadcaster,
                    blockRepository = JdbcBlockRepository(dataSource),
                    snapshots = snapshotService(online = setOf(card)),
                    snapshotMinIntervalMillis = 0,
                    swipeWatchScope = failingAfterFirst,
                    clock = clock,
                    swipeWatchRefreshMillis = BOUND_MILLIS,
                )
            }
            val client = createClient { install(ClientWebSockets) }
            runBlocking {
                client.webSocket("/v1/presence/stream", request = { header(HttpHeaders.Authorization, "Bearer $token") }) {
                    send(Frame.Text(subscribeJson(listOf(card), surface = PresenceStreamSubscribeDto.SURFACE_SWIPE)))
                    assertTrue(next().online)

                    clock.advance(BOUND_MILLIS)
                    withTimeout(10_000) { broadcaster.subscriptionCount.first { it > 0 } }
                    repeat(3) { broadcaster.emitGated(card, online = true) }
                    // Fail closed: the card's transitions are dropped and it is re-answered "offline".
                    val answer = next()
                    assertEquals(card.toString(), answer.userId)
                    assertFalse(answer.online, "a failed re-read kept the card live")
                    delay(300)
                    assertEquals(2, calls.get(), "a failed re-read was retried per delta")
                }
            }
        }

    private fun ageDeal(
        viewer: UUID,
        owner: UUID,
        hoursAgo: Int,
    ) {
        dataSource.connection.use { connection ->
            connection
                .prepareStatement(
                    "UPDATE swipe_deck_cards SET dealt_at = now() - (? * interval '1 hour') WHERE viewer_user_id = ? AND target_user_id = ?",
                ).use { statement ->
                    statement.setInt(1, hoursAgo)
                    statement.setObject(2, viewer)
                    statement.setObject(3, owner)
                    statement.executeUpdate()
                }
        }
    }

    /** Records the pair as unmatched; ordered in SQL (Kotlin and Postgres order UUIDs differently). */
    private fun unmatch(
        a: UUID,
        b: UUID,
        by: UUID,
    ) {
        dataSource.connection.use { connection ->
            connection
                .prepareStatement(
                    "INSERT INTO swipe_unmatches (user_a, user_b, unmatched_by_user_id) " +
                        "VALUES (LEAST(?::uuid, ?::uuid), GREATEST(?::uuid, ?::uuid), ?)",
                ).use { statement ->
                    statement.setObject(1, a)
                    statement.setObject(2, b)
                    statement.setObject(3, a)
                    statement.setObject(4, b)
                    statement.setObject(5, by)
                    statement.executeUpdate()
                }
        }
    }

    private suspend fun io.ktor.client.plugins.websocket.DefaultClientWebSocketSession.receiveUntil(
        done: (List<PresenceDeltaDto>) -> Boolean,
    ): List<PresenceDeltaDto> {
        val seen = mutableListOf<PresenceDeltaDto>()
        while (!done(seen)) seen += next()
        return seen
    }

    /** Deals [owner]'s card (with [shownPartner]'s mini, if any) to [viewer], [hoursAgo] hours ago. */
    private fun deal(
        viewer: UUID,
        owner: UUID,
        shownPartner: UUID? = null,
        hoursAgo: Int = 0,
    ) {
        val sessionId = UUID.randomUUID()
        dataSource.connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    INSERT INTO swipe_deck_sessions (
                        id, deck_session_token, deck_session_token_hash, viewer_user_id, scope_hash,
                        radius_meters, page_limit, generated_at, expires_at
                    )
                    VALUES (?, ?, ?, ?, 'scope', 50000, 10, now() - (? * interval '1 hour'),
                            now() - (? * interval '1 hour') + interval '30 minutes')
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, sessionId)
                    statement.setString(2, "token-$sessionId")
                    statement.setString(3, "hash-$sessionId")
                    statement.setObject(4, viewer)
                    statement.setInt(5, hoursAgo)
                    statement.setInt(6, hoursAgo)
                    statement.executeUpdate()
                }
            connection
                .prepareStatement(
                    """
                    INSERT INTO swipe_deck_cards (
                        id, deck_session_id, viewer_user_id, target_user_id, card_token_hash, position, dealt_at,
                        shown_partner_user_id
                    )
                    VALUES (?, ?, ?, ?, ?, 0, now() - (? * interval '1 hour'), ?)
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, UUID.randomUUID())
                    statement.setObject(2, sessionId)
                    statement.setObject(3, viewer)
                    statement.setObject(4, owner)
                    statement.setString(5, "card-$sessionId")
                    statement.setInt(6, hoursAgo)
                    statement.setObject(7, shownPartner)
                    statement.executeUpdate()
                }
        }
    }

    private val dealtScope =
        JdbcRecentlyDealtLookup(dataSource).let { lookup ->
            SwipePresenceWatchScope { viewerId, userIds -> lookup.recentlyDealtAmong(viewerId, userIds) }
        }

    private fun snapshotService(online: Set<UUID>) =
        PresenceSnapshotService(
            presenceService = PresenceService(SurfaceTestPresence(online)),
            visibility = gridGate,
            blockRepository = JdbcBlockRepository(dataSource),
            swipeVisibility = swipeGate,
        )

    /** Emits [userId]'s transition as production does: flagged with the surfaces the emission gate reads. */
    private suspend fun PresenceBroadcaster.emitGated(
        userId: UUID,
        online: Boolean,
    ) {
        emit(
            PresenceTransition.of(
                PresenceDeltaDto(userId.toString(), online = online, lastActiveAt = MINUTE),
                emissionGate.surfacesOf(userId),
            ),
        )
    }

    private fun subscribeJson(
        ids: List<UUID>,
        surface: String?,
    ): String =
        streamJson.encodeToString(
            PresenceStreamSubscribeDto.serializer(),
            PresenceStreamSubscribeDto(userIds = ids.map { it.toString() }, surface = surface),
        )

    private suspend fun io.ktor.client.plugins.websocket.DefaultClientWebSocketSession.next(): PresenceDeltaDto {
        val frame = withTimeout(10_000) { incoming.receive() }
        val text = (frame as? Frame.Text)?.readText() ?: fail("Expected text frame")
        return streamJson.decodeFromString(PresenceDeltaDto.serializer(), text)
    }

    private fun singleSessionAuthService(
        token: String,
        userId: UUID,
    ): AuthService {
        val issued = Instant.now()
        val session =
            SessionRecord(
                id = UUID.randomUUID(),
                userId = userId,
                accessTokenHash = Sha256.hash(token),
                refreshTokenHash = Sha256.hash("refresh-$token"),
                accessExpiresAt = issued.plus(1, ChronoUnit.HOURS),
                refreshExpiresAt = issued.plus(30, ChronoUnit.DAYS),
                revokedAt = null,
                userStatus = "active",
            )
        return AuthService(SingleSessionAuthRepository(session))
    }

    private companion object {
        const val MINUTE = "2026-12-05T10:00:00Z"

        // The re-read bound the S2-7 second-review tests inject; their clock jumps past it, never sleeps.
        const val BOUND_MILLIS = 60_000L
    }
}

/** A clock the Swipe-watch tests move by hand (the presence route reads `millis()`). */
private class SwipeWatchTestClock(
    @Volatile private var nowMillis: Long = Instant.parse("2026-12-05T10:00:00Z").toEpochMilli(),
) : Clock() {
    fun advance(millis: Long) {
        nowMillis += millis
    }

    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock = this

    override fun instant(): Instant = Instant.ofEpochMilli(nowMillis)

    override fun millis(): Long = nowMillis
}

private class SurfaceTestPresence(
    private val online: Set<UUID>,
) : PresenceRepository {
    override suspend fun heartbeat(userId: UUID): PresenceState = PresenceState(online = true, expiresInSeconds = 900)

    override suspend fun onlineUserIds(userIds: Collection<UUID>): Set<UUID> = userIds.filterTo(mutableSetOf()) { it in online }
}

private class SurfaceEmitPresence : PresenceRepository {
    private val online = mutableSetOf<UUID>()

    override suspend fun heartbeat(userId: UUID): PresenceState = PresenceState(online = true, expiresInSeconds = 900, cameOnline = online.add(userId))

    override suspend fun onlineUserIds(userIds: Collection<UUID>): Set<UUID> = userIds.filterTo(mutableSetOf()) { it in online }
}
