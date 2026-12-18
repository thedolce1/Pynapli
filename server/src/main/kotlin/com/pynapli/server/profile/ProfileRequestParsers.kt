package com.pynapli.server.profile

import com.pynapli.shared.network.dto.TonightMemberKinds
import com.pynapli.shared.network.dto.UpdateDiscoverySettingsRequestDto
import com.pynapli.shared.network.dto.UpdateProfileRequestDto
import com.pynapli.shared.profile.DiscoveryTagTaxonomies
import com.pynapli.shared.profile.ProfileTaxonomies
import java.time.Clock
import java.time.LocalDate
import java.time.Period

internal fun UpdateDiscoverySettingsRequestDto.toDiscoverySettingsUpdate(): DiscoverySettingsUpdate {
    val normalizedGridMessagePolicy = gridMessagePolicy?.trim()?.lowercase()
    if (normalizedGridMessagePolicy != null && normalizedGridMessagePolicy !in GRID_MESSAGE_POLICIES) {
        throw ProfileException("INVALID_GRID_MESSAGE_POLICY")
    }

    val normalizedPartnerVisibility = partnerVisibility?.trim()?.lowercase()
    if (normalizedPartnerVisibility != null && normalizedPartnerVisibility !in PARTNER_VISIBILITIES) {
        throw ProfileException("INVALID_PARTNER_VISIBILITY")
    }

    return DiscoverySettingsUpdate(
        gridVisible = gridVisible,
        swipeVisible = swipeVisible,
        showDistance = showDistance,
        showInViewedLists = showInViewedLists,
        allowGridMessages = allowGridMessages,
        gridMessagePolicy = normalizedGridMessagePolicy,
        allowFlirts = allowFlirts,
        allowIntroNotes = allowIntroNotes,
        allowAlbumRequests = allowAlbumRequests,
        visibleWhileTraveling = visibleWhileTraveling,
        sharePsyncSoloMatches = sharePsyncSoloMatches,
        partnerVisibility = normalizedPartnerVisibility,
        showMetInPersonBadge = showMetInPersonBadge,
        likesFrom = likesFrom.cleanMemberKinds("INVALID_LIKES_FROM"),
    )
}

/**
 * S2-4a: a "Looking for" / "Who can like me" list. Every element must be a member kind
 * ([TonightMemberKinds.all], the DB CHECK's set); trimmed, lowercased, de-duplicated and sorted, so the
 * stored array is canonical. Null stays null (unchanged); an empty list means anyone.
 */
internal fun List<String>?.cleanMemberKinds(errorCode: String): List<String>? {
    if (this == null) return null
    val cleaned = map { it.trim().lowercase() }.distinct()
    if (cleaned.any { it !in TonightMemberKinds.all }) throw ProfileException(errorCode)
    return cleaned.sorted()
}

/**
 * Fills the fields a request left out with what is stored, so a write that names one field cannot
 * wipe the others. A name and a birthdate can be changed but never cleared; for the optional fields
 * an empty string is the explicit clear. A detail is carried over only while its key is unchanged.
 *
 * Gender is required (S2-4c): once a member has one of the five, a blank gender ("" or spaces) is
 * rejected with INVALID_GENDER rather than clearing it. A member with none yet may still send ""
 * (shipped editors always send the field) and nothing changes.
 *
 * A stored key the taxonomy no longer has (a legacy gender `self_describe`, an orientation
 * self-describe key with no label) is not carried over: it would fail validation and block a save
 * that never touched it. It is dropped instead, which is what the editor already does when it opens
 * such a profile.
 */
internal fun UpdateProfileRequestDto.keepingUnsent(current: ProfileRecord): UpdateProfileRequestDto {
    if (gender?.isBlank() == true && current.gender in ProfileTaxonomies.genderKeys) {
        throw ProfileException("INVALID_GENDER")
    }
    return copy(
        displayName = displayName?.takeIf { it.isNotBlank() } ?: current.displayName,
        birthdate = birthdate?.takeIf { it.isNotBlank() } ?: current.birthdate?.toString(),
        gender = gender ?: storedKey(current.gender, null, ProfileTaxonomies.genderKeys),
        orientation = orientation ?: storedKey(current.orientation, current.orientationDetail, ProfileTaxonomies.orientationKeys),
        orientationDetail = orientationDetail ?: current.orientationDetail.takeIf { orientation == null },
        relationshipContext = relationshipContext ?: current.relationshipContext,
        discoveryStyle = discoveryStyle ?: current.discoveryStyle,
    )
}

private fun storedKey(
    key: String?,
    detail: String?,
    allowed: Set<String>,
): String? = key?.takeIf { it in allowed && (it != ProfileTaxonomies.SELF_DESCRIBE || !detail.isNullOrBlank()) }

