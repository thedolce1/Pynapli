package com.pynapli.app.security

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class CountingScreenSecurityTest {
    @Test
    fun protectionHoldsUntilTheLastOverlappingSheetCloses() {
        val applied = mutableListOf<Boolean>()
        val security = CountingScreenSecurity { applied += it }

        security.acquire()
        security.acquire()
        security.release()
        assertEquals(listOf(true), applied, "one sheet still open")

        security.release()
        assertEquals(listOf(true, false), applied)
        assertFalse(security.isSecure)

        security.release()
        assertEquals(listOf(true, false), applied, "an extra release changes nothing")
    }
}
