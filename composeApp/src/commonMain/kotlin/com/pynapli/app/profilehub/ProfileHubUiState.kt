package com.pynapli.app.profilehub

import androidx.compose.runtime.Immutable
import com.pynapli.shared.network.dto.AccountDataExportDto
import com.pynapli.shared.network.dto.AgeVerificationStatusDto
import com.pynapli.shared.network.dto.BlockSummaryDto
import com.pynapli.shared.network.dto.HiddenProfileSummaryDto
import com.pynapli.shared.network.dto.MeDto
import com.pynapli.shared.network.dto.ReportHistoryItemDto
import com.pynapli.shared.network.dto.SubscriptionEntitlementDto
import com.pynapli.shared.network.dto.SupportContactDto
import com.pynapli.shared.profile.ProfileTaxonomies

@Immutable
data class ProfileHubUiState(
    val me: MeDto? = null,
    val entitlement: SubscriptionEntitlementDto? = null,
    val draft: ProfileEditDraft = ProfileEditDraft(),
    val privacyDraft: PrivacySettingsDraft = PrivacySettingsDraft(),
    val activityDraft: ActivitySettingsDraft = ActivitySettingsDraft(),
    val editVisible: Boolean = false,
    val privacyVisible: Boolean = false,
    val partnerVisible: Boolean = false,
    val activityVisible: Boolean = false,
    val appSettingsVisible: Boolean = false,
    val notificationCenterVisible: Boolean = false,
    val safetyCenterVisible: Boolean = false,
    val ageVerificationDialogVisible: Boolean = false,
    val ageVerificationStatus: AgeVerificationStatusDto? = null,
    val blockedUsers: List<BlockSummaryDto> = emptyList(),
    val hiddenProfiles: List<HiddenProfileSummaryDto> = emptyList(),
    // SEC-5 (#45): the server pages both lists; non-null while another page remains.
    val blocksNextCursor: String? = null,
    val hiddenProfilesNextCursor: String? = null,
    val isMoreBlocksLoading: Boolean = false,
    val isMoreHiddenProfilesLoading: Boolean = false,
    val reportHistory: List<ReportHistoryItemDto> = emptyList(),
    val appeals: List<com.pynapli.shared.network.dto.AppealDto> = emptyList(),
    val isSubmittingAppeal: Boolean = false,
    val appealMessage: String? = null,
    val appealMessageIsError: Boolean = false,
    val supportContact: SupportContactDto? = null,
    val latestDataExport: AccountDataExportDto? = null,
    val isAgeVerificationMutating: Boolean = false,
    val isDataExportMutating: Boolean = false,
    val isDeletingAccount: Boolean = false,
    // SEC-1: the server asked this member to confirm it's them (email + password) before an export or
    // a deletion; the "Confirm it's you" sheet shows while this is set.
    val reauthPrompt: ReauthPrompt? = null,
    val isChangingPassword: Boolean = false,
    // "Where you're signed in": null until first loaded.
    val signedInDevices: List<com.pynapli.shared.network.dto.SignedInDeviceDto>? = null,
    val isLoadingDevices: Boolean = false,
    val signingOutDeviceIds: Set<String> = emptySet(),
    val isBlocksLoading: Boolean = false,
    val isHiddenProfilesLoading: Boolean = false,
    val isReportHistoryLoading: Boolean = false,
    val isSupportContactLoading: Boolean = false,
    val unblockingUserId: String? = null,
    val unhidingUserId: String? = null,
    val isLoading: Boolean = false,
    val isSaving: Boolean = false,
    val errorMessage: String? = null,
    val feedbackMessage: String? = null,
    // S2-4c gender lock: "Change your gender to X?" is up, waiting for the member to confirm the save.
    val genderChangeConfirmVisible: Boolean = false,
    // SEC-1 review: the server refused a birthdate change (BIRTHDATE_LOCKED / BIRTHDATE_CHANGE_COOLDOWN);
    // shown under the field, which is put back to the saved date.
    val birthdateError: String? = null,
) {
    /**
     * SEC-1 review: age verification confirmed the birthdate, so the editor shows it read-only and a save
     * never sends it (the server refuses a change with BIRTHDATE_LOCKED anyway; support can fix it).
     */
    val birthdateLocked: Boolean
        get() = me?.profile?.ageVerified == true

    val savedBirthdate: String
        get() = me?.profile?.birthdate.orEmpty()

    /** The bio as loaded; a stored bio over the limit is kept until the member edits it. */
    val savedBio: String
        get() = me?.profile?.bio.orEmpty()

    /** The draft bio was edited and is over the limit: the field shows it and Save is refused until it fits. */
    val bioNeedsShortening: Boolean
        get() = bioNeedsShortening(draft.bio, savedBio)

    /** The saved gender (one of the five), or "" while none is set (setting it is free). */
    val savedGender: String
        get() =
            me
                ?.profile
                ?.gender
                ?.takeIf { it in ProfileTaxonomies.genderKeys }
                .orEmpty()

    /**
     * S2-4c: the one in-app change is used, so gender is read-only in the editor. The server decides
     * (own ProfileDto.genderChangeAvailable) and refuses a change with GENDER_CHANGE_LOCKED anyway.
     */
    val genderLocked: Boolean
        get() = savedGender.isNotEmpty() && me?.profile?.genderChangeAvailable == false

    /** Saving this draft would use the one change, so it asks first. */
    val genderChangeNeedsConfirm: Boolean
        get() = savedGender.isNotEmpty() && !genderLocked && draft.gender.trim() != savedGender
}

