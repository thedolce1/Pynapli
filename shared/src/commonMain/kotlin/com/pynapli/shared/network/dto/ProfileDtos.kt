package com.pynapli.shared.network.dto

import kotlinx.serialization.Serializable

@Serializable
data class MeDto(
    val user: AuthUserDto,
    val profile: ProfileDto,
    val discoverySettings: DiscoverySettingsDto,
)

@Serializable
data class ProfileDto(
    val userId: String,
    val displayName: String? = null,
    val birthdate: String? = null,
    val displayAge: Int? = null,
    val bio: String? = null,
    // User-declared neighborhood / area label (e.g. "Mission"); self-declared, never derived
    // from GPS. Shown in the profile peek meta row. Optional.
    val neighborhood: String? = null,
    // Structured taxonomy keys (ProfileTaxonomies). Gender is one of the five keys, or null for a
    // member who has not picked yet (ProfileTaxonomies.needsGender); there is no gender detail
    // since S2-4c. orientationDetail carries the free-text label only when orientation is
    // "self_describe".
    val gender: String? = null,
    val orientation: String? = null,
    val orientationDetail: String? = null,
    val relationshipContext: String? = null,
    val discoveryStyle: String,
    val lifestyleTags: List<String> = emptyList(),
    // One lifestyle experience level (DiscoveryTagTaxonomies.experienceLevels) or null.
    val experienceLevel: String? = null,
    // "<item>:<stance>" tokens (DiscoveryTagTaxonomies.boundaryTokens).
    val boundaries: List<String> = emptyList(),
    val logisticsTags: List<String> = emptyList(),
    val intents: List<String> = emptyList(),
    val profileCompletenessScore: Int,
    val moderationStatus: String,
    val visibilityStatus: String,
    val ageVerified: Boolean = false,
    // S2-4a "Looking for": the member kinds ([TonightMemberKinds]) this member wants to meet on Swipe;
    // empty = anyone. The member's OWN profile only: never on PublicProfileDto or a card.
    val lookingFor: List<String> = emptyList(),
    // S2-4c gender lock: the member's one in-app gender change (profile editor) is still unused. After
    // it, the server refuses further changes (GENDER_CHANGE_LOCKED) and only support can change it.
    // The member's OWN profile only: never on PublicProfileDto or a card.
    val genderChangeAvailable: Boolean = true,
)

@Serializable
data class PublicProfileDto(
    val userId: String,
    val displayName: String,
    val displayAge: Int? = null,
    val bio: String? = null,
    // User-declared neighborhood / area label shown in the peek meta row (distance · hood · online).
    val neighborhood: String? = null,
    val gender: String? = null,
    val orientation: String? = null,
    val orientationDetail: String? = null,
    val relationshipContext: String? = null,
    val discoveryStyle: String,
    val lifestyleTags: List<String> = emptyList(),
    // One lifestyle experience level (DiscoveryTagTaxonomies.experienceLevels) or null.
    val experienceLevel: String? = null,
    // "<item>:<stance>" tokens (DiscoveryTagTaxonomies.boundaryTokens).
    val boundaries: List<String> = emptyList(),
    val logisticsTags: List<String> = emptyList(),
    val intents: List<String> = emptyList(),
    val distanceLabel: String? = null,
    val distanceMeters: Int? = null,
    val profilePhotoUrl: String? = null,
    val photoUrls: List<String> = emptyList(),
    // G2-2: stable cache keys for [profilePhotoUrl] and, index for index, [photoUrls]
    // ("<assetId>:v1-card-1080" for the card rendition (S2-5b), else "<assetId>:orig"). They name the
    // bytes only; the signed URL still guards access.
    val profilePhotoCacheKey: String? = null,
    val photoCacheKeys: List<String> = emptyList(),
    // The key the first photo's Grid thumbnail is cached under: the pager paints it while the
    // original loads. Null when no thumbnail exists.
    val profilePhotoThumbnailCacheKey: String? = null,
    val verified: Boolean = false,
    // This person and the linked partner in [linkedPartner] are both photo-verified (server-computed;
    // false whenever the partner mini is hidden from this viewer).
    val coupleVerified: Boolean = false,
    // "Met in person" (TRUST_AND_SAFETY_SPEC): several members who met this person confirmed it, counted
    // in a weekly batch. Shown only when the person turned it on. Never a count; not checked by Pynapli.
    val metInPerson: Boolean = false,
    // The same, as a couple with the partner in [linkedPartner] (both turned it on; false whenever the
    // partner mini is hidden from this viewer).
    val metInPersonAsCouple: Boolean = false,
    // Live presence at fetch time, hydrated server-side from PresenceService so the peek
    // shows an accurate online dot from any entry point (Grid/Swipe/Activity/Hub) rather
    // than depending on a card the caller may not have. Convenience snapshot — WebSocket
    // presence deltas remain the live channel for surfaces that subscribe.
    val online: Boolean = false,
    // Coarse last-seen bucket (LastActiveBucket keys), computed server-side; null when the person is
    // incognito or was last active more than a week ago. Never an exact timestamp.
    val lastActive: String? = null,
    // The viewer has starred this person. Private to the viewer.
    val favorite: Boolean = false,
    val privateAlbumAccessStatus: String = "none",
    val linkedPartner: LinkedPartnerMiniDto? = null,
    val allowGridMessages: Boolean,
    // Plan G12: why [allowGridMessages] is false, when the viewer can do something about it. Only
    // "VERIFY_TO_MESSAGE" today (the owner takes Grid messages from photo-verified members only and
    // the viewer is not verified: link to verification). Null otherwise, including every other "no".
    val messagingUnavailableReason: String? = null,
    val allowFlirts: Boolean,
    val allowAlbumRequests: Boolean,
    // P-3b R6: this person has a live like on the viewer that the viewer's Likes You reveals, and the two
    // are not matched: the profile offers "Like back" (an individual like-back). Server-computed.
    val likeBackAvailable: Boolean = false,
)

