package com.pynapli.app.swipe

import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.MatchDto
import com.pynapli.shared.network.dto.SwipeAction
import com.pynapli.shared.network.dto.SwipeCardDto
import com.pynapli.shared.network.dto.SwipeDealbreakerKey
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SwipeStateHolderTest {
    @Test
    fun lifestyleAndLogisticsFiltersAreAskedAsChosenWithNoPaywall() =
        runTest {
            // Founder decision 2 (2026-11-26): every Swipe filter is free.
            val repository = FakeSwipeRepository(deck = SwipeDeckUi(cards = emptyList()))
            val stateHolder = SwipeStateHolder(repository)
            val chosen =
                SwipeFilters(
                    lifestyleTags = setOf(com.pynapli.app.grid.LifestyleTag.SoftSwap),
                    logisticsTags = setOf(com.pynapli.app.grid.LogisticsTag.Hosts),
                )

            stateHolder.applyFilters(chosen)

            assertEquals(listOf("soft_swap"), repository.deckRequests.last().lifestyleTags)
            assertEquals(listOf("hosts"), repository.deckRequests.last().logisticsTags)
            assertEquals(chosen, stateHolder.state.value.swipeFilters)
            assertNull(stateHolder.state.value.paywallMessage)
        }

    @Test
    fun anAgeRefusedLifestyleFilterIsTakenOutAndTheRestIsAskedAgain() =
        runTest {
            val repository = FakeSwipeRepository(deck = SwipeDeckUi(cards = listOf(swipeCard(userId = "t-1"))), refuseLifestyle = true)
            val stateHolder = SwipeStateHolder(repository)

            stateHolder.applyFilters(
                SwipeFilters(
                    lifestyleTags = setOf(com.pynapli.app.grid.LifestyleTag.SoftSwap),
                    logisticsTags = setOf(com.pynapli.app.grid.LogisticsTag.Hosts),
                ),
            )

            assertEquals(2, repository.deckLoadCount, "the refused ask, then the re-ask")
            val reasked = repository.deckRequests.last()
            assertTrue(reasked.lifestyleTags.isEmpty())
            assertEquals(listOf("hosts"), reasked.logisticsTags, "logistics is never age-gated")
            val state = stateHolder.state.value
            assertTrue(state.swipeFilters.lifestyleTags.isEmpty())
            assertEquals("AGE_VERIFICATION_REQUIRED", state.errorCode)
            assertEquals(LIFESTYLE_AGE_GATE_MESSAGE, state.errorMessage)
            assertNull(state.paywallMessage)
        }

    @Test
    fun aMatchGoesToTheAppWideMomentWithTheSwipedCardsNameAndPhoto() =
        runTest {
            val card = swipeCard(userId = "target-1").copy(displayName = "Maya", photoUrl = "https://cdn.test/maya.jpg")
            val repository =
                FakeSwipeRepository(
                    deck = SwipeDeckUi(deckSessionId = "s", cards = listOf(card)),
                    actionResult = AppResult.Success(MatchDto(matchId = "m-1", matchedUserId = "target-1", createdAt = "2026-11-18T00:00:00Z")),
                )
            val handedOff = mutableListOf<MatchDto>()
            val stateHolder = SwipeStateHolder(repository, onMatch = { handedOff += it })
            stateHolder.load()

            stateHolder.submitAction(card, SwipeAction.LIKE)

            val match = handedOff.single()
            assertEquals("m-1", match.matchId)
            assertEquals("Maya", match.matchedDisplayName)
            assertEquals("https://cdn.test/maya.jpg", match.matchedPhotoUrl)
            // The Swipe screen does not show its own copy on top of the app-wide one.
            assertNull(stateHolder.state.value.pendingMatch)
        }

    @Test
    fun pineappleLikeNoteOverTheLimitIsStoppedBeforeSending() =
        runTest {
            val card = swipeCard(userId = "target-1")
            val repository =
                FakeSwipeRepository(
                    deck = SwipeDeckUi(cards = listOf(card)),
                )
            val stateHolder = SwipeStateHolder(repository)

            stateHolder.load()
            stateHolder.submitPineappleLike(card, "x".repeat(141))

            val state = stateHolder.state.value
            assertEquals(0, repository.submitCount)
            assertEquals("Notes with a Pineapple Like are 140 characters or less.", state.errorMessage)
            assertEquals(card, state.topCard)
        }

    @Test
    fun pineappleLikeCarriesItsTrimmedNoteAndABlankNoteIsNoNote() =
        runTest {
            val first = swipeCard(userId = "target-1")
            val second = swipeCard(userId = "target-2")
            val repository = FakeSwipeRepository(deck = SwipeDeckUi(cards = listOf(first, second), deckSessionId = "deck-1"))
            val stateHolder = SwipeStateHolder(repository)

            stateHolder.load()
            stateHolder.submitPineappleLike(first, "  Loved your hiking photos  ")
            stateHolder.submitPineappleLike(second, "   ")

            assertEquals(
                listOf(
                    SwipeAction.PINEAPPLE_LIKE to "Loved your hiking photos",
                    SwipeAction.PINEAPPLE_LIKE to null,
                ),
                repository.submittedActions.map { it.action to it.noteText },
            )
        }

    @Test
    fun refusedNoteOffersToSendThePineappleLikeWithoutIt() =
        runTest {
            val card = swipeCard(userId = "target-1")
            val repository =
                FakeSwipeRepository(
                    deck = SwipeDeckUi(cards = listOf(card), deckSessionId = "deck-1"),
                    actionResult =
                        AppResult.Failure(
                            AppError("PINEAPPLE_LIKE_NOTE_NOT_ACCEPTED", "Not accepting notes.", recoverable = false),
                        ),
                )
            val stateHolder = SwipeStateHolder(repository)

            stateHolder.load()
            stateHolder.submitPineappleLike(card, "Hey there")

            assertEquals(card, stateHolder.state.value.noteRefusedCard)
            assertEquals(card, stateHolder.state.value.topCard)

            repository.actionResult = AppResult.Success(null)
            stateHolder.sendPineappleLikeWithoutNote()

            assertEquals(SwipeAction.PINEAPPLE_LIKE to null, repository.submittedActions.last().let { it.action to it.noteText })
            assertNull(stateHolder.state.value.noteRefusedCard)
            assertNull(stateHolder.state.value.topCard)
        }

    @Test
    fun recoverableFailureKeepsSwipeQueuedForRetry() =
        runTest {
            val card = swipeCard(userId = "target-1")
            val repository =
                FakeSwipeRepository(
                    deck = SwipeDeckUi(cards = listOf(card), deckSessionId = "deck-1"),
                    actionResult = AppResult.Failure(AppError("NETWORK_ERROR", "Offline", recoverable = true)),
                )
            val queueStore = FakeSwipeActionQueueStore()
            val stateHolder =
                SwipeStateHolder(
                    repository = repository,
                    actionIdFactory = { "action-1" },
                    queueStore = queueStore,
                )

            stateHolder.load()
            stateHolder.submitAction(card, SwipeAction.LIKE)

            assertEquals(1, repository.submitCount)
            assertEquals("action-1", repository.submittedActions.single().actionId)
            assertEquals("deck-1", repository.submittedActions.single().deckSessionId)
            assertEquals(1, stateHolder.state.value.pendingActionCount)
            assertEquals("action-1", queueStore.savedActions().single().actionId)
            assertNull(stateHolder.state.value.topCard)
            assertEquals("Swipe saved. We will retry when the connection is back.", stateHolder.state.value.errorMessage)

            repository.actionResult = AppResult.Success(null)
            stateHolder.retryPendingActions()

            assertEquals(2, repository.submitCount)
            assertEquals("action-1", repository.submittedActions.last().actionId)
            assertEquals(0, stateHolder.state.value.pendingActionCount)
            assertEquals(emptyList(), queueStore.savedActions())
            assertNull(stateHolder.state.value.errorMessage)
        }

    @Test
    fun nonRecoverableFailureRestoresCardAndClearsQueue() =
        runTest {
            val card = swipeCard(userId = "target-1")
            val repository =
                FakeSwipeRepository(
                    deck = SwipeDeckUi(cards = listOf(card), deckSessionId = "deck-1"),
                    actionResult = AppResult.Failure(AppError("INVALID_SWIPE_ACTION", "Card expired.", recoverable = false)),
                )
            val stateHolder = SwipeStateHolder(repository, actionIdFactory = { "action-1" })

            stateHolder.load()
            stateHolder.submitAction(card, SwipeAction.PASS)

            val state = stateHolder.state.value
            assertEquals(1, repository.submitCount)
            assertEquals(0, state.pendingActionCount)
            assertEquals(card, state.topCard)
            assertEquals("Card expired.", state.errorMessage)
        }

    @Test
    fun queueFullStopsAdditionalOptimisticActions() =
        runTest {
            val cards = (1..11).map { index -> swipeCard(userId = "target-$index") }
            val repository =
                FakeSwipeRepository(
                    deck = SwipeDeckUi(cards = cards, deckSessionId = "deck-1"),
                    actionResult = AppResult.Failure(AppError("NETWORK_ERROR", "Offline", recoverable = true)),
                )
            var actionIndex = 0
            val stateHolder = SwipeStateHolder(repository, actionIdFactory = { "action-${++actionIndex}" })

            stateHolder.load()
            repeat(10) {
                stateHolder.submitAction(stateHolder.state.value.topCard ?: error("expected top card"), SwipeAction.LIKE)
            }
            stateHolder.submitAction(stateHolder.state.value.topCard ?: error("expected top card"), SwipeAction.LIKE)

            val state = stateHolder.state.value
            assertEquals(10, state.pendingActionCount)
            assertEquals("SWIPE_ACTION_QUEUE_FULL", state.errorCode)
            assertEquals(cards[10], state.topCard)
            assertEquals(10, actionIndex)
        }

    @Test
    fun loadRestoresPersistedQueueAndRetriesWithStableActionId() =
        runTest {
            val card = swipeCard(userId = "target-1")
            val queued =
                QueuedSwipeAction(
                    actionId = "action-restored",
                    deckSessionId = "deck-old",
                    card = card,
                    action = SwipeAction.LIKE,
                )
            val queueStore =
                FakeSwipeActionQueueStore(
                    initialActions = mapOf("viewer-1" to listOf(queued)),
                )
            val repository =
                FakeSwipeRepository(
                    deck = SwipeDeckUi(cards = listOf(card), deckSessionId = "deck-new"),
                )
            val stateHolder =
                SwipeStateHolder(
                    repository = repository,
                    queueStore = queueStore,
                )

            stateHolder.load(ownerUserId = "viewer-1")

            val state = stateHolder.state.value
            assertEquals(1, repository.submitCount)
            assertEquals("action-restored", repository.submittedActions.single().actionId)
            assertEquals("deck-old", repository.submittedActions.single().deckSessionId)
            assertEquals(0, state.pendingActionCount)
            assertNull(state.topCard)
            assertEquals(emptyList(), queueStore.savedActions("viewer-1"))
        }

    @Test
    fun persistedQueueIsScopedByViewer() =
        runTest {
            val card = swipeCard(userId = "target-1")
            val queueStore =
                FakeSwipeActionQueueStore(
                    initialActions =
                        mapOf(
                            "viewer-1" to
                                listOf(
                                    QueuedSwipeAction(
                                        actionId = "action-other-viewer",
                                        deckSessionId = "deck-old",
                                        card = card,
                                        action = SwipeAction.LIKE,
                                    ),
                                ),
                        ),
                )
            val repository =
                FakeSwipeRepository(
                    deck = SwipeDeckUi(cards = listOf(card), deckSessionId = "deck-new"),
                )
            val stateHolder =
                SwipeStateHolder(
                    repository = repository,
                    queueStore = queueStore,
                )

            stateHolder.load(ownerUserId = "viewer-2")

            assertEquals(0, repository.submitCount)
            assertEquals(0, stateHolder.state.value.pendingActionCount)
            assertEquals(card, stateHolder.state.value.topCard)
            assertEquals("action-other-viewer", queueStore.savedActions("viewer-1").single().actionId)
        }

    @Test
    fun internalReloadKeepsKnownViewerQueueScope() =
        runTest {
            val card = swipeCard(userId = "target-1")
            val repository =
                FakeSwipeRepository(
                    deck = SwipeDeckUi(cards = listOf(card), deckSessionId = "deck-1"),
                    actionResult = AppResult.Failure(AppError("NETWORK_ERROR", "Offline", recoverable = true)),
                )
            val queueStore = FakeSwipeActionQueueStore()
            val stateHolder =
                SwipeStateHolder(
                    repository = repository,
                    actionIdFactory = { "action-viewer-scoped" },
                    queueStore = queueStore,
                )

            stateHolder.load(ownerUserId = "viewer-1")
            stateHolder.selectFilter(SwipeFilterType.Linked)
            stateHolder.submitAction(stateHolder.state.value.topCard!!, SwipeAction.LIKE)

            assertEquals("action-viewer-scoped", queueStore.savedActions("viewer-1").single().actionId)
            assertEquals(emptyList(), queueStore.savedActions())
        }

    @Test
    fun anonymousPendingQueueMigratesWhenViewerIdBecomesAvailable() =
        runTest {
            val card = swipeCard(userId = "target-1")
            val queued =
                QueuedSwipeAction(
                    actionId = "action-anonymous",
                    deckSessionId = "deck-old",
                    card = card,
                    action = SwipeAction.LIKE,
                )
            val queueStore =
                FakeSwipeActionQueueStore(
                    initialActions = mapOf("anonymous" to listOf(queued)),
                )
            val repository =
                FakeSwipeRepository(
                    deck = SwipeDeckUi(cards = listOf(card), deckSessionId = "deck-new"),
                    actionResult = AppResult.Failure(AppError("NETWORK_ERROR", "Offline", recoverable = true)),
                )
            val stateHolder =
                SwipeStateHolder(
                    repository = repository,
                    queueStore = queueStore,
                )

            stateHolder.load(ownerUserId = "viewer-1")

            assertEquals(1, repository.submitCount)
            assertEquals("action-anonymous", repository.submittedActions.single().actionId)
            assertEquals("action-anonymous", queueStore.savedActions("viewer-1").single().actionId)
            assertEquals(emptyList(), queueStore.savedActions())
            assertEquals(1, stateHolder.state.value.pendingActionCount)
        }

    @Test
    fun rewindRestoresRecoverableQueuedActionWithoutServerCall() =
        runTest {
            val card = swipeCard(userId = "target-1")
            val repository =
                FakeSwipeRepository(
                    deck = SwipeDeckUi(cards = listOf(card), deckSessionId = "deck-1"),
                    actionResult = AppResult.Failure(AppError("NETWORK_ERROR", "Offline", recoverable = true)),
                )
            val queueStore = FakeSwipeActionQueueStore()
            val stateHolder =
                SwipeStateHolder(
                    repository = repository,
                    actionIdFactory = { "action-1" },
                    queueStore = queueStore,
                )

            stateHolder.load()
            stateHolder.submitAction(card, SwipeAction.LIKE)
            stateHolder.rewind()

            val state = stateHolder.state.value
            assertEquals(1, repository.submitCount)
            assertEquals(0, repository.rewindCount)
            assertEquals(0, state.pendingActionCount)
            assertEquals(emptyList(), queueStore.savedActions())
            assertEquals(card, state.topCard)
            assertNull(state.errorMessage)
        }

    @Test
    fun rewindPrependsServerRestoredCardAndDeckSession() =
        runTest {
            val first = swipeCard(userId = "target-1")
            val restored = swipeCard(userId = "target-2").copy(rankToken = "rank-restored")
            val repository =
                FakeSwipeRepository(
                    deck = SwipeDeckUi(cards = listOf(first), deckSessionId = "deck-1"),
                    rewindResult =
                        AppResult.Success(
                            SwipeRewindUi(
                                deckSessionId = "deck-restored",
                                card = restored,
                            ),
                        ),
                )
            val stateHolder = SwipeStateHolder(repository)

            stateHolder.load()
            stateHolder.rewind()

            val state = stateHolder.state.value
            assertEquals(1, repository.rewindCount)
            assertEquals("deck-restored", state.deckSessionId)
            assertEquals(restored, state.topCard)
            assertNull(state.errorMessage)
        }

    @Test
    fun rewindOfANotedPineappleLikeSaysTheUnitStaysUsed() =
        runTest {
            // RT-4 (R7): the server keeps a noted Pineapple Like's unit; the deck says so once.
            val first = swipeCard(userId = "target-1")
            val restored = swipeCard(userId = "target-2").copy(rankToken = "rank-restored")
            val repository =
                FakeSwipeRepository(
                    deck = SwipeDeckUi(cards = listOf(first), deckSessionId = "deck-1"),
                    rewindResult =
                        AppResult.Success(
                            SwipeRewindUi(
                                deckSessionId = "deck-restored",
                                card = restored,
                                pineappleRefunded = false,
                            ),
                        ),
                )
            val stateHolder = SwipeStateHolder(repository)

            stateHolder.load()
            stateHolder.rewind()

            val state = stateHolder.state.value
            assertEquals(restored, state.topCard)
            assertEquals(PINEAPPLE_NOTE_NOT_REFUNDED, state.errorCode)
            assertEquals("Your note was already delivered, so this Pineapple Like stays used.", state.errorMessage)
            // The rewind worked: the notice is information, drawn neutral rather than as an error.
            assertTrue(isInformationalSwipeNotice(state.errorCode))
            assertFalse(isInformationalSwipeNotice("PINEAPPLE_LIKE_INVENTORY_REQUIRED"))
        }

    @Test
    fun rewindOfARefundedPineappleLikeShowsNoNotice() =
        runTest {
            val first = swipeCard(userId = "target-1")
            val restored = swipeCard(userId = "target-2").copy(rankToken = "rank-restored")
            val repository =
                FakeSwipeRepository(
                    deck = SwipeDeckUi(cards = listOf(first), deckSessionId = "deck-1"),
                    rewindResult =
                        AppResult.Success(
                            SwipeRewindUi(deckSessionId = "deck-restored", card = restored, pineappleRefunded = true),
                        ),
                )
            val stateHolder = SwipeStateHolder(repository)

            stateHolder.load()
            stateHolder.rewind()

            assertNull(stateHolder.state.value.errorMessage)
        }

    @Test
    fun loadStoresNextCursorAndAutoLoadsAdditionalPage() =
        runTest {
            val firstPage = (1..3).map { swipeCard(userId = "p1-$it") }
            val secondPage = (1..3).map { swipeCard(userId = "p2-$it") }
            val repository =
                FakeSwipeRepository(
                    deck = SwipeDeckUi(cards = firstPage, deckSessionId = "deck-1", nextCursor = "cursor-1"),
                    pagesByCursor =
                        mapOf(
                            "cursor-1" to SwipeDeckUi(cards = secondPage, deckSessionId = "deck-1", nextCursor = null),
                        ),
                )
            val stateHolder = SwipeStateHolder(repository)

            stateHolder.load()

            val afterInitialLoad = stateHolder.state.value
            assertEquals("cursor-1", afterInitialLoad.nextCursor)
            assertEquals(3, afterInitialLoad.cards.size)
            assertTrue(afterInitialLoad.hasMore)
            assertEquals(1, repository.deckLoadCount)
            assertEquals(listOf<String?>(null), repository.deckCursors)

            stateHolder.submitAction(stateHolder.state.value.topCard ?: error("expected top card"), SwipeAction.PASS)
            stateHolder.loadMoreIfNeeded()

            val afterPaging = stateHolder.state.value
            assertEquals(2, repository.deckLoadCount)
            assertEquals(listOf<String?>(null, "cursor-1"), repository.deckCursors)
            assertEquals(listOf("p1-2", "p1-3", "p2-1", "p2-2", "p2-3"), afterPaging.cards.map { it.userId })
            assertNull(afterPaging.nextCursor)
            assertFalse(afterPaging.isPaging)
        }

    @Test
    fun loadMoreSkipsWhenAboveThresholdOrNoCursor() =
        runTest {
            // More than LOAD_MORE_THRESHOLD cards remain, so no prefetch should fire yet.
            val cards = (1..LOAD_MORE_THRESHOLD + 2).map { swipeCard(userId = "card-$it") }
            val repository =
                FakeSwipeRepository(
                    deck = SwipeDeckUi(cards = cards, deckSessionId = "deck-1", nextCursor = "cursor-1"),
                    pagesByCursor =
                        mapOf(
                            "cursor-1" to SwipeDeckUi(cards = emptyList(), deckSessionId = "deck-1", nextCursor = null),
                        ),
                )
            val stateHolder = SwipeStateHolder(repository)

            stateHolder.load()
            stateHolder.loadMoreIfNeeded()

            assertEquals(1, repository.deckLoadCount)
        }

    @Test
    fun loadMoreFiltersOutAlreadyVisibleAndPendingCards() =
        runTest {
            val first = swipeCard(userId = "shared-1")
            val onlyOnFirstPage = swipeCard(userId = "first-only")
            val duplicate = swipeCard(userId = "shared-1")
            val freshSecondPageCard = swipeCard(userId = "second-only")
            val repository =
                FakeSwipeRepository(
                    deck =
                        SwipeDeckUi(
                            cards = listOf(first, onlyOnFirstPage),
                            deckSessionId = "deck-1",
                            nextCursor = "cursor-1",
                        ),
                    pagesByCursor =
                        mapOf(
                            "cursor-1" to
                                SwipeDeckUi(
                                    cards = listOf(duplicate, freshSecondPageCard),
                                    deckSessionId = "deck-1",
                                    nextCursor = null,
                                ),
                        ),
                    actionResult = AppResult.Failure(AppError("NETWORK_ERROR", "Offline", recoverable = true)),
                )
            val stateHolder = SwipeStateHolder(repository, actionIdFactory = { "queued-action" })

            stateHolder.load()
            stateHolder.submitAction(stateHolder.state.value.topCard ?: error("expected top card"), SwipeAction.LIKE)
            stateHolder.loadMoreIfNeeded()

            val state = stateHolder.state.value
            assertEquals(1, state.pendingActionCount)
            assertEquals(listOf("first-only", "second-only"), state.cards.map { it.userId })
        }

    @Test
    fun applyFiltersIssuesFreshDeckRequestMatchingFilters() =
        runTest {
            // FILTERS_SPEC L401: applying filters must request a new deck session — not
            // mutate the existing one. The new request must carry the user's filter
            // selection so the server can rank/relax against the right surface.
            val card = swipeCard(userId = "target-1")
            val repository =
                FakeSwipeRepository(
                    deck = SwipeDeckUi(cards = listOf(card), deckSessionId = "deck-1"),
                )
            val stateHolder = SwipeStateHolder(repository)

            stateHolder.load()
            assertEquals(1, repository.deckLoadCount)

            val customized =
                SwipeFilters.defaults.copy(
                    singles = true,
                    radiusMeters = 10_000,
                    minimumAge = 30,
                    maximumAge = 45,
                    dealbreakers = setOf(SwipeDealbreakerKey.AGE, SwipeDealbreakerKey.DISTANCE),
                )
            stateHolder.applyFilters(customized)

            assertEquals(2, repository.deckLoadCount)
            val applied = repository.deckRequests.last()
            assertEquals(10_000, applied.radiusMeters)
            assertEquals(30, applied.minimumAge)
            assertEquals(45, applied.maximumAge)
            assertEquals(listOf(SwipeFilters.SINGLES_CONTEXT), applied.relationshipContexts)
            assertEquals(
                setOf(SwipeDealbreakerKey.AGE, SwipeDealbreakerKey.DISTANCE),
                applied.dealbreakers,
            )
            assertNull(applied.cursor)
            assertEquals(customized, stateHolder.state.value.swipeFilters)
        }

    @Test
    fun applyFiltersDefaultsRestoresDefaultRequest() =
        runTest {
            // Clear-all in the sheet (C3) goes through applyFilters(defaults). Verify the
            // resulting request DTO matches the default surface so the server hydrates an
            // unfiltered deck — no dealbreakers, default radius, no contexts.
            val repository =
                FakeSwipeRepository(
                    deck = SwipeDeckUi(cards = emptyList(), deckSessionId = "deck-1"),
                )
            val stateHolder = SwipeStateHolder(repository)

            stateHolder.load()
            stateHolder.applyFilters(SwipeFilters.defaults.copy(linked = true))
            stateHolder.applyFilters(SwipeFilters.defaults)

            assertEquals(3, repository.deckLoadCount)
            val cleared = repository.deckRequests.last()
            assertEquals(SwipeFilters.DEFAULT_RADIUS_METERS, cleared.radiusMeters)
            assertEquals(emptyList<String>(), cleared.relationshipContexts)
            assertEquals(emptySet<String>(), cleared.dealbreakers)
            assertNull(cleared.linkedOnly)
            assertEquals(SwipeFilters.defaults, stateHolder.state.value.swipeFilters)
        }

    @Test
    fun verifiedCouplesFilterReachesTheRequestCountsAsActiveAndClears() =
        runTest {
            val repository =
                FakeSwipeRepository(
                    deck = SwipeDeckUi(cards = emptyList(), deckSessionId = "deck-1"),
                )
            val stateHolder = SwipeStateHolder(repository)

            stateHolder.load()
            stateHolder.applyFilters(SwipeFilters.defaults.copy(verifiedCouples = true))

            val applied = repository.deckRequests.last()
            assertEquals(true, applied.verifiedCouplesOnly)
            // The separate "Linked" filter stays as the viewer left it.
            assertNull(applied.linkedOnly)
            assertEquals(1, stateHolder.state.value.swipeFilters.activeCount)

            stateHolder.applyFilters(SwipeFilters.defaults)
            assertEquals(false, repository.deckRequests.last().verifiedCouplesOnly)
            assertEquals(0, stateHolder.state.value.swipeFilters.activeCount)
        }

    @Test
    fun aDeckRefusedForLackOfALocationAsksForItLikeTheGridAndDealsOnceSent() =
        runTest {
            // LOC-1: LOCATION_REQUIRED is the Grid's location prompt on Swipe too, never "Couldn't load your deck".
            val card = swipeCard(userId = "target-1")
            val repository = FakeSwipeRepository(deck = SwipeDeckUi(cards = listOf(card), deckSessionId = "deck-1"))
            repository.firstPageFailure = AppError("LOCATION_REQUIRED", "Location is required before loading the deck.")
            val stateHolder = SwipeStateHolder(repository)

            stateHolder.load()
            assertTrue(stateHolder.state.value.needsLocation)

            repository.firstPageFailure = null
            stateHolder.load()
            assertFalse(stateHolder.state.value.needsLocation)
            assertEquals(card, stateHolder.state.value.topCard)
        }

    @Test
    fun aDeckRefusedForLackOfALocationFeedsTheSilentHeal() =
        runTest {
            // LOC-1: the heal runs from Swipe as from the Grid (GridStateHolder.markServerLocationMissing).
            val repository = FakeSwipeRepository(deck = SwipeDeckUi(cards = listOf(swipeCard(userId = "target-1")), deckSessionId = "deck-1"))
            repository.firstPageFailure = AppError("LOCATION_REQUIRED", "Location is required before loading the deck.")
            var missing = 0
            val stateHolder = SwipeStateHolder(repository, onLocationRequired = { missing += 1 })

            stateHolder.load()
            assertEquals(1, missing)

            repository.firstPageFailure = AppError("NETWORK_ERROR", "Offline")
            stateHolder.load()
            assertEquals(1, missing, "only LOCATION_REQUIRED says the server holds no location")
        }

    @Test
    fun onlyAnEmptyDeckRefusedForLocationNeedsALocation() {
        val card = swipeCard(userId = "target-1")
        assertTrue(SwipeUiState(errorCode = "LOCATION_REQUIRED", errorMessage = "Share your location.").needsLocation)
        assertFalse(SwipeUiState(errorCode = "NETWORK_ERROR", errorMessage = "Offline").needsLocation)
        assertFalse(SwipeUiState(cards = listOf(card), errorCode = "LOCATION_REQUIRED", errorMessage = "Share your location.").needsLocation)
    }

    @Test
    fun rewindEntitlementFailureShowsPaywallMessage() =
        runTest {
            val card = swipeCard(userId = "target-1")
            val repository =
                FakeSwipeRepository(
                    deck = SwipeDeckUi(cards = listOf(card), deckSessionId = "deck-1"),
                    rewindResult =
                        AppResult.Failure(
                            AppError("ENTITLEMENT_REQUIRED", "Upgrade required.", recoverable = false),
                        ),
                )
            val stateHolder = SwipeStateHolder(repository)

            stateHolder.load()
            stateHolder.rewind()

            val state = stateHolder.state.value
            assertEquals(1, repository.rewindCount)
            assertEquals("Rewind is included with Social or Select.", state.paywallMessage)
            assertNull(state.errorMessage)
            assertEquals(card, state.topCard)
        }

    @Test
    fun aSwipeTheServerCanNoLongerAcceptIsDroppedTheRestReplayAndTheDeckIsReDealt() =
        runTest {
            // S2-1: two swipes queued offline; back online the first card's token is past the 24-hour
            // window, the second is still accepted.
            val first = swipeCard(userId = "target-1")
            val second = swipeCard(userId = "target-2")
            val third = swipeCard(userId = "target-3")
            val repository =
                FakeSwipeRepository(
                    deck = SwipeDeckUi(cards = listOf(first, second, third), deckSessionId = "deck-1"),
                    actionResult = AppResult.Failure(AppError("NETWORK_ERROR", "Offline", recoverable = true)),
                )
            var actionIndex = 0
            val stateHolder = SwipeStateHolder(repository, actionIdFactory = { "action-${++actionIndex}" })
            stateHolder.load()
            stateHolder.submitAction(first, SwipeAction.LIKE)
            stateHolder.submitAction(second, SwipeAction.PASS)
            assertEquals(2, stateHolder.state.value.pendingActionCount)

            repository.actionResult = AppResult.Success(null)
            repository.actionResultsByTarget["target-1"] =
                AppResult.Failure(AppError("STALE_SWIPE_DECK_SESSION", "Refresh your swipe deck and try again.", recoverable = false))
            stateHolder.retryPendingActions()

            val state = stateHolder.state.value
            // The dead swipe is gone for good, the live one was sent, and nothing is left queued.
            assertEquals(0, state.pendingActionCount)
            // action-1 tried twice offline and once more (refused for good); action-2 sent once.
            assertEquals(listOf("action-1", "action-1", "action-1", "action-2"), repository.submittedActions.map { it.actionId })
            // A fresh deck was dealt and the user is told honestly.
            assertEquals(2, repository.deckLoadCount)
            assertEquals(SWIPE_ACTIONS_DROPPED, state.errorCode)
            assertEquals("One swipe was too old to save, so we refreshed your deck.", state.errorMessage)
        }

    @Test
    fun aDeckSessionThatEndedUnderTheCursorIsReDealtNotStranded() =
        runTest {
            val card = swipeCard(userId = "target-1")
            val repository =
                FakeSwipeRepository(
                    deck = SwipeDeckUi(cards = listOf(card), deckSessionId = "deck-1", nextCursor = "cursor-1"),
                    cursorFailureCode = "STALE_SWIPE_DECK_SESSION",
                )
            val stateHolder = SwipeStateHolder(repository)
            stateHolder.load()

            stateHolder.loadMoreIfNeeded()

            val state = stateHolder.state.value
            assertEquals(listOf<String?>(null, "cursor-1", null), repository.deckCursors)
            assertFalse(state.isPaging)
            assertNull(state.errorCode)
            assertEquals(card, state.topCard)
        }

    @Test
    fun aDeckOlderThanTwentyFiveMinutesIsMarkedStaleOnReturn() =
        runTest {
            var now = 1_000_000L
            val repository = FakeSwipeRepository(deck = SwipeDeckUi(cards = listOf(swipeCard("target-1")), deckSessionId = "deck-1"))
            val stateHolder = SwipeStateHolder(repository, nowMillis = { now })

            stateHolder.markStaleIfDeckExpired()
            assertFalse(stateHolder.deckStale.value) // nothing dealt yet

            stateHolder.load()
            now += 24L * 60L * 1000L
            stateHolder.markStaleIfDeckExpired()
            assertFalse(stateHolder.deckStale.value)

            now += 2L * 60L * 1000L
            stateHolder.markStaleIfDeckExpired()
            assertTrue(stateHolder.deckStale.value)
        }

    @Test
    fun aRewoundCardIsSwipedWithItsOwnDeckSession() =
        runTest {
            val deckCard = swipeCard(userId = "target-1")
            val rewound = swipeCard(userId = "target-9")
            val repository =
                FakeSwipeRepository(
                    deck = SwipeDeckUi(cards = listOf(deckCard), deckSessionId = "deck-1"),
                    rewindResult = AppResult.Success(SwipeRewindUi(deckSessionId = "rewind-session", card = rewound)),
                )
            var actionIndex = 0
            val stateHolder = SwipeStateHolder(repository, actionIdFactory = { "action-${++actionIndex}" })
            stateHolder.load()

            stateHolder.rewind()
            stateHolder.submitAction(rewound, SwipeAction.LIKE)
            stateHolder.submitAction(deckCard, SwipeAction.PASS)

            assertEquals(
                listOf("rewind-session", "deck-1"),
                repository.submittedActions.map { it.deckSessionId },
            )
        }

    @Test
    fun aPineappleNoteRefusedAfterAReDealIsSentWithoutTheNoteInItsOwnSession() =
        runTest {
            // S2-1 review: the Pineapple Like (with a note) was queued offline from deck-1; the deck was then
            // re-dealt as deck-2. The refused card goes back with deck-1, which its token belongs to.
            val card = swipeCard(userId = "target-1")
            val other = swipeCard(userId = "target-2")
            val repository =
                FakeSwipeRepository(
                    deck = SwipeDeckUi(cards = listOf(card, other), deckSessionId = "deck-1"),
                    actionResult = AppResult.Failure(AppError("NETWORK_ERROR", "Offline", recoverable = true)),
                )
            val stateHolder = SwipeStateHolder(repository)
            stateHolder.load()
            stateHolder.submitPineappleLike(card, noteText = "Hi there")

            repository.deck = SwipeDeckUi(cards = listOf(card, swipeCard(userId = "target-3")), deckSessionId = "deck-2")
            repository.actionResult =
                AppResult.Failure(AppError(PINEAPPLE_NOTE_NOT_ACCEPTED, "They aren't accepting notes.", recoverable = false))
            stateHolder.load()

            assertEquals(card, stateHolder.state.value.noteRefusedCard)
            assertEquals(card, stateHolder.state.value.topCard)
            repository.actionResult = AppResult.Success(null)
            stateHolder.sendPineappleLikeWithoutNote()

            val sent = repository.submittedActions.last()
            assertEquals("deck-1", sent.deckSessionId)
            assertNull(sent.noteText)
            assertEquals(0, stateHolder.state.value.pendingActionCount)
        }

    @Test
    fun swipesLostToAnEndedCityBrowseAreCountedAndTheNoticeSurvivesTheReload() =
        runTest {
            val first = swipeCard(userId = "target-1")
            val second = swipeCard(userId = "target-2")
            val repository =
                FakeSwipeRepository(
                    deck = SwipeDeckUi(cards = listOf(first, second, swipeCard(userId = "target-3")), deckSessionId = "deck-1"),
                    actionResult = AppResult.Failure(AppError("NETWORK_ERROR", "Offline", recoverable = true)),
                )
            var browseRejected = 0
            val stateHolder =
                SwipeStateHolder(repository, browseToken = { "browse-1" }, onBrowseTokenRejected = { browseRejected += 1 })
            stateHolder.load()
            stateHolder.submitAction(first, SwipeAction.LIKE)
            stateHolder.submitAction(second, SwipeAction.PASS)

            repository.actionResult =
                AppResult.Failure(AppError(INVALID_BROWSE_TOKEN, "That city browse ended.", recoverable = false))
            stateHolder.retryPendingActions()

            assertEquals(1, browseRejected)
            assertEquals(0, stateHolder.state.value.pendingActionCount)
            val notice = "Your city browse ended, so 2 swipes weren't saved."
            assertEquals(notice, stateHolder.state.value.errorMessage)

            // Back to nearby: the reload clears errors, then the notice is shown again.
            stateHolder.load()
            assertEquals(SWIPE_ACTIONS_DROPPED, stateHolder.state.value.errorCode)
            assertEquals(notice, stateHolder.state.value.errorMessage)
        }

    @Test
    fun aCardAnotherDeviceAlreadySwipedIsDroppedQuietly() =
        runTest {
            val card = swipeCard(userId = "target-1")
            val repository =
                FakeSwipeRepository(
                    deck = SwipeDeckUi(cards = listOf(card, swipeCard(userId = "target-2")), deckSessionId = "deck-1"),
                    actionResult = AppResult.Failure(AppError(SWIPE_CARD_ALREADY_USED, "That swipe was already saved.", recoverable = false)),
                )
            val stateHolder = SwipeStateHolder(repository)
            stateHolder.load()

            stateHolder.submitAction(card, SwipeAction.LIKE)

            val state = stateHolder.state.value
            assertEquals(0, state.pendingActionCount)
            assertNull(state.errorCode)
            assertNull(state.errorMessage)
            assertEquals(1, repository.deckLoadCount)
            assertEquals("target-2", state.topCard?.userId)
        }

    @Test
    fun droppedSwipeCopyNamesAnEndedBrowse() {
        assertEquals("Your city browse ended, so your swipe wasn't saved.", DroppedSwipeActions(browseEnded = 1).message())
        assertEquals("Your city browse ended, so 3 swipes weren't saved.", DroppedSwipeActions(browseEnded = 3).message())
        assertEquals("2 swipes couldn't be saved. We refreshed your deck.", DroppedSwipeActions(stale = 1, browseEnded = 1).message())
    }

    @Test
    fun matchesYouIsAskedByDefaultAndShowEveryoneAsksAgainKeepingTheFilters() =
        runTest {
            // S2-4a: an empty "Matches you" deck that "Everyone" would fill.
            val repository = FakeSwipeRepository(deck = SwipeDeckUi(cards = emptyList(), everyoneWouldShowMore = true))
            val stateHolder = SwipeStateHolder(repository)
            stateHolder.applyFilters(SwipeFilters(minimumAge = 30, maximumAge = 50))

            assertFalse(repository.deckRequests.last().showEveryone)
            assertTrue(stateHolder.state.value.everyoneWouldShowMore)

            repository.deck = SwipeDeckUi(cards = listOf(SwipeCardDto(userId = "a", displayName = "Sam", displayAge = 31, rankToken = "swipe:v1:a")))
            stateHolder.setShowEveryone(true)

            val asked = repository.deckRequests.last()
            assertTrue(asked.showEveryone)
            assertEquals(30, asked.minimumAge)
            assertEquals(50, asked.maximumAge)
            assertTrue(stateHolder.state.value.swipeFilters.showEveryone)
            assertFalse(stateHolder.state.value.everyoneWouldShowMore)
            assertEquals(
                listOf("a"),
                stateHolder.state.value.cards
                    .map { it.userId },
            )

            // Asking for the mode it is already in deals nothing new.
            val loads = repository.deckLoadCount
            stateHolder.setShowEveryone(true)
            assertEquals(loads, repository.deckLoadCount)
        }

    @Test
    fun theFilterSheetsEveryoneChoiceIsSentAndQuickPresetsKeepIt() =
        runTest {
            val repository = FakeSwipeRepository(deck = SwipeDeckUi(cards = emptyList()))
            val stateHolder = SwipeStateHolder(repository)

            stateHolder.applyFilters(SwipeFilters(showEveryone = true))
            assertTrue(repository.deckRequests.last().showEveryone)

            stateHolder.selectFilter(SwipeFilterType.Linked)
            assertTrue(repository.deckRequests.last().showEveryone)
            assertEquals(true, repository.deckRequests.last().linkedOnly)

            // Clear all resets the filters but keeps the deck mode (S2-4a review): still "Everyone".
            stateHolder.clearFilters()
            assertTrue(repository.deckRequests.last().showEveryone)
            assertEquals(null, repository.deckRequests.last().linkedOnly)
            assertEquals(SwipeFilters.defaults.copy(showEveryone = true), stateHolder.state.value.swipeFilters)

            // ...and from "Matches you" it stays "Matches you".
            stateHolder.setShowEveryone(false)
            stateHolder.applyFilters(SwipeFilters.defaults.copy(linked = true))
            stateHolder.clearFilters()
            assertFalse(repository.deckRequests.last().showEveryone)
            assertEquals(SwipeFilters.defaults, stateHolder.state.value.swipeFilters)
        }
}

