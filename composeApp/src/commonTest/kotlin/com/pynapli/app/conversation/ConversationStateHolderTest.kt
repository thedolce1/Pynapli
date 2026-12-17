package com.pynapli.app.conversation

import com.pynapli.app.messages.MessagesRepository
import com.pynapli.app.messages.MessagesStateHolder
import com.pynapli.app.messages.applyMessageDelta
import com.pynapli.app.profile.ProfileDetailStateHolder
import com.pynapli.app.profile.SamplePublicProfileRepository
import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.ViewOncePhotoBytes
import com.pynapli.shared.network.dto.ConversationBringPartnerDto
import com.pynapli.shared.network.dto.ConversationDetailDto
import com.pynapli.shared.network.dto.ConversationDto
import com.pynapli.shared.network.dto.ConversationListResponseDto
import com.pynapli.shared.network.dto.ConversationParticipantDto
import com.pynapli.shared.network.dto.ConversationParticipantStatus
import com.pynapli.shared.network.dto.ConversationPartnerInviteResponseDto
import com.pynapli.shared.network.dto.ConversationPartnerOffersDto
import com.pynapli.shared.network.dto.MatchDto
import com.pynapli.shared.network.dto.MessageDeltaDto
import com.pynapli.shared.network.dto.MessageDeltaType
import com.pynapli.shared.network.dto.MessageDto
import com.pynapli.shared.network.dto.PartnerChatInviteDto
import com.pynapli.shared.network.dto.PartnerChatInviteStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConversationStateHolderTest {
    @Test
    fun failedBubbleRetriesWithSameKey() =
        runTest {
            val repository = FakeConversationRepository()
            // First send fails, retry succeeds; a later fresh send succeeds too.
            repository.sendResults.addLast(AppResult.Failure(AppError("RATE_LIMITED", "Slow down.")))
            repository.sendResults.addLast(AppResult.Success(message(senderUserId = "viewer", messageId = "m-1")))
            repository.sendResults.addLast(AppResult.Success(message(senderUserId = "viewer", messageId = "m-2")))

            val keys = ArrayDeque(listOf("key-A", "key-B"))
            val stateHolder =
                ConversationStateHolder(
                    repository,
                    idempotencyKeyFactory = { keys.removeFirst() },
                )
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            stateHolder.updateDraft("Drinks?")
            stateHolder.sendDraft() // fails — key minted, the bubble stays as "Not sent"
            // MC-6 (M31): Retry on the failed bubble, not a second Send, re-sends it under the same key.
            stateHolder.retryPendingMessage("key-A")
            stateHolder.updateDraft("A new message")
            stateHolder.sendDraft() // fresh send — new key

            assertEquals(listOf<String?>("key-A", "key-A", "key-B"), repository.sendIdempotencyKeys.toList())
            assertTrue(
                stateHolder.state.value.pendingMessages
                    .isEmpty(),
            )
        }

    // MC-6 (M31): the draft leaves the composer at once as a pending bubble; the server's message replaces it.
    @Test
    fun pendingBubbleSwapsOnAck() =
        runTest {
            val repository = FakeConversationRepository()
            val sendHold = CompletableDeferred<Unit>()
            repository.sendHold = sendHold
            repository.sendResults.addLast(AppResult.Success(message(senderUserId = "viewer", body = "Hi", messageId = "m-sent")))
            val stateHolder = ConversationStateHolder(repository, idempotencyKeyFactory = { "key-A" })
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            stateHolder.updateDraft("Hi")
            val sending = async { stateHolder.sendDraft() }
            runCurrent()
            val inFlight = stateHolder.state.value
            assertEquals("", inFlight.draft, "the composer is free for the next line")
            assertEquals(listOf(PendingMessageUi(idempotencyKey = "key-A", body = "Hi")), inFlight.pendingMessages)
            stateHolder.updateDraft("And")
            assertTrue(stateHolder.state.value.canSend, "a second line can be sent while the first is in flight")

            sendHold.complete(Unit)
            sending.await()

            val settled = stateHolder.state.value
            assertTrue(settled.pendingMessages.isEmpty())
            assertFalse(settled.isSending)
            assertEquals("And", settled.draft)
            assertEquals(
                1,
                settled.detail
                    ?.messages
                    ?.count { it.messageId == "m-sent" },
            )
        }

    // MC-6 (M31): a refused send stays in the thread as "Not sent"; Delete drops it and nothing is re-sent.
    @Test
    fun failedBubbleStaysAsNotSentUntilDeleted() =
        runTest {
            val repository = FakeConversationRepository()
            repository.sendResults.addLast(AppResult.Failure(AppError("NETWORK_ERROR", "Check your connection.")))
            val stateHolder = ConversationStateHolder(repository, idempotencyKeyFactory = { "key-A" })
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            stateHolder.updateDraft("On my way")
            stateHolder.sendDraft()

            val failed = stateHolder.state.value
            assertEquals(listOf(PendingMessageUi(idempotencyKey = "key-A", body = "On my way", failed = true)), failed.pendingMessages)
            assertEquals("", failed.draft)
            assertEquals("Check your connection.", failed.errorMessage)
            assertFalse(failed.isSending)

            stateHolder.discardPendingMessage("key-A")
            assertTrue(
                stateHolder.state.value.pendingMessages
                    .isEmpty(),
            )
            stateHolder.retryPendingMessage("key-A")
            assertEquals(listOf<String?>("key-A"), repository.sendIdempotencyKeys.toList(), "a deleted bubble is never re-sent")
        }

    // MC-6 (M31): a send still in flight when the person opens another chat is still sent, and never shows there.
    @Test
    fun aSendInFlightNeverShowsInTheNextChat() =
        runTest {
            val repository = FakeConversationRepository()
            val sendHold = CompletableDeferred<Unit>()
            repository.sendHold = sendHold
            repository.sendResults.addLast(AppResult.Success(message(senderUserId = "viewer", body = "Hi", messageId = "m-sent")))
            repository.detailHolds["conversation-2"] = CompletableDeferred(Unit)
            val stateHolder = ConversationStateHolder(repository, idempotencyKeyFactory = { "key-A" })
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            stateHolder.updateDraft("Hi")
            val sending = async { stateHolder.sendDraft() }
            runCurrent()
            stateHolder.openConversation(repository.conversation.copy(conversationId = "conversation-2"), viewerUserId = "viewer")
            assertTrue(
                stateHolder.state.value.pendingMessages
                    .isEmpty(),
            )

            sendHold.complete(Unit)
            sending.await()

            val other = stateHolder.state.value
            assertEquals(
                "conversation-2",
                other.detail
                    ?.conversation
                    ?.conversationId,
            )
            assertTrue(other.pendingMessages.isEmpty())
            assertFalse(other.isSending)
            assertTrue(
                other.detail
                    ?.messages
                    .orEmpty()
                    .none { it.messageId == "m-sent" },
            )
            assertEquals(listOf<String?>("key-A"), repository.sendIdempotencyKeys.toList())
        }

    // MC-6 review: a send that fails after the person switched chats and came back shows "Not sent" with Retry in its
    // own chat, never in the other one, and the typed text is never lost.
    @Test
    fun aSendThatFailsAfterSwitchingAwayShowsNotSentWhenTheChatReopens() =
        runTest {
            val repository = FakeConversationRepository()
            val sendHold = CompletableDeferred<Unit>()
            repository.sendHold = sendHold
            repository.sendResults.addLast(AppResult.Failure(AppError("NETWORK_ERROR", "Check your connection.")))
            repository.sendResults.addLast(AppResult.Success(message(senderUserId = "viewer", body = "On my way", messageId = "m-sent")))
            repository.detailHolds["conversation-2"] = CompletableDeferred(Unit)
            val stateHolder = ConversationStateHolder(repository, idempotencyKeyFactory = { "key-A" })
            val other = repository.conversation.copy(conversationId = "conversation-2")
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            stateHolder.updateDraft("On my way")
            val sending = async { stateHolder.sendDraft() }
            runCurrent()
            stateHolder.openConversation(other, viewerUserId = "viewer")
            assertTrue(
                stateHolder.state.value.pendingMessages
                    .isEmpty(),
            )
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            assertEquals(listOf(PendingMessageUi(idempotencyKey = "key-A", body = "On my way")), stateHolder.state.value.pendingMessages)
            assertTrue(stateHolder.state.value.isSending, "reopened while the send is still on the wire")

            stateHolder.openConversation(other, viewerUserId = "viewer")
            sendHold.complete(Unit)
            sending.await()
            val elsewhere = stateHolder.state.value
            assertTrue(elsewhere.pendingMessages.isEmpty(), "the failure never shows in the other chat")
            assertNull(elsewhere.errorMessage)
            assertFalse(elsewhere.isSending)

            stateHolder.dismiss()
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            assertEquals(
                listOf(PendingMessageUi(idempotencyKey = "key-A", body = "On my way", failed = true)),
                stateHolder.state.value.pendingMessages,
            )

            stateHolder.retryPendingMessage("key-A")
            assertEquals(listOf<String?>("key-A", "key-A"), repository.sendIdempotencyKeys.toList())
            assertTrue(
                stateHolder.state.value.pendingMessages
                    .isEmpty(),
            )
        }

    // MC-6 review: sends queue per chat, so a send hung in one chat never holds up a send (or the refetches) in another.
    @Test
    fun aHungSendInOneChatNeverBlocksAnother() =
        runTest {
            val repository = FakeConversationRepository()
            val hungX = CompletableDeferred<Unit>()
            repository.sendHoldsByConversation["conversation-1"] = hungX
            repository.detailHolds["conversation-2"] = CompletableDeferred(Unit)
            repository.sendResults.addLast(AppResult.Success(message(senderUserId = "viewer", body = "Hi Y", messageId = "m-y")))
            val keys = ArrayDeque(listOf("key-X", "key-Y"))
            val stateHolder = ConversationStateHolder(repository, idempotencyKeyFactory = { keys.removeFirst() })
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            stateHolder.updateDraft("Hi X")
            val sendingX = async { stateHolder.sendDraft() }
            runCurrent()
            stateHolder.openConversation(repository.conversation.copy(conversationId = "conversation-2"), viewerUserId = "viewer")
            stateHolder.updateDraft("Hi Y")
            stateHolder.sendDraft()

            assertEquals(listOf<String?>("key-X", "key-Y"), repository.sendIdempotencyKeys.toList())
            val chatY = stateHolder.state.value
            assertTrue(chatY.pendingMessages.isEmpty())
            assertFalse(chatY.isSending, "chat X's send never keeps chat Y busy")
            assertEquals(
                1,
                chatY.detail
                    ?.messages
                    ?.count { it.messageId == "m-y" },
            )

            hungX.complete(Unit)
            sendingX.await()
        }

    // MC-6 review: the server stored a send but its answer was lost. The refetch brings the message back with the
    // viewer's own key, so the "Not sent" bubble leaves: the thread shows it once, delivered.
    @Test
    fun aLostAnswerResolvesToTheDeliveredMessageOnRefetch() =
        runTest {
            val repository = FakeConversationRepository()
            repository.sendResults.addLast(AppResult.Failure(AppError("NETWORK_ERROR", "Check your connection.")))
            val stateHolder = ConversationStateHolder(repository, idempotencyKeyFactory = { "key-A" })
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            stateHolder.updateDraft("On my way")
            stateHolder.sendDraft()
            assertTrue(
                stateHolder.state.value.pendingMessages
                    .single()
                    .failed,
            )

            val delivered = message(senderUserId = "viewer", body = "On my way", messageId = "m-sent").copy(clientIdempotencyKey = "key-A")
            repository.detailMessages = listOf(repository.detailMessage, delivered)
            stateHolder.refreshOpenConversation()

            val settled = stateHolder.state.value
            assertTrue(settled.pendingMessages.isEmpty(), "no \"Not sent\" next to the delivered copy")
            assertEquals(
                1,
                settled.detail
                    ?.messages
                    ?.count { it.body == "On my way" },
            )
            stateHolder.dismiss()
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            assertTrue(
                stateHolder.state.value.pendingMessages
                    .isEmpty(),
                "and it never comes back on reopen",
            )
        }

    // MC-6 review: sign-out closes the chat and drops its unsent bubbles; a send still queued is never made under the
    // next account's session, and an answer landing afterwards never shows in the next account's copy of the chat.
    @Test
    fun signOutDropsPendingBubblesAndQueuedSends() =
        runTest {
            val repository = FakeConversationRepository()
            val sendHold = CompletableDeferred<Unit>()
            repository.sendHold = sendHold
            repository.sendResults.addLast(AppResult.Success(message(senderUserId = "viewer", body = "One", messageId = "m-a")))
            repository.sendResults.addLast(AppResult.Success(message(senderUserId = "viewer", body = "Two", messageId = "m-b")))
            val keys = ArrayDeque(listOf("key-A", "key-B"))
            val stateHolder = ConversationStateHolder(repository, idempotencyKeyFactory = { keys.removeFirst() })
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            stateHolder.updateDraft("One")
            val first = async { stateHolder.sendDraft() }
            runCurrent()
            stateHolder.updateDraft("Two")
            val second = async { stateHolder.sendDraft() }
            runCurrent()

            stateHolder.clearForSignOut()
            assertFalse(stateHolder.state.value.visible)
            assertTrue(
                stateHolder.state.value.pendingMessages
                    .isEmpty(),
            )
            stateHolder.openConversation(repository.conversation, viewerUserId = "partner")
            assertTrue(
                stateHolder.state.value.pendingMessages
                    .isEmpty(),
                "the next account never sees the last one's text",
            )

            sendHold.complete(Unit)
            first.await()
            second.await()

            assertEquals(listOf<String?>("key-A"), repository.sendIdempotencyKeys.toList(), "the queued send never went out")
            val next = stateHolder.state.value
            assertTrue(next.pendingMessages.isEmpty())
            assertFalse(next.isSending)
            assertTrue(
                next.detail
                    ?.messages
                    .orEmpty()
                    .none { it.messageId == "m-a" },
            )
            assertNull(next.errorMessage)
        }

    // MC-6 (M31): two quick sends go out in the order they were typed, each under its own key.
    @Test
    fun quickSendsGoOutInOrder() =
        runTest {
            val repository = FakeConversationRepository()
            val sendHold = CompletableDeferred<Unit>()
            repository.sendHold = sendHold
            repository.sendResults.addLast(AppResult.Success(message(senderUserId = "viewer", body = "One", messageId = "m-1")))
            repository.sendResults.addLast(AppResult.Success(message(senderUserId = "viewer", body = "Two", messageId = "m-2")))
            val keys = ArrayDeque(listOf("key-A", "key-B"))
            val stateHolder = ConversationStateHolder(repository, idempotencyKeyFactory = { keys.removeFirst() })
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            stateHolder.updateDraft("One")
            val first = async { stateHolder.sendDraft() }
            runCurrent()
            stateHolder.updateDraft("Two")
            val second = async { stateHolder.sendDraft() }
            runCurrent()
            assertEquals(
                listOf("One", "Two"),
                stateHolder.state.value.pendingMessages
                    .map { it.body },
            )
            assertEquals(listOf<String?>("key-A"), repository.sendIdempotencyKeys.toList(), "the second waits for the first")

            sendHold.complete(Unit)
            first.await()
            second.await()

            assertEquals(listOf<String?>("key-A", "key-B"), repository.sendIdempotencyKeys.toList())
            assertTrue(
                stateHolder.state.value.pendingMessages
                    .isEmpty(),
            )
            assertFalse(stateHolder.state.value.isSending)
        }

    @Test
    fun editingTheDraftAfterAFailedSendSendsTheEditNotTheOldText() =
        runTest {
            val repository = FakeConversationRepository()
            repository.sendResults.addLast(AppResult.Failure(AppError("NETWORK_ERROR", "Check your connection.")))
            repository.sendResults.addLast(AppResult.Success(message(senderUserId = "viewer", messageId = "m-1")))
            val keys = ArrayDeque(listOf("key-A", "key-B"))
            val stateHolder = ConversationStateHolder(repository, idempotencyKeyFactory = { keys.removeFirst() })
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            stateHolder.updateDraft("Drinks Thursday?")
            stateHolder.sendDraft() // fails; it may still have reached the server under key-A
            stateHolder.discardPendingMessage("key-A")
            stateHolder.updateDraft("Drinks Friday?")
            stateHolder.sendDraft() // the edited text is a new message, so it needs a new key

            assertEquals(listOf<String?>("key-A", "key-B"), repository.sendIdempotencyKeys.toList())
        }

    @Test
    fun deleteOwnMessageReplacesBodyWithPlaceholderState() =
        runTest {
            val repository = FakeConversationRepository()
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            stateHolder.deleteMessage("message-1")

            val message =
                stateHolder.state.value.detail
                    ?.messages
                    ?.single()
            assertEquals("message-1", repository.deletedMessageId)
            assertEquals("", message?.body)
            assertEquals("deleted", message?.deliveryStatus)
            assertEquals("2026-05-22T18:01:00Z", message?.deletedAt)
            assertNull(stateHolder.state.value.errorMessage)
        }

    @Test
    fun reportingTheirMessageSendsItOnceAndSaysWhatHappens() =
        runTest {
            val repository = FakeConversationRepository(initialMessage = message(senderUserId = "target"))
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            stateHolder.reportMessage("message-1", "harassment_or_threats")
            stateHolder.reportMessage("message-1", "harassment_or_threats")

            assertEquals(listOf(Triple("target", "message-1", "harassment_or_threats")), repository.reportedMessages)
            assertEquals(setOf("message-1"), stateHolder.state.value.reportedMessageIds)
            assertEquals("Thanks, we'll review that message. You can also block them from their profile.", stateHolder.state.value.reportFeedback)
        }

    @Test
    fun yourOwnMessageCannotBeReported() =
        runTest {
            val repository = FakeConversationRepository()
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            stateHolder.reportMessage("message-1", "other")

            assertEquals(emptyList(), repository.reportedMessages)
        }

    @Test
    fun deleteMessageIgnoresMessageFromOtherParticipant() =
        runTest {
            val repository =
                FakeConversationRepository(
                    initialMessage = message(senderUserId = "target"),
                )
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            stateHolder.deleteMessage("message-1")

            assertNull(repository.deletedMessageId)
            assertEquals(
                "Original",
                stateHolder.state.value.detail
                    ?.messages
                    ?.single()
                    ?.body,
            )
        }

    @Test
    fun sendPhotoPassesViewOnce() =
        runTest {
            val repository = FakeConversationRepository()
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            stateHolder.setPendingPhotoViewOnce(true)
            stateHolder.sendPhoto(pickedPhoto())
            // "View once" is per photo: the chip turns off once the photo is sent.
            assertFalse(stateHolder.state.value.pendingPhotoViewOnce)
            stateHolder.sendPhoto(pickedPhoto())

            assertEquals(listOf(true, false), repository.sendPhotoViewOnce)
        }

    // MC-6 (M31): each picked photo carries its own idempotency key, so a lost answer never posts it twice.
    @Test
    fun eachPhotoSendCarriesItsOwnIdempotencyKey() =
        runTest {
            val repository = FakeConversationRepository()
            val keys = ArrayDeque(listOf("photo-key-A", "photo-key-B"))
            val stateHolder = ConversationStateHolder(repository, idempotencyKeyFactory = { keys.removeFirst() })
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            stateHolder.sendPhoto(pickedPhoto())
            stateHolder.sendPhoto(pickedPhoto())

            assertEquals(listOf<String?>("photo-key-A", "photo-key-B"), repository.sendPhotoKeys)
        }

    @Test
    fun viewOnceToggleIsOffByDefaultAndArmsOnlyTheNextPhoto() =
        runTest {
            val repository = FakeConversationRepository()
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            assertFalse(stateHolder.state.value.pendingPhotoViewOnce)

            stateHolder.setPendingPhotoViewOnce(true)
            assertTrue(stateHolder.state.value.pendingPhotoViewOnce)
            stateHolder.setPendingPhotoViewOnce(false)
            stateHolder.sendPhoto(pickedPhoto())

            assertEquals(listOf(false), repository.sendPhotoViewOnce)
        }

    @Test
    fun openingAViewOncePhotoShowsItThenClearsBytesAfterTenSeconds() =
        runTest {
            val photo = ViewOncePhotoBytes(bytes = byteArrayOf(9, 8, 7), contentType = "image/jpeg")
            val repository =
                FakeConversationRepository(initialMessage = viewOnceMessage()).apply {
                    viewOnceResult = ViewOnceOpenResult.Opened(photo)
                }
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            val opening = async { stateHolder.openViewOnce("vo-1") }
            runCurrent()

            val showing =
                stateHolder.state.value.viewOnceViewer
                    ?.phase as? ViewOncePhase.Showing
            assertEquals(VIEW_ONCE_SECONDS, showing?.secondsLeft)
            assertTrue(showing?.bytes === photo.bytes)
            // Spent at the server claim: the bubble reads "Opened" while the photo is still on screen.
            assertTrue(
                stateHolder.state.value
                    .viewOnceMessage()
                    ?.viewOnceOpened == true,
            )

            advanceTimeBy(4_000)
            runCurrent()
            assertEquals(
                6,
                (
                    stateHolder.state.value.viewOnceViewer
                        ?.phase as? ViewOncePhase.Showing
                )?.secondsLeft,
            )

            advanceTimeBy(6_001)
            opening.await()
            assertNull(stateHolder.state.value.viewOnceViewer)
            assertEquals(listOf("vo-1"), repository.viewOnceOpenCalls)
        }

    @Test
    fun alreadyOpenedMarksBubbleOpenedAndRefreshes() =
        runTest {
            val repository =
                FakeConversationRepository(initialMessage = viewOnceMessage()).apply {
                    viewOnceResult = ViewOnceOpenResult.AlreadyOpened
                }
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            repository.detailMessage = viewOnceMessage().copy(viewOnceOpened = true)
            val detailFetchesBefore = repository.detailRequests.size

            stateHolder.openViewOnce("vo-1")

            assertNull(stateHolder.state.value.viewOnceViewer)
            assertTrue(
                stateHolder.state.value
                    .viewOnceMessage()
                    ?.viewOnceOpened == true,
            )
            assertTrue(repository.detailRequests.size > detailFetchesBefore)
        }

    @Test
    fun dismissClearsBytes() =
        runTest {
            val photo = ViewOncePhotoBytes(bytes = byteArrayOf(1), contentType = "image/jpeg")
            val repository =
                FakeConversationRepository(initialMessage = viewOnceMessage()).apply {
                    viewOnceResult = ViewOnceOpenResult.Opened(photo)
                }
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            val opening = async { stateHolder.openViewOnce("vo-1") }
            runCurrent()
            assertTrue(
                stateHolder.state.value.viewOnceViewer
                    ?.phase is ViewOncePhase.Showing,
            )

            stateHolder.closeViewOnce()
            assertNull(stateHolder.state.value.viewOnceViewer)
            // The countdown that outlived its viewer never brings it back.
            advanceTimeBy(3_000)
            runCurrent()
            assertNull(stateHolder.state.value.viewOnceViewer)
            opening.await()

            // A spent photo can't be opened again from this device.
            stateHolder.openViewOnce("vo-1")
            assertEquals(listOf("vo-1"), repository.viewOnceOpenCalls)
        }

    @Test
    fun theSenderNeverOpensTheirOwnViewOncePhoto() =
        runTest {
            val repository = FakeConversationRepository(initialMessage = viewOnceMessage().copy(senderUserId = "viewer"))
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            stateHolder.openViewOnce("vo-1")

            assertEquals(emptyList(), repository.viewOnceOpenCalls)
            assertNull(stateHolder.state.value.viewOnceViewer)
        }

    @Test
    fun openingAnotherConversationClosesTheViewerAndTheCountdownNeverBringsItBack() =
        runTest {
            val repository =
                FakeConversationRepository(initialMessage = viewOnceMessage()).apply {
                    viewOnceResult = ViewOnceOpenResult.Opened(ViewOncePhotoBytes(byteArrayOf(1), "image/jpeg"))
                }
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            val opening = async { stateHolder.openViewOnce("vo-1") }
            runCurrent()
            assertTrue(
                stateHolder.state.value.viewOnceViewer
                    ?.phase is ViewOncePhase.Showing,
            )

            // MC-VO: a push for another chat while the photo is up (openConversationById, as AppEffects does).
            stateHolder.openConversationById("conversation-2", viewerUserId = "viewer")
            assertNull(stateHolder.state.value.viewOnceViewer, "closed before the next chat takes the screen")

            advanceTimeBy(3_000)
            runCurrent()
            assertNull(stateHolder.state.value.viewOnceViewer, "the countdown's next tick never writes it back")
            advanceTimeBy(8_000)
            opening.await()
            assertNull(stateHolder.state.value.viewOnceViewer)
        }

    @Test
    fun aLoadThatLandsAfterTheConversationChangedShowsNothing() =
        runTest {
            val hold = CompletableDeferred<Unit>()
            val repository =
                FakeConversationRepository(initialMessage = viewOnceMessage()).apply {
                    viewOnceResult = ViewOnceOpenResult.Opened(ViewOncePhotoBytes(byteArrayOf(1), "image/jpeg"))
                    viewOnceHold = hold
                }
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            val opening = async { stateHolder.openViewOnce("vo-1") }
            runCurrent()
            assertEquals(
                ViewOncePhase.Loading,
                stateHolder.state.value.viewOnceViewer
                    ?.phase,
            )

            stateHolder.openConversation(repository.conversation.copy(conversationId = "conversation-2"), viewerUserId = "viewer")
            hold.complete(Unit)
            runCurrent()

            assertNull(stateHolder.state.value.viewOnceViewer, "the bytes never reach the other chat")
            advanceTimeBy(11_000)
            opening.await()
            assertNull(stateHolder.state.value.viewOnceViewer)
        }

    @Test
    fun aCountdownWhoseConversationChangedUnderItClosesTheViewer() =
        runTest {
            val repository =
                FakeConversationRepository(initialMessage = viewOnceMessage()).apply {
                    viewOnceResult = ViewOnceOpenResult.Opened(ViewOncePhotoBytes(byteArrayOf(1), "image/jpeg"))
                }
            val state = TestConversationState(openViewOnceState(repository))
            val actions = ConversationViewOnceActions(repository, state, refreshOpenConversation = {})
            val opening = async { actions.open("vo-1") }
            runCurrent()
            assertTrue(state.current.viewOnceViewer?.phase is ViewOncePhase.Showing)

            // The open conversation changes without a startConversation (nothing closed the viewer).
            state.update { it.withConversationId("conversation-2") }
            advanceTimeBy(1_001)
            runCurrent()

            assertNull(state.current.viewOnceViewer, "fails closed: the photo never stays up without its countdown")
            opening.await()
        }

    @Test
    fun aLoadWhoseConversationChangedUnderItClosesTheViewer() =
        runTest {
            val hold = CompletableDeferred<Unit>()
            val repository =
                FakeConversationRepository(initialMessage = viewOnceMessage()).apply {
                    viewOnceResult = ViewOnceOpenResult.Opened(ViewOncePhotoBytes(byteArrayOf(1), "image/jpeg"))
                    viewOnceHold = hold
                }
            val state = TestConversationState(openViewOnceState(repository))
            val actions = ConversationViewOnceActions(repository, state, refreshOpenConversation = {})
            val opening = async { actions.open("vo-1") }
            runCurrent()
            assertEquals(ViewOncePhase.Loading, state.current.viewOnceViewer?.phase)

            state.update { it.withConversationId("conversation-2") }
            hold.complete(Unit)
            opening.await()

            assertNull(state.current.viewOnceViewer, "fails closed: no Loading sheet is left behind")
        }

    @Test
    fun aCancelledCountdownClosesTheViewer() =
        runTest {
            val repository =
                FakeConversationRepository(initialMessage = viewOnceMessage()).apply {
                    viewOnceResult = ViewOnceOpenResult.Opened(ViewOncePhotoBytes(byteArrayOf(1), "image/jpeg"))
                }
            val state = TestConversationState(openViewOnceState(repository))
            val actions = ConversationViewOnceActions(repository, state, refreshOpenConversation = {})
            val opening = async { actions.open("vo-1") }
            runCurrent()
            assertTrue(state.current.viewOnceViewer?.phase is ViewOncePhase.Showing)

            opening.cancel()
            runCurrent()

            assertNull(state.current.viewOnceViewer, "the scope that ran it went away: the photo goes too")
        }

    @Test
    fun aSlowFetchFromAnEarlierOpenNeverReplacesTheNewerConversation() =
        runTest {
            val staleHold = CompletableDeferred<Unit>()
            val repository =
                FakeConversationRepository(initialMessage = viewOnceMessage()).apply {
                    viewOnceResult = ViewOnceOpenResult.Opened(ViewOncePhotoBytes(byteArrayOf(1), "image/jpeg"))
                    detailHolds["conversation-z"] = staleHold
                }
            val stateHolder = ConversationStateHolder(repository)
            // Tap chat Z (its fetch is slow), then open chat 1 and a view-once photo in it.
            val staleOpen = async { stateHolder.openConversationById("conversation-z", viewerUserId = "viewer") }
            runCurrent()
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            val opening = async { stateHolder.openViewOnce("vo-1") }
            runCurrent()
            assertTrue(
                stateHolder.state.value.viewOnceViewer
                    ?.phase is ViewOncePhase.Showing,
            )

            staleHold.complete(Unit)
            staleOpen.await()
            runCurrent()

            assertEquals(
                "conversation-1",
                stateHolder.state.value.detail
                    ?.conversation
                    ?.conversationId,
                "Z's late fetch is dropped",
            )
            assertTrue(
                stateHolder.state.value.viewOnceViewer
                    ?.phase is ViewOncePhase.Showing,
                "the photo keeps its countdown",
            )
            advanceTimeBy(10_001)
            opening.await()
            assertNull(stateHolder.state.value.viewOnceViewer)
        }

    @Test
    fun closingWhileLoadingShowsNothingButTheBubbleIsSpent() =
        runTest {
            val hold = CompletableDeferred<Unit>()
            val repository =
                FakeConversationRepository(initialMessage = viewOnceMessage()).apply {
                    viewOnceResult = ViewOnceOpenResult.Opened(ViewOncePhotoBytes(byteArrayOf(1), "image/jpeg"))
                    viewOnceHold = hold
                }
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            val opening = async { stateHolder.openViewOnce("vo-1") }
            runCurrent()

            // Backgrounded (or focus lost) while the bytes are on their way: the shells close it directly.
            stateHolder.closeViewOnce()
            hold.complete(Unit)
            opening.await()

            assertNull(stateHolder.state.value.viewOnceViewer, "never shown after it was closed")
            assertTrue(
                stateHolder.state.value
                    .viewOnceMessage()
                    ?.viewOnceOpened == true,
                "the server spent it, so the bubble reads Opened",
            )
        }

    @Test
    fun dismissingTheConversationClosesTheViewer() =
        runTest {
            val repository =
                FakeConversationRepository(initialMessage = viewOnceMessage()).apply {
                    viewOnceResult = ViewOnceOpenResult.Opened(ViewOncePhotoBytes(byteArrayOf(1), "image/jpeg"))
                }
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            val opening = async { stateHolder.openViewOnce("vo-1") }
            runCurrent()

            stateHolder.dismiss()
            advanceTimeBy(11_000)
            opening.await()

            assertNull(stateHolder.state.value.viewOnceViewer)
        }

    @Test
    fun sendPhotoAppendsMediaMessageToThread() =
        runTest {
            val repository = FakeConversationRepository()
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            stateHolder.sendPhoto(
                com.pynapli.app.media.PickedMediaForUpload(
                    contentType = "image/jpeg",
                    byteSize = 4,
                    pixelWidth = 800,
                    pixelHeight = 600,
                    bytes = byteArrayOf(1, 2, 3, 4),
                ),
            )

            assertEquals(listOf("image/jpeg"), repository.sendPhotoCalls)
            val photo =
                stateHolder.state.value.detail
                    ?.messages
                    ?.last()
            assertEquals("asset-1", photo?.mediaAssetId)
            assertEquals("https://media.example/photo-1", photo?.mediaUrl)
            assertFalse(stateHolder.state.value.isSendingPhoto)
        }

    @Test
    fun revealMediaSwapsLockedPlaceholderForRevealedMessage() =
        runTest {
            val locked =
                message(senderUserId = "target", body = "").copy(
                    messageId = "message-1",
                    mediaAssetId = "asset-1",
                    mediaUrl = null,
                    mediaRevealed = false,
                )
            val repository = FakeConversationRepository(initialMessage = locked)
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            stateHolder.revealMedia("message-1")

            assertEquals(listOf("message-1"), repository.revealCalls)
            val revealed =
                stateHolder.state.value.detail
                    ?.messages
                    ?.single { it.messageId == "message-1" }
            assertEquals("https://media.example/message-1", revealed?.mediaUrl)
            assertEquals(true, revealed?.mediaRevealed)
            assertEquals(emptySet(), stateHolder.state.value.revealingMessageIds)
        }

    @Test
    fun refreshOpenConversationIfConversationIdOnlyRefreshesMatchingThread() =
        runTest {
            val repository = FakeConversationRepository()
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            repository.detailMessage = message(senderUserId = "target", body = "Realtime update")

            stateHolder.refreshOpenConversationIfConversationId("other-conversation")
            assertEquals(
                "Original",
                stateHolder.state.value.detail
                    ?.messages
                    ?.single()
                    ?.body,
            )

            stateHolder.refreshOpenConversationIfConversationId("conversation-1")
            assertEquals(
                "Realtime update",
                stateHolder.state.value.detail
                    ?.messages
                    ?.last()
                    ?.body,
            )
        }

    @Test
    fun messageReadDeltaDoesNotPostRead() =
        runTest {
            // MC-4 (M1): answering a read receipt with another read mark looped two open chats until the rate limit.
            val repository = FakeConversationRepository()
            val stateHolder = ConversationStateHolder(repository)
            val inbox = MessagesStateHolder(EmptyInbox())
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            repository.readMarks.clear()
            repository.detailMessage = message(senderUserId = "viewer", body = "Now read")

            applyMessageDelta(delta(MessageDeltaType.MESSAGE_READ), inbox, stateHolder)

            assertEquals(emptyList(), repository.readMarks, "a read receipt never posts a read mark")
            assertEquals(
                "Now read",
                stateHolder.state.value.detail
                    ?.messages
                    ?.last()
                    ?.body,
                "it still refetches the thread",
            )

            applyMessageDelta(delta(MessageDeltaType.MESSAGE_CREATED), inbox, stateHolder)
            assertEquals(listOf("conversation-1"), repository.readMarks, "a new message is read: the chat is open")
        }

    @Test
    fun aRefetchWithoutAReadMarkKeepsTheReadMarkOnlyOffer() =
        runTest {
            val repository = FakeConversationRepository()
            val offers = ConversationPartnerOffersDto(bringPartner = ConversationBringPartnerDto("partner", "Jo"))
            repository.detailConversation = repository.conversation.copy(partnerOffers = offers)
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            repository.detailConversation = repository.conversation

            stateHolder.refreshOpenConversation(markRead = false)

            assertEquals(
                offers,
                stateHolder.state.value.detail
                    ?.conversation
                    ?.partnerOffers,
            )
        }

    @Test
    fun hiddenAppDeltaDoesNotMarkRead() =
        runTest {
            // MC-4 (M9): a hidden web tab keeps its socket; a delta then must not tell the sender "Read".
            val repository = FakeConversationRepository()
            var visible = true
            val stateHolder = ConversationStateHolder(repository, appVisible = { visible })
            val inbox = MessagesStateHolder(EmptyInbox())
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            repository.readMarks.clear()
            repository.detailRequests.clear()
            visible = false

            applyMessageDelta(delta(MessageDeltaType.MESSAGE_CREATED), inbox, stateHolder)

            assertEquals(emptyList(), repository.readMarks)
            assertEquals(emptyList(), repository.detailRequests)

            // Back on screen: the resume refresh marks it read.
            visible = true
            stateHolder.refreshOpenConversation()
            assertEquals(listOf("conversation-1"), repository.readMarks)
        }

    @Test
    fun aRefetchSkippedWhileHiddenCatchesUpOnReturn() =
        runTest {
            // MC-4 (M9): a quick web tab switch inside the resume throttle still refetches and marks read on return.
            val repository = FakeConversationRepository()
            var visible = true
            val stateHolder = ConversationStateHolder(repository, appVisible = { visible })
            val inbox = MessagesStateHolder(EmptyInbox())
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            repository.readMarks.clear()
            assertFalse(stateHolder.catchUpAfterHidden(), "nothing was skipped")

            visible = false
            applyMessageDelta(delta(MessageDeltaType.MESSAGE_CREATED), inbox, stateHolder)
            assertFalse(stateHolder.catchUpAfterHidden(), "still hidden: nothing to catch up yet")
            assertEquals(emptyList(), repository.readMarks)

            visible = true
            assertTrue(stateHolder.catchUpAfterHidden())
            assertEquals(listOf("conversation-1"), repository.readMarks)
            assertFalse(stateHolder.catchUpAfterHidden(), "caught up once")
            assertEquals(listOf("conversation-1"), repository.readMarks)
        }

    @Test
    fun successfulReadClearsInboxRowLocally() =
        runTest {
            // MC-4 (M10): a background read mark clears the inbox row at once, not at the next poll.
            val repository = FakeConversationRepository()
            val inbox = MessagesStateHolder(EmptyInbox(listOf(repository.conversation.copy(unreadCount = 1))))
            inbox.refreshSilently()
            val stateHolder = ConversationStateHolder(repository, onConversationRead = inbox::markConversationReadLocal)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            inbox.refreshSilently()
            assertEquals(1, inbox.state.value.unreadCount, "the inbox fetch is a step behind the read mark")

            stateHolder.refreshOpenConversation()

            assertEquals(0, inbox.state.value.unreadCount)
        }

    @Test
    fun notFoundOnRefreshDismissesAndDropsRow() =
        runTest {
            // MC-4 (M11): the blocked side gets no delta and the refetch answers "gone": the chat closes and its row leaves.
            val repository = FakeConversationRepository()
            val inbox = MessagesStateHolder(EmptyInbox(listOf(repository.conversation)))
            inbox.refreshSilently()
            val stateHolder = ConversationStateHolder(repository, onConversationEnded = inbox::removeConversationLocal)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            repository.detailError = AppError("CONVERSATION_NOT_FOUND", "Conversation was not found.")

            stateHolder.refreshOpenConversation()

            assertFalse(stateHolder.state.value.visible)
            assertEquals(emptyList(), inbox.state.value.conversations)
        }

    @Test
    fun openingAChatThatIsGoneClosesItAndDropsItsRow() =
        runTest {
            // MC-4 (M20): a stale inbox row (the other side blocked or unmatched) opens to nothing and leaves.
            val repository = FakeConversationRepository()
            val inbox = MessagesStateHolder(EmptyInbox(listOf(repository.conversation)))
            inbox.refreshSilently()
            val stateHolder = ConversationStateHolder(repository, onConversationEnded = inbox::removeConversationLocal)
            repository.detailError = AppError("CONVERSATION_NOT_FOUND", "Conversation was not found.")

            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            assertFalse(stateHolder.state.value.visible)
            assertEquals(emptyList(), inbox.state.value.conversations)
        }

    @Test
    fun aFailedRefreshForAnotherReasonKeepsTheChatOpen() =
        runTest {
            val repository = FakeConversationRepository()
            val ended = mutableListOf<String>()
            val stateHolder = ConversationStateHolder(repository, onConversationEnded = { ended += it })
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            repository.detailError = AppError("NETWORK_ERROR", "Offline.")

            stateHolder.refreshOpenConversation()

            assertTrue(stateHolder.state.value.visible)
            assertEquals(emptyList(), ended)
        }

    @Test
    fun aSendRefusedAsGoneClosesTheChat() =
        runTest {
            val repository = FakeConversationRepository()
            val ended = mutableListOf<String>()
            val stateHolder = ConversationStateHolder(repository, onConversationEnded = { ended += it })
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            repository.sendResults.addLast(AppResult.Failure(AppError("CONVERSATION_NOT_FOUND", "Conversation was not found.")))

            stateHolder.updateDraft("Still there?")
            stateHolder.sendDraft()

            assertFalse(stateHolder.state.value.visible)
            assertEquals(listOf("conversation-1"), ended)
        }

    @Test
    fun aSendRefusedAsNotAllowedClosesOnlyWhenTheChatIsGone() =
        runTest {
            // A block answers "not allowed" to a send; so does a first Grid message the recipient no longer accepts.
            val repository = FakeConversationRepository()
            val ended = mutableListOf<String>()
            val stateHolder = ConversationStateHolder(repository, onConversationEnded = { ended += it })
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            val refused = AppError("MESSAGING_NOT_ALLOWED", "This profile is not accepting grid messages.")
            repository.sendResults.addLast(AppResult.Failure(refused))
            stateHolder.updateDraft("Hi")
            stateHolder.sendDraft()
            assertTrue(stateHolder.state.value.visible, "the thread still loads: only the message was refused")
            assertEquals(refused.message, stateHolder.state.value.errorMessage)

            repository.sendResults.addLast(AppResult.Failure(refused))
            repository.detailError = AppError("CONVERSATION_NOT_FOUND", "Conversation was not found.")
            // MC-6 (M31): the refused "Hi" left the composer as a "Not sent" bubble, so this is a new line.
            stateHolder.updateDraft("Hi again")
            stateHolder.sendDraft()
            assertFalse(stateHolder.state.value.visible)
            assertEquals(listOf("conversation-1"), ended)
        }

    @Test
    fun aGoneAnswerForAnEarlierChatNeverClosesTheNewerOne() =
        runTest {
            val repository = FakeConversationRepository()
            val ended = mutableListOf<String>()
            val stateHolder = ConversationStateHolder(repository, onConversationEnded = { ended += it })
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            val hold = CompletableDeferred<Unit>()
            repository.detailHolds["conversation-1"] = hold
            repository.detailError = AppError("CONVERSATION_NOT_FOUND", "Conversation was not found.")
            val refresh = async { stateHolder.refreshOpenConversation() }
            runCurrent()
            repository.detailError = null
            repository.detailHolds["conversation-2"] = CompletableDeferred(Unit)
            stateHolder.openConversationById("conversation-2", viewerUserId = "viewer")
            repository.detailError = AppError("CONVERSATION_NOT_FOUND", "Conversation was not found.")

            hold.complete(Unit)
            refresh.await()

            assertTrue(stateHolder.state.value.visible)
            assertEquals(
                "conversation-2",
                stateHolder.state.value.detail
                    ?.conversation
                    ?.conversationId,
            )
            assertEquals(listOf("conversation-1"), ended, "the gone chat's own row still leaves")
        }

    @Test
    fun aLeaveFinishingWhileAnotherChatIsOpenKeepsThatChatAndDropsTheLeftRow() =
        runTest {
            // MC-4 review: the leave names the chat it ended, read before the request, not whatever is open when it returns.
            val repository = FakeConversationRepository()
            val chatB = repository.conversation.copy(conversationId = "conversation-2")
            val inbox = MessagesStateHolder(EmptyInbox(listOf(repository.conversation, chatB)))
            inbox.refreshSilently()
            val stateHolder = ConversationStateHolder(repository, onConversationEnded = inbox::removeConversationLocal)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            val hold = CompletableDeferred<Unit>()
            repository.leaveHold = hold
            val leave = async { stateHolder.leaveConversation() }
            runCurrent()
            repository.detailHolds["conversation-2"] = CompletableDeferred(Unit)
            stateHolder.openConversationById("conversation-2", viewerUserId = "viewer")

            hold.complete(Unit)
            leave.await()

            assertTrue(stateHolder.state.value.visible)
            assertEquals(
                "conversation-2",
                stateHolder.state.value.detail
                    ?.conversation
                    ?.conversationId,
            )
            assertEquals(
                listOf("conversation-2"),
                inbox.state.value.conversations
                    .map { it.conversationId },
            )
        }

    @Test
    fun aLeaveFinishingAfterTheChatClosedStillDropsItsRow() =
        runTest {
            val repository = FakeConversationRepository()
            val inbox = MessagesStateHolder(EmptyInbox(listOf(repository.conversation)))
            inbox.refreshSilently()
            val stateHolder = ConversationStateHolder(repository, onConversationEnded = inbox::removeConversationLocal)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            val hold = CompletableDeferred<Unit>()
            repository.leaveHold = hold
            val leave = async { stateHolder.leaveConversation() }
            runCurrent()
            stateHolder.dismiss()

            hold.complete(Unit)
            leave.await()

            assertFalse(stateHolder.state.value.visible)
            assertEquals(emptyList(), inbox.state.value.conversations)
        }

    @Test
    fun aBlockFromAProfileClosesTheOpenChatWithThem() =
        runTest {
            // MC-4 (M20): a block from the profile sheet over the chat closes it now, not at the next poll.
            val repository = FakeConversationRepository()
            val ended = mutableListOf<String>()
            val stateHolder = ConversationStateHolder(repository, onConversationEnded = { ended += it })
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            stateHolder.endConversationWith("someone-else")
            assertTrue(stateHolder.state.value.visible, "a block of someone not in it leaves the chat alone")

            stateHolder.endConversationWith("target")
            assertFalse(stateHolder.state.value.visible)
            assertEquals(listOf("conversation-1"), ended)
        }

    @Test
    fun overflowBlockAndUnmatchDropTheInboxRow() =
        runTest {
            // MC-4 (M20): the row leaves locally, even from an older inbox page a refresh would keep.
            val repository = FakeConversationRepository()
            repository.conversation = repository.conversation.copy(matchedUserId = "target")
            repository.detailConversation = repository.conversation
            val ended = mutableListOf<String>()
            val stateHolder = ConversationStateHolder(repository, onConversationEnded = { ended += it })
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            assertTrue(stateHolder.blockParticipant())
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            assertTrue(stateHolder.unmatch())
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            stateHolder.leaveConversation()

            assertEquals(listOf("conversation-1", "conversation-1", "conversation-1"), ended)
        }

    @Test
    fun acceptPartnerInviteKeepsJoinedFeedbackThroughSilentRealtimeRefresh() =
        runTest {
            val invited = partnerInviteConversation(viewerStatus = ConversationParticipantStatus.INVITED)
            val joined = partnerInviteConversation(viewerStatus = ConversationParticipantStatus.ACTIVE, partnerInvite = null)
            val repository =
                FakeConversationRepository().apply {
                    conversation = invited
                    detailConversation = invited
                    acceptResult =
                        AppResult.Success(
                            ConversationDetailDto(conversation = joined, messages = listOf(detailMessage)),
                        )
                }
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(invited, viewerUserId = "viewer")

            stateHolder.acceptPartnerInvite()
            assertEquals("Joined chat", stateHolder.state.value.partnerInviteFeedback)

            repository.detailConversation = joined
            stateHolder.refreshOpenConversationIfConversationId("conversation-1")

            assertEquals("Joined chat", stateHolder.state.value.partnerInviteFeedback)
        }

    @Test
    fun deltaDuringSendRunsTrailingRefresh() =
        runTest {
            val repository = FakeConversationRepository()
            val sendHold = CompletableDeferred<Unit>()
            repository.sendHold = sendHold
            repository.sendResults.addLast(AppResult.Success(message(senderUserId = "viewer", body = "Hi", messageId = "m-sent")))
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            val fetchesAfterOpen = repository.detailRequests.size

            stateHolder.updateDraft("Hi")
            val sending = async { stateHolder.sendDraft() }
            runCurrent()
            assertTrue(stateHolder.state.value.isSending)
            // MC-5 (M23): their reply's delta lands while the send is in flight.
            repository.detailMessage = message(senderUserId = "target", body = "Reply", messageId = "m-reply")
            stateHolder.refreshOpenConversationIfConversationId("conversation-1")
            assertEquals(fetchesAfterOpen, repository.detailRequests.size, "nothing is fetched mid-send")

            sendHold.complete(Unit)
            sending.await()

            assertEquals(fetchesAfterOpen + 1, repository.detailRequests.size, "one trailing refetch once the send ends")
            val ids =
                stateHolder.state.value.detail
                    ?.messages
                    ?.map { it.messageId }
                    .orEmpty()
            assertTrue("m-reply" in ids, "the reply that came in during the send shows")
            assertTrue("m-sent" in ids)
        }

    @Test
    fun aQueuedReadReceiptAloneNeverPostsAReadMark() =
        runTest {
            val repository = FakeConversationRepository()
            val sendHold = CompletableDeferred<Unit>()
            repository.sendHold = sendHold
            repository.sendResults.addLast(AppResult.Success(message(senderUserId = "viewer", body = "Hi", messageId = "m-sent")))
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            val readMarksAfterOpen = repository.readMarks.size

            stateHolder.updateDraft("Hi")
            val sending = async { stateHolder.sendDraft() }
            runCurrent()
            stateHolder.refreshOpenConversationIfConversationId("conversation-1", markRead = false)
            sendHold.complete(Unit)
            sending.await()

            // M1: the trailing refetch of a MESSAGE_READ answers with no read mark of its own.
            assertEquals(readMarksAfterOpen, repository.readMarks.size)
        }

    @Test
    fun nonOverlappingRefreshReplacesDetail() =
        runTest {
            val repository = FakeConversationRepository()
            repository.detailNextCursor = "cursor-old"
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            assertEquals(
                "cursor-old",
                stateHolder.state.value.detail
                    ?.nextCursor,
            )

            // MC-5 (M26): more than a page came in while away: the fresh newest page shares nothing with the thread.
            repository.detailMessages =
                listOf(
                    message(senderUserId = "target", body = "Sixty", messageId = "m-60"),
                    message(senderUserId = "target", body = "Sixty-one", messageId = "m-61"),
                )
            repository.detailNextCursor = "cursor-59"
            stateHolder.refreshOpenConversation()

            val detail = stateHolder.state.value.detail
            assertEquals(listOf("m-60", "m-61"), detail?.messages?.map { it.messageId }, "the fresh page replaces the thread")
            assertEquals("cursor-59", detail?.nextCursor, "scrolling up loads the messages in between")
        }

    @Test
    fun overlappingRefreshStillMergesAndKeepsTheOlderCursor() =
        runTest {
            val repository = FakeConversationRepository()
            repository.detailNextCursor = "cursor-old"
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            repository.detailMessages =
                listOf(
                    message(senderUserId = "viewer"),
                    message(senderUserId = "target", body = "Next", messageId = "message-2"),
                )
            repository.detailNextCursor = "cursor-newer"
            stateHolder.refreshOpenConversation()

            val detail = stateHolder.state.value.detail
            assertEquals(listOf("message-1", "message-2"), detail?.messages?.map { it.messageId })
            assertEquals("cursor-old", detail?.nextCursor)
        }

    @Test
    fun staleOpenResultIgnored() =
        runTest {
            val staleHold = CompletableDeferred<Unit>()
            val repository = FakeConversationRepository().apply { detailHolds["conversation-z"] = staleHold }
            val stateHolder = ConversationStateHolder(repository)
            // MC-5 (M27): tap chat Z (slow), then chat 1 before Z answers.
            val staleOpen = async { stateHolder.openConversationById("conversation-z", viewerUserId = "viewer") }
            runCurrent()
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            staleHold.complete(Unit)
            staleOpen.await()

            assertEquals(
                "conversation-1",
                stateHolder.state.value.detail
                    ?.conversation
                    ?.conversationId,
                "Z's late answer never shows",
            )
            assertEquals(listOf("conversation-1"), repository.readMarks, "and Z is never marked read")
        }

    @Test
    fun aRefetchThatLandsAfterAnotherChatOpenedMarksNothingRead() =
        runTest {
            val repository = FakeConversationRepository()
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            val refreshHold = CompletableDeferred<Unit>()
            repository.detailHolds["conversation-1"] = refreshHold
            repository.detailHolds["conversation-2"] = CompletableDeferred(Unit)

            // MC-5 (M27): chat 1's refetch is slow; chat 2 opens before it answers.
            val refreshing = async { stateHolder.refreshOpenConversation() }
            runCurrent()
            stateHolder.openConversationById("conversation-2", viewerUserId = "viewer")
            refreshHold.complete(Unit)
            refreshing.await()

            assertEquals(listOf("conversation-1", "conversation-2"), repository.readMarks, "chat 1 is not marked read again")
            assertEquals(
                "conversation-2",
                stateHolder.state.value.detail
                    ?.conversation
                    ?.conversationId,
            )
        }

    @Test
    fun typingStartedAddsAndExpiresParticipantForOpenConversation() =
        runTest {
            val repository = FakeConversationRepository()
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            stateHolder.applyTypingStarted(
                conversationId = "conversation-1",
                actorUserId = "target",
                actorDisplayName = "Maya",
            )

            assertEquals(
                listOf("Maya"),
                stateHolder.state.value.typingParticipants
                    .map { it.displayName },
            )

            stateHolder.clearExpiredTypingIndicators(nowMillis = Long.MAX_VALUE)

            assertEquals(emptyList(), stateHolder.state.value.typingParticipants)
        }

    @Test
    fun typingStartedIgnoresOwnAndOtherConversationEvents() =
        runTest {
            val repository = FakeConversationRepository()
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            stateHolder.applyTypingStarted(
                conversationId = "other-conversation",
                actorUserId = "target",
                actorDisplayName = "Maya",
            )
            stateHolder.applyTypingStarted(
                conversationId = "conversation-1",
                actorUserId = "viewer",
                actorDisplayName = "You",
            )

            assertEquals(emptyList(), stateHolder.state.value.typingParticipants)
        }

    @Test
    fun typingSignalIsThrottledAndStopIsSentOnce() =
        runTest {
            val repository = FakeConversationRepository()
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            stateHolder.sendTypingSignal(isTyping = true)
            stateHolder.sendTypingSignal(isTyping = true)
            stateHolder.sendTypingStopped("conversation-1")
            stateHolder.sendTypingStopped("conversation-1")

            assertEquals(
                listOf("conversation-1" to true, "conversation-1" to false),
                repository.typingCalls,
            )
        }

    @Test
    fun unmatchEndsTheMatchWithTheServerNamedPersonAndClosesTheChat() =
        runTest {
            val repository = FakeConversationRepository()
            repository.conversation = repository.conversation.copy(matchedUserId = "target")
            repository.detailConversation = repository.conversation
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            val unmatched = stateHolder.unmatch()

            assertTrue(unmatched)
            assertEquals(listOf("target"), repository.unmatchedTargets)
            // P-8: the open conversation's id goes along, so a Psync couple group ends as a whole.
            assertEquals(listOf<String?>("conversation-1"), repository.unmatchedConversationIds)
            assertFalse(stateHolder.state.value.visible)
        }

    @Test
    fun aSwipeMatchNamingAPsyncGroupOpensThatGroupById() =
        runTest {
            val repository = FakeConversationRepository()
            repository.detailConversation = repository.conversation.copy(conversationId = "psync-group-1", kind = "group", origin = "psync")
            val stateHolder = ConversationStateHolder(repository)

            stateHolder.openSwipeMatch(
                MatchDto(
                    matchId = "match-1",
                    matchedUserId = "target",
                    matchedDisplayName = "Maya",
                    matchedPhotoUrl = null,
                    createdAt = "2026-12-07T18:00:00Z",
                    conversationId = "psync-group-1",
                ),
                viewerUserId = "viewer",
            )

            assertEquals(emptyList(), repository.createdDirectTargets)
            assertEquals("psync-group-1", repository.detailRequests.first())
            assertEquals(
                "psync-group-1",
                stateHolder.state.value.detail
                    ?.conversation
                    ?.conversationId,
            )
        }

    @Test
    fun aSwipeMatchWithoutAConversationIdStillGetsOrCreatesTheOneToOne() =
        runTest {
            val repository = FakeConversationRepository()
            val stateHolder = ConversationStateHolder(repository)

            stateHolder.openSwipeMatch(
                MatchDto(
                    matchId = "match-1",
                    matchedUserId = "target",
                    matchedDisplayName = "Maya",
                    matchedPhotoUrl = null,
                    createdAt = "2026-12-07T18:00:00Z",
                ),
                viewerUserId = "viewer",
            )

            assertEquals(listOf("target" to "swipe"), repository.createdDirectTargets)
            assertEquals(emptyList(), repository.detailRequests)
        }

    @Test
    fun overflowBlockBlocksTheOtherPersonOfADirectChatAndClosesIt() =
        runTest {
            val repository = FakeConversationRepository()
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            assertTrue(stateHolder.blockParticipant())

            assertEquals(listOf("target"), repository.blockedTargets)
            assertFalse(stateHolder.state.value.visible)
        }

    @Test
    fun overflowBlockSendsTheCounterpartDownTheAppWideRemovalPath() =
        runTest {
            val repository = FakeConversationRepository()
            val profileDetail = ProfileDetailStateHolder(SamplePublicProfileRepository())
            val stateHolder = ConversationStateHolder(repository, onParticipantBlocked = profileDetail::notifyBlocked)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            val removed = async { profileDetail.removedProfiles.first() }
            runCurrent()

            assertTrue(stateHolder.blockParticipant())

            assertEquals("target", removed.await(), "the Grid and Favorites drop the blocked person's tile")
        }

    @Test
    fun aFailedOverflowBlockRemovesNobody() =
        runTest {
            val repository = FakeConversationRepository()
            repository.blockResult = AppResult.Failure(AppError("NETWORK_ERROR", "Check your connection."))
            val removed = mutableListOf<String>()
            val stateHolder = ConversationStateHolder(repository, onParticipantBlocked = { removed += it })
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            assertFalse(stateHolder.blockParticipant())

            assertEquals(emptyList(), removed)
        }

    @Test
    fun overflowReportFilesAProfileReportAndKeepsTheChatOpen() =
        runTest {
            val repository = FakeConversationRepository()
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            stateHolder.reportParticipant("spam_or_fake_profile")

            assertEquals(listOf("target" to "spam_or_fake_profile"), repository.reportedProfiles)
            assertTrue(stateHolder.state.value.visible)
            assertTrue(stateHolder.state.value.reportFeedback != null)
        }

    @Test
    fun overflowBlockAndReportDoNothingInAGroup() =
        runTest {
            val repository = FakeConversationRepository()
            repository.conversation = repository.conversation.copy(kind = "group")
            repository.detailConversation = repository.conversation
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            assertFalse(stateHolder.blockParticipant())
            stateHolder.reportParticipant("spam_or_fake_profile")

            assertEquals(emptyList(), repository.blockedTargets)
            assertEquals(emptyList(), repository.reportedProfiles)
        }

    @Test
    fun overflowBlockNeverPicksFromADirectChatWithAnInvitedThirdSeat() =
        runTest {
            val repository = FakeConversationRepository()
            repository.conversation =
                repository.conversation.copy(
                    participants =
                        listOf(
                            ConversationParticipantDto("partner", "My partner", status = ConversationParticipantStatus.INVITED),
                            ConversationParticipantDto("viewer", "You"),
                            ConversationParticipantDto("target", "Maya"),
                        ),
                )
            repository.detailConversation = repository.conversation
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            assertEquals(null, stateHolder.state.value.directCounterpart)
            assertFalse(stateHolder.blockParticipant())
            assertEquals(emptyList(), repository.blockedTargets)
        }

    @Test
    fun unmatchDoesNothingWithoutAServerNamedMatch() =
        runTest {
            val repository = FakeConversationRepository()
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            assertFalse(stateHolder.unmatch())
            assertEquals(emptyList(), repository.unmatchedTargets)
            assertTrue(stateHolder.state.value.visible)
        }

    @Test
    fun aFailedUnmatchKeepsTheChatOpenWithTheError() =
        runTest {
            val repository = FakeConversationRepository()
            repository.conversation = repository.conversation.copy(matchedUserId = "target")
            repository.detailConversation = repository.conversation
            repository.unmatchResult = AppResult.Failure(AppError("RATE_LIMITED", "Slow down."))
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            assertFalse(stateHolder.unmatch())
            val state = stateHolder.state.value
            assertTrue(state.visible)
            assertFalse(state.isUnmatching)
            assertEquals("Slow down.", state.errorMessage)
        }

    @Test
    fun unmatchAndReportFilesTheReportFirstThenUnmatches() =
        runTest {
            val repository = FakeConversationRepository()
            repository.conversation = repository.conversation.copy(matchedUserId = "target")
            repository.detailConversation = repository.conversation
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            assertTrue(stateHolder.unmatchAndReport("harassment_or_threats"))

            assertEquals(listOf("target" to "harassment_or_threats"), repository.reportedProfiles)
            assertEquals(listOf("target"), repository.unmatchedTargets)
            assertFalse(stateHolder.state.value.visible)
        }

    @Test
    fun aPsyncGroupUnmatchThatEndsBothMatchesOffersNoCombinedReportButStillUnmatches() =
        runTest {
            val repository = FakeConversationRepository()
            // P-8: the target of a Psync couple group with both partners in it: Unmatch ends both, names nobody.
            repository.conversation =
                repository.conversation.copy(
                    kind = "group",
                    origin = "psync",
                    matchedUserId = "target",
                    unmatchEndsPsyncMatch = true,
                )
            repository.detailConversation = repository.conversation
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            assertFalse(stateHolder.unmatchAndReport("harassment_or_threats"))
            assertEquals(emptyList(), repository.reportedProfiles)
            assertEquals(emptyList(), repository.unmatchedTargets)
            assertTrue(stateHolder.state.value.visible)

            assertTrue(stateHolder.unmatch())
            assertEquals(listOf("target"), repository.unmatchedTargets)
            assertEquals(listOf<String?>("conversation-1"), repository.unmatchedConversationIds)
        }

    @Test
    fun aFailedReportLeavesTheMatchInPlace() =
        runTest {
            val repository = FakeConversationRepository()
            repository.conversation = repository.conversation.copy(matchedUserId = "target")
            repository.detailConversation = repository.conversation
            repository.reportProfileResult = AppResult.Failure(AppError("RATE_LIMITED", "Slow down."))
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")

            assertFalse(stateHolder.unmatchAndReport("spam_or_fake_profile"))

            val state = stateHolder.state.value
            assertEquals(emptyList(), repository.unmatchedTargets)
            assertTrue(state.visible)
            assertFalse(state.isUnmatching)
            assertEquals("Slow down.", state.errorMessage)
        }

    private suspend fun ConversationStateHolder.openSecondChat(repository: FakeConversationRepository) {
        repository.detailHolds["conversation-2"] = CompletableDeferred(Unit)
        openConversationById("conversation-2", viewerUserId = "viewer")
    }

    private fun ConversationStateHolder.assertSecondChatUntouched() {
        val current = state.value
        assertTrue(current.visible)
        assertEquals("conversation-2", current.detail?.conversation?.conversationId)
        assertNull(current.errorMessage)
        assertNull(current.partnerInviteFeedback)
        assertFalse(current.isRespondingToInvite)
        assertFalse(current.isUnmatching)
        assertFalse(current.isBlocking)
    }

    private fun ConversationStateHolder.assertStillClosed() {
        assertFalse(state.value.visible)
        assertNull(state.value.detail)
        assertNull(state.value.errorMessage)
        assertNull(state.value.partnerInviteFeedback)
    }

    private suspend fun invitedChat(
        repository: FakeConversationRepository,
        viewerStatus: String = ConversationParticipantStatus.INVITED,
        partnerInvite: PartnerChatInviteDto? = null,
    ): ConversationStateHolder {
        val invited =
            if (partnerInvite == null) {
                partnerInviteConversation(viewerStatus = viewerStatus)
            } else {
                partnerInviteConversation(viewerStatus = viewerStatus, partnerInvite = partnerInvite)
            }
        repository.conversation = invited
        repository.detailConversation = invited
        val stateHolder = ConversationStateHolder(repository)
        stateHolder.openConversation(invited, viewerUserId = "viewer")
        assertTrue(stateHolder.state.value.canRespondToPartnerInvite)
        return stateHolder
    }

    private fun joinedAccept(): AppResult<ConversationDetailDto> =
        AppResult.Success(
            ConversationDetailDto(
                conversation = partnerInviteConversation(viewerStatus = ConversationParticipantStatus.ACTIVE, partnerInvite = null),
                messages = listOf(message(senderUserId = "maya")),
            ),
        )

    @Test
    fun aLateInviteAcceptNeverLandsOnAnotherChat() =
        runTest {
            // MC-4 review: every partner-invite answer lands only on the chat it was asked for.
            val repository = FakeConversationRepository().apply { acceptResult = joinedAccept() }
            val stateHolder = invitedChat(repository)
            val hold = CompletableDeferred<Unit>()
            repository.acceptHold = hold
            val accept = async { stateHolder.acceptPartnerInvite() }
            runCurrent()
            stateHolder.openSecondChat(repository)

            hold.complete(Unit)
            accept.await()

            stateHolder.assertSecondChatUntouched()
        }

    @Test
    fun aLateInviteAcceptFailureNeverLandsOnAnotherChat() =
        runTest {
            val repository = FakeConversationRepository().apply { acceptResult = AppResult.Failure(AppError("GONE", "Gone.")) }
            val stateHolder = invitedChat(repository)
            val hold = CompletableDeferred<Unit>()
            repository.acceptHold = hold
            val accept = async { stateHolder.acceptPartnerInvite() }
            runCurrent()
            stateHolder.openSecondChat(repository)

            hold.complete(Unit)
            accept.await()

            stateHolder.assertSecondChatUntouched()
        }

    @Test
    fun aLateInviteAcceptNeverReopensADismissedChat() =
        runTest {
            val repository = FakeConversationRepository().apply { acceptResult = joinedAccept() }
            val stateHolder = invitedChat(repository)
            val hold = CompletableDeferred<Unit>()
            repository.acceptHold = hold
            val accept = async { stateHolder.acceptPartnerInvite() }
            runCurrent()
            stateHolder.dismiss()

            hold.complete(Unit)
            accept.await()

            stateHolder.assertStillClosed()
        }

    @Test
    fun aLateInviteDeclineFailureNeverLandsOnAnotherChat() =
        runTest {
            val repository =
                FakeConversationRepository().apply { declineResult = AppResult.Failure(AppError("GONE", "Gone.")) }
            val stateHolder = invitedChat(repository)
            val hold = CompletableDeferred<Unit>()
            repository.declineHold = hold
            val decline = async { stateHolder.declinePartnerInvite() }
            runCurrent()
            stateHolder.openSecondChat(repository)

            hold.complete(Unit)
            decline.await()

            stateHolder.assertSecondChatUntouched()
        }

    // The viewer is the active third party asked to let Maya's partner in: a decline refreshes the chat.
    private val partnerOfMayaInvite =
        PartnerChatInviteDto(
            inviteId = "invite-2",
            inviterUserId = "maya",
            invitedPartnerUserId = "maya-partner",
            thirdPartyStatus = PartnerChatInviteStatus.PENDING,
            partnerStatus = PartnerChatInviteStatus.PENDING,
            createdAt = "2026-05-22T18:00:00Z",
        )

    @Test
    fun aLateDeclineRefreshNeverLandsOnAnotherChat() =
        runTest {
            val repository = FakeConversationRepository()
            val stateHolder =
                invitedChat(repository, viewerStatus = ConversationParticipantStatus.ACTIVE, partnerInvite = partnerOfMayaInvite)
            val hold = CompletableDeferred<Unit>()
            repository.detailHolds["conversation-1"] = hold
            val decline = async { stateHolder.declinePartnerInvite() }
            runCurrent()
            stateHolder.openSecondChat(repository)

            hold.complete(Unit)
            decline.await()

            stateHolder.assertSecondChatUntouched()
        }

    @Test
    fun aLateDeclineRefreshNeverReopensADismissedChat() =
        runTest {
            val repository = FakeConversationRepository()
            val stateHolder =
                invitedChat(repository, viewerStatus = ConversationParticipantStatus.ACTIVE, partnerInvite = partnerOfMayaInvite)
            val hold = CompletableDeferred<Unit>()
            repository.detailHolds["conversation-1"] = hold
            val decline = async { stateHolder.declinePartnerInvite() }
            runCurrent()
            stateHolder.dismiss()

            hold.complete(Unit)
            decline.await()

            stateHolder.assertStillClosed()
        }

    @Test
    fun aLateUnmatchFailureNeverLandsOnAnotherChat() =
        runTest {
            val repository = FakeConversationRepository()
            repository.conversation = repository.conversation.copy(matchedUserId = "target")
            repository.detailConversation = repository.conversation
            repository.unmatchResult = AppResult.Failure(AppError("RATE_LIMITED", "Slow down."))
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            val hold = CompletableDeferred<Unit>()
            repository.unmatchHold = hold
            val unmatch = async { stateHolder.unmatch() }
            runCurrent()
            stateHolder.openSecondChat(repository)

            hold.complete(Unit)
            assertFalse(unmatch.await())

            stateHolder.assertSecondChatUntouched()
        }

    @Test
    fun aLateBlockFailureNeverLandsOnAnotherChat() =
        runTest {
            val repository = FakeConversationRepository()
            repository.blockResult = AppResult.Failure(AppError("RATE_LIMITED", "Slow down."))
            val stateHolder = ConversationStateHolder(repository)
            stateHolder.openConversation(repository.conversation, viewerUserId = "viewer")
            val hold = CompletableDeferred<Unit>()
            repository.blockHold = hold
            val block = async { stateHolder.blockParticipant() }
            runCurrent()
            stateHolder.openSecondChat(repository)

            hold.complete(Unit)
            assertFalse(block.await())

            stateHolder.assertSecondChatUntouched()
        }
}

