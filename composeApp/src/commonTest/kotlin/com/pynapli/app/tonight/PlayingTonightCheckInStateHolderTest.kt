package com.pynapli.app.tonight

import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.SuggestTonightVenueRequestDto
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Tonight T4c: the venue check-in half of [PlayingTonightStateHolder]. */
class PlayingTonightCheckInStateHolderTest {
    private fun session(
        mode: String = "solo",
        status: String = "active",
        checkIn: TonightCheckInUi? = null,
        precision: String = "zone",
    ): TonightSessionUi =
        TonightSessionUi(
            id = "s1",
            mode = mode,
            intent = TonightIntent.fromServer(if (mode == "together") "together" else "solo"),
            intentRaw = if (mode == "together") "together" else "solo",
            hostMode = "public_meet_first",
            status = status,
            expiresAt = "2026-12-02T02:00:00Z",
            locationPrecision = precision,
            checkIn = checkIn,
        )

    private fun checkIn(
        status: String = "live",
        needsYourApproval: Boolean = false,
    ): TonightCheckInUi =
        TonightCheckInUi(
            venueId = "v1",
            venueName = "Club Velvet",
            venueCityName = "Lyon",
            status = status,
            visibleFrom = "2026-12-01T22:40:00Z",
            hardExpiresAt = "2026-12-02T04:00:00Z",
            needsYourApproval = needsYourApproval,
        )

    private class Rig(
        val repository: CheckInTonightRepository,
        val holder: PlayingTonightStateHolder,
        val heartbeat: MutableList<Boolean>,
    )

    private fun rig(
        current: TonightSessionUi?,
        travelling: Boolean = false,
    ): Rig {
        val repository = CheckInTonightRepository(current)
        val heartbeat = mutableListOf<Boolean>()
        val holder =
            PlayingTonightStateHolder(
                repository,
                locationHeartbeat = { heartbeat += it },
                isTravelling = { travelling },
                placeSessionToken = { "token-1" },
            )
        return Rig(repository, holder, heartbeat)
    }

    @Test
    fun checkingInStoresTheCheckInAndTurnsTheHeartbeatOn() =
        runTest {
            val rig = rig(session())
            rig.holder.load()
            assertFalse(rig.heartbeat.last(), "no check-in yet: no heartbeat")

            rig.repository.checkInResult = session(checkIn = checkIn())
            val accepted = rig.holder.checkIn("v1", "30")

            assertTrue(accepted)
            assertEquals("v1" to "30", rig.repository.checkedIn)
            assertEquals(
                "v1",
                rig.holder.state.value.currentSession
                    ?.checkIn
                    ?.venueId,
            )
            assertTrue(rig.heartbeat.last(), "heartbeat on while checked in")
            assertNull(rig.holder.state.value.venue.message)
        }

    @Test
    fun theHeartbeatAlsoRunsWhileThePickerOrConfirmationIsOpen() =
        runTest {
            val rig = rig(session())
            rig.holder.load()
            rig.holder.setVenueFlowOpen(true)
            assertTrue(rig.heartbeat.last(), "checking in needs a fresh location")
            rig.holder.loadVenues()
            assertTrue(rig.heartbeat.last(), "a state write while open keeps it on")
            rig.holder.setVenueFlowOpen(false)
            assertFalse(rig.heartbeat.last())
        }

    @Test
    fun aPendingPartnerCheckInAlsoKeepsTheHeartbeatOn() =
        runTest {
            val rig = rig(session(mode = "together", checkIn = checkIn(status = "pending_partner")))
            rig.holder.load()
            assertTrue(rig.heartbeat.last())
        }