private class FakeSwipeRepository(
    // A var so a test can hand out a different deck (a re-deal with a new session).
    var deck: SwipeDeckUi,
    var actionResult: AppResult<MatchDto?> = AppResult.Success(null),
    var rewindResult: AppResult<SwipeRewindUi?> = AppResult.Success(null),
    private val pagesByCursor: Map<String, SwipeDeckUi> = emptyMap(),
    // Refuses lifestyle tags the way the server's age gate does for an unverified viewer.
    private val refuseLifestyle: Boolean = false,
    // S2-1: a cursor page refused with this code (e.g. the deck session ended under it).
    private val cursorFailureCode: String? = null,
) : SwipeRepository {
    // LOC-1: a first-page refusal (e.g. LOCATION_REQUIRED when the server holds no location).
    var firstPageFailure: AppError? = null

    // S2-1: per-target answers, checked before [actionResult].
    val actionResultsByTarget = mutableMapOf<String, AppResult<MatchDto?>>()

    var submitCount = 0
        private set
    var rewindCount = 0
        private set
    var deckLoadCount = 0
        private set
    val deckCursors = mutableListOf<String?>()
    val deckRequests = mutableListOf<SwipeDeckRequestDto>()
    val submittedActions = mutableListOf<QueuedSwipeAction>()

    override suspend fun loadDeck(request: SwipeDeckRequestDto): AppResult<SwipeDeckUi> {
        deckLoadCount += 1
        deckCursors += request.cursor
        deckRequests += request
        firstPageFailure?.takeIf { request.cursor == null }?.let { return AppResult.Failure(it) }
        if (refuseLifestyle && request.lifestyleTags.isNotEmpty()) {
            return AppResult.Failure(AppError("AGE_VERIFICATION_REQUIRED", "Age verification is required for this feature."))
        }
        val payload =
            if (request.cursor == null) {
                deck
            } else if (cursorFailureCode != null) {
                return AppResult.Failure(AppError(cursorFailureCode, "Refresh your swipe deck and try again.", recoverable = false))
            } else {
                pagesByCursor[request.cursor!!]
                    ?: return AppResult.Failure(AppError("UNKNOWN_CURSOR", "no fake page for ${request.cursor}", recoverable = false))
            }
        return AppResult.Success(payload)
    }

    override suspend fun submitAction(action: QueuedSwipeAction): AppResult<MatchDto?> {
        submitCount += 1
        submittedActions += action
        return actionResultsByTarget[action.card.userId] ?: actionResult
    }

    override suspend fun rewind(): AppResult<SwipeRewindUi?> {
        rewindCount += 1
        return rewindResult
    }
}

private class FakeSwipeActionQueueStore(
    initialActions: Map<String, List<QueuedSwipeAction>> = emptyMap(),
) : SwipeActionQueueStore {
    private val actionsByOwner = initialActions.mapValues { it.value.toMutableList() }.toMutableMap()

    override suspend fun load(ownerUserId: String?): List<QueuedSwipeAction> = actionsByOwner[ownerUserId.ownerKey()].orEmpty()

    override suspend fun save(
        ownerUserId: String?,
        actions: List<QueuedSwipeAction>,
    ) {
        actionsByOwner[ownerUserId.ownerKey()] = actions.toMutableList()
    }

    override suspend fun clear(ownerUserId: String?) {
        actionsByOwner.remove(ownerUserId.ownerKey())
    }

    fun savedActions(ownerUserId: String? = null): List<QueuedSwipeAction> = actionsByOwner[ownerUserId.ownerKey()].orEmpty()

    private fun String?.ownerKey(): String = this?.trim()?.takeIf { it.isNotEmpty() } ?: "anonymous"
}

private fun swipeCard(userId: String): SwipeCardDto =
    SwipeCardDto(
        userId = userId,
        displayName = "Maya",
        rankToken = "swipe:test:$userId",
    )
