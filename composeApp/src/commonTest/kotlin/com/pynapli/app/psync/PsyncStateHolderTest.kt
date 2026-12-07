package com.pynapli.app.psync

import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.CurrentPsyncSessionDto
import com.pynapli.shared.network.dto.LinkedPartnerMiniDto
import com.pynapli.shared.network.dto.PresenceDeltaDto
import com.pynapli.shared.network.dto.PsyncActionResponseDto
import com.pynapli.shared.network.dto.PsyncDeckCardDto
import com.pynapli.shared.network.dto.PsyncDeckResponseDto
import com.pynapli.shared.network.dto.PsyncParticipantDto
import com.pynapli.shared.network.dto.PsyncRecapDto
import com.pynapli.shared.network.dto.PsyncSessionDto
import com.pynapli.shared.network.dto.SwipeCardDto
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

private const val VIEWER = "viewer-1"
private const val PARTNER = "partner-1"

private fun session(
    status: String,
    initiator: String = VIEWER,
    viewerApproved: Boolean = true,
    partnerApproved: Boolean = false,
    id: String = "session-1",
    deckEmpty: Boolean = false,
): PsyncSessionDto =
    PsyncSessionDto(
        id = id,
        partnerLinkId = "link-1",
        initiatorUserId = initiator,
        status = status,
        filters = SwipeDeckRequestDto(),
        deckSize = 25,
        createdAt = "2026-06-04T12:00:00Z",
        startedAt = null,
        expiresAt = "2026-06-05T12:00:00Z",
        participants =
            listOf(
                PsyncParticipantDto(VIEWER, "Viewer", "initiator", "accepted", viewerApproved),
                PsyncParticipantDto(PARTNER, "Pat", "partner", "pending", partnerApproved),
            ),
        deckEmpty = deckEmpty,
    )

private fun deckCard(
    token: String,
    viewerAction: String? = null,
    bothLiked: Boolean = false,
): PsyncDeckCardDto =
    PsyncDeckCardDto(
        card = SwipeCardDto(userId = "t-$token", displayName = "Target $token", rankToken = "r"),
        cardToken = token,
        viewerAction = viewerAction,
        bothLiked = bothLiked,
    )

private class FakePsyncRepository : PsyncRepository {
    var current: PsyncSessionDto? = null
    var deck: List<PsyncDeckCardDto> = emptyList()
    var recap: PsyncRecapDto? = null
    var actionResponse = PsyncActionResponseDto(recorded = true, actedCount = 1, deckSize = 25)
    var failNext: AppError? = null
    val calls = mutableListOf<String>()

    private fun <T> resultOf(value: T): AppResult<T> {
        val error = failNext
        return if (error != null) {
            failNext = null
            AppResult.Failure(error)
        } else {
            AppResult.Success(value)
        }
    }

    // What a by-id read returns once the session is no longer the "current" one.
    var ended: PsyncSessionDto? = null

    override suspend fun loadSession(sessionId: String): AppResult<PsyncSessionDto> {
        calls += "loadSession"
        return resultOf(ended ?: session("cancelled"))
    }

    override suspend fun loadCurrentSession(): AppResult<CurrentPsyncSessionDto> {
        calls += "loadCurrentSession"
        return resultOf(CurrentPsyncSessionDto(session = current))
    }

    var lastFilters: SwipeDeckRequestDto? = null
    var lastDeckSize: Int? = null

    var lastSuggestedDeckSize: Int? = null

    override suspend fun suggestFilters(
        sessionId: String,
        filters: SwipeDeckRequestDto,
        deckSize: Int?,
    ): AppResult<PsyncSessionDto> {
        calls += "suggestFilters"
        lastFilters = filters
        lastSuggestedDeckSize = deckSize
        return resultOf(current ?: session("configuring"))
    }

    override suspend fun createSession(
        deckSize: Int,
        filters: SwipeDeckRequestDto,
    ): AppResult<PsyncSessionDto> {
        lastDeckSize = deckSize
        lastFilters = filters
        calls += "createSession"
        return resultOf(current ?: session("invited"))
    }

