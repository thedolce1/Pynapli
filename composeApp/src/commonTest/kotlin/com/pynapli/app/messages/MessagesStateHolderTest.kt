package com.pynapli.app.messages

import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.ConversationDetailDto
import com.pynapli.shared.network.dto.ConversationDto
import com.pynapli.shared.network.dto.ConversationListResponseDto
import com.pynapli.shared.network.dto.ConversationParticipantDto
import com.pynapli.shared.network.dto.ConversationParticipantStatus
import com.pynapli.shared.network.dto.ConversationPartnerInviteResponseDto
import com.pynapli.shared.network.dto.PartnerChatInviteDto
import com.pynapli.shared.network.dto.PartnerChatInviteStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MessagesStateHolderTest {
    @Test
    fun olderThreadsLoadPageByPageAndARefreshKeepsThePagesAlreadyLoaded() =
        runTest {
            val page1 = listOf(conversation("c1", ConversationParticipantStatus.ACTIVE, updatedAt = "2026-05-03T00:00:00Z"))
            val page2 = listOf(conversation("c2", ConversationParticipantStatus.ACTIVE, updatedAt = "2026-05-02T00:00:00Z"))
            val repository = FakeMessagesRepository(page1)
            repository.firstPageCursor = "after-c1"
            repository.pagesAfter = mapOf("after-c1" to ConversationListResponseDto(items = page2, nextCursor = null))
            val holder = MessagesStateHolder(repository)

            holder.load()
            assertEquals("after-c1", holder.state.value.nextCursor)
            holder.loadMore()
            assertEquals(
                listOf("c1", "c2"),
                holder.state.value.conversations
                    .map { it.conversationId },
            )
            assertEquals(null, holder.state.value.nextCursor)

            // A new message bumps a fresh thread to the top; the second page must not vanish.
            repository.listResult = listOf(conversation("c0", ConversationParticipantStatus.ACTIVE, updatedAt = "2026-05-04T00:00:00Z"))
            holder.refreshSilently()
            assertEquals(
                listOf("c0", "c1", "c2"),
                holder.state.value.conversations
                    .map { it.conversationId },
            )
        }

    @Test
    fun unmatchOnPageTwoRemovesRow() =
        runTest {
            // MC-4 (M20): a refresh keeps older pages, so a chat that ended on page two must leave locally.
            val page1 = listOf(conversation("c1", ConversationParticipantStatus.ACTIVE, updatedAt = "2026-05-03T00:00:00Z"))
            val page2 = listOf(conversation("c2", ConversationParticipantStatus.ACTIVE, updatedAt = "2026-05-02T00:00:00Z"))
            val repository = FakeMessagesRepository(page1)
            repository.firstPageCursor = "after-c1"
            repository.pagesAfter = mapOf("after-c1" to ConversationListResponseDto(items = page2, nextCursor = null))
            val holder = MessagesStateHolder(repository)
            holder.load()
            holder.loadMore()

            holder.removeConversationLocal("c2")
            holder.refreshSilently()

            assertEquals(
                listOf("c1"),
                holder.state.value.conversations
                    .map { it.conversationId },
            )
        }

    @Test
    fun aBlockedPersonsChatsLeaveFromEveryPageGroupsIncluded() =
        runTest {
            // MC-4 (M20): a block from a profile sheet ends every chat with them, a group they are in too.
            val withMaya = conversation("c1", ConversationParticipantStatus.ACTIVE, updatedAt = "2026-05-03T00:00:00Z")
            val withJo =
                withMaya.copy(
                    conversationId = "c2",
                    kind = "direct",
                    participants = listOf(ConversationParticipantDto("viewer", "You"), ConversationParticipantDto("jo", "Jo")),
                )
            val groupWithMaya =
                withMaya.copy(
                    conversationId = "c3",
                    participants = withMaya.participants + ConversationParticipantDto("jo", "Jo"),
                    updatedAt = "2026-05-01T00:00:00Z",
                )
            val repository = FakeMessagesRepository(listOf(withMaya, withJo))
            repository.firstPageCursor = "after-c2"
            repository.pagesAfter = mapOf("after-c2" to ConversationListResponseDto(items = listOf(groupWithMaya), nextCursor = null))
            val holder = MessagesStateHolder(repository)
            holder.load()
            holder.loadMore()

            holder.removeConversationsWith("maya")

            assertEquals(
                listOf("c2"),
                holder.state.value.conversations
                    .map { it.conversationId },
            )
        }

    @Test
    fun openConversationNeverBanners() {
        // MC-4 (M10): the inbox refetch can land before the open chat's read mark; the chat on screen never banners.
        val open = conversation("open", ConversationParticipantStatus.ACTIVE).copy(unreadCount = 1)
        val other = conversation("other", ConversationParticipantStatus.ACTIVE).copy(unreadCount = 2)
        val baseline = mapOf("open" to 0, "other" to 2)

        assertEquals(null, MessagesUiState(conversations = listOf(open, other)).bannerConversation(baseline, openConversationId = "open"))
        assertEquals(open, MessagesUiState(conversations = listOf(open, other)).bannerConversation(baseline, openConversationId = null))
        val otherRose = other.copy(unreadCount = 3)
        assertEquals(otherRose, MessagesUiState(conversations = listOf(open, otherRose)).bannerConversation(baseline, "open"))
    }

    @Test
    fun aQuietRefreshMarksItsPageNotToAnnounce() =
        runTest {
            // MC-4 (M10): the resume and reconnect refetches re-baseline the message banner instead of announcing.
            val repository = FakeMessagesRepository(listOf(conversation("c1", ConversationParticipantStatus.ACTIVE)))
            val holder = MessagesStateHolder(repository)

            holder.refreshSilently(announce = false)
            assertFalse(holder.state.value.announceUnread)

            holder.refreshSilently()
            assertTrue(holder.state.value.announceUnread)
        }

    @Test
    fun aQuietRefreshQueuedBehindALoudOneKeepsTheTrailingRunQuiet() =
        runTest {
            val repository = FakeMessagesRepository(listOf(conversation("c1", ConversationParticipantStatus.ACTIVE)))
            val gate = CompletableDeferred<Unit>()
            repository.nextListGate = gate
            val holder = MessagesStateHolder(repository)

            val first = launch { holder.refreshSilently() }
            runCurrent()
            holder.refreshSilently(announce = false)
            gate.complete(Unit)
            first.join()

            assertEquals(2, repository.listCalls)
            assertFalse(holder.state.value.announceUnread)
        }

    @Test
    fun aRefreshRequestedWhileOneIsInFlightRunsOnceMoreAfterIt() =
        runTest {
            val stale = listOf(conversation("c1", ConversationParticipantStatus.ACTIVE))
            val repository = FakeMessagesRepository(stale)
            val gate = CompletableDeferred<Unit>()
            repository.nextListGate = gate
            val holder = MessagesStateHolder(repository)

            // The first fetch is served (stale) and then held in flight...
            val first = launch { holder.refreshSilently() }
            runCurrent()
            assertEquals(1, repository.listCalls)

            // ...when a new message lands and its delta asks for another refresh.
            repository.listResult = listOf(conversation("c0", ConversationParticipantStatus.ACTIVE), stale.single())
            holder.refreshSilently()
            gate.complete(Unit)
            first.join()

            assertEquals(2, repository.listCalls)
            assertEquals(
                listOf("c0", "c1"),
                holder.state.value.conversations
                    .map { it.conversationId },
            )
        }

    @Test
    fun aLoudLoadQueuedBehindASilentRefreshStillSurfacesItsError() =
        runTest {
            val repository = FakeMessagesRepository(listOf(conversation("c1", ConversationParticipantStatus.ACTIVE)))
            val holder = MessagesStateHolder(repository)
            holder.load()

            val gate = CompletableDeferred<Unit>()
            repository.nextListGate = gate
            val silent = launch { holder.refreshSilently() }
            runCurrent()
            repository.listFailure = AppError(code = "NETWORK", message = "Offline")
            holder.load()
            gate.complete(Unit)
            silent.join()

            assertEquals(3, repository.listCalls)
            assertEquals("Offline", holder.state.value.errorMessage)
            assertFalse(holder.state.value.isLoading)
        }

    @Test
    fun aQueuedSilentRefreshDoesNotSurfaceErrors() =
        runTest {
            val repository = FakeMessagesRepository(listOf(conversation("c1", ConversationParticipantStatus.ACTIVE)))
            val holder = MessagesStateHolder(repository)
            holder.load()

            val gate = CompletableDeferred<Unit>()
            repository.nextListGate = gate
            val silent = launch { holder.refreshSilently() }
            runCurrent()
            repository.listFailure = AppError(code = "NETWORK", message = "Offline")
            holder.refreshSilently()
            gate.complete(Unit)
            silent.join()

            assertEquals(3, repository.listCalls)
            assertEquals(null, holder.state.value.errorMessage)
            assertFalse(holder.state.value.isLoading)
        }

    @Test
    fun partnerChatInvitesOnlyReturnsInvitedViewerConversations() {
        val invited = conversation("invited", viewerStatus = ConversationParticipantStatus.INVITED)
        val active = conversation("active", viewerStatus = ConversationParticipantStatus.ACTIVE)

        val invites = MessagesUiState(conversations = listOf(invited, active)).partnerChatInvites("viewer")

        assertEquals(listOf(invited), invites)
    }

    @Test
    fun acceptPartnerInviteUpdatesConversationStatus() =
        runTest {
            val repository =
                FakeMessagesRepository(
                    conversations = listOf(conversation("conversation-1", viewerStatus = ConversationParticipantStatus.INVITED)),
                )
            val stateHolder = MessagesStateHolder(repository)
            stateHolder.load()

            repository.acceptResult =
                AppResult.Success(
                    ConversationDetailDto(
                        conversation = conversation("conversation-1", viewerStatus = ConversationParticipantStatus.ACTIVE),
                        messages = emptyList(),
                    ),
                )
            stateHolder.acceptPartnerInvite("conversation-1")

            val updated =
                stateHolder.state.value.conversations
                    .single()
            assertEquals(ConversationParticipantStatus.ACTIVE, updated.viewerStatus())
            assertFalse("conversation-1" in stateHolder.state.value.mutatingPartnerInviteConversationIds)
        }

    @Test
    fun declinePartnerInviteRemovesConversation() =
        runTest {
            val repository =
                FakeMessagesRepository(
                    conversations = listOf(conversation("conversation-1", viewerStatus = ConversationParticipantStatus.INVITED)),
                )
            val stateHolder = MessagesStateHolder(repository)
            stateHolder.load()

            stateHolder.declinePartnerInvite("conversation-1", viewerUserId = "viewer")

            assertEquals(emptyList(), stateHolder.state.value.conversations)
            assertFalse("conversation-1" in stateHolder.state.value.mutatingPartnerInviteConversationIds)
        }

    @Test
    fun declineThirdPartyApprovalRefreshesThreadInsteadOfRemovingIt() =
        runTest {
            val pending =
                conversation(
                    conversationId = "conversation-1",
                    viewerStatus = ConversationParticipantStatus.ACTIVE,
                    partnerInvite =
                        PartnerChatInviteDto(
                            inviteId = "invite-1",
                            inviterUserId = "partner-owner",
                            invitedPartnerUserId = "partner",
                            thirdPartyStatus = PartnerChatInviteStatus.PENDING,
                            partnerStatus = PartnerChatInviteStatus.ACCEPTED,
                            createdAt = "2026-05-01T17:30:00Z",
                        ),
                )
            val afterDecline = pending.copy(partnerInvite = null)
            val repository =
                FakeMessagesRepository(conversations = listOf(pending)).apply {
                    onDecline = { listResult = listOf(afterDecline) }
                }
            val stateHolder = MessagesStateHolder(repository)
            stateHolder.load()

            stateHolder.declinePartnerInvite("conversation-1", viewerUserId = "viewer")

            assertEquals(listOf(afterDecline), stateHolder.state.value.conversations)
            assertFalse("conversation-1" in stateHolder.state.value.mutatingPartnerInviteConversationIds)
        }

    // MC-6: a pull to refresh flags itself while it runs (not isLoading, so the list never blanks), keeps the list, and
    // a failure reaches the inbox banner (M16) instead of being swallowed like a background refresh's.
    @Test
    fun pullToRefreshFlagsWhileRunningAndSurfacesItsError() =
        runTest {
            val repository = FakeMessagesRepository(listOf(conversation("c1", ConversationParticipantStatus.ACTIVE)))
            val holder = MessagesStateHolder(repository)
            holder.load()

            val gate = CompletableDeferred<Unit>()
            repository.nextListGate = gate
            repository.listFailure = AppError("NETWORK_ERROR", "Check your connection.")
            val pulling = launch { holder.pullToRefresh() }
            runCurrent()
            assertTrue(holder.state.value.isPullRefreshing)
            assertFalse(holder.state.value.isLoading)
            assertEquals(
                listOf("c1"),
                holder.state.value.conversations
                    .map { it.conversationId },
            )

            gate.complete(Unit)
            pulling.join()
            assertFalse(holder.state.value.isPullRefreshing)
            assertEquals("Check your connection.", holder.state.value.errorMessage)
            assertEquals(
                listOf("c1"),
                holder.state.value.conversations
                    .map { it.conversationId },
            )
        }

    // MC-6 review: sign-out empties the inbox, so the next account's tab title and app badge never start from the last
    // one's unread count, and a fetch for the account that left never lands after it.
    @Test
    fun signOutClearsTheUnreadCountBehindTheTabTitle() =
        runTest {
            val repository = FakeMessagesRepository(listOf(conversation("c1", ConversationParticipantStatus.ACTIVE).copy(unreadCount = 4)))
            val holder = MessagesStateHolder(repository)
            holder.load()
            assertEquals(4, holder.state.value.unreadCount)

            val gate = CompletableDeferred<Unit>()
            repository.nextListGate = gate
            val lateRefresh = launch { holder.refreshSilently() }
            runCurrent()
            holder.clearForSignOut()

            val signedIn = MutableStateFlow(true)
            val unread = holder.state.map { it.unreadCount }
            assertEquals("Pynapli", unreadTabTitle(unreadBadgeCount(signedIn, unread).first()))

            gate.complete(Unit)
            lateRefresh.join()
            assertEquals(0, holder.state.value.unreadCount, "the old account's fetch never lands")
            assertTrue(
                holder.state.value.conversations
                    .isEmpty(),
            )
            assertEquals("Pynapli", unreadTabTitle(unreadBadgeCount(signedIn, unread).first()))
        }
}

