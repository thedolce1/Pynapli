package com.pynapli.app.psync

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import com.pynapli.app.swipe.SwipeTestTags
import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.CurrentPsyncSessionDto
import com.pynapli.shared.network.dto.PsyncActionResponseDto
import com.pynapli.shared.network.dto.PsyncDeckCardDto
import com.pynapli.shared.network.dto.PsyncDeckResponseDto
import com.pynapli.shared.network.dto.PsyncMatchDto
import com.pynapli.shared.network.dto.PsyncParticipantDto
import com.pynapli.shared.network.dto.PsyncRecapDto
import com.pynapli.shared.network.dto.PsyncSessionDto
import com.pynapli.shared.network.dto.SwipeCardDto
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import com.pynapli.shared.profile.ProfileTagSet
import kotlin.test.Test
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.ExperimentalTime

private const val VIEWER = "viewer-1"
private const val PARTNER = "partner-1"

private fun session(status: String): PsyncSessionDto =
    PsyncSessionDto(
        id = "s-1",
        partnerLinkId = "link-1",
        initiatorUserId = VIEWER,
        status = status,
        filters = SwipeDeckRequestDto(),
        deckSize = 2,
        createdAt = "2026-06-04T12:00:00Z",
        startedAt = null,
        expiresAt = "2026-06-05T12:00:00Z",
        participants =
            listOf(
                PsyncParticipantDto(VIEWER, "Viewer", "initiator", "accepted", true),
                PsyncParticipantDto(PARTNER, "Pat", "partner", "accepted", true),
            ),
    )

private fun card(token: String): PsyncDeckCardDto =
    PsyncDeckCardDto(
        card = SwipeCardDto(userId = "t-$token", displayName = "Target $token", rankToken = "r"),
        cardToken = token,
        viewerAction = null,
    )

private class StaticPsyncRepository(
    var current: PsyncSessionDto?,
    var deck: List<PsyncDeckCardDto> = emptyList(),
    private val recap: PsyncRecapDto? = null,
    private val maxDeckSize: Int? = null,
) : PsyncRepository {
    // Like the server, only a live session is "current"; a finished one is read by id.
    override suspend fun loadCurrentSession() =
        AppResult.Success(
            CurrentPsyncSessionDto(session = current?.takeIf { it.status !in setOf("completed", "expired", "cancelled") }, maxDeckSize = maxDeckSize),
        )

    override suspend fun loadSession(sessionId: String) = AppResult.Success(current ?: session("cancelled"))

    var createdWith: Pair<Int, SwipeDeckRequestDto>? = null

    override suspend fun createSession(
        deckSize: Int,
        filters: SwipeDeckRequestDto,
    ): AppResult<PsyncSessionDto> {
        createdWith = deckSize to filters
        return AppResult.Success(current ?: session("invited"))
    }

    var suggestedDeckSize: Int? = null
    var suggestedFilters: SwipeDeckRequestDto? = null

    override suspend fun suggestFilters(
        sessionId: String,
        filters: SwipeDeckRequestDto,
        deckSize: Int?,
    ): AppResult<PsyncSessionDto> {
        suggestedDeckSize = deckSize
        suggestedFilters = filters
        return AppResult.Success(current ?: session("configuring"))
    }

    override suspend fun accept(sessionId: String) = AppResult.Success(current ?: session("ready"))

    override suspend fun deny(sessionId: String) = AppResult.Success(current ?: session("cancelled"))

    var leaveCalls = 0

    override suspend fun leave(sessionId: String): AppResult<PsyncSessionDto> {
        leaveCalls += 1
        return AppResult.Success(current ?: session("cancelled"))
    }

    override suspend fun start(sessionId: String) = AppResult.Success(current ?: session("active"))

    override suspend fun loadDeck(sessionId: String) = AppResult.Success(PsyncDeckResponseDto(sessionId = sessionId, deckSize = deck.size, cards = deck))

    override suspend fun submitAction(
        sessionId: String,
        cardToken: String,
        action: String,
    ) = AppResult.Success(PsyncActionResponseDto(recorded = true, actedCount = 1, deckSize = deck.size))

    override suspend fun pause(sessionId: String) = AppResult.Success(current ?: session("paused"))

    override suspend fun resume(sessionId: String) = AppResult.Success(current ?: session("active"))

    override suspend fun complete(sessionId: String) = AppResult.Success(recap!!)

    override suspend fun loadRecap(sessionId: String) = AppResult.Success(recap!!)

    override suspend fun nudge(sessionId: String) = AppResult.Success(Unit)
}

