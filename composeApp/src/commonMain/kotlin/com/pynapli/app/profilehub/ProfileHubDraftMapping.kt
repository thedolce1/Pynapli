package com.pynapli.app.profilehub

import com.pynapli.shared.network.dto.DiscoverySettingsDto
import com.pynapli.shared.network.dto.ProfileDto
import com.pynapli.shared.network.dto.UpdateDiscoverySettingsRequestDto
import com.pynapli.shared.network.dto.UpdateProfileRequestDto
import com.pynapli.shared.profile.ProfileTaxonomies

internal fun ProfileDto.toDraft(): ProfileEditDraft =
    ProfileEditDraft(
        displayName = displayName.orEmpty(),
        birthdate = birthdate.orEmpty(),
        bio = bio.orEmpty(),
        neighborhood = neighborhood.orEmpty(),
        // Pre-taxonomy profiles may hold free text here; only structured keys map
        // onto the chips, anything else starts unset rather than rendering a bogus chip. A legacy
        // gender "self_describe" (retired in S2-4c) starts unset too, so saving asks for a pick.
        gender = gender.orEmpty().takeIf { it in ProfileTaxonomies.genderKeys }.orEmpty(),
        orientation = orientation.orEmpty().takeIf { it in ProfileTaxonomies.orientationKeys }.orEmpty(),
        orientationDetail = orientationDetail.orEmpty(),
        relationshipContext = relationshipContext.orEmpty(),
        discoveryStyle = discoveryStyle.ifBlank { "both" },
        lifestyleTags = lifestyleTags.toSet(),
        experienceLevel = experienceLevel.orEmpty(),
        boundaries = boundaries.toSet(),
        logisticsTags = logisticsTags.toSet(),
        intents = intents.toSet(),
        lookingFor = lookingFor.knownMemberKinds(),
    )

internal fun ProfileEditDraft.toRequest(): UpdateProfileRequestDto =
    UpdateProfileRequestDto(
        displayName = displayName.trim().emptyToNull(),
        birthdate = birthdate.trim().emptyToNull(),
        // Gender is required (validationError refuses a save without one), so it is always a key.
        gender = gender.trim(),
        // Sent even when empty: the editor holds the whole profile, and "" is how a field is cleared.
        orientation = orientation.trim(),
        orientationDetail = orientationDetail.trim(),
        relationshipContext = relationshipContext.trim(),
        discoveryStyle = discoveryStyle.trim().lowercase().emptyToNull(),
        // Always sent: an empty bio/neighborhood/tag selection clears the stored value (the
        // request's null-means-unchanged semantics are for older callers).
        bio = bio.trim(),
        neighborhood = neighborhood.trim(),
        lifestyleTags = lifestyleTags.toList(),
        // "" clears the level; always sent like the tag lists.
        experienceLevel = experienceLevel,
        boundaries = boundaries.toList(),
        logisticsTags = logisticsTags.toList(),
        intents = intents.toList(),
        // Always sent, sorted: empty = anyone.
        lookingFor = lookingFor.sorted(),
    )

internal fun DiscoverySettingsDto.toPrivacyDraft(): PrivacySettingsDraft =
    PrivacySettingsDraft(
        gridVisible = gridVisible,
        swipeVisible = swipeVisible,
        showDistance = showDistance,
        visibleWhileTraveling = visibleWhileTraveling,
        sharePsyncSoloMatches = sharePsyncSoloMatches,
        partnerVisibility = partnerVisibility.takeIf { it in partnerVisibilities } ?: "public",
        showMetInPersonBadge = showMetInPersonBadge,
        likesFrom = likesFrom.knownMemberKinds(),
    )

internal fun DiscoverySettingsDto.toActivityDraft(): ActivitySettingsDraft =
    ActivitySettingsDraft(
        showInViewedLists = showInViewedLists,
        allowGridMessages = allowGridMessages && gridMessagePolicy != "no_one",
        gridMessagePolicy = gridMessagePolicy.takeIf { it in gridMessagePolicies } ?: "everyone",
        allowFlirts = allowFlirts,
        allowIntroNotes = allowIntroNotes,
        allowAlbumRequests = allowAlbumRequests,
    )