    @Test
    fun refusalsBecomeHonestCopy() =
        runTest {
            val cases =
                mapOf(
                    "TONIGHT_CHECK_IN_LOCATION_STALE" to "We're still updating your location. Try again in a few minutes.",
                    "TONIGHT_VENUE_TOO_FAR" to "You need to be at the venue to check in.",
                    "TONIGHT_CHECK_IN_COOLDOWN" to "You checked in recently. Try again a little later.",
                    "RATE_LIMITED" to "You've checked in a lot today. Try again tomorrow.",
                    "TONIGHT_CHECK_IN_UNAVAILABLE" to "Check-in isn't available right now (incognito or account limits).",
                )
            cases.forEach { (code, copy) ->
                val rig = rig(session())
                rig.holder.load()
                rig.repository.checkInError = AppError(code, "server text naming Club Velvet")
                assertFalse(rig.holder.checkIn("v1", "15"))
                assertEquals(copy, rig.holder.state.value.venue.message, code)
                assertFalse(rig.heartbeat.last())
                // Nothing reaches the screen-level chips, and never the server's words.
                assertNull(rig.holder.state.value.errorMessage)
            }
        }

    @Test
    fun aStaleRefusalWhileTravellingSaysTravelBlocksCheckIn() =
        runTest {
            val rig = rig(session(), travelling = true)
            rig.holder.load()
            rig.repository.checkInError = AppError("TONIGHT_CHECK_IN_LOCATION_STALE", "stale")
            rig.holder.checkIn("v1", "15")
            assertEquals(
                "We're still updating your location. Try again in a few minutes. Check-in isn't available while Travel is on.",
                rig.holder.state.value.venue.message,
            )
        }

    @Test
    fun anUnverifiedRefusalAsksForPhotoVerification() =
        runTest {
            val rig = rig(session())
            rig.holder.load()
            rig.repository.checkInError = AppError("TONIGHT_CHECK_IN_VERIFICATION_REQUIRED", "verify")
            rig.holder.checkIn("v1", "15")
            assertTrue(rig.holder.state.value.venue.verificationRequired)
        }

    @Test
    fun checkingOutClearsTheCheckInRosterAndHeartbeat() =
        runTest {
            val rig = rig(session(checkIn = checkIn()))
            rig.holder.load()
            rig.repository.roster = listOf(rosterItem("r1"))
            rig.holder.loadRoster()
            assertEquals(1, rig.holder.state.value.venue.roster.size)

            rig.repository.checkOutResult = session()
            rig.holder.checkOut()

            assertTrue(rig.repository.checkedOut)
            assertNull(
                rig.holder.state.value.currentSession
                    ?.checkIn,
            )
            assertTrue(
                rig.holder.state.value.venue.roster
                    .isEmpty(),
                "the roster goes with the check-in",
            )
            assertFalse(rig.heartbeat.last())
        }

    @Test
    fun aFailedCheckOutPutsTheTruthBack() =
        runTest {
            val rig = rig(session(checkIn = checkIn()))
            rig.holder.load()
            rig.repository.checkOutError = AppError("NETWORK", "offline")
            rig.holder.checkOut()
            assertNotNull(
                rig.holder.state.value.currentSession
                    ?.checkIn,
            )
            assertEquals("Couldn't check out. Check your connection and try again.", rig.holder.state.value.errorMessage)
            assertTrue(rig.heartbeat.last())
        }

    @Test
    fun aCheckOutWithNoConnectionAtAllPutsTheCheckInBackToRetry() =
        runTest {
            val rig = rig(session(checkIn = checkIn()))
            rig.holder.load()
            // Both the check-out and the refetch fail (no signal in the club).
            rig.repository.checkOutError = AppError("NETWORK", "offline")
            rig.repository.loadCurrentError = AppError("NETWORK", "offline")
            rig.holder.checkOut()
            assertNotNull(
                rig.holder.state.value.currentSession
                    ?.checkIn,
                "never shown as checked out when it may not be",
            )
            assertEquals("Couldn't check out. Check your connection and try again.", rig.holder.state.value.errorMessage)
        }

