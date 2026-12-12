package com.pynapli.app.media

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** SEC-3 finding 48: when the image caches are emptied. */
class ImageCacheSessionGuardTest {
    @Test
    fun aColdStartOnTheSameAccountKeepsTheCache() {
        val guard = ImageCacheSessionGuard()
        assertFalse(guard.onSession(isChecking = true, userId = null))
        assertFalse(guard.onSession(isChecking = false, userId = "a"))
    }

    @Test
    fun signOutAndAccountDeletionClearTheCache() {
        val guard = ImageCacheSessionGuard()
        assertFalse(guard.onSession(isChecking = false, userId = "a"))
        assertTrue(guard.onSession(isChecking = false, userId = null))
        // Still signed out: nothing more to clear.
        assertFalse(guard.onSession(isChecking = false, userId = null))
    }

    @Test
    fun switchingAccountsClearsTheCache() {
        val guard = ImageCacheSessionGuard()
        guard.onSession(isChecking = false, userId = "a")
        assertTrue(guard.onSession(isChecking = false, userId = "b"))
    }

    @Test
    fun aColdStartWithNoSessionClearsWhatAPreviousRunLeft() {
        val guard = ImageCacheSessionGuard()
        assertFalse(guard.onSession(isChecking = true, userId = null))
        assertTrue(guard.onSession(isChecking = false, userId = null))
    }
}
