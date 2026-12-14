package com.pynapli.app.conversation

import com.pynapli.shared.network.dto.ConversationDto
import com.pynapli.shared.network.dto.ConversationParticipantDto
import com.pynapli.shared.network.dto.ConversationParticipantStatus

/**
 * The open conversation's header: every other visible participant's name, as the inbox row shows it
 * ([titleFor]), so a group (a Psync couple group, or a partner brought in) never reads as a 1:1.
 */
internal fun ConversationUiState.conversationTitle(): String {
    val conversation = detail?.conversation
    val hasOther =
        conversation?.participants?.any { participant ->
            participant.status in visibleConversationParticipantStatuses &&
                (viewerUserId == null || participant.userId != viewerUserId)
        } == true
    return (if (hasOther) conversation?.titleFor(viewerUserId) else null)
        ?: titleOverride
        ?: selectedCard?.displayName
        ?: "Conversation"
}

/**
 * The one other person of a 1:1 chat, whom the header avatar and profile icon open. MC-3 (M7): null for a group
 * (the header lists its members instead) and whenever the other seat is not a single active person, so a pending
 * partner invite never makes the header open the viewer's own partner.
 */
internal fun ConversationDto.primaryOtherParticipant(viewerUserId: String?): ConversationParticipantDto? {
    if (kind == "group" || viewerUserId == null) return null
    return participants
        .filter { participant -> participant.userId != viewerUserId && participant.status in visibleConversationParticipantStatuses }
        .singleOrNull()
        ?.takeIf { participant -> participant.status == ConversationParticipantStatus.ACTIVE }
}

internal fun String.conversationOriginLabel(): String =
    when (this) {
        "swipe" -> "MATCH"
        // P-8: a Psync together match's group of the couple and the target.
        "psync" -> "PSYNC MATCH"
        "intro_note" -> "INTRO NOTE"
        else -> "FROM GRID"
    }

internal fun String.conversationUpdatedLabel(): String {
    val time = messageTimeLabel()
    return if (time.isEmpty()) "Thread" else "Updated $time"
}

internal fun String.messageTimeLabel(): String = if (length >= 16 && this[10] == 'T') substring(11, 16) else ""

internal fun String.messageDateKey(): String? = if (length >= 10 && this[4] == '-' && this[7] == '-') substring(0, 10) else null

internal fun String.messageDateLabel(): String {
    val month =
        substringOrNull(5, 7)?.toIntOrNull()?.let { monthIndex ->
            monthNames.getOrNull(monthIndex - 1)
        } ?: return this
    val day = substringOrNull(8, 10)?.trimStart('0')?.ifBlank { "0" } ?: return this
    return "$month $day"
}

private fun String.substringOrNull(
    startIndex: Int,
    endIndex: Int,
): String? = if (length >= endIndex) substring(startIndex, endIndex) else null

private val monthNames =
    listOf(
        "JAN",
        "FEB",
        "MAR",
        "APR",
        "MAY",
        "JUN",
        "JUL",
        "AUG",
        "SEP",
        "OCT",
        "NOV",
        "DEC",
    )

internal fun List<TypingParticipantUi>.typingLabel(): String =
    when (size) {
        1 -> "${first().displayName} is typing"
        2 -> "${this[0].displayName} and ${this[1].displayName} are typing"
        else -> "${first().displayName} and ${size - 1} others are typing"
    }