private class FakeConversationRepository(
    private val initialMessage: MessageDto = message(senderUserId = "viewer"),
) : ConversationRepository {
    var conversation =
        ConversationDto(
            conversationId = "conversation-1",
            kind = "direct",
            origin = "grid",
            participants =
                listOf(
                    ConversationParticipantDto("viewer", "You"),
                    ConversationParticipantDto("target", "Maya"),
                ),
            lastMessage = initialMessage,
            unreadCount = 0,
            updatedAt = "2026-05-22T18:00:00Z",
        )
    var deletedMessageId: String? = null
    val reportedMessages = mutableListOf<Triple<String, String, String>>()
    val unmatchedTargets = mutableListOf<String>()
    val unmatchedConversationIds = mutableListOf<String?>()
    var unmatchResult: AppResult<Unit> = AppResult.Success(Unit)
    val reportedProfiles = mutableListOf<Pair<String, String>>()
    var reportProfileResult: AppResult<Unit> = AppResult.Success(Unit)
    val blockedTargets = mutableListOf<String>()
    var blockResult: AppResult<Unit> = AppResult.Success(Unit)

    // MC-4 review: when set, the request waits for it (a slow answer the user navigates away from).
    var blockHold: CompletableDeferred<Unit>? = null
    var unmatchHold: CompletableDeferred<Unit>? = null
    var acceptHold: CompletableDeferred<Unit>? = null
    var declineHold: CompletableDeferred<Unit>? = null
    var declineResult: AppResult<ConversationPartnerInviteResponseDto> =
        AppResult.Success(ConversationPartnerInviteResponseDto(status = ConversationParticipantStatus.DECLINED))

    override suspend fun blockUser(targetUserId: String): AppResult<Unit> {
        blockedTargets += targetUserId
        blockHold?.await()
        return blockResult
    }

    override suspend fun reportProfile(
        reportedUserId: String,
        category: String,
    ): AppResult<Unit> {
        reportedProfiles += reportedUserId to category
        return reportProfileResult
    }

    override suspend fun unmatch(
        targetUserId: String,
        conversationId: String?,
    ): AppResult<Unit> {
        unmatchedConversationIds += conversationId
        unmatchedTargets += targetUserId
        unmatchHold?.await()
        return unmatchResult
    }

    override suspend fun reportMessage(
        reportedUserId: String,
        messageId: String,
        category: String,
    ): AppResult<Unit> {
        reportedMessages += Triple(reportedUserId, messageId, category)
        return AppResult.Success(Unit)
    }

    var detailMessage: MessageDto = initialMessage
    var detailConversation: ConversationDto = conversation
    var acceptResult: AppResult<ConversationDetailDto> = AppResult.Failure(AppError("UNUSED", "Unused."))
    val typingCalls = mutableListOf<Pair<String, Boolean>>()

    // Records the idempotency key passed to each sendMessage call (in order). When [sendResults] is
    // non-empty, successive calls consume it; otherwise sendMessage returns the default failure.
    val sendIdempotencyKeys = mutableListOf<String?>()

    // MC-5 (M23): when set, a send waits for it (a reply lands while the send is in flight).
    var sendHold: CompletableDeferred<Unit>? = null

    // MC-6 review: a send to one of these conversations waits for its hold (a send hung in one chat only).
    val sendHoldsByConversation = mutableMapOf<String, CompletableDeferred<Unit>>()
    val sendResults = ArrayDeque<AppResult<MessageDto>>()

    val createdDirectTargets = mutableListOf<Pair<String, String>>()
    val detailRequests = mutableListOf<String>()

    override suspend fun createDirectConversation(
        targetUserId: String,
        origin: String,
    ): AppResult<ConversationDetailDto> {
        createdDirectTargets += targetUserId to origin
        return AppResult.Failure(AppError("UNUSED", "Unused."))
    }

    // A held conversation's fetch waits for its hold and answers with that conversation's own id.
    val detailHolds = mutableMapOf<String, CompletableDeferred<Unit>>()

    // MC-4 (M11): when set, the thread fetch answers this (a chat that ended for the viewer: CONVERSATION_NOT_FOUND).
    var detailError: AppError? = null

    override suspend fun getConversationDetail(
        conversationId: String,
        before: String?,
    ): AppResult<ConversationDetailDto> {
        detailRequests += conversationId
        detailHolds[conversationId]?.await()
        detailError?.let { return AppResult.Failure(it) }
        val page = detailMessages ?: listOf(detailMessage)
        return AppResult.Success(
            ConversationDetailDto(
                conversation = detailConversationFor(conversationId).copy(lastMessage = page.last()),
                messages = page,
                nextCursor = detailNextCursor,
            ),
        )
    }

    // MC-5 (M26): when set, the thread fetch answers this page (newest last) and cursor instead of [detailMessage].
    var detailMessages: List<MessageDto>? = null
    var detailNextCursor: String? = null

    val readMarks = mutableListOf<String>()

    override suspend fun markConversationRead(conversationId: String): AppResult<ConversationDto> {
        readMarks += conversationId
        return AppResult.Success(detailConversationFor(conversationId).copy(unreadCount = 0))
    }

    private fun detailConversationFor(conversationId: String): ConversationDto = if (conversationId in detailHolds) detailConversation.copy(conversationId = conversationId) else detailConversation

    override suspend fun sendMessage(
        conversationId: String,
        body: String,
        clientIdempotencyKey: String?,
    ): AppResult<MessageDto> {
        sendIdempotencyKeys += clientIdempotencyKey
        sendHold?.await()
        sendHoldsByConversation[conversationId]?.await()
        return if (sendResults.isNotEmpty()) sendResults.removeFirst() else AppResult.Failure(AppError("UNUSED", "Unused."))
    }

    override suspend fun sendTypingIndicator(
        conversationId: String,
        isTyping: Boolean,
    ): AppResult<Unit> {
        typingCalls += conversationId to isTyping
        return AppResult.Success(Unit)
    }

    val sendPhotoCalls = mutableListOf<String>()
    val sendPhotoViewOnce = mutableListOf<Boolean>()
    val sendPhotoKeys = mutableListOf<String?>()
    val revealCalls = mutableListOf<String>()
    val viewOnceOpenCalls = mutableListOf<String>()
    var viewOnceResult: ViewOnceOpenResult = ViewOnceOpenResult.Unavailable
    var viewOnceHold: CompletableDeferred<Unit>? = null

    override suspend fun openViewOncePhoto(messageId: String): ViewOnceOpenResult {
        viewOnceOpenCalls += messageId
        viewOnceHold?.await()
        return viewOnceResult
    }

    override suspend fun sendPhoto(
        conversationId: String,
        contentType: String,
        byteSize: Long,
        pixelWidth: Int?,
        pixelHeight: Int?,
        bytes: ByteArray,
        viewOnce: Boolean,
        clientIdempotencyKey: String?,
    ): AppResult<MessageDto> {
        sendPhotoCalls += contentType
        sendPhotoViewOnce += viewOnce
        sendPhotoKeys += clientIdempotencyKey
        return AppResult.Success(
            message(senderUserId = "viewer", body = "").copy(
                messageId = "photo-1",
                mediaAssetId = "asset-1",
                mediaUrl = "https://media.example/photo-1",
                mediaRevealed = true,
            ),
        )
    }

    override suspend fun revealMedia(messageId: String): AppResult<MessageDto> {
        revealCalls += messageId
        return AppResult.Success(
            message(senderUserId = "target", body = "").copy(
                messageId = messageId,
                mediaAssetId = "asset-1",
                mediaUrl = "https://media.example/$messageId",
                mediaRevealed = true,
            ),
        )
    }

    override suspend fun deleteMessage(messageId: String): AppResult<MessageDto> {
        deletedMessageId = messageId
        return AppResult.Success(
            initialMessage.copy(
                body = "",
                deliveryStatus = "deleted",
                deletedAt = "2026-05-22T18:01:00Z",
            ),
        )
    }

    override suspend fun inviteLinkedPartner(conversationId: String): AppResult<ConversationDto> = AppResult.Failure(AppError("UNUSED", "Unused."))

    override suspend fun acceptPartnerInvite(
        conversationId: String,
        inviteId: String?,
    ): AppResult<ConversationDetailDto> {
        acceptHold?.await()
        if (acceptResult is AppResult.Success) {
            detailConversation = (acceptResult as AppResult.Success<ConversationDetailDto>).value.conversation
        }
        return acceptResult
    }

    override suspend fun declinePartnerInvite(
        conversationId: String,
        inviteId: String?,
    ): AppResult<ConversationPartnerInviteResponseDto> {
        declineHold?.await()
        return declineResult
    }

    // MC-4 review: when set, a leave waits for it (a slow leave the user navigates away from).
    var leaveHold: CompletableDeferred<Unit>? = null

    override suspend fun leaveConversation(conversationId: String): AppResult<ConversationPartnerInviteResponseDto> {
        leaveHold?.await()
        return AppResult.Success(ConversationPartnerInviteResponseDto(status = ConversationParticipantStatus.LEFT))
    }
}

