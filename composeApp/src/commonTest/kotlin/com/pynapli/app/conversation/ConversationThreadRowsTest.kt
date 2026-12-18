package com.pynapli.app.conversation

import com.pynapli.shared.network.dto.ConversationDetailDto
import com.pynapli.shared.network.dto.ConversationDto
import com.pynapli.shared.network.dto.ConversationParticipantDto
import com.pynapli.shared.network.dto.ConversationParticipantStatus
import com.pynapli.shared.network.dto.MessageDto
import com.pynapli.shared.network.dto.MessageType
import kotlinx.datetime.TimeZone
import kotlinx.datetime.UtcOffset
import kotlinx.datetime.asTimeZone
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
            ).toThreadRows(zone = utc, nowMillis = NOW_MILLIS)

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
            ).toThreadRows(zone = utc, nowMillis = NOW_MILLIS)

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

        fun labelled(rows: List<ThreadRow>): List<String> = rows.filterIsInstance<ThreadRow.Message>().filter { it.showSenderLabel }.map { it.message.messageId }

        val group = messages.toThreadRows("viewer", isGroup = true, zone = utc, nowMillis = NOW_MILLIS)
        val direct = messages.toThreadRows("viewer", isGroup = false, zone = utc, nowMillis = NOW_MILLIS)
        assertEquals(listOf("m1", "m3", "m5", "m7", "m8"), labelled(group))
        assertEquals(emptyList<String>(), labelled(direct))
    }

    // MC-6 (M12): the day dividers follow the viewer's local calendar, not UTC. At UTC-5 a 23:30Z message and a 01:00Z
    // one the next UTC day are the same local evening (one divider); in UTC they are two days.
    @Test
    fun dayDividerUsesLocalDate() {
        val messages =
            listOf(
                message("m1", "2026-05-21T23:30:00Z"),
                message("m2", "2026-05-22T01:00:00Z"),
                message("m3", "2026-05-22T06:00:00Z"),
            )
        val utcMinusFive = UtcOffset(hours = -5).asTimeZone()

        val local = messages.toThreadRows(zone = utcMinusFive, nowMillis = NOW_MILLIS)
        assertEquals(listOf("day-m1", "message-m1", "message-m2", "day-m3", "message-m3"), local.map { it.key })
        assertEquals(listOf("MAY 21", "MAY 22"), local.filterIsInstance<ThreadRow.Day>().map { it.label })
        val inUtc = messages.toThreadRows(zone = utc, nowMillis = NOW_MILLIS)
        assertEquals(listOf("day-m1", "day-m2"), inUtc.filterIsInstance<ThreadRow.Day>().map { it.key })
        assertEquals("18:30", "2026-05-21T23:30:00Z".messageTimeLabel(utcMinusFive))
        assertEquals("23:30", "2026-05-21T23:30:00Z".messageTimeLabel(utc))
    }

    // MC-6 (M12): today and yesterday read as words; an older day this year as "MAY 21"; another year adds the year.
    @Test
    fun dayLabelsSayTodayAndYesterday() {
        val messages =
            listOf(
                message("old", "2025-12-30T12:00:00Z"),
                message("may", "2026-05-21T12:00:00Z"),
                message("yesterday", "2026-06-09T12:00:00Z"),
                message("today", "2026-06-10T08:00:00Z"),
            )

        val rows = messages.toThreadRows(zone = utc, nowMillis = NOW_MILLIS)
        val labels = rows.filterIsInstance<ThreadRow.Day>().map { it.label }

        assertEquals(listOf("DEC 30, 2025", "MAY 21", "Yesterday", "Today"), labels)
    }

    // MC-6 (M12): an open chat relabels its dividers at the viewer's next local midnight, in their own zone.
    @Test
    fun theNextLocalDayStartsAtLocalMidnight() {
        val hour = 60L * 60L * 1000L
        assertEquals(12 * hour, millisUntilNextLocalDay(NOW_MILLIS, utc))
        assertEquals(17 * hour, millisUntilNextLocalDay(NOW_MILLIS, UtcOffset(hours = -5).asTimeZone()))
        assertEquals(1L, millisUntilNextLocalDay(NOW_MILLIS + 12 * hour - 1, utc))
        assertEquals(24 * hour, millisUntilNextLocalDay(NOW_MILLIS + 12 * hour, utc))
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

private val utc = TimeZone.UTC

// 2026-06-10T12:00:00Z: "today" for the label tests.
private const val NOW_MILLIS = 1_781_092_800_000L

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