    @Test
    fun theShareSwitchIsPutBackWhenNothingCanBeReached() =
        runTest {
            val rig = rig(session(checkIn = checkIn().copy(shareVenueWithPartner = true)))
            rig.holder.load()
            rig.repository.shareError = AppError("NETWORK", "offline")
            rig.repository.loadCurrentError = AppError("NETWORK", "offline")
            rig.holder.setShareVenueWithPartner(false)
            assertEquals(
                true,
                rig.holder.state.value.currentSession
                    ?.checkIn
                    ?.shareVenueWithPartner,
            )
        }

    @Test
    fun quickExitClearsTheCheckInAndStopsTheHeartbeat() =
        runTest {
            val rig = rig(session(checkIn = checkIn()))
            rig.holder.load()
            rig.repository.quickExitClears = true
            rig.holder.quickExit()
            assertNull(rig.holder.state.value.currentSession)
            assertTrue(
                rig.holder.state.value.venue.roster
                    .isEmpty(),
            )
            assertFalse(rig.heartbeat.last())
        }

    @Test
    fun endingTheSessionStopsTheHeartbeat() =
        runTest {
            val rig = rig(session(checkIn = checkIn()))
            rig.holder.load()
            rig.holder.endCurrentSession()
            assertNull(rig.holder.state.value.currentSession)
            assertFalse(rig.heartbeat.last())
        }

    @Test
    fun signOutForgetsTheCheckIn() =
        runTest {
            val rig = rig(session(checkIn = checkIn()))
            rig.holder.load()
            rig.holder.clearForSignOut()
            assertNull(rig.holder.state.value.currentSession)
            assertFalse(rig.heartbeat.last())
        }

    @Test
    fun thePartnerApprovesAPendingCheckIn() =
        runTest {
            val rig = rig(session(mode = "together", checkIn = checkIn(status = "pending_partner", needsYourApproval = true)))
            rig.holder.load()
            rig.repository.approveResult = session(mode = "together", checkIn = checkIn())

            assertTrue(rig.holder.approveCheckIn())

            assertTrue(rig.repository.approved)
            assertEquals(
                "live",
                rig.holder.state.value.currentSession
                    ?.checkIn
                    ?.status,
            )
            assertTrue(rig.heartbeat.last())
        }

    @Test
    fun aRefusedApprovalIsSaidOnTheScreenWithoutTheVenue() =
        runTest {
            val rig = rig(session(mode = "together", checkIn = checkIn(status = "pending_partner", needsYourApproval = true)))
            rig.holder.load()
            rig.repository.approveError = AppError("TONIGHT_VENUE_TOO_FAR", "Club Velvet is too far")
            assertFalse(rig.holder.approveCheckIn())
            assertEquals("You need to be at the venue to check in.", rig.holder.state.value.errorMessage)
        }

    @Test
    fun thePartnerDeclinesAPendingCheckIn() =
        runTest {
            val rig = rig(session(mode = "together", checkIn = checkIn(status = "pending_partner", needsYourApproval = true)))
            rig.holder.load()
            rig.repository.declineResult = session(mode = "together")

            rig.holder.declineCheckIn()

            assertTrue(rig.repository.declined)
            assertNull(
                rig.holder.state.value.currentSession
                    ?.checkIn,
            )
            assertFalse(rig.heartbeat.last())
        }

    @Test
    fun theProposerHearsTheAnswerWithoutTheVenueName() =
        runTest {
            val rig = rig(session(mode = "together", checkIn = checkIn(status = "pending_partner")))
            rig.holder.load()
            rig.repository.current = session(mode = "together")
            rig.holder.refreshSession()
            val notice = rig.holder.state.value.notice
            assertEquals("Tonight's session is staying as it was.", notice)
            assertFalse(notice.orEmpty().contains("Velvet"))
        }

