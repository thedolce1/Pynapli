package com.pynapli.shared.network.dto

import kotlinx.serialization.Serializable

object SwipeAction {
    const val LIKE = "like"
    const val PASS = "pass"
    const val PINEAPPLE_LIKE = "pineapple_like"
}

/**
 * The optional note a Pineapple Like can carry (`SwipeActionRequestDto.noteText`). Intro Notes were
 * a separate product until 2026-11-17; they are now this note. Trimmed; blank means no note.
 */
object PineappleLikeNote {
    const val MAX_LENGTH = 140

    /** The note as the server stores it: trimmed, or null when there is nothing to send. */
    fun normalize(text: String?): String? = text?.trim()?.takeIf { it.isNotEmpty() }
}

// FILTERS_SPEC L356-365: dealbreaker-eligible filter keys for the Swipe deck.
// A filter key in SwipeDeckRequestDto.dealbreakers marks that filter as a hard
// gate. Non-dealbreaker filters stay "soft" and may be relaxed by the server
// when the recommendation pool runs low (FILTERS_SPEC L373, L403-409).
object SwipeDealbreakerKey {
    const val AGE = "age"
    const val DISTANCE = "distance"
    const val VERIFIED = "verified"
    const val DISCOVERY_STYLES = "discoveryStyles"
    const val INTENTS = "intents"
    const val LINKED_ONLY = "linkedOnly"

    // Swinger dealbreakers: keep the swap / room / experience group of the lifestyle filter, or
    // the boundary filter, through deck relaxation.
    const val SWAP = "swap"
    const val ROOM = "room"
    const val EXPERIENCE = "experience"
    const val BOUNDARIES = "boundaries"

    val ALL: Set<String> =
        setOf(AGE, DISTANCE, VERIFIED, DISCOVERY_STYLES, INTENTS, LINKED_ONLY, SWAP, ROOM, EXPERIENCE, BOUNDARIES)
}

@Serializable
data class SwipeDeckRequestDto(
    val radiusMeters: Int = 25_000,
    val limit: Int = 30,
    val cursor: String? = null,
    val minimumAge: Int? = null,
    val maximumAge: Int? = null,
    val relationshipContexts: List<String> = emptyList(),
    val linkedOnly: Boolean? = null,
    val verifiedOnly: Boolean = false,
    val facePhotoVerifiedOnly: Boolean = false,
    val ageVerifiedOnly: Boolean = false,
    val discoveryStyles: List<String> = emptyList(),
    val intents: List<String> = emptyList(),
    val lifestyleTags: List<String> = emptyList(),
    // Boundary items (DiscoveryTagTaxonomies.boundaryItems): hide profiles that said "not for me".
    val boundaryItems: List<String> = emptyList(),
    val logisticsTags: List<String> = emptyList(),
    val genders: List<String> = emptyList(),
    val orientations: List<String> = emptyList(),
    val withPhotosOnly: Boolean = false,
    val hasPrivateAlbumOnly: Boolean = false,
    val dealbreakers: Set<String> = emptySet(),
    // FILTERS_SPEC L344-352 "Verified preferred (ranking weight)" — soft signal that
    // boosts verified targets in the deck ranking without filtering out unverified ones.
    // Distinct from verifiedOnly (hard filter).
    val verifiedPreferred: Boolean = false,
    // "Verified couples only": only people whose couple-verified badge shows for this viewer (both
    // linked partners selfie-verified, partner visible). Independent of linkedOnly. Always hard: a thin
    // deck never relaxes it, with or without the "verified" dealbreaker. Old clients omit it.
    val verifiedCouplesOnly: Boolean = false,
    // Partner filters (same meaning as GridQueryRequestDto's). Always hard: a thin deck never relaxes
    // them, like verifiedCouplesOnly. Psync applies them from both session partners' views.
    val partnerGenders: List<String> = emptyList(),
    val partnerMinimumAge: Int? = null,
    val partnerMaximumAge: Int? = null,
    val partnerOrientations: List<String> = emptyList(),
    val partnerVerifiedOnly: Boolean = false,
    val excludeSingleMen: Boolean = false,
    // G3-C "Browse a city": the sealed token from POST /v1/location/browse; the deck is dealt from that
    // destination for this viewer only (same meaning as GridQueryRequestDto.browseToken).
    val browseToken: String? = null,
    // S2-4a mutual match: false (default, "Matches you") deals only people who are one of the kinds the
    // viewer is looking for AND who are looking for someone like the viewer; true ("Everyone") drops
    // that rule. "Who can like me" applies either way. Older clients omit it: Matches you.
    val showEveryone: Boolean = false,
)

