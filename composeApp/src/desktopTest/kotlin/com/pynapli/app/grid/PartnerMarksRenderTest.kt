package com.pynapli.app.grid

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.v2.runComposeUiTest
import com.pynapli.app.design.PynapliTheme
import com.pynapli.app.swipe.SwipeLinkedPartnerBadge
import com.pynapli.app.swipe.SwipeTestTags
import com.pynapli.app.tonight.PlayingTonightTags
import com.pynapli.app.tonight.TonightFeedItemUi
import com.pynapli.app.tonight.TonightIntent
import com.pynapli.app.tonight.TonightLinkedPartnerUi
import com.pynapli.app.tonight.TonightSessionRow
import kotlin.test.Test

/**
 * Swipe (and Psync, which deals the same card) and Tonight partner minis draw the partner's own
 * "34 · W" mark with the Grid tile's own caption composable, and nothing when the server sent none.
 */
class PartnerMarksRenderTest {
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun theSwipeMiniShowsTheMarkAndSaysItToScreenReaders() =
        runComposeUiTest {
            setContent {
                PynapliTheme(themeMode = "dark") {
                    SwipeLinkedPartnerBadge(
                        thumbnailUrl = null,
                        caption = partnerMiniCaption(age = 34, gender = "woman"),
                        description = partnerMiniDescription(age = 34, gender = "woman"),
                    )
                }
            }

            onNodeWithTag(SwipeTestTags.LINKED_PARTNER_CAPTION, useUnmergedTree = true).assertIsDisplayed()
            onNodeWithContentDescription("Linked partner, 34, woman").assertExists()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aSwipeMiniWithoutMarksDrawsNoCaption() =
        runComposeUiTest {
            setContent {
                PynapliTheme(themeMode = "dark") {
                    SwipeLinkedPartnerBadge(
                        thumbnailUrl = null,
                        caption = partnerMiniCaption(age = null, gender = null),
                    )
                }
            }

            onNodeWithTag(SwipeTestTags.LINKED_PARTNER_CAPTION, useUnmergedTree = true).assertDoesNotExist()
            onNodeWithContentDescription("Linked partner").assertExists()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aTonightRowShowsThePartnersMarkOnlyWhenSent() =
        runComposeUiTest {
            setContent {
                PynapliTheme(themeMode = "dark") {
                    androidx.compose.foundation.layout.Column {
                        TonightSessionRow(item = tonightItem("marked", age = 29, gender = "man"), onOpenProfile = {}, onMessage = {})
                        TonightSessionRow(item = tonightItem("plain", age = null, gender = null), onOpenProfile = {}, onMessage = {})
                    }
                }
            }

            onNodeWithTag(PlayingTonightTags.partnerCaption("marked"), useUnmergedTree = true).assertIsDisplayed()
            onNodeWithTag(PlayingTonightTags.partnerCaption("plain"), useUnmergedTree = true).assertDoesNotExist()
        }

    private fun tonightItem(
        id: String,
        age: Int?,
        gender: String?,
    ): TonightFeedItemUi =
        TonightFeedItemUi(
            sessionId = id,
            userId = "owner-$id",
            displayName = "Owner $id",
            thumbnailUrl = null,
            online = false,
            intent = TonightIntent.fromServer("together"),
            intentRaw = "together",
            hostMode = "public_meet_first",
            note = null,
            photoUrl = null,
            distanceLabel = "1 km",
            distanceMeters = 1_000,
            zoneKey = null,
            linkedPartner =
                TonightLinkedPartnerUi(
                    userId = "partner-$id",
                    displayName = "Partner $id",
                    thumbnailUrl = null,
                    online = false,
                    age = age,
                    gender = gender,
                ),
        )
}