private class FakeMessagesRepository(
    conversations: List<ConversationDto>,
) : MessagesRepository {
    var listResult: List<ConversationDto> = conversations
    var onDecline: () -> Unit = {}
    var acceptResult: AppResult<ConversationDetailDto> =
        AppResult.Success(
            ConversationDetailDto(conversation = conversations.first(), messages = emptyList()),
        )
    var declineResult: AppResult<ConversationPartnerInviteResponseDto> =
        AppResult.Success(
            ConversationPartnerInviteResponseDto(status = ConversationParticipantStatus.DECLINED),
        )

    var firstPageCursor: String? = null
    var pagesAfter: Map<String, ConversationListResponseDto> = emptyMap()

    var listCalls = 0

    /** When set, the next listConversations() is served immediately but held until this completes. */
    var nextListGate: CompletableDeferred<Unit>? = null
    var listFailure: AppError? = null

    override suspend fun listConversations(): AppResult<ConversationListResponseDto> {
        listCalls += 1
        val failure = listFailure
        val served: AppResult<ConversationListResponseDto> =
            if (failure != null) {
                AppResult.Failure(failure)
            } else {
                AppResult.Success(ConversationListResponseDto(items = listResult, nextCursor = firstPageCursor))
            }
        nextListGate?.let { gate ->
            nextListGate = null
            gate.await()
        }
        return served
    }

    override suspend fun listConversationsAfter(cursor: String): AppResult<ConversationListResponseDto> = AppResult.Success(pagesAfter.getValue(cursor))

    override suspend fun acceptPartnerInvite(
        conversationId: String,
        inviteId: String?,
    ): AppResult<ConversationDetailDto> = acceptResult

    override suspend fun declinePartnerInvite(
        conversationId: String,
        inviteId: String?,
    ): AppResult<ConversationPartnerInviteResponseDto> {
        onDecline()
        return declineResult
    }
}

private fun conversation(
    conversationId: String,
    viewerStatus: String,
    partnerInvite: PartnerChatInviteDto? = null,
    updatedAt: String = "2026-05-01T17:30:00Z",
): ConversationDto =
    ConversationDto(
        conversationId = conversationId,
        kind = "group",
        origin = "grid",
        participants =
            listOf(
                ConversationParticipantDto(
                    userId = "viewer",
                    displayName = "You",
                    status = viewerStatus,
                    invitedByUserId = if (viewerStatus == ConversationParticipantStatus.INVITED) "partner" else null,
                ),
                ConversationParticipantDto(
                    userId = "maya",
                    displayName = "Maya",
                    status = ConversationParticipantStatus.ACTIVE,
                ),
            ),
        unreadCount = 0,
        updatedAt = updatedAt,
        partnerInvite = partnerInvite,
    )

private fun ConversationDto.viewerStatus(): String? = participants.firstOrNull { it.userId == "viewer" }?.status