@Serializable
data class SwipeCardDto(
    val userId: String,
    val displayName: String,
    val displayAge: Int? = null,
    val distanceLabel: String? = null,
    val distanceMeters: Int? = null,
    val photoUrl: String? = null,
    val photoUrls: List<String> = emptyList(),
    // G2-2: stable cache keys for [photoUrls], index for index ("<assetId>:v1-card-1080" for the
    // server-made card rendition (S2-5b), "<assetId>:orig" for the original; older servers send only
    // the latter): a client caches by these, so a re-signed URL for the same bytes is a cache hit. The
    // URL still guards access.
    val photoCacheKeys: List<String> = emptyList(),
    // The key the first photo's small Grid thumbnail is cached under, to paint while the original
    // loads. Null when no thumbnail exists.
    val photoThumbnailCacheKey: String? = null,
    val linkedPartner: LinkedPartnerMiniDto? = null,
    val rankToken: String,
    val online: Boolean = false,
    val shortBio: String? = null,
    // Legacy display tags (experience, lifestyle and logistics, first three). No client ever read them;
    // since S2-4b the server sends none and the structured tag fields below carry what the card needs.
    val tags: List<String> = emptyList(),
    val verified: Boolean = false,
    // Both this person and their visible linked partner are photo-verified (mirrors the Grid).
    val coupleVerified: Boolean = false,
    // SWIPE_IMPLEMENTATION_SPEC L348: target has an active travel mode row, so
    // they're virtually in the viewer's area rather than physically there.
    val visiting: Boolean = false,
    // S2-2 reach honesty: a hint that liking this person needs Select for this viewer (Free or Social,
    // beyond their contact reach, no tie the viewer can already see). Not exactly the like rule: it
    // ignores "they liked, viewed or flirted with me" (that is the paid Likes You), so the server may
    // still accept a like on such a card. The app sends the like anyway (founder decision 2026-12-02,
    // "try it, match if mutual") and upsells only on a refusal. Pass is always free. False from an
    // older server.
    val beyondReach: Boolean = false,
    // S2-3: the deck ran thin, so the server relaxed the viewer's soft filters one step at a time and
    // this person is outside at least one of them (age widened, looking-for, lifestyle, verified, Who
    // or distance; dealbreakers never relax). The app shows a small "Outside your filters" tag. False
    // from an older server.
    val outsideYourFilters: Boolean = false,
    // S2-3b (Tinder's Super Like model): this person sent the viewer a live Pineapple Like. The sender
    // chose to be seen, so the card says so openly (a Pineapple badge) and the server deals it at the
    // front of the deck. Never set for an ordinary like, which stays invisible in Swipe. False from an
    // older server.
    val pineappleLike: Boolean = false,
    // S2-3b: the note sent with that Pineapple Like (140 characters max), shown on the card. Null
    // without a note, and whenever [pineappleLike] is false.
    val pineappleNote: String? = null,
    // S2-4b identity: the person's own gender key (one of ProfileTaxonomies.genderKeys; null when unset
    // or legacy), public on their profile peek too. The card shows it as a short mark beside the age.
    val gender: String? = null,
    // S2-4b: the Grid's server-computed Fresh rule (GridCardDto.fresh, plan G4): the card's "New" marker.
    val fresh: Boolean = false,
    // S2-4b: a live Playing Tonight session, exactly the Grid tile's moon badge for this viewer
    // (GridCardDto.tonightActive, incl. the T2 verified-only gate). On a Psync card, only when both
    // partners would see it.
    val tonightActive: Boolean = false,
    // S2-4b: an announced planned trip into the viewer's own area (the Grid's "Visiting soon" rule),
    // yyyy-MM-dd. Null without one. Active travel stays [visiting].
    val visitingFrom: String? = null,
    val visitingUntil: String? = null,
    // S2-4b "In common": the tags the profile peek shows this viewer (lifestyle, experience, logistics,
    // intents; never boundaries), for the client's in-common chips (shared InCommonTags). On a Psync card
    // (P-4) the target's own peek tags, read at each deck read. Empty from an older server.
    val lifestyleTags: List<String> = emptyList(),
    val experienceLevel: String? = null,
    val logisticsTags: List<String> = emptyList(),
    val intents: List<String> = emptyList(),
)