class PsyncSessionScreenTest {
    private fun holder(repo: PsyncRepository) = PsyncStateHolder(repo, VIEWER)

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun idleShowsStartButton() =
        runComposeUiTest {
            setContent {
                PsyncSessionScreen(stateHolder = holder(StaticPsyncRepository(current = null)), onBack = {})
            }
            waitForIdle()
            onNodeWithTag(PsyncSessionTags.START_PSYNC_BUTTON).assertIsDisplayed()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun setupInvitesWithTheChosenDeckSize() =
        runComposeUiTest {
            val repo = StaticPsyncRepository(current = null)
            setContent { PsyncSessionScreen(stateHolder = holder(repo), onBack = {}) }
            waitForIdle()

            onNodeWithTag(PsyncSessionTags.SETUP_SUMMARY).assertIsDisplayed()
            onNodeWithTag(PsyncSessionTags.deckSizeChip(10)).performClick()
            onNodeWithTag(PsyncSessionTags.START_PSYNC_BUTTON).performClick()
            waitForIdle()

            kotlin.test.assertEquals(10, repo.createdWith?.first)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aFreeCoupleIsOfferedOnlyTheDeckTheirPlanAllowsAndInvitesWithIt() =
        runComposeUiTest {
            val repo = StaticPsyncRepository(current = null, maxDeckSize = 10)
            setContent { PsyncSessionScreen(stateHolder = holder(repo), onBack = {}) }
            waitForIdle()

            onNodeWithTag(PsyncSessionTags.deckSizeChip(25)).assertDoesNotExist()
            onNodeWithTag(PsyncSessionTags.deckSizeChip(50)).assertDoesNotExist()
            // The default (25) is beyond Free, so the Invite goes out with 10 and is never refused.
            onNodeWithTag(PsyncSessionTags.START_PSYNC_BUTTON).performClick()
            waitForIdle()

            kotlin.test.assertEquals(10, repo.createdWith?.first)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun theInviteeSeesTheSetupAndCanAcceptSuggestOrDecline() =
        runComposeUiTest {
            val invited =
                session("invited").copy(
                    initiatorUserId = PARTNER,
                    deckSize = 25,
                    filters = SwipeDeckRequestDto(minimumAge = 30, maximumAge = 45, verifiedOnly = true),
                    participants =
                        listOf(
                            PsyncParticipantDto(VIEWER, "Viewer", "partner", "pending", false),
                            PsyncParticipantDto(PARTNER, "Pat", "initiator", "accepted", true),
                        ),
                )
            setContent { PsyncSessionScreen(stateHolder = holder(StaticPsyncRepository(current = invited)), onBack = {}) }
            waitForIdle()

            onNodeWithText("Pat invited you to Psync").assertIsDisplayed()
            // The deck is dealt around the inviter, and the invitee is told so.
            onNodeWithText("Within 25 km of Pat").assertIsDisplayed()
            onNodeWithText("25 profiles").assertIsDisplayed()
            onNodeWithText("Ages 30 to 45").assertIsDisplayed()
            onNodeWithText("Verified only").assertIsDisplayed()
            onNodeWithTag(PsyncSessionTags.ACCEPT_BUTTON).assertIsDisplayed()
            onNodeWithTag(PsyncSessionTags.SUGGEST_CHANGES_BUTTON).assertIsDisplayed()
            onNodeWithTag(PsyncSessionTags.DECLINE_BUTTON).assertIsDisplayed()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun theInviteeSeesWhenTheDeckIsInAnotherCity() =
        runComposeUiTest {
            val invited =
                session("invited").copy(
                    initiatorUserId = PARTNER,
                    locationLabel = "Las Vegas, Nevada",
                    participants =
                        listOf(
                            PsyncParticipantDto(VIEWER, "Viewer", "partner", "pending", false),
                            PsyncParticipantDto(PARTNER, "Pat", "initiator", "accepted", true),
                        ),
                )
            setContent { PsyncSessionScreen(stateHolder = holder(StaticPsyncRepository(current = invited)), onBack = {}) }
            waitForIdle()

            onNodeWithText("Within 25 km of Las Vegas, Nevada (Travel mode)").assertIsDisplayed()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aPsyncCardShowsWhoTheyAreAndInCommonWithTheViewer() =
        runComposeUiTest {
            // S2-4b: identity fields show as on Swipe. P-4 L4: In common is per viewer: the card carries the
            // target's own tags (read per deck read) and each partner's screen compares them to their own.
            val tagged =
                PsyncDeckCardDto(
                    card =
                        SwipeCardDto(
                            userId = "t-tagged",
                            displayName = "Tagged",
                            displayAge = 34,
                            rankToken = "r",
                            gender = "woman",
                            tonightActive = true,
                            lifestyleTags = listOf("soft_swap"),
                            intents = listOf("dating"),
                        ),
                    cardToken = "tagged",
                    viewerAction = null,
                )
            val repo = StaticPsyncRepository(current = session("active"), deck = listOf(tagged))
            // One holder for the whole test: flipping viewerTags recomposes the screen, not the deck.
            val stateHolder = holder(repo)
            var viewerTags by mutableStateOf<ProfileTagSet?>(ProfileTagSet(lifestyleTags = listOf("soft_swap")))
            setContent { PsyncSessionScreen(stateHolder = stateHolder, onBack = {}, viewerTags = viewerTags) }
            waitForIdle()

            onNodeWithTag(SwipeTestTags.TONIGHT_PILL, useUnmergedTree = true).assertExists()
            onNodeWithTag(SwipeTestTags.IN_COMMON_ROW, useUnmergedTree = true).assertExists()

            // Without the viewer's own profile there is nothing to compare: no row.
            viewerTags = null
            waitForIdle()
            onNodeWithTag(SwipeTestTags.IN_COMMON_ROW, useUnmergedTree = true).assertDoesNotExist()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun activeSessionShowsDeckCardAndSwipeActions() =
        runComposeUiTest {
            val repo = StaticPsyncRepository(current = session("active"), deck = listOf(card("a"), card("b")))
            setContent { PsyncSessionScreen(stateHolder = holder(repo), onBack = {}) }
            waitForIdle()

            // The deck is the shared Swipe card stack, not a placeholder.
            onNodeWithTag(SwipeTestTags.TOP_CARD).assertIsDisplayed()
            onNodeWithText("0 of 2 reviewed").assertIsDisplayed()
            // Liking the first card flies it out and advances to the second.
            onNodeWithTag(PsyncSessionTags.LIKE_BUTTON).performClick()
            waitForIdle()
            onNodeWithText("1 of 2 reviewed").assertIsDisplayed()
            onNodeWithTag(SwipeTestTags.TOP_CARD).assertIsDisplayed()
            // After the last card the viewer waits for their partner.
            onNodeWithTag(PsyncSessionTags.PASS_BUTTON).performClick()
            waitForIdle()
            onNodeWithTag(PsyncSessionTags.WAITING).assertExists()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun endingASessionAsksOnceAndCanBeBackedOutOf() =
        runComposeUiTest {
            val repo = StaticPsyncRepository(current = session("active"), deck = listOf(card("a"), card("b")))
            setContent { PsyncSessionScreen(stateHolder = holder(repo), onBack = {}) }
            waitForIdle()

            onNodeWithTag(PsyncSessionTags.PAUSE_BUTTON).assertIsDisplayed()
            onNodeWithTag(PsyncSessionTags.END_SESSION_BUTTON).performClick()
            waitForIdle()
            onNodeWithTag(PsyncSessionTags.KEEP_GOING_BUTTON).performClick()
            waitForIdle()
            kotlin.test.assertEquals(0, repo.leaveCalls)

            onNodeWithTag(PsyncSessionTags.END_SESSION_BUTTON).performClick()
            waitForIdle()
            onNodeWithTag(PsyncSessionTags.CONFIRM_END_BUTTON).performClick()
            waitForIdle()
            kotlin.test.assertEquals(1, repo.leaveCalls)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun afterTappingStartTheViewerSeesTheyAreWaiting() =
        runComposeUiTest {
            val ready =
                session("ready").copy(
                    participants =
                        listOf(
                            PsyncParticipantDto(VIEWER, "Viewer", "initiator", "accepted", true, started = true),
                            PsyncParticipantDto(PARTNER, "Pat", "partner", "accepted", true, started = false),
                        ),
                )
            setContent { PsyncSessionScreen(stateHolder = holder(StaticPsyncRepository(current = ready)), onBack = {}) }
            waitForIdle()

            onNodeWithText("Waiting for Pat").assertIsDisplayed()
            onNodeWithTag(PsyncSessionTags.WAITING).assertExists()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun withoutALinkedPartnerTheScreenPointsToTheProfile() =
        runComposeUiTest {
            var openedHub = false
            val repo =
                object : PsyncRepository by StaticPsyncRepository(current = null) {
                    override suspend fun createSession(
                        deckSize: Int,
                        filters: SwipeDeckRequestDto,
                    ): AppResult<PsyncSessionDto> = AppResult.Failure(AppError("PSYNC_NO_LINKED_PARTNER", "Link a partner first."))
                }
            setContent { PsyncSessionScreen(stateHolder = holder(repo), onBack = {}, onOpenProfileHub = { openedHub = true }) }
            waitForIdle()

            onNodeWithTag(PsyncSessionTags.START_PSYNC_BUTTON).performClick()
            waitForIdle()
            onNodeWithText("Link your partner first").assertIsDisplayed()
            onNodeWithTag(PsyncSessionTags.LINK_PARTNER_BUTTON).performClick()
            kotlin.test.assertTrue(openedHub)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aTierLimitOffersThePlans() =
        runComposeUiTest {
            var openedStore = false
            val repo =
                object : PsyncRepository by StaticPsyncRepository(current = null) {
                    override suspend fun createSession(
                        deckSize: Int,
                        filters: SwipeDeckRequestDto,
                    ): AppResult<PsyncSessionDto> = AppResult.Failure(AppError("PSYNC_SESSION_LIMIT_REACHED", "You two have used your Psync sessions for now."))
                }
            setContent { PsyncSessionScreen(stateHolder = holder(repo), onBack = {}, onOpenStore = { openedStore = true }) }
            waitForIdle()

            onNodeWithTag(PsyncSessionTags.START_PSYNC_BUTTON).performClick()
            waitForIdle()
            onNodeWithTag(PsyncSessionTags.SEE_PLANS_BUTTON).performClick()
            kotlin.test.assertTrue(openedStore)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun completedSessionShowsRecap() =
        runComposeUiTest {
            val recap =
                PsyncRecapDto(
                    sessionId = "s-1",
                    status = "completed",
                    profilesReviewed = 2,
                    bothLikedCount = 1,
                    togetherMatchCount = 1,
                    soloMatchCount = 0,
                    filtersSummary = "25km",
                    togetherMatches = listOf(PsyncMatchDto(targetUserId = "t-a", displayName = "Target a", kind = "together")),
                )
            // The viewer is in a live session that then finishes (their partner's last swipe).
            val repo = StaticPsyncRepository(current = session("active"), recap = recap)
            val stateHolder = holder(repo)
            kotlinx.coroutines.runBlocking { stateHolder.refresh() }
            repo.current = session("completed")
            setContent { PsyncSessionScreen(stateHolder = stateHolder, onBack = {}) }
            waitForIdle()

            onNodeWithTag(PsyncSessionTags.RECAP).assertIsDisplayed()
            // The together match opens that person's profile.
            onNodeWithTag(PsyncSessionTags.togetherMatchRow("t-a")).assertIsDisplayed()
            onNodeWithTag(PsyncSessionTags.START_ANOTHER_BUTTON).assertExists()
            // P-3: a session resolved since F1 makes no solo matches; zero or unshared counts are not shown.
            onNodeWithText("Your solo matches").assertDoesNotExist()
            onNodeWithText("Their solo matches").assertDoesNotExist()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun anOlderSessionsSoloMatchesStillShowWhenThereAreSome() =
        runComposeUiTest {
            val recap =
                PsyncRecapDto(
                    sessionId = "s-1",
                    status = "completed",
                    profilesReviewed = 2,
                    bothLikedCount = 0,
                    togetherMatchCount = 0,
                    soloMatchCount = 1,
                    partnerSoloMatchCount = 0,
                    filtersSummary = "25km",
                )
            val repo = StaticPsyncRepository(current = session("active"), recap = recap)
            val stateHolder = holder(repo)
            kotlinx.coroutines.runBlocking { stateHolder.refresh() }
            repo.current = session("completed")
            setContent { PsyncSessionScreen(stateHolder = stateHolder, onBack = {}) }
            waitForIdle()

            onNodeWithText("Your solo matches").assertExists()
            // Shared but zero: still not shown.
            onNodeWithText("Their solo matches").assertDoesNotExist()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun thePartnersLikeShowsACalmYouBothLiked() =
        runComposeUiTest {
            val liked =
                PsyncDeckCardDto(
                    card = SwipeCardDto(userId = "t-a", displayName = "Sam Rivera", rankToken = "r"),
                    cardToken = "a",
                    viewerAction = "like",
                )
            val repo = StaticPsyncRepository(current = session("active"), deck = listOf(liked, card("b")))
            val stateHolder = holder(repo)
            kotlinx.coroutines.runBlocking { stateHolder.refresh() }
            // The partner's like lands: the server marks the viewer's card and sends both_liked.
            repo.deck = listOf(liked.copy(bothLiked = true), card("b"))
            kotlinx.coroutines.runBlocking { stateHolder.onRealtimeDelta("s-1", "both_liked") }

            // The notice clears itself after a few seconds; hold the clock so it can be read.
            mainClock.autoAdvance = false
            setContent { PsyncSessionScreen(stateHolder = stateHolder, onBack = {}) }
            mainClock.advanceTimeBy(100)

            onNodeWithTag(PsyncSessionTags.NOTICE).assertExists()
            onNodeWithText("You both liked Sam.").assertExists()
        }

    // ---- P-2 ---------------------------------------------------------------------------------------

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun seeResultsNowAsksBeforeEndingForBoth() =
        runComposeUiTest {
            val done = listOf(card("a").copy(viewerAction = "pass"), card("b").copy(viewerAction = "like"))
            val repo = StaticPsyncRepository(current = session("active"), deck = done)
            setContent { PsyncSessionScreen(stateHolder = holder(repo), onBack = {}) }
            waitForIdle()

            onNodeWithTag(PsyncSessionTags.FINISH_NOW_BUTTON).performClick()
            waitForIdle()
            onNodeWithTag(PsyncSessionTags.FINISH_SHEET).assertExists()
            onNodeWithText("This ends the session for both of you", substring = true).assertExists()
            kotlin.test.assertEquals(0, repo.leaveCalls, "one tap never ends it")
            onNodeWithTag(PsyncSessionTags.KEEP_WAITING_BUTTON).performClick()
            waitForIdle()
            kotlin.test.assertEquals(0, repo.leaveCalls)

            onNodeWithTag(PsyncSessionTags.FINISH_NOW_BUTTON).performClick()
            waitForIdle()
            onNodeWithTag(PsyncSessionTags.CONFIRM_FINISH_BUTTON).performClick()
            waitForIdle()
            kotlin.test.assertEquals(1, repo.leaveCalls)
        }

    @OptIn(ExperimentalTestApi::class, ExperimentalTime::class)
    @Test
    fun aLiveDeckSaysCalmlyWhenTheSessionEnds() =
        runComposeUiTest {
            val endsAt = (Clock.System.now() + 5.hours + 30.minutes).toString()
            val repo = StaticPsyncRepository(current = session("active").copy(expiresAt = endsAt), deck = listOf(card("a")))
            setContent { PsyncSessionScreen(stateHolder = holder(repo), onBack = {}) }
            waitForIdle()

            onNodeWithTag(PsyncSessionTags.TIME_LEFT).assertTextEquals("Ends in 5 h")
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun beforeTheDealNoDeadlineIsShown() =
        runComposeUiTest {
            setContent { PsyncSessionScreen(stateHolder = holder(StaticPsyncRepository(current = session("ready"))), onBack = {}) }
            waitForIdle()

            onNodeWithTag(PsyncSessionTags.TIME_LEFT).assertDoesNotExist()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun anEmptyDealSaysNobodyMatchedAndOffersToChangeTheSetup() =
        runComposeUiTest {
            val repo = StaticPsyncRepository(current = session("ready").copy(deckEmpty = true))
            setContent { PsyncSessionScreen(stateHolder = holder(repo), onBack = {}) }
            waitForIdle()

            onNodeWithTag(PsyncSessionTags.DECK_EMPTY).assertExists()
            onNodeWithText("Nobody matches your filters yet").assertExists()
            onNodeWithTag(PsyncSessionTags.EDIT_FILTERS_BUTTON).assertExists()
            onNodeWithTag(PsyncSessionTags.START_SESSION_BUTTON).assertExists()

            onNodeWithTag(PsyncSessionTags.deckSizeChip(10)).performClick()
            waitForIdle()
            kotlin.test.assertEquals(10, repo.suggestedDeckSize)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun anEmptyDealOffersOnlyTheDeckSizesThePlanAllows() =
        runComposeUiTest {
            val social = session("ready").copy(deckEmpty = true, deckSize = 25, maxDeckSize = 25)
            setContent { PsyncSessionScreen(stateHolder = holder(StaticPsyncRepository(current = social)), onBack = {}) }
            waitForIdle()

            onNodeWithTag(PsyncSessionTags.deckSizeChip(10)).assertExists()
            onNodeWithTag(PsyncSessionTags.deckSizeChip(25)).assertExists()
            onNodeWithTag(PsyncSessionTags.deckSizeChip(50)).assertDoesNotExist()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aFreeCoupleAlreadyAtTheirLargestDeckSeesNoSizeChoice() =
        runComposeUiTest {
            val free = session("ready").copy(deckEmpty = true, deckSize = 10, maxDeckSize = 10)
            setContent { PsyncSessionScreen(stateHolder = holder(StaticPsyncRepository(current = free)), onBack = {}) }
            waitForIdle()

            onNodeWithTag(PsyncSessionTags.DECK_EMPTY).assertExists()
            onNodeWithTag(PsyncSessionTags.deckSizeChip(10)).assertDoesNotExist()
            onNodeWithTag(PsyncSessionTags.deckSizeChip(25)).assertDoesNotExist()
            onNodeWithTag(PsyncSessionTags.deckSizeChip(50)).assertDoesNotExist()
            onNodeWithTag(PsyncSessionTags.EDIT_FILTERS_BUTTON).assertExists()
        }

    // ---- P-4: Widen distance ------------------------------------------------------------------

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun anEmptyDealOffersOneTapToWidenTheDistanceWithinThePlan() =
        runComposeUiTest {
            val empty =
                session("ready").copy(
                    deckEmpty = true,
                    filters = SwipeDeckRequestDto(radiusMeters = 25_000, minimumAge = 30),
                    maxRadiusMeters = 100_000,
                )
            val repo = StaticPsyncRepository(current = empty)
            setContent { PsyncSessionScreen(stateHolder = holder(repo), onBack = {}) }
            waitForIdle()

            onNodeWithText("Widen to 50 km").assertExists()
            onNodeWithTag(PsyncSessionTags.WIDEN_UPGRADE_BUTTON).assertDoesNotExist()
            onNodeWithTag(PsyncSessionTags.WIDEN_DISTANCE_BUTTON).performClick()
            waitForIdle()
            // Suggested, not applied: the partner agrees to it like any other change.
            kotlin.test.assertEquals(SwipeDeckRequestDto(radiusMeters = 50_000, minimumAge = 30), repo.suggestedFilters)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun anEmptyDealAtThePlansFarthestOffersThePlansInstead() =
        runComposeUiTest {
            var openedStore = false
            val atReach =
                session("ready").copy(deckEmpty = true, filters = SwipeDeckRequestDto(radiusMeters = 100_000), maxRadiusMeters = 100_000)
            val repo = StaticPsyncRepository(current = atReach)
            setContent { PsyncSessionScreen(stateHolder = holder(repo), onBack = {}, onOpenStore = { openedStore = true }) }
            waitForIdle()

            onNodeWithTag(PsyncSessionTags.WIDEN_DISTANCE_BUTTON).assertDoesNotExist()
            onNodeWithTag(PsyncSessionTags.WIDEN_UPGRADE_BUTTON).performClick()
            kotlin.test.assertTrue(openedStore)
            kotlin.test.assertNull(repo.suggestedFilters, "nothing is suggested beyond the plan's reach")
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun anEmptyDealAtTheLargestDistanceOffersNoWidening() =
        runComposeUiTest {
            val widest =
                session("ready").copy(deckEmpty = true, filters = SwipeDeckRequestDto(radiusMeters = 500_000), maxRadiusMeters = 500_000)
            setContent { PsyncSessionScreen(stateHolder = holder(StaticPsyncRepository(current = widest)), onBack = {}) }
            waitForIdle()

            onNodeWithTag(PsyncSessionTags.DECK_EMPTY).assertExists()
            onNodeWithTag(PsyncSessionTags.WIDEN_DISTANCE_BUTTON).assertDoesNotExist()
            onNodeWithTag(PsyncSessionTags.WIDEN_UPGRADE_BUTTON).assertDoesNotExist()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aDistanceBeyondThePlanOffersThePlans() =
        runComposeUiTest {
            var openedStore = false
            val repo =
                object : PsyncRepository by StaticPsyncRepository(current = null) {
                    override suspend fun createSession(
                        deckSize: Int,
                        filters: SwipeDeckRequestDto,
                    ): AppResult<PsyncSessionDto> =
                        AppResult.Failure(
                            AppError("PSYNC_DISTANCE_NOT_ALLOWED", "That's farther than your plan reaches. Pick a smaller distance, or upgrade to reach farther."),
                        )
                }
            setContent { PsyncSessionScreen(stateHolder = holder(repo), onBack = {}, onOpenStore = { openedStore = true }) }
            waitForIdle()

            onNodeWithTag(PsyncSessionTags.START_PSYNC_BUTTON).performClick()
            waitForIdle()
            onNodeWithTag(PsyncSessionTags.SEE_PLANS_BUTTON).performClick()
            kotlin.test.assertTrue(openedStore)
        }
}