@Serializable
data class DiscoverySettingsDto(
    val gridVisible: Boolean,
    val swipeVisible: Boolean,
    val eventsVisible: Boolean,
    val showDistance: Boolean,
    val showInViewedLists: Boolean,
    val incognito: Boolean,
    val allowGridMessages: Boolean,
    // Who may send a first Grid message: everyone | verified_only | matches_only | no_one.
    // verified_only means the sender is photo-verified. The server validates and enforces it.
    val gridMessagePolicy: String,
    val allowFlirts: Boolean,
    // "Allow notes with Pineapple Likes". Off: a Pineapple Like still arrives, without its note.
    // The wire name predates Intro Notes becoming that note (2026-11-17).
    val allowIntroNotes: Boolean,
    val allowAlbumRequests: Boolean,
    val soloEnabled: Boolean,
    val togetherEnabled: Boolean,
    val socialEnabled: Boolean,
    // PROFILE_SETTINGS_SPEC L221-245: when false, the viewer is hidden from
    // every discovery surface while they have an active travel_locations row.
    // Defaults true so existing clients see the documented passport behavior.
    val visibleWhileTraveling: Boolean = true,
    // PSYNC_SPEC: solo passthrough matches are private by default; opt in to let a
    // linked partner see them in the shared Psync recap. Defaults false (private). Only sessions
    // resolved before P-3 have any: a like one partner makes alone is never delivered now.
    val sharePsyncSoloMatches: Boolean = false,
    // PROFILE_SETTINGS_SPEC partner visibility: public | matches_only | verified_only | hidden.
    // Controls who can see this profile's linked-partner mini. Defaults public.
    val partnerVisibility: String = "public",
    // "Show my Met in person badge". Off by default; the badge is never shown without it.
    val showMetInPersonBadge: Boolean = false,
    // S2-4a "Who can like me": the member kinds ([TonightMemberKinds]) allowed to like this member on
    // Swipe; empty = anyone. Always enforced by the server; never sent to anyone else.
    val likesFrom: List<String> = emptyList(),
)

@Serializable
data class UpdateProfileRequestDto(
    val displayName: String? = null,
    val birthdate: String? = null,
    // One of the five gender keys (ProfileTaxonomies.genderKeys). Null leaves it unchanged; once a
    // member has a gender it cannot be cleared ("" is rejected with INVALID_GENDER). An older
    // client's genderDetail is ignored (the server's JSON ignores unknown keys). Setting it from none
    // is free; after that one change is allowed, then GENDER_CHANGE_LOCKED (see ProfileDto).
    val gender: String? = null,
    // Where a first gender comes from, for the server's history only: "onboarding" (sign-up Profile
    // step) or "gate" (the Pick-your-gender gate). Never decides anything; a change is always "editor".
    val genderSource: String? = null,
    val orientation: String? = null,
    val orientationDetail: String? = null,
    val relationshipContext: String? = null,
    val discoveryStyle: String? = null,
    // Every field is partial: null/omitted leaves the stored value unchanged; an empty
    // string / empty list clears it. A name and a birthdate cannot be cleared.
    val bio: String? = null,
    val neighborhood: String? = null,
    val lifestyleTags: List<String>? = null,
    // Partial: null leaves the stored level unchanged; "" clears it.
    val experienceLevel: String? = null,
    // Partial: null leaves the stored boundaries unchanged; an empty list clears them.
    val boundaries: List<String>? = null,
    val logisticsTags: List<String>? = null,
    val intents: List<String>? = null,
    // S2-4a "Looking for" ([TonightMemberKinds]). Partial: null leaves it unchanged; empty = anyone.
    val lookingFor: List<String>? = null,
)

@Serializable
data class UpdateDiscoverySettingsRequestDto(
    val gridVisible: Boolean? = null,
    val swipeVisible: Boolean? = null,
    val showDistance: Boolean? = null,
    val showInViewedLists: Boolean? = null,
    val allowGridMessages: Boolean? = null,
    val gridMessagePolicy: String? = null,
    val allowFlirts: Boolean? = null,
    // "Allow notes with Pineapple Likes" (see DiscoverySettingsDto.allowIntroNotes).
    val allowIntroNotes: Boolean? = null,
    val allowAlbumRequests: Boolean? = null,
    val visibleWhileTraveling: Boolean? = null,
    val sharePsyncSoloMatches: Boolean? = null,
    val partnerVisibility: String? = null,
    val showMetInPersonBadge: Boolean? = null,
    // S2-4a "Who can like me" ([TonightMemberKinds]). Partial: null leaves it unchanged; empty = anyone.
    val likesFrom: List<String>? = null,
)
