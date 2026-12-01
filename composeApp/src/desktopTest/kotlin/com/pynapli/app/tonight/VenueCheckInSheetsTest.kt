package com.pynapli.app.tonight

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runComposeUiTest
import com.pynapli.shared.network.dto.TonightVenueKinds
import kotlin.test.Test
import kotlin.test.assertEquals

/** Tonight T4c sheets: the confirmation copy and default, "Here now", the picker and the suggest form. */
class VenueCheckInSheetsTest {
    private val venue =
        TonightVenueUi(
            venueId = "v1",
            name = "Club Velvet",
            kind = TonightVenueKinds.SWINGER_CLUB,
            cityName = "Lyon",
            distanceLabel = "1.0 km",
            distanceBucketMeters = 1_000,
            crowd = "3+",
        )

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun confirmationShowsThePrivacyCopyAndDefaultsToAboutFifteenMinutes() =
        runComposeUiTest {
            var confirmed: String? = null
            setContent {
                CheckInConfirmBody(
                    venue = venue,
                    together = false,
                    locationPrecision = "city",
                    isSubmitting = false,
                    message = null,
                    verificationRequired = false,
                    onConfirm = { confirmed = it },
                )
            }
            waitForIdle()

            onNodeWithText(checkInPrivacyCopy("15"), useUnmergedTree = true).performScrollTo()
            onNodeWithTag(VenueSheetTags.delay("15"), useUnmergedTree = true).performScrollTo().assertIsSelected()
            onNodeWithTag(VenueSheetTags.delay("30"), useUnmergedTree = true).assertIsNotSelected()
            // Solo and already city-placed: neither extra line.
            onAllNodesWithText(CHECK_IN_TOGETHER_COPY, useUnmergedTree = true).fetchSemanticsNodes().let { assertEquals(0, it.size) }
            onAllNodesWithText(CHECK_IN_CITY_PRECISION_COPY, useUnmergedTree = true).fetchSemanticsNodes().let { assertEquals(0, it.size) }

            onNodeWithTag(VenueSheetTags.CONFIRM_SUBMIT, useUnmergedTree = true).performScrollTo().performClick()
            assertEquals("15", confirmed)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aTogetherSessionAtZonePrecisionSaysThePartnerApprovesAndTheCityLevelStays() =
        runComposeUiTest {
            var confirmed: String? = null
            setContent {
                CheckInConfirmBody(
                    venue = venue,
                    together = true,
                    locationPrecision = "zone",
                    isSubmitting = false,
                    message = null,
                    verificationRequired = false,
                    onConfirm = { confirmed = it },
                )
            }
            waitForIdle()

            onNodeWithTag(VenueSheetTags.CONFIRM_TOGETHER, useUnmergedTree = true).performScrollTo()
            onNodeWithText(CHECK_IN_TOGETHER_COPY, useUnmergedTree = true).performScrollTo()
            onNodeWithTag(VenueSheetTags.CONFIRM_CITY_PRECISION, useUnmergedTree = true).performScrollTo()

            onNodeWithTag(VenueSheetTags.delay("30"), useUnmergedTree = true).performScrollTo().performClick()
            onNodeWithText(checkInPrivacyCopy("30"), useUnmergedTree = true).performScrollTo()
            onNodeWithTag(VenueSheetTags.CONFIRM_SUBMIT, useUnmergedTree = true).performScrollTo().performClick()
            assertEquals("30", confirmed)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun hereNowSaysSoWhenNobodyElseIsVisible() =
        runComposeUiTest {
            setContent {
                VenueHereBody(
                    checkIn =
                        TonightCheckInUi(
                            venueId = "v1",
                            venueName = "Club Velvet",
                            venueCityName = "Lyon",
                            status = "live",
                            visibleFrom = "2026-12-01T22:40:00Z",
                            hardExpiresAt = "2026-12-02T04:00:00Z",
                        ),
                    venueState = TonightVenueState(rosterLoaded = true),
                    // Well past visibleFrom.
                    nowMillis = 1_900_000_000_000L,
                )
            }
            waitForIdle()

            onNodeWithTag(VenueSheetTags.HERE_EMPTY, useUnmergedTree = true).performScrollTo()
            onNodeWithText(HERE_EMPTY_COPY, useUnmergedTree = true).performScrollTo()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun hereNowBeforeTheDelayShowsWhenTheViewerBecomesVisible() =
        runComposeUiTest {
            setContent {
                VenueHereBody(
                    checkIn =
                        TonightCheckInUi(
                            venueId = "v1",
                            venueName = "Club Velvet",
                            venueCityName = null,
                            status = "live",
                            visibleFrom = "2026-12-01T22:40:00Z",
                            hardExpiresAt = "2026-12-02T04:00:00Z",
                        ),
                    venueState = TonightVenueState(),
                    nowMillis = 0L,
                )
            }
            waitForIdle()

            onNodeWithTag(VenueSheetTags.HERE_NOT_YET, useUnmergedTree = true).performScrollTo()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun thePickerShowsTheCrowdKindAndAttribution() =
        runComposeUiTest {
            var picked: TonightVenueUi? = null
            setContent {
                VenuePickerBody(
                    venueState =
                        TonightVenueState(
                            venues = listOf(venue, venue.copy(venueId = "v2", name = "Sauna Nord", kind = TonightVenueKinds.SAUNA_CLUB, crowd = null)),
                            attribution = "(c) OpenStreetMap contributors (ODbL)",
                            venuesLoaded = true,
                        ),
                    onPick = { picked = it },
                    onReportClosed = {},
                    onOpenSuggest = {},
                )
            }
            waitForIdle()

            onNodeWithTag(VenueSheetTags.crowd("v1"), useUnmergedTree = true).performScrollTo()
            onNodeWithText("3+ here", useUnmergedTree = true).performScrollTo()
            onAllNodesWithText("Lifestyle club", substring = true, useUnmergedTree = true).fetchSemanticsNodes().let { assertEquals(1, it.size) }
            // No crowd below 3: nothing for the second venue.
            onAllNodesWithTag(VenueSheetTags.crowd("v2"), useUnmergedTree = true).fetchSemanticsNodes().let { assertEquals(0, it.size) }
            onNodeWithTag(VenueSheetTags.ATTRIBUTION, useUnmergedTree = true).performScrollTo()
            onNodeWithText("(c) OpenStreetMap contributors (ODbL)", useUnmergedTree = true).performScrollTo()

            onNodeWithTag(VenueSheetTags.venue("v2"), useUnmergedTree = true).performScrollTo().performClick()
            assertEquals("v2", picked?.venueId)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun theSuggestFormNeverOffersANightclubAndSaysPublicVenuesOnly() =
        runComposeUiTest {
            setContent {
                VenueSuggestBody(
                    venueState = TonightVenueState(),
                    onSearchCities = {},
                    onSubmit = {},
                    onBack = {},
                )
            }
            waitForIdle()

            onNodeWithText(SUGGEST_PUBLIC_ONLY_COPY, useUnmergedTree = true).performScrollTo()
            TonightVenueKinds.MEMBER_SUGGESTIBLE.forEach { kind ->
                onNodeWithTag(VenueSheetTags.suggestKind(kind), useUnmergedTree = true).performScrollTo()
            }
            onAllNodesWithText("Nightclub", useUnmergedTree = true).fetchSemanticsNodes().let { assertEquals(0, it.size) }
            onAllNodesWithText("Lifestyle club", useUnmergedTree = true).fetchSemanticsNodes().let { assertEquals(1, it.size) }
        }
}