    @Test
    fun venueShareToggleIsSent() =
        runTest {
            val rig = rig(session(checkIn = checkIn()))
            rig.holder.load()
            rig.repository.shareResult = session(checkIn = checkIn().copy(shareVenueWithPartner = true))
            rig.holder.setShareVenueWithPartner(true)
            assertEquals(true, rig.repository.sharedVenue)
            assertEquals(
                true,
                rig.holder.state.value.currentSession
                    ?.checkIn
                    ?.shareVenueWithPartner,
            )
        }

    @Test
    fun theRosterIsReadOnlyForTheVenueCheckedInAt() =
        runTest {
            val rig = rig(session(checkIn = checkIn()))
            rig.holder.load()
            rig.repository.roster = listOf(rosterItem("r1"), rosterItem("r2"))
            rig.holder.loadRoster()
            assertEquals("v1", rig.repository.rosterVenueId)
            assertEquals(
                listOf("r1", "r2"),
                rig.holder.state.value.venue.roster
                    .map { it.sessionId },
            )
        }

    @Test
    fun noRosterWithoutACheckIn() =
        runTest {
            val rig = rig(session())
            rig.holder.load()
            rig.holder.loadRoster()
            assertNull(rig.repository.rosterVenueId)
        }

    @Test
    fun venuesLoadWithTheirAttributionAndReportClosedThanksNeutrally() =
        runTest {
            val rig = rig(session())
            rig.holder.load()
            rig.holder.loadVenues()
            val venue = rig.holder.state.value.venue
            assertEquals(listOf("v1"), venue.venues.map { it.venueId })
            assertEquals("(c) OpenStreetMap contributors (ODbL)", venue.attribution)

            rig.holder.reportVenueClosed("v1")
            assertEquals("Thanks. We'll take a look.", rig.holder.state.value.venue.message)
            assertTrue("v1" in rig.holder.state.value.venue.reportedClosed)
        }

    @Test
    fun aSuggestionCarriesThePlaceIdAndNoCoordinates() =
        runTest {
            val rig = rig(session())
            rig.holder.searchSuggestCities("Lyo")
            assertEquals("token-1", rig.repository.placeToken)
            assertEquals(
                listOf("p1"),
                rig.holder.state.value.venue.placeOptions
                    .map { it.placeId },
            )

            val sent = rig.holder.suggestVenue(" Le Club ", "p1", "lifestyle_bar", " ", "Opens at 22")
            assertTrue(sent)
            val request = rig.repository.suggested!!
            assertEquals("Le Club", request.name)
            assertEquals("p1", request.cityPlaceId)
            assertNull(request.website)
            assertNull(request.osmUrl)
        }

    private fun rosterItem(id: String): TonightFeedItemUi =
        TonightFeedItemUi(
            sessionId = id,
            userId = "user-$id",
            displayName = "User $id",
            thumbnailUrl = null,
            online = true,
            intent = TonightIntent.Solo,
            intentRaw = "solo",
            hostMode = "public_meet_first",
            note = null,
            photoUrl = null,
            distanceLabel = null,
            distanceMeters = null,
            zoneKey = null,
            linkedPartner = null,
        )
}

