package com.pynapli.server.messaging

import com.pynapli.server.contactblocks.ContactBlockVisibility
import com.pynapli.server.safety.BlockRepository
import java.util.UUID

internal class MessagingConversationGuard(
    private val blockRepository: BlockRepository?,
    // "Hide from people you know" (viewer side only): see [isHiddenConversationFor].
    private val contactBlockVisibility: ContactBlockVisibility? = null,
    // Unmatch (S2-1): a conversation in which every other remaining participant is someone the viewer
    // unmatched (or was unmatched by) is hidden and closed for the viewer, exactly like one held only by
    // people hiding from them ([isHiddenConversationFor]). A group that still holds anyone else stays
    // open: the unmatch transaction makes one of the pair leave every group they share
    // (unmatchTransaction), so a third person's live chat is never closed by somebody else's unmatch.
    // Messages stay server-side for reports.
    private val unmatchLookup: com.pynapli.server.swipe.UnmatchLookup? = null,
) {
    suspend fun filterBlockedConversations(
        viewerUserId: UUID,
        conversations: List<ConversationRecord>,
    ): List<ConversationRecord> {
        val blockedRelatedIds = blockRepository?.listBlockedRelatedUserIds(viewerUserId).orEmpty()
        val closedForViewer = closedFor(viewerUserId)
        if (blockedRelatedIds.isEmpty() && closedForViewer.isEmpty()) return conversations

        return conversations.filterNot { conversation ->
            conversation.participants.any { participant ->
                participant.userId != viewerUserId && participant.userId in blockedRelatedIds
            } ||
                conversation.isHiddenConversationFor(viewerUserId, closedForViewer)
        }
    }

    /**
     * Joining a conversation (a partner invited in, or accepting the invite): never into one that holds
     * someone [joiningUserId] unmatched or was unmatched by. Without this an unmatched pair could meet
     * again in a group, since an unmatch closes a conversation only when nobody else is in it.
     */
    suspend fun requireNoUnmatchedParticipant(
        conversation: ConversationRecord,
        joiningUserId: UUID,
        failureCode: String = "MESSAGING_NOT_ALLOWED",
    ) {
        val unmatched = unmatchLookup?.unmatchedWith(joiningUserId).orEmpty()
        if (unmatched.isEmpty()) return
        if (conversation.participants.any { it.userId != joiningUserId && it.userId in unmatched }) {
            throw MessagingException(failureCode)
        }
    }

    suspend fun requireNoDirectBlock(
        viewerUserId: UUID,
        targetUserId: UUID,
    ) {
        if (blockRepository?.isBlockedEitherWay(viewerUserId, targetUserId) == true) {
            throw MessagingException("MESSAGING_NOT_ALLOWED")
        }
        // An unmatched pair can't open (or reopen) a conversation, from the Grid either.
        if (unmatchLookup?.isUnmatched(viewerUserId, targetUserId) == true) {
            throw MessagingException("MESSAGING_NOT_ALLOWED")
        }
        // Someone hiding from the viewer can't be messaged by them (the same refusal as a block or a
        // missing account), and a conversation they opened is never handed to the viewer this way.
        if (contactBlockVisibility?.isHiddenFrom(viewerUserId, targetUserId) == true) {
            throw MessagingException("MESSAGING_NOT_ALLOWED")
        }
    }

    suspend fun requireVisibleToViewer(
        conversation: ConversationRecord,
        viewerUserId: UUID,
        failureCode: String = "CONVERSATION_NOT_FOUND",
    ) {
        if (isClosedFor(conversation, viewerUserId)) throw MessagingException(failureCode)
    }

    /**
     * The inbox rule: [conversation] is closed for [userId] when a block (either way) stands between them and
     * anyone else in it, or when nobody is left in it for them but people hiding from them or unmatched with
     * them. A closed conversation is never listed for them and answers CONVERSATION_NOT_FOUND; MC-1 (M6): it
     * also gets no realtime delta and no push (MessagingRealtimePublisher.recipientsOf applies this rule to
     * every recipient, batched through [blockClosedParticipants] and [isClosedByAbsence]).
     */
    suspend fun isClosedFor(
        conversation: ConversationRecord,
        userId: UUID,
    ): Boolean = conversation.hasBlockedParticipantFor(userId) || isClosedByAbsence(conversation, userId)

    /** MC-1 (M6): the block half of [isClosedFor] for every member of [conversation] at once (one query). */
    suspend fun blockClosedParticipants(conversation: ConversationRecord): Set<UUID> =
        blockRepository?.listUsersBlockedAmong(conversation.participants.map { it.userId }).orEmpty()

    /** The other half of [isClosedFor]: nobody left in [conversation] for [userId] but people hiding from or unmatched with them. */
    suspend fun isClosedByAbsence(
        conversation: ConversationRecord,
        userId: UUID,
    ): Boolean = conversation.isHiddenConversationFor(userId, closedFor(userId))

    suspend fun requireMessagingAllowed(
        conversation: ConversationRecord,
        actorUserId: UUID,
        failureCode: String = "MESSAGING_NOT_ALLOWED",
    ) {
        if (conversation.hasBlockedParticipantFor(actorUserId)) {
            throw MessagingException(failureCode)
        }
        // The viewer can't act in a conversation that doesn't exist for them.
        if (conversation.isHiddenConversationFor(actorUserId, closedFor(actorUserId))) {
            throw MessagingException("CONVERSATION_NOT_FOUND")
        }
    }

    /**
     * For calls that otherwise write before loading anything (read mark, timer): load the conversation
     * first and refuse it when it is closed for the viewer (a block, or nobody left in it but people
     * hiding from them or unmatched with them), so nothing they do there can reach those people (a
     * read mark would show as "read"). A conversation the viewer can't load is left to the write,
     * which answers CONVERSATION_NOT_FOUND itself.
     */
    suspend fun requireOpenConversation(
        repository: MessagingRepository,
        viewerUserId: UUID,
        conversationId: UUID,
        failureCode: String = "CONVERSATION_NOT_FOUND",
    ) {
        val conversation = repository.getConversationDetail(viewerUserId, conversationId, limit = 1)?.conversation ?: return
        requireVisibleToViewer(conversation, viewerUserId, failureCode)
    }

    /** A block with anyone else in the conversation closes it for [userId] (blocks are stronger than unmatches). */
    suspend fun ConversationRecord.hasBlockedParticipantFor(userId: UUID): Boolean {
        val repository = blockRepository ?: return false
        return participants.any { participant ->
            participant.userId != userId && repository.isBlockedEitherWay(userId, participant.userId)
        }
    }

    suspend fun hiddenFrom(viewerUserId: UUID): Set<UUID> = contactBlockVisibility?.hiddenFrom(viewerUserId).orEmpty()

    /**
     * Whoever closes a conversation for [viewerUserId] when they are all that is left in it: people
     * hiding from the viewer, and people the viewer unmatched or was unmatched by.
     */
    suspend fun closedFor(viewerUserId: UUID): Set<UUID> = hiddenFrom(viewerUserId) + unmatchLookup?.unmatchedWith(viewerUserId).orEmpty()

    suspend fun noteActToward(
        actorUserId: UUID,
        targetUserId: UUID,
    ) {
        contactBlockVisibility?.noteActToward(actorUserId, targetUserId)
    }
}

