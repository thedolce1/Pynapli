package com.pynapli.app.swipe

import com.pynapli.app.grid.LogisticsTag
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.MatchDto
import com.pynapli.shared.network.dto.SwipeDealbreakerKey
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** S2-6b: Swipe filters persist on the device; the quick chips are toggles derived from the filters. */
class SwipeFilterPersistenceAndChipsTest {
    private val custom =
        SwipeFilters(
            radiusMeters = 80_000,
            verifiedOnly = true,
            logisticsTags = setOf(LogisticsTag.Hosts),
            showEveryone = true,
        )

    @Test
    fun theStoredFiltersComeBackBeforeTheFirstDeckQuery() =
        runTest {
            val repository = RecordingSwipeRepository()
            val store = MemorySwipeFilterStore(initial = custom)
            val holder = SwipeStateHolder(repository, filterStore = store)

            holder.load(ownerUserId = "viewer-1")

            val first = repository.requests.single()
            assertEquals(80_000, first.radiusMeters)
            assertTrue(first.verifiedOnly)
            assertEquals(listOf("hosts"), first.logisticsTags)
            assertTrue(first.showEveryone, "the deck mode is stored too")
            assertEquals(custom, holder.state.value.swipeFilters)
            assertEquals(1, store.loads)

            holder.load(ownerUserId = "viewer-1")
            assertEquals(1, store.loads, "restored once, not on every deal")
        }

    @Test
    fun applyClearChipAndDeckModeAreEachSaved() =
        runTest {
            val store = MemorySwipeFilterStore()
            val holder = SwipeStateHolder(RecordingSwipeRepository(), filterStore = store)

            holder.applyFilters(custom)
            assertEquals(custom, store.saved)

            holder.selectFilter(SwipeFilterType.Linked)
            assertEquals(custom.copy(linked = true), store.saved)

            holder.setShowEveryone(false)
            assertEquals(custom.copy(linked = true, showEveryone = false), store.saved)

            holder.clearFilters()
            assertEquals(SwipeFilters.defaults, store.saved)
        }

    @Test
    fun aChoiceMadeBeforeTheStoreAnswersWinsOverTheStoredFilters() =
        runTest {
            val repository = RecordingSwipeRepository()
            val store = MemorySwipeFilterStore(initial = custom)
            val holder = SwipeStateHolder(repository, filterStore = store)

            holder.applyFilters(SwipeFilters(linked = true))

            assertEquals(SwipeFilters(linked = true), holder.state.value.swipeFilters)
            assertEquals(true, repository.requests.last().linkedOnly)
            assertNull(repository.requests.last().minimumAge)
        }

    @Test
    fun signOutForgetsTheFiltersInMemoryAndOnTheDevice() =
        runTest {
            val store = MemorySwipeFilterStore(initial = custom)
            val holder = SwipeStateHolder(RecordingSwipeRepository(), filterStore = store)
            holder.load(ownerUserId = "viewer-1")

            holder.clearFiltersForSignOut()

            assertEquals(SwipeFilters.defaults, holder.state.value.swipeFilters)
            assertNull(store.saved)
            assertEquals(1, store.clears)

            // The next account's first deal reads its own stored filters (none here).
            holder.load(ownerUserId = "viewer-2")
            assertEquals(2, store.loads)
        }

    @Test
    fun linkedTogglesOnAndOffKeepingTheCustomFilters() =
        runTest {
            val repository = RecordingSwipeRepository()
            val holder = SwipeStateHolder(repository)
            holder.applyFilters(custom)

            holder.selectFilter(SwipeFilterType.Linked)
            assertEquals(custom.copy(linked = true), holder.state.value.swipeFilters)
            assertEquals(true, repository.requests.last().linkedOnly)
            assertEquals(80_000, repository.requests.last().radiusMeters)

            holder.selectFilter(SwipeFilterType.Linked)
            assertEquals(custom, holder.state.value.swipeFilters)
            assertNull(repository.requests.last().linkedOnly)
        }

    @Test
    fun turningLinkedOffDropsItsLock() {
        val locked = SwipeFilters(linked = true, dealbreakers = setOf(SwipeDealbreakerKey.LINKED_ONLY, SwipeDealbreakerKey.DISTANCE))
        val tap = locked.chipTap(SwipeFilterType.Linked) as SwipeChipTap.Apply
        assertEquals(SwipeFilters(dealbreakers = setOf(SwipeDealbreakerKey.DISTANCE)), tap.filters)
    }