private fun pickedPhoto(): com.pynapli.app.media.PickedMediaForUpload =
    com.pynapli.app.media.PickedMediaForUpload(
        contentType = "image/jpeg",
        byteSize = 4,
        pixelWidth = 800,
        pixelHeight = 600,
        bytes = byteArrayOf(1, 2, 3, 4),
    )

private fun viewOnceMessage(): MessageDto =
    message(senderUserId = "target", body = "", messageId = "vo-1").copy(
        mediaAssetId = "asset-vo",
        mediaContentType = "image/jpeg",
        viewOnce = true,
    )

private fun ConversationUiState.viewOnceMessage(): MessageDto? = detail?.messages?.firstOrNull { it.messageId == "vo-1" }

/** The open conversation with the view-once photo in it, as the holder has it once the thread loaded. */
private fun openViewOnceState(repository: FakeConversationRepository): ConversationUiState =
    ConversationUiState(
        viewerUserId = "viewer",
        detail = ConversationDetailDto(conversation = repository.conversation, messages = listOf(viewOnceMessage())),
    )

private fun ConversationUiState.withConversationId(conversationId: String): ConversationUiState {
    val current = detail ?: return this
    return copy(detail = current.copy(conversation = current.conversation.copy(conversationId = conversationId)))
}

/** A plain [ConversationStateAccess], so a test can change the open conversation the way no holder path does. */
private class TestConversationState(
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

private fun message(
    senderUserId: String,
    body: String = "Original",
    messageId: String = "message-1",
): MessageDto =
    MessageDto(
        messageId = messageId,
        conversationId = "conversation-1",
        senderUserId = senderUserId,
        body = body,
        createdAt = "2026-05-22T18:00:00Z",
        status = "visible",
        deliveryStatus = "sent",
    )

private fun partnerInviteConversation(
    viewerStatus: String,
    partnerInvite: PartnerChatInviteDto? =
        PartnerChatInviteDto(
            inviteId = "invite-1",
            inviterUserId = "maya",
            invitedPartnerUserId = "viewer",
            thirdPartyStatus = PartnerChatInviteStatus.ACCEPTED,
            partnerStatus = PartnerChatInviteStatus.PENDING,
            createdAt = "2026-05-22T18:00:00Z",
        ),
): ConversationDto =
    ConversationDto(
        conversationId = "conversation-1",
        kind = "group",
        origin = "grid",
        participants =
            listOf(
                ConversationParticipantDto(
                    userId = "viewer",
                    displayName = "You",
                    status = viewerStatus,
                    invitedByUserId = "maya",
                ),
                ConversationParticipantDto(
                    userId = "maya",
                    displayName = "Maya",
                    status = ConversationParticipantStatus.ACTIVE,
                ),
            ),
        unreadCount = 0,
        updatedAt = "2026-05-22T18:00:00Z",
        partnerInvite = partnerInvite,
    )

private fun delta(type: String): MessageDeltaDto = MessageDeltaDto(type = type, conversationId = "conversation-1", occurredAt = "2026-05-22T18:01:00Z")

/** The inbox side of a realtime delta: [conversations] on every fetch. */
private class EmptyInbox(
    private val conversations: List<ConversationDto> = emptyList(),
) : MessagesRepository {
    override suspend fun listConversations(): AppResult<ConversationListResponseDto> = AppResult.Success(ConversationListResponseDto(items = conversations))

    override suspend fun acceptPartnerInvite(
        conversationId: String,
        inviteId: String?,
    ): AppResult<ConversationDetailDto> = AppResult.Failure(AppError("UNUSED", "Unused."))

    override suspend fun declinePartnerInvite(
        conversationId: String,
        inviteId: String?,
    ): AppResult<ConversationPartnerInviteResponseDto> = AppResult.Failure(AppError("UNUSED", "Unused."))
}