    override suspend fun accept(sessionId: String) = recordSession("accept")

    override suspend fun deny(sessionId: String) = recordSession("deny")

    override suspend fun leave(sessionId: String) = recordSession("leave")

    override suspend fun start(sessionId: String) = recordSession("start")

    override suspend fun pause(sessionId: String) = recordSession("pause")

    override suspend fun resume(sessionId: String) = recordSession("resume")

    private fun recordSession(name: String): AppResult<PsyncSessionDto> {
        calls += name
        return resultOf(current ?: session("ready"))
    }

    override suspend fun loadDeck(sessionId: String): AppResult<PsyncDeckResponseDto> {
        calls += "loadDeck"
        return resultOf(PsyncDeckResponseDto(sessionId = sessionId, deckSize = 25, cards = deck))
    }

    override suspend fun submitAction(
        sessionId: String,
        cardToken: String,
        action: String,
    ): AppResult<PsyncActionResponseDto> {
        calls += "submitAction:$cardToken:$action"
        return resultOf(actionResponse)
    }

    override suspend fun complete(sessionId: String): AppResult<PsyncRecapDto> {
        calls += "complete"
        return resultOf(recap ?: error("no recap"))
    }

    override suspend fun loadRecap(sessionId: String): AppResult<PsyncRecapDto> {
        calls += "loadRecap"
        return resultOf(recap ?: error("no recap"))
    }

    override suspend fun nudge(sessionId: String): AppResult<Unit> {
        calls += "nudge"
        return resultOf(Unit)
    }
}

class PsyncStateHolderTest {
    private fun holder(repo: FakePsyncRepository) = PsyncStateHolder(repo, VIEWER)

    @Test
    fun refreshMapsCurrentSession() =
        runTest {
            val repo = FakePsyncRepository().apply { current = session("invited", partnerApproved = false) }
            val holder = holder(repo)

            holder.refresh()

            val state = holder.state.value
            assertEquals(PsyncPhase.INVITED, state.phase)
            assertTrue(state.session!!.isInitiator)
            assertEquals("Pat", state.session!!.partnerDisplayName)
            assertNull(state.errorMessage)
        }

    @Test
    fun refreshLoadsDeckWhenSessionActive() =
        runTest {
            val repo =
                FakePsyncRepository().apply {
                    current = session("active")
                    deck = listOf(deckCard("a"), deckCard("b"))
                }
            val holder = holder(repo)

            holder.refresh()

            assertEquals(2, holder.state.value.deck.size)
            assertTrue(repo.calls.contains("loadDeck"))
        }

    @Test
    fun awaitingViewerApprovalWhenInviteeHasNotApproved() =
        runTest {
            val repo =
                FakePsyncRepository().apply {
                    current = session("invited", initiator = PARTNER, viewerApproved = false, partnerApproved = true)
                }
            val holder = holder(repo)

            holder.refresh()

            val session = holder.state.value.session!!
            assertTrue(!session.isInitiator)
            assertTrue(session.awaitingViewerApproval)
        }

