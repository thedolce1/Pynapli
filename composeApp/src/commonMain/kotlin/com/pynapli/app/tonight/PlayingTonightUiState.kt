package com.pynapli.app.tonight

import androidx.compose.runtime.Immutable
import com.pynapli.app.grid.Boundary
import com.pynapli.app.grid.LifestyleTag
import com.pynapli.shared.network.dto.TonightFeedFiltersDto
import com.pynapli.shared.network.dto.TonightMemberKinds

/**
 * Availability intent for a Playing Tonight session. Server tokens are the canonical wire
 * values (PLAYING_TONIGHT_SPEC / TonightDtos). `null` filter means "All".
 */
enum class TonightIntent(
    val serverValue: String,
) {
    Solo("solo"),
    Together("together"),
    Social("social"),
    Event("event"),
    ;

    companion object {
        fun fromServer(value: String?): TonightIntent? = entries.firstOrNull { it.serverValue.equals(value, ignoreCase = true) }
    }
}

/** User-facing name for an intent (the map's filter pills, session rows, and the start sheet). */
internal val TonightIntent.label: String
    get() =
        when (this) {
            TonightIntent.Solo -> "Solo"
            TonightIntent.Together -> "Together"
            TonightIntent.Social -> "Social"
            TonightIntent.Event -> "Events"
        }

/**
 * One Playing Tonight feed row, mapped from [com.pynapli.shared.network.dto.TonightFeedItemDto].
 * Anchored on an individual (never a couple card); the linked partner is a mini-avatar only.
 * Location is intentionally coarse: only [zoneKey] (a ~2 km zone, null when the person hides
 * their distance) is carried — never precise coordinates. The map jitters dots deterministically within their zone from [sessionId].
 */
@Immutable
data class TonightFeedItemUi(
    val sessionId: String,
    val userId: String,
    val displayName: String,
    val thumbnailUrl: String?,
    val online: Boolean,
    val intent: TonightIntent?,
    val intentRaw: String,
    val hostMode: String,
    val note: String?,
    val photoUrl: String?,
    val distanceLabel: String?,
    val distanceMeters: Int?,
    val zoneKey: String?,
    val linkedPartner: TonightLinkedPartnerUi?,
    // T1: the map bubble listing this row; null when the person hides distance (list-only).
    val bubbleKey: String? = null,
    // T2: set while the session is planned for later tonight (ISO instant): a list-only "Later" row.
    val startsAt: String? = null,
) {
    val isLater: Boolean get() = startsAt != null
}

/**
 * Tonight T2 "Looking for" choices, the server's member kinds
 * ([com.pynapli.shared.network.dto.TonightMemberKinds]). None selected = anyone.
 */
enum class TonightLookingFor(
    val serverValue: String,
    val label: String,
) {
    Couples(TonightMemberKinds.COUPLE, "Couples"),
    SingleWomen(TonightMemberKinds.SINGLE_WOMAN, "Single women"),
    SingleMen(TonightMemberKinds.SINGLE_MAN, "Single men"),
    TransNonBinary(TonightMemberKinds.SINGLE_OTHER, "Trans & non-binary"),
    ;

    companion object {
        fun fromServer(value: String): TonightLookingFor? = entries.firstOrNull { it.serverValue == value }
    }
}

@Immutable
data class TonightLinkedPartnerUi(
    val userId: String,
    val displayName: String?,
    val thumbnailUrl: String?,
    val online: Boolean,
    // The partner's own declared age and gender key, sent only when the Grid would show this partner
    // (an active linked partner the owner shows publicly); drawn as the Grid's "34 · W" mark.
    val age: Int? = null,
    val gender: String? = null,
)

/**
 * The viewer's own live/pending session, mapped from [com.pynapli.shared.network.dto.TonightSessionDto].
 * Drives the top floater (live banner + End action). `expiresAt` is the raw ISO instant; the
 * screen formats a "expires in …" hint from it.
 */