/** T4c fake: the check-in routes answer what each test sets and record what was sent. */
private class CheckInTonightRepository(
    var current: TonightSessionUi?,
) : TonightRepository {
    var checkedIn: Pair<String, String>? = null
    var checkInResult: TonightSessionUi? = null
    var checkInError: AppError? = null
    var checkedOut = false
    var checkOutResult: TonightSessionUi? = null
    var checkOutError: AppError? = null
    var approved = false
    var approveResult: TonightSessionUi? = null
    var approveError: AppError? = null
    var declined = false
    var declineResult: TonightSessionUi? = null
    var sharedVenue: Boolean? = null
    var shareResult: TonightSessionUi? = null
    var shareError: AppError? = null
    var loadCurrentError: AppError? = null
    var roster: List<TonightFeedItemUi> = emptyList()
    var rosterVenueId: String? = null
    var quickExitClears = false
    var placeToken: String? = null
    var suggested: SuggestTonightVenueRequestDto? = null

    override suspend fun loadFeed(
        radiusMeters: Int,
        intent: String?,
    ): AppResult<List<TonightFeedItemUi>> = AppResult.Success(emptyList())

    override suspend fun loadCurrentSession(): AppResult<TonightSessionUi?> = loadCurrentError?.let { AppResult.Failure(it) } ?: AppResult.Success(current)

    override suspend fun loadProfilePhotos(): AppResult<List<TonightPhotoOptionUi>> = AppResult.Success(emptyList())

    override suspend fun propose(request: com.pynapli.shared.network.dto.ProposeTonightSessionRequestDto): AppResult<TonightSessionUi> = AppResult.Success(current!!)

    override suspend fun approve(sessionId: String): AppResult<TonightSessionUi> = AppResult.Success(current!!)

    override suspend fun decline(sessionId: String): AppResult<TonightSessionUi> = AppResult.Success(current!!)

    override suspend fun endSession(sessionId: String): AppResult<TonightSessionUi> {
        val ended = current!!.copy(status = "ended", checkIn = null)
        current = null
        return AppResult.Success(ended)
    }

    override suspend fun quickExit(): AppResult<Unit> {
        if (quickExitClears) current = null
        return AppResult.Success(Unit)
    }

    override suspend fun nearbyVenues(): AppResult<TonightVenueListUi> =
        AppResult.Success(
            TonightVenueListUi(
                items =
                    listOf(
                        TonightVenueUi(
                            venueId = "v1",
                            name = "Club Velvet",
                            kind = "swinger_club",
                            cityName = "Lyon",
                            distanceLabel = "1.0 km",
                            distanceBucketMeters = 1_000,
                            crowd = "3+",
                        ),
                    ),
                attribution = "(c) OpenStreetMap contributors (ODbL)",
            ),
        )

    override suspend fun checkIn(
        venueId: String,
        delay: String,
    ): AppResult<TonightSessionUi?> {
        checkedIn = venueId to delay
        checkInError?.let { return AppResult.Failure(it) }
        current = checkInResult
        return AppResult.Success(checkInResult)
    }

    override suspend fun checkOut(): AppResult<TonightSessionUi?> {
        checkedOut = true
        checkOutError?.let { return AppResult.Failure(it) }
        current = checkOutResult
        return AppResult.Success(checkOutResult)
    }

    override suspend fun approveCheckIn(): AppResult<TonightSessionUi?> {
        approved = true
        approveError?.let { return AppResult.Failure(it) }
        current = approveResult
        return AppResult.Success(approveResult)
    }

    override suspend fun declineCheckIn(): AppResult<TonightSessionUi?> {
        declined = true
        current = declineResult
        return AppResult.Success(declineResult)
    }

    override suspend fun updateCheckInShare(shareVenueWithPartner: Boolean): AppResult<TonightSessionUi?> {
        sharedVenue = shareVenueWithPartner
        shareError?.let { return AppResult.Failure(it) }
        current = shareResult
        return AppResult.Success(shareResult)
    }

    override suspend fun venueRoster(venueId: String): AppResult<List<TonightFeedItemUi>> {
        rosterVenueId = venueId
        return AppResult.Success(roster)
    }

    override suspend fun reportVenueClosed(venueId: String): AppResult<Unit> = AppResult.Success(Unit)

    override suspend fun suggestVenue(request: SuggestTonightVenueRequestDto): AppResult<Unit> {
        suggested = request
        return AppResult.Success(Unit)
    }

    override suspend fun searchPlaces(
        query: String,
        sessionToken: String,
    ): AppResult<TonightPlaceSearchUi> {
        placeToken = sessionToken
        return AppResult.Success(TonightPlaceSearchUi(items = listOf(TonightPlaceOptionUi("p1", "Lyon", "France")), attribution = null))
    }
}
