package com.pynapli.app.swipe

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * S2-6a: the "You're out of likes" sheet stays vague about the refill (founder rule 2026-12-04: never when
 * or how long, no number) and offers unlimited likes.
 */
@OptIn(ExperimentalTestApi::class)
class SwipeOutOfLikesSheetTest {
    @Test
    fun theSheetIsVagueAboutTheRefillAndShowsBothActions() =
        runComposeUiTest {
            var upgrades = 0
            var dismissals = 0
            setContent {
                PynapliTheme(themeMode = "dark") {
                    Box(modifier = Modifier.size(width = 400.dp, height = 800.dp)) {
                        OutOfLikesSheet(
                            onGetUnlimitedLikes = { upgrades += 1 },
                            onKeepBrowsing = { dismissals += 1 },
                        )
                    }
                }
            }

            onNodeWithText("You're out of likes").assertExists()
            val body = onNodeWithTag(SwipeOutOfLikesTags.BODY, useUnmergedTree = true)
            body.assertTextEquals("Your likes refill soon. Check back in a little while, or get unlimited likes now.")
            val shown =
                body
                    .fetchSemanticsNode()
                    .config
                    .getOrNull(SemanticsProperties.Text)
                    .orEmpty()
                    .joinToString(" ") { it.text }
            assertFalse(shown.any { it.isDigit() }, "no time, countdown or number: $shown")
            onNodeWithTag(SwipeOutOfLikesTags.GET_UNLIMITED).performClick()
            onNodeWithTag(SwipeOutOfLikesTags.KEEP_BROWSING).performClick()

            assertEquals(1, upgrades)
            assertEquals(1, dismissals)
        }
}