    @Test
    fun submitActionReflectsViewerChoiceAndLoadsRecapOnCompletion() =
        runTest {
            val repo =
                FakePsyncRepository().apply {
                    current = session("active")
                    deck = listOf(deckCard("a"))
                    actionResponse = PsyncActionResponseDto(recorded = true, actedCount = 1, deckSize = 1, sessionCompleted = true)
                    recap =
                        PsyncRecapDto(
                            sessionId = "session-1",
                            status = "completed",
                            profilesReviewed = 1,
                            bothLikedCount = 1,
                            togetherMatchCount = 1,
                            soloMatchCount = 0,
                            filtersSummary = "25km",
                            togetherMatches = emptyList(),
                        )
                }
            val holder = holder(repo)
            holder.refresh()

            holder.submitAction("a", "like")

            val state = holder.state.value
            assertEquals("like", state.deck.single().viewerAction)
            assertEquals(1, state.recap!!.togetherMatchCount)
            assertTrue(repo.calls.contains("loadRecap"))
            assertEquals(PsyncPhase.COMPLETED, state.phase)

            // The server no longer reports a finished session as current. A refresh (e.g. the
            // session_completed stream delta) must keep the recap on screen.
            repo.current = null
            holder.refresh()
            assertEquals(PsyncPhase.COMPLETED, holder.state.value.phase)
            assertEquals(
                1,
                holder.state.value.recap!!
                    .togetherMatchCount,
            )

            // Dismissing the recap frees the screen for a new session.
            holder.dismissFinished()
            assertEquals(PsyncPhase.IDLE, holder.state.value.phase)
        }

    @Test
    fun refreshFollowsASessionThatEndedElsewhereToItsRecap() =
        runTest {
            val repo =
                FakePsyncRepository().apply {
                    current = session("active")
                    deck = listOf(deckCard("a"))
                    recap =
                        PsyncRecapDto(
                            sessionId = "session-1",
                            status = "completed",
                            profilesReviewed = 1,
                            bothLikedCount = 0,
                            togetherMatchCount = 0,
                            soloMatchCount = 0,
                            filtersSummary = "25km",
                            togetherMatches = emptyList(),
                        )
                }
            val holder = holder(repo)
            holder.refresh()
            assertEquals(PsyncPhase.ACTIVE, holder.state.value.phase)

            // The partner left (or finished): the session is resolved server-side.
            repo.current = null
            repo.ended = session("completed")
            holder.refresh()

            assertEquals(PsyncPhase.COMPLETED, holder.state.value.phase)
            assertTrue(repo.calls.contains("loadSession"))
            assertEquals(
                1,
                holder.state.value.recap!!
                    .profilesReviewed,
            )
        }

    @Test
    fun createSendsTheChosenDeckSizeAndFilters() =
        runTest {
            val repo = FakePsyncRepository()
            val holder = holder(repo)

            holder.createSession(deckSize = 10, filters = SwipeDeckRequestDto(radiusMeters = 5_000, verifiedOnly = true))

            assertEquals(10, repo.lastDeckSize)
            assertEquals(5_000, repo.lastFilters?.radiusMeters)
            assertEquals(true, repo.lastFilters?.verifiedOnly)
        }

    @Test
    fun suggestingFiltersSendsThemAndAppliesTheReturnedSession() =
        runTest {
            val repo = FakePsyncRepository().apply { current = session("invited", initiator = PARTNER, viewerApproved = false, partnerApproved = true) }
            val holder = holder(repo)
            holder.refresh()
            assertTrue(
                holder.state.value.session!!
                    .awaitingViewerApproval,
            )

            // The server resets approvals except the suggester's.
            repo.current = session("configuring", initiator = PARTNER, viewerApproved = true, partnerApproved = false)
            holder.suggestFilters(SwipeDeckRequestDto(radiusMeters = 10_000))

            assertTrue(repo.calls.contains("suggestFilters"))
            assertEquals(10_000, repo.lastFilters?.radiusMeters)
            assertEquals(PsyncPhase.CONFIGURING, holder.state.value.phase)
            assertTrue(
                !holder.state.value.session!!
                    .awaitingViewerApproval,
            )
        }

    @Test
    fun theInitiatorMustAnswerWhenTheirPartnerSuggestsChanges() =
        runTest {
            val repo = FakePsyncRepository().apply { current = session("configuring", viewerApproved = false, partnerApproved = true) }
            val holder = holder(repo)
            holder.refresh()

            val session = holder.state.value.session!!
            assertTrue(session.isInitiator)
            assertTrue(session.partnerSuggestedChanges)
            assertTrue(session.awaitingViewerApproval)
        }

