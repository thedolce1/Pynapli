package com.pynapli.app.design

import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.onAllNodesWithText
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

// UI-4: the app-wide toast. The action test holds the clock (autoAdvance = false) to read the toast before it
// leaves; the auto-dismiss tests use short real durations, since that timer is not on the test clock.
@OptIn(ExperimentalTestApi::class)
class PynapliToastTest {
    @Test
    fun aToastShowsAsAPoliteLiveRegionThenLeavesOnItsOwn() =
        runComposeUiTest {
            // The auto-dismiss timer runs on real time (the composition's coroutine delay, not the
            // test's mainClock), so the timing tests use a short real duration and wait for it.
            val bus = PynapliToastBus()
            setContent { PynapliTheme { PynapliToastHost(bus = bus) } }
            waitForIdle() // the host starts collecting

            bus.show(PynapliToastEvent(message = "Saved", durationMillis = 300))
            waitUntil(timeoutMillis = 2_000) { onAllNodesWithText("Saved").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithTag(PynapliToastTags.TOAST).assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))

            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Saved").fetchSemanticsNodes().isEmpty() }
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
    fun aToastWithAnActionStaysLongerByDefault() {
        assertEquals(PynapliToastTokens.DURATION_MILLIS, PynapliToastEvent(message = "Saved").durationMillis)
        val withAction = PynapliToastEvent(message = "Message deleted", actionLabel = "Undo", onAction = {})
        assertEquals(PynapliToastTokens.DURATION_WITH_ACTION_MILLIS, withAction.durationMillis)
        assertTrue(PynapliToastTokens.DURATION_WITH_ACTION_MILLIS > PynapliToastTokens.DURATION_MILLIS)
    }

    @Test
    fun toastsQueueAndShowOneAtATime() =
        runComposeUiTest {
            val bus = PynapliToastBus()
            setContent { PynapliTheme { PynapliToastHost(bus = bus) } }
            waitForIdle()

            bus.show(PynapliToastEvent(message = "First", durationMillis = 300))
            bus.show(PynapliToastEvent(message = "Second", durationMillis = 300))
            waitUntil(timeoutMillis = 2_000) { onAllNodesWithText("First").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithText("Second").assertDoesNotExist()

            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithText("First").fetchSemanticsNodes().isEmpty() &&
                    onAllNodesWithText("Second").fetchSemanticsNodes().isNotEmpty()
            }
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
