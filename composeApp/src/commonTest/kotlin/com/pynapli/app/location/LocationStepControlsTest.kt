package com.pynapli.app.location

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** LOC-1: the sign-up Location step's controls. Location is required: there is never a skip. */
class LocationStepControlsTest {
    private val plainDenial =
        LocationUiState(errorMessage = "Location permission is required to load nearby profiles.", permissionDenied = true)
    private val blockedForGood = plainDenial.copy(blockedReason = LocationBlockedReason.PermissionBlocked)
    private val servicesOff =
        LocationUiState(errorMessage = "Location services are turned off on this device.", blockedReason = LocationBlockedReason.ServicesOff)
    private val noFix = LocationUiState(errorMessage = LOCATION_UNAVAILABLE_MESSAGE)

    private fun phone(state: LocationUiState) = locationStepControls(state, hasOpener = true, hasHint = false)

    private fun browser(state: LocationUiState) = locationStepControls(state, hasOpener = false, hasHint = true)

    private fun desktop(state: LocationUiState) = locationStepControls(state, hasOpener = false, hasHint = false)

    @Test
    fun theFirstAskIsJustShare() {
        val controls = phone(LocationUiState())
        assertTrue(controls.showShare)
        assertEquals(SHARE_LOCATION_LABEL, controls.shareLabel)
        assertFalse(controls.showOpenSettings)
        assertFalse(controls.showHint)
    }

    @Test
    fun aPlainDenialOffersOpenSettingsAndKeepsShare() {
        val controls = phone(plainDenial)
        assertTrue(controls.showShare, "Android can still ask again")
        assertTrue(controls.showOpenSettings)
    }

    @Test
    fun blockedForGoodWithAnOpenerIsSettingsOnly() {
        val controls = phone(blockedForGood)
        assertFalse(controls.showShare, "the button can no longer ask")
        assertTrue(controls.showOpenSettings)
    }

    @Test
    fun blockedForGoodWithoutAnOpenerKeepsShare() {
        // Web: the browser's hint ends with tapping Share again. Desktop: nothing to open, Share stays.
        val web = browser(blockedForGood)
        assertTrue(web.showShare)
        assertTrue(web.showHint)
        assertFalse(web.showOpenSettings)
        val dev = desktop(blockedForGood)
        assertTrue(dev.showShare)
        assertFalse(dev.showHint)
        assertFalse(dev.showOpenSettings)
    }

    @Test
    fun servicesOffOffersTheSwitchAndShare() {
        val controls = phone(servicesOff)
        assertTrue(controls.showShare)
        assertTrue(controls.showOpenSettings)
        assertEquals(LocationBlockedReason.ServicesOff, locationSettingsReason(servicesOff, includePlainDenial = true))
    }

    @Test
    fun noFixSaysWhyAndOffersTryAgain() {
        for (controls in listOf(phone(noFix), browser(noFix), desktop(noFix))) {
            assertTrue(controls.showShare)
            assertEquals(TRY_AGAIN_LOCATION_LABEL, controls.shareLabel)
            assertFalse(controls.showOpenSettings, "location is on: nothing to switch on")
            assertFalse(controls.showHint)
        }
    }

    @Test
    fun aGrantReportedAgainBringsShareBack() {
        // iOS: authorized again while the ask is still unanswered (permissionGrantedAgain).
        val controls = phone(blockedForGood.copy(blockedReason = null, permissionDenied = false))
        assertTrue(controls.showShare)
        assertEquals(TRY_AGAIN_LOCATION_LABEL, controls.shareLabel)
    }
}