    @Test
    fun aSwipeOnASessionThatEndedFollowsItToTheRecap() =
        runTest {
            val repo =
                FakePsyncRepository().apply {
                    current = session("active")
                    deck = listOf(deckCard("a"))
                    recap =
                        PsyncRecapDto(
                            sessionId = "session-1",
                            status = "completed",
                            profilesReviewed = 0,
                            bothLikedCount = 0,
                            togetherMatchCount = 0,
                            soloMatchCount = 0,
                            filtersSummary = "25km",
                            togetherMatches = emptyList(),
                        )
                }
            val holder = holder(repo)
            holder.refresh()

            // The partner left and the realtime update never arrived.
            repo.current = null
            repo.ended = session("completed")
            repo.failNext = AppError("PSYNC_INVALID_STATE", "This Psync session is no longer active.")
            holder.submitAction("a", "like")

            assertEquals(PsyncPhase.COMPLETED, holder.state.value.phase)
            assertEquals(null, holder.state.value.errorMessage)
        }

    @Test
    fun aNudgeIsSeenOnBothSidesAndPartnerFinishedIsRemembered() =
        runTest {
            val repo =
                FakePsyncRepository().apply {
                    current = session("active")
                    deck = listOf(deckCard("a"), deckCard("b"))
                }
            val holder = holder(repo)
            holder.refresh()

            holder.nudge()
            assertEquals("Nudge sent.", holder.state.value.notice)
            holder.clearNotice()

            val refetchesBefore = repo.calls.count { it == "loadCurrentSession" }
            holder.onRealtimeDelta("session-1", "nudge")
            assertTrue(
                holder.state.value.notice!!
                    .endsWith("is ready when you are."),
            )
            // A nudge changes nothing server-side, so it does not refetch.
            assertEquals(refetchesBefore, repo.calls.count { it == "loadCurrentSession" })

            holder.onRealtimeDelta("session-1", "partner_finished")
            assertTrue(holder.state.value.partnerFinished)
            // Any other delta is just "something changed": refetch.
            holder.onRealtimeDelta("session-1", "session_updated")
            assertTrue(repo.calls.count { it == "loadCurrentSession" } > refetchesBefore)
            assertTrue(holder.state.value.partnerFinished)
        }

    @Test
    fun waitingOnPartnerIsTrueOnlyWhenTheNextMoveIsTheirs() =
        runTest {
            val repo = FakePsyncRepository()
            val holder = holder(repo)

            // The viewer invited and is waiting for an answer.
            repo.current = session("invited", viewerApproved = true, partnerApproved = false)
            holder.refresh()
            assertTrue(holder.state.value.waitingOnPartner)

            // The viewer was invited: it is their move.
            repo.current = session("invited", initiator = PARTNER, viewerApproved = false, partnerApproved = true)
            holder.refresh()
            assertTrue(!holder.state.value.waitingOnPartner)

            // Mid-deck with cards left: their move. Deck finished: waiting.
            repo.current = session("active")
            repo.deck = listOf(deckCard("a"))
            holder.refresh()
            assertTrue(!holder.state.value.waitingOnPartner)
            holder.submitAction("a", "pass")
            assertTrue(holder.state.value.waitingOnPartner)
        }

    @Test
    fun openingASessionFromActivityShowsThatSessionsRecapEvenWithAnotherLive() =
        runTest {
            val repo =
                FakePsyncRepository().apply {
                    // A new invite is live, but the viewer tapped an older recap card.
                    current = session("invited", id = "session-2")
                    ended = session("completed")
                    recap =
                        PsyncRecapDto(
                            sessionId = "session-1",
                            status = "completed",
                            profilesReviewed = 3,
                            bothLikedCount = 1,
                            togetherMatchCount = 0,
                            soloMatchCount = 1,
                            filtersSummary = "25km",
                            togetherMatches = emptyList(),
                        )
                }
            val holder = holder(repo)

            holder.openSession("session-1")
            assertEquals(PsyncPhase.COMPLETED, holder.state.value.phase)

            // The screen's own refresh must not swap the recap for the live invite.
            holder.refresh()
            assertEquals(
                "session-1",
                holder.state.value.session!!
                    .id,
            )
            assertEquals(
                3,
                holder.state.value.recap!!
                    .profilesReviewed,
            )

            // Starting another clears the recap; the next refresh shows the live invite.
            holder.startAnother()
            holder.refresh()
            assertEquals(
                "session-2",
                holder.state.value.session!!
                    .id,
            )
        }