@Immutable
data class TonightSessionUi(
    val id: String,
    val mode: String,
    val intent: TonightIntent?,
    val intentRaw: String,
    val hostMode: String,
    val status: String,
    val expiresAt: String,
    val participants: List<TonightParticipantUi> = emptyList(),
    // T1: "zone" (About 2 km) or "city" (Just my city).
    val locationPrecision: String = "zone",
    // T2: when it goes live (ISO instant), who it is looking for, and verified-only visibility.
    val startsAt: String? = null,
    val lookingFor: List<String> = emptyList(),
    val verifiedOnly: Boolean = false,
    // T4b/T4c: the session's venue check-in, sent only to its own participants. Its venue name is
    // shown only inside the Tonight sheets, never on the floater, a notice or an error chip.
    val checkIn: TonightCheckInUi? = null,
) {
    /**
     * Live now (`active`). The server also refuses a paused session; the session DTO carries no pause
     * flag, so a paused session still shows the check-in row and the server answers
     * `TONIGHT_CHECK_IN_NO_LIVE_SESSION`.
     */
    val isLive: Boolean get() = status == "active"

    /** True while a linked-together session is waiting for the other partner to approve. */
    val isProposed: Boolean get() = status == "proposed"

    /** T2: approved and planned for later tonight; goes live at [startsAt]. */
    val isScheduled: Boolean get() = status == "scheduled"

    /** True when [viewerUserId] is the pending partner who must approve/decline this session. */
    fun pendingApprovalFor(viewerUserId: String?): Boolean =
        viewerUserId != null &&
            isProposed &&
            participants.any { it.userId == viewerUserId && it.approvalStatus == "pending" }

    fun ownerDisplayName(): String? = participants.firstOrNull { it.role == "owner" }?.displayName
}

/**
 * Tonight T4c: the viewer's own venue check-in, mapped from
 * [com.pynapli.shared.network.dto.TonightCheckInDto]. Times are raw ISO instants.
 */
@Immutable
data class TonightCheckInUi(
    val venueId: String,
    val venueName: String,
    val venueCityName: String?,
    // pending_partner | live
    val status: String,
    val visibleFrom: String,
    val hardExpiresAt: String,
    val shareVenueWithPartner: Boolean = false,
    val needsYourApproval: Boolean = false,
) {
    val isPendingPartner: Boolean get() = status == "pending_partner"
}

/** Tonight T4c: one venue in the picker, mapped from [com.pynapli.shared.network.dto.TonightVenueDto]. */
@Immutable
data class TonightVenueUi(
    val venueId: String,
    val name: String,
    val kind: String,
    val cityName: String?,
    val distanceLabel: String?,
    val distanceBucketMeters: Int?,
    // "3+", "10+", "25+" or null (below 3, or the viewer isn't verified).
    val crowd: String?,
)

/** The nearby venue list and the licence line that must be shown with it. */
@Immutable
data class TonightVenueListUi(
    val items: List<TonightVenueUi>,
    val attribution: String,
)

/** A city suggestion for "Suggest a venue" (a `/v1/places/search` id; no coordinates are kept). */
@Immutable
data class TonightPlaceOptionUi(
    val placeId: String,
    val primaryText: String,
    val secondaryText: String?,
)

/**
 * Tonight T4c venue check-in state: the picker list, the "Here now" roster, the suggest form's city
 * search, and the sheet-local messages. Nothing here is shown outside the venue sheets.
 */
@Immutable
data class TonightVenueState(
    val venues: List<TonightVenueUi> = emptyList(),
    val attribution: String? = null,
    val venuesLoading: Boolean = false,
    val venuesLoaded: Boolean = false,
    // Shown inside the picker or confirm sheet only (may name nothing about a venue).
    val message: String? = null,
    // The last check-in or approval was refused because the viewer isn't photo-verified.
    val verificationRequired: Boolean = false,
    val isSubmitting: Boolean = false,
    val roster: List<TonightFeedItemUi> = emptyList(),
    val rosterLoading: Boolean = false,
    val rosterLoaded: Boolean = false,
    val rosterMessage: String? = null,
    val placeOptions: List<TonightPlaceOptionUi> = emptyList(),
    val placeAttribution: String? = null,
    val placeSearching: Boolean = false,
    // The venue ids the viewer reported closed this time the picker was open.
    val reportedClosed: Set<String> = emptySet(),
)