    @Test
    fun ageWithNoRangeOpensTheSheetAndChangesNothing() =
        runTest {
            val repository = RecordingSwipeRepository()
            val holder = SwipeStateHolder(repository)
            holder.applyFilters(custom)
            val loads = repository.requests.size

            val tap = holder.selectFilter(SwipeFilterType.Age)

            assertEquals(SwipeChipTap.OpenAgeFilter, tap)
            assertEquals(custom, holder.state.value.swipeFilters)
            assertEquals(loads, repository.requests.size, "no deal until the member picks a range")
        }

    @Test
    fun ageWithARangeClearsItAndItsLockKeepingTheRest() =
        runTest {
            val holder = SwipeStateHolder(RecordingSwipeRepository())
            holder.applyFilters(custom.copy(minimumAge = 30, maximumAge = 50, dealbreakers = setOf(SwipeDealbreakerKey.AGE)))
            assertTrue(
                holder.state.value.filters
                    .single { it.type == SwipeFilterType.Age }
                    .active,
            )

            val tap = holder.selectFilter(SwipeFilterType.Age)

            assertTrue(tap is SwipeChipTap.Apply)
            assertEquals(custom, holder.state.value.swipeFilters)
            assertTrue(
                holder.state.value.filters
                    .single { it.type == SwipeFilterType.ForYou }
                    .active,
            )
        }

    @Test
    fun forYouClearsOnlyTheChipFilters() =
        runTest {
            val repository = RecordingSwipeRepository()
            val holder = SwipeStateHolder(repository)
            holder.applyFilters(custom.copy(linked = true, minimumAge = 25, maximumAge = 40))
            val loads = repository.requests.size

            holder.selectFilter(SwipeFilterType.ForYou)
            assertEquals(custom, holder.state.value.swipeFilters)
            assertEquals(loads + 1, repository.requests.size)

            // Already For You: nothing to clear, no new deal.
            assertEquals(SwipeChipTap.NoChange, holder.selectFilter(SwipeFilterType.ForYou))
            assertEquals(loads + 1, repository.requests.size)
        }

    @Test
    fun chipActiveStatesComeFromTheFiltersNotTheLastTap() {
        fun active(filters: SwipeFilters) = filters.quickChips().filter { it.active }.map { it.type }

        assertEquals(listOf(SwipeFilterType.ForYou), active(SwipeFilters.defaults))
        // A custom apply with no chip filter keeps For You on; with Linked on, Linked shows.
        assertEquals(listOf(SwipeFilterType.ForYou), active(custom))
        assertEquals(listOf(SwipeFilterType.Linked), active(custom.copy(linked = true)))
        assertEquals(listOf(SwipeFilterType.Age), active(SwipeFilters(maximumAge = 45)))
        assertEquals(
            listOf(SwipeFilterType.Linked, SwipeFilterType.Age),
            active(SwipeFilters(linked = true, minimumAge = 30)),
        )
    }

    @Test
    fun theFiltersCountFollowsTheChips() {
        assertEquals(0, SwipeFilters.defaults.activeCount)
        val linked = (SwipeFilters.defaults.chipTap(SwipeFilterType.Linked) as SwipeChipTap.Apply).filters
        assertEquals(1, linked.activeCount)
        val off = (linked.chipTap(SwipeFilterType.Linked) as SwipeChipTap.Apply).filters
        assertEquals(0, off.activeCount)
        // The deck mode is not a filter, so it never counts.
        assertEquals(3, custom.activeCount)
    }
}

private class MemorySwipeFilterStore(
    initial: SwipeFilters? = null,
) : SwipeFilterStore {
    var saved: SwipeFilters? = initial
        private set
    var loads = 0
        private set
    var clears = 0
        private set

    override suspend fun load(): SwipeFilters? {
        loads += 1
        return saved
    }

    override suspend fun save(filters: SwipeFilters) {
        saved = filters
    }

    override suspend fun clear() {
        clears += 1
        saved = null
    }
}

private class RecordingSwipeRepository : SwipeRepository {
    val requests = mutableListOf<SwipeDeckRequestDto>()

    override suspend fun loadDeck(request: SwipeDeckRequestDto): AppResult<SwipeDeckUi> {
        requests += request
        return AppResult.Success(SwipeDeckUi(cards = emptyList()))
    }

    override suspend fun submitAction(action: QueuedSwipeAction): AppResult<MatchDto?> = AppResult.Success(null)

    override suspend fun rewind(): AppResult<SwipeRewindUi?> = AppResult.Success(null)
}
