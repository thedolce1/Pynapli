package com.pynapli.server.messaging

import com.pynapli.shared.network.dto.MessageDeltaType
import java.time.Clock
import java.util.UUID

/**
 * Every messaging realtime delta goes through here, and every recipient set is [recipientsOf] a
 * [ConversationRecord]: callers hand over the conversation, never a bare participant list, so no caller can
 * skip the rules (MC-1, M6). Message pushes reuse the recipients [publishDelta] returns.
 */
internal class MessagingRealtimePublisher(
    private val broadcaster: MessageBroadcaster?,
    private val clock: Clock,
    // The inbox rule (MessagingConversationGuard.isClosedFor): no hint to anyone the conversation is closed for.
    private val conversationGuard: MessagingConversationGuard,
    private val contactBlockVisibility: com.pynapli.server.contactblocks.ContactBlockVisibility? = null,
    // No hint ever goes to someone blocked or unmatched with whoever caused the change (S2-1): the
    // conversation is closed for them, and a hint would still say something happened in it.
    private val blockRepository: com.pynapli.server.safety.BlockRepository? = null,
    private val unmatchLookup: com.pynapli.server.swipe.UnmatchLookup? = null,
) {
    /** Everyone blocked or unmatched with [userId], either way. */
    private suspend fun cutOffFrom(userId: UUID): Set<UUID> = blockRepository?.listBlockedRelatedUserIds(userId).orEmpty() + unmatchLookup?.unmatchedWith(userId).orEmpty()

    /**
     * [actorUserId] is whoever caused the change: no hint goes to a participant the actor hides from
     * ("Hide from people you know"), since that participant is never shown the change. Returns the
     * recipients ([recipientsOf]), whether or not a broadcaster is wired, so a push can follow the same set.
     */
    suspend fun publishDelta(
        type: String,
        conversation: ConversationRecord,
        messageId: UUID? = null,
        statuses: Set<String>,
        actorUserId: UUID? = null,
        // People the change is about, besides the actor: no hint to a recipient any of them hides from.
        subjectUserIds: Collection<UUID> = emptyList(),
        // Narrows the recipients further (read receipts: only people whose plan shows them), actor included.
        audience: Set<UUID>? = null,
        // The membership the inbox rule is judged on, when the change alters it (a leave): default [conversation].
        closureConversation: ConversationRecord = conversation,
    ): List<ConversationParticipantRecord> {
        val recipients =
            recipientsOf(
                conversation = conversation,
                statuses = statuses,
                actorUserId = actorUserId,
                subjectUserIds = subjectUserIds,
                audience = audience,
                closureConversation = closureConversation,
            )
        val activeBroadcaster = broadcaster ?: return recipients
        recipients.forEach { participant ->
            activeBroadcaster.emit(
                MessageRealtimeDelta(
                    recipientUserId = participant.userId,
                    type = type,
                    conversationId = conversation.conversationId,
                    messageId = messageId,
                ),
            )
        }
        return recipients
    }

    /** Typing goes to [recipientIds] (the members whose plan shows typing) under the same rules as [publishDelta]. */
    suspend fun publishTyping(
        conversation: ConversationRecord,
        actor: ConversationParticipantRecord,
        recipientIds: List<UUID>,
        isTyping: Boolean,
    ) {
        val activeBroadcaster = broadcaster ?: return
        if (recipientIds.isEmpty()) return
        val recipients =
            recipientsOf(
                conversation = conversation,
                statuses = MessagingParticipantStatuses.active,
                actorUserId = actor.userId,
                audience = recipientIds.toSet() - actor.userId,
            )
        if (recipients.isEmpty()) return

        val occurredAt = clock.instant()
        val type = if (isTyping) MessageDeltaType.TYPING_STARTED else MessageDeltaType.TYPING_STOPPED
        val expiresAt =
            if (isTyping) {
                occurredAt.plusSeconds(MessagingServiceDefaults.TypingIndicatorTtlSeconds)
            } else {
                null
            }

        recipients.forEach { recipient ->
            activeBroadcaster.emit(
                MessageRealtimeDelta(
                    recipientUserId = recipient.userId,
                    type = type,
                    conversationId = conversation.conversationId,
                    occurredAt = occurredAt,
                    actorUserId = actor.userId,
                    actorDisplayName = actor.displayName,
                    expiresAt = expiresAt,
                ),
            )
        }
    }

    /**
     * Who hears about a change in [conversation]: its members in [statuses] (and in [audience], when given), minus
     * anyone blocked or unmatched with a cause (the actor or a subject), anyone a cause hides from, and (MC-1, M6)
     * anyone the conversation is closed for by the inbox rule, judged on [closureConversation]. The actor is never
     * dropped by the inbox rule: they caused the change and already passed their own guard.
     *
     * Bounded queries: one per cause for the cut-off, one hide check per recipient, one query for the blocks among
     * the members, and the hide/unmatch closure only for a recipient no cause shares the conversation with.
     */
    private suspend fun recipientsOf(
        conversation: ConversationRecord,
        statuses: Set<String>,
        actorUserId: UUID?,
        subjectUserIds: Collection<UUID> = emptyList(),
        audience: Set<UUID>? = null,
        closureConversation: ConversationRecord = conversation,
    ): List<ConversationParticipantRecord> {
        val causes = (listOfNotNull(actorUserId) + subjectUserIds).distinct()
        val cutOff = causes.flatMap { cause -> cutOffFrom(cause) }.toSet()
        val candidates =
            conversation.participants
                .filter { participant -> participant.status in statuses }
                .distinctBy { participant -> participant.userId }
                .filter { participant -> audience == null || participant.userId in audience }
                .filterNot { participant -> participant.userId in cutOff }
                .filterNot { participant ->
                    causes.any { cause -> cause != participant.userId && actorHidesFrom(cause, participant.userId) }
                }
        val judged = candidates.map { it.userId }.filter { it != actorUserId }
        if (judged.isEmpty()) return candidates
        val closed = closedAmong(closureConversation, judged, causes)
        return candidates.filterNot { participant -> participant.userId in closed }
    }

    /**
     * Which of [userIds] [conversation] is closed for (MessagingConversationGuard.isClosedFor). The hide/unmatch half
     * closes it for someone only when every other member hides from them or is unmatched with them, so a cause who
     * is still a member settles it: [recipientsOf] already dropped everyone that cause hides from or is unmatched
     * with, so for the rest that half can't hold and is never looked up (a message send asks nothing more).
     */
    private suspend fun closedAmong(
        conversation: ConversationRecord,
        userIds: List<UUID>,
        causes: List<UUID>,
    ): Set<UUID> {
        val blockClosed = conversationGuard.blockClosedParticipants(conversation)
        val members = conversation.participants.map { it.userId }.toSet()
        return userIds.filterTo(mutableSetOf()) { userId ->
            userId in blockClosed ||
                (causes.none { it != userId && it in members } && conversationGuard.isClosedByAbsence(conversation, userId))
        }
    }

    private suspend fun actorHidesFrom(
        actorUserId: UUID,
        recipientUserId: UUID,
    ): Boolean = contactBlockVisibility?.isHiddenFrom(viewerUserId = recipientUserId, otherUserId = actorUserId) == true
}
