package com.pynapli.shared.network.dto

import kotlinx.serialization.Serializable

/**
 * Safety check-in DTOs (TRUST_AND_SAFETY_SPEC "Safety check-in"). A member shares one night's check-in
 * status with their linked partner and/or up to 3 trusted contacts (by email), and sets an "I'm OK"
 * timer. No location is ever carried here: contacts can see a coarse area (about 2 km) only on their
 * status page, and only when the member turned that on for the night.
 */
@Serializable
data class StartSafetyShareRequestDto(
    // Optional per-night nickname, shown only to the linked partner in the app (1..40, no links).
    // Contacts always see the member's profile display name: no free-text identity, no impersonation.
    val nickname: String? = null,
    // Minutes until the first check-in is due (15..240).
    val checkInMinutes: Int,
    val shareWithPartner: Boolean = false,
    // Confirmed by the member every night; the server keeps no standing list.
    val contacts: List<SafetyContactInputDto> = emptyList(),
    // "Share my area (about 2 km)" for tonight only.
    val shareArea: Boolean = false,
    // One of [SafetyMessageKeys]: what overdue alerts pass on. Never free text.
    val messageKey: String = SafetyMessageKeys.CHECK_ON_ME,
    // IANA zone of the member's device, so times read "22:40 EST" for contacts.
    val timeZone: String? = null,
    val tonightSessionId: String? = null,
)

@Serializable
data class SafetyContactInputDto(
    val email: String,
    // A label only the member sees (e.g. "Sam").
    val nickname: String? = null,
)

/** Body of "I'm OK". Null keeps the same interval as the last check-in. */
@Serializable
data class SafetyCheckInRequestDto(
    val nextCheckInMinutes: Int? = null,
)

@Serializable
data class SafetyShareDto(
    val id: String,
    // The profile display name: what contacts see.
    val displayName: String,
    val nickname: String? = null,
    // ok | due | overdue, computed by the server at read time.
    val status: String,
    val lastCheckInAt: String,
    val checkInDueAt: String,
    // When the alert goes out if they still haven't checked in (due + 10 minutes).
    val alertAt: String,
    // False in the night's last minutes: a missed check-in would no longer raise an alert before the
    // night ends (12 h cap). The app warns the member.
    val alertCovered: Boolean = true,
    val endsAt: String,
    val shareWithPartner: Boolean,
    // False when sharing with a partner was asked for but there is no linked partner any more.
    val partnerIncluded: Boolean = false,
    val shareArea: Boolean = false,
    val messageKey: String,
    val contacts: List<SafetyContactDto> = emptyList(),
)

@Serializable
data class SafetyContactDto(
    val id: String,
    // Nickname, else a masked address ("a•••@example.com").
    val label: String,
    // active | revoked | unsubscribed
    val state: String,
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
)

/** `GET /v1/me/safety`: the viewer's own night (if any) and any night shared with them. */
@Serializable
data class SafetyOverviewDto(
    val share: SafetyShareDto? = null,
    // False while no email provider is configured: the client offers partner sharing only.
    val contactsAvailable: Boolean = false,
    // Two reports from contacts in 30 days: email contacts are off for this member; partner sharing works.
    val contactsSuspended: Boolean = false,
    // Email contacts need a photo-verified profile (impersonation guard); partner sharing doesn't.
    val photoVerified: Boolean = false,
    val watching: List<WatchedSafetyShareDto> = emptyList(),
)

object SafetyMessageKeys {
    const val CHECK_ON_ME = "check_on_me"
    const val CALL_ME = "call_me"
    const val CALL_ME_THEN_HELP = "call_me_then_help"
}

object SafetyShareStatus {
    const val OK = "ok"
    const val DUE = "due"
    const val OVERDUE = "overdue"
}
