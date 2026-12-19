package com.pynapli.app.design

import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

// UI-4: the app-wide toast. The clock is held (autoAdvance = false) so a toast can be read before its
// auto-dismiss runs, then moved on by hand.
@OptIn(ExperimentalTestApi::class)
class PynapliToastTest {
    @Test
    fun aToastShowsAsAPoliteLiveRegionThenLeavesOnItsOwn() =
        runComposeUiTest {
            val bus = PynapliToastBus()
            mainClock.autoAdvance = false
            setContent { PynapliTheme { PynapliToastHost(bus = bus) } }
            mainClock.advanceTimeBy(100) // the host starts collecting

            bus.show("Saved")
            mainClock.advanceTimeBy(500)
            onNodeWithText("Saved").assertExists()
            onNodeWithTag(PynapliToastTags.TOAST).assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))

            mainClock.advanceTimeBy(PynapliToastTokens.DURATION_MILLIS - 1_000)
            onNodeWithText("Saved").assertExists()

            mainClock.advanceTimeBy(1_500)
            onNodeWithText("Saved").assertDoesNotExist()
        }

    @Test
    fun theActionFiresOnceAndTakesTheToastDown() =
        runComposeUiTest {
            val bus = PynapliToastBus()
            var undos = 0
            mainClock.autoAdvance = false
            setContent { PynapliTheme { PynapliToastHost(bus = bus) } }
            mainClock.advanceTimeBy(100)

            bus.show(message = "Message deleted", actionLabel = "Undo", onAction = { undos += 1 })
            mainClock.advanceTimeBy(500)
            onNodeWithTag(PynapliToastTags.ACTION).performClick()
            mainClock.advanceTimeBy(500)

            assertEquals(1, undos)
            onNodeWithText("Message deleted").assertDoesNotExist()
        }

    @Test
    fun aToastWithAnActionStaysLongerThenLeaves() =
        runComposeUiTest {
            val bus = PynapliToastBus()
            mainClock.autoAdvance = false
            setContent { PynapliTheme { PynapliToastHost(bus = bus) } }
            mainClock.advanceTimeBy(100)

            bus.show(message = "Message deleted", actionLabel = "Undo", onAction = {})
            mainClock.advanceTimeBy(PynapliToastTokens.DURATION_MILLIS + 1_000)
            onNodeWithText("Message deleted").assertExists()

            mainClock.advanceTimeBy(PynapliToastTokens.DURATION_WITH_ACTION_MILLIS)
            onNodeWithText("Message deleted").assertDoesNotExist()
        }

    @Test
    fun toastsQueueAndShowOneAtATime() =
        runComposeUiTest {
            val bus = PynapliToastBus()
            mainClock.autoAdvance = false
            setContent { PynapliTheme { PynapliToastHost(bus = bus) } }
            mainClock.advanceTimeBy(100)

            bus.show("First")
            bus.show("Second")
            mainClock.advanceTimeBy(500)
            onNodeWithText("First").assertExists()
            onNodeWithText("Second").assertDoesNotExist()

            mainClock.advanceTimeBy(PynapliToastTokens.DURATION_MILLIS)
            onNodeWithText("First").assertDoesNotExist()
            onNodeWithText("Second").assertExists()
        }

    @Test
    fun dismissingByEventWorksOnceAndNeverTakesDownTheNextToast() =
        runBlocking {
            // A second tap on an exiting card, or a tap on the old card after the next toast took over,
            // must neither run the action twice nor dismiss the toast now showing.
            val state = PynapliToastHostState()
            val first = PynapliToastEvent(message = "Archived")
            val shown = launch { state.show(first) }
            yield()
            assertTrue(state.dismiss(first))
            assertFalse(state.dismiss(first))
            shown.join()

            val second = PynapliToastEvent(message = "Saved")
            val next = launch { state.show(second) }
            yield()
            assertFalse(state.dismiss(first))
            assertSame(second, state.current)
            assertTrue(state.dismiss(second))
            next.join()
        }
}
