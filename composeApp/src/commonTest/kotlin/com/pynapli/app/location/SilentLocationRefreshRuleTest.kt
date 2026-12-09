package com.pynapli.app.location

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The silent location rules follow live inputs only; nothing about them is stored on the device. */
class SilentLocationRefreshRuleTest {
    private fun allowed(
        signedIn: Boolean = true,
        onboardingActive: Boolean = false,
        osPermissionGranted: Boolean = true,
        serverHasLocation: Boolean? = true,
    ) = silentLocationRefreshAllowed(signedIn, onboardingActive, osPermissionGranted, serverHasLocation)

    private fun heal(
        signedIn: Boolean = true,
        onboardingActive: Boolean = false,
        osPermissionGranted: Boolean = true,
        serverHasLocation: Boolean? = false,
    ) = silentLocationHealAllowed(signedIn, onboardingActive, osPermissionGranted, serverHasLocation)

    @Test
    fun aSignedInMemberWhoseLocationTheServerHoldsIsKeptFresh() {
        assertTrue(allowed())
    }

    @Test
    fun neverWhileTheSignUpStepperIsOnScreen() {
        // The Location step is answered by the member's own Share (or the retry on return).
        assertFalse(allowed(onboardingActive = true))
    }

    @Test
    fun neverWithoutThePermissionSoItCanNeverPrompt() {
        assertFalse(allowed(osPermissionGranted = false))
    }

    @Test
    fun neverSignedOut() {
        assertFalse(allowed(signedIn = false))
    }

    @Test
    fun theRefreshLeavesAMemberWithoutAServerLocationToTheHeal() {
        assertFalse(allowed(serverHasLocation = false))
        assertTrue(heal(serverHasLocation = false))
    }

    @Test
    fun noLiveGridAnswerYetBlocks() {
        // Cached cards, or just signed in: unknown is not a reason to send.
        assertFalse(allowed(serverHasLocation = null))
        assertFalse(heal(serverHasLocation = null))
    }

    // LOC-1 silent heal: LOCATION_REQUIRED with the permission already granted is answered with one
    // fix and no dialog (location is required now, so there is no skipped member to protect).

    @Test
    fun theHealRunsWhenTheServerHasNoLocationAndThePermissionIsGranted() {
        assertTrue(heal())
    }

    @Test
    fun theHealNeverPromptsNeverRunsSignedOutAndLeavesTheStepperAlone() {
        assertFalse(heal(osPermissionGranted = false))
        assertFalse(heal(signedIn = false))
        assertFalse(heal(onboardingActive = true))
    }

    @Test
    fun noHealWhenTheServerAlreadyHoldsALocation() {
        assertFalse(heal(serverHasLocation = true))
    }

    // LOC-1 retry on return: an unanswered ask is asked again once the permission is granted.

    @Test
    fun anUnansweredAskIsRetriedOnReturnWithThePermissionGranted() {
        val denied = LocationUiState(errorMessage = "Location permission is required to load nearby profiles.", permissionDenied = true)
        val servicesOff = LocationUiState(errorMessage = "Location services are turned off on this device.", blockedReason = LocationBlockedReason.ServicesOff)
        assertTrue(locationRetryOnReturnAllowed(signedIn = true, osPermissionGranted = true, location = denied))
        assertTrue(locationRetryOnReturnAllowed(signedIn = true, osPermissionGranted = true, location = servicesOff))
    }

    @Test
    fun noRetryWithoutThePermissionWhileAFixIsRunningOrWithNothingToAnswer() {
        val denied = LocationUiState(errorMessage = "Location permission is required to load nearby profiles.", permissionDenied = true)
        assertFalse(locationRetryOnReturnAllowed(signedIn = true, osPermissionGranted = false, location = denied))
        assertFalse(locationRetryOnReturnAllowed(signedIn = false, osPermissionGranted = true, location = denied))
        assertFalse(locationRetryOnReturnAllowed(signedIn = true, osPermissionGranted = true, location = LocationUiState(isUpdating = true)))
        assertFalse(locationRetryOnReturnAllowed(signedIn = true, osPermissionGranted = true, location = LocationUiState()))
    }

    // LOC-1 services-off banner.

    @Test
    fun theServicesOffBannerIsForAMemberTheServerLocatesWithTheSwitchOff() {
        fun wanted(
            servicesOn: Boolean = false,
            granted: Boolean = true,
            serverHasLocation: Boolean? = true,
            onboardingActive: Boolean = false,
        ) = servicesOffNoticeWanted(
            signedIn = true,
            onboardingActive = onboardingActive,
            osPermissionGranted = granted,
            locationServicesOn = servicesOn,
            serverHasLocation = serverHasLocation,
        )
        assertTrue(wanted())
        assertFalse(wanted(servicesOn = true))
        assertFalse(wanted(granted = false))
        // No server location: the location-required card already says it, with Open Settings.
        assertFalse(wanted(serverHasLocation = false))
        assertFalse(wanted(serverHasLocation = null))
        assertFalse(wanted(onboardingActive = true))
    }
}
