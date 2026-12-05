package com.pynapli.app.swipe

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliTheme
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals

/** S2-6a: the "You're out of likes" sheet says when the likes refill and offers unlimited likes. */
@OptIn(ExperimentalTestApi::class)
class SwipeOutOfLikesSheetTest {
    private val now = 1_764_870_000_000L // 2025-12-04T17:40:00Z
    private val resetAt = now + 4 * 60 * 60 * 1000L // 21:40 UTC

    @Test
    fun theSheetShowsTheRefillTimeAndBothActions() =
        runComposeUiTest {
            var upgrades = 0
            var dismissals = 0
            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 400.dp, height = 800.dp)) {
                        OutOfLikesSheet(
                            resetAtMillis = resetAt,
                            nowMillis = now,
                            onGetUnlimitedLikes = { upgrades += 1 },
                            onKeepBrowsing = { dismissals += 1 },
                            timeZone = TimeZone.UTC,
                        )
                    }
                }
            }

            onNodeWithText("You're out of likes").assertExists()
            onNodeWithTag(SwipeOutOfLikesTags.BODY, useUnmergedTree = true).assertTextEquals("Your likes refill at 9:40 pm.")
            onNodeWithTag(SwipeOutOfLikesTags.GET_UNLIMITED).performClick()
            onNodeWithTag(SwipeOutOfLikesTags.KEEP_BROWSING).performClick()

            assertEquals(1, upgrades)
            assertEquals(1, dismissals)
        }
}
