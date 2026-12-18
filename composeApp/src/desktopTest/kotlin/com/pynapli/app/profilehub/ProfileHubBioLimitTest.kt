package com.pynapli.app.profilehub

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliTheme
import com.pynapli.shared.network.dto.AuthUserDto
import com.pynapli.shared.network.dto.DiscoverySettingsDto
import com.pynapli.shared.network.dto.MeDto
import com.pynapli.shared.network.dto.ProfileDto
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * Profile slice 3: the bio counter reads "N of 255". A bio stored before the limit was lowered shows in full
 * with no error and does not block Save; once edited, an over-limit bio turns the field red and asks to shorten
 * it, which clears at 255 or fewer.
 */
class ProfileHubBioLimitTest {
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun anUnchangedLongBioShowsNoErrorAndAnEditedOneDoesUntilItFits() =
        runComposeUiTest {
            val legacyBio = "y".repeat(400)
            val me = meWithBio(legacyBio)
            val state = mutableStateOf(ProfileHubUiState(me = me, draft = me.profile.toDraft(), editVisible = true))
            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 390.dp, height = 2400.dp)) {
                        ProfileEditContent(
                            state = state.value,
                            onBack = {},
                            onDisplayNameChanged = { value -> state.value = state.value.copy(draft = state.value.draft.copy(displayName = value)) },
                            onBirthdateChanged = {},
                            onBioChanged = { value -> state.value = state.value.copy(draft = state.value.draft.copy(bio = value)) },
                            onNeighborhoodChanged = {},
                            onGenderChanged = {},
                            onOrientationChanged = {},
                            onOrientationDetailChanged = {},
                            onRelationshipContextChanged = {},
                            onDiscoveryStyleChanged = {},
                            onToggleLifestyleTag = {},
                            onExperienceLevelChanged = {},
                            onBoundaryStanceChanged = { _, _ -> },
                            onToggleLogisticsTag = {},
                            onToggleIntent = {},
                            onSave = {},
                            onDismissError = {},
                            onManagePhotos = {},
                            profilePhotos = emptyList(),
                        )
                    }
                }
            }

            // Loaded as stored: the whole bio, a plain counter, no error, and Save would go through.
            onNodeWithText("400 of 255").assertExists()
            onAllNodesWithText(BIO_TOO_LONG_MESSAGE, substring = true).assertCountEquals(0)
            onAllNodes(hasError).assertCountEquals(0)
            state.value = state.value.copy(draft = state.value.draft.copy(displayName = "Maya B"))
            assertFalse(state.value.bioNeedsShortening)
            assertNull(state.value.draft.validationError(savedBio = state.value.savedBio))

            // Edited but still over: the counter and the field turn to the error state with the shorten message.
            state.value = state.value.copy(draft = state.value.draft.copy(bio = "y".repeat(300)))
            waitForIdle()
            onNodeWithText("300 of 255. $BIO_TOO_LONG_MESSAGE").assertExists()
            onAllNodes(hasError).assertCountEquals(1)

            // At the limit: cleared.
            state.value = state.value.copy(draft = state.value.draft.copy(bio = "y".repeat(255)))
            waitForIdle()
            onNodeWithText("255 of 255").assertExists()
            onAllNodesWithText(BIO_TOO_LONG_MESSAGE, substring = true).assertCountEquals(0)
            onAllNodes(hasError).assertCountEquals(0)
        }

    private val hasError = SemanticsMatcher.keyIsDefined(SemanticsProperties.Error)
}

private fun meWithBio(bio: String): MeDto =
    MeDto(
        user = AuthUserDto(userId = "owner-user-id", status = "active"),
        profile =
            ProfileDto(
                userId = "owner-user-id",
                displayName = "Maya",
                bio = bio,
                gender = "woman",
                displayAge = 36,
                discoveryStyle = "both",
                profileCompletenessScore = 80,
                moderationStatus = "approved",
                visibilityStatus = "visible",
            ),
        discoverySettings =
            DiscoverySettingsDto(
                gridVisible = true,
                swipeVisible = true,
                eventsVisible = true,
                showDistance = true,
                showInViewedLists = true,
                incognito = false,
                allowGridMessages = true,
                gridMessagePolicy = "everyone",
                allowFlirts = true,
                allowIntroNotes = true,
                allowAlbumRequests = true,
                soloEnabled = true,
                togetherEnabled = true,
                socialEnabled = true,
            ),
    )
