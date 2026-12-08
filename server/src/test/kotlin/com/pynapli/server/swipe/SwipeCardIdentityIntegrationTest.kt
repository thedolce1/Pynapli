package com.pynapli.server.swipe

import com.pynapli.server.grid.JdbcGridRepository
import com.pynapli.server.grid.grantTestPlan
import com.pynapli.server.grid.hydrateGridCards
import com.pynapli.server.grid.insertBlock
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.grid.markAgeVerified
import com.pynapli.server.grid.markFacePhotoVerified
import com.pynapli.server.grid.setProfileExperienceLevel
import com.pynapli.server.grid.setProfileGender
import com.pynapli.server.grid.setProfileIntents
import com.pynapli.server.grid.setProfileLifestyleTags
import com.pynapli.server.grid.setProfileLogisticsTags
import com.pynapli.server.grid.setUserCreatedDaysAgo
import com.pynapli.server.profile.JdbcProfileRepository
import com.pynapli.server.safety.JdbcBlockRepository
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.SwipeAction
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import kotlinx.coroutines.runBlocking
import java.sql.Date
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * S2-4b: the Swipe card's identity fields (gender, Fresh, Playing tonight, announced visiting dates) and
 * the peek's tags for "In common". Every field is set and cleared from its source; Tonight and visiting
 * dates show exactly what the Grid shows this viewer (same rules, same viewer gates); the tags are what
 * the profile peek returns this viewer; and a dealt card, a pool-served card and a rewound card agree.
 */
class SwipeCardIdentityIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
    }

    private val viewer = UUID.fromString("00000000-0000-0000-0000-0000004b0001")
    private val target = UUID.fromString("00000000-0000-0000-0000-0000004b0002")
    private val today: LocalDate = LocalDate.now(ZoneOffset.UTC)

    private fun seedPair() {
        dataSource.insertDiscoverableUser(viewer, "Viewer", 35, longitude = -79.38, latitude = 43.65)
        dataSource.insertDiscoverableUser(target, "Target", 34, longitude = -79.381, latitude = 43.651)
    }

    private fun dealt(
        repository: JdbcSwipeRepository = JdbcSwipeRepository(dataSource),
    ): SwipeCardRecord? =
        runBlocking {
            repository
                .queryDeck(
                    viewerUserId = viewer,
                    radiusMeters = 25_000,
                    limit = 20,
                    showEveryone = true,
                ).cards
                .firstOrNull { it.userId == target }
        }

    private fun rewound(): SwipeCardRecord? = dataSource.connection.use { it.findLatestRewindableAction(viewer, radiusMeters = 50_000) }?.card

    private fun gridHydration() = dataSource.connection.use { it.hydrateGridCards(viewer, listOf(target)) }.getValue(target)

    private fun gridTonight(): Boolean = gridHydration().tonightActive

    private fun gridFresh(): Boolean = gridHydration().fresh

    private fun gridVisitingFrom(): LocalDate? =
        runBlocking {
            JdbcGridRepository(dataSource)
                .queryVisitingSoon(viewer, SWIPE_VISITING_SOON_RADIUS_METERS, 60)
                .cards
                .firstOrNull { it.userId == target }
                ?.visitingFrom
        }

    @Test
    fun aDealtCardCarriesEachFieldAndLosesItWhenItsSourceGoes() {
        seedPair()
        dataSource.setProfileGender(target, "woman")
        dataSource.insertTonightSession(target, verifiedOnly = false)
        dataSource.insertTrip(target, today.plusDays(2), today.plusDays(4), announce = true)
        dataSource.markAgeVerified(target)
        dataSource.setProfileLifestyleTags(target, listOf("soft_swap", "same_room"))
        dataSource.setProfileExperienceLevel(target, "experienced")
        dataSource.setProfileLogisticsTags(target, listOf("hosts"))
        dataSource.setProfileIntents(target, listOf("dating"))

        val card = assertNotNull(dealt())
        assertEquals("woman", card.gender)
        // A brand-new account is Fresh, as on the Grid.
        assertTrue(card.fresh)
        assertEquals(gridFresh(), card.fresh)
        assertTrue(card.tonightActive)
        assertEquals(today.plusDays(2), card.visitingFrom)
        assertEquals(today.plusDays(4), card.visitingUntil)
        assertEquals(listOf("soft_swap", "same_room"), card.lifestyleTags)
        assertEquals("experienced", card.experienceLevel)
        assertEquals(listOf("hosts"), card.logisticsTags)
        assertEquals(listOf("dating"), card.intents)

        val dto = SwipeDtoMapper(null).cardToDto(card, "t", false, emptySet())
        assertEquals("woman", dto.gender)
        assertTrue(dto.fresh)
        assertTrue(dto.tonightActive)
        assertEquals(today.plusDays(2).toString(), dto.visitingFrom)
        assertEquals(today.plusDays(4).toString(), dto.visitingUntil)
        assertEquals(listOf("soft_swap", "same_room"), dto.lifestyleTags)
        // The legacy display list is no longer sent.
        assertEquals(emptyList(), dto.tags)

        // Every source goes: an old, inactive account, no session, the trip no longer announced, no tags.
        identitySql("UPDATE profiles SET gender = NULL WHERE user_id = ?", target)
        dataSource.setUserCreatedDaysAgo(target, 10)
        identitySql("DELETE FROM tonight_session_participants WHERE user_id = ?", target)
        identitySql("UPDATE travel_trips SET announce_to_locals = false WHERE user_id = ?", target)
        dataSource.setProfileLifestyleTags(target, emptyList())
        dataSource.setProfileExperienceLevel(target, null)
        dataSource.setProfileLogisticsTags(target, emptyList())
        dataSource.setProfileIntents(target, emptyList())

        val cleared = assertNotNull(dealt())
        assertNull(cleared.gender)
        assertFalse(cleared.fresh)
        assertEquals(gridFresh(), cleared.fresh)
        assertFalse(cleared.tonightActive)
        assertNull(cleared.visitingFrom)
        assertNull(cleared.visitingUntil)
        assertEquals(emptyList(), cleared.lifestyleTags)
        assertNull(cleared.experienceLevel)
        assertEquals(emptyList(), cleared.logisticsTags)
        assertEquals(emptyList(), cleared.intents)
    }

    @Test
    fun aVerifiedOnlySessionShowsOnlyToAPhotoVerifiedViewerExactlyAsTheGridBadge() {
        seedPair()
        dataSource.insertTonightSession(target, verifiedOnly = true)

        assertFalse(gridTonight())
        assertFalse(assertNotNull(dealt()).tonightActive)

        dataSource.markFacePhotoVerified(viewer)
        assertTrue(gridTonight())
        assertTrue(assertNotNull(dealt()).tonightActive)
    }

    @Test
    fun aPausedSessionAndALaterPlanShowNoPillAsOnTheGrid() {
        seedPair()
        val sessionId = dataSource.insertTonightSession(target, verifiedOnly = false)
        identitySql("UPDATE tonight_sessions SET paused_at = now() WHERE id = ?", sessionId)
        assertFalse(gridTonight())
        assertFalse(assertNotNull(dealt()).tonightActive)

        // Planned for later tonight: no pill before it starts (T2), the Grid's rule.
        identitySql(
            "UPDATE tonight_sessions SET paused_at = NULL, status = 'scheduled', starts_at = now() + interval '1 hour' WHERE id = ?",
            sessionId,
        )
        assertFalse(gridTonight())
        assertFalse(assertNotNull(dealt()).tonightActive)
    }

    @Test
    fun aPsyncCardShowsAVerifiedOnlySessionOnlyWhenBothPartnersMaySeeItAndCarriesNoTags() {
        seedPair()
        val coViewer = UUID.fromString("00000000-0000-0000-0000-0000004b0003")
        dataSource.insertDiscoverableUser(coViewer, "Co-viewer", 36, longitude = -79.38, latitude = 43.65)
        dataSource.insertTonightSession(target, verifiedOnly = true)
        dataSource.markAgeVerified(target)
        dataSource.setProfileLifestyleTags(target, listOf("full_swap"))
        dataSource.setProfileIntents(target, listOf("dating"))

        fun psync(): SwipeCardIdentity =
            dataSource.connection
                .use { it.hydrateSwipeCardIdentity(viewer, listOf(target), coViewerUserId = coViewer) }
                .getValue(target)

        dataSource.markFacePhotoVerified(viewer)
        // One partner verified is not enough: the snapshot is shown to both.
        assertFalse(psync().tonightActive)
        dataSource.markFacePhotoVerified(coViewer)
        assertTrue(psync().tonightActive)
        // In common is per viewer: no tags on a Psync card.
        assertEquals(emptyList(), psync().lifestyleTags)
        assertEquals(emptyList(), psync().intents)
        assertNull(psync().experienceLevel)
    }

    @Test
    fun aMemberOffTheGridShowsNoPillOnSwipe() {
        seedPair()
        dataSource.insertTonightSession(target, verifiedOnly = false)
        assertTrue(assertNotNull(dealt()).tonightActive)

        // Still dealt on Swipe, but off the Grid: the Tonight feed would never list their session.
        identitySql("UPDATE discovery_settings SET grid_visible = false WHERE user_id = ?", target)
        assertFalse(assertNotNull(dealt()).tonightActive)
    }

    @Test
    fun aSessionKeptOffTheMapShowsNoPillOnSwipeAndNoGridBadge() {
        seedPair()
        val sessionId = dataSource.insertTonightSession(target, verifiedOnly = false)
        assertTrue(gridTonight())
        assertTrue(assertNotNull(dealt()).tonightActive)

        identitySql("UPDATE tonight_sessions SET map_visible = false WHERE id = ?", sessionId)
        assertFalse(gridTonight())
        assertFalse(assertNotNull(dealt()).tonightActive)
    }

    @Test
    fun aScheduledSessionShowsItsPillFromItsStartAsOnTheGrid() {
        seedPair()
        val sessionId = dataSource.insertTonightSession(target, verifiedOnly = false)
        // Planned, already started, not yet flipped to active by the worker.
        identitySql(
            "UPDATE tonight_sessions SET status = 'scheduled', started_at = NULL, starts_at = now() - interval '1 minute' WHERE id = ?",
            sessionId,
        )
        assertTrue(gridTonight())
        assertTrue(assertNotNull(dealt()).tonightActive)
    }

    @Test
    fun anAnnouncedTripShowsAtTwentyKilometresButNotAtThirty() {
        seedPair()
        // The viewer is at 43.65, -79.38; 0.18 degrees of latitude is about 20 km, 0.27 about 30 km.
        val tripId = dataSource.insertTrip(target, today.plusDays(2), today.plusDays(3), announce = true)
        identitySql("UPDATE travel_trips SET latitude = 43.83 WHERE id = ?", tripId)
        assertEquals(today.plusDays(2), assertNotNull(dealt()).visitingFrom)

        identitySql("UPDATE travel_trips SET latitude = 43.92 WHERE id = ?", tripId)
        assertNull(assertNotNull(dealt()).visitingFrom)
    }

    @Test
    fun visitingDatesFollowTheGridsVisitingSoonRuleAndGates() {
        seedPair()
        val tripId = dataSource.insertTrip(target, today.plusDays(3), today.plusDays(5), announce = true)
        assertEquals(today.plusDays(3), gridVisitingFrom())
        assertEquals(today.plusDays(3), assertNotNull(dealt()).visitingFrom)

        // Beyond the 14-day window: neither shows it.
        identitySql("UPDATE travel_trips SET starts_on = current_date + 20, ends_on = current_date + 22 WHERE id = ?", tripId)
        assertNull(gridVisitingFrom())
        assertNull(assertNotNull(dealt()).visitingFrom)

        // Landing far from the viewer's area: neither shows it.
        identitySql(
            "UPDATE travel_trips SET starts_on = current_date + 3, ends_on = current_date + 5, " +
                "latitude = 45.5, longitude = -73.57 WHERE id = ?",
            tripId,
        )
        assertNull(gridVisitingFrom())
        assertNull(assertNotNull(dealt()).visitingFrom)

        // Back here, but hidden from the Grid: the Grid would never list the trip, so the card doesn't either.
        identitySql("UPDATE travel_trips SET latitude = 43.65, longitude = -79.38 WHERE id = ?", tripId)
        identitySql("UPDATE discovery_settings SET grid_visible = false WHERE user_id = ?", target)
        assertNull(gridVisitingFrom())
        val hidden = assertNotNull(dealt())
        assertNull(hidden.visitingFrom)
        assertNull(hidden.visitingUntil)
    }

    @Test
    fun theTagsAreExactlyWhatThePeekReturnsThisViewer() {
        seedPair()
        dataSource.markAgeVerified(target)
        dataSource.setProfileLifestyleTags(target, listOf("full_swap", "separate_room", "enm"))
        dataSource.setProfileExperienceLevel(target, "some_experience")
        dataSource.setProfileLogisticsTags(target, listOf("travels", "hotel_friendly"))
        dataSource.setProfileIntents(target, listOf("events"))

        val card = assertNotNull(dealt())
        val peek = assertNotNull(runBlocking { JdbcProfileRepository(dataSource).getPublicProfile(viewer, target) })
        // The lifestyle age gate is on write (ProfileService.updateProfile); the peek has no read gate, and
        // the card sends exactly what it sends.
        assertEquals(peek.lifestyleTags, card.lifestyleTags)
        assertEquals(peek.experienceLevel, card.experienceLevel)
        assertEquals(peek.logisticsTags, card.logisticsTags)
        assertEquals(peek.intents, card.intents)
        assertEquals(listOf("full_swap", "separate_room", "enm"), card.lifestyleTags)
    }

    // Regression guard: blocks are deck and rewind exclusions upstream of the identity hydration.
    @Test
    fun regressionGuardABlockedPersonIsNeitherDealtNorRewound() {
        seedPair()
        dataSource.insertTonightSession(target, verifiedOnly = false)
        val service = SwipeService(repository = JdbcSwipeRepository(dataSource), blockRepository = JdbcBlockRepository(dataSource))

        fun dealtByService() =
            runBlocking {
                service
                    .queryDeck(viewer, SwipeDeckRequestDto(radiusMeters = 25_000, limit = 20, showEveryone = true))
                    .items
                    .firstOrNull { it.userId == target.toString() }
            }

        assertTrue(assertNotNull(dealtByService()).tonightActive)

        // Blocked before any swipe: not dealt, so no pill or any other field reaches the viewer.
        dataSource.insertBlock(blockerUserId = target, blockedUserId = viewer)
        assertNull(dealtByService())

        // A pass recorded while blocked is not rewound; it comes back once the block is lifted.
        runBlocking { JdbcSwipeRepository(dataSource).recordSwipeAction(UUID.randomUUID(), viewer, target, SwipeAction.PASS) }
        assertNull(rewound())
        identitySql("DELETE FROM user_blocks WHERE blocker_user_id = ?", target)
        assertTrue(assertNotNull(rewound()).tonightActive)
    }

    @Test
    fun aDealtCardAPoolServedCardAndARewoundCardAgree() {
        seedPair()
        dataSource.setProfileGender(target, "man")
        dataSource.insertTonightSession(target, verifiedOnly = false)
        dataSource.insertTrip(target, today.plusDays(1), today.plusDays(1), announce = true)
        dataSource.markAgeVerified(target)
        dataSource.setProfileLifestyleTags(target, listOf("soft_swap"))
        dataSource.setProfileExperienceLevel(target, "new_to_lifestyle")
        dataSource.setProfileLogisticsTags(target, listOf("hosts"))
        dataSource.setProfileIntents(target, listOf("chat_first"))

        val uncached = assertNotNull(dealt()).identity()
        val pool = CountingPoolCache(InMemorySwipeCandidatePoolCache(Duration.ofMinutes(5), maxEntries = 16))
        val pooled = assertNotNull(dealt(JdbcSwipeRepository(dataSource, candidatePoolCache = pool))).identity()
        // The pooled deck really went through the shared pool.
        assertTrue(pool.loads.get() > 0)
        runBlocking { JdbcSwipeRepository(dataSource).recordSwipeAction(UUID.randomUUID(), viewer, target, SwipeAction.LIKE) }
        val rewoundIdentity = assertNotNull(rewound()).identity()

        assertEquals("man", uncached.gender)
        assertTrue(uncached.tonightActive)
        assertEquals(today.plusDays(1), uncached.visitingFrom)
        assertEquals(uncached, pooled)
        assertEquals(uncached, rewoundIdentity)
    }

    private fun SwipeCardRecord.identity(): SwipeCardIdentity =
        SwipeCardIdentity(
            gender = gender,
            fresh = fresh,
            tonightActive = tonightActive,
            visitingFrom = visitingFrom,
            visitingUntil = visitingUntil,
            lifestyleTags = lifestyleTags,
            experienceLevel = experienceLevel,
            logisticsTags = logisticsTags,
            intents = intents,
        )

    private fun identitySql(
        statement: String,
        vararg params: Any,
    ) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(statement).use { prepared ->
                params.forEachIndexed { index, value -> prepared.setObject(index + 1, value) }
                prepared.executeUpdate()
            }
        }
    }
}

