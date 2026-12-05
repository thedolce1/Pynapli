package com.pynapli.app.swipe

import com.pynapli.app.grid.Intent
import com.pynapli.app.grid.LogisticsTag
import com.pynapli.shared.network.dto.SwipeAction
import com.pynapli.shared.network.dto.SwipeCardDto
import com.pynapli.shared.network.dto.SwipeDealbreakerKey
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** S2-6b: the Swipe filter store and the key-value swipe queue store (web and desktop use these). */
class SwipeFilterStoreTest {
    // Filters that survive partner reconciliation (Linked on, so partner filters apply) and cover the deck mode.
    private val chosen =
        SwipeFilters(
            linked = true,
            radiusMeters = 50_000,
            minimumAge = 28,
            maximumAge = 44,
            intents = setOf(Intent.Dating),
            logisticsTags = setOf(LogisticsTag.Hosts),
            partnerGenders = setOf("woman"),
            dealbreakers = setOf(SwipeDealbreakerKey.AGE),
            noSingleMen = true,
            showEveryone = true,
        )

    private class Blob(
        var value: String? = null,
    ) {
        var removed = 0
    }

    private fun store(
        blob: Blob,
        userId: () -> String?,
    ): AccountBoundSwipeFilterStore =
        AccountBoundSwipeFilterStore(
            currentUserId = userId,
            read = { blob.value },
            write = { blob.value = it },
            remove = {
                blob.removed += 1
                blob.value = null
            },
        )

    @Test
    fun filtersRoundTripForTheSameAccountIncludingTheDeckMode() =
        runTest {
            val blob = Blob()
            val store = store(blob) { "viewer-1" }

            store.save(chosen)

            assertEquals(chosen, store.load())
            assertFalse("\"cursor\":\"" in blob.value.orEmpty(), "no cursor is stored")
        }

    @Test
    fun anotherAccountNeverRestoresThemAndTheBlobIsDeleted() =
        runTest {
            val blob = Blob()
            var userId: String? = "viewer-1"
            val store = store(blob) { userId }
            store.save(chosen)

            userId = "viewer-2"

            assertNull(store.load())
            assertNull(blob.value)
            assertEquals(1, blob.removed)
        }

    @Test
    fun aCorruptBlobReadsAsNothingSavedAndIsDeleted() =
        runTest {
            val blob = Blob("{not json")
            val store = store(blob) { "viewer-1" }

            assertNull(store.load())
            assertNull(blob.value)
        }

    @Test
    fun aSaveWithNobodySignedInKeepsNothing() =
        runTest {
            val blob = Blob(encodeSwipeFilters("viewer-1", chosen))
            val store = store(blob) { null }

            store.save(chosen)

            assertNull(blob.value)
        }

    @Test
    fun theKeyValueQueueRoundTripsPerOwnerAndClearsACorruptPayload() =
        runTest {
            val map = mutableMapOf<String, String>()
            val queue =
                KeyValueSwipeActionQueueStore(
                    read = { map[it] },
                    write = { key, value -> map[key] = value },
                    remove = { map.remove(it) },
                )
            val action =
                QueuedSwipeAction(
                    actionId = "a-1",
                    deckSessionId = "deck-1",
                    card = SwipeCardDto(userId = "t-1", displayName = "Maya", rankToken = "swipe:test:t-1"),
                    action = SwipeAction.LIKE,
                    browseToken = "browse-1",
                )

            queue.save("viewer-1", listOf(action))
            assertEquals(listOf(action), queue.load("viewer-1"))
            assertEquals(emptyList(), queue.load("viewer-2"))
            assertTrue(map.containsKey("swipe.pending.actions.v1:viewer-1"), "same key as the mobile app_meta queue")

            map["swipe.pending.actions.v1:viewer-1"] = "garbage"
            assertEquals(emptyList(), queue.load("viewer-1"))
            assertFalse(map.containsKey("swipe.pending.actions.v1:viewer-1"), "a corrupted payload is deleted")

            queue.save("viewer-1", listOf(action))
            queue.save("viewer-1", emptyList())
            assertTrue(map.isEmpty(), "an empty queue keeps nothing")
        }

    @Test
    fun theDesktopQueueKeyIsASafeFileName() {
        val key = fileSafeSwipeQueueKey("user:1/..\\x")
        assertFalse(':' in key)
        assertFalse('/' in key)
        assertFalse('\\' in key)
        assertEquals("swipe-pending-actions-v1_anonymous", fileSafeSwipeQueueKey(null))
    }
}
