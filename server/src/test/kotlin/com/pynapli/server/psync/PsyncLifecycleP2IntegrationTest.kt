package com.pynapli.server.psync

import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.CreatePsyncSessionRequestDto
import com.pynapli.shared.network.dto.SubmitPsyncActionRequestDto
import com.pynapli.shared.network.dto.SuggestPsyncFiltersRequestDto
import com.pynapli.shared.network.dto.SwipeCardDto
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Psync P-2 (PSYNC_SPEC "Session lifecycle (P-2)"): session lifecycle and completion. Leave and decline
 * decide under the session lock, so a session that activated in between is resolved, never cancelled.
 */
class PsyncLifecycleP2IntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        beforeTest {
            PynapliTestDatabase.reset()
        }

        fun service(
            candidates: List<UUID>,
            repository: PsyncSessionRepository = JdbcPsyncSessionRepository(dataSource),
            clock: Clock = Clock.systemUTC(),
            broadcaster: PsyncBroadcaster? = null,
            subscriptions: Boolean = false,
            generator: PsyncDeckGenerator? = null,
            rateLimitService: com.pynapli.server.safety.RateLimitService? = null,
        ): PsyncSessionService =
            PsyncSessionService(
                repository = repository,
                broadcaster = broadcaster,
                rateLimitService = rateLimitService,
                subscriptionService =
                    if (subscriptions) {
                        com.pynapli.server.subscriptions.SubscriptionService(
                            com.pynapli.server.subscriptions
                                .JdbcSubscriptionRepository(dataSource),
                        )
                    } else {
                        null
                    },
                deckGenerator =
                    generator ?: object : PsyncDeckGenerator {
                        override suspend fun rankCandidates(
                            viewerUserId: UUID,
                            filters: SwipeDeckRequestDto,
                            limit: Int,
                        ): List<SwipeCardDto> =
                            candidates.take(limit).map { id ->
                                SwipeCardDto(userId = id.toString(), displayName = "Candidate ${id.toString().take(4)}", rankToken = "rank:$id")
                            }
                    },
                blockRepository =
                    com.pynapli.server.safety
                        .JdbcBlockRepository(dataSource),
                hiddenProfileRepository =
                    com.pynapli.server.safety
                        .JdbcHiddenProfileRepository(dataSource),
                travelLocationRepository =
                    com.pynapli.server.location
                        .JdbcTravelLocationRepository(dataSource),
                clock = clock,
            )

        fun seedLinkedPair(): Pair<UUID, UUID> {
            val initiator = UUID.randomUUID()
            val partner = UUID.randomUUID()
            dataSource.p2InsertUser(initiator, "Initiator")
            dataSource.p2InsertUser(partner, "Partner")
            dataSource.p2InsertActiveLink(initiator, partner)
            return initiator to partner
        }

        fun seedTarget(name: String = "Target"): UUID = UUID.randomUUID().also { dataSource.p2InsertUser(it, name) }

        suspend fun PsyncSessionService.readySession(
            initiator: UUID,
            partner: UUID,
            deckSize: Int = 25,
        ): UUID {
            val created = create(initiator, CreatePsyncSessionRequestDto(deckSize = deckSize))
            val sessionId = UUID.fromString(created.id)
            accept(sessionId, partner)
            return sessionId
        }

        suspend fun PsyncSessionService.activeSession(
            initiator: UUID,
            partner: UUID,
            deckSize: Int = 25,
        ): UUID {
            val sessionId = readySession(initiator, partner, deckSize)
            start(sessionId, initiator)
            start(sessionId, partner)
            return sessionId
        }

        suspend fun PsyncSessionService.actOn(
            sessionId: UUID,
            user: UUID,
            target: UUID,
            action: String,
        ) = submitAction(
            sessionId,
            user,
            SubmitPsyncActionRequestDto(getDeck(sessionId, user).cards.first { it.card.userId == target.toString() }.cardToken, action),
        )

        // ---- L2: leave and decline decide under the lock ---------------------------------------------

        "the locked leave never cancels a started session; it reports it started and changes nothing" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val target = seedTarget()
                val svc = service(listOf(target))
                val sessionId = svc.activeSession(initiator, partner)

                val outcome = JdbcPsyncSessionRepository(dataSource).leave(sessionId, partner, java.time.Instant.now())

                assertIs<PsyncSessionRepository.MutateOutcome.AlreadyStarted>(outcome)
                assertEquals("active", dataSource.p2StatusOf(sessionId))
            }
        }

        "leaving a session that activated after the caller last looked resolves it and keeps its decisions" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val target = seedTarget()
                val svc = service(listOf(target, seedTarget("Other")))
                val sessionId = svc.activeSession(initiator, partner)
                svc.actOn(sessionId, initiator, target, "like")
                // P-3: only a like both partners made is delivered, so the decision kept is a shared one.
                svc.actOn(sessionId, partner, target, "like")

                // Every unlocked read still says 'ready', as one taken just before the deal would.
                val jdbc = JdbcPsyncSessionRepository(dataSource)
                val stale =
                    object : PsyncSessionRepository by jdbc {
                        // P-6: named, not left to `by`, so the fake always answers a read's own close-out.
                        override suspend fun expireStaleForUser(
                            userId: java.util.UUID,
                            now: java.time.Instant,
                        ): List<PsyncExpiredSession> = jdbc.expireStaleForUser(userId, now)

                        override suspend fun listOverdueStartedSessionsForUser(
                            userId: java.util.UUID,
                            now: java.time.Instant,
                        ): List<PsyncOverdueSession> = jdbc.listOverdueStartedSessionsForUser(userId, now)

                        // P-4: named, not left to `by`, so the fake always answers the deal's exclusion and In common reads.
                        override suspend fun coupleAnsweredTargets(
                            userA: java.util.UUID,
                            userB: java.util.UUID,
                            since: java.time.Instant,
                        ): Set<java.util.UUID> = jdbc.coupleAnsweredTargets(userA, userB, since)

                        override suspend fun peekTagsAmong(
                            targetUserIds: List<java.util.UUID>,
                        ): Map<java.util.UUID, PsyncPeekTags> = jdbc.peekTagsAmong(targetUserIds)

                        // P-5: named, not left to `by`, so the fake always answers the mini and recap re-checks.
                        override suspend fun linkedPartnersShownToAll(
                            viewers: List<java.util.UUID>,
                            ownerUserIds: List<java.util.UUID>,
                        ): Map<java.util.UUID, java.util.UUID> = jdbc.linkedPartnersShownToAll(viewers, ownerUserIds)

                        override suspend fun recapGoneForViewer(
                            viewerUserId: java.util.UUID,
                            targetUserIds: List<java.util.UUID>,
                        ): Set<java.util.UUID> = jdbc.recapGoneForViewer(viewerUserId, targetUserIds)

                        override suspend fun findById(
                            sessionId: UUID,
                            withDisplayNames: Boolean,
                        ): PsyncSession? = jdbc.findById(sessionId, withDisplayNames)?.copy(status = PSYNC_STATUS_READY)
                    }
                val left = service(listOf(target), repository = stale).leave(sessionId, partner)

                assertEquals("completed", left.status)
                assertEquals("completed", dataSource.p2StatusOf(sessionId))
                assertEquals(1, dataSource.p2Count("SELECT COUNT(*) FROM swipe_actions WHERE psync_session_id = ? AND actor_user_id = ?", sessionId, initiator))
            }
        }

        "declining a started session is refused and changes nothing" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val svc = service(listOf(seedTarget()))
                val sessionId = svc.activeSession(initiator, partner)

                val refused = assertFailsWith<PsyncException> { svc.deny(sessionId, partner) }

                assertEquals("PSYNC_INVALID_STATE", refused.code)
                assertEquals("active", dataSource.p2StatusOf(sessionId))
            }
        }

        // ---- M1: the session window counts from the deal ---------------------------------------------

        "a session has 24 hours from the deal, however long the invite took, and swipes still land after the invite's day" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val first = seedTarget("First")
                val second = seedTarget("Second")
                val invitedAt = Instant.parse("2026-12-01T08:00:00Z")
                val dealtAt = invitedAt.plus(Duration.ofHours(20))
                val atInvite = service(listOf(first, second), clock = Clock.fixed(invitedAt, ZoneOffset.UTC))
                val sessionId = atInvite.readySession(initiator, partner)
                assertEquals(invitedAt.plus(Duration.ofHours(24)), Instant.parse(atInvite.get(sessionId, initiator).expiresAt))

                val atDeal = service(listOf(first, second), clock = Clock.fixed(dealtAt, ZoneOffset.UTC))
                atDeal.start(sessionId, initiator)
                val active = atDeal.start(sessionId, partner)
                assertEquals("active", active.status)
                assertEquals(dealtAt.plus(Duration.ofHours(24)), Instant.parse(active.expiresAt))

                // A day after the invite, five hours into the session: the deck still takes a swipe, so
                // the card tokens issued at the deal agree with the deadline every read re-issues them with.
                val later = service(listOf(first, second), clock = Clock.fixed(invitedAt.plus(Duration.ofHours(25)), ZoneOffset.UTC))
                val answer = later.actOn(sessionId, initiator, first, "pass")
                assertEquals(true, answer.recorded)
                assertEquals("active", dataSource.p2StatusOf(sessionId))
            }
        }

        "an invite nobody starts still lapses a day after it was sent" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val invitedAt = Instant.parse("2026-12-01T08:00:00Z")
                val sessionId = service(listOf(seedTarget()), clock = Clock.fixed(invitedAt, ZoneOffset.UTC)).readySession(initiator, partner)

                service(emptyList(), clock = Clock.fixed(invitedAt.plus(Duration.ofHours(25)), ZoneOffset.UTC)).expireStale()

                assertEquals("expired", dataSource.p2StatusOf(sessionId))
            }
        }

        "an agreed invite past its day is never dealt, even before the expiry sweep reaches it" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val target = seedTarget()
                val invitedAt = Instant.parse("2026-12-01T08:00:00Z")
                val sessionId = service(listOf(target), clock = Clock.fixed(invitedAt, ZoneOffset.UTC)).readySession(initiator, partner)
                service(listOf(target), clock = Clock.fixed(invitedAt.plus(Duration.ofHours(23)), ZoneOffset.UTC)).start(sessionId, initiator)

                // The partner taps Start a day and an hour after the invite: refused, and closed out.
                val late = service(listOf(target), clock = Clock.fixed(invitedAt.plus(Duration.ofHours(25)), ZoneOffset.UTC))
                assertEquals("PSYNC_INVALID_STATE", assertFailsWith<PsyncException> { late.start(sessionId, partner) }.code)

                assertEquals("expired", dataSource.p2StatusOf(sessionId))
                assertEquals(0, dataSource.p2Count("SELECT COUNT(*) FROM psync_session_cards WHERE session_id = ?", sessionId))
            }
        }

        "the deal itself refuses an invite that lapsed while it was being dealt" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val invitedAt = Instant.parse("2026-12-01T08:00:00Z")
                val sessionId = service(listOf(seedTarget()), clock = Clock.fixed(invitedAt, ZoneOffset.UTC)).readySession(initiator, partner)

                val outcome =
                    JdbcPsyncSessionRepository(dataSource).activateWithDeck(
                        sessionId,
                        UUID.randomUUID(),
                        emptyList(),
                        invitedAt.plus(Duration.ofHours(25)),
                    )

                assertIs<PsyncSessionRepository.MutateOutcome.InvalidState>(outcome)
                assertEquals("ready", dataSource.p2StatusOf(sessionId))
            }
        }

        "the deal refuses a deck dealt from a setup the couple changed meanwhile" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val invitedAt = Instant.parse("2026-12-01T08:00:00Z")
                val sessionId = service(listOf(seedTarget()), clock = Clock.fixed(invitedAt, ZoneOffset.UTC)).readySession(initiator, partner)
                val repository = JdbcPsyncSessionRepository(dataSource)
                val dealtFrom = assertNotNull(repository.findById(sessionId)).setupVersion

                // A suggestion and a fresh approval land while the deck is being dealt: the setup moved on.
                dataSource.p2Exec("UPDATE psync_sessions SET setup_version = setup_version + 1 WHERE id = ?", sessionId)

                val stale = repository.activateWithDeck(sessionId, UUID.randomUUID(), emptyList(), invitedAt.plus(Duration.ofHours(1)), dealtFrom)
                assertIs<PsyncSessionRepository.MutateOutcome.InvalidState>(stale)
                assertEquals("ready", dataSource.p2StatusOf(sessionId))
                assertEquals(0, dataSource.p2Count("SELECT COUNT(*) FROM psync_session_cards WHERE session_id = ?", sessionId))
            }
        }

        // ---- L1: the deck size is what was dealt -------------------------------------------------------

        "the deck size becomes the number of cards dealt, so an early end reads X of the real deck" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val a = seedTarget("A")
                val svc = service(listOf(a, seedTarget("B"), seedTarget("C")))
                val sessionId = svc.activeSession(initiator, partner, deckSize = 25)

                assertEquals(3, svc.get(sessionId, initiator).deckSize)
                assertEquals(3, svc.getDeck(sessionId, partner).deckSize)

                svc.actOn(sessionId, initiator, a, "pass")
                svc.leave(sessionId, partner)

                assertEquals(3, svc.get(sessionId, initiator).deckSize)
                assertEquals(1, svc.getRecap(sessionId, initiator).profilesReviewed)
            }
        }

        // ---- H5: a partner's absence never holds the other ----------------------------------------------

        "a partner who finished and went away never holds the one still swiping, who finishes the session alone" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val a = seedTarget("A")
                val b = seedTarget("B")
                val svc = service(listOf(a, b))
                val sessionId = svc.activeSession(initiator, partner)
                svc.actOn(sessionId, initiator, a, "pass")
                svc.actOn(sessionId, initiator, b, "pass")
                // The initiator has finished and closed the app; nothing pauses the session for it.

                assertEquals("active", dataSource.p2StatusOf(sessionId))
                svc.actOn(sessionId, partner, a, "like")
                assertTrue(svc.actOn(sessionId, partner, b, "pass").sessionCompleted)
            }
        }

        "a manual pause still holds both, and either partner can resume it" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val a = seedTarget("A")
                val svc = service(listOf(a))
                val sessionId = svc.activeSession(initiator, partner)

                svc.pause(sessionId, initiator)
                assertEquals("PSYNC_INVALID_STATE", assertFailsWith<PsyncException> { svc.actOn(sessionId, partner, a, "like") }.code)
                assertEquals("active", svc.resume(sessionId, partner).status)
                assertEquals(true, svc.actOn(sessionId, partner, a, "like").recorded)
            }
        }

        // ---- H5 rolling deploy: an old replica's auto-pause heals itself --------------------------------

        // What a replica still running the retired presence sweep writes, after V159 ran.
        fun oldReplicaAutoPauses(
            sessionId: UUID,
            absent: UUID,
        ) = dataSource.p2Exec("UPDATE psync_sessions SET status = 'paused', auto_paused_user_id = ? WHERE id = ?", absent, sessionId)

        fun autoPauseMarked(sessionId: UUID): Boolean = dataSource.p2Count("SELECT COUNT(*) FROM psync_sessions WHERE id = ? AND auto_paused_user_id IS NOT NULL", sessionId) == 1

        "an old replica's auto-pause is released by the next deck read, and both partners are told" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val broadcaster = PsyncBroadcaster(replay = 64)
                val svc = service(listOf(seedTarget()), broadcaster = broadcaster)
                val sessionId = svc.activeSession(initiator, partner)
                oldReplicaAutoPauses(sessionId, partner)
                val before = broadcaster.deltas.replayCache.size

                svc.getDeck(sessionId, initiator)

                assertEquals("active", dataSource.p2StatusOf(sessionId))
                assertFalse(autoPauseMarked(sessionId))
                val resumed =
                    broadcaster.deltas.replayCache
                        .drop(before)
                        .filter { it.type == PsyncBroadcaster.SESSION_RESUMED }
                assertEquals(setOf(initiator, partner), resumed.map { it.recipientUserId }.toSet())
            }
        }

        "a swipe on a session an old replica auto-paused is recorded, not refused" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val target = seedTarget()
                val svc = service(listOf(target))
                val sessionId = svc.activeSession(initiator, partner)
                val token =
                    svc
                        .getDeck(sessionId, initiator)
                        .cards
                        .single()
                        .cardToken
                oldReplicaAutoPauses(sessionId, partner)

                assertTrue(svc.submitAction(sessionId, initiator, SubmitPsyncActionRequestDto(token, "pass")).recorded)
                assertEquals("active", dataSource.p2StatusOf(sessionId))
            }
        }

        "reading the session, or the current session, releases an old replica's auto-pause" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val svc = service(listOf(seedTarget()))
                val sessionId = svc.activeSession(initiator, partner)

                oldReplicaAutoPauses(sessionId, initiator)
                assertEquals("active", svc.get(sessionId, partner).status)

                oldReplicaAutoPauses(sessionId, initiator)
                assertEquals("active", svc.current(partner).session?.status)
                assertFalse(autoPauseMarked(sessionId))
            }
        }

        "a manual pause is never mistaken for an old auto-pause, even after resuming one by hand" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val svc = service(listOf(seedTarget()))
                val sessionId = svc.activeSession(initiator, partner)
                oldReplicaAutoPauses(sessionId, partner)

                // Resumed by hand straight from the old pause, then paused by hand later on.
                assertEquals("active", svc.resume(sessionId, initiator).status)
                svc.pause(sessionId, partner)

                assertEquals("paused", svc.get(sessionId, initiator).status)
                svc.getDeck(sessionId, initiator)
                assertEquals("paused", dataSource.p2StatusOf(sessionId))
            }
        }

        // ---- M3: an empty deal is not a dead end ------------------------------------------------------

        "an empty deal clears both Start taps, says nobody matched, and tells the other partner" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val broadcaster = PsyncBroadcaster(replay = 64)
                val pool = mutableListOf<UUID>()
                val svc = service(pool, broadcaster = broadcaster)
                val sessionId = svc.readySession(initiator, partner)
                svc.start(sessionId, initiator)
                val before = broadcaster.deltas.replayCache.size

                val refused = assertFailsWith<PsyncException> { svc.start(sessionId, partner) }

                assertEquals("PSYNC_DECK_EMPTY", refused.code)
                val session = svc.get(sessionId, initiator)
                assertEquals("ready", session.status)
                assertTrue(session.deckEmpty)
                assertTrue(session.participants.none { it.started }, "nobody is left waiting on a deck")
                assertTrue(session.participants.all { it.approved }, "the agreed setup still stands")
                val told = broadcaster.deltas.replayCache.drop(before)
                assertEquals(listOf(initiator), told.filter { it.type == PsyncBroadcaster.SESSION_UPDATED }.map { it.recipientUserId })

                // Somebody new turns up: tapping Start again deals, and the empty mark goes.
                pool += seedTarget("Newcomer")
                svc.start(sessionId, initiator)
                val active = svc.start(sessionId, partner)
                assertEquals("active", active.status)
                assertFalse(active.deckEmpty)
            }
        }

        "after an empty deal a new setup with a new deck size clears the mark and asks the partner again" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val svc = service(emptyList())
                val sessionId = svc.readySession(initiator, partner)
                svc.start(sessionId, initiator)
                assertFailsWith<PsyncException> { svc.start(sessionId, partner) }

                val suggested =
                    svc.suggestFilters(
                        sessionId,
                        partner,
                        SuggestPsyncFiltersRequestDto(filters = SwipeDeckRequestDto(radiusMeters = 100_000), deckSize = 10),
                    )

                assertEquals("configuring", suggested.status)
                assertFalse(suggested.deckEmpty)
                assertEquals(10, suggested.deckSize)
                assertEquals("ready", svc.accept(sessionId, initiator).status)
            }
        }

        "Try again after empty deals is capped for both partners, before the tap is recorded" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val limiter =
                    com.pynapli.server.safety.RateLimitService(
                        com.pynapli.server.testsupport
                            .CountingRateLimitRepository(),
                    )
                val svc = service(emptyList(), rateLimitService = limiter)
                val sessionId = svc.readySession(initiator, partner)

                // PSYNC_EMPTY_DEAL allows 12 an hour; each empty deal counts against both partners.
                repeat(12) {
                    svc.start(sessionId, initiator)
                    assertEquals("PSYNC_DECK_EMPTY", assertFailsWith<PsyncException> { svc.start(sessionId, partner) }.code)
                }

                assertEquals("RATE_LIMITED", assertFailsWith<PsyncException> { svc.start(sessionId, initiator) }.code)
                assertEquals("RATE_LIMITED", assertFailsWith<PsyncException> { svc.start(sessionId, partner) }.code)
                val session = svc.get(sessionId, initiator)
                assertEquals("ready", session.status)
                assertTrue(session.participants.none { it.started }, "a refused tap is not recorded")
            }
        }

        "a deal cancelled mid-way still clears both Start taps, so nobody waits on a deck that won't come" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val dealing = CompletableDeferred<Unit>()
                val hangs =
                    object : PsyncDeckGenerator {
                        override suspend fun rankCandidates(
                            viewerUserId: UUID,
                            filters: SwipeDeckRequestDto,
                            limit: Int,
                        ): List<SwipeCardDto> {
                            dealing.complete(Unit)
                            awaitCancellation()
                        }
                    }
                val svc = service(emptyList(), generator = hangs)
                val sessionId = svc.readySession(initiator, partner)
                svc.start(sessionId, initiator)

                // The partner's request goes away while the deck is being dealt.
                val deal = launch { svc.start(sessionId, partner) }
                dealing.await()
                deal.cancelAndJoin()

                val session = svc.get(sessionId, initiator)
                assertEquals("ready", session.status)
                assertTrue(session.participants.none { it.started }, "both can tap Start again")
                assertFalse(session.deckEmpty, "a cancelled deal says nothing about who matches")
            }
        }

        "a late undo of a failed deal never marks, or clears the Start taps of, a newer setup" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val elsewhere = service(emptyList())
                var sessionId: UUID? = null
                var interfered = false
                // While the deal runs, the partner suggests a new setup, the initiator agrees and taps Start on it.
                val slowAndEmpty =
                    object : PsyncDeckGenerator {
                        override suspend fun rankCandidates(
                            viewerUserId: UUID,
                            filters: SwipeDeckRequestDto,
                            limit: Int,
                        ): List<SwipeCardDto> {
                            val id = requireNotNull(sessionId)
                            if (!interfered) {
                                interfered = true
                                elsewhere.suggestFilters(id, partner, SuggestPsyncFiltersRequestDto(filters = SwipeDeckRequestDto(radiusMeters = 100_000)))
                                elsewhere.accept(id, initiator)
                                elsewhere.start(id, initiator)
                            }
                            return emptyList()
                        }
                    }
                val svc = service(emptyList(), generator = slowAndEmpty)
                val id = svc.readySession(initiator, partner)
                sessionId = id
                svc.start(id, initiator)

                assertEquals("PSYNC_DECK_EMPTY", assertFailsWith<PsyncException> { svc.start(id, partner) }.code)

                val session = svc.get(id, initiator)
                assertEquals("ready", session.status)
                assertFalse(session.deckEmpty, "nobody has dealt the new setup yet")
                assertTrue(session.participants.single { it.userId == initiator.toString() }.started, "the tap on the new setup stands")
            }
        }

        "before the deal the session says the largest deck the couple's plan allows, so the setup offers only those" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val svc = service(listOf(seedTarget()), subscriptions = true)
                val sessionId = svc.readySession(initiator, partner, deckSize = 10)

                // A Free couple: decks stop at 10, whoever reads it.
                assertEquals(10, svc.get(sessionId, initiator).maxDeckSize)
                assertEquals(10, svc.get(sessionId, partner).maxDeckSize)

                // Once dealt the size is fixed, so nothing is offered.
                svc.start(sessionId, initiator)
                assertEquals(null, svc.start(sessionId, partner).maxDeckSize)
            }
        }

        "a suggested deck size is checked like the one at create" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                // No subscription rows: the initiator is Free, whose decks stop at 10.
                val svc = service(emptyList(), subscriptions = true)
                val sessionId = UUID.fromString(svc.create(initiator, CreatePsyncSessionRequestDto(deckSize = 10)).id)

                val overTier =
                    assertFailsWith<PsyncException> {
                        svc.suggestFilters(sessionId, partner, SuggestPsyncFiltersRequestDto(SwipeDeckRequestDto(), deckSize = 25))
                    }
                assertEquals("PSYNC_DECK_SIZE_NOT_ALLOWED", overTier.code)
                val outOfRange =
                    assertFailsWith<PsyncException> {
                        svc.suggestFilters(sessionId, partner, SuggestPsyncFiltersRequestDto(SwipeDeckRequestDto(), deckSize = 51))
                    }
                assertEquals("INVALID_PSYNC_DECK_SIZE", outOfRange.code)
                assertEquals(10, svc.get(sessionId, initiator).deckSize)
            }
        }

        "a suggestion clears Start taps: a tap made for the old setup never deals the new one" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val svc = service(listOf(seedTarget()))
                val sessionId = svc.readySession(initiator, partner)
                svc.start(sessionId, initiator)

                svc.suggestFilters(sessionId, partner, SuggestPsyncFiltersRequestDto(filters = SwipeDeckRequestDto(radiusMeters = 50_000)))
                val agreed = svc.accept(sessionId, initiator)

                assertEquals("ready", agreed.status)
                assertTrue(agreed.participants.none { it.started }, "nobody has tapped Start on the new setup")
                // The partner's tap alone does not deal: the initiator has to tap Start on this setup too.
                assertEquals("ready", svc.start(sessionId, partner).status)
                assertEquals("ready", dataSource.p2StatusOf(sessionId))
            }
        }

        // ---- F3: the session limit is the couple's -------------------------------------------------------

        "two Free partners share one session a day: once one has started, the other's attempt is refused" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val svc = service(listOf(seedTarget()), subscriptions = true)
                val first = svc.activeSession(initiator, partner, deckSize = 10)
                svc.leave(first, initiator)

                val refused = assertFailsWith<PsyncException> { svc.create(partner, CreatePsyncSessionRequestDto(deckSize = 10)) }
                assertEquals("PSYNC_SESSION_LIMIT_REACHED", refused.code)
                assertEquals(
                    "PSYNC_SESSION_LIMIT_REACHED",
                    assertFailsWith<PsyncException> { svc.create(initiator, CreatePsyncSessionRequestDto(deckSize = 10)) }.code,
                )
            }
        }

        "the couple's allowance survives unlinking and linking again" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val svc = service(listOf(seedTarget()), subscriptions = true)
                val first = svc.activeSession(initiator, partner, deckSize = 10)
                svc.leave(first, initiator)
                val firstLink = requireNotNull(JdbcPsyncSessionRepository(dataSource).findById(first)).partnerLinkId

                // Unlink both rows, as unlinkCurrent does, then link again (the rows are reused).
                dataSource.p2Exec(
                    "UPDATE user_profile_links SET status = 'unlinked', unlinked_at = now() WHERE user_id IN (?, ?)",
                    initiator,
                    partner,
                )
                dataSource.p2InsertActiveLink(partner, initiator)
                // The new link resolves to the other row, so an allowance kept per link row would start afresh.
                dataSource.p2Exec(
                    "UPDATE user_profile_links SET accepted_at = now() + interval '1 minute' WHERE user_id IN (?, ?) AND id <> ?",
                    initiator,
                    partner,
                    firstLink,
                )
                val relinked = requireNotNull(JdbcPsyncSessionRepository(dataSource).findActiveLink(partner)).linkId
                assertTrue(relinked != firstLink, "the couple is on a different link row now")

                assertEquals(
                    "PSYNC_SESSION_LIMIT_REACHED",
                    assertFailsWith<PsyncException> { svc.create(partner, CreatePsyncSessionRequestDto(deckSize = 10)) }.code,
                )
            }
        }

        "plans are 2-for-1: one partner's Select subscription makes the couple unlimited, whoever starts" {
            runBlocking {
                val (subscriber, partner) = seedLinkedPair()
                dataSource.p2InsertSubscription(subscriber, "select")
                val svc = service(listOf(seedTarget()), subscriptions = true)

                svc.leave(svc.activeSession(partner, subscriber, deckSize = 10), partner)
                svc.leave(svc.activeSession(subscriber, partner, deckSize = 10), subscriber)

                // The partner without their own subscription starts a third in a day: the couple is on Select.
                assertEquals("invited", svc.create(partner, CreatePsyncSessionRequestDto(deckSize = 10)).status)
            }
        }

        "plans are 2-for-1: a Social couple shares five a day, and the sixth is refused" {
            runBlocking {
                val (freeOne, socialOne) = seedLinkedPair()
                dataSource.p2InsertSubscription(socialOne, "social")
                val svc = service(listOf(seedTarget()), subscriptions = true)

                repeat(5) { svc.leave(svc.activeSession(freeOne, socialOne, deckSize = 10), freeOne) }

                assertEquals(
                    "PSYNC_SESSION_LIMIT_REACHED",
                    assertFailsWith<PsyncException> { svc.create(socialOne, CreatePsyncSessionRequestDto(deckSize = 10)) }.code,
                )
            }
        }

        "plans are 2-for-1: the setup before an invite offers the couple's plan's deck cap to both partners" {
            runBlocking {
                val (freeOne, socialOne) = seedLinkedPair()
                dataSource.p2InsertSubscription(socialOne, "social")
                val svc = service(listOf(seedTarget()), subscriptions = true)

                assertEquals(25, svc.current(freeOne).maxDeckSize)
                assertEquals(25, svc.current(socialOne).maxDeckSize)
            }
        }

        "R12 (RT-2): a promo on the non-initiating partner gives the couple the same limits whoever starts" {
            runBlocking {
                // A promo is per person (a linked partner's subscription is shared, a grant is not), so the
                // couple's Psync policy is the better of the two partners' plans.
                val (freeOne, promoOne) = seedLinkedPair()
                dataSource.p2InsertPromo(promoOne, "select")
                val (otherFree, otherPromo) = seedLinkedPair()
                dataSource.p2InsertPromo(otherPromo, "select")
                val svc = service(listOf(seedTarget()), subscriptions = true)

                assertEquals(50, svc.current(freeOne).maxDeckSize)
                assertEquals(50, svc.current(promoOne).maxDeckSize)
                // A Select-sized deck started by the partner without the promo.
                assertEquals("invited", svc.create(freeOne, CreatePsyncSessionRequestDto(deckSize = 50)).status)
                // The promo partner starts one; then the free partner starts a second the same day, Select-sized:
                // the free partner's own plan would allow neither (one a day, decks of 10).
                svc.leave(svc.activeSession(otherPromo, otherFree, deckSize = 10), otherPromo)
                assertEquals("invited", svc.create(otherFree, CreatePsyncSessionRequestDto(deckSize = 50)).status)
            }
        }

        "leaving before the deal still cancels" {
            runBlocking {
                val (initiator, partner) = seedLinkedPair()
                val svc = service(listOf(seedTarget()))
                val sessionId = svc.readySession(initiator, partner)

                assertEquals("cancelled", svc.leave(sessionId, initiator).status)
            }
        }
    })

