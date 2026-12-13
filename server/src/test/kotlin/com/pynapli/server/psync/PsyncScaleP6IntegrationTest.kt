package com.pynapli.server.psync

import com.pynapli.server.activity.ActivityService
import com.pynapli.server.activity.JdbcActivityRepository
import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.db.lockPairsForTransaction
import com.pynapli.server.safety.JdbcBlockRepository
import com.pynapli.server.safety.JdbcHiddenProfileRepository
import com.pynapli.server.swipe.SWIPE_PAIR_LOCK_NAMESPACE
import com.pynapli.server.swipe.isPairUnmatched
import com.pynapli.server.swipe.membersInGoodStandingAmong
import com.pynapli.server.swipe.psyncPairShownTo
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.testsupport.raceTogether
import com.pynapli.shared.network.dto.CreatePsyncSessionRequestDto
import com.pynapli.shared.network.dto.SubmitPsyncActionRequestDto
import com.pynapli.shared.network.dto.SuggestPsyncFiltersRequestDto
import com.pynapli.shared.network.dto.SwipeCardDto
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.sql.Connection
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Psync P-6 (PSYNC_SPEC "Scale (P-6)"):
 *  - M9: reads close out only the caller's own stale sessions; the background worker is the only global
 *    sweep; every close-out's side effects fire once whichever path gets there first; a refused Start on a
 *    lapsed invite still closes it out;
 *  - M10: resolution's batched gate reads answer exactly as the single-pair reads, and resolve a session
 *    covering every gate exactly as the per-target resolution did (run side by side, rolled back), with the
 *    explicit outcome per target; resolution's read count does not grow with the number of shared likes.
 */
class PsyncScaleP6IntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        beforeTest {
            PynapliTestDatabase.reset()
        }

        val invitedAt = Instant.parse("2026-12-01T08:00:00Z")
        val lapsed = invitedAt.plus(Duration.ofHours(25))

        fun service(
            candidates: List<UUID>,
            clock: Clock = Clock.systemUTC(),
            broadcaster: PsyncBroadcaster? = null,
            pineappleInventory: PsyncPineappleInventory? = null,
        ): PsyncSessionService =
            PsyncSessionService(
                repository = JdbcPsyncSessionRepository(dataSource),
                deckGenerator =
                    object : PsyncDeckGenerator {
                        override suspend fun rankCandidates(
                            viewerUserId: UUID,
                            filters: SwipeDeckRequestDto,
                            limit: Int,
                        ): List<SwipeCardDto> =
                            candidates.take(limit).map { id ->
                                SwipeCardDto(userId = id.toString(), displayName = "Candidate ${id.toString().take(4)}", rankToken = "rank:$id")
                            }
                    },
                blockRepository = JdbcBlockRepository(dataSource),
                hiddenProfileRepository = JdbcHiddenProfileRepository(dataSource),
                activityService = ActivityService(JdbcActivityRepository(dataSource, contactBlockTokens = ContactBlockTokens.localDevelopment())),
                broadcaster = broadcaster,
                pineappleInventory = pineappleInventory,
                clock = clock,
            )

        fun at(instant: Instant): Clock = Clock.fixed(instant, ZoneOffset.UTC)

        fun person(name: String): UUID = UUID.randomUUID().also { dataSource.p6InsertUser(it, name) }

        fun linkedCouple(): Pair<UUID, UUID> {
            val initiator = person("Ivy")
            val partner = person("Pat")
            dataSource.p6InsertActiveLink(initiator, partner)
            return initiator to partner
        }

        suspend fun PsyncSessionService.invited(initiator: UUID): UUID = UUID.fromString(create(initiator, CreatePsyncSessionRequestDto(deckSize = 25)).id)

        suspend fun PsyncSessionService.dealt(
            initiator: UUID,
            partner: UUID,
        ): UUID {
            val sessionId = invited(initiator)
            accept(sessionId, partner)
            start(sessionId, initiator)
            start(sessionId, partner)
            return sessionId
        }

        suspend fun PsyncSessionService.actOn(
            sessionId: UUID,
            user: UUID,
            target: UUID,
            action: String,
        ) {
            val token = getDeck(sessionId, user).cards.first { it.card.userId == target.toString() }.cardToken
            submitAction(sessionId, user, SubmitPsyncActionRequestDto(token, action))
        }

        fun statusOf(sessionId: UUID): String = dataSource.p6Strings("SELECT status FROM psync_sessions WHERE id = ?", sessionId).single()

        fun PsyncBroadcaster.count(
            sessionId: UUID,
            type: String,
        ): Int = deltas.replayCache.count { it.sessionId == sessionId && it.type == type }

        // ---- M9: the global sweep is the worker's; reads close out only the caller's own sessions ----------

        "M9: a read by one member closes out only their own sessions; the worker closes out everyone else's" {
            runBlocking {
                val (a1, a2) = linkedCouple()
                val (b1, _) = linkedCouple()
                val (c1, c2) = linkedCouple()
                val target = person("Tess")
                val filler = person("Fill")
                val early = service(listOf(target, filler), clock = at(invitedAt))
                val aInvite = early.invited(a1)
                val bInvite = early.invited(b1)
                val cStarted = early.dealt(c1, c2)

                val broadcaster = PsyncBroadcaster(replay = 64)
                val late = service(emptyList(), clock = at(lapsed), broadcaster = broadcaster)
                assertNull(late.current(a1).session, "the caller's lapsed invite never reads as current")

                assertEquals("expired", statusOf(aInvite))
                assertEquals("invited", statusOf(bInvite), "another couple's lapsed invite is left to the worker")
                assertEquals("active", statusOf(cStarted), "another couple's overdue session is left to the worker")
                // AC-6 (plan AC-9): an expiry writes no Activity card; both partners hear it once, as a delta.
                assertEquals(2, broadcaster.count(aInvite, PsyncBroadcaster.SESSION_UPDATED))
                assertEquals(0, broadcaster.count(bInvite, PsyncBroadcaster.SESSION_UPDATED))

                val closed = PsyncSessionExpiryWorker(late, intervalMillis = 60_000).runOnce()

                assertEquals(2, closed)
                assertEquals("expired", statusOf(bInvite))
                assertEquals("completed", statusOf(cStarted))
                assertEquals(2, broadcaster.count(bInvite, PsyncBroadcaster.SESSION_UPDATED))
                assertEquals(0, dataSource.p6ActivityCount(b1, "psync_expired"))
                assertEquals(1, dataSource.p6ActivityCount(c1, "psync_recap"))
            }
        }

        "M9: a member's own stale session reads as closed out at once, by id and as current" {
            runBlocking {
                val (a1, a2) = linkedCouple()
                val (c1, c2) = linkedCouple()
                val target = person("Tess")
                val filler = person("Fill")
                val early = service(listOf(target, filler), clock = at(invitedAt))
                val aInvite = early.invited(a1)
                val cStarted = early.dealt(c1, c2)
                early.actOn(cStarted, c1, target, "like")
                early.actOn(cStarted, c2, target, "like")

                val late = service(emptyList(), clock = at(lapsed))

                assertEquals("expired", late.get(aInvite, a2).status, "the invitee's read closes it out")
                assertEquals("completed", late.get(cStarted, c2).status, "an overdue started session is resolved on read")
                assertNull(late.current(c1).session)
                assertEquals(1, dataSource.p6Count("SELECT COUNT(*) FROM swipe_actions WHERE psync_session_id = ? AND actor_user_id = ?", cStarted, c1))
                assertEquals(0, PsyncSessionExpiryWorker(late, intervalMillis = 60_000).runOnce(), "nothing left for the worker")
            }
        }

        "M9: the worker and a read closing out the same sessions announce each once, whichever runs first" {
            runBlocking {
                for (order in listOf("worker first", "read first", "together")) {
                    PynapliTestDatabase.reset()
                    val (i1, i2) = linkedCouple()
                    val (s1, s2) = linkedCouple()
                    val target = person("Tess")
                    val filler = person("Fill")
                    val early = service(listOf(target, filler), clock = at(invitedAt))
                    val invite = early.invited(i1)
                    val started = early.dealt(s1, s2)
                    early.actOn(started, s1, target, "like")
                    early.actOn(started, s2, target, "like")

                    val broadcaster = PsyncBroadcaster(replay = 256)
                    val late = service(emptyList(), clock = at(lapsed), broadcaster = broadcaster)
                    val worker = PsyncSessionExpiryWorker(late, intervalMillis = 60_000)

                    suspend fun reads() {
                        late.current(i2)
                        late.current(s1)
                    }
                    when (order) {
                        "worker first" -> {
                            worker.runOnce()
                            reads()
                        }
                        "read first" -> {
                            reads()
                            worker.runOnce()
                        }
                        else -> {
                            val (fromWorker, fromRead) = raceTogether({ worker.runOnce() }, { reads() })
                            fromWorker.getOrThrow()
                            fromRead.getOrThrow()
                        }
                    }
                    // A second pass of both finds nothing.
                    assertEquals(0, worker.runOnce(), order)
                    reads()

                    assertEquals("expired", statusOf(invite), order)
                    assertEquals("completed", statusOf(started), order)
                    assertEquals(2, broadcaster.count(invite, PsyncBroadcaster.SESSION_UPDATED), "$order: one expiry delta per partner")
                    assertEquals(2, broadcaster.count(started, PsyncBroadcaster.SESSION_COMPLETED), "$order: one completion delta per partner")
                    assertEquals(0, dataSource.p6ActivityCount(i1, "psync_expired"), order)
                    assertEquals(0, dataSource.p6ActivityCount(i2, "psync_expired"), order)
                    assertEquals(1, dataSource.p6ActivityCount(s1, "psync_recap"), order)
                    assertEquals(1, dataSource.p6ActivityCount(s2, "psync_recap"), order)
                    assertEquals(2, dataSource.p6Count("SELECT COUNT(*) FROM swipe_actions WHERE psync_session_id = ?", started), "$order: the shared like delivered once each")
                }
            }
        }

        "M9: a refused Start on a lapsed invite still closes it out and tells both partners, and only that couple's" {
            runBlocking {
                val (initiator, partner) = linkedCouple()
                val (other, _) = linkedCouple()
                val target = person("Tess")
                val early = service(listOf(target), clock = at(invitedAt))
                val sessionId = early.invited(initiator)
                early.accept(sessionId, partner)
                val otherInvite = early.invited(other)
                service(listOf(target), clock = at(invitedAt.plus(Duration.ofHours(23)))).start(sessionId, initiator)

                val broadcaster = PsyncBroadcaster(replay = 64)
                val late = service(listOf(target), clock = at(lapsed), broadcaster = broadcaster)
                assertEquals("PSYNC_INVALID_STATE", assertFailsWith<PsyncException> { late.start(sessionId, partner) }.code)

                assertEquals("expired", statusOf(sessionId))
                assertEquals(0, dataSource.p6Count("SELECT COUNT(*) FROM psync_session_cards WHERE session_id = ?", sessionId))
                assertEquals(2, broadcaster.count(sessionId, PsyncBroadcaster.SESSION_UPDATED))
                assertEquals("invited", statusOf(otherInvite), "another couple's invite waits for the worker")
            }
        }

        "M9: accepting, declining or suggesting on a lapsed invite closes it out as expired, never revives it" {
            runBlocking {
                for (answer in listOf("accept", "deny", "suggest")) {
                    PynapliTestDatabase.reset()
                    val (initiator, partner) = linkedCouple()
                    val target = person("Tess")
                    val sessionId = service(listOf(target), clock = at(invitedAt)).invited(initiator)
                    val broadcaster = PsyncBroadcaster(replay = 64)
                    val late = service(listOf(target), clock = at(lapsed), broadcaster = broadcaster)

                    assertFailsWith<PsyncException>(answer) {
                        when (answer) {
                            "accept" -> late.accept(sessionId, partner)
                            "deny" -> late.deny(sessionId, partner)
                            else -> late.suggestFilters(sessionId, partner, SuggestPsyncFiltersRequestDto(SwipeDeckRequestDto()))
                        }
                    }
                    assertEquals("expired", statusOf(sessionId), answer)
                    // AC-6 (plan AC-9): closed out once (one delta per partner), with no Activity card.
                    assertEquals(2, broadcaster.count(sessionId, PsyncBroadcaster.SESSION_UPDATED), answer)
                    assertEquals(0, dataSource.p6ActivityCount(partner, "psync_expired"), answer)
                }
            }
        }

        // ---- M10: batched resolution reads, side by side with the per-target resolution ---------------------

        "M10: resolution over every gate gives exactly what the per-target resolution gave, for each partner_visibility" {
            runBlocking {
                for ((visI, visP) in listOf("public" to "public", "matches_only" to "public", "public" to "matches_only", "public" to "hidden")) {
                    val label = "initiator $visI, partner $visP"
                    val (initiator, partner) = linkedCouple()
                    dataSource.p6SetPartnerVisibility(initiator, visI)
                    dataSource.p6SetPartnerVisibility(partner, visP)
                    val t = P6Targets(::person)
                    val svc = service(t.dealt)
                    val sessionId = svc.dealt(initiator, partner)
                    // Both partners like every card but the filler; the partner passes the lone one.
                    for (target in t.liked) {
                        svc.actOn(sessionId, initiator, target, "like")
                        svc.actOn(sessionId, partner, target, if (target == t.lone) "pass" else "like")
                    }

                    // The gates, set after the deal and the swipes (mid-session).
                    dataSource.p6Exec("INSERT INTO user_blocks (id, blocker_user_id, blocked_user_id) VALUES (?, ?, ?)", UUID.randomUUID(), initiator, t.blockedByInitiator)
                    dataSource.p6Exec("INSERT INTO user_blocks (id, blocker_user_id, blocked_user_id) VALUES (?, ?, ?)", UUID.randomUUID(), t.blocksPartner, partner)
                    dataSource.p6Exec("INSERT INTO user_blocks (id, blocker_user_id, blocked_user_id) VALUES (?, ?, ?)", UUID.randomUUID(), t.blocksInitiator, initiator)
                    dataSource.p6Exec("INSERT INTO user_blocks (id, blocker_user_id, blocked_user_id) VALUES (?, ?, ?)", UUID.randomUUID(), partner, t.blockedByPartner)
                    dataSource.p6Unmatch(initiator, t.unmatchedInitiator)
                    dataSource.p6Unmatch(t.unmatchedPartner, partner)
                    dataSource.p6Swipe(initiator, t.passedByInitiator, "pass")
                    dataSource.p6Swipe(initiator, t.standingLikeByInitiator, "like")
                    dataSource.p6SetLikesFrom(t.refusesCouples, "single_woman")
                    dataSource.p6SetLikesFrom(t.refusesLikesInitiator, "single_woman")
                    dataSource.p6Swipe(t.refusesLikesInitiator, initiator, "like")
                    dataSource.p6SetLikesFrom(t.refusesLikesBoth, "single_woman")
                    dataSource.p6Swipe(t.refusesLikesBoth, initiator, "like")
                    dataSource.p6Swipe(t.refusesLikesBoth, partner, "pineapple_like")
                    dataSource.p6SetTogetherEnabled(t.togetherLikesInitiator)
                    dataSource.p6Swipe(t.togetherLikesInitiator, initiator, "like")
                    dataSource.p6Swipe(t.notOpenLikesInitiator, initiator, "like")
                    val contactHidden = setOf(t.contactHide)
                    val partners = listOf(initiator, partner)

                    // 1. Each batched read answers as its single-pair read, for every target and partner.
                    dataSource.connection.use { c ->
                        val gates = c.resolutionGates(partners, t.liked)
                        for (target in t.liked) {
                            assertEquals(partners.any { c.blockedBetween(target, it) }, target in gates.blocked, "$label blocks")
                            assertEquals(partners.any { c.isPairUnmatched(it, target) }, target in gates.unmatched, "$label unmatch")
                            assertEquals(c.togetherEnabled(target), target in gates.togetherOpen, "$label together")
                            for (p in partners) {
                                assertEquals(c.targetLikesPartner(target, p), (target to p) in gates.targetLikes, "$label likes")
                                assertEquals(c.targetAdmitsLikeFrom(target, p, together = true), (target to p) in gates.admits, "$label admits")
                            }
                        }
                    }

                    // 2. The batched resolution and the per-target one, each in a transaction rolled back.
                    val session = dataSource.connection.use { it.loadSession(Json, sessionId) }!!
                    val legacy =
                        dataSource.p6RolledBack { c ->
                            c.p6LegacyResolveMatches(session, UUID::randomUUID, contactHidden).normalised() to c.p6Outcome(sessionId, partners)
                        }
                    val batched =
                        dataSource.p6RolledBack { c ->
                            c.resolveMatches(session, UUID::randomUUID, contactHidden).normalised() to c.p6Outcome(sessionId, partners)
                        }
                    assertEquals(legacy, batched, label)

                    // 3. The real completion, against the outcome expected per target.
                    val completed =
                        JdbcPsyncSessionRepository(dataSource).complete(
                            sessionId,
                            initiator,
                            Instant.now(),
                            hiddenFromFor = { user -> if (user == partner) contactHidden else emptySet() },
                        )
                    assertIs<PsyncSessionRepository.CompleteOutcome.Completed>(completed)
                    val together = visI != "hidden" && visP == "public"
                    val expectedMatches =
                        buildList {
                            add(Triple(initiator, t.refusesLikesBoth, PSYNC_MATCH_KIND_ORDINARY))
                            add(Triple(partner, t.refusesLikesBoth, PSYNC_MATCH_KIND_ORDINARY))
                            if (together) {
                                add(Triple(initiator, t.togetherLikesInitiator, "together"))
                                add(Triple(partner, t.togetherLikesInitiator, "together"))
                            } else {
                                add(Triple(initiator, t.togetherLikesInitiator, PSYNC_MATCH_KIND_ORDINARY))
                            }
                            add(Triple(initiator, t.notOpenLikesInitiator, PSYNC_MATCH_KIND_ORDINARY))
                        }
                    val expectedDelivered =
                        buildList {
                            add(Triple(initiator, t.plain, "like"))
                            add(Triple(partner, t.plain, "like"))
                            if (!together) add(Triple(partner, t.togetherLikesInitiator, "like"))
                            add(Triple(partner, t.notOpenLikesInitiator, "like"))
                            add(Triple(partner, t.standingLikeByInitiator, "like"))
                        }
                    assertEquals(expectedMatches.toSet(), completed.resolvedMatches.map { Triple(it.partnerUserId, it.targetUserId, it.kind) }.toSet(), label)
                    assertEquals(expectedDelivered.toSet(), completed.deliveredLikes.map { Triple(it.actorUserId, it.targetUserId, it.action) }.toSet(), label)
                    val outcome = dataSource.connection.use { it.p6Outcome(sessionId, partners) }
                    assertEquals(
                        setOf(
                            initiator to t.plain,
                            partner to t.plain,
                            initiator to t.refusesLikesBoth,
                            partner to t.refusesLikesBoth,
                            initiator to t.togetherLikesInitiator,
                            partner to t.togetherLikesInitiator,
                            initiator to t.notOpenLikesInitiator,
                            partner to t.notOpenLikesInitiator,
                            partner to t.standingLikeByInitiator,
                        ),
                        outcome.sessionLikes,
                        "$label: the likes this session delivered",
                    )
                    assertEquals(expectedMatches.map { it.first to it.second }.toSet(), outcome.matches, "$label: matches")
                    assertEquals(if (together) setOf(t.togetherLikesInitiator) else emptySet(), outcome.togetherRows, "$label: together rows")
                }
            }
        }

        "M10: resolution's reads under the locks do not grow with the number of shared likes" {
            runBlocking {
                suspend fun readsToResolve(shared: Int): Int {
                    val (initiator, partner) = linkedCouple()
                    val targets = List(shared) { person("T$it") }
                    val svc = service(targets + person("Fill"))
                    val sessionId = svc.dealt(initiator, partner)
                    for (target in targets) {
                        svc.actOn(sessionId, initiator, target, "like")
                        svc.actOn(sessionId, partner, target, "like")
                    }
                    val counting = P6CountingDataSource(dataSource)
                    val completed = JdbcPsyncSessionRepository(counting).complete(sessionId, initiator, Instant.now())
                    assertIs<PsyncSessionRepository.CompleteOutcome.Completed>(completed)
                    assertEquals(shared * 2, completed.deliveredLikes.size)
                    return counting.reads()
                }

                val few = readsToResolve(2)
                val many = readsToResolve(12)
                assertEquals(few, many, "the per-target reads are batched: 2 and 12 shared likes take the same reads")
                assertTrue(few > 0)
            }
        }

        // P-7: the M10 gate reads (PsyncResolutionReads.targetLiveLikesOn, targetsAdmittingLikesFrom) on the like
        // states the first scenario leaves out. `likes_from` is NOT NULL (V149), so an explicit NULL can't be
        // stored; a row with the default empty array and no row at all are the two "admits everyone" states.
        "M10: batched reads equal the single-pair reads for an expired Travel like, a rewound like, empty likes_from and a Psync-delivered like" {
            runBlocking {
                val (initiator, partner) = linkedCouple()
                val travelExpired = person("TravelExpired")
                val rewound = person("Rewound")
                val noSettings = person("NoSettings")
                val emptyLikesFrom = person("EmptyLikesFrom")
                val psyncDelivered = person("PsyncDelivered")
                val filler = person("Filler")
                val liked = listOf(travelExpired, rewound, noSettings, emptyLikesFrom, psyncDelivered)
                val svc = service(liked + filler)
                val sessionId = svc.dealt(initiator, partner)
                for (target in liked) {
                    svc.actOn(sessionId, initiator, target, "like")
                    svc.actOn(sessionId, partner, target, "like")
                }

                // A like on the initiator sent on a trip that ended 25 hours ago: past its 24-hour tail, not live.
                val trip = UUID.randomUUID()
                dataSource.p6Exec(
                    """
                    INSERT INTO travel_locations (id, user_id, city, geom, active_from, active_until, status)
                    VALUES (?, ?, 'Las Vegas', ST_GeogFromText('POINT(-115.17 36.11)'), now() - interval '3 days', now() - interval '25 hours', 'expired')
                    """.trimIndent(),
                    trip,
                    travelExpired,
                )
                dataSource.p6Exec(
                    "INSERT INTO swipe_actions (id, actor_user_id, target_user_id, action, travel_location_id) VALUES (?, ?, ?, 'like', ?)",
                    UUID.randomUUID(),
                    travelExpired,
                    initiator,
                    trip,
                )
                // A like on the initiator, rewound: not live.
                dataSource.p6Exec(
                    "INSERT INTO swipe_actions (id, actor_user_id, target_user_id, action, rewound_at) VALUES (?, ?, ?, 'like', now())",
                    UUID.randomUUID(),
                    rewound,
                    initiator,
                )
                // insertDiscoverableUser writes a settings row: make one explicitly empty, and remove the other's
                // (the column defaults then apply; every gate LEFT JOINs or defaults a missing row).
                dataSource.p6Exec("UPDATE discovery_settings SET likes_from = '{}'::text[] WHERE user_id = ?", emptyLikesFrom)
                dataSource.p6Exec("DELETE FROM discovery_settings WHERE user_id = ?", noSettings)
                // A live like on the partner that another couple's session delivered (tagged with that session): live.
                val (other, _) = linkedCouple()
                val otherSession = svc.invited(other)
                dataSource.p6Exec(
                    "INSERT INTO swipe_actions (id, actor_user_id, target_user_id, action, psync_session_id) VALUES (?, ?, ?, 'like', ?)",
                    UUID.randomUUID(),
                    psyncDelivered,
                    partner,
                    otherSession,
                )
                val partners = listOf(initiator, partner)

                // 1. Each batched read answers as its single-pair read.
                dataSource.connection.use { c ->
                    val gates = c.resolutionGates(partners, liked)
                    for (target in liked) {
                        assertEquals(c.togetherEnabled(target), target in gates.togetherOpen, "together $target")
                        for (p in partners) {
                            assertEquals(c.targetLikesPartner(target, p), (target to p) in gates.targetLikes, "likes $target")
                            assertEquals(c.targetAdmitsLikeFrom(target, p, together = true), (target to p) in gates.admits, "admits $target")
                        }
                    }
                    // And the values themselves, so a rule change in both forms at once is still caught.
                    assertEquals(setOf(psyncDelivered to partner), gates.targetLikes)
                    assertEquals(liked.flatMapTo(HashSet()) { t -> partners.map { t to it } }, gates.admits)
                }

                // 2. The batched resolution and the per-target one, each rolled back, agree.
                val session = dataSource.connection.use { it.loadSession(Json, sessionId) }!!
                val legacy =
                    dataSource.p6RolledBack { c ->
                        c.p6LegacyResolveMatches(session, UUID::randomUUID, emptySet()).normalised() to c.p6Outcome(sessionId, partners)
                    }
                val batched =
                    dataSource.p6RolledBack { c ->
                        c.resolveMatches(session, UUID::randomUUID, emptySet()).normalised() to c.p6Outcome(sessionId, partners)
                    }
                assertEquals(legacy, batched)

                // 3. The real completion: four plain shared likes delivered both ways; the partner the target
                // already likes (through a Psync-delivered row) gets an ordinary match, the initiator's like waits.
                val completed = JdbcPsyncSessionRepository(dataSource).complete(sessionId, initiator, Instant.now())
                assertIs<PsyncSessionRepository.CompleteOutcome.Completed>(completed)
                assertEquals(
                    setOf(Triple(partner, psyncDelivered, PSYNC_MATCH_KIND_ORDINARY)),
                    completed.resolvedMatches.map { Triple(it.partnerUserId, it.targetUserId, it.kind) }.toSet(),
                )
                assertEquals(
                    listOf(travelExpired, rewound, noSettings, emptyLikesFrom).flatMapTo(HashSet()) { t -> partners.map { it to t } } +
                        (initiator to psyncDelivered),
                    completed.deliveredLikes.mapTo(HashSet()) { it.actorUserId to it.targetUserId },
                )
            }
        }

        // P-7: the pair-shown read (psyncPairShownTo in resolveMatches) is the one read per target; it runs only for a
        // together-open target who already likes a partner. Everything else stays batched.
        "M10: a target who already likes a partner adds one read only when together-open, however many likes are shared" {
            runBlocking {
                suspend fun readsToResolve(
                    shared: Int,
                    liker: String,
                ): Int {
                    val (initiator, partner) = linkedCouple()
                    val targets = List(shared) { person("T$it") }
                    if (liker != "none") dataSource.p6Swipe(targets.first(), initiator, "like")
                    if (liker == "together") dataSource.p6SetTogetherEnabled(targets.first())
                    val svc = service(targets + person("Fill"))
                    val sessionId = svc.dealt(initiator, partner)
                    for (target in targets) {
                        svc.actOn(sessionId, initiator, target, "like")
                        svc.actOn(sessionId, partner, target, "like")
                    }
                    val counting = P6CountingDataSource(dataSource)
                    val completed = JdbcPsyncSessionRepository(counting).complete(sessionId, initiator, Instant.now())
                    assertIs<PsyncSessionRepository.CompleteOutcome.Completed>(completed)
                    val kinds = completed.resolvedMatches.map { it.kind }
                    when (liker) {
                        "none" -> assertEquals(emptyList<String>(), kinds)
                        "notOpen" -> assertEquals(listOf(PSYNC_MATCH_KIND_ORDINARY), kinds, "the match path ran")
                        else -> assertEquals(listOf("together", "together"), kinds, "the together path ran")
                    }
                    return counting.reads()
                }

                val base = readsToResolve(2, "none")
                val notOpenFew = readsToResolve(2, "notOpen")
                val notOpenMany = readsToResolve(12, "notOpen")
                val togetherFew = readsToResolve(2, "together")
                val togetherMany = readsToResolve(12, "together")
                assertEquals(base, notOpenFew, "an ordinary match writes, it reads nothing more")
                assertEquals(notOpenFew, notOpenMany)
                assertEquals(base + 1, togetherFew, "one pair-shown read for the together-open target")
                assertEquals(togetherFew, togetherMany)
            }
        }

        // P-7: a session cancelled by a ban has no completion hook, so its refund is the worker's sweep
        // (PsyncLifecycleActions.expireStale -> pineappleRefunds.sweep); a read (expireStaleFor) never sweeps.
        "M9: a ban-cancelled started session's Pineapple Like is refunded by the worker's tick, once" {
            runBlocking {
                val (initiator, partner) = linkedCouple()
                val target = person("Tess")
                val filler = person("Fill")
                val inventory = P6PineappleInventory(dataSource, initiator, quantity = 1)
                val svc = service(listOf(target, filler), pineappleInventory = inventory)
                val sessionId = svc.dealt(initiator, partner)
                svc.actOn(sessionId, initiator, target, "pineapple_like")
                assertEquals(0, inventory.remaining())

                assertTrue(
                    com.pynapli.server.moderation
                        .JdbcAdminRiskRepository(dataSource)
                        .banAccount(partner, "moderator-1", "confirmed abuse") != null,
                )
                assertEquals("cancelled", statusOf(sessionId))
                // The innocent partner's own reads close out only overdue or lapsed sessions; they don't sweep refunds.
                svc.current(initiator)
                svc.get(sessionId, initiator)
                assertEquals(0, inventory.remaining(), "the refund waits for the worker")

                val worker = PsyncSessionExpiryWorker(svc, intervalMillis = 60_000)
                worker.runOnce()
                assertEquals(1, inventory.remaining(), "refunded on the tick")
                worker.runOnce()
                assertEquals(1, inventory.remaining(), "and never twice")
                assertEquals(0, dataSource.p6Count("SELECT COUNT(*) FROM swipe_actions WHERE psync_session_id = ?", sessionId))
            }
        }
    })

/** Pineapple Like inventory backed by a real `premium_inventory` row (as PsyncEligibilityEnforcementIntegrationTest). */
private class P6PineappleInventory(
    private val dataSource: DataSource,
    private val ownerUserId: UUID,
    quantity: Int,
) : PsyncPineappleInventory {
    val inventoryId: UUID = UUID.randomUUID()

    init {
        dataSource.p6Exec(
            "INSERT INTO premium_inventory (id, user_id, inventory_type, quantity, source) VALUES (?, ?, 'pineapple_like', ?, 'dev')",
            inventoryId,
            ownerUserId,
            quantity,
        )
    }

    override suspend fun consume(userId: UUID): UUID? =
        dataSource.connection.use { connection ->
            connection
                .prepareStatement(
                    "UPDATE premium_inventory SET quantity = quantity - 1 WHERE id = ? AND user_id = ? AND quantity > 0",
                ).use { statement ->
                    statement.setObject(1, inventoryId)
                    statement.setObject(2, userId)
                    if (statement.executeUpdate() > 0) inventoryId else null
                }
        }

    override suspend fun refund(inventoryId: UUID) {
        dataSource.p6Exec("UPDATE premium_inventory SET quantity = quantity + 1 WHERE id = ?", inventoryId)
    }

    fun remaining(): Int = dataSource.p6Count("SELECT quantity FROM premium_inventory WHERE id = ?", inventoryId)
}

/** One target per gate (PSYNC_SPEC "Resolution and notifications (P-3)"), plus a filler nobody answers. */
private class P6Targets(
    person: (String) -> UUID,
) {
    val plain = person("Plain")
    val blockedByInitiator = person("BlockedByI")
    val blocksPartner = person("BlocksP")
    val blocksInitiator = person("BlocksI")
    val blockedByPartner = person("BlockedByP")
    val unmatchedInitiator = person("UnmatchedI")
    val unmatchedPartner = person("UnmatchedP")
    val passedByInitiator = person("PassedByI")
    val standingLikeByInitiator = person("StandingLikeI")
    val refusesCouples = person("RefusesCouples")
    val refusesLikesInitiator = person("RefusesLikesI")
    val refusesLikesBoth = person("RefusesLikesBoth")
    val togetherLikesInitiator = person("TogetherLikesI")
    val notOpenLikesInitiator = person("NotOpenLikesI")
    val lone = person("Lone")
    val contactHide = person("ContactHide")
    private val filler = person("Filler")

    val liked =
        listOf(
            plain,
            blockedByInitiator,
            blocksPartner,
            blocksInitiator,
            blockedByPartner,
            unmatchedInitiator,
            unmatchedPartner,
            passedByInitiator,
            standingLikeByInitiator,
            refusesCouples,
            refusesLikesInitiator,
            refusesLikesBoth,
            togetherLikesInitiator,
            notOpenLikesInitiator,
            lone,
            contactHide,
        )

    // The filler keeps the deck unfinished, so the last swipe never completes the session.
    val dealt = liked + filler
}

private fun PsyncResolution.normalised(): Pair<List<Triple<UUID, UUID, String>>, List<PsyncDeliveredLike>> = matches.map { Triple(it.partnerUserId, it.targetUserId, it.kind) } to deliveredLikes

private data class P6Outcome(
    val sessionLikes: Set<Pair<UUID, UUID>>,
    val matches: Set<Pair<UUID, UUID>>,
    val togetherRows: Set<UUID>,
)

/** What a resolution of [sessionId] left in the database: delivered likes, the partners' matches, together rows. */
private fun Connection.p6Outcome(
    sessionId: UUID,
    partners: List<UUID>,
): P6Outcome {
    val likes =
        prepareStatement("SELECT actor_user_id, target_user_id FROM swipe_actions WHERE psync_session_id = ?").use { statement ->
            statement.setObject(1, sessionId)
            statement.executeQuery().use { rs ->
                buildSet { while (rs.next()) add(rs.getObject(1, UUID::class.java) to rs.getObject(2, UUID::class.java)) }
            }
        }
    val matches =
        prepareStatement("SELECT user_a, user_b FROM matches WHERE user_a = ANY(?) OR user_b = ANY(?)").use { statement ->
            val ids = createArrayOf("uuid", partners.toTypedArray())
            statement.setArray(1, ids)
            statement.setArray(2, ids)
            statement.executeQuery().use { rs ->
                buildSet {
                    while (rs.next()) {
                        val a = rs.getObject(1, UUID::class.java)
                        val b = rs.getObject(2, UUID::class.java)
                        add(if (a in partners) a to b else b to a)
                    }
                }
            }
        }
    val together =
        prepareStatement("SELECT target_user_id FROM psync_session_matches WHERE session_id = ? AND kind = 'together'").use { statement ->
            statement.setObject(1, sessionId)
            statement.executeQuery().use { rs -> buildSet { while (rs.next()) add(rs.getObject(1, UUID::class.java)) } }
        }
    return P6Outcome(likes, matches, together)
}

/**
 * The resolution as it was before P-6 M10 (main at 2bd7f687), reading every gate per target with the
 * single-pair helpers. The reference the batched resolution is compared with; never used outside this test.
 */
private fun Connection.p6LegacyResolveMatches(
    session: PsyncSession,
    matchIdFactory: () -> UUID,
    alsoDropped: Set<UUID>,
): PsyncResolution {
    val initiator = session.initiatorUserId
    val partner = session.participants.first { it.userId != initiator }.userId
    val targets = deckTargetIds(session.id)
    val inGoodStanding = membersInGoodStandingAmong(listOf(initiator, partner))
    val likedByInitiator = if (initiator in inGoodStanding) likedTargetsByActor(session.id, initiator) else emptyMap()
    val likedByPartner = if (partner in inGoodStanding) likedTargetsByActor(session.id, partner) else emptyMap()
    val sharedCandidates = targets.filter { it in likedByInitiator && it in likedByPartner && it !in alsoDropped }
    if (sharedCandidates.isEmpty()) return PsyncResolution(emptyList(), emptyList())
    lockPairsForTransaction(SWIPE_PAIR_LOCK_NAMESPACE, sharedCandidates.flatMap { listOf(initiator to it, partner to it) })
    val invalidTargets = psyncInvalidTargets(listOf(initiator, partner), sharedCandidates)
    val liveSwipe = liveSwipeDecisions(listOf(initiator, partner), sharedCandidates)
    val delivered = mutableListOf<PsyncDeliveredLike>()
    val matches =
        buildList {
            for (target in sharedCandidates) {
                val aLike = likedByInitiator.getValue(target)
                val bLike = likedByPartner.getValue(target)
                if (target in invalidTargets) continue
                if (blockedBetween(target, initiator) || blockedBetween(target, partner)) continue
                if (isPairUnmatched(initiator, target) || isPairUnmatched(partner, target)) continue
                if (liveSwipe[initiator to target] == "pass" || liveSwipe[partner to target] == "pass") continue
                val tLikesA = targetLikesPartner(target, initiator)
                val tLikesB = targetLikesPartner(target, partner)
                if (!tLikesA && !targetAdmitsLikeFrom(target, initiator, together = true)) continue
                if (!tLikesB && !targetAdmitsLikeFrom(target, partner, together = true)) continue
                val aDelivered = deliverPsyncLike(session.id, session.travelLocationId, initiator, target, aLike)
                val bDelivered = deliverPsyncLike(session.id, session.travelLocationId, partner, target, bLike)
                if (aDelivered && !tLikesA) delivered += PsyncDeliveredLike(initiator, target, aLike.action)
                if (bDelivered && !tLikesB) delivered += PsyncDeliveredLike(partner, target, bLike.action)
                if (!tLikesA && !tLikesB) continue
                val matchA = if (tLikesA) upsertMatch(initiator, target, matchIdFactory) else null
                val matchB = if (tLikesB) upsertMatch(partner, target, matchIdFactory) else null
                if (togetherEnabled(target) && psyncPairShownTo(target, listOf(initiator, partner))) {
                    val togetherA = matchA ?: upsertMatch(initiator, target, matchIdFactory)
                    val togetherB = matchB ?: upsertMatch(partner, target, matchIdFactory)
                    insertSessionMatch(session.id, target, kind = "together", ownerUserId = null, matchId = togetherB)
                    add(PsyncResolvedMatch(initiator, target, togetherA, "together"))
                    add(PsyncResolvedMatch(partner, target, togetherB, "together"))
                    continue
                }
                matchA?.let { add(PsyncResolvedMatch(initiator, target, it, PSYNC_MATCH_KIND_ORDINARY)) }
                matchB?.let { add(PsyncResolvedMatch(partner, target, it, PSYNC_MATCH_KIND_ORDINARY)) }
            }
        }
    val matchedPairs = matches.map { it.partnerUserId to it.targetUserId }.toSet()
    return PsyncResolution(matches, delivered.filterNot { (it.actorUserId to it.targetUserId) in matchedPairs })
}

/** Runs [block] in a transaction that is always rolled back, so two resolutions can run on the same state. */
private fun <T> DataSource.p6RolledBack(block: (Connection) -> T): T =
    connection.use { c ->
        c.autoCommit = false
        try {
            block(c)
        } finally {
            c.rollback()
            c.autoCommit = true
        }
    }

/** Counts the reads (SELECT / WITH statements other than advisory locks) made through it. */
private class P6CountingDataSource(
    private val delegate: DataSource,
) : DataSource by delegate {
    private val reads = AtomicInteger(0)

    fun reads(): Int = reads.get()

    override fun getConnection(): Connection = P6CountingConnection(delegate.connection, reads)

    override fun getConnection(
        username: String?,
        password: String?,
    ): Connection = P6CountingConnection(delegate.getConnection(username, password), reads)
}

private class P6CountingConnection(
    private val delegate: Connection,
    private val reads: AtomicInteger,
) : Connection by delegate {
    override fun prepareStatement(sql: String): java.sql.PreparedStatement {
        val statement = sql.trimStart()
        val isRead = statement.startsWith("SELECT", ignoreCase = true) || statement.startsWith("WITH", ignoreCase = true)
        if (isRead && !statement.contains("pg_advisory_xact_lock")) reads.incrementAndGet()
        return delegate.prepareStatement(sql)
    }
}

