package com.pynapli.shared.network.dto

import kotlinx.serialization.Serializable

/**
 * Playing Tonight session DTOs (PLAYING_TONIGHT_SPEC). A session is a short-lived
 * availability signal — solo (live immediately) or linked-together (both partners
 * must approve). Location is never carried here; the feed/map derive zone + distance
 * server-side, zone-only.
 */
@Serializable
data class ProposeTonightSessionRequestDto(
    val mode: String = "solo", // "solo" | "together"
    val intent: String = "solo", // "solo" | "together" | "social" | "event"
    val hostMode: String = "public_meet_first", // "hosting" | "traveling" | "public_meet_first"
    val note: String? = null, // <= 100 chars
    val durationHours: Int? = null, // defaults to the 2-hour window
    val mapVisible: Boolean = true,
    val photoMediaAssetId: String? = null,
    // Tonight T1: "zone" (About 2 km, the default) | "city" (Just my city). Only ever coarser than the
    // zone; the server refuses anything else.
    val locationPrecision: String = TONIGHT_PRECISION_ZONE,
    // Tonight T2: when the session goes live, an ISO-8601 instant at most 12 hours ahead. Null (or a
    // time within the next minute) = live now. Anything in the past or further ahead is refused
    // (`INVALID_TONIGHT_START_TIME`).
    val startsAt: String? = null,
    // Tonight T2: the member kinds the owner wants to meet ([TonightMemberKinds]); empty = anyone.
    val lookingFor: List<String> = emptyList(),
    // Tonight T2: only photo-verified members see the session. The owner must be photo-verified
    // (`TONIGHT_PHOTO_VERIFICATION_REQUIRED`).
    val verifiedOnly: Boolean = false,
)

/**
 * Tonight T2 member kinds: who a session is "looking for", and who a viewer is. Always derived by the
 * server from the member's own profile and partner link, never sent by a client about itself.
 *
 * - [COUPLE]: someone with an active linked partner (for a session owner: a partner this viewer can
 *   see, or any together session).
 * - Otherwise from `profiles.gender` ([singleKindsFor]): `woman` is [SINGLE_WOMAN], `man` is
 *   [SINGLE_MAN], `non_binary` is [SINGLE_OTHER]. Trans members follow their gender identity AND count
 *   as trans: `trans_woman` is [SINGLE_WOMAN] and [SINGLE_OTHER], `trans_man` is [SINGLE_MAN] and
 *   [SINGLE_OTHER] (the "No single men" founder decision 2026-11-27 already counts a trans man as a
 *   man). A member who has not picked a gender yet (gender is required since S2-4c, but legacy
 *   members may still be on the pick-your-gender gate) has no kind, and so does any unknown key: they
 *   match only sessions looking for anyone.
 */
object TonightMemberKinds {
    const val COUPLE = "couple"
    const val SINGLE_WOMAN = "single_woman"
    const val SINGLE_MAN = "single_man"
    const val SINGLE_OTHER = "single_other"

    val all: List<String> = listOf(COUPLE, SINGLE_WOMAN, SINGLE_MAN, SINGLE_OTHER)

    /** `profiles.gender` key to the single kinds it belongs to. Keys not listed have none. */
    val singleKindsByGender: Map<String, List<String>> =
        mapOf(
            "woman" to listOf(SINGLE_WOMAN),
            "trans_woman" to listOf(SINGLE_WOMAN, SINGLE_OTHER),
            "man" to listOf(SINGLE_MAN),
            "trans_man" to listOf(SINGLE_MAN, SINGLE_OTHER),
            "non_binary" to listOf(SINGLE_OTHER),
        )

    fun singleKindsFor(gender: String?): List<String> = gender?.let { singleKindsByGender[it] }.orEmpty()
}

/** Map placement precision of a Playing Tonight session (Tonight T1). */
const val TONIGHT_PRECISION_ZONE = "zone"
const val TONIGHT_PRECISION_CITY = "city"

@Serializable
data class TonightSessionDto(
    val id: String,
    val mode: String,
    val intent: String,
    val hostMode: String,
    val note: String? = null,
    val photoMediaAssetId: String? = null,
    val mapVisible: Boolean,
    val locationPrecision: String = TONIGHT_PRECISION_ZONE,
    // proposed | scheduled (T2: approved, goes live at startsAt) | active | ended | expired | declined
    val status: String,
    val createdAt: String,
    val startedAt: String? = null,
    val expiresAt: String,
    val participants: List<TonightSessionParticipantDto> = emptyList(),
    // Tonight T2: when it goes (or went) live; the looking-for kinds; verified-only visibility.
    val startsAt: String? = null,
    val lookingFor: List<String> = emptyList(),
    val verifiedOnly: Boolean = false,
    // Tonight T4b: the session's venue check-in. Sent ONLY to the session's own participants (their
    // current session and the check-in routes); never on a feed row, Grid card, profile or push.
    val checkIn: TonightCheckInDto? = null,
)

/**
 * Tonight T4b venue check-in (PLAYING_TONIGHT_SPEC "Venue check-in (T4)"), as the session's own
 * participants see it. Only photo-verified members checked in at the same venue ever see that anyone is
 * there, and only from [visibleFrom]; the check-in is deleted (no history) when it ends.
 */
@Serializable
data class TonightCheckInDto(
    val venueId: String,
    val venueName: String,
    val venueCityName: String? = null,
    // pending_partner (a together session's partner hasn't approved yet) | live
    val status: String,
    // When others checked in at the venue can first see this session (ISO-8601).
    val visibleFrom: String,
    // When it ends at the latest: 6 hours after checking in, or the session's end if sooner (ISO-8601).
    val hardExpiresAt: String,
    // The linked partner's safety check-in view shows "At <venue>" while this is on.
    val shareVenueWithPartner: Boolean = false,
    // True for the partner who still has to approve or decline a pending check-in.
    val needsYourApproval: Boolean = false,
)