private fun DataSource.p2Exec(
    sql: String,
    vararg params: Any,
) {
    connection.use { connection ->
        connection.prepareStatement(sql).use { statement ->
            params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeUpdate()
        }
    }
}

private fun DataSource.p2Count(
    sql: String,
    vararg params: Any,
): Int =
    connection.use { connection ->
        connection.prepareStatement(sql).use { statement ->
            params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }
    }

private fun DataSource.p2InsertUser(
    userId: UUID,
    displayName: String,
) {
    p2Exec("INSERT INTO users (id, status) VALUES (?, 'active')", userId)
    p2Exec(
        """
        INSERT INTO profiles (user_id, display_name, display_age, relationship_context, moderation_status, visibility_status)
        VALUES (?, ?, 30, 'single', 'approved', 'visible')
        """.trimIndent(),
        userId,
        displayName,
    )
}

/**
 * An active link as production's acceptInvitation leaves it: one row each way, both accepted at the same
 * instant (one statement, one now()), so either partner resolves the same link row. Linking again after
 * an unlink reuses the rows, as production does (the pair is unique). The linked-partner benefit
 * (2-for-1) is read from the subscriber's partner's own row, so a one-way link would leave that partner
 * on Free.
 */
private fun DataSource.p2InsertActiveLink(
    userId: UUID,
    linkedUserId: UUID,
) = p2Exec(
    """
    INSERT INTO user_profile_links (id, user_id, linked_user_id, status, accepted_at)
    VALUES (?, ?, ?, 'active', now()), (?, ?, ?, 'active', now())
    ON CONFLICT (user_id, linked_user_id) DO UPDATE
    SET status = 'active', accepted_at = now(), unlinked_at = NULL, updated_at = now()
    """.trimIndent(),
    UUID.randomUUID(),
    userId,
    linkedUserId,
    UUID.randomUUID(),
    linkedUserId,
    userId,
)

private fun DataSource.p2InsertSubscription(
    userId: UUID,
    tier: String,
) = p2Exec(
    """
    INSERT INTO subscriptions (
        id, user_id, platform, external_subscription_id, tier, status, current_period_start, current_period_end
    )
    VALUES (?, ?, 'dev', ?, ?, 'active', now() - interval '1 hour', now() + interval '1 day')
    """.trimIndent(),
    UUID.randomUUID(),
    userId,
    "p2-$userId",
    tier,
)

private fun DataSource.p2InsertPromo(
    userId: UUID,
    tier: String,
) = p2Exec(
    """
    INSERT INTO entitlements (id, user_id, tier, source, starts_at, status)
    VALUES (?, ?, ?, 'promo', now() - interval '1 hour', 'active')
    """.trimIndent(),
    UUID.randomUUID(),
    userId,
    tier,
)

private fun DataSource.p2StatusOf(sessionId: UUID): String? =
    connection.use { connection ->
        connection.prepareStatement("SELECT status FROM psync_sessions WHERE id = ?").use { statement ->
            statement.setObject(1, sessionId)
            statement.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }
