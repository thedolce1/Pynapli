package com.pynapli.server.psync

import com.pynapli.server.contactblocks.ContactBlockTestGraph
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.CreatePsyncSessionRequestDto
import com.pynapli.shared.network.dto.LinkedPartnerMiniDto
import com.pynapli.shared.network.dto.SubmitPsyncActionRequestDto
import com.pynapli.shared.network.dto.SuggestPsyncFiltersRequestDto
import com.pynapli.shared.network.dto.SwipeCardDto
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Psync P-4 (PSYNC_SPEC "Deck rules (P-4)"): the deal is strict (no relaxation), reaches no farther than the
 * couple's plan, leaves out cards both partners already answered in the last 30 days, shows In common per
 * viewer, and the Swipe presence watch covers the viewer's live Psync deck and nothing else.
 */
class PsyncDeckRulesP4IntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        beforeTest {
            PynapliTestDatabase.reset()
        }

        // Toronto; ~0.009 degrees of latitude is about 1 km.
        val homeLat = 43.65
        val homeLon = -79.38

        fun person(
            name: String,
            age: Int = 33,
            latitudeOffset: Double = 0.001,
        ): UUID = UUID.randomUUID().also { dataSource.insertDiscoverableUser(it, name, age, longitude = homeLon, latitude = homeLat + latitudeOffset) }

        fun linkedCouple(): Pair<UUID, UUID> {
            val initiator = person("Initiator", 35, 0.0)
            val partner = person("Partner", 34, 0.0005)
            dataSource.p4InsertActiveLink(initiator, partner)
            return initiator to partner
        }

        fun subscriptions() =
            com.pynapli.server.subscriptions.SubscriptionService(
                com.pynapli.server.subscriptions
                    .JdbcSubscriptionRepository(dataSource),
                entitlementCacheTtl = Duration.ZERO,
            )

        fun service(
            generator: PsyncDeckGenerator,
            subscriptionService: com.pynapli.server.subscriptions.SubscriptionService? = null,
        ): PsyncSessionService =
            PsyncSessionService(
                repository = JdbcPsyncSessionRepository(dataSource),
                deckGenerator = generator,
                blockRepository =
                    com.pynapli.server.safety
                        .JdbcBlockRepository(dataSource),
                hiddenProfileRepository =
                    com.pynapli.server.safety
                        .JdbcHiddenProfileRepository(dataSource),
                travelLocationRepository =
                    com.pynapli.server.location
                        .JdbcTravelLocationRepository(dataSource),
                subscriptionService = subscriptionService,
            )

        fun realRanker(): PsyncDeckGenerator = SwipeServicePsyncDeckGenerator(ContactBlockTestGraph(dataSource).swipe)

        /** Deals [candidates] in order, ignoring filters and exclusions, and records what it was handed. */
        class FixedRanker(
            private val candidates: List<UUID>,
            private val partnerMinis: Map<UUID, UUID> = emptyMap(),
        ) : PsyncDeckGenerator {
            val excludedSeen = mutableListOf<Set<UUID>>()

            override suspend fun rankCandidates(
                viewerUserId: UUID,
                filters: SwipeDeckRequestDto,
                limit: Int,
            ): List<SwipeCardDto> =
                candidates.take(limit).map { id ->
                    SwipeCardDto(
                        userId = id.toString(),
                        displayName = "Candidate ${id.toString().take(4)}",
                        rankToken = "rank:$id",
                        linkedPartner = partnerMinis[id]?.let { LinkedPartnerMiniDto(userId = it.toString(), displayName = "Mini") },
                    )
                }

            override suspend fun rankStrictDeckForCouple(
                initiatorUserId: UUID,
                partnerUserId: UUID,
                filters: SwipeDeckRequestDto,
                limit: Int,
                excludedUserIds: Set<UUID>,
            ): List<SwipeCardDto> {
                excludedSeen += excludedUserIds
                return rankCandidates(initiatorUserId, filters, limit)
            }
        }

        suspend fun PsyncSessionService.dealt(
            initiator: UUID,
            partner: UUID,
            filters: SwipeDeckRequestDto = SwipeDeckRequestDto(),
            deckSize: Int = 10,
        ): UUID {
            val sessionId = UUID.fromString(create(initiator, CreatePsyncSessionRequestDto(filters = filters, deckSize = deckSize)).id)
            accept(sessionId, partner)
            start(sessionId, initiator)
            start(sessionId, partner)
            return sessionId
        }

        suspend fun PsyncSessionService.deckIds(
            sessionId: UUID,
            user: UUID,
        ): Set<UUID> = getDeck(sessionId, user).cards.mapTo(HashSet()) { UUID.fromString(it.card.userId) }

        suspend fun PsyncSessionService.answer(
            sessionId: UUID,
            user: UUID,
            target: UUID,
            action: String,
        ) = submitAction(
            sessionId,
            user,
            SubmitPsyncActionRequestDto(getDeck(sessionId, user).cards.first { it.card.userId == target.toString() }.cardToken, action),
        )

        // ---- M2: strict filters, the couple's reach -------------------------------------------------------

        "the deal is strict: nobody outside the agreed age or distance is dealt, however thin the deck" {
            runBlocking {
                val (initiator, partner) = linkedCouple()
                val inside = person("Inside", age = 33)
                // Each would be dealt by the Swipe relaxation ladder (age +3, radius doubled) on a thin deck.
                val tooOld = person("TooOld", age = 42)
                val tooFar = person("TooFar", age = 33, latitudeOffset = 0.36)
                val svc = service(realRanker())

                val sessionId = svc.dealt(initiator, partner, SwipeDeckRequestDto(radiusMeters = 25_000, minimumAge = 30, maximumAge = 40))

                val deck = svc.getDeck(sessionId, initiator).cards
                assertEquals(setOf(inside), deck.mapTo(HashSet()) { UUID.fromString(it.card.userId) })
                assertFalse(deck.any { it.card.outsideYourFilters }, "a Psync card is never outside the agreed filters")
                assertFalse(tooOld in svc.deckIds(sessionId, partner))
                assertFalse(tooFar in svc.deckIds(sessionId, partner))
                assertEquals(1, svc.get(sessionId, initiator).deckSize, "a short deck is dealt as is")
            }
        }

        "an empty strict deal is PSYNC_DECK_EMPTY, never a relaxed deck" {
            runBlocking {
                val (initiator, partner) = linkedCouple()
                person("TooOld", age = 42)
                val svc = service(realRanker())
                val sessionId =
                    UUID.fromString(
                        svc
                            .create(
                                initiator,
                                CreatePsyncSessionRequestDto(SwipeDeckRequestDto(radiusMeters = 25_000, minimumAge = 30, maximumAge = 40), 10),
                            ).id,
                    )
                svc.accept(sessionId, partner)
                svc.start(sessionId, initiator)

                assertEquals(PSYNC_DECK_EMPTY, assertFailsWith<PsyncException> { svc.start(sessionId, partner) }.code)
                val session = svc.get(sessionId, initiator)
                assertEquals("ready", session.status)
                assertTrue(session.deckEmpty)
            }
        }

        "the deal reaches no farther than the couple's plan: Select reaches the agreed radius, a lapsed plan is refused visibly" {
            runBlocking {
                val (initiator, partner) = linkedCouple()
                val near = person("Near", latitudeOffset = 0.05)
                // About 150 km north: inside 250 km, beyond the 100 km Free reach.
                val far = person("Far", latitudeOffset = 1.35)
                val subs = subscriptions()
                dataSource.p4InsertSubscription(initiator, "select")
                val svc = service(realRanker(), subs)
                val wide = SwipeDeckRequestDto(radiusMeters = 250_000)

                val selectSession = svc.dealt(initiator, partner, wide)
                assertEquals(setOf(near, far), svc.deckIds(selectSession, partner))
                svc.leave(selectSession, initiator)

                // Agreed at 250 km on Select, then the plan lapses before the deal: refused, never clamped, and
                // the Start taps are undone so the couple can agree a smaller distance.
                val sessionId = UUID.fromString(svc.create(initiator, CreatePsyncSessionRequestDto(wide, 10)).id)
                svc.accept(sessionId, partner)
                dataSource.p4Exec("UPDATE subscriptions SET status = 'expired', current_period_end = now() - interval '1 minute' WHERE user_id = ?", initiator)
                svc.start(sessionId, initiator)
                assertEquals(PSYNC_DISTANCE_NOT_ALLOWED, assertFailsWith<PsyncException> { svc.start(sessionId, partner) }.code)
                assertEquals("ready", svc.get(sessionId, initiator).status)
                svc.suggestFilters(sessionId, partner, SuggestPsyncFiltersRequestDto(SwipeDeckRequestDto(radiusMeters = 100_000)))
                svc.accept(sessionId, initiator)
                svc.start(sessionId, initiator)
                svc.start(sessionId, partner)
                assertEquals(setOf(near), svc.deckIds(sessionId, initiator))
            }
        }

        "create and suggest refuse a radius beyond the couple's plan reach, and the session says how far it reaches" {
            runBlocking {
                val (initiator, partner) = linkedCouple()
                val svc = service(FixedRanker(listOf(person("Someone"))), subscriptions())

                val refused =
                    assertFailsWith<PsyncException> {
                        svc.create(initiator, CreatePsyncSessionRequestDto(SwipeDeckRequestDto(radiusMeters = 250_000), 10))
                    }
                assertEquals(PSYNC_DISTANCE_NOT_ALLOWED, refused.code)
                // A radius that snaps up past the reach is refused too (101 km is the 250 km step).
                assertEquals(
                    PSYNC_DISTANCE_NOT_ALLOWED,
                    assertFailsWith<PsyncException> {
                        svc.create(initiator, CreatePsyncSessionRequestDto(SwipeDeckRequestDto(radiusMeters = 101_000), 10))
                    }.code,
                )

                val created = svc.create(initiator, CreatePsyncSessionRequestDto(SwipeDeckRequestDto(radiusMeters = 100_000), 10))
                val sessionId = UUID.fromString(created.id)
                assertEquals(100_000, svc.get(sessionId, partner).maxRadiusMeters)
                assertEquals(
                    PSYNC_DISTANCE_NOT_ALLOWED,
                    assertFailsWith<PsyncException> {
                        svc.suggestFilters(sessionId, partner, SuggestPsyncFiltersRequestDto(SwipeDeckRequestDto(radiusMeters = 250_000)))
                    }.code,
                )
                assertEquals(100_000, svc.get(sessionId, partner).filters.radiusMeters, "a refused suggestion changes nothing")
                // Someone outside the session learns nothing about the couple's plan from a suggestion.
                val outsider = person("Outsider")
                val outsiderRefusal =
                    assertFailsWith<PsyncException> {
                        svc.suggestFilters(sessionId, outsider, SuggestPsyncFiltersRequestDto(SwipeDeckRequestDto(radiusMeters = 250_000)))
                    }
                assertTrue(outsiderRefusal.code != PSYNC_DISTANCE_NOT_ALLOWED, "refused as a non-participant, before any plan check")
                svc.leave(sessionId, initiator)

                // 2-for-1: the partner's Select is the couple's plan, whoever creates.
                dataSource.p4InsertSubscription(partner, "select")
                val select = svc.create(initiator, CreatePsyncSessionRequestDto(SwipeDeckRequestDto(radiusMeters = 500_000), 10))
                assertEquals(500_000, svc.get(UUID.fromString(select.id), initiator).maxRadiusMeters)
            }
        }

        // ---- M12: cards both partners answered stay out for 30 days -------------------------------------

        "a session both partners answered all the way through keeps its cards out of the next deck; a newcomer is dealt" {
            runBlocking {
                val (initiator, partner) = linkedCouple()
                val bothPassed = person("BothPassed")
                val disagreed = person("Disagreed")
                val candidates = mutableListOf(bothPassed, disagreed)
                val ranker = FixedRanker(candidates)
                val svc = service(ranker)

                val first = svc.dealt(initiator, partner)
                svc.answer(first, initiator, bothPassed, "pass")
                svc.answer(first, partner, bothPassed, "pass")
                svc.answer(first, initiator, disagreed, "like")
                svc.answer(first, partner, disagreed, "pass")
                assertEquals("completed", svc.get(first, initiator).status)

                val newcomer = person("Newcomer").also { candidates += it }
                val second = svc.dealt(initiator, partner)
                assertEquals(setOf(newcomer), svc.deckIds(second, initiator))
                assertEquals(setOf(newcomer), svc.deckIds(second, partner))
                // Left out before ranking, so they never take a slot of the oversampled rank.
                assertEquals(setOf(bothPassed, disagreed), ranker.excludedSeen.last())
                // Psync passes and lone likes are not solo Swipe decisions: nothing reached swipe_actions.
                assertEquals(
                    0,
                    dataSource.p4Count("SELECT COUNT(*) FROM swipe_actions WHERE actor_user_id IN (?, ?)", initiator, partner),
                )
            }
        }

        "a session left before both partners finished keeps nothing out: a missing card would say what the partner did" {
            runBlocking {
                val (initiator, partner) = linkedCouple()
                val answeredByBoth = person("AnsweredByBoth")
                val lone = person("Lone")
                val unanswered = person("Unanswered")
                val svc = service(FixedRanker(listOf(answeredByBoth, lone, unanswered)))

                val first = svc.dealt(initiator, partner)
                svc.answer(first, initiator, answeredByBoth, "like")
                svc.answer(first, partner, answeredByBoth, "pass")
                svc.answer(first, initiator, lone, "pass")
                svc.leave(first, initiator)

                val second = svc.dealt(initiator, partner)
                assertEquals(setOf(answeredByBoth, lone, unanswered), svc.deckIds(second, initiator))
            }
        }

        "decisions the partners made in different sessions never add up to a both-answered card" {
            runBlocking {
                val (initiator, partner) = linkedCouple()
                val target = person("Target")
                val svc = service(FixedRanker(listOf(target)))

                val first = svc.dealt(initiator, partner)
                svc.answer(first, initiator, target, "pass")
                svc.leave(first, initiator)
                val second = svc.dealt(initiator, partner)
                svc.answer(second, partner, target, "pass")
                svc.leave(second, initiator)

                val third = svc.dealt(initiator, partner)
                assertTrue(target in svc.deckIds(third, initiator), "each answered it alone, in a different session")
            }
        }

        "a both-answered card comes back after 30 days" {
            runBlocking {
                val (initiator, partner) = linkedCouple()
                val target = person("Target")
                val candidates = mutableListOf(target)
                val svc = service(FixedRanker(candidates))

                val first = svc.dealt(initiator, partner)
                svc.answer(first, initiator, target, "pass")
                svc.answer(first, partner, target, "like")
                assertEquals("completed", svc.get(first, initiator).status)
                candidates += person("Other")
                val second = svc.dealt(initiator, partner)
                assertFalse(target in svc.deckIds(second, initiator))
                svc.leave(second, initiator)

                dataSource.p4Exec(
                    "UPDATE psync_session_actions SET created_at = now() - interval '31 days' WHERE session_id = ? AND target_user_id = ?",
                    first,
                    target,
                )
                val third = svc.dealt(initiator, partner)
                assertTrue(target in svc.deckIds(third, initiator), "the 30 days are over")
            }
        }
        "the production generator leaves the both-answered cards out of the rank itself, before the limit" {
            runBlocking {
                val (initiator, partner) = linkedCouple()
                val excluded = person("Excluded")
                val kept = person("Kept")
                val ranked =
                    realRanker().rankStrictDeckForCouple(initiator, partner, SwipeDeckRequestDto(radiusMeters = 25_000), 10, setOf(excluded, partner))
                assertEquals(setOf(kept.toString()), ranked.mapTo(HashSet()) { it.userId })
            }
        }

        // ---- L4: In common per viewer, and the live deck presence watch ----------------------------------

        "a Psync card carries the target's own peek tags for In common, the same for both partners, and nobody else's" {
            runBlocking {
                val (initiator, partner) = linkedCouple()
                val target = person("Target")
                dataSource.p4Exec(
                    "UPDATE profiles SET lifestyle_tags = ARRAY['soft_swap'], intents = ARRAY['dating'], experience_level = 'some_experience' WHERE user_id = ?",
                    target,
                )
                dataSource.p4Exec("UPDATE profiles SET lifestyle_tags = ARRAY['full_swap'], experience_level = 'experienced' WHERE user_id = ?", initiator)
                dataSource.p4Exec("UPDATE profiles SET intents = ARRAY['friends'], logistics_tags = ARRAY['can_host'] WHERE user_id = ?", partner)
                val svc = service(FixedRanker(listOf(target)))
                val sessionId = svc.dealt(initiator, partner)

                listOf(initiator, partner).forEach { viewer ->
                    val card =
                        svc
                            .getDeck(sessionId, viewer)
                            .cards
                            .single()
                            .card
                    assertEquals(listOf("soft_swap"), card.lifestyleTags)
                    assertEquals(listOf("dating"), card.intents)
                    assertEquals("some_experience", card.experienceLevel)
                    assertEquals(emptyList<String>(), card.logisticsTags, "never a partner's tags")
                }
                // The stored snapshot stays tag-free: In common is read per deck read, never dealt.
                val stored = JdbcPsyncSessionRepository(dataSource).listDeckCards(sessionId).single().snapshot
                assertTrue(stored.lifestyleTags.isEmpty() && stored.intents.isEmpty())
            }
        }

        "the Swipe presence watch covers the viewer's live Psync deck, its partner minis, and nothing else" {
            runBlocking {
                val (initiator, partner) = linkedCouple()
                val target = person("Target")
                val mini = person("Mini")
                // P-5 L9a: a mini is watched only while it is the target's real, shown linked partner.
                dataSource.p4InsertActiveLink(target, mini)
                val stranger = person("Stranger")
                val outsider = person("Outsider")
                val svc = service(FixedRanker(listOf(target), partnerMinis = mapOf(target to mini)))
                val lookup = PsyncPresenceWatchLookup(dataSource)
                val asked = setOf(target, mini, stranger)

                val sessionId = svc.dealt(initiator, partner)
                assertEquals(setOf(target, mini), lookup.liveDeckAmong(partner, asked))
                assertEquals(setOf(target, mini), lookup.liveDeckAmong(initiator, asked))
                assertEquals(emptySet<UUID>(), lookup.liveDeckAmong(outsider, asked), "only the session's own partners")

                svc.leave(sessionId, initiator)
                assertEquals(emptySet<UUID>(), lookup.liveDeckAmong(partner, asked), "an ended session's deck is not live")
            }
        }

        "the presence watch drops a card no longer valid for the couple, and one dealt over 24 hours ago" {
            runBlocking {
                val (initiator, partner) = linkedCouple()
                val blocked = person("Blocked")
                val stale = person("Stale")
                val kept = person("Kept")
                val mini = person("Mini")
                val svc = service(FixedRanker(listOf(blocked, stale, kept), partnerMinis = mapOf(blocked to mini)))
                val lookup = PsyncPresenceWatchLookup(dataSource)
                val sessionId = svc.dealt(initiator, partner)

                // The OTHER partner blocks a target: the shared deck drops it for both, so does the watch.
                dataSource.p4Exec(
                    "INSERT INTO user_blocks (id, blocker_user_id, blocked_user_id) VALUES (?, ?, ?)",
                    UUID.randomUUID(),
                    initiator,
                    blocked,
                )
                dataSource.p4Exec(
                    "UPDATE psync_session_cards SET dealt_at = now() - interval '25 hours' WHERE session_id = ? AND target_user_id = ?",
                    sessionId,
                    stale,
                )
                assertEquals(setOf(kept), lookup.liveDeckAmong(partner, setOf(blocked, mini, stale, kept)))
            }
        }
    })

private fun DataSource.p4Exec(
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

private fun DataSource.p4Count(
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

/** An active link as production leaves it: one row each way, accepted at the same instant. */
private fun DataSource.p4InsertActiveLink(
    userId: UUID,
    linkedUserId: UUID,
) = p4Exec(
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

private fun DataSource.p4InsertSubscription(
    userId: UUID,
    tier: String,
) = p4Exec(
    """
    INSERT INTO subscriptions (
        id, user_id, platform, external_subscription_id, tier, status, current_period_start, current_period_end
    )
    VALUES (?, ?, 'dev', ?, ?, 'active', now() - interval '1 hour', now() + interval '1 day')
    """.trimIndent(),
    UUID.randomUUID(),
    userId,
    "p4-$userId",
    tier,
)