/**
 * A conversation that, for [viewerUserId], holds nobody but people hiding from them: the direct
 * conversation someone hiding from the viewer opened with them (it can't become a group: only the
 * viewer could approve a third person). It is never listed for the viewer and every call on it is
 * CONVERSATION_NOT_FOUND, exactly like a conversation that doesn't exist.
 */
internal fun ConversationRecord.isHiddenConversationFor(
    viewerUserId: UUID,
    hiddenFromViewer: Set<UUID>,
): Boolean = isConversationHiddenFor(participants.map { it.userId }.filter { it != viewerUserId }, hiddenFromViewer)

/**
 * The rule behind [isHiddenConversationFor] for callers that hold only participant ids ("Met in
 * person"): [otherParticipantIds] are the viewer's current co-participants (active or invited, not
 * left: the rows [loadConversation] holds) without the viewer.
 */
internal fun isConversationHiddenFor(
    otherParticipantIds: Collection<UUID>,
    hiddenFromViewer: Set<UUID>,
): Boolean {
    if (hiddenFromViewer.isEmpty()) return false
    return otherParticipantIds.isNotEmpty() && otherParticipantIds.all { it in hiddenFromViewer }
}

/**
 * What the viewer sees of a conversation that also holds someone hiding from them (a group joined
 * later): those people are left out of the participants and of every partner invite naming them.
 * Their messages are left out by the SQL (MessagingRepository with contact block tokens).
 */
internal fun ConversationRecord.withoutHiddenPeople(hiddenFromViewer: Set<UUID>): ConversationRecord {
    if (hiddenFromViewer.isEmpty()) return this
    val visibleInvites =
        partnerInvites.filterNot { it.inviterUserId in hiddenFromViewer || it.invitedPartnerUserId in hiddenFromViewer }
    return copy(
        participants =
            participants
                .filterNot { it.userId in hiddenFromViewer }
                .map { if (it.invitedByUserId in hiddenFromViewer) it.copy(invitedByUserId = null) else it },
        partnerInvite =
            partnerInvite?.takeUnless { it.inviterUserId in hiddenFromViewer || it.invitedPartnerUserId in hiddenFromViewer }
                ?: visibleInvites.firstOrNull().takeIf { partnerInvite != null },
        partnerInvites = visibleInvites,
    )
}