@Immutable
data class TonightParticipantUi(
    val userId: String,
    val displayName: String?,
    val role: String,
    val approvalStatus: String,
)

/**
 * A photo the viewer can attach to a new session. Sourced from the viewer's already-approved
 * profile album (PLAYING_TONIGHT_SPEC "optional moderated session photo"): reusing approved photos
 * means the session photo is visible immediately, vs a fresh upload that moderation would hold past
 * the short session window.
 */
@Immutable
data class TonightPhotoOptionUi(
    val assetId: String,
    val thumbnailUrl: String?,
)

/**
 * Playing Tonight feed filters: the session owner's own orientation, swap/room/experience and
 * boundaries, matched by the server exactly as on Grid and Swipe.
 */
@Immutable
data class TonightFeedFilters(
    val orientations: Set<String> = emptySet(),
    val lifestyleTags: Set<LifestyleTag> = emptySet(),
    val boundaryItems: Set<Boundary> = emptySet(),
) {
    val activeCount: Int
        get() = listOf(orientations, lifestyleTags, boundaryItems).count { it.isNotEmpty() }

    fun withLifestyleAccess(allowed: Boolean): TonightFeedFilters = if (allowed) this else copy(lifestyleTags = emptySet())

    fun toDto(): TonightFeedFiltersDto =
        TonightFeedFiltersDto(
            orientations = orientations.sorted(),
            lifestyleTags = lifestyleTags.map { it.serverValue }.sorted(),
            boundaryItems = boundaryItems.map { it.serverValue }.sorted(),
        )
}

@Immutable
data class PlayingTonightUiState(
    val isLoading: Boolean = false,
    val isMutating: Boolean = false,
    val feedItems: List<TonightFeedItemUi> = emptyList(),
    val currentSession: TonightSessionUi? = null,
    val intentFilter: TonightIntent? = null,
    val feedFilters: TonightFeedFilters = TonightFeedFilters(),
    val photoOptions: List<TonightPhotoOptionUi> = emptyList(),
    val errorMessage: String? = null,
    // A passing, non-error line ("Your partner can't join tonight.").
    val notice: String? = null,
    // A check-in notification asked for the safety sheet (opened once, then consumed).
    val safetySheetRequested: Boolean = false,
    // T1 map: bubbles grouped by the server from exactly [feedItems], the list/map toggle, and the
    // bubble(s) the member tapped (the list then shows only their sessions).
    val bubbles: List<TonightBubbleUi> = emptyList(),
    val viewMode: TonightViewMode = TonightViewMode.Map,
    val selectedBubbleKeys: Set<String> = emptySet(),
    // T2: "Matches you" (false, the default) or "Everyone"; whether the viewer is photo-verified (the
    // start sheet's "verified only" switch); and whether "Everyone" would list someone when the match
    // left the feed empty (the honest empty state).
    val showEveryone: Boolean = false,
    val viewerPhotoVerified: Boolean = false,
    val everyoneWouldShowMore: Boolean = false,
    // T4c: venue check-in (picker, roster, suggest).
    val venue: TonightVenueState = TonightVenueState(),
) {
    /** The rows the feed list shows: every row, or only the tapped bubble's. */
    val listedItems: List<TonightFeedItemUi>
        get() = if (selectedBubbleKeys.isEmpty()) feedItems else feedItems.filter { it.bubbleKey in selectedBubbleKeys }

    /** A label for the tapped bubble(s): the city's name for a lone city bubble, else null. */
    val selectedPlaceLabel: String?
        get() = selectedBubbleKeys.singleOrNull()?.let { key -> bubbles.firstOrNull { it.key == key }?.placeLabel }
}

/** One feed fetch: the rows and the map bubbles grouped from them. */
@Immutable
data class TonightFeedPageUi(
    val items: List<TonightFeedItemUi>,
    val bubbles: List<TonightBubbleUi> = emptyList(),
    // T2: see [PlayingTonightUiState.viewerPhotoVerified] / [PlayingTonightUiState.everyoneWouldShowMore].
    val viewerPhotoVerified: Boolean = false,
    val everyoneWouldShowMore: Boolean = false,
)