    @Test
    fun aRefusalKeepsTheServerCodeForTheScreen() =
        runTest {
            val repo = FakePsyncRepository().apply { failNext = AppError("PSYNC_SESSION_LIMIT_REACHED", "Upgrade for more.") }
            val holder = holder(repo)

            holder.createSession()

            assertEquals("PSYNC_SESSION_LIMIT_REACHED", holder.state.value.errorCode)
            holder.clearError()
            assertEquals(null, holder.state.value.errorCode)
        }

    @Test
    fun aRefusedSwipePutsTheCardBack() =
        runTest {
            val repo =
                FakePsyncRepository().apply {
                    current = session("active")
                    deck = listOf(deckCard("a"))
                }
            val holder = holder(repo)
            holder.refresh()

            repo.failNext = AppError("PINEAPPLE_LIKE_INVENTORY_REQUIRED", "You do not have a Pineapple Like available.")
            holder.submitAction("a", "pineapple_like")

            assertEquals(
                null,
                holder.state.value.deck
                    .single()
                    .viewerAction,
            )
            assertEquals(1, holder.state.value.remainingCards.size)
            assertEquals("You do not have a Pineapple Like available.", holder.state.value.errorMessage)
        }

    @Test
    fun failureSurfacesErrorMessage() =
        runTest {
            val repo = FakePsyncRepository().apply { failNext = AppError("PSYNC_NO_LINKED_PARTNER", "Need a partner.") }
            val holder = holder(repo)

            holder.createSession()

            assertEquals("Need a partner.", holder.state.value.errorMessage)
            assertNull(holder.state.value.session)
        }

    // ---- P-2 ---------------------------------------------------------------------------------------

    @Test
    fun aSwipeTheServerDidNotRecordShowsWhatTheServerHolds() =
        runTest {
            val repo =
                FakePsyncRepository().apply {
                    current = session("active")
                    deck = listOf(deckCard("a"), deckCard("b"))
                }
            val holder = holder(repo)
            holder.refresh()

            // The server kept an earlier pass on this card (another device): the like was not recorded.
            repo.deck = listOf(deckCard("a").copy(viewerAction = "pass"), deckCard("b"))
            repo.actionResponse = PsyncActionResponseDto(recorded = false, actedCount = 1, deckSize = 2)
            holder.submitAction("a", "like")

            assertEquals("loadDeck", repo.calls.last())
            assertEquals(
                "pass",
                holder.state.value.deck
                    .first { it.cardToken == "a" }
                    .viewerAction,
            )
        }

    @Test
    fun aRecordedSwipeDoesNotRefetchTheDeck() =
        runTest {
            val repo =
                FakePsyncRepository().apply {
                    current = session("active")
                    deck = listOf(deckCard("a"), deckCard("b"))
                }
            val holder = holder(repo)
            holder.refresh()

            holder.submitAction("a", "like")

            assertEquals("submitAction:a:like", repo.calls.last())
        }

    @Test
    fun anEmptyDealRefetchesTheSessionThatSaysNobodyMatched() =
        runTest {
            val repo = FakePsyncRepository().apply { current = session("ready", partnerApproved = true) }
            val holder = holder(repo)
            holder.refresh()

            repo.current = session("ready", partnerApproved = true, deckEmpty = true)
            repo.failNext = AppError("PSYNC_DECK_EMPTY", "No profiles match the agreed Psync filters right now.")
            holder.start()

            val state = holder.state.value
            assertEquals(PsyncPhase.READY, state.phase)
            assertTrue(state.session!!.deckEmpty)
            assertNull(state.errorCode)
            assertEquals("loadCurrentSession", repo.calls.last())
        }

