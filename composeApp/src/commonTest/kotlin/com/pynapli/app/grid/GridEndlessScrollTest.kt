package com.pynapli.app.grid

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** G3-D endless scroll: the next page is asked for early, once, and never disturbs what is shown. */
class GridEndlessScrollTest {
    @Test
    fun aPhoneAsksForTheNextPageAboutTwoScreensBeforeTheEnd() {
        // A phone shows about 6 rows of 3: 18 items, so the lookahead is 31 cards (~1.75 screens).
        assertEquals(31, gridPrefetchLookahead(visibleItemCount = 18))
        val cardCount = 60
        assertTrue(endlessTrigger(lastVisibleCard = cardCount - 1 - 31, visible = 18, cardCount = cardCount))
        assertFalse(endlessTrigger(lastVisibleCard = cardCount - 1 - 32, visible = 18, cardCount = cardCount))
        // Not only at the last row, as before (9 cards from the end).
        assertTrue(endlessTrigger(lastVisibleCard = 30, visible = 18, cardCount = cardCount))
    }

    @Test
    fun theLookaheadHasAFloorAndStaysBelowOnePage() {
        assertEquals(GRID_PREFETCH_MIN_CARDS, gridPrefetchLookahead(visibleItemCount = 3))
        assertEquals(GRID_PREFETCH_MIN_CARDS, gridPrefetchLookahead(visibleItemCount = 0))
        // A wide web pane showing 60 tiles: capped strictly below the smallest plan page (60).
        assertEquals(GRID_PREFETCH_MAX_CARDS, gridPrefetchLookahead(visibleItemCount = 60))
        assertTrue(GRID_PREFETCH_MAX_CARDS < 60)
    }

    @Test
    fun onAWidePaneALandedPageDoesNotTriggerAnotherWithoutAScroll() {
        // The viewer sits at the very end of 120 cards with 60 tiles on screen: one page is asked for.
        assertTrue(endlessTrigger(lastVisibleCard = 119, visible = 60, cardCount = 120))
        // That page (60 more) lands with the viewer in the same place: no second request until they scroll.
        assertFalse(endlessTrigger(lastVisibleCard = 119, visible = 60, cardCount = 180))
    }

    @Test
    fun noRequestWhileOneIsInFlightAfterAFailureOrWithoutANextPage() {
        assertFalse(endlessTrigger(lastVisibleCard = 59, visible = 18, cardCount = 60, isLoadingMore = true))
        assertFalse(endlessTrigger(lastVisibleCard = 59, visible = 18, cardCount = 60, loadMoreFailed = true))
        assertFalse(endlessTrigger(lastVisibleCard = 59, visible = 18, cardCount = 60, canLoadMore = false))
        assertFalse(endlessTrigger(lastVisibleCard = -1, visible = 0, cardCount = 60), "nothing laid out yet")
        assertFalse(endlessTrigger(lastVisibleCard = -1, visible = 0, cardCount = 0))
    }

    @Test
    fun concurrentLoadMoreCallsSendTheCursorOnce() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val repository =
                EndlessScrollGatedFeeds(
                    first = GridFeedUi(cards = endlessCards("a", 1..6), nextCursor = "p2"),
                    pages = mapOf("p2" to GridFeedUi(cards = endlessCards("a", 7..12), nextCursor = "p3")),
                    gate = gate,
                )
            val holder = GridStateHolder(repository)
            holder.load()

            // The prefetch trigger, the removal backfill and a Retry all asking while one is on the wire.
            val first = async { holder.loadMore() }
            runCurrent()
            val second = async { holder.loadMore() }
            val third = async { holder.loadMore() }
            runCurrent()
            assertTrue(holder.state.value.isLoadingMore)
            gate.complete(Unit)
            first.await()
            second.await()
            third.await()

