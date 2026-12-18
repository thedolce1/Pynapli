package com.pynapli.shared.network.dto

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

/** MC-7 (P1): a conversation's origin is an open string, so a retired or newer value never fails the inbox decode. */
class ConversationOriginDtosTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun retiredAndUnknownOriginsDecode() {
        listOf("intro_note", "event_thread").forEach { origin ->
            val page =
                json.decodeFromString(
                    ConversationListResponseDto.serializer(),
                    """
                    {"items":[{"conversationId":"c1","kind":"direct","origin":"$origin","participants":[],
                     "unreadCount":0,"updatedAt":"2026-12-17T10:00:00Z"}]}
                    """.trimIndent(),
                )

            assertEquals(origin, page.items.single().origin)
        }
    }
}