/** A live Tonight session owned by [userId] (as the Grid fixture), optionally verified-only (T2). */
private fun DataSource.insertTonightSession(
    userId: UUID,
    verifiedOnly: Boolean,
): UUID {
    val sessionId = UUID.randomUUID()
    connection.use { connection ->
        connection
            .prepareStatement(
                """
                INSERT INTO tonight_sessions (
                    id, created_by_user_id, mode, intent, host_mode, map_visible, verified_only,
                    status, created_at, started_at, expires_at
                )
                VALUES (?, ?, 'solo', 'solo', 'public_meet_first', true, ?,
                        'active', now() - interval '1 minute', now() - interval '1 minute', now() + interval '2 hours')
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, sessionId)
                statement.setObject(2, userId)
                statement.setBoolean(3, verifiedOnly)
                statement.executeUpdate()
            }
        connection
            .prepareStatement(
                """
                INSERT INTO tonight_session_participants (session_id, user_id, role, approval_status, approved_at)
                VALUES (?, ?, 'owner', 'approved', now() - interval '1 minute')
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, sessionId)
                statement.setObject(2, userId)
                statement.executeUpdate()
            }
    }
    return sessionId
}

/** An announced (or not) planned trip into Toronto, the viewer's area, unless moved. */
private fun DataSource.insertTrip(
    userId: UUID,
    startsOn: LocalDate,
    endsOn: LocalDate,
    announce: Boolean,
): UUID {
    grantTestPlan(userId, "select")
    val tripId = UUID.randomUUID()
    connection.use { connection ->
        connection
            .prepareStatement(
                """
                INSERT INTO travel_trips (id, user_id, city, latitude, longitude, starts_on, ends_on, timezone, announce_to_locals)
                VALUES (?, ?, 'Toronto', 43.65, -79.38, ?, ?, 'UTC', ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, tripId)
                statement.setObject(2, userId)
                statement.setDate(3, Date.valueOf(startsOn))
                statement.setDate(4, Date.valueOf(endsOn))
                statement.setBoolean(5, announce)
                statement.executeUpdate()
            }
    }
    return tripId
}
