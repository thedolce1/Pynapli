package com.pynapli.app.grid

import com.pynapli.shared.settings.AppSettings
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A widened sparse first page shows "Showing people farther away"; a normal page clears it. */
class GridWidenedTest {
    private val someone = GridProfileCardUi(id = "a", displayName = "A", online = false, distanceLabel = null)

    @Test
    fun theWidenedFlagFollowsEachFirstPage() =
        runTest {
            var widened = true
            val holder =
                GridStateHolder(
                    object : GridFeedRepository {
                        override suspend fun loadGrid(
                            filters: GridFilters,
                            cursor: String?,
                        ): GridFeedUi = GridFeedUi(cards = listOf(someone), widened = widened)
                    },
                )

            holder.load()
            assertTrue(holder.state.value.widened)

            widened = false
            holder.refresh()
            assertFalse(holder.state.value.widened)
        }

    // G3-G: the note names the ladder step the server searched.
    @Test
    fun theWidenedRadiusReachesTheState() =
        runTest {
            val holder =
                GridStateHolder(
                    object : GridFeedRepository {
                        override suspend fun loadGrid(
                            filters: GridFilters,
                            cursor: String?,
                        ): GridFeedUi = GridFeedUi(cards = listOf(someone), widened = true, widenedRadiusMeters = 250_000)
                    },
                )

            holder.load()
            assertEquals(250_000, holder.state.value.widenedRadiusMeters)
        }

    @Test
    fun theNoteSaysHowFar() {
        assertEquals("Showing people up to 250 km away", gridWidenedNote(250_000, AppSettings.UNIT_METRIC))
        assertEquals("Showing people up to 500 km away", gridWidenedNote(500_000, AppSettings.UNIT_METRIC))
        // An older server sends no radius.
        assertEquals(GRID_WIDENED_NOTE, gridWidenedNote(null, AppSettings.UNIT_METRIC))
        assertTrue(gridWidenedNote(250_000, AppSettings.UNIT_IMPERIAL).endsWith("mi away"))
    }
}
