package com.pynapli.app.swipe

import com.pynapli.shared.network.dto.SwipeCardDto
import com.pynapli.shared.profile.ProfileTagSet
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** S2-4b: the card's In common labels, travel label and age/gender description. */
class SwipeCardIdentityLabelsTest {
    private val card =
        SwipeCardDto(
            userId = "u1",
            displayName = "Sam",
            rankToken = "t",
            lifestyleTags = listOf("soft_swap", "same_room", "unknown_token", "enm"),
            experienceLevel = "experienced",
            logisticsTags = listOf("hosts", "travels"),
            intents = listOf("dating", "events"),
        )

    @Test
    fun sharedTagsComeSwingerFirstAndUnknownLifestyleTokensAreDropped() {
        val viewer =
            ProfileTagSet(
                lifestyleTags = listOf("same_room", "soft_swap", "unknown_token"),
                experienceLevel = "experienced",
                logisticsTags = listOf("hosts"),
                intents = listOf("dating"),
            )

        assertEquals(listOf("Soft swap", "Same-room", "Experienced", "Dating", "Hosts"), swipeInCommonLabels(viewer, card))
    }

    @Test
    fun nothingInCommonWithoutTheViewersTagsOrWithoutAMatch() {
        assertEquals(emptyList(), swipeInCommonLabels(null, card))
        assertEquals(emptyList(), swipeInCommonLabels(ProfileTagSet(lifestyleTags = listOf("full_swap")), card))
        // A Psync card carries no tags, so nothing can be in common.
        val psyncCard = SwipeCardDto(userId = "u2", displayName = "Pat", rankToken = "t")
        val everything = ProfileTagSet(listOf("soft_swap"), "experienced", listOf("hosts"), listOf("dating"))
        assertEquals(emptyList(), swipeInCommonLabels(everything, psyncCard))
    }

    @Test
    fun activeTravelKeepsVisitingAndAnAnnouncedTripShowsItsDates() {
        assertEquals("Visiting", card.copy(visiting = true, visitingFrom = "2026-12-05").visitingLabel())
        assertEquals("Visiting 5–7 Dec", card.copy(visitingFrom = "2026-12-05", visitingUntil = "2026-12-07").visitingLabel())
        assertEquals("Visiting 5 Dec", card.copy(visitingFrom = "2026-12-05").visitingLabel())
        assertNull(card.visitingLabel())
    }

    @Test
    fun theAgeAndGenderDescriptionNamesOnlyTheFiveKeys() {
        assertEquals("34, woman", swipeAgeGenderDescription(34, "woman"))
        assertEquals("34", swipeAgeGenderDescription(34, "self_describe"))
        assertEquals("non-binary", swipeAgeGenderDescription(null, "non_binary"))
    }

    @Test
    fun theViewersOwnTagsAreTrimmedAndBlanksDroppedAsTheServerCleansTheCards() {
        val viewer =
            ProfileTagSet(
                lifestyleTags = listOf(" soft_swap ", "  ", ""),
                experienceLevel = " experienced ",
                logisticsTags = listOf("hosts "),
                intents = listOf(" dating"),
            )

        assertEquals(listOf("Soft swap", "Experienced", "Dating", "Hosts"), swipeInCommonLabels(viewer, card))
        assertEquals(ProfileTagSet(), ProfileTagSet(listOf(" "), "  ", listOf(""), listOf("\t")).cleaned())
    }
}