@Immutable
data class ProfileEditDraft(
    val displayName: String = "",
    val birthdate: String = "",
    val bio: String = "",
    // User-declared neighborhood / area label ("" = unset). Shown in the profile peek
    // meta row; self-declared, never derived from GPS.
    val neighborhood: String = "",
    // Structured taxonomy keys ("" = unset). Gender is required on save (one of the five);
    // orientationDetail only applies when orientation is self_describe (ProfileTaxonomies).
    val gender: String = "",
    val orientation: String = "",
    val orientationDetail: String = "",
    val relationshipContext: String = "",
    val discoveryStyle: String = "both",
    val lifestyleTags: Set<String> = emptySet(),
    // One experience level token ("" = unset); see DiscoveryTagTaxonomies.experienceLevels.
    val experienceLevel: String = "",
    // "<item>:<stance>" boundary tokens, at most one per item.
    val boundaries: Set<String> = emptySet(),
    val logisticsTags: Set<String> = emptySet(),
    val intents: Set<String> = emptySet(),
    // S2-4a "Looking for": member kinds (TonightMemberKinds); empty = anyone.
    val lookingFor: Set<String> = emptySet(),
)

@Immutable
data class PrivacySettingsDraft(
    val gridVisible: Boolean = true,
    val swipeVisible: Boolean = true,
    val showDistance: Boolean = true,
    // PROFILE_SETTINGS_SPEC L221-245: when false, the viewer is hidden from
    // every discovery surface while they have an active travel_locations row.
    val visibleWhileTraveling: Boolean = true,
    // PSYNC_SPEC: opt in to let a linked partner see your Psync solo matches in
    // the shared recap. Private (false) by default.
    val sharePsyncSoloMatches: Boolean = false,
    // PROFILE_SETTINGS_SPEC partner visibility: public | matches_only | verified_only | hidden.
    val partnerVisibility: String = "public",
    // TRUST_AND_SAFETY_SPEC "Met in person": show the badge when the server has given one. Off by default.
    val showMetInPersonBadge: Boolean = false,
    // S2-4a "Who can like me": member kinds allowed to like you on Swipe; empty = anyone.
    val likesFrom: Set<String> = emptySet(),
)

@Immutable
data class ActivitySettingsDraft(
    val showInViewedLists: Boolean = true,
    val allowGridMessages: Boolean = true,
    val gridMessagePolicy: String = "everyone",
    val allowFlirts: Boolean = true,
    val allowIntroNotes: Boolean = true,
    val allowAlbumRequests: Boolean = true,
)

/** What waits on the SEC-1 step-up, and the inline error after a wrong email or password. */
@Immutable
data class ReauthPrompt(
    val action: ReauthAction,
    // The typed DELETE, kept so the retry sends the same confirmation.
    val deleteConfirmation: String? = null,
    val errorMessage: String? = null,
    // SEC-1 review: RECENT_SIGN_IN_REQUIRED. The account has no password to type, so the sheet explains
    // that a fresh sign-in is needed and offers "Sign in again" (sign out, back to sign-in) instead of a
    // form. Nothing is retried from it, and a deletion is never replayed after it.
    val freshSignInRequired: Boolean = false,
)

enum class ReauthAction { DataExport, DataExportDownload, DeleteAccount }

/** What the screen does after "Confirm it's you" went through. */
sealed interface ReauthOutcome {
    data object None : ReauthOutcome

    /** The account is deleted: sign out. */
    data object Deleted : ReauthOutcome

    /** The ready export's link: open it (never stored in state). */
    data class OpenLink(
        val url: String,
    ) : ReauthOutcome
}
