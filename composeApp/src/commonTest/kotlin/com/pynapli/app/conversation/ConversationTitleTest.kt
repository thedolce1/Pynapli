package com.pynapli.app.conversation

import com.pynapli.shared.network.dto.ConversationDetailDto
import com.pynapli.shared.network.dto.ConversationDto
import com.pynapli.shared.network.dto.ConversationParticipantDto
import com.pynapli.shared.network.dto.ConversationParticipantStatus
import kotlin.test.Test
import kotlin.test.assertEquals

class ConversationTitleTest {
    private fun state(
        vararg participants: ConversationParticipantDto,
        titleOverride: String? = null,
    ) = ConversationUiState(
        titleOverride = titleOverride,
        viewerUserId = "noa",
        detail =
            ConversationDetailDto(
                conversation =
                    ConversationDto(
                        conversationId = "c1",
                        kind = "group",
                        origin = "psync",
                        participants = participants.toList(),
                        unreadCount = 0,
                        updatedAt = "2026-12-07T21:00:00Z",
                    ),
                messages = emptyList(),
            ),
    )

    @Test
    fun aGroupHeaderNamesEveryOtherParticipant() {
        val title =
            state(
                ConversationParticipantDto(userId = "maya", displayName = "Maya"),
                ConversationParticipantDto(userId = "alex", displayName = "Alex"),
                ConversationParticipantDto(userId = "noa", displayName = "Noa"),
            ).conversationTitle()
        assertEquals("Maya, Alex", title)
    }

    @Test
    fun aParticipantWhoLeftIsNotNamed() {
        val title =
            state(
                ConversationParticipantDto(userId = "maya", displayName = "Maya", status = ConversationParticipantStatus.LEFT),
                ConversationParticipantDto(userId = "alex", displayName = "Alex"),
                ConversationParticipantDto(userId = "noa", displayName = "Noa"),
            ).conversationTitle()
        assertEquals("Alex", title)
    }

    @Test
    fun withNoOtherVisibleParticipantTheOverrideIsKept() {
        val title =
            state(
                ConversationParticipantDto(userId = "noa", displayName = "Noa"),
                titleOverride = "Maya",
            ).conversationTitle()
        assertEquals("Maya", title)
    }
}