    @Test
    fun aSuggestionCanCarryANewDeckSize() =
        runTest {
            val repo = FakePsyncRepository().apply { current = session("ready", partnerApproved = true, deckEmpty = true) }
            val holder = holder(repo)
            holder.refresh()

            holder.suggestFilters(SwipeDeckRequestDto(), deckSize = 10)

            assertEquals(10, repo.lastSuggestedDeckSize)
        }

    @Test
    fun theSetupOffersOnlyTheDeckSizesTheServerSaysThePlanAllows() {
        assertEquals(10, session("ready").copy(maxDeckSize = 10).toUi(VIEWER).maxDeckSize)
        assertEquals(listOf(10), psyncOfferedDeckSizes(listOf(10, 25, 50), maxDeckSize = 10))
        assertEquals(listOf(10, 25), psyncOfferedDeckSizes(listOf(10, 25, 50), maxDeckSize = 25))
        assertEquals(listOf(10, 25, 50), psyncOfferedDeckSizes(listOf(10, 25, 50), maxDeckSize = null), "not said: offer all")
    }

    @Test
    fun theDeadlineIsShownOnlyOnceTheDeckIsDealt() {
        val invited = session("invited").toUi(VIEWER)
        val active = session("active").toUi(VIEWER)
        val paused = session("paused").toUi(VIEWER)

        assertNull(invited.endsAt, "before the deal the deadline is only the invite's")
        assertEquals("2026-06-05T12:00:00Z", active.endsAt)
        assertEquals("2026-06-05T12:00:00Z", paused.endsAt)
    }

    @OptIn(ExperimentalTime::class)
    @Test
    fun theTimeLeftIsCalmWholeHours() {
        val now = Instant.parse("2026-06-05T06:00:00Z")

        assertEquals("Ends in 5 h", psyncTimeLeftLabel((now + 5.hours + 59.minutes).toString(), now))
        assertEquals("Ends in 1 h", psyncTimeLeftLabel((now + 1.hours).toString(), now))
        assertEquals("Ends in under an hour", psyncTimeLeftLabel((now + 59.minutes).toString(), now))
        assertNull(psyncTimeLeftLabel(now.toString(), now))
        assertNull(psyncTimeLeftLabel((now - 1.minutes).toString(), now))
        assertNull(psyncTimeLeftLabel(null, now))
        assertNull(psyncTimeLeftLabel("not a time", now))
    }

    // ---- P-3: "You both liked" -----------------------------------------------------------

    @Test
    fun theSecondLikeOnACardSaysYouBothLikedByFirstName() =
        runTest {
            val repo =
                FakePsyncRepository().apply {
                    current = session("active")
                    deck = listOf(deckCard("a"), deckCard("b"))
                    actionResponse = PsyncActionResponseDto(recorded = true, actedCount = 1, deckSize = 2, bothLiked = true)
                }
            val holder = holder(repo)
            holder.refresh()

            holder.submitAction("a", "like")

            assertEquals("You both liked Target.", holder.state.value.notice)
            assertTrue(
                holder.state.value.deck
                    .first { it.cardToken == "a" }
                    .bothLiked,
            )

            // The delta that follows (sent to both partners) finds nothing new to say.
            holder.clearNotice()
            repo.deck = listOf(deckCard("a", viewerAction = "like", bothLiked = true), deckCard("b"))
            holder.onRealtimeDelta("session-1", "both_liked")
            assertNull(holder.state.value.notice)
        }

    @Test
    fun aLikeThePartnerHasNotMatchedSaysNothing() =
        runTest {
            val repo =
                FakePsyncRepository().apply {
                    current = session("active")
                    deck = listOf(deckCard("a"), deckCard("b"))
                    actionResponse = PsyncActionResponseDto(recorded = true, actedCount = 1, deckSize = 2)
                }
            val holder = holder(repo)
            holder.refresh()

            holder.submitAction("a", "like")

            assertNull(holder.state.value.notice)
            assertTrue(
                holder.state.value.deck
                    .none { it.bothLiked },
            )
        }