/** Tonight T4b delay before others at the venue can see a check-in: about 15 or about 30 minutes. */
object TonightCheckInDelays {
    const val ABOUT_15_MINUTES = "15"
    const val ABOUT_30_MINUTES = "30"

    val all: List<String> = listOf(ABOUT_15_MINUTES, ABOUT_30_MINUTES)
}

/** Body of `POST /v1/me/tonight/check-in`. [delay] is one of [TonightCheckInDelays]; there is no "now". */
@Serializable
data class TonightCheckInRequestDto(
    val venueId: String,
    val delay: String = TonightCheckInDelays.ABOUT_15_MINUTES,
)

/** Body of `PATCH /v1/me/tonight/check-in`. */
@Serializable
data class UpdateTonightCheckInRequestDto(
    val shareVenueWithPartner: Boolean,
)

@Serializable
data class TonightSessionParticipantDto(
    val userId: String,
    val displayName: String? = null,
    val role: String, // owner | partner
    val approvalStatus: String, // approved | pending | declined
)

/**
 * Nullable wrapper for "my current session" — null payload means the caller has no
 * live or pending session.
 */
@Serializable
data class CurrentTonightSessionDto(
    val session: TonightSessionDto? = null,
)

/**
 * Optional Playing Tonight feed filters, matched against the session owner's own profile with the
 * same rules as Grid and Swipe (orientation keys, lifestyle filter tokens, boundary items).
 */
@Serializable
data class TonightFeedFiltersDto(
    val orientations: List<String> = emptyList(),
    val lifestyleTags: List<String> = emptyList(),
    val boundaryItems: List<String> = emptyList(),
)

/**
 * Body of `POST /v1/tonight/feed/query`: the feed with filters. Filters travel in a body, never the
 * query string, so orientation / lifestyle / boundary values stay out of URLs and access logs.
 */
@Serializable
data class TonightFeedQueryRequestDto(
    val radiusMeters: Int = 50_000,
    val intent: String? = null,
    val limit: Int = 100,
    val filters: TonightFeedFiltersDto = TonightFeedFiltersDto(),
    // Tonight T2: false (default, "Matches you") shows only sessions looking for someone like the
    // viewer and, when the viewer's own live or scheduled session is looking for someone, only owners
    // who are. true ("Everyone") drops that match; every other feed rule still applies.
    val showEveryone: Boolean = false,
)

/**
 * Public Playing Tonight feed: live sessions near the viewer that opted into
 * discovery. One row per session, anchored on the session owner with the linked
 * partner surfaced as a mini-avatar (PLAYING_TONIGHT_SPEC: "Session row must still
 * make individual accounts clear"). Location is zone-only — never precise.
 */
@Serializable
data class TonightFeedResponseDto(
    val items: List<TonightFeedItemDto> = emptyList(),
    /**
     * Tonight T1 map: one bubble per ~2 km zone (or per city for "Just my city" sessions), grouped
     * from exactly the [items] above, so a bubble never says more than the list does. Owners who hide
     * their distance are list-only and in no bubble.
     */
    val bubbles: List<TonightMapBubbleDto> = emptyList(),
    // Tonight T2: whether the viewer is photo-verified (may set "verified only" on their own session).
    val viewerPhotoVerified: Boolean = false,
    // Tonight T2: true only when the match ("Matches you") left [items] empty while "Everyone" would
    // list someone, so the client can offer "show everyone" honestly.
    val everyoneWouldShowMore: Boolean = false,
)

/**
 * A Tonight map bubble (T1). [latitude]/[longitude] are the zone CENTRE, or the city point for
 * city-precision sessions; never anything finer. [count] is how many of the feed's sessions it holds
 * (shown even at 1), [thumbnails] up to three of their owners' approved profile photos, and
 * [sessionIds] the feed rows it groups (tapping the bubble lists those rows).
 */
@Serializable
data class TonightMapBubbleDto(
    val bubbleKey: String,
    val latitude: Double,
    val longitude: Double,
    val count: Int,
    val thumbnails: List<TonightBubbleThumbnailDto> = emptyList(),
    val sessionIds: List<String> = emptyList(),
    // City bubbles only: the directory city's name ("Lyon"); null for zones and coarse-cell fallbacks.
    val placeLabel: String? = null,
)

@Serializable
data class TonightBubbleThumbnailDto(
    val url: String,
    val cacheKey: String? = null,
)

@Serializable
data class TonightFeedItemDto(
    val sessionId: String,
    val mode: String,
    val intent: String,
    val hostMode: String,
    val note: String? = null,
    val photoUrl: String? = null,
    val person: TonightFeedPersonDto,
    val linkedPartner: LinkedPartnerMiniDto? = null,
    // T1: the map bubble this row sits in (see [TonightMapBubbleDto]); null when the owner hides
    // distance (list-only).
    val bubbleKey: String? = null,
    // Tonight T2: set only while the session is planned for later tonight (ISO-8601 instant). Such a
    // row is list-only (no bubble, no zoneKey). Null = live now.
    val startsAt: String? = null,
)

@Serializable
data class TonightFeedPersonDto(
    val userId: String,
    val displayName: String,
    val thumbnailUrl: String? = null,
    val online: Boolean = false,
    val distanceLabel: String? = null,
    val distanceMeters: Int? = null,
    val zoneKey: String? = null,
)