@Serializable
data class SwipeDeckResponseDto(
    val deckSessionId: String = "",
    val generatedAt: String? = null,
    val items: List<SwipeCardDto>,
    val nextCursor: String? = null,
    // False on Free: the Linked / Age chips show as locked. Defaults open so a response
    // without it never locks a paid user out.
    val advancedFiltersAllowed: Boolean = true,
    val advancedFiltersApplied: Boolean = false,
    // S2-2: how far this viewer may like without a tie (Free and Social: max(100 km, their home sparse
    // radius), 100 km in Travel mode), the Grid's `contactReachMeters` value. Null on Select, on a Psync
    // deck, and from an older server. Only the viewer's own reach, nothing about the people dealt.
    val contactReachMeters: Int? = null,
    // S2-4a: true only on an empty first page of a "Matches you" deck when "Everyone" would deal someone
    // ("Nobody here is looking for someone like you yet" + "Show everyone"). Says nothing about who.
    val everyoneWouldShowMore: Boolean = false,
    // S2-6a, the Free like cap (50 per 12 hours from the first like): likes left in the window, so the app
    // knows it is at 0 (never shown as a number). Null on Social and Select (unlimited), on a Psync deck,
    // and from an older server. No reset time is ever sent (founder rule 2026-12-04).
    val likesRemaining: Int? = null,
)

@Serializable
data class SwipeActionRequestDto(
    val actionId: String = "",
    val deckSessionId: String = "",
    val cardToken: String = "",
    val targetUserId: String,
    val action: String,
    // Only on a Pineapple Like: an optional note of up to PineappleLikeNote.MAX_LENGTH characters.
    val noteText: String? = null,
    // G3-C: the browse token of the deck this card was dealt from, so a pass on a destination card is
    // checked against the destination. Likes toward people there still need Select (server rule).
    val browseToken: String? = null,
)

@Serializable
data class MatchDto(
    val matchId: String,
    val matchedUserId: String,
    val matchedDisplayName: String? = null,
    val matchedPhotoUrl: String? = null,
    val createdAt: String,
    // P-8: the match is half of a Psync together match whose ONE group (the couple and the target) the
    // viewer is in: open this conversation by id instead of the 1:1. Null for any other match and from
    // older servers.
    val conversationId: String? = null,
)

@Serializable
data class SwipeActionResponseDto(
    val recorded: Boolean,
    val match: MatchDto? = null,
    // S2-6a: likes left after this action, as on SwipeDeckResponseDto (null: unlimited / older server).
    val likesRemaining: Int? = null,
    // P-3b: the second match of a Psync couple answered as a couple: the other partner of a "liked you
    // together" card answered with `pairSessionId`, or the other partner a together-open member matched
    // too by liking one partner. [match] is the first. Null from older servers and for any single match.
    val pairMatch: MatchDto? = null,
)

/** Like back someone who liked you, from Activity, without needing them in your Swipe deck. */
@Serializable
data class LikeBackRequestDto(
    val targetUserId: String,
    // P-3b: answering a "liked you together" card (ActivityEventDto.pairSessionId): one call answers both
    // partners of that Psync session, charged as one like. Null: an individual like-back.
    val pairSessionId: String? = null,
)

@Serializable
data class SwipeRewindResponseDto(
    val rewound: Boolean,
    val deckSessionId: String = "",
    val card: SwipeCardDto? = null,
    // Why nothing came back (rewound = false): NOTHING_TO_REWIND when the viewer's most recent
    // decision can't be rewound (already rewound, over 24 hours old, delivered from Psync, matched,
    // reported, unmatched, or the person is no longer available). Null from older servers.
    val code: String? = null,
    // RT-4 (R7): for a rewound Pineapple Like, whether its unit came back. False when it carried a note
    // (delivered when recorded, never refunded). Null for any other action and from older servers.
    val pineappleRefunded: Boolean? = null,
)

/** Unmatch (S2-1): end the match with [targetUserId]. Silent for the other person; idempotent. */
@Serializable
data class UnmatchRequestDto(
    val targetUserId: String,
    // P-8: the open conversation the Unmatch came from. In a Psync couple group the caller is in, the target
    // unmatches BOTH partners at once (a partner unmatches the target only, as without it). Ignored for any
    // other conversation. Null from older clients: per pair, as before.
    val conversationId: String? = null,
)

@Serializable
data class UnmatchResponseDto(
    // True when the pair is unmatched after this call (including a repeat of an earlier unmatch).
    val unmatched: Boolean,
)

// FILTERS_SPEC L463-477: Saved filter presets, Swipe equivalent of `SavedGridFilter*`.
// Payload is the verbatim `SwipeDeckRequestDto` minus request-time fields (cursor)
// so the preset re-applies as a single fresh-deck request.
@Serializable
data class SavedSwipeFilterDto(
    val id: String,
    val name: String,
    val payload: SwipeDeckRequestDto,
    val createdAt: String,
    val updatedAt: String,
)

@Serializable
data class SavedSwipeFiltersListDto(
    val items: List<SavedSwipeFilterDto>,
)

@Serializable
data class CreateSavedSwipeFilterRequestDto(
    val name: String,
    val payload: SwipeDeckRequestDto,
)
