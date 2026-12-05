package com.pynapli.app.grid

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** G3-E: the Grid follows a member whose device moved to another cell, never under the finger. */
class GridFollowMovementTest {
    @Test
    fun atTheTopTheNewOrderSwapsInPlaceWithTheViewportPinned() =
        runTest {
            val repository = MovementGridRepository(movementFeed(movementCard("a"), movementCard("b"), movementCard("c")))
            val holder = GridStateHolder(repository)
            holder.load()
            holder.setOnScreen(true)
            holder.setViewportSettledAtTop(true)
            var pinned = 0
            holder.attachTopKeeper { pinned += 1 }

            repository.feed = movementFeed(movementCard("d"), movementCard("a", "2 km"), movementCard("b", "3 km"))
            holder.followMovement()

            val shown = holder.state.value
            assertEquals(listOf("d", "a", "b"), shown.cards.map { it.id }, "page one for where the viewer is now")
            assertEquals(1, pinned, "the viewport is pinned to the top before the swap")
            assertFalse(shown.movedOrderReady, "nothing waits behind the pill")
            assertFalse(shown.newNearbyReady)
            assertFalse(shown.isRefreshing, "never a spinner")
        }

    @Test
    fun scrolledDownTheNewOrderWaitsBehindThePillWhileDistancesUpdateInPlace() =
        runTest {
            val repository = MovementGridRepository(movementFeed(movementCard("a"), movementCard("b"), movementCard("c")))
            val holder = GridStateHolder(repository)
            holder.load()
            holder.setOnScreen(true)
            holder.setViewportSettledAtTop(false)
            var pinned = 0
            holder.attachTopKeeper { pinned += 1 }

            repository.feed = movementFeed(movementCard("c", "1 km"), movementCard("b", "2 km"), movementCard("a", "5 km"))
            holder.followMovement()

            val held = holder.state.value
            assertEquals(listOf("a", "b", "c"), held.cards.map { it.id }, "no card moves under the finger")
            assertEquals(listOf("5 km", "2 km", "1 km"), held.cards.map { it.distanceLabel }, "distances come from the refreshed page")
            assertTrue(held.movedOrderReady, "the pill reads Updated for where you are")
            assertFalse(held.isRefreshing)
            assertEquals(0, pinned)

            // Back at the top: the held order applies on its own.
            holder.setViewportSettledAtTop(true)
            assertEquals(
                listOf("c", "b", "a"),
                holder.state.value.cards
                    .map { it.id },
            )
            assertFalse(holder.state.value.movedOrderReady)
            assertEquals(1, pinned)
        }

    @Test
    fun tappingThePillAppliesTheHeldOrder() =
        runTest {
            val repository = MovementGridRepository(movementFeed(movementCard("a"), movementCard("b")))
            val holder = GridStateHolder(repository)
            holder.load()
            holder.setOnScreen(true)
            holder.setViewportSettledAtTop(false)

            repository.feed = movementFeed(movementCard("b"), movementCard("a"))
            holder.followMovement()
            assertTrue(holder.state.value.movedOrderReady)

            assertTrue(holder.applyNewNearby())
            assertEquals(
                listOf("b", "a"),
                holder.state.value.cards
                    .map { it.id },
            )
            assertFalse(holder.state.value.movedOrderReady)
        }

    @Test
    fun aLivenessAnswerWithNobodyNewKeepsTheMovedOrderHeld() =
        runTest {
            val repository = MovementGridRepository(movementFeed(movementCard("a"), movementCard("b")))
            val holder = GridStateHolder(repository)
            holder.load()
            holder.setOnScreen(true)
            holder.setViewportSettledAtTop(false)
            repository.feed = movementFeed(movementCard("b"), movementCard("a"))
            holder.followMovement()

            holder.refreshLive()

            assertTrue(holder.state.value.movedOrderReady, "the 60 s refresh must not drop the order for the new place")
            assertTrue(holder.applyNewNearby())
            assertEquals(
                listOf("b", "a"),
                holder.state.value.cards
                    .map { it.id },
            )
        }

