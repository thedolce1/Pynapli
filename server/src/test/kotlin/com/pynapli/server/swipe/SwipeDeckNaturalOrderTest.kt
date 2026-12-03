package com.pynapli.server.swipe

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** S2-3b review: the stored natural order carries the Pineapple-only flag; older JSON decodes without it. */
class SwipeDeckNaturalOrderTest {
    private val a = UUID.fromString("00000000-0000-0000-0000-00000000000a")
    private val b = UUID.fromString("00000000-0000-0000-0000-00000000000b")

    @Test
    fun roundTripsThePineappleOnlyFlag() {
        val order =
            SwipeDeckNaturalOrder(
                entries = listOf(SwipeDeckNaturalEntry(a, boosted = false), SwipeDeckNaturalEntry(b, boosted = true, pineappleOnly = true)),
                cellKey = "k",
                complete = false,
                relaxed = false,
            )
        assertEquals(order, SwipeDeckNaturalOrder.decode(order.encode()))
    }

    @Test
    fun anOrderStoredBeforeTheFlagDecodesAsNotPineappleOnly() {
        val json = """{"v":2,"cell":"k","complete":true,"relaxed":false,"ids":["$a","$b"],"boosted":[false,true]}"""
        val decoded = SwipeDeckNaturalOrder.decode(json)
        assertEquals(listOf(SwipeDeckNaturalEntry(a, false), SwipeDeckNaturalEntry(b, true)), decoded?.entries)
    }

    @Test
    fun aFlagListOfTheWrongSizeIsUnreadable() {
        val json = """{"v":2,"cell":"k","complete":true,"relaxed":false,"ids":["$a"],"boosted":[false],"pineappleOnly":[false,true]}"""
        assertNull(SwipeDeckNaturalOrder.decode(json))
    }
}
