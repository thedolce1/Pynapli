package com.pynapli.app.location

import com.pynapli.app.PynapliAppGraph
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/*
 * The location rules every shell follows (GRID_IMPLEMENTATION_SPEC, Location Strategy). LOC-1
 * (founder 2026-12-08): location is required at sign-up and the OS asks once, as on Tinder and
 * Grindr; from then on it refreshes silently whenever the permission is granted. Nothing about these
 * rules is stored on the device: every input is live. None of them ever prompts: each one needs the
 * OS or browser permission to be granted already.
 */

/**
 * Whether the silent resume refresh ([refreshInBackground]) and the foreground watch may run:
 * - [signedIn]: there is an account to send for.
 * - not [onboardingActive]: the sign-up stepper's Location step asks; the stepper is answered by the
 *   member's Share (or the retry on return, [locationRetryOnReturnAllowed]).
 * - [osPermissionGranted]: the OS or browser permission is already granted, so this never prompts.
 * - [serverHasLocation] is true: the last live Grid answer this session was not `LOCATION_REQUIRED`
 *   ([com.pynapli.app.grid.GridStateHolder.serverHasLocation]), so the refresh only keeps it fresh.
 *   Null (no live answer yet: cached cards, or just signed in) blocks. False is the silent heal's
 *   case ([silentLocationHealAllowed]), not this one.
 *
 * Accepted residual: an existing member who signs in on a device that already granted location gets
 * their location refreshed without a new prompt, as on Grindr.
 */
fun silentLocationRefreshAllowed(
    signedIn: Boolean,
    onboardingActive: Boolean,
    osPermissionGranted: Boolean,
    serverHasLocation: Boolean?,
): Boolean = signedIn && !onboardingActive && osPermissionGranted && serverHasLocation == true

/**
 * LOC-1 silent heal: the server answered `LOCATION_REQUIRED` (no location row for this account: a
 * first fix that failed, a sign-up resumed past the Location step, an account from before location
 * was required) while the permission is already granted and the stepper is not on screen. The shell
 * then takes one fix and sends it with [submitAndRefresh], with no dialog. The Grid's "Use current
 * location" card stays only as the fallback for when the permission is not granted (or the fix
 * failed). This retires the old skipped-member rule: there is no Skip any more, so a granted device
 * sends for whoever is signed in, as on Tinder and Grindr.
 */
fun silentLocationHealAllowed(
    signedIn: Boolean,
    onboardingActive: Boolean,
    osPermissionGranted: Boolean,
    serverHasLocation: Boolean?,
    /**
     * A fix is already running ([LocationUiState.isUpdating]): the member's own tap, the retry, or a
     * heal from another trigger on the same answer. The heal then waits for it, so one answer sends once.
     */
    fixRunning: Boolean = false,
): Boolean = !fixRunning && signedIn && !onboardingActive && osPermissionGranted && serverHasLocation == false

/**
 * LOC-1 retry on return: the member's last ask ended without a location ([LocationUiState.askUnanswered]:
 * a refusal, services off, no fix) and they come back (from Settings, say) with the permission now
 * granted. The shell then asks for a fix again, visibly (the Location step or the Grid card shows
 * progress), which also clears the stale error and blocked reason. Runs in the sign-up stepper too:
 * the Location step is the main case. Without the permission it does nothing: no prompt, no new error.
 */
fun locationRetryOnReturnAllowed(
    signedIn: Boolean,
    osPermissionGranted: Boolean,
    location: LocationUiState,
): Boolean = signedIn && osPermissionGranted && !location.isUpdating && location.askUnanswered

/**
 * LOC-1 services-off banner: a member whose server location is known, with the permission granted,
 * comes back to a device whose location services are off. The Grid then shows a small, dismissible
 * banner that opens the switch, so the Grid does not quietly stop following them.
 */
fun servicesOffNoticeWanted(
    signedIn: Boolean,
    onboardingActive: Boolean,
    osPermissionGranted: Boolean,
    locationServicesOn: Boolean,
    serverHasLocation: Boolean?,
): Boolean = signedIn && !onboardingActive && osPermissionGranted && !locationServicesOn && serverHasLocation == true

