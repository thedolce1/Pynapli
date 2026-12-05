package com.pynapli.app.swipe

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliTheme
import com.pynapli.shared.network.dto.SwipeAction
import com.pynapli.shared.network.dto.SwipeCardDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * S2-6a review: the out-of-likes lock on the card reads the clock at the gesture. While the window runs
 * a like drag springs back; once its reset time has passed, the first drag likes, even though nothing
 * recomposed the lock away.
 */
@OptIn(ExperimentalTestApi::class)
class SwipeLikeLockGestureTest {
    private val cards =
        listOf("a", "b").map { id -> SwipeCardDto(userId = id, displayName = "Sam $id", displayAge = 30, rankToken = "t-$id") }

    private fun ComposeUiTest.setStack(
        lockedUntilMillis: Long?,
        swiped: MutableList<Pair<String, String>>,
        lockedLikes: MutableList<String>,
    ) {
        setContent {
            var deck by remember { mutableStateOf(cards) }
            PynapliTheme(themeMode = "dark") {
                Box(modifier = Modifier.size(width = 360.dp, height = 560.dp)) {
                    SwipeCardStack(
                        cards = deck,
                        enabled = true,
                        requestedAction = null,
                        distanceUnit = "metric",
                        onActionConsumed = {},
                        onOpenProfile = {},
                        onLinkedPartnerTap = {},
                        onSwiped = { card, action ->
                            swiped += card.userId to action
                            deck = deck.filterNot { it.userId == card.userId }
                        },
                        onPineappleGesture = {},
                        onLockedLike = { lockedLikes += it.userId },
                        plainLikeLockedUntilMillis = lockedUntilMillis,
                    )
                }
            }
        }
    }

    private fun ComposeUiTest.flickRight() {
        onNodeWithTag(SwipeTestTags.TOP_CARD).performTouchInput {
            swipe(start = center, end = Offset(width * 0.95f, centerY), durationMillis = 120)
        }
        mainClock.advanceTimeBy(600)
        waitForIdle()
    }

    @Test
    fun aLikeDragWhileTheWindowRunsSpringsBack() =
        runComposeUiTest {
            val swiped = mutableListOf<Pair<String, String>>()
            val lockedLikes = mutableListOf<String>()
            setStack(lockedUntilMillis = swipeNowMillis() + 60 * 60 * 1000L, swiped = swiped, lockedLikes = lockedLikes)

            flickRight()

            assertTrue(swiped.isEmpty())
            assertEquals(listOf("a"), lockedLikes)
        }

    @Test
    fun theFirstLikeDragAfterTheResetLikes() =
        runComposeUiTest {
            val swiped = mutableListOf<Pair<String, String>>()
            val lockedLikes = mutableListOf<String>()
            // The lock as last drawn: its reset time has already passed.
            setStack(lockedUntilMillis = swipeNowMillis() - 1, swiped = swiped, lockedLikes = lockedLikes)

            flickRight()

            assertEquals(listOf("a" to SwipeAction.LIKE), swiped)
            assertTrue(lockedLikes.isEmpty())
        }
}