    @Test
    fun thePartnersLikeRevealsTheCardTheServerMarkedBothLiked() =
        runTest {
            val repo =
                FakePsyncRepository().apply {
                    current = session("active")
                    deck = listOf(deckCard("a", viewerAction = "like"), deckCard("b"))
                }
            val holder = holder(repo)
            holder.refresh()
            assertNull(holder.state.value.notice)

            // The partner liked "a" too: the server marks it on the viewer's deck and sends both_liked.
            repo.deck = listOf(deckCard("a", viewerAction = "like", bothLiked = true), deckCard("b"))
            holder.onRealtimeDelta("session-1", "both_liked")

            assertEquals("You both liked Target.", holder.state.value.notice)
            assertTrue(
                holder.state.value.deck
                    .first { it.cardToken == "a" }
                    .bothLiked,
            )

            // A repeated delta (another device, a reconnect) does not say it again.
            holder.clearNotice()
            holder.onRealtimeDelta("session-1", "both_liked")
            assertNull(holder.state.value.notice)
        }

    @Test
    fun aBothLikedDeltaWithNothingMarkedRevealsNothing() =
        runTest {
            // The server never marks a card from the partner's like alone; the client only ever repeats
            // what the viewer's own deck says.
            val repo =
                FakePsyncRepository().apply {
                    current = session("active")
                    deck = listOf(deckCard("a", viewerAction = "pass"), deckCard("b"))
                }
            val holder = holder(repo)
            holder.refresh()

            holder.onRealtimeDelta("session-1", "both_liked")

            assertNull(holder.state.value.notice)
            assertTrue(
                holder.state.value.deck
                    .none { it.bothLiked },
            )
        }

    @Test
    fun theBothLikedNoticeUsesTheFirstNameOnly() {
        assertEquals("You both liked Sam.", psyncBothLikedNotice("Sam Rivera"))
        assertEquals("You both liked Sam.", psyncBothLikedNotice("  Sam  "))
        assertEquals("You both liked them.", psyncBothLikedNotice(" "))
    }

    // ---- P-4: Widen distance, live dots ---------------------------------------------------

    private fun emptyDeal(
        radiusMeters: Int,
        maxRadiusMeters: Int?,
    ): PsyncSessionDto =
        session("ready", partnerApproved = true, deckEmpty = true).copy(
            filters = SwipeDeckRequestDto(radiusMeters = radiusMeters, minimumAge = 30),
            maxRadiusMeters = maxRadiusMeters,
        )

    @Test
    fun widenDistanceSuggestsTheNextStepKeepingTheRestOfTheSetup() =
        runTest {
            val repo = FakePsyncRepository().apply { current = emptyDeal(radiusMeters = 25_000, maxRadiusMeters = 100_000) }
            val holder = holder(repo)
            holder.refresh()
            assertEquals(
                PsyncWidenOffer.Widen(50_000),
                holder.state.value.session!!
                    .widenOffer,
            )

            holder.widenDistance()

            assertTrue(repo.calls.contains("suggestFilters"), "through the normal suggest flow: the partner agrees to it")
            assertEquals(SwipeDeckRequestDto(radiusMeters = 50_000, minimumAge = 30), repo.lastFilters)
            assertNull(repo.lastSuggestedDeckSize, "the deck size stays as agreed")
        }

    @Test
    fun widenDistanceNeverSuggestsBeyondThePlanReach() =
        runTest {
            val repo = FakePsyncRepository().apply { current = emptyDeal(radiusMeters = 100_000, maxRadiusMeters = 100_000) }
            val holder = holder(repo)
            holder.refresh()

            holder.widenDistance()

            assertEquals(
                PsyncWidenOffer.Upgrade,
                holder.state.value.session!!
                    .widenOffer,
            )
            assertTrue(repo.calls.none { it == "suggestFilters" }, "at the plan's farthest there is nothing to suggest")
        }

