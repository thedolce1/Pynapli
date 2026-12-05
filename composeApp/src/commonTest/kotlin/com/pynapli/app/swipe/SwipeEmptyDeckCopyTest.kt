package com.pynapli.app.swipe

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SwipeEmptyDeckCopyTest {
    @Test
    fun verifiedCouplesOnlySaysNoVerifiedCouplesAndNeverMentionsDealbreakers() {
        // The server never relaxes this filter, so the empty deck must not hint that a lock is the cause.
        val copy = emptyDeckCopy(filtersActive = true, verifiedCouplesOnly = true)
        assertEquals("No verified couples nearby yet", copy.title)
        assertTrue("selfie-verified" in copy.message)
        assertTrue("Widen distance" in copy.message)
        assertFalse("dealbreaker" in copy.message)
    }

    @Test
    fun otherFiltersKeepTheExistingWords() {
        assertEquals("No one else matches your filters", emptyDeckCopy(filtersActive = true, verifiedCouplesOnly = false).title)
        assertEquals("You've seen everyone nearby", emptyDeckCopy(filtersActive = false, verifiedCouplesOnly = false).title)
    }

    @Test
    fun anEmptyMatchesYouDeckThatEveryoneWouldFillSaysNobodyIsLookingForYouYet() {
        // S2-4a: wins over the filter words, since dropping filters would not be the fix.
        val copy = emptyDeckCopy(filtersActive = true, verifiedCouplesOnly = false, everyoneWouldShowMore = true)
        assertEquals("Nobody here is looking for someone like you yet", copy.title)
        assertEquals("Show everyone", SHOW_EVERYONE_LABEL)
    }

    @Test
    fun theEmptyDeckShowsAtMostThreeButtonsWidenOrShowEveryoneFirstThenTravelThenTheGrid() {
        // S2-6b: the order of the empty deck's buttons ("Check again" and "Use a Boost" are text links under them).
        assertEquals(
            listOf(EmptyDeckAction.Widen, EmptyDeckAction.Travel, EmptyDeckAction.BrowseGrid),
            emptyDeckActions(showEveryoneOffered = false, gridAvailable = true),
        )
        assertEquals(
            listOf(EmptyDeckAction.ShowEveryone, EmptyDeckAction.Travel, EmptyDeckAction.BrowseGrid),
            emptyDeckActions(showEveryoneOffered = true, gridAvailable = true),
        )
        // No Grid to switch to: Widen comes back as the third button behind Show everyone.
        assertEquals(
            listOf(EmptyDeckAction.ShowEveryone, EmptyDeckAction.Travel, EmptyDeckAction.Widen),
            emptyDeckActions(showEveryoneOffered = true, gridAvailable = false),
        )
        assertEquals(
            listOf(EmptyDeckAction.Widen, EmptyDeckAction.Travel),
            emptyDeckActions(showEveryoneOffered = false, gridAvailable = false),
        )
        assertEquals("Browse the Grid", EmptyDeckAction.BrowseGrid.label(filtersActive = false))
        assertEquals("Widen filters", EmptyDeckAction.Widen.label(filtersActive = true))
    }
}
