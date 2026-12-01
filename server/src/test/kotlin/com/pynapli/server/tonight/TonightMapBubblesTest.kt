package com.pynapli.server.tonight

import com.pynapli.server.media.MediaAssetUrlResolver
import com.pynapli.server.media.MediaImageSet
import io.kotest.core.spec.style.StringSpec
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Tonight T1: map placement and bubble grouping, without a database. */
class TonightMapBubblesTest :
    StringSpec({
        "a zone's centre is (2n + 0.5) hundredths of a degree, negative zones included" {
            assertEquals(48.845, TonightMapBubbles.zoneCentreDegrees(2442), 1e-12)
            assertEquals(2.345, TonightMapBubbles.zoneCentreDegrees(117), 1e-12)
            // Zone -2919 holds the cells centred on -58.38 and -58.37: its centre is between them.
            assertEquals(-58.375, TonightMapBubbles.zoneCentreDegrees(-2919), 1e-12)
            assertEquals(0.005, TonightMapBubbles.zoneCentreDegrees(0), 1e-12)
        }

        "an owner hiding distance has no placement, whatever their precision" {
            assertNull(TonightMapBubbles.placementFor(bubbleTestRow(showDistance = false)))
            assertNull(
                TonightMapBubbles.placementFor(
                    bubbleTestRow(showDistance = false, precision = "city", city = TonightCityPoint(48.8566, 2.3522, "Paris")),
                ),
            )
        }

        "a together session whose partner hides location has no placement" {
            assertNull(TonightMapBubbles.placementFor(bubbleTestRow(partnerHides = true)))
            assertNull(
                TonightMapBubbles.placementFor(
                    bubbleTestRow(partnerHides = true, precision = "city", city = TonightCityPoint(48.8566, 2.3522, "Paris")),
                ),
            )
        }

        "a city session without a city point fails closed instead of using its zone" {
            assertNull(TonightMapBubbles.placementFor(bubbleTestRow(precision = "city", city = null)))
        }

        "a city session takes the city's point, key and zone, never its own zone" {
            val placement =
                assertNotNull(
                    TonightMapBubbles.placementFor(
                        bubbleTestRow(zoneX = 117, zoneY = 2442, precision = "city", city = TonightCityPoint(48.8566, 2.3522, "Paris")),
                    ),
                )
            assertEquals("c:4886_235", placement.bubbleKey)
            assertEquals(48.86, placement.latitude, 1e-12)
            assertEquals(2.35, placement.longitude, 1e-12)
            assertEquals("117_2443", placement.zoneKey)
            assertEquals("Paris", placement.placeLabel)
        }

        "bubbles group rows by key in feed order, count every row and keep at most three thumbnails" {
            val photos = List(5) { UUID.randomUUID() }
            val rows = photos.map { bubbleTestRow(zoneX = 117, zoneY = 2442, thumbnail = it) } + bubbleTestRow(zoneX = 118, zoneY = 2442)
            val placed = rows.map { row -> row to assertNotNull(TonightMapBubbles.placementFor(row)) }

            val bubbles = TonightMapBubbles.bubblesFor(placed, MediaImageSet.originalsOnly(BubbleTestUrls))

            assertEquals(listOf("z:117_2442", "z:118_2442"), bubbles.map { it.bubbleKey })
            assertEquals(5, bubbles[0].count)
            assertEquals(photos.take(3).map { "https://media.example/$it" }, bubbles[0].thumbnails.map { it.url })
            assertEquals(1, bubbles[1].count)
            assertEquals(0, bubbles[1].thumbnails.size)
            assertEquals(rows.take(5).map { it.sessionId.toString() }, bubbles[0].sessionIds)
        }
    })

private object BubbleTestUrls : MediaAssetUrlResolver {
    override fun publicContentUrl(mediaAssetId: UUID): String = "https://media.example/$mediaAssetId"
}

private fun bubbleTestRow(
    zoneX: Int = 117,
    zoneY: Int = 2442,
    showDistance: Boolean = true,
    precision: String = "zone",
    city: TonightCityPoint? = null,
    thumbnail: UUID? = null,
    partnerHides: Boolean = false,
): TonightFeedRow =
    TonightFeedRow(
        sessionId = UUID.randomUUID(),
        mode = "solo",
        intent = "solo",
        hostMode = "public_meet_first",
        note = null,
        photoMediaAssetId = null,
        ownerUserId = UUID.randomUUID(),
        ownerDisplayName = "Owner",
        ownerShowDistance = showDistance,
        ownerDistanceMeters = 1_000.0,
        ownerThumbnailMediaAssetId = thumbnail,
        ownerZoneX = zoneX,
        ownerZoneY = zoneY,
        partnerUserId = null,
        partnerDisplayName = null,
        partnerThumbnailMediaAssetId = null,
        locationPrecision = precision,
        cityPoint = city,
        partnerHidesLocation = partnerHides,
    )
