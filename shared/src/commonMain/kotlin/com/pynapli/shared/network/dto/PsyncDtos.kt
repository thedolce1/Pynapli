package com.pynapli.shared.network.dto

import kotlinx.serialization.Serializable

// PSYNC_SPEC: Psync synchronized-swipe session DTOs (setup, shared deck, private swipes, recap, deltas;
// every route: API_CONTRACT_SPEC "Psync").
// Filters are the Swipe SwipeDeckRequestDto so the Psync deck reuses Swipe filtering;
// request-time fields (cursor) are stripped server-side before persistence.

@Serializable
data class CreatePsyncSessionRequestDto(
    val filters: SwipeDeckRequestDto = SwipeDeckRequestDto(),
    val deckSize: Int = 25,
)

@Serializable
data class SuggestPsyncFiltersRequestDto(
    val filters: SwipeDeckRequestDto,
    // A different deck size to propose with the filters (P-2 M3); null keeps the current one.
    val deckSize: Int? = null,
)

@Serializable
data class PsyncParticipantDto(
    val userId: String,
    val displayName: String? = null,
    val role: String, // 'initiator' | 'partner'
    val consentStatus: String, // 'pending' | 'accepted' | 'denied'
    val approved: Boolean,
    // Tapped Start once both approved. The deck is dealt when every participant has.
    val started: Boolean = false,
)

@Serializable
data class PsyncSessionDto(
    val id: String,
    val partnerLinkId: String,
    val initiatorUserId: String,
    val status: String, // invited | configuring | ready | active | paused | completed | expired | cancelled
    val filters: SwipeDeckRequestDto,
    val deckSize: Int,
    val createdAt: String,
    val startedAt: String? = null,
    val expiresAt: String,
    val participants: List<PsyncParticipantDto>,
    // Where the deck is dealt: the initiator's Travel mode destination ("Las Vegas, Nevada"), or
    // null for around the initiator's home location.
    val locationLabel: String? = null,
    // P-2 M3: both tapped Start and nobody matched this setup. The session is back to 'ready' with
    // both Start taps cleared; the couple can change the filters or deck size, or try again.
    val deckEmpty: Boolean = false,
    // P-2: the largest deck the couple's plan allows (plans are 2-for-1, so the initiator's plan is the
    // couple's), sent before the deal so the setup only offers sizes the server will take. Null when the
    // server doesn't say (started or ended sessions, no billing): offer every size; the server still checks.
    val maxDeckSize: Int? = null,
    // P-4: the farthest radius the couple's plan reaches (the initiator's plan: Free and Social their contact
    // reach, Select the largest step), sent before the deal so "Widen distance" only proposes a radius the
    // server will take. Null when the server doesn't say. Only the plan's reach, nothing about anyone.
    val maxRadiusMeters: Int? = null,
)

@Serializable
data class CurrentPsyncSessionDto(
    val session: PsyncSessionDto? = null,
    // P-2: the largest deck the couple's (shared 2-for-1) plan allows, so the setup screen before an
    // invite only offers sizes the server will accept. Null when not known: offer them all.
    val maxDeckSize: Int? = null,
)

// PS-2: shared bounded deck + private per-partner swipes.
// The deck is shared (same cards/order for both partners); viewerAction reflects ONLY
// the calling partner's own recorded action — a partner's swipes are never exposed.

@Serializable
data class PsyncDeckResponseDto(
    val sessionId: String,
    val deckSize: Int,
    val cards: List<PsyncDeckCardDto>,
)

@Serializable
data class PsyncDeckCardDto(
    val card: SwipeCardDto,
    val cardToken: String,
    // The CALLING viewer's own recorded action for this card, or null if not yet acted.
    // Never the partner's action.
    val viewerAction: String? = null,
    // P-3: the viewer liked this card AND their partner liked it too ("You both liked"). Viewer-scoped:
    // false whenever the viewer passed or hasn't decided, so it never reveals the partner's lone like
    // or a pass.
    val bothLiked: Boolean = false,
)

@Serializable
data class SubmitPsyncActionRequestDto(
    val cardToken: String,
    val action: String, // 'like' | 'pass' | 'pineapple_like'
)

@Serializable
data class PsyncActionResponseDto(
    val recorded: Boolean,
    val actedCount: Int,
    val deckSize: Int,
    // True when this action exhausted the deck for BOTH partners and the session was
    // auto-completed (matches resolved). The client should fetch the recap.
    val sessionCompleted: Boolean = false,
    // P-3: this newly recorded like was the second like on the card (the partner liked it too). Never
    // true for a pass or a like the partner hasn't matched.
    val bothLiked: Boolean = false,
)

// PS-3: match resolution + recap (PSYNC_SPEC "Match Outcomes" / "Session Recap").
// Recap is recap, NOT a score: aggregate counts only. soloMatchCount is always the
// VIEWER's own solo passthrough matches (a partner's solo matches stay private). P-3: new
// sessions make no solo matches (only likes both partners made are delivered), so 'solo'
// appears only for sessions resolved before it.

@Serializable
data class PsyncMatchDto(
    val targetUserId: String,
    val displayName: String? = null,
    val kind: String, // 'together' | 'solo'
    // P-8: the couple's group conversation with this target, when the viewer is a member of it (open it by
    // id instead of a 1:1). Null for older servers, older together matches, or a viewer who left the group.
    val conversationId: String? = null,
)

// PS-4b: realtime session channel + nudge. Convenience deltas only — they tell a partner
// that session state changed (partner started/finished, session activated/completed/paused/
// resumed, or a nudge). They NEVER carry swipe-by-swipe detail. HTTP fetch stays canonical.

@Serializable
data class PsyncRealtimeDeltaDto(
    val sessionId: String,
    // partner_started | session_active | partner_finished | session_completed | session_paused |
    // session_resumed | nudge | session_updated (setup changed before the deck started) |
    // both_liked (P-3: both partners have now liked a card; refetch the deck, whose cards say which)
    val type: String,
    val occurredAt: String,
)

@Serializable
data class PsyncNudgeResponseDto(
    val sent: Boolean,
)

@Serializable
data class PsyncRecapDto(
    val sessionId: String,
    val status: String,
    val profilesReviewed: Int,
    val bothLikedCount: Int,
    val togetherMatchCount: Int,
    val soloMatchCount: Int, // the viewer's own solo passthrough matches (0 for sessions resolved since P-3)
    // The partner's solo passthrough count — present ONLY if the partner opted to share
    // (discovery_settings.share_psync_solo_matches); null means private/not shared.
    val partnerSoloMatchCount: Int? = null,
    val startedAt: String? = null,
    val endedAt: String? = null,
    val filtersSummary: String,
    // Together matches are visible to both partners; listed for the recap/Activity card.
    val togetherMatches: List<PsyncMatchDto> = emptyList(),
)