            assertEquals(listOf("p2"), repository.pageRequests, "one request for the cursor, not three")
            assertEquals(
                (1..12).map { "a$it" },
                holder.state.value.cards
                    .map { it.id },
            )
            assertEquals("p3", holder.state.value.nextCursor)
            assertFalse(holder.state.value.isLoadingMore)
        }

    @Test
    fun aPageStartedBeforeAReloadNeverReleasesTheNextPagesFlag() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val repository =
                EndlessScrollGatedFeeds(
                    first = GridFeedUi(cards = endlessCards("a", 1..6), nextCursor = "old"),
                    pages =
                        mapOf(
                            "old" to GridFeedUi(cards = endlessCards("x", 1..3), nextCursor = null),
                            "new" to GridFeedUi(cards = endlessCards("b", 7..9), nextCursor = null),
                        ),
                    gate = gate,
                )
            val holder = GridStateHolder(repository)
            holder.load()

            // Page "old" is on the wire when a reload lands with a new order and cursor.
            val stale = async { holder.loadMore() }
            runCurrent()
            repository.first = GridFeedUi(cards = endlessCards("a", 1..6), nextCursor = "new")
            holder.load()
            // The trigger asks again: page "new" claims the flag.
            val fresh = async { holder.loadMore() }
            runCurrent()
            assertTrue(holder.state.value.isLoadingMore)

            // Both answer; the stale one is dropped and must not have released the newer claim early.
            gate.complete(Unit)
            stale.await()
            fresh.await()
            assertEquals(listOf("old", "new"), repository.pageRequests, "each cursor went out once")
            assertEquals(
                (1..9).map { if (it <= 6) "a$it" else "b$it" },
                holder.state.value.cards
                    .map { it.id },
            )
            assertFalse(holder.state.value.isLoadingMore)
        }

    @Test
    fun aStaleReleaseIsSkippedWhileTheNewerPageIsStillOnTheWire() =
        runTest {
            val oldGate = CompletableDeferred<Unit>()
            val newGate = CompletableDeferred<Unit>()
            val repository =
                EndlessScrollGatedFeeds(
                    first = GridFeedUi(cards = endlessCards("a", 1..6), nextCursor = "old"),
                    pages =
                        mapOf(
                            "old" to GridFeedUi(cards = endlessCards("x", 1..3), nextCursor = null),
                            "new" to GridFeedUi(cards = endlessCards("b", 7..9), nextCursor = null),
                        ),
                    gates = mapOf("old" to oldGate, "new" to newGate),
                )
            val holder = GridStateHolder(repository)
            holder.load()

            val stale = async { holder.loadMore() }
            runCurrent()
            repository.first = GridFeedUi(cards = endlessCards("a", 1..6), nextCursor = "new")
            holder.load()
            val fresh = async { holder.loadMore() }
            runCurrent()

            // The stale page answers first: the newer page is still in flight, so the flag stays up
            // and a second trigger cannot send "new" again.
            oldGate.complete(Unit)
            stale.await()
            assertTrue(holder.state.value.isLoadingMore)
            holder.loadMore()
            assertEquals(listOf("old", "new"), repository.pageRequests)

            newGate.complete(Unit)
            fresh.await()
            assertFalse(holder.state.value.isLoadingMore)
        }

    @Test
    fun pagingOnlyAppendsAndNeverReordersOrReplacesShownTiles() =
        runTest {
            val shownFirst = endlessCards("a", 1..6)
            val repository =
                EndlessScrollGatedFeeds(
                    first = GridFeedUi(cards = shownFirst, nextCursor = "p2"),
                    pages =
                        mapOf(
                            // A page overlapping what is shown (a rank shift between pages): the overlap is
                            // dropped, the shown tiles keep their slots and their objects.
                            "p2" to GridFeedUi(cards = endlessCards("a", 5..9), nextCursor = "p3"),
                            "p3" to GridFeedUi(cards = endlessCards("a", 10..11), nextCursor = null),
                        ),
                )
            val holder = GridStateHolder(repository)
            holder.load()
            val before = holder.state.value.cards

            holder.loadMore()
            val afterOne = holder.state.value.cards
            assertEquals(before, afterOne.take(before.size), "the shown tiles are untouched")
            assertTrue(before.indices.all { afterOne[it] === before[it] }, "same objects: nothing reloads")
            assertEquals((1..9).map { "a$it" }, afterOne.map { it.id })

            holder.loadMore()
            assertEquals(
                (1..11).map { "a$it" },
                holder.state.value.cards
                    .map { it.id },
            )
            assertNull(holder.state.value.nextCursor)
            // The end of the people: nothing more is asked for.
            holder.loadMore()
            assertEquals(listOf("p2", "p3"), repository.pageRequests)
        }

    private fun endlessTrigger(
        lastVisibleCard: Int,
        visible: Int,
        cardCount: Int,
        canLoadMore: Boolean = true,
        isLoadingMore: Boolean = false,
        loadMoreFailed: Boolean = false,
    ): Boolean =
        shouldPrefetchNextGridPage(
            lastVisibleCard = lastVisibleCard,
            visibleItemCount = visible,
            cardCount = cardCount,
            canLoadMore = canLoadMore,
            isLoadingMore = isLoadingMore,
            loadMoreFailed = loadMoreFailed,
        )

    private fun endlessCards(
        prefix: String,
        range: IntRange,
    ): List<GridProfileCardUi> = range.map { GridProfileCardUi(id = "$prefix$it", displayName = "User $it", online = false, distanceLabel = "1 km") }
}

/**
 * First page at once ([first] is swappable); later pages by cursor, each held on its own entry in
 * [gates], else on [gate] when one is given.
 */
private class EndlessScrollGatedFeeds(
    var first: GridFeedUi,
    private val pages: Map<String, GridFeedUi>,
    private val gate: CompletableDeferred<Unit>? = null,
    private val gates: Map<String, CompletableDeferred<Unit>> = emptyMap(),
) : GridFeedRepository {
    val pageRequests = mutableListOf<String>()

    override suspend fun loadGrid(
        filters: GridFilters,
        cursor: String?,
    ): GridFeedUi {
        if (cursor == null) return first
        pageRequests += cursor
        (gates[cursor] ?: gate)?.await()
        return pages.getValue(cursor)
    }
}
