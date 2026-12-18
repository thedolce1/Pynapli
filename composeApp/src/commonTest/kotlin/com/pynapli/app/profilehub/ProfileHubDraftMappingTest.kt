package com.pynapli.app.profilehub

import com.pynapli.shared.network.dto.DiscoverySettingsDto
import com.pynapli.shared.network.dto.ProfileDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ProfileHubDraftMappingTest {
    @Test
    fun draftRoundTripsBioTagsAndIdentity() {
        val draft =
            testProfileDto(
                bio = "Social-first couple-adjacent human.",
                gender = "trans_woman",
                orientation = "queer",
                lifestyleTags = listOf("enm", "soft_swap"),
                logisticsTags = listOf("hosts"),
                intents = listOf("events"),
            ).toDraft()

        assertEquals("Social-first couple-adjacent human.", draft.bio)
        assertEquals("trans_woman", draft.gender)
        assertEquals("queer", draft.orientation)
        assertEquals(setOf("enm", "soft_swap"), draft.lifestyleTags)
        assertEquals(setOf("hosts"), draft.logisticsTags)
        assertEquals(setOf("events"), draft.intents)

        val request = draft.toRequest()
        assertEquals("Social-first couple-adjacent human.", request.bio)
        assertEquals("trans_woman", request.gender)
        assertEquals(listOf("hosts"), request.logisticsTags)
        assertEquals(listOf("events"), request.intents)
        assertEquals(setOf("enm", "soft_swap"), request.lifestyleTags?.toSet())
    }

    @Test
    fun legacyFreeTextGenderStartsUnsetInsteadOfRenderingABogusChip() {
        val draft = testProfileDto(gender = "couple seeking", orientation = "open").toDraft()

        assertEquals("", draft.gender)
        assertEquals("", draft.orientation)
    }

    @Test
    fun legacySelfDescribedGenderMapsToUnsetAndForcesAPick() {
        // S2-4c retired gender self-describe: an old value starts unset, and saving asks for a gender.
        val draft = testProfileDto(gender = "self_describe").toDraft()

        assertEquals("", draft.gender)
        assertEquals(GENDER_REQUIRED_MESSAGE, draft.validationError())
        assertNull(draft.copy(gender = "man").validationError())
    }

    @Test
    fun genderIsRequiredAndOneOfTheFive() {
        val base = testProfileDto(gender = null).toDraft()

        assertEquals(GENDER_REQUIRED_MESSAGE, base.validationError())
        assertEquals(GENDER_REQUIRED_MESSAGE, base.copy(gender = "self_describe").validationError())
        listOf("man", "woman", "trans_man", "trans_woman", "non_binary").forEach { key ->
            assertNull(base.copy(gender = key).validationError(), key)
        }
    }

    @Test
    fun emptyBioAndTagsAreSentAsExplicitClears() {
        val request = testProfileDto().toDraft().toRequest()

        assertEquals("", request.bio)
        assertEquals("", request.neighborhood)
        assertEquals(emptyList(), request.lifestyleTags)
        assertEquals(emptyList(), request.logisticsTags)
        assertEquals(emptyList(), request.intents)
    }

    @Test
    fun neighborhoodRoundTripsAndValidatesLength() {
        val draft = testProfileDto(neighborhood = "Mission").toDraft()
        assertEquals("Mission", draft.neighborhood)
        assertEquals("Mission", draft.toRequest().neighborhood)

        val base = testProfileDto(displayName = "Alex").toDraft()
        assertNull(base.copy(neighborhood = "Mission").validationError())
        assertNotNull(base.copy(neighborhood = "x".repeat(51)).validationError())
    }

    @Test
    fun lookingForAndWhoCanLikeMeRoundTripDropUnknownKindsAndAlwaysSend() {
        // S2-4a: member kinds; empty = anyone, and always sent so "Anyone" clears a stored choice.
        val draft = testProfileDto().copy(lookingFor = listOf("single_woman", "couple", "unicorn")).toDraft()
        assertEquals(setOf("couple", "single_woman"), draft.lookingFor)
        assertEquals(listOf("couple", "single_woman"), draft.toRequest().lookingFor)
        assertEquals(emptyList(), testProfileDto().toDraft().toRequest().lookingFor)

        val privacy = discoverySettingsDto().copy(likesFrom = listOf("single_other", "couple")).toPrivacyDraft()
        assertEquals(setOf("couple", "single_other"), privacy.likesFrom)
        assertEquals(listOf("couple", "single_other"), privacy.toRequest().likesFrom)
        assertEquals(emptyList(), discoverySettingsDto().toPrivacyDraft().toRequest().likesFrom)
    }

    @Test
    fun privacyDraftRoundTripsPartnerVisibilityAndFallsBackForUnknown() {
        val draft = discoverySettingsDto(partnerVisibility = "matches_only").toPrivacyDraft()
        assertEquals("matches_only", draft.partnerVisibility)
        assertEquals("matches_only", draft.toRequest().partnerVisibility)

        // An unrecognized stored value falls back to the safe default in the picker.
        assertEquals("public", discoverySettingsDto(partnerVisibility = "friends").toPrivacyDraft().partnerVisibility)
    }

    @Test
    fun activityDraftKeepsVerifiedOnlyGridMessagePolicyAndFallsBackForCutOptions() {
        val draft = discoverySettingsDto(gridMessagePolicy = "verified_only").toActivityDraft()
        assertEquals(true, draft.allowGridMessages)
        assertEquals("verified_only", draft.gridMessagePolicy)
        // Saving the controls must not silently downgrade the stored choice.
        assertEquals("verified_only", draft.toRequest().gridMessagePolicy)
        assertEquals("Verified members only", gridMessagePolicyLabel("verified_only"))
        assertEquals(
            listOf("everyone", "verified_only", "matches_only", "no_one"),
            gridMessagePolicyOptions.map { it.value },
        )

        // Options the founder cut (2026-11-18) are not choices; an unknown value falls back to everyone.
        assertEquals("everyone", discoverySettingsDto(gridMessagePolicy = "nearby_only").toActivityDraft().gridMessagePolicy)
    }

    @Test
    fun validationCatchesOverlongBioAndMissingOrientationSelfDescribeLabel() {
        val base = testProfileDto(displayName = "Alex").toDraft()

        assertNull(base.validationError())
        assertNotNull(base.copy(bio = "x".repeat(256)).validationError())
        assertNull(base.copy(bio = "x".repeat(255)).validationError())
        assertNotNull(base.copy(orientation = "self_describe", orientationDetail = " ").validationError())
        assertNotNull(base.copy(orientation = "self_describe", orientationDetail = "y".repeat(41)).validationError())
        assertNull(base.copy(orientation = "self_describe", orientationDetail = "Sapiosexual").validationError())
    }

    @Test
    fun aStoredBioOverTheLimitOnlyCountsOnceItIsEdited() {
        val legacyBio = "y".repeat(400)
        val loaded = testProfileDto(bio = legacyBio).toDraft()

        // Unchanged (the editor still sends it): no error, other fields save.
        assertNull(loaded.validationError(savedBio = legacyBio))
        assertNull(loaded.copy(displayName = "Alexis").validationError(savedBio = legacyBio))
        assertFalse(bioNeedsShortening(" $legacyBio ", legacyBio), "whitespace alone is not an edit")

        // Edited but still over: refused with the shorten message until it fits.
        assertEquals(BIO_TOO_LONG_MESSAGE, loaded.copy(bio = legacyBio.dropLast(1)).validationError(savedBio = legacyBio))
        assertNull(loaded.copy(bio = "y".repeat(255)).validationError(savedBio = legacyBio))
        assertEquals("Shorten your bio to 255 characters to save it.", BIO_TOO_LONG_MESSAGE)
    }
}

