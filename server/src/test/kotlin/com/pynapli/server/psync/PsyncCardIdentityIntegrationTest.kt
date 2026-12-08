package com.pynapli.server.psync

import com.pynapli.server.contactblocks.ContactBlockTestGraph
import com.pynapli.server.grid.grantTestPlan
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.swipe.SwipeDeckTokenCodec
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import kotlinx.coroutines.runBlocking
import java.sql.Date
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * S2-4b review, through the real Psync path (the couple ranker and PsyncDeckCoordinator against the JDBC
 * repository): a Psync card is a stored snapshot, so its Playing tonight pill is re-checked on every deck
 * read (a pause drops it at once), and a Psync card never carries announced visiting dates, which the
 * trip rule would read from one partner's area only.
 */
class PsyncCardIdentityIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private lateinit var graph: ContactBlockTestGraph

    private val initiator = UUID.fromString("00000000-0000-0000-0000-0000004b1001")
    private val partner = UUID.fromString("00000000-0000-0000-0000-0000004b1002")
    private val target = UUID.fromString("00000000-0000-0000-0000-0000004b1003")
    private val today: LocalDate = LocalDate.now(ZoneOffset.UTC)

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
        graph = ContactBlockTestGraph(dataSource)
    }

    @Test
    fun aPsyncCardDropsThePillOnReadOnceTheSessionPausesAndNeverCarriesVisitingDates() =
        runBlocking {
            dataSource.insertDiscoverableUser(initiator, "Initiator", 35, longitude = -79.38, latitude = 43.65)
            dataSource.insertDiscoverableUser(partner, "Partner", 34, longitude = -79.381, latitude = 43.65)
            dataSource.insertDiscoverableUser(target, "Target", 33, longitude = -79.382, latitude = 43.651)
            val sessionId = insertLiveTonightSession(target)
            insertAnnouncedTripHere(target)

            var stored: List<PsyncSessionCard> = emptyList()
            val jdbc = JdbcPsyncSessionRepository(dataSource)
            val repository =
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

                    // P-1: named, not left to `by`, so the fake always answers the deck's drop check.
                    override suspend fun invalidDeckTargets(
                        partnerUserIds: List<UUID>,
                        targetUserIds: List<UUID>,
                    ): Set<UUID> = jdbc.invalidDeckTargets(partnerUserIds, targetUserIds)

                    override suspend fun activateWithDeck(
                        sessionId: UUID,
                        deckSessionId: UUID,
                        cards: List<PsyncSessionCard>,
                        now: Instant,
                        setupVersion: Int?,
                    ): PsyncSessionRepository.MutateOutcome {
                        stored = cards
                        return PsyncSessionRepository.MutateOutcome.InvalidState
                    }

                    override suspend fun listDeckCards(sessionId: UUID): List<PsyncSessionCard> = stored

                    override suspend fun listActionsForActor(
                        sessionId: UUID,
                        actorUserId: UUID,
                    ): List<PsyncSessionAction> = emptyList()
                }
            val coordinator =
                PsyncDeckCoordinator(
                    repository = repository,
                    deckGenerator = SwipeServicePsyncDeckGenerator(graph.swipe),
                    blockRepository = null,
                    hiddenProfileRepository = null,
                    presenceService = null,
                    mediaAssetUrlResolver = null,
                    deckTokenCodec = SwipeDeckTokenCodec("test-psync-secret"),
                    clock = Clock.systemUTC(),
                )

            coordinator.activateWithGeneratedDeck(PSYNC_SESSION_ID, session(started = false))
            val dealt = assertNotNull(stored.firstOrNull { it.targetUserId == target }, "the target is dealt").snapshot
            assertTrue(dealt.tonightActive, "dealt with the pill")
            assertNull(dealt.visitingFrom, "no visiting dates on a Psync card")
            assertNull(dealt.visitingUntil)

            fun readCard() =
                runBlocking {
                    coordinator
                        .buildDeckResponse(session(started = true), initiator)
                        .cards
                        .map { it.card }
                        .first { it.userId == target.toString() }
                }

            assertTrue(readCard().tonightActive, "still live on read")

            // A snapshot stored with dates (an older deal) still reads without them.
            stored = stored.map { it.copy(snapshot = it.snapshot.copy(visitingFrom = today.toString(), visitingUntil = today.toString())) }
            assertNull(readCard().visitingFrom)
            assertNull(readCard().visitingUntil)

            // The target pauses: the stored snapshot still says tonightActive, the read must not.
            runSql("UPDATE tonight_sessions SET paused_at = now() WHERE id = ?", sessionId)
            assertTrue(stored.first { it.targetUserId == target }.snapshot.tonightActive)
            assertFalse(readCard().tonightActive, "a pause drops the pill at once")
        }

    private fun session(started: Boolean): PsyncSession {
        val now = Instant.now()
        return PsyncSession(
            id = PSYNC_SESSION_ID,
            partnerLinkId = UUID.randomUUID(),
            initiatorUserId = initiator,
            status = PSYNC_STATUS_READY,
            filters = SwipeDeckRequestDto(radiusMeters = 25_000, limit = 20, showEveryone = true),
            deckSize = 20,
            deckSessionId = if (started) UUID.randomUUID() else null,
            createdAt = now,
            startedAt = if (started) now else null,
            expiresAt = now + Duration.ofHours(1),
            endedAt = null,
            participants =
                listOf(
                    PsyncSessionParticipant(initiator, PSYNC_ROLE_INITIATOR, PSYNC_CONSENT_ACCEPTED, approved = true, started = true),
                    PsyncSessionParticipant(partner, PSYNC_ROLE_PARTNER, PSYNC_CONSENT_ACCEPTED, approved = true, started = true),
                ),
        )
    }

    private fun insertLiveTonightSession(userId: UUID): UUID {
        val sessionId = UUID.randomUUID()
        runSql(
            """
            INSERT INTO tonight_sessions (
                id, created_by_user_id, mode, intent, host_mode, map_visible,
                status, created_at, started_at, expires_at
            )
            VALUES (?, ?, 'solo', 'solo', 'public_meet_first', true,
                    'active', now() - interval '1 minute', now() - interval '1 minute', now() + interval '2 hours')
            """.trimIndent(),
            sessionId,
            userId,
        )
        runSql(
            """
            INSERT INTO tonight_session_participants (session_id, user_id, role, approval_status, approved_at)
            VALUES (?, ?, 'owner', 'approved', now() - interval '1 minute')
            """.trimIndent(),
            sessionId,
            userId,
        )
        return sessionId
    }

    /** An announced trip into the initiator's own area, which a plain Swipe card would show as dates. */
    private fun insertAnnouncedTripHere(userId: UUID) {
        dataSource.grantTestPlan(userId, "select")
        runSql(
            """
            INSERT INTO travel_trips (id, user_id, city, latitude, longitude, starts_on, ends_on, timezone, announce_to_locals)
            VALUES (?, ?, 'Toronto', 43.65, -79.38, ?, ?, 'UTC', true)
            """.trimIndent(),
            UUID.randomUUID(),
            userId,
            Date.valueOf(today.plusDays(2)),
            Date.valueOf(today.plusDays(3)),
        )
    }

    private fun runSql(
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

    private companion object {
        val PSYNC_SESSION_ID: UUID = UUID.fromString("00000000-0000-0000-0000-0000004b10ff")
    }
}
