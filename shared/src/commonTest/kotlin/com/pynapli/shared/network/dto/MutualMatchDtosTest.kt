package com.pynapli.shared.network.dto

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** S2-4a: payloads from before mutual match still decode, to "Matches you" and "anyone". */
class MutualMatchDtosTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun olderDeckPayloadsDecodeToMatchesYou() {
        val request = json.decodeFromString(SwipeDeckRequestDto.serializer(), """{"radiusMeters":25000,"limit":30}""")
        assertFalse(request.showEveryone)
        val response = json.decodeFromString(SwipeDeckResponseDto.serializer(), """{"deckSessionId":"d","items":[]}""")
        assertFalse(response.everyoneWouldShowMore)
        val everyone = SwipeDeckRequestDto(showEveryone = true)
        assertTrue(json.decodeFromString(SwipeDeckRequestDto.serializer(), json.encodeToString(SwipeDeckRequestDto.serializer(), everyone)).showEveryone)
    }

    @Test
    fun olderProfileAndSettingsPayloadsDecodeToAnyone() {
        val profile =
            json.decodeFromString(
                ProfileDto.serializer(),
                """{"userId":"u","discoveryStyle":"social_first","profileCompletenessScore":10,"moderationStatus":"approved","visibilityStatus":"visible"}""",
            )
        assertEquals(emptyList(), profile.lookingFor)
        val settings =
            json.decodeFromString(
                DiscoverySettingsDto.serializer(),
                """
                {"gridVisible":true,"swipeVisible":true,"eventsVisible":true,"showDistance":true,"showInViewedLists":true,
                 "incognito":false,"allowGridMessages":true,"gridMessagePolicy":"everyone","allowFlirts":true,
                 "allowIntroNotes":true,"allowAlbumRequests":true,"soloEnabled":true,"togetherEnabled":true,"socialEnabled":true}
                """.trimIndent(),
            )
        assertEquals(emptyList(), settings.likesFrom)
        // Partial updates: omitted = unchanged (null), never "anyone".
        assertNull(UpdateProfileRequestDto().lookingFor)
        assertNull(UpdateDiscoverySettingsRequestDto().likesFrom)
    }

    @Test
    fun anotherMembersPayloadsNeverCarryTheirLookingForOrLikesFrom() {
        // The serial descriptors, not an encoding (which omits defaulted fields): no such field may exist.
        listOf(PublicProfileDto.serializer().descriptor, SwipeCardDto.serializer().descriptor).forEach { descriptor ->
            val names = (0 until descriptor.elementsCount).map { descriptor.getElementName(it) }
            assertFalse("lookingFor" in names, descriptor.serialName)
            assertFalse("likesFrom" in names, descriptor.serialName)
        }
    }
}