private fun discoverySettingsDto(
    partnerVisibility: String = "public",
    gridMessagePolicy: String = "everyone",
): DiscoverySettingsDto =
    DiscoverySettingsDto(
        gridVisible = true,
        swipeVisible = true,
        eventsVisible = true,
        showDistance = true,
        showInViewedLists = true,
        incognito = false,
        allowGridMessages = true,
        gridMessagePolicy = gridMessagePolicy,
        allowFlirts = true,
        allowIntroNotes = true,
        allowAlbumRequests = true,
        soloEnabled = true,
        togetherEnabled = false,
        socialEnabled = true,
        partnerVisibility = partnerVisibility,
    )

private fun testProfileDto(
    displayName: String = "Alex",
    bio: String? = null,
    neighborhood: String? = null,
    gender: String? = "woman",
    orientation: String? = null,
    lifestyleTags: List<String> = emptyList(),
    logisticsTags: List<String> = emptyList(),
    intents: List<String> = emptyList(),
): ProfileDto =
    ProfileDto(
        userId = "user-1",
        displayName = displayName,
        bio = bio,
        neighborhood = neighborhood,
        gender = gender,
        orientation = orientation,
        lifestyleTags = lifestyleTags,
        logisticsTags = logisticsTags,
        intents = intents,
        discoveryStyle = "both",
        profileCompletenessScore = 50,
        moderationStatus = "approved",
        visibilityStatus = "visible",
    )