    @Test
    fun theSameOrderAfterAShortHopNeedsNoPill() =
        runTest {
            val repository = MovementGridRepository(movementFeed(movementCard("a"), movementCard("b")))
            val holder = GridStateHolder(repository)
            holder.load()
            holder.setOnScreen(true)
            holder.setViewportSettledAtTop(false)

            repository.feed = movementFeed(movementCard("a", "2 km"), movementCard("b", "2 km"))
            holder.followMovement()

            val shown = holder.state.value
            assertFalse(shown.movedOrderReady)
            assertEquals(listOf("2 km", "2 km"), shown.cards.map { it.distanceLabel })
            assertFalse(holder.applyNewNearby(), "nothing held")
        }

    @Test
    fun aShorterWholeResultIsHeldSoNobodyOutOfRangeStays() =
        runTest {
            val repository = MovementGridRepository(movementFeed(movementCard("a"), movementCard("b"), movementCard("c")))
            val holder = GridStateHolder(repository)
            holder.load()
            holder.setOnScreen(true)
            holder.setViewportSettledAtTop(false)

            repository.feed = movementFeed(movementCard("a"), movementCard("b"))
            holder.followMovement()

            assertTrue(holder.state.value.movedOrderReady, "c is out of range at the new place")
            assertTrue(holder.applyNewNearby())
            assertEquals(
                listOf("a", "b"),
                holder.state.value.cards
                    .map { it.id },
            )
        }

    @Test
    fun offScreenWithTheRememberedScrollAtTheTopTheOrderAppliesAtOnce() =
        runTest {
            val repository = MovementGridRepository(movementFeed(movementCard("a"), movementCard("b")))
            val holder = GridStateHolder(repository)
            holder.load()
            holder.setOnScreen(false)

            repository.feed = movementFeed(movementCard("b"), movementCard("a"))
            holder.followMovement()

            assertEquals(
                listOf("b", "a"),
                holder.state.value.cards
                    .map { it.id },
            )
            assertFalse(holder.state.value.movedOrderReady)
        }

    @Test
    fun offScreenScrolledDownTheOrderWaitsForTheReturn() =
        runTest {
            val repository = MovementGridRepository(movementFeed(movementCard("a"), movementCard("b")))
            val holder = GridStateHolder(repository)
            holder.load()
            holder.rememberScroll(firstVisibleItemIndex = 12, firstVisibleItemScrollOffset = 0)
            holder.setOnScreen(false)

            repository.feed = movementFeed(movementCard("b"), movementCard("a"))
            holder.followMovement()

            assertEquals(
                listOf("a", "b"),
                holder.state.value.cards
                    .map { it.id },
            )
            assertTrue(holder.state.value.movedOrderReady)
        }

    @Test
    fun aReloadDropsTheHeldMovedOrder() =
        runTest {
            val repository = MovementGridRepository(movementFeed(movementCard("a"), movementCard("b")))
            val holder = GridStateHolder(repository)
            holder.load()
            holder.setOnScreen(true)
            holder.setViewportSettledAtTop(false)
            repository.feed = movementFeed(movementCard("b"), movementCard("a"))
            holder.followMovement()

            holder.load()

            assertFalse(holder.state.value.movedOrderReady, "the newer answer supersedes the held page")
        }

    @Test
    fun thePillNamesAMoveBeforeNewPeopleAndNeverShowsANumber() {
        assertEquals("Updated for where you are", gridPillLabel(newNearbyReady = true, movedOrderReady = true))
        assertEquals("New people nearby", gridPillLabel(newNearbyReady = true, movedOrderReady = false))
        assertNull(gridPillLabel(newNearbyReady = false, movedOrderReady = false))
        // Founder rule (2026-12-04): no number of people anywhere on the Grid.
        for (moved in listOf(true, false)) {
            val label = gridPillLabel(newNearbyReady = true, movedOrderReady = moved).orEmpty()
            assertFalse(label.any { it.isDigit() }, "pill text must hold no digits: $label")
        }
    }
}

private fun movementCard(
    id: String,
    distance: String = "1 km",
) = GridProfileCardUi(id = id, displayName = id, online = false, distanceLabel = distance)

private fun movementFeed(vararg cards: GridProfileCardUi) = GridFeedUi(cards = cards.toList())

private class MovementGridRepository(
    var feed: GridFeedUi,
) : GridFeedRepository {
    override suspend fun loadGrid(
        filters: GridFilters,
        cursor: String?,
    ): GridFeedUi = feed
}