internal fun PrivacySettingsDraft.toRequest(): UpdateDiscoverySettingsRequestDto =
    UpdateDiscoverySettingsRequestDto(
        gridVisible = gridVisible,
        swipeVisible = swipeVisible,
        showDistance = showDistance,
        visibleWhileTraveling = visibleWhileTraveling,
        sharePsyncSoloMatches = sharePsyncSoloMatches,
        partnerVisibility = partnerVisibility,
        showMetInPersonBadge = showMetInPersonBadge,
        likesFrom = likesFrom.sorted(),
    )

internal fun ActivitySettingsDraft.toRequest(): UpdateDiscoverySettingsRequestDto =
    UpdateDiscoverySettingsRequestDto(
        showInViewedLists = showInViewedLists,
        allowGridMessages = allowGridMessages,
        gridMessagePolicy = if (allowGridMessages) gridMessagePolicy else "no_one",
        allowFlirts = allowFlirts,
        allowIntroNotes = allowIntroNotes,
        allowAlbumRequests = allowAlbumRequests,
    )

/** [savedBio] is the bio as loaded (ProfileHubUiState.savedBio): only an edited bio must fit the limit. */
internal fun ProfileEditDraft.validationError(savedBio: String = ""): String? {
    val cleanName = displayName.trim()
    if (cleanName.length !in 2..32) {
        return "Display name must be 2-32 characters."
    }

    val cleanBirthdate = birthdate.trim()
    if (cleanBirthdate.isNotEmpty() && !birthdatePattern.matches(cleanBirthdate)) {
        return "Birthdate must use YYYY-MM-DD."
    }

    if (bioNeedsShortening(bio, savedBio)) {
        return BIO_TOO_LONG_MESSAGE
    }

    if (neighborhood.trim().length > ProfileTaxonomies.NEIGHBORHOOD_MAX_LENGTH) {
        return "Neighborhood can be up to ${ProfileTaxonomies.NEIGHBORHOOD_MAX_LENGTH} characters."
    }

    // S2-4c: gender is required, one of the five (the server is still the authority).
    if (gender.trim() !in ProfileTaxonomies.genderKeys) {
        return GENDER_REQUIRED_MESSAGE
    }
    selfDescribeError(orientation, orientationDetail, "orientation")?.let { return it }

    if (discoveryStyle.trim().lowercase() !in discoveryStyles) {
        return "Choose a discovery style."
    }

    return null
}

private fun selfDescribeError(
    key: String,
    detail: String,
    fieldName: String,
): String? {
    if (key != ProfileTaxonomies.SELF_DESCRIBE) return null
    val cleaned = detail.trim()
    if (cleaned.isEmpty()) return "Add a short label for your self-described $fieldName."
    if (cleaned.length > ProfileTaxonomies.SELF_DESCRIBE_MAX_LENGTH) {
        return "Self-described $fieldName can be up to ${ProfileTaxonomies.SELF_DESCRIBE_MAX_LENGTH} characters."
    }
    return null
}

/**
 * An edited bio over [ProfileTaxonomies.BIO_MAX_LENGTH]. A bio stored before the limit was lowered (500 -> 255)
 * and left as it is doesn't count: it stays, shows in full and never blocks saving other fields (the server
 * skips the check for it too). Once the member edits it, it has to fit.
 */
internal fun bioNeedsShortening(
    bio: String,
    savedBio: String,
): Boolean {
    val clean = bio.trim()
    return clean.length > ProfileTaxonomies.BIO_MAX_LENGTH && clean != savedBio.trim()
}

internal const val BIO_TOO_LONG_MESSAGE = "Shorten your bio to ${ProfileTaxonomies.BIO_MAX_LENGTH} characters to save it."

internal const val GENDER_REQUIRED_MESSAGE = "Choose your gender. It's needed for filters, Swipe and Playing Tonight."

private fun String.emptyToNull(): String? = takeIf { it.isNotEmpty() }

private val birthdatePattern = Regex("""\d{4}-\d{2}-\d{2}""")

private val discoveryStyles = setOf("solo", "together", "both", "social", "ask_in_chat")

internal val gridMessagePolicies = setOf("everyone", "verified_only", "matches_only", "no_one")

internal val partnerVisibilities = setOf("public", "matches_only", "verified_only", "hidden")