internal fun UpdateProfileRequestDto.toProfileUpdate(
    clock: Clock,
    // The name already stored. Re-sent unchanged (editors send every field), it skips the character and
    // reserved-name checks, which run when a name is set: a rule added later never blocks an unrelated save.
    storedDisplayName: String? = null,
    // The bio already stored. Re-sent unchanged, it skips the length check: a bio saved before the limit was
    // lowered (500 -> 255) stays as it is and never blocks saving other fields. An edited bio must fit.
    storedBio: String? = null,
): ProfileUpdate {
    // SEC-5 review #11: LRM/RLM/ALM are removed, not refused, before anything else, and the name is stored without them.
    val trimmedName = displayName?.let(::stripDisplayNameDirectionMarks)?.trim()?.takeIf { it.isNotEmpty() }
    if (trimmedName != null && trimmedName.length !in 2..32) {
        throw ProfileException("INVALID_DISPLAY_NAME")
    }
    val nameChanged = trimmedName != null && trimmedName != storedDisplayName?.let(::stripDisplayNameDirectionMarks)?.trim()
    if (trimmedName != null && nameChanged && trimmedName.hasDisplayNameControlCharacters()) {
        throw ProfileException(DISPLAY_NAME_INVALID_CHARACTERS)
    }
    if (trimmedName != null && nameChanged && trimmedName.isReservedDisplayName()) {
        throw ProfileException("DISPLAY_NAME_RESERVED")
    }

    val parsedBirthdate =
        birthdate?.let {
            runCatching { LocalDate.parse(it) }.getOrElse { throw ProfileException("INVALID_BIRTHDATE") }
        }
    val displayAge =
        parsedBirthdate?.let { birthdate ->
            val age = Period.between(birthdate, LocalDate.now(clock)).years
            if (age < 18) throw ProfileException("AGE_RESTRICTED")
            if (age > 120) throw ProfileException("INVALID_BIRTHDATE")
            age
        }

    val normalizedDiscoveryStyle = discoveryStyle?.trim()?.lowercase()
    if (normalizedDiscoveryStyle != null && normalizedDiscoveryStyle !in DISCOVERY_STYLES) {
        throw ProfileException("INVALID_DISCOVERY_STYLE")
    }

    // One of the five keys (no self-describe since S2-4c); there is no gender detail to store.
    val normalizedGender = gender.cleanOptional(40)
    if (normalizedGender != null && normalizedGender !in ProfileTaxonomies.genderKeys) {
        throw ProfileException("INVALID_GENDER")
    }

    val normalizedOrientation = orientation.cleanOptional(40)
    if (normalizedOrientation != null && normalizedOrientation !in ProfileTaxonomies.orientationKeys) {
        throw ProfileException("INVALID_ORIENTATION")
    }
    val cleanOrientationDetail = selfDescribeDetail(normalizedOrientation, orientationDetail, "INVALID_ORIENTATION")

    val bioProvided = bio != null
    val cleanBio = bio?.trim()?.takeIf { it.isNotEmpty() }
    val bioChanged = cleanBio != storedBio?.trim()?.takeIf { it.isNotEmpty() }
    if (cleanBio != null && bioChanged && cleanBio.length > ProfileTaxonomies.BIO_MAX_LENGTH) {
        throw ProfileException("INVALID_BIO")
    }

    val neighborhoodProvided = neighborhood != null
    val cleanNeighborhood = neighborhood?.trim()?.takeIf { it.isNotEmpty() }
    if (cleanNeighborhood != null && cleanNeighborhood.length > ProfileTaxonomies.NEIGHBORHOOD_MAX_LENGTH) {
        throw ProfileException("INVALID_NEIGHBORHOOD")
    }

    val lifestyle = parseLifestyle(lifestyleTags, experienceLevel)

    return ProfileUpdate(
        displayName = trimmedName,
        birthdate = parsedBirthdate,
        gender = normalizedGender,
        orientation = normalizedOrientation,
        orientationDetail = cleanOrientationDetail,
        relationshipContext = relationshipContext.cleanOptional(40),
        discoveryStyle = normalizedDiscoveryStyle,
        displayAge = displayAge,
        profileCompletenessScore =
            profileCompleteness(
                displayName = trimmedName,
                birthdate = parsedBirthdate,
                gender = gender,
                orientation = orientation,
                relationshipContext = relationshipContext,
                discoveryStyle = normalizedDiscoveryStyle,
            ),
        bioProvided = bioProvided,
        bio = cleanBio,
        neighborhoodProvided = neighborhoodProvided,
        neighborhood = cleanNeighborhood,
        lifestyleTags = lifestyle.tags,
        experienceLevelProvided = lifestyle.experienceProvided,
        experienceLevel = lifestyle.experienceLevel,
        boundaries = boundaries.cleanBoundaries(),
        logisticsTags = logisticsTags.cleanTags(DiscoveryTagTaxonomies.logisticsTags),
        intents = intents.cleanTags(DiscoveryTagTaxonomies.intents),
        lookingFor = lookingFor.cleanMemberKinds("INVALID_LOOKING_FOR"),
    )
}

/** SEC-5 review #15: a display name holding control, separator or invisible format characters. */
internal const val DISPLAY_NAME_INVALID_CHARACTERS = "DISPLAY_NAME_INVALID_CHARACTERS"
