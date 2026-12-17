package com.pynapli.app.conversation

import com.pynapli.shared.network.dto.ConversationDetailDto
import com.pynapli.shared.network.dto.ConversationDto
import com.pynapli.shared.network.dto.ConversationParticipantDto
import kotlin.test.Test
import kotlin.test.assertEquals

class ConversationTypingCoordinatorTest {
    /**
     * MC-5 (M25): the typing indicator lasts its TTL from when the delta arrives, on the device's own clock. The server
     * no longer sends a time to compare with that clock, so a device minutes off can neither hide it at once nor keep
     * it up long after the other person stopped.
     */
    @Test
    fun ignoresServerClock() {
        // A device clock far from the server's (a year off), which the old server-`expiresAt` comparison got wrong.
        var deviceNow = 1_800_000_000_000L
        val state = TypingTestState(openConversationState())
        val coordinator =
            ConversationTypingCoordinator(
                repository = SampleConversationRepository(),
                state = state,
                nowMillis = { deviceNow },
            )

        coordinator.applyTypingStarted(conversationId = "conversation-1", actorUserId = "target", actorDisplayName = "Maya")

        assertEquals(listOf(deviceNow + TYPING_INDICATOR_TTL_MS), state.current.typingParticipants.map { it.expiresAtMillis })
        coordinator.clearExpiredTypingIndicators(deviceNow + TYPING_INDICATOR_TTL_MS - 1)
        assertEquals(listOf("Maya"), state.current.typingParticipants.map { it.displayName }, "still up inside the TTL")
        deviceNow += TYPING_INDICATOR_TTL_MS
        coordinator.clearExpiredTypingIndicators()
        assertEquals(emptyList(), state.current.typingParticipants, "gone once the TTL ran out on the device clock")
    }

    private fun openConversationState(): ConversationUiState =
        ConversationUiState(
            viewerUserId = "viewer",
            detail =
                ConversationDetailDto(
                    conversation =
                        ConversationDto(
                            conversationId = "conversation-1",
                            kind = "direct",
                            origin = "grid",
                            participants =
                                listOf(
                                    ConversationParticipantDto("viewer", "You"),
                                    ConversationParticipantDto("target", "Maya"),
                                ),
                            lastMessage = null,
                            unreadCount = 0,
                            updatedAt = "2026-05-22T18:00:00Z",
                        ),
                    messages = emptyList(),
                ),
        )
}

private class TypingTestState(
    initial: ConversationUiState,
) : ConversationStateAccess {
    private var value: ConversationUiState = initial

    override val current: ConversationUiState get() = value

    override fun update(transform: (ConversationUiState) -> ConversationUiState) {
        value = transform(value)
    }

    override fun set(value: ConversationUiState) {
        this.value = value
    }
}
