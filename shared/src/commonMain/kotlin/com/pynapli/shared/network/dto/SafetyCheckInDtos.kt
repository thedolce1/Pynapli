package com.pynapli.shared.network.dto

import kotlinx.serialization.Serializable

/**
 * Safety check-in DTOs (TRUST_AND_SAFETY_SPEC "Safety check-in"). In-app only: a member shares one
 * night's check-in status with their linked partner and sets an "I'm OK" timer. Nothing goes to
 * anyone outside the app. The member's own DTO never carries a location; the partner's view carries
 * only a coarse area line (about 2 km, or the city) and only when the member turned it on.
 */
@Serializable
data class StartSafetyShareRequestDto(
    // Minutes until the first check-in is due (15..240).
    val checkInMinutes: Int,
    // Optional per-night nickname for the partner view (1..40, no links). Ignored without a partner.
    val nickname: String? = null,
    // "Share my area with my partner (about 2 km)" for tonight only. Ignored without a partner.
    val shareArea: Boolean = false,
    val tonightSessionId: String? = null,
)

/** Body of "I'm OK". Null keeps the same interval as the last check-in. */
@Serializable
data class SafetyCheckInRequestDto(
    val nextCheckInMinutes: Int? = null,
)

@Serializable
data class SafetyShareDto(
    val id: String,
    val displayName: String,
    val nickname: String? = null,
    // ok | due | overdue, computed by the server at read time.
    val status: String,
    val lastCheckInAt: String,
    val checkInDueAt: String,
    // When the partner is alerted if they still haven't checked in (due + 10 minutes).
    val alertAt: String,
    // False in the night's last minutes: a missed check-in would no longer alert the partner before
    // the night ends (12 h cap). The app warns the member.
    val alertCovered: Boolean = true,
    val endsAt: String,
    // False for a personal timer (no linked partner): only the member is reminded.
    val partnerIncluded: Boolean = false,
    val shareArea: Boolean = false,
)

/** A linked partner's night, shared with the viewer. */
@Serializable
data class WatchedSafetyShareDto(
    val shareId: String,
    val displayName: String,
    val status: String,
    val lastCheckInAt: String,
    val checkInDueAt: String,
    val endsAt: String,
    // "Within about 2 km of 43.67, -79.41" or "In Toronto"; null unless the member shared it tonight.
    val areaLabel: String? = null,
)

/** `GET /v1/me/safety`: the viewer's own night (if any) and any night their partner shared with them. */
@Serializable
data class SafetyOverviewDto(
    val share: SafetyShareDto? = null,
    // False without a linked partner: a night is then a personal timer that only reminds the member.
    val hasLinkedPartner: Boolean = false,
    val watching: List<WatchedSafetyShareDto> = emptyList(),
)

object SafetyShareStatus {
    const val OK = "ok"
    const val DUE = "due"
    const val OVERDUE = "overdue"
}
