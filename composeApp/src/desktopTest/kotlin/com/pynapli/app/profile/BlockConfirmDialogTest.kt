package com.pynapli.app.profile

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import com.pynapli.app.design.PynapliTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/** MC-2 (M14): "Also block {partner}" shows only for a partner the profile shows, unticked, and is sent as ticked. */
class BlockConfirmDialogTest {
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun noVisiblePartnerMeansNoTick() =
        runComposeUiTest {
            val choices = mutableListOf<BlockChoice>()
            setContent {
                PynapliTheme(themeMode = "dark") {
                    BlockConfirmDialog(displayName = "Alex", isBlocking = false, onConfirm = { choices += it }, onDismiss = {})
                }
            }

            onNodeWithText("Block Alex?").assertExists()
            onNodeWithTag(BlockDialogTestTags.alsoBlockPartner).assertDoesNotExist()
            onNodeWithText("Block").performClick()

            assertEquals(listOf(BlockChoice(alsoBlockLinkedPartner = false)), choices)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aVisiblePartnerIsOfferedUntickedAndLeftAloneUnlessTicked() =
        runComposeUiTest {
            val choices = mutableListOf<BlockChoice>()
            setContent {
                PynapliTheme(themeMode = "dark") {
                    BlockConfirmDialog(
                        displayName = "Alex",
                        isBlocking = false,
                        onConfirm = { choices += it },
                        onDismiss = {},
                        linkedPartnerName = "Jo",
                    )
                }
            }

            onNodeWithText("Also block Jo").assertExists()
            onNodeWithTag(BlockDialogTestTags.alsoBlockPartner).assertIsOff()
            onNodeWithText("Block").performClick()
            assertEquals(listOf(BlockChoice(alsoBlockLinkedPartner = false)), choices, "unticked: only Alex")

            onNodeWithTag(BlockDialogTestTags.alsoBlockPartner).performClick()
            onNodeWithText("Block").performClick()
            assertEquals(BlockChoice(alsoBlockLinkedPartner = true), choices.last(), "ticked: Jo too")
        }
}