private fun DataSource.p6Exec(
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

private fun DataSource.p6Count(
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

private fun DataSource.p6Strings(
    sql: String,
    vararg params: Any,
): List<String> =
    connection.use { connection ->
        connection.prepareStatement(sql).use { statement ->
            params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }
    }

private fun DataSource.p6ActivityCount(
    recipientUserId: UUID,
    eventType: String,
): Int =
    p6Count(
        "SELECT COUNT(*) FROM activity_events WHERE recipient_user_id = ? AND event_type = ? AND deleted_at IS NULL",
        recipientUserId,
        eventType,
    )

private fun DataSource.p6InsertUser(
    userId: UUID,
    displayName: String,
) {
    p6Exec("INSERT INTO users (id, status) VALUES (?, 'active')", userId)
    p6Exec(
        """
        INSERT INTO profiles (user_id, display_name, display_age, relationship_context, moderation_status, visibility_status)
        VALUES (?, ?, 30, 'single', 'approved', 'visible')
        """.trimIndent(),
        userId,
        displayName,
    )
}

/** An active link as production's acceptInvitation leaves it: one row each way. */
private fun DataSource.p6InsertActiveLink(
    userId: UUID,
    linkedUserId: UUID,
) = p6Exec(
    """
    INSERT INTO user_profile_links (id, user_id, linked_user_id, status, accepted_at)
    VALUES (?, ?, ?, 'active', now()), (?, ?, ?, 'active', now())
    """.trimIndent(),
    UUID.randomUUID(),
    userId,
    linkedUserId,
    UUID.randomUUID(),
    linkedUserId,
    userId,
)

private fun DataSource.p6Swipe(
    actorUserId: UUID,
    targetUserId: UUID,
    action: String,
) = p6Exec(
    "INSERT INTO swipe_actions (id, actor_user_id, target_user_id, action) VALUES (?, ?, ?, ?)",
    UUID.randomUUID(),
    actorUserId,
    targetUserId,
    action,
)

private fun DataSource.p6Unmatch(
    unmatchedBy: UUID,
    other: UUID,
) = p6Exec(
    "INSERT INTO swipe_unmatches (user_a, user_b, unmatched_by_user_id) VALUES (LEAST(?::uuid, ?::uuid), GREATEST(?::uuid, ?::uuid), ?)",
    unmatchedBy,
    other,
    unmatchedBy,
    other,
    unmatchedBy,
)

private fun DataSource.p6SetTogetherEnabled(userId: UUID) =
    p6Exec(
        "INSERT INTO discovery_settings (user_id, together_enabled) VALUES (?, true) ON CONFLICT (user_id) DO UPDATE SET together_enabled = true",
        userId,
    )

/** S2-4a "Who can like me": [userId] takes likes only from [kind]. */
private fun DataSource.p6SetLikesFrom(
    userId: UUID,
    kind: String,
) = p6Exec(
    "INSERT INTO discovery_settings (user_id, likes_from) VALUES (?, ARRAY[?]::text[]) ON CONFLICT (user_id) DO UPDATE SET likes_from = EXCLUDED.likes_from",
    userId,
    kind,
)

private fun DataSource.p6SetPartnerVisibility(
    userId: UUID,
    value: String,
) = p6Exec(
    "INSERT INTO discovery_settings (user_id, partner_visibility) VALUES (?, ?) ON CONFLICT (user_id) DO UPDATE SET partner_visibility = EXCLUDED.partner_visibility",
    userId,
    value,
)
