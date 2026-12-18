package com.pynapli.app.messages

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class UnreadTabTitleTest {
    @Test
    fun titleCarriesTheUnreadCountOnlyWhenThereIsOne() {
        assertEquals("Pynapli", unreadTabTitle(0))
        assertEquals("Pynapli", unreadTabTitle(-2))
        assertEquals("(1) Pynapli", unreadTabTitle(1))
        assertEquals("(99) Pynapli", unreadTabTitle(99))
        assertEquals("(99+) Pynapli", unreadTabTitle(100))
    }

    @Test
    fun badgeCountIsZeroWhileSignedOutAndEmitsOnlyOnChange() =
        runTest {
            val signedIn = MutableStateFlow(false)
            val unread = MutableStateFlow(4)
            val seen = mutableListOf<Int>()
            val collecting = launch(UnconfinedTestDispatcher(testScheduler)) { unreadBadgeCount(signedIn, unread).toList(seen) }

            signedIn.value = true
            unread.value = 4
            unread.value = 6
            signedIn.value = false
            collecting.cancel()

            assertEquals(listOf(0, 4, 6, 0), seen)
        }
}
