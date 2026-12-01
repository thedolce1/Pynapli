package com.pynapli.app.tonight

import com.pynapli.app.location.MapCamera
import com.pynapli.app.location.MapPoint
import com.pynapli.app.location.MapProjection
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.ProposeTonightSessionRequestDto
import kotlinx.coroutines.test.runTest
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Tonight T1: bubble clustering, projection, and the bubble selection on the state holder. */
class TonightMapModelTest {
    @Test
    fun neighbouringZonesMergeWhenZoomedOutAndSplitWhenZoomedIn() {
        val bubbles =
            listOf(
                mapModelBubble("z:117_2442", 48.845, 2.345, count = 3),
                mapModelBubble("z:118_2442", 48.845, 2.365, count = 1),
            )

        val far = TonightMapClustering.clusters(bubbles, zoom = 9.0)
        assertEquals(1, far.size)
        assertEquals(4, far.single().count)
        assertEquals(setOf("z:117_2442", "z:118_2442"), far.single().memberKeys)
        // A merged marker sits on its biggest member's zone centre, never an average.
        assertEquals(MapPoint(48.845, 2.345), far.single().point)

        val near = TonightMapClustering.clusters(bubbles, zoom = 14.0)
        assertEquals(2, near.size)
        assertEquals(listOf(3, 1), near.map { it.count })
    }

    @Test
    fun aMarkerIsSelectedOnlyWhenAllItsBubblesAreAndTheViewerDotIsAppended() {
        val clusters =
            TonightMapClustering.clusters(
                listOf(mapModelBubble("z:1_1", 0.025, 0.025, count = 2), mapModelBubble("z:1_2", 0.045, 0.025, count = 1)),
                zoom = 9.0,
            )
        val viewer = MapPoint(0.02, 0.02)

        val markers = TonightMapClustering.markers(clusters, selectedKeys = setOf("z:1_1", "z:1_2"), viewer = viewer)

        assertEquals(2, markers.size)
        assertTrue(markers.first().selected)
        assertEquals("3 tonight", markers.first().label)
        assertTrue(markers.last().isViewer)
        assertEquals(false, TonightMapClustering.markers(clusters, setOf("z:1_1"), null).single().selected)
    }

    @Test
    fun theCameraCentreProjectsToTheMiddleAndTheOffsetCentreShowsTheFocusInTheStrip() {
        val camera = MapCamera(MapPoint(48.85, 2.35), 12.0)
        val (x, y) = MapProjection.toScreen(camera, camera.center, widthDp = 400.0, heightDp = 800.0)
        assertEquals(200.0, x, 1e-6)
        assertEquals(400.0, y, 1e-6)

        val focus = MapPoint(48.85, 2.35)
        // Floater 100dp, sheet 400dp: the strip's middle is 150dp above the screen's middle.
        val centre = MapProjection.centreShowingAbove(focus, 12.0, offsetDownDp = (100.0 - 400.0) / 2.0)
        val (_, focusY) = MapProjection.toScreen(MapCamera(centre, 12.0), focus, 400.0, 800.0)
        assertTrue(abs(focusY - 250.0) < 1e-3, "focus at $focusY")
        assertTrue(abs(MapProjection.latitudeAt(MapProjection.worldY(48.85, 12.0), 12.0) - 48.85) < 1e-9)
    }

    @Test
    fun tappingABubbleNarrowsTheListAndARefreshWithoutItShowsEveryoneAgain() =
        runTest {
            val repository =
                MapModelTonightRepository(
                    page =
                        TonightFeedPageUi(
                            items = listOf(mapModelItem("a", "z:1_1"), mapModelItem("b", "z:1_2"), mapModelItem("c", null)),
                            bubbles = listOf(mapModelBubble("z:1_1", 0.025, 0.025, 1), mapModelBubble("z:1_2", 0.045, 0.025, 1)),
                        ),
                )
            val holder = PlayingTonightStateHolder(repository)
            holder.load()
            assertEquals(3, holder.state.value.listedItems.size)

            holder.selectBubbles(setOf("z:1_1", "z:unknown"))
            assertEquals(setOf("z:1_1"), holder.state.value.selectedBubbleKeys)
            assertEquals(
                listOf("a"),
                holder.state.value.listedItems
                    .map { it.sessionId },
            )

            // The session in that bubble ended: the refetch drops the bubble, and the list is whole again.
            repository.page =
                TonightFeedPageUi(
                    items = listOf(mapModelItem("b", "z:1_2")),
                    bubbles = listOf(mapModelBubble("z:1_2", 0.045, 0.025, 1)),
                )
            holder.refreshSilently()
            assertTrue(
                holder.state.value.selectedBubbleKeys
                    .isEmpty(),
            )
            assertEquals(
                listOf("b"),
                holder.state.value.listedItems
                    .map { it.sessionId },
            )

            holder.setViewMode(TonightViewMode.List)
            assertEquals(TonightViewMode.List, holder.state.value.viewMode)
        }
}

private class MapModelTonightRepository(
    var page: TonightFeedPageUi,
) : TonightRepository {
    override suspend fun loadFeed(
        radiusMeters: Int,
        intent: String?,
    ): AppResult<List<TonightFeedItemUi>> = AppResult.Success(page.items)

    override suspend fun loadFeedPage(
        radiusMeters: Int,
        intent: String?,
        filters: TonightFeedFilters,
    ): AppResult<TonightFeedPageUi> = AppResult.Success(page)

    override suspend fun loadCurrentSession(): AppResult<TonightSessionUi?> = AppResult.Success(null)

    override suspend fun loadProfilePhotos(): AppResult<List<TonightPhotoOptionUi>> = AppResult.Success(emptyList())

    override suspend fun propose(request: ProposeTonightSessionRequestDto): AppResult<TonightSessionUi> = error("unused")

    override suspend fun approve(sessionId: String): AppResult<TonightSessionUi> = error("unused")

    override suspend fun decline(sessionId: String): AppResult<TonightSessionUi> = error("unused")

    override suspend fun endSession(sessionId: String): AppResult<TonightSessionUi> = error("unused")
}

private fun mapModelBubble(
    key: String,
    latitude: Double,
    longitude: Double,
    count: Int,
): TonightBubbleUi = TonightBubbleUi(key = key, latitude = latitude, longitude = longitude, count = count)

private fun mapModelItem(
    id: String,
    bubbleKey: String?,
): TonightFeedItemUi =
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
        bubbleKey = bubbleKey,
    )
