package com.pynapli.server.messaging

import com.pynapli.shared.network.dto.ConversationParticipantStatus

internal object MessagingServiceDefaults {
    const val MessagePageLimit = 50
    const val MaxMessagePageLimit = 100
    const val ThreadLimit = 50
    const val TypingIndicatorTtlSeconds = 6L

    // The origins a client may open a direct conversation with. `psync` is server-made only. MC-7 (P1): the
    // retired `intro_note` is refused here (INVALID_CONVERSATION_ORIGIN); the V164 CHECK still lists it, unused.
    val origins = setOf("grid", "swipe")
}

internal object MessagingParticipantStatuses {
    val active = setOf(ConversationParticipantStatus.ACTIVE)
    val visible =
        setOf(
            ConversationParticipantStatus.ACTIVE,
            ConversationParticipantStatus.INVITED,
        )
}
