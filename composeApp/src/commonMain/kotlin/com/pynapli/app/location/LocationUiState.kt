package com.pynapli.app.location

import androidx.compose.runtime.Immutable
import com.pynapli.shared.network.dto.CurrentLocationDto

@Immutable
data class LocationUiState(
    val isUpdating: Boolean = false,
    val currentLocation: CurrentLocationDto? = null,
    val errorMessage: String? = null,
    /** Set when asking again cannot help and the member has to change a setting first. */
    val blockedReason: LocationBlockedReason? = null,
    /** The OS or browser refused the permission (blocked for good or not), until the next ask. */
    val permissionDenied: Boolean = false,
    /**
     * LOC-1: a member whose server already holds a location has the permission but location services
     * are off on this device; the Grid shows a small, dismissible banner that opens the switch.
     */
    val servicesOffNotice: Boolean = false,
) {
    /**
     * The last ask ended without a location (a refusal, services off, no fix, a failed send): the
     * shells retry it on their own when the member comes back with the permission granted.
     */
    val askUnanswered: Boolean get() = errorMessage != null || blockedReason != null
}

/** Why location cannot be asked for from inside the app right now. */
enum class LocationBlockedReason {
    /** The permission is denied in a way the OS or browser will not prompt for again. */
    PermissionBlocked,

    /** Location services are off for the whole device. */
    ServicesOff,
}
