package com.pynapli.app.profile

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliTheme
import com.pynapli.app.grid.GridProfileCardUi
import com.pynapli.shared.network.dto.LinkedPartnerMiniDto
import com.pynapli.shared.network.dto.PublicProfileDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ProfileDetailLayoutTest {
    private val card = GridProfileCardUi(id = "u1", displayName = "Maya", online = false, distanceLabel = "2 km")

    private fun profile(
        bio: String? = null,
        lifestyleTags: List<String> = emptyList(),
        boundaries: List<String> = emptyList(),
        linkedPartner: LinkedPartnerMiniDto? = null,
    ) = PublicProfileDto(
        userId = "u1",
        displayName = "Maya",
        discoveryStyle = "both",
        bio = bio,
        lifestyleTags = lifestyleTags,
        boundaries = boundaries,
        linkedPartner = linkedPartner,
        allowGridMessages = true,
        allowFlirts = true,
        allowAlbumRequests = true,
    )

    @OptIn(ExperimentalTestApi::class)
    private fun androidx.compose.ui.test.ComposeUiTest.show(profile: PublicProfileDto) =
        setContent {
            PynapliTheme(themeMode = "dark") {
                Box(modifier = Modifier.size(width = 390.dp, height = 2400.dp)) {
                    ProfileDetailSheet(
                        state = ProfileDetailUiState(selectedCard = card, profile = profile),
                        onDismiss = {},
                        onMessage = {},
                        onSpark = {},
                        onRequestAlbum = {},
                        onViewPrivateAlbum = {},
                        onHide = {},
                        onBlock = {},
                        onReport = { _, _ -> },
                        onOpenLinkedPartner = {},
                    )
                }
            }
        }

    private val styleLabel =
        com.pynapli.app.grid
            .discoveryTagLabel("both")

    private fun SemanticsNodeInteraction.top() = getUnclippedBoundsInRoot().top

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun sectionsAppearInOrderAndMoreAboutMeIsCollapsedUntilTapped() =
        runComposeUiTest {
            show(
                profile(
                    bio = "Hi there",
                    lifestyleTags = listOf("soft_swap", "same_room"),
                    boundaries = listOf("photos:ask_first"),
                    linkedPartner = LinkedPartnerMiniDto(userId = "p1", displayName = "Sam"),
                ),
            )
            val tops =
                listOf(
                    ProfileDetailTags.HERO,
                    ProfileDetailTags.BIO,
                    ProfileDetailTags.INTO,
                    ProfileDetailTags.BOUNDARIES,
                    ProfileDetailTags.PARTNER,
                    ProfileDetailTags.MORE_ABOUT,
                ).map { onNodeWithTag(it, useUnmergedTree = true).top() }
            assertEquals(tops.sorted(), tops, "sections out of order: $tops")
            assertEquals(tops.distinct(), tops)

            onNodeWithText("Hide").assertDoesNotExist()
            onNodeWithText("Show").assertExists()
            // The chip row (style label) is inside the collapsed section.
            assertEquals(0, onAllNodesWithText(styleLabel, useUnmergedTree = true).fetchSemanticsNodes().size)
            onNodeWithTag(ProfileDetailTags.MORE_ABOUT_HEADER, useUnmergedTree = true).performScrollTo().performClick()
            assertTrue(onAllNodesWithText(styleLabel, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aProfileWithNoBioTagsOrPartnerShowsOnlyHeroAndMoreAboutMe() =
        runComposeUiTest {
            show(profile())
            onNodeWithTag(ProfileDetailTags.HERO, useUnmergedTree = true).assertExists()
            onNodeWithTag(ProfileDetailTags.MORE_ABOUT, useUnmergedTree = true).assertExists()
            onNodeWithTag(ProfileDetailTags.LIKE_BACK, useUnmergedTree = true).assertDoesNotExist()
            onNodeWithText("Message").assertExists()
            listOf(ProfileDetailTags.BIO, ProfileDetailTags.INTO, ProfileDetailTags.BOUNDARIES, ProfileDetailTags.PARTNER).forEach {
                onNodeWithTag(it, useUnmergedTree = true).assertDoesNotExist()
            }
        }

    @Test
    fun intoTagsTakeOnlySwapRoomAndOtherRowsWithInCommonFirst() {
        val rows =
            listOf(
                LifestyleFactRow("Experience", listOf("Experienced")),
                LifestyleFactRow("Swap", listOf("Soft swap", "Full swap"), inCommon = setOf("Full swap")),
                LifestyleFactRow("Room", listOf("Same-room")),
                LifestyleFactRow("Ask first", listOf("Photos or video")),
            )
        val tags = intoTags(rows)
        assertEquals(listOf("Full swap", "Soft swap", "Same-room"), tags.map { it.label })
        assertEquals(listOf(true, false, false), tags.map { it.inCommon })
    }

    // LifestyleTag has only 8 Swap/Room/Other values, so the 14-tag case feeds intoTags/IntoSection directly.
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun fourteenIntoTagsShowTenThenAllAfterShowAll() =
        runComposeUiTest {
            val values = (1..14).map { "Tag $it" }
            // The last two are in common: they must land in the first ten even though listed last.
            val rows = listOf(LifestyleFactRow("Lifestyle", values, inCommon = setOf("Tag 13", "Tag 14")))
            val tags = intoTags(rows)
            assertEquals(listOf("Tag 13", "Tag 14", "Tag 1"), tags.take(3).map { it.label })
            setContent { PynapliTheme(themeMode = "dark") { Box(Modifier.size(390.dp, 1200.dp)) { IntoSection(tags) } } }
            assertEquals(10, shownTagCount())
            onNodeWithText("Tag 13").assertExists()
            onNodeWithText("Tag 11").assertDoesNotExist()
            onNodeWithTag(ProfileDetailTags.INTO_SHOW_ALL, useUnmergedTree = true).performClick()
            assertEquals(14, shownTagCount())
            onNodeWithTag(ProfileDetailTags.INTO_SHOW_ALL, useUnmergedTree = true).assertDoesNotExist()
        }

    @OptIn(ExperimentalTestApi::class)
    private fun androidx.compose.ui.test.ComposeUiTest.shownTagCount() = (1..14).count { onAllNodesWithText("Tag $it").fetchSemanticsNodes().isNotEmpty() }
}