    @Test
    fun theWidenOfferFollowsTheRadiusStepsAndThePlanReach() {
        fun offer(
            radius: Int,
            max: Int?,
        ) = emptyDeal(radius, max).toUi(VIEWER).widenOffer

        assertEquals(PsyncWidenOffer.Widen(5_000), offer(2_000, 100_000))
        // A radius between steps widens to the step after the one the server snaps it up to.
        assertEquals(PsyncWidenOffer.Widen(50_000), offer(20_000, 100_000))
        assertEquals(PsyncWidenOffer.Upgrade, offer(100_000, 100_000), "Free at its reach: See plans")
        assertEquals(PsyncWidenOffer.Widen(500_000), offer(250_000, 500_000), "Select reaches the largest step")
        assertEquals(PsyncWidenOffer.None, offer(500_000, 500_000), "at the largest step: nothing")
        assertEquals(PsyncWidenOffer.Widen(250_000), offer(100_000, null), "not said: up to the largest step, the server still checks")
        assertEquals(PsyncWidenOffer.None, offer(500_000, null))
    }

    @Test
    fun thePresenceWatchIsTheTopOfTheLiveDeckWithPartnerMinisAndNothingOnceItEnds() =
        runTest {
            val repo =
                FakePsyncRepository().apply {
                    current = session("active")
                    deck =
                        listOf(
                            deckCard("a", viewerAction = "pass"),
                            deckCard("b").let { it.copy(card = it.card.copy(linkedPartner = LinkedPartnerMiniDto(userId = "mini-b"))) },
                            deckCard("c"),
                            deckCard("d"),
                            deckCard("e"),
                        )
                }
            val holder = holder(repo)
            assertEquals(emptySet<String>(), holder.presenceWatchedUserIds.first(), "no live deck: no socket")
            holder.refresh()

            // Answered cards are behind the viewer; the window is the Swipe deck's (top card and the next two).
            assertEquals(setOf("t-b", "mini-b", "t-c", "t-d"), holder.presenceWatchedUserIds.first())

            // Paused, the deck is out of sight: the socket closes until it resumes.
            repo.current = session("paused")
            holder.refresh()
            assertEquals(emptySet<String>(), holder.presenceWatchedUserIds.first())
        }

    @Test
    fun aPresenceDeltaLightsTheOwnersDotAndThePartnerMinisDot() =
        runTest {
            val repo =
                FakePsyncRepository().apply {
                    current = session("active")
                    deck =
                        listOf(
                            deckCard("a").let { it.copy(card = it.card.copy(linkedPartner = LinkedPartnerMiniDto(userId = "mini-a"))) },
                            deckCard("b"),
                        )
                }
            val holder = holder(repo)
            holder.refresh()

            holder.applyPresenceDelta(PresenceDeltaDto(userId = "t-a", online = true, lastActiveAt = "2026-12-06T12:00:00Z"))
            val a =
                holder.state.value.deck
                    .first { it.cardToken == "a" }
            assertTrue(a.online && a.card.online, "the owner's dot, on the card and its UI row")

            holder.applyPresenceDelta(PresenceDeltaDto(userId = "mini-a", online = true, lastActiveAt = "2026-12-06T12:00:00Z"))
            assertTrue(
                holder.state.value.deck
                    .first { it.cardToken == "a" }
                    .card.linkedPartner!!
                    .online,
            )

            // Someone not on the deck changes nothing.
            val before = holder.state.value
            holder.applyPresenceDelta(PresenceDeltaDto(userId = "stranger", online = true, lastActiveAt = "2026-12-06T12:00:00Z"))
            assertTrue(before === holder.state.value)
            assertTrue(
                holder.state.value.deck
                    .none { it.cardToken == "b" && it.online },
            )
        }
}
