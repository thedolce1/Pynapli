package com.pynapli.app.tonight

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runComposeUiTest
import com.pynapli.shared.network.dto.ProposeTonightSessionRequestDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StartTonightSheetTest {
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun selectingAProfilePhotoAttachesItToTheProposal() =
        runComposeUiTest {
            var captured: ProposeTonightSessionRequestDto? = null
            setContent {
                StartTonightSheetBody(
                    isSubmitting = false,
                    photoOptions =
                        listOf(
                            TonightPhotoOptionUi(assetId = "a1", thumbnailUrl = ""),
                            TonightPhotoOptionUi(assetId = "a2", thumbnailUrl = ""),
                        ),
                    onSubmit = { captured = it },
                )
            }
            waitForIdle()

            // The photo row scrolls sideways inside the sheet's vertical scroll, and performScrollTo on a photo
            // only moves the row; bring the row itself into view first (T2's sections push it below the fold).
            onNodeWithTag(StartTonightTags.PHOTO_ROW, useUnmergedTree = true).performScrollTo()
            onNodeWithTag(StartTonightTags.photo("a2"), useUnmergedTree = true).performScrollTo().performClick()
            onNodeWithTag(StartTonightTags.SUBMIT, useUnmergedTree = true).performScrollTo().performClick()

            assertEquals("a2", captured?.photoMediaAssetId)
            // Defaults: a solo session.
            assertEquals("solo", captured?.mode)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun proposalHasNoPhotoWhenNoneSelected() =
        runComposeUiTest {
            var captured: ProposeTonightSessionRequestDto? = null
            setContent {
                StartTonightSheetBody(
                    isSubmitting = false,
                    photoOptions = listOf(TonightPhotoOptionUi(assetId = "a1", thumbnailUrl = "")),
                    onSubmit = { captured = it },
                )
            }
            waitForIdle()

            onNodeWithTag(StartTonightTags.SUBMIT, useUnmergedTree = true).performScrollTo().performClick()

            assertNull(captured?.photoMediaAssetId)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun mapPrecisionDefaultsToTheZoneAndJustMyCityIsSent() =
        runComposeUiTest {
            var captured: ProposeTonightSessionRequestDto? = null
            setContent {
                StartTonightSheetBody(isSubmitting = false, photoOptions = emptyList(), onSubmit = { captured = it })
            }
            waitForIdle()

            onNodeWithTag(StartTonightTags.SUBMIT, useUnmergedTree = true).performScrollTo().performClick()
            assertEquals("zone", captured?.locationPrecision)

            onNodeWithTag(StartTonightTags.precision("city"), useUnmergedTree = true).performScrollTo().performClick()
            waitForIdle()
            onNodeWithTag(StartTonightTags.SUBMIT, useUnmergedTree = true).performScrollTo().performClick()
            assertEquals("city", captured?.locationPrecision)
        }

    // ---- Tonight T2 ----

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun defaultsAreNowAnyoneAndNotVerifiedOnly() =
        runComposeUiTest {
            var captured: ProposeTonightSessionRequestDto? = null
            setContent {
                StartTonightSheetBody(isSubmitting = false, photoOptions = emptyList(), onSubmit = { captured = it }, startChoices = T2_CHOICES)
            }
            waitForIdle()

            onNodeWithTag(StartTonightTags.SUBMIT, useUnmergedTree = true).performScrollTo().performClick()
            assertNull(captured?.startsAt)
            assertEquals(emptyList<String>(), captured?.lookingFor)
            assertEquals(false, captured?.verifiedOnly)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aLaterStartAndLookingForChipsAreSent() =
        runComposeUiTest {
            var captured: ProposeTonightSessionRequestDto? = null
            setContent {
                StartTonightSheetBody(isSubmitting = false, photoOptions = emptyList(), onSubmit = { captured = it }, startChoices = T2_CHOICES)
            }
            waitForIdle()

            onNodeWithTag(StartTonightTags.start(2), useUnmergedTree = true).performScrollTo().performClick()
            onNodeWithTag(StartTonightTags.lookingFor("single_woman"), useUnmergedTree = true).performScrollTo().performClick()
            onNodeWithTag(StartTonightTags.lookingFor("couple"), useUnmergedTree = true).performScrollTo().performClick()
            // Tapping a chip twice takes it back off.
            onNodeWithTag(StartTonightTags.lookingFor("single_man"), useUnmergedTree = true).performScrollTo().performClick()
            onNodeWithTag(StartTonightTags.lookingFor("single_man"), useUnmergedTree = true).performScrollTo().performClick()
            waitForIdle()
            onNodeWithTag(StartTonightTags.LATER_COPY, useUnmergedTree = true).assertExists()
            onNodeWithTag(StartTonightTags.SUBMIT, useUnmergedTree = true).performScrollTo().performClick()

            assertEquals("2099-11-30T22:00:00Z", captured?.startsAt)
            assertEquals(listOf("couple", "single_woman"), captured?.lookingFor)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun verifiedOnlyIsOffAndLinksToVerificationUntilThePhotoIsVerified() =
        runComposeUiTest {
            var captured: ProposeTonightSessionRequestDto? = null
            var openedVerification = false
            var verified by mutableStateOf(false)
            setContent {
                StartTonightSheetBody(
                    isSubmitting = false,
                    photoOptions = emptyList(),
                    onSubmit = { captured = it },
                    viewerPhotoVerified = verified,
                    onOpenPhotoVerification = { openedVerification = true },
                    startChoices = T2_CHOICES,
                )
            }
            waitForIdle()

            onNodeWithTag(StartTonightTags.VERIFIED_ONLY, useUnmergedTree = true).performScrollTo().assertIsNotEnabled()
            onNodeWithTag(StartTonightTags.VERIFY_HINT, useUnmergedTree = true).assertExists()
            onNodeWithTag(StartTonightTags.VERIFY_LINK, useUnmergedTree = true).performScrollTo().performClick()
            assertTrue(openedVerification)

            verified = true
            waitForIdle()
            onNodeWithTag(StartTonightTags.VERIFY_HINT, useUnmergedTree = true).assertDoesNotExist()
            onNodeWithTag(StartTonightTags.VERIFIED_ONLY, useUnmergedTree = true).performScrollTo().assertIsEnabled().performClick()
            onNodeWithTag(StartTonightTags.SUBMIT, useUnmergedTree = true).performScrollTo().performClick()
            assertEquals(true, captured?.verifiedOnly)
        }
}

private val T2_CHOICES =
    listOf(
        TonightStartChoice(label = "Now", isoInstant = null),
        TonightStartChoice(label = "21:00", isoInstant = "2099-11-30T21:00:00Z"),
        TonightStartChoice(label = "22:00", isoInstant = "2099-11-30T22:00:00Z"),
    )
