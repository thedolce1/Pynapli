package com.pynapli.app.conversation

import com.pynapli.shared.network.dto.ConversationDetailDto
import com.pynapli.shared.network.dto.ConversationDto
import com.pynapli.shared.network.dto.ConversationParticipantDto
import com.pynapli.shared.network.dto.ConversationParticipantStatus
import com.pynapli.shared.network.dto.MessageDto
import com.pynapli.shared.network.dto.MessageType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ConversationThreadRowsTest {
    @Test
    fun dayDividerPrecedesFirstMessageOfEachDay() {
        val rows =
            listOf(
                message("m1", "2026-05-21T10:00:00Z"),
                message("m2", "2026-05-21T11:00:00Z"),
                message("m3", "2026-05-22T09:00:00Z"),
            ).toThreadRows()

        assertEquals(
            listOf("day-m1", "message-m1", "message-m2", "day-m3", "message-m3"),
            rows.map { it.key },
        )
    }

    // A keyed LazyColumn throws on a duplicate key, so keys must stay unique even when a day
    // reappears (out-of-order input).
    @Test
    fun rowKeysStayUniqueWhenADayReappears() {
        val rows =
            listOf(
                message("m1", "2026-05-21T10:00:00Z"),
                message("m2", "2026-05-22T09:00:00Z"),
                message("m3", "2026-05-21T12:00:00Z"),
            ).toThreadRows()

        val keys = rows.map { it.key }
        assertEquals(keys.size, keys.toSet().size, "duplicate keys: $keys")
    }

    @Test
    fun appendingAnAlreadyPresentMessageReplacesItInsteadOfDuplicating() {
        val sent = message("m1", "2026-05-21T10:00:00Z")
        val detail = ConversationDetailDto(conversation = conversation(), messages = listOf(sent))

        val appended = detail.withAppendedMessage(sent.copy(deliveryStatus = "read"))

        assertEquals(listOf("m1"), appended.messages.map { it.messageId })
        assertEquals("read", appended.messages.single().deliveryStatus)
    }

    // MC-3 (M3): a group labels only the first incoming bubble of each run; the viewer's own message, a system
    // notice and a new day each end a run, and a 1:1 never labels.
    @Test
    fun groupRunsCarrySenderLabelOnFirstBubbleOnly() {
        val messages =
            listOf(
                message("m1", "2026-05-21T10:00:00Z", sender = "mira"),
                message("m2", "2026-05-21T10:01:00Z", sender = "mira"),
                message("m3", "2026-05-21T10:02:00Z", sender = "alex"),
                message("m4", "2026-05-21T10:03:00Z", sender = "viewer"),
                message("m5", "2026-05-21T10:04:00Z", sender = "alex"),
                message("m6", "2026-05-21T10:05:00Z", sender = "alex", type = MessageType.SYSTEM),
                message("m7", "2026-05-21T10:06:00Z", sender = "alex"),
                message("m8", "2026-05-22T09:00:00Z", sender = "alex"),
            )

        fun labelled(rows: List<ThreadRow>): List<String> =
            rows.filterIsInstance<ThreadRow.Message>().filter { it.showSenderLabel }.map { it.message.messageId }

        assertEquals(listOf("m1", "m3", "m5", "m7", "m8"), labelled(messages.toThreadRows("viewer", isGroup = true)))
        assertEquals(emptyList<String>(), labelled(messages.toThreadRows("viewer", isGroup = false)))
    }

    // MC-3 (M7): a 1:1 header opens the single active other person, even beside a pending partner invite; a
    // group header opens nobody directly (it lists its members).
    @Test
    fun primaryOtherParticipantIsTheActiveOtherOfADirectChatAndNullForAGroup() {
        val participants =
            listOf(
                ConversationParticipantDto("viewer", "You"),
                ConversationParticipantDto("mira", "Mira"),
                ConversationParticipantDto("partner", "Partner", status = ConversationParticipantStatus.INVITED),
            )
        val direct = conversation().copy(participants = participants)

        assertEquals("mira", direct.primaryOtherParticipant("viewer")?.userId)
        assertEquals("viewer", direct.primaryOtherParticipant("mira")?.userId)
        assertNull(direct.primaryOtherParticipant("partner"))
        assertNull(direct.copy(kind = "group").primaryOtherParticipant("viewer"))
    }
}

private fun message(
    messageId: String,
    createdAt: String,
    sender: String = "maya",
    type: String = MessageType.USER,
): MessageDto =
    MessageDto(
        messageId = messageId,
        conversationId = "conversation-1",
        senderUserId = sender,
        messageType = type,
        body = "hello",
        createdAt = createdAt,
        status = "visible",
        deliveryStatus = "sent",
    )

private fun conversation(): ConversationDto =
    ConversationDto(
        conversationId = "conversation-1",
        kind = "direct",
        origin = "grid",
        participants = emptyList(),
        unreadCount = 0,
        updatedAt = "2026-05-21T10:00:00Z",
    )