private val PynapliAppGraph.signedIn: Boolean
    get() = authStateHolder.state.value.authenticated

private val PynapliAppGraph.onboardingActive: Boolean
    get() =
        onboardingStateHolder
            ?.state
            ?.value
            ?.active == true

/** [silentLocationRefreshAllowed] fed from this graph; the shell supplies only the OS permission. */
fun PynapliAppGraph.silentLocationRefreshAllowed(osPermissionGranted: Boolean): Boolean =
    silentLocationRefreshAllowed(
        signedIn = signedIn,
        onboardingActive = onboardingActive,
        osPermissionGranted = osPermissionGranted,
        serverHasLocation = gridStateHolder.serverHasLocation.value,
    )

/**
 * [silentLocationHealAllowed] fed from this graph; the shell supplies only the OS permission. Not while
 * a fix is already running ([LocationUiState.isUpdating]), so two triggers on the same Grid answer
 * (a cold start and the heal collector) send once.
 */
fun PynapliAppGraph.silentLocationHealAllowed(osPermissionGranted: Boolean): Boolean =
    silentLocationHealAllowed(
        signedIn = signedIn,
        onboardingActive = onboardingActive,
        osPermissionGranted = osPermissionGranted,
        serverHasLocation = gridStateHolder.serverHasLocation.value,
        fixRunning = locationStateHolder.state.value.isUpdating,
    )

/**
 * The account half of [silentLocationHealAllowed], live: true while signed in, out of the stepper and
 * the last live Grid or Swipe answer was `LOCATION_REQUIRED`. A shell collects it so a heal runs the
 * moment that answer arrives (or the stepper ends), not only on the next resume; it checks the OS
 * permission itself, and the fix-running guard through the graph's [silentLocationHealAllowed].
 */
fun PynapliAppGraph.silentLocationHealWanted(): Flow<Boolean> =
    silentLocationHealWanted(
        signedIn = authStateHolder.state.map { it.authenticated },
        onboardingActive = onboardingStateHolder?.state?.map { it.active } ?: flowOf(false),
        serverHasLocation = gridStateHolder.serverHasLocation,
    )

/**
 * [PynapliAppGraph.silentLocationHealWanted] over plain flows (so it is testable without a graph).
 * Distinct, so a heal that failed is not retried in a loop: a second `LOCATION_REQUIRED` answer
 * (a pull-to-refresh, the Swipe deck) changes nothing, and the next try is the retry on return
 * ([locationRetryOnReturnAllowed]) or the member's own tap. Sign-out (null) ends it; the next account
 * heals only after its own live answer.
 */
fun silentLocationHealWanted(
    signedIn: Flow<Boolean>,
    onboardingActive: Flow<Boolean>,
    serverHasLocation: Flow<Boolean?>,
): Flow<Boolean> =
    combine(signedIn, onboardingActive, serverHasLocation) { isSignedIn, inStepper, holdsLocation ->
        silentLocationHealAllowed(
            signedIn = isSignedIn,
            onboardingActive = inStepper,
            osPermissionGranted = true,
            serverHasLocation = holdsLocation,
        )
    }.distinctUntilChanged()

/** [locationRetryOnReturnAllowed] fed from this graph; the shell supplies only the OS permission. */
fun PynapliAppGraph.locationRetryOnReturnAllowed(osPermissionGranted: Boolean): Boolean =
    locationRetryOnReturnAllowed(
        signedIn = signedIn,
        osPermissionGranted = osPermissionGranted,
        location = locationStateHolder.state.value,
    )

/** [servicesOffNoticeWanted] fed from this graph; the shell supplies the permission and the services switch. */
fun PynapliAppGraph.servicesOffNoticeWanted(
    osPermissionGranted: Boolean,
    locationServicesOn: Boolean,
): Boolean =
    servicesOffNoticeWanted(
        signedIn = signedIn,
        onboardingActive = onboardingActive,
        osPermissionGranted = osPermissionGranted,
        locationServicesOn = locationServicesOn,
        serverHasLocation = gridStateHolder.serverHasLocation.value,
    )
