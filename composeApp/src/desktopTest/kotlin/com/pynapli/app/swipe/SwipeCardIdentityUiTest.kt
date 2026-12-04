package com.pynapli.app.swipe

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliTheme
import com.pynapli.shared.network.dto.SwipeCardDto
import com.pynapli.shared.profile.ProfileTagSet
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * S2-4b: who this person is and why they fit, on the Swipe card: the age with their own gender mark,
 * Playing tonight, New, announced visiting dates, and up to three "In common" chips with "+N". Each
 * shows only with its field, and the card's merged description reads them.
 */
@OptIn(ExperimentalTestApi::class)
class SwipeCardIdentityUiTest {
    private fun card(
        gender: String? = null,
        fresh: Boolean = false,
        tonightActive: Boolean = false,
        visiting: Boolean = false,
        visitingFrom: String? = null,
        visitingUntil: String? = null,
    ) = SwipeCardDto(
        userId = "a",
        displayName = "Sam",
        displayAge = 34,
        rankToken = "swipe:v1:a",
        gender = gender,
        fresh = fresh,
        tonightActive = tonightActive,
        visiting = visiting,
        visitingFrom = visitingFrom,
        visitingUntil = visitingUntil,
        lifestyleTags = listOf("soft_swap", "same_room"),
        experienceLevel = "experienced",
        logisticsTags = listOf("hosts"),
        intents = listOf("dating"),
    )

    private fun ComposeUiTest.setDeck(
        card: SwipeCardDto,
        viewerTags: ProfileTagSet? = null,
    ) {
        setContent {
            PynapliTheme(themeMode = "dark") {
                Box(modifier = Modifier.size(width = 400.dp, height = 800.dp)) {
                    SwipeScreenContent(
                        state = SwipeUiState(cards = listOf(card)),
                        travelCityName = null,
                        requestedAction = null,
                        distanceUnit = "metric",
                        onOpenFilters = {},
                        onOpenTravel = {},
                        onOpenStore = {},
                        onFilterSelected = {},
                        onRetryDeck = {},
                        onActionConsumed = {},
                        onOpenProfile = {},
                        onLinkedPartnerTap = {},
                        onSwiped = { _, _ -> },
                        onRetryPendingActions = {},
                        onRewind = {},
                        onPass = {},
                        onPineappleLike = {},
                        onLike = {},
                        viewerTags = viewerTags,
                    )
                }
            }
        }
    }

    @Test
    fun theAgeCarriesTheirOwnGenderMarkAndReadsAsWords() =
        runComposeUiTest {
            setDeck(card(gender = "woman"))

            onNodeWithTag(SwipeTestTags.AGE_GENDER, useUnmergedTree = true).assertTextEquals("34 · W")
            onNodeWithContentDescription("34, woman").assertExists()
        }

    @Test
    fun withoutAGenderKeyTheAgeStandsAlone() =
        runComposeUiTest {
            setDeck(card(gender = "self_describe"))

            onNodeWithTag(SwipeTestTags.AGE_GENDER, useUnmergedTree = true).assertTextEquals("34")
        }

    @Test
    fun playingTonightAndNewShowOnlyWithTheirFlags() =
        runComposeUiTest {
            setDeck(card(fresh = true, tonightActive = true))

            onNodeWithTag(SwipeTestTags.TONIGHT_PILL, useUnmergedTree = true).assertExists()
            onNodeWithTag(SwipeTestTags.NEW_MARKER, useUnmergedTree = true).assertExists()
        }

    @Test
    fun aPlainCardHasNoTonightNewVisitingOrInCommon() =
        runComposeUiTest {
            setDeck(card(), viewerTags = ProfileTagSet(lifestyleTags = listOf("full_swap")))

            onNodeWithTag(SwipeTestTags.TONIGHT_PILL, useUnmergedTree = true).assertDoesNotExist()
            onNodeWithTag(SwipeTestTags.NEW_MARKER, useUnmergedTree = true).assertDoesNotExist()
            onNodeWithTag(SwipeTestTags.VISITING_PILL, useUnmergedTree = true).assertDoesNotExist()
            onNodeWithTag(SwipeTestTags.IN_COMMON_ROW, useUnmergedTree = true).assertDoesNotExist()
        }

    @Test
    fun anAnnouncedTripShowsItsDatesAndActiveTravelStaysVisiting() =
        runComposeUiTest {
            var shown by mutableStateOf(card(visitingFrom = "2026-12-05", visitingUntil = "2026-12-07"))
            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 400.dp, height = 800.dp)) {
                        SwipeCardStack(
                            cards = listOf(shown),
                            enabled = true,
                            requestedAction = null,
                            distanceUnit = "metric",
                            onActionConsumed = {},
                            onOpenProfile = {},
                            onLinkedPartnerTap = {},
                            onSwiped = { _, _ -> },
                        )
                    }
                }
            }

            onNodeWithTag(SwipeTestTags.VISITING_PILL, useUnmergedTree = true).assertTextEquals("Visiting 5–7 Dec")
            shown = card(visiting = true)
            waitForIdle()
            onNodeWithTag(SwipeTestTags.VISITING_PILL, useUnmergedTree = true).assertTextEquals("Visiting")
        }

    @Test
    fun sharedTagsShowAsInCommonChips() =
        runComposeUiTest {
            setDeck(card(), viewerTags = ProfileTagSet(lifestyleTags = listOf("soft_swap"), intents = listOf("dating")))

            onNodeWithTag(SwipeTestTags.IN_COMMON_ROW, useUnmergedTree = true).assertExists()
            onAllNodesWithTag(SwipeTestTags.IN_COMMON_CHIP, useUnmergedTree = true).assertCountEquals(2)
            onNodeWithTag(SwipeTestTags.IN_COMMON_MORE, useUnmergedTree = true).assertDoesNotExist()
        }

    @Test
    fun moreThanThreeSharedTagsShowThreeChipsAndTheRestAsPlusN() =
        runComposeUiTest {
            val everything =
                ProfileTagSet(
                    lifestyleTags = listOf("soft_swap", "same_room"),
                    experienceLevel = "experienced",
                    logisticsTags = listOf("hosts"),
                    intents = listOf("dating"),
                )
            setDeck(card(), viewerTags = everything)

            onAllNodesWithTag(SwipeTestTags.IN_COMMON_CHIP, useUnmergedTree = true).assertCountEquals(3)
            onNodeWithTag(SwipeTestTags.IN_COMMON_MORE, useUnmergedTree = true).assertExists()
            onNodeWithContentDescription("2 more in common").assertExists()
        }

    @Test
    fun withoutTheViewersTagsThereIsNoInCommonRow() =
        runComposeUiTest {
            setDeck(card(), viewerTags = null)

            onNodeWithTag(SwipeTestTags.IN_COMMON_ROW, useUnmergedTree = true).assertDoesNotExist()
        }

    @Test
    fun theCardsMergedDescriptionReadsEveryNewLabel() =
        runComposeUiTest {
            val everything = card(gender = "woman", fresh = true, tonightActive = true, visitingFrom = "2026-12-05", visitingUntil = "2026-12-07")
            setDeck(everything, viewerTags = ProfileTagSet(lifestyleTags = listOf("soft_swap")))

            // Merged tree: the footer reads as one item, so each label must reach it, not just its own node.
            listOf("Playing tonight", "New", "Visiting 5–7 Dec", "In common", "Soft swap").forEach { label ->
                assertTrue(onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty(), "merged card misses $label")
            }
            assertTrue(onAllNodesWithContentDescription("34, woman").fetchSemanticsNodes().isNotEmpty())
        }
}
