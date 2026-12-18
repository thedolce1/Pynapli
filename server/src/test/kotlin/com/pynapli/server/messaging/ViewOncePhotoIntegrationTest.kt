package com.pynapli.server.messaging

import com.pynapli.server.account.JdbcAccountDataExportArchiver
import com.pynapli.server.grid.insertActiveProfileLink
import com.pynapli.server.media.JdbcMediaCleanupRepository
import com.pynapli.server.media.JdbcMediaRepository
import com.pynapli.server.media.MediaAssetUrlResolver
import com.pynapli.server.media.MediaObjectMissingException
import com.pynapli.server.media.MediaObjectStore
import com.pynapli.server.media.MediaServiceMessageMediaGateway
import com.pynapli.server.media.StaticMediaUploadSigner
import com.pynapli.server.retention.DataRetentionService
import com.pynapli.server.safety.JdbcBlockRepository
import com.pynapli.server.swipe.UnmatchLookup
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.ConversationParticipantStatus
import com.pynapli.shared.network.dto.MessageDeltaType
import com.pynapli.shared.network.dto.SendMediaMessageRequestDto
import com.pynapli.shared.network.dto.SendMessageRequestDto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * MC-VO: view-once chat photos end to end against Postgres: the send flag and the no-URL rule on every read
 * path, the single open route (bytes once per recipient, the 30 s re-serve window, concurrent opens), every
 * refusal (sender, legacy reveal, block, unmatch, joiner after the photo, delete for everyone), "Opened" for the
 * sender in a 3-person thread, the delta, the spent soft-delete and MC-1's purge with its evidence hold, the
 * export, and the end of disappearing-message timers.
 */
class ViewOncePhotoIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val store = InMemoryObjectStore()
    private val signedAssets = CopyOnWriteArrayList<UUID>()
    private val unmatchedPairs = CopyOnWriteArrayList<Pair<UUID, UUID>>()
    private val broadcaster = MessageBroadcaster()

    private val sender = UUID.fromString("00000000-0000-0000-0000-00000000f0a1")
    private val recipient = UUID.fromString("00000000-0000-0000-0000-00000000f0a2")
    private val partner = UUID.fromString("00000000-0000-0000-0000-00000000f0a3")
    private val other = UUID.fromString("00000000-0000-0000-0000-00000000f0a4")

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
        listOf(sender to "Sender", recipient to "Recipient", partner to "Partner", other to "Other").forEach { (id, name) ->
            dataSource.insertUserWithProfile(id, name)
        }
    }

    @Test
    fun aViewOnceSendStoresTheFlagAndNobodyGetsAUrl() =
        runBlocking<Unit> {
            val service = service()
            val chat = chat()
            val asset = storedAsset()
            val request = SendMediaMessageRequestDto(mediaAssetId = "$asset", clientIdempotencyKey = "vo-1", viewOnce = true)

            val sent = service.sendMediaMessage(sender, chat, request)
            val replay = service.sendMediaMessage(sender, chat, request)

            assertEquals(true, dataSource.queryBoolean("SELECT view_once FROM messages WHERE id = ?::uuid", sent.messageId))
            assertEquals(sent.messageId, replay.messageId, "the replay answers with the original")
            for (message in listOf(sent, replay)) {
                assertTrue(message.viewOnce)
                assertNull(message.mediaUrl, "not even the sender gets a URL")
                assertFalse(message.mediaRevealed)
            }
            for (viewer in listOf(sender, recipient)) {
                val thread = service.getConversationDetail(viewer, chat).messages.single()
                assertTrue(thread.viewOnce)
                assertNull(thread.mediaUrl, "thread page")
                assertEquals("$asset", thread.mediaAssetId, "the tile can still be laid out")
                val last =
                    service
                        .listConversations(viewer)
                        .items
                        .single()
                        .lastMessage!!
                assertTrue(last.viewOnce)
                assertNull(last.mediaUrl, "inbox lastMessage")
            }
            assertTrue(signedAssets.isEmpty(), "no URL was ever signed for the asset")
        }

    @Test
    fun aViewOncePhotoRefusesACaption() =
        runBlocking<Unit> {
            val service = service()
            val chat = chat()
            val request = SendMediaMessageRequestDto(mediaAssetId = "${storedAsset()}", body = "caption", viewOnce = true)

            val error = assertFailsWith<MessagingException> { service.sendMediaMessage(sender, chat, request) }

            assertEquals("VIEW_ONCE_NO_CAPTION", error.code)
            assertEquals(0, dataSource.count("SELECT count(*) FROM messages WHERE conversation_id = '$chat'"))
        }

    @Test
    fun theRecipientOpensOnceAndGetsBytes() =
        runBlocking<Unit> {
            val service = service()
            val chat = chat()
            val asset = storedAsset()
            val sent = sendViewOnce(service, chat, asset)

            val opened = service.openViewOncePhoto(recipient, sent)

            assertTrue(store.bytesOf(asset).contentEquals(opened.bytes), "the stored bytes")
            assertEquals("image/jpeg", opened.contentType)
            assertEquals(1, reveals(sent))
            val seen = service.getConversationDetail(recipient, chat).messages.single()
            assertTrue(seen.viewOnceOpened)
            assertNull(seen.mediaUrl, "an open never becomes a URL")

            dataSource.exec("UPDATE message_media_reveals SET revealed_at = now() - interval '31 seconds' WHERE message_id = ?::uuid", sent)
            val again = assertFailsWith<MessagingException> { service.openViewOncePhoto(recipient, sent) }
            assertEquals("VIEW_ONCE_ALREADY_OPENED", again.code)
        }

    @Test
    fun aSecondOpenInsideTheGraceWindowReturnsTheSameBytes() =
        runBlocking<Unit> {
            val service = service()
            val chat = chat()
            val asset = storedAsset()
            val sent = sendViewOnce(service, chat, asset)

            val first = service.openViewOncePhoto(recipient, sent)
            val second = service.openViewOncePhoto(recipient, sent)

            assertTrue(first.bytes.contentEquals(second.bytes), "a lost response can be fetched again for 30 s")
            assertEquals(1, reveals(sent))
            assertNotNull(dataSource.assetDeletedAt(asset), "spent at the first open, yet re-served from storage")
        }

    @Test
    fun concurrentOpensProduceOneLedgerRow() =
        runBlocking<Unit> {
            val service = service()
            val chat = chat()
            val asset = storedAsset()
            val sent = sendViewOnce(service, chat, asset)

            val results =
                (1..2)
                    .map { async(Dispatchers.IO) { service.openViewOncePhoto(recipient, sent) } }
                    .awaitAll()

            assertEquals(1, reveals(sent), "exactly one open is recorded")
            results.forEach { assertTrue(store.bytesOf(asset).contentEquals(it.bytes), "both calls got the bytes") }
        }

    @Test
    fun theSenderCannotOpenTheirOwnViewOncePhoto() =
        runBlocking<Unit> {
            val service = service()
            val sent = sendViewOnce(service, chat(), storedAsset())

            val error = assertFailsWith<MessagingException> { service.openViewOncePhoto(sender, sent) }

            assertEquals("VIEW_ONCE_NOT_AVAILABLE", error.code)
            assertEquals(0, reveals(sent))
        }

    @Test
    fun theLegacyRevealRouteRefusesAViewOncePhoto() =
        runBlocking<Unit> {
            val service = service()
            val sent = sendViewOnce(service, chat(), storedAsset())

            val error = assertFailsWith<MessagingException> { service.revealMessageMedia(recipient, sent) }

            assertEquals("VIEW_ONCE_NOT_AVAILABLE", error.code)
            assertEquals(0, reveals(sent), "no ledger row through /reveal")
            assertTrue(signedAssets.isEmpty(), "no URL through /reveal")
        }

    @Test
    fun openIsRefusedAfterBlock() =
        runBlocking<Unit> {
            val service = service()
            val sent = sendViewOnce(service, chat(), storedAsset())
            JdbcBlockRepository(dataSource).block(blockerUserId = recipient, blockedUserId = sender, reason = null)

            assertFailsWith<MessagingException> { service.openViewOncePhoto(recipient, sent) }
            assertEquals(0, reveals(sent))
        }

    @Test
    fun openIsRefusedAfterUnmatch() =
        runBlocking<Unit> {
            val service = service()
            val sent = sendViewOnce(service, chat(), storedAsset())
            unmatchedPairs += sender to recipient

            assertFailsWith<MessagingException> { service.openViewOncePhoto(recipient, sent) }
            assertEquals(0, reveals(sent))
        }

    @Test
    fun openIsRefusedForAJoinerAfterTheMessage() =
        runBlocking<Unit> {
            val service = service()
            val chat = chat()
            val sent = sendViewOnce(service, chat, storedAsset())
            seatPartner(chat)

            val error = assertFailsWith<MessagingException> { service.openViewOncePhoto(partner, sent) }

            assertEquals("VIEW_ONCE_NOT_AVAILABLE", error.code, "RT-1: never a photo from before they joined")
            assertEquals(0, reveals(sent))
        }

    @Test
    fun openIsRefusedAfterDeleteForEveryone() =
        runBlocking<Unit> {
            val service = service()
            val sent = sendViewOnce(service, chat(), storedAsset())
            service.deleteOwnMessage(sender, sent)

            val error = assertFailsWith<MessagingException> { service.openViewOncePhoto(recipient, sent) }

            assertEquals("VIEW_ONCE_NOT_AVAILABLE", error.code)
            assertEquals(0, reveals(sent))
        }

    @Test
    fun theSenderSeesOpenedOnlyWhenEveryEligibleRecipientOpened() =
        runBlocking<Unit> {
            val service = service()
            val chat = chat()
            seatPartner(chat)
            val asset = storedAsset()
            val sent = sendViewOnce(service, chat, asset)

            suspend fun senderSeesOpened() = service.getConversationDetail(sender, chat).messages.single { it.messageId == sent }

            assertFalse(senderSeesOpened().viewOnceOpened, "nobody opened it yet")
            service.openViewOncePhoto(recipient, sent)
            assertFalse(senderSeesOpened().viewOnceOpened, "one of two recipients opened it")
            assertNull(dataSource.assetDeletedAt(asset), "not spent while a recipient has not opened it")
            assertTrue(
                service
                    .getConversationDetail(recipient, chat)
                    .messages
                    .single { it.messageId == sent }
                    .viewOnceOpened,
            )
            assertFalse(
                service
                    .getConversationDetail(partner, chat)
                    .messages
                    .single { it.messageId == sent }
                    .viewOnceOpened,
            )

            service.openViewOncePhoto(partner, sent)

            assertTrue(senderSeesOpened().viewOnceOpened, "every eligible recipient opened it")
            assertNull(senderSeesOpened().mediaUrl)
            assertNotNull(dataSource.assetDeletedAt(asset), "spent for everyone: the asset is soft-deleted")
        }

    @Test
    fun openingPublishesConversationUpdatedToTheSender() =
        runBlocking<Unit> {
            val service = service()
            val chat = chat()
            val sent = sendViewOnce(service, chat, storedAsset())
            val deltas = CopyOnWriteArrayList<MessageRealtimeDelta>()
            val collector = launch(Dispatchers.Unconfined) { broadcaster.deltas.collect { deltas += it } }
            try {
                service.openViewOncePhoto(recipient, sent)
                withTimeoutOrNull(2_000) { while (deltas.none { it.recipientUserId == sender }) delay(10) }
            } finally {
                collector.cancel()
            }

            val toSender = deltas.filter { it.recipientUserId == sender }
            assertEquals(listOf(MessageDeltaType.CONVERSATION_UPDATED), toSender.map { it.type })
            assertEquals(UUID.fromString(chat), toSender.single().conversationId)
            assertNull(toSender.single().messageId, "ids only: the conversation, nothing about the photo")
        }

    @Test
    fun aSpentViewOnceAssetIsSoftDeletedAndPurgedAfterRetention() =
        runBlocking<Unit> {
            val service = service()
            val asset = storedAsset()
            val sent = sendViewOnce(service, chat(), asset)
            service.openViewOncePhoto(recipient, sent)

            assertNotNull(dataSource.assetDeletedAt(asset), "spent: soft-deleted in the claim")
            sweep()

            assertTrue(dataSource.assetStoragePurged(asset), "MC-1's purge removes the bytes after retention")
            dataSource.exec("UPDATE message_media_reveals SET revealed_at = now() - interval '31 seconds' WHERE message_id = ?::uuid", sent)
            val error = assertFailsWith<MessagingException> { service.openViewOncePhoto(recipient, sent) }
            assertEquals("VIEW_ONCE_ALREADY_OPENED", error.code)
        }

    @Test
    fun aReportedSpentViewOnceAssetIsHeldFromPurge() =
        runBlocking<Unit> {
            val service = service()
            val asset = storedAsset()
            val sent = sendViewOnce(service, chat(), asset)
            service.openViewOncePhoto(recipient, sent)
            val reportId = UUID.randomUUID()
            dataSource.exec(
                "INSERT INTO safety_reports (id, reporter_user_id, reported_user_id, target_type, target_id, category, status) " +
                    "VALUES (?, ?, ?, 'message', ?, 'harassment_or_threats', 'open')",
                reportId,
                recipient,
                sender,
                sent,
            )

            sweep()
            assertFalse(dataSource.assetStoragePurged(asset), "an open report on the message keeps the bytes as evidence")

            dataSource.exec("UPDATE safety_reports SET status = 'resolved' WHERE id = ?", reportId)
            sweep()
            assertTrue(dataSource.assetStoragePurged(asset), "purged once the report closed")
        }

    @Test
    fun aMemberTheSenderHidesFromCannotOpenAndIsNotWaitedOn() =
        runBlocking<Unit> {
            val service = service()
            val chat = chat()
            seatPartner(chat)
            val asset = storedAsset()
            val sent = sendViewOnce(service, chat, asset)
            // "Hide from people you know": the sender's bound row targeting the partner, as the resolver writes it.
            hide(blocker = sender, target = partner)

            assertTrue(service.getConversationDetail(partner, chat).messages.none { it.messageId == sent }, "never shown it")
            val refused = assertFailsWith<MessagingException> { service.openViewOncePhoto(partner, sent) }
            assertEquals("VIEW_ONCE_NOT_AVAILABLE", refused.code, "not by message id either")
            assertEquals(0, reveals(sent))

            service.openViewOncePhoto(recipient, sent)

            val forSender = service.getConversationDetail(sender, chat).messages.single { it.messageId == sent }
            assertTrue(forSender.viewOnceOpened, "the only recipient it is shown to opened it")
            assertNotNull(dataSource.assetDeletedAt(asset), "spent: the hidden member is not waited on")
        }

    @Test
    fun theLastOutstandingRecipientLeavingSpendsThePhoto() =
        runBlocking<Unit> {
            val service = service()
            val chat = chat()
            seatPartner(chat)
            val asset = storedAsset()
            val sent = sendViewOnce(service, chat, asset)
            service.openViewOncePhoto(recipient, sent)
            assertNull(dataSource.assetDeletedAt(asset), "the partner has not opened it yet")

            assertTrue(repository().leaveConversation(partner, UUID.fromString(chat)), "the partner leaves")

            val forSender = service.getConversationDetail(sender, chat).messages.single { it.messageId == sent }
            assertTrue(forSender.viewOnceOpened, "nobody it waits on is left")
            assertNotNull(dataSource.assetDeletedAt(asset), "soft-deleted in the leave transaction")
        }

    @Test
    fun aLaterHideFromTheLastOutstandingMemberIsSpentByTheRetentionSweep() =
        runBlocking<Unit> {
            val service = service()
            val chat = chat()
            seatPartner(chat)
            val asset = storedAsset()
            val sent = sendViewOnce(service, chat, asset)
            service.openViewOncePhoto(recipient, sent)
            assertNull(dataSource.assetDeletedAt(asset), "the partner has not opened it yet")

            // The sender hides from the partner afterwards: the partner can never open it now.
            hide(blocker = sender, target = partner)
            assertTrue(
                service
                    .getConversationDetail(sender, chat)
                    .messages
                    .single { it.messageId == sent }
                    .viewOnceOpened,
            )
            assertNull(dataSource.assetDeletedAt(asset), "no open or leave ran, so nothing spent it yet")

            assertEquals(1, retention().runOnce().spentViewOncePhotos)
            assertNotNull(dataSource.assetDeletedAt(asset), "the sweep spends it: \"Opened\" never keeps the bytes")
            assertEquals(0, retention().runOnce().spentViewOncePhotos, "idempotent")
        }

    @Test
    fun theRetentionSweepPagesPastPhotosStillWaitedOnAndSkipsUnopenedOnes() =
        runBlocking<Unit> {
            val service = service()
            // Waited on: the recipient opened it, the partner has not (and is not hidden).
            val waitedChat = chat()
            seatPartner(waitedChat)
            val waitedAsset = storedAsset()
            service.openViewOncePhoto(recipient, sendViewOnce(service, waitedChat, waitedAsset))
            // Nobody opened it.
            val unopenedAsset = storedAsset()
            sendViewOnce(service, waitedChat, unopenedAsset)
            // Spent with its asset still live (as a photo spent before the sweep existed would be).
            val spentChat = assertNotNull(repository().getOrCreateDirectConversation(sender, other, origin = "grid")).conversationId
            val spentAsset = storedAsset()
            val spent = sendViewOnce(service, "$spentChat", spentAsset)
            service.openViewOncePhoto(other, spent)
            dataSource.exec("UPDATE media_assets SET deleted_at = NULL WHERE id = ?", spentAsset)

            // One conversation per page, whichever id sorts first: the sweep pages past the waited-on one.
            val swept = retention(batchSize = 1).runOnce().spentViewOncePhotos

            assertEquals(1, swept)
            assertNotNull(dataSource.assetDeletedAt(spentAsset))
            assertNull(dataSource.assetDeletedAt(waitedAsset), "the partner can still open it")
            assertNull(dataSource.assetDeletedAt(unopenedAsset), "nobody opened it")
        }

    @Test
    fun everyReadPathAgreesOnOpenedWhenTheSenderHidesFromAMember() =
        runBlocking<Unit> {
            val service = service()
            val chat = chat()
            seatPartner(chat)
            val request = SendMediaMessageRequestDto(mediaAssetId = "${storedAsset()}", clientIdempotencyKey = "vo-hidden", viewOnce = true)
            val sent = service.sendMediaMessage(sender, chat, request).messageId
            service.openViewOncePhoto(recipient, sent)
            // Hidden after the open: the asset stays live (the replay can still prepare it) and the SQL flag still
            // waits on the partner, so only the hide-aware re-check reads "Opened".
            hide(blocker = sender, target = partner)

            val thread = service.getConversationDetail(sender, chat)
            assertTrue(thread.messages.single { it.messageId == sent }.viewOnceOpened, "thread")
            assertEquals(true, thread.conversation.lastMessage?.viewOnceOpened, "the thread's own conversation row")
            val inbox =
                service
                    .listConversations(sender)
                    .items
                    .single { it.conversationId == chat }
            assertEquals(sent, inbox.lastMessage?.messageId)
            assertEquals(true, inbox.lastMessage?.viewOnceOpened, "inbox last message")
            val replay = service.sendMediaMessage(sender, chat, request)
            assertEquals(sent, replay.messageId)
            assertTrue(replay.viewOnceOpened, "a replayed send")
            val single = assertNotNull(repository().recordMediaReveal(sender, UUID.fromString(sent)))
            assertTrue(single.viewOnceAllOpened, "a single-message read")
            val read = assertNotNull(repository().markConversationRead(sender, UUID.fromString(chat)))
            assertEquals(true, read.lastMessage?.viewOnceAllOpened, "the read mark's conversation")
        }

    @Test
    fun manyOwnUnopenedPhotosKeepTheInboxAndThreadCorrectInOneBatchedCheck() =
        runBlocking<Unit> {
            val service = service()
            // The hidden-member chat: opened by the recipient, the hidden partner never shown it -> "Opened".
            val hiddenChat = chat()
            seatPartner(hiddenChat)
            val waited = sendViewOnce(service, hiddenChat, storedAsset())
            service.openViewOncePhoto(recipient, waited)
            val unopenedInThread = List(3) { sendViewOnce(service, hiddenChat, storedAsset()) }
            val hiddenOpened = sendViewOnce(service, hiddenChat, storedAsset())
            service.openViewOncePhoto(recipient, hiddenOpened)
            hide(blocker = sender, target = partner)
            // Six more chats, each ending in one of the sender's own view-once photos; only one is opened.
            val others =
                List(6) { index ->
                    val user = UUID.fromString("00000000-0000-0000-0000-00000000f1${"%02d".format(index)}")
                    dataSource.insertUserWithProfile(user, "Many $index")
                    val chat = assertNotNull(repository().getOrCreateDirectConversation(sender, user, origin = "grid")).conversationId
                    val photo = sendViewOnce(service, "$chat", storedAsset())
                    if (index == 0) service.openViewOncePhoto(user, photo)
                    "$chat" to photo
                }

            val inbox = service.listConversations(sender).items.associateBy { it.conversationId }
            assertEquals(true, inbox.getValue(hiddenChat).lastMessage?.viewOnceOpened, "hidden-aware re-check in the batch")
            assertEquals(hiddenOpened, inbox.getValue(hiddenChat).lastMessage?.messageId)
            others.forEachIndexed { index, (chat, photo) ->
                val last = assertNotNull(inbox.getValue(chat).lastMessage)
                assertEquals(photo, last.messageId)
                assertEquals(index == 0, last.viewOnceOpened, "chat $index")
            }

            val thread = service.getConversationDetail(sender, hiddenChat)
            val opened = thread.messages.filter { it.viewOnce }.associate { it.messageId to it.viewOnceOpened }
            assertEquals(true, opened[waited], "opened before the hide, partner hidden after")
            assertEquals(true, opened[hiddenOpened])
            unopenedInThread.forEach { assertEquals(false, opened[it], "never opened") }
            assertEquals(true, thread.conversation.lastMessage?.viewOnceOpened, "the thread's own conversation row")
        }

    @Test
    fun aLeaveBeforeAnyOpenSpendsNothing() =
        runBlocking<Unit> {
            val service = service()
            val chat = chat()
            seatPartner(chat)
            val asset = storedAsset()
            val sent = sendViewOnce(service, chat, asset)

            assertTrue(repository().leaveConversation(partner, UUID.fromString(chat)))

            assertNull(dataSource.assetDeletedAt(asset), "the recipient can still open it")
            service.openViewOncePhoto(recipient, sent)
            assertNotNull(dataSource.assetDeletedAt(asset))
        }

    @Test
    fun exportCarriesViewOnceAndNoTimerColumn() =
        runBlocking<Unit> {
            val service = service()
            val chat = chat()
            val viewOnce = sendViewOnce(service, chat, storedAsset())
            val plain = service.sendMediaMessage(sender, chat, SendMediaMessageRequestDto(mediaAssetId = "${storedAsset()}")).messageId

            val document =
                Json
                    .parseToJsonElement(
                        JdbcAccountDataExportArchiver(
                            dataSource,
                            contactBlockTokens =
                                com.pynapli.server.contactblocks.ContactBlockTokens
                                    .localDevelopment(),
                            metInPersonAccountData =
                                com.pynapli.server.metinperson.MetInPersonAccountData
                                    .localDevelopment(),
                            incomingActivity = com.pynapli.server.testsupport.NoIncomingActivity,
                        ).buildArchive(sender).bytes.decodeToString(),
                    ).jsonObject

            val sent = (document["sentMessages"] as JsonArray).map { it.jsonObject }

            fun viewOnceOf(messageId: String) =
                sent
                    .single { it["id"]?.jsonPrimitive?.content == messageId }["view_once"]
                    ?.jsonPrimitive
                    ?.content
            assertEquals("t", viewOnceOf(viewOnce), "the export marks the view-once photo")
            assertEquals("f", viewOnceOf(plain), "and not a plain photo")
            val conversations = (document["conversations"] as JsonArray).toString()
            assertFalse(conversations.contains("message_expiry_seconds"), "timers are gone from the export")
        }

    @Test
    fun timersAreGone() =
        runBlocking<Unit> {
            val service = service()
            val chat = chat()
            // As a conversation stood before V195 with a timer on (V75/V190 columns still exist until the drain).
            dataSource.exec("UPDATE conversations SET message_expiry_seconds = 3600 WHERE id = ?::uuid", chat)
            dataSource.exec("UPDATE conversation_participants SET message_expiry_seconds = 3600 WHERE conversation_id = ?::uuid", chat)

            val text = service.sendMessage(sender, chat, SendMessageRequestDto(body = "Hello"))
            val photo = service.sendMediaMessage(sender, chat, SendMediaMessageRequestDto(mediaAssetId = "${storedAsset()}"))

            for (messageId in listOf(text.messageId, photo.messageId)) {
                assertEquals(
                    0,
                    dataSource.count("SELECT count(*) FROM messages WHERE id = '$messageId' AND expires_at IS NOT NULL"),
                    "nothing new is stamped",
                )
            }
            assertEquals(2, service.getConversationDetail(recipient, chat).messages.size)
        }

    @Test
    fun slice3ARecipientGetsTheCopiesNeverTheOriginalOnceTheyAreReady() =
        runBlocking<Unit> {
            val service = service()
            val chat = chat()
            val asset = storedAsset()
            val sent = service.sendMediaMessage(sender, chat, SendMediaMessageRequestDto(mediaAssetId = "$asset")).messageId

            // Before the reveal the recipient gets no URL for any copy.
            val locked = service.getConversationDetail(recipient, chat).messages.single()
            assertNull(locked.mediaUrl)
            assertNull(locked.mediaThumbnailUrl)
            // Not ready yet: a revealed recipient falls back to the original, with no thumbnail.
            val early = service.revealMessageMedia(recipient, sent)
            assertEquals("url://$asset", early.mediaUrl)
            assertNull(early.mediaThumbnailUrl)

            dataSource.exec("UPDATE media_assets SET private_renditions_ready_at = now() WHERE id = ?", asset)

            val forRecipient = service.getConversationDetail(recipient, chat).messages.single()
            assertEquals("view://$asset", forRecipient.mediaUrl, "the recipient gets the 1080 copy, never the original")
            assertEquals("thumb://$asset", forRecipient.mediaThumbnailUrl)
            val inbox =
                service
                    .listConversations(recipient)
                    .items
                    .single()
                    .lastMessage!!
            assertEquals("view://$asset", inbox.mediaUrl, "inbox lastMessage")
            val forSender = service.getConversationDetail(sender, chat).messages.single()
            assertEquals("url://$asset", forSender.mediaUrl, "the sender keeps the original")
            assertEquals("thumb://$asset", forSender.mediaThumbnailUrl)
            // Someone outside the conversation gets nothing, as before.
            assertFailsWith<MessagingException> { service.getConversationDetail(other, chat) }
            assertFailsWith<MessagingException> { service.revealMessageMedia(other, sent) }
        }

    @Test
    fun slice3AViewOnceOpenServesTheViewCopyOnceItIsReadyAndStillNeverAUrl() =
        runBlocking<Unit> {
            val service = service()
            val chat = chat()
            val asset = storedAsset()
            val copy = byteArrayOf(0x10, 0x80.toByte(), 0x01)
            store.put("media/$asset/v1-private-1080.jpg", copy)
            dataSource.exec("UPDATE media_assets SET private_renditions_ready_at = now() WHERE id = ?", asset)
            val sent = sendViewOnce(service, chat, asset)

            val opened = service.openViewOncePhoto(recipient, sent)

            assertTrue(copy.contentEquals(opened.bytes), "the 1080 copy, not the sender's original")
            assertEquals("image/jpeg", opened.contentType)
            for (viewer in listOf(sender, recipient)) {
                val message = service.getConversationDetail(viewer, chat).messages.single()
                assertNull(message.mediaUrl)
                assertNull(message.mediaThumbnailUrl)
            }
            assertFalse(asset in signedAssets)
        }

    @Test
    fun aViewOnceAssetIsNeverSignedOnAnyReadPath() =
        runBlocking<Unit> {
            val service = service()
            val chat = chat()
            val asset = storedAsset()
            val sent = sendViewOnce(service, chat, asset)
            service.openViewOncePhoto(recipient, sent)
            assertFailsWith<MessagingException> { service.revealMessageMedia(recipient, sent) }
            for (viewer in listOf(sender, recipient)) {
                assertNull(
                    service
                        .getConversationDetail(viewer, chat)
                        .messages
                        .single()
                        .mediaUrl,
                )
                assertNull(
                    service
                        .listConversations(viewer)
                        .items
                        .single()
                        .lastMessage
                        ?.mediaUrl,
                )
            }

            assertFalse(asset in signedAssets, "the view-once asset is reachable only through the open route")
        }

    private fun service(): MessagingService =
        MessagingService(
            repository = repository(),
            blockRepository = JdbcBlockRepository(dataSource),
            messageBroadcaster = broadcaster,
            messageMediaGateway =
                MediaServiceMessageMediaGateway(
                    repository = JdbcMediaRepository(dataSource),
                    uploadSigner = StaticMediaUploadSigner("local", "pynapli-dev", "http://localhost/upload"),
                    mediaAssetUrlResolver = RecordingResolver(signedAssets),
                    objectStore = store,
                ),
            unmatchLookup = PairUnmatchLookup(unmatchedPairs),
        )

    private fun repository(): JdbcMessagingRepository =
        JdbcMessagingRepository(
            dataSource,
            contactBlockTokens =
                com.pynapli.server.contactblocks.ContactBlockTokens
                    .localDevelopment(),
        )

    private fun retention(batchSize: Int = 500): DataRetentionService =
        DataRetentionService(
            dataSource,
            batchSize = batchSize,
            contactBlockTokens =
                com.pynapli.server.contactblocks.ContactBlockTokens
                    .localDevelopment(),
        )

    private suspend fun chat(): String {
        val conversation = repository().getOrCreateDirectConversation(sender, recipient, origin = "grid")
        return assertNotNull(conversation).conversationId.toString()
    }

    /** Brings the sender's linked partner into [chat] (both consents), as a partner invite does. */
    private suspend fun seatPartner(chat: String) {
        dataSource.insertActiveProfileLink(userId = sender, linkedUserId = partner)
        dataSource.insertActiveProfileLink(userId = partner, linkedUserId = sender)
        val repository = repository()
        val id = UUID.fromString(chat)
        assertTrue(repository.inviteLinkedPartner(sender, id, partner) is PartnerInviteResult.Invited, "the partner is invited")
        assertNotNull(repository.acceptPartnerInvite(partner, id))
        val approved = assertNotNull(repository.acceptPartnerInvite(recipient, id))
        val seat = approved.conversation.participants.first { it.userId == partner }
        assertEquals(ConversationParticipantStatus.ACTIVE, seat.status, "the partner is in")
    }

    private suspend fun sendViewOnce(
        service: MessagingService,
        chat: String,
        asset: UUID,
    ): String = service.sendMediaMessage(sender, chat, SendMediaMessageRequestDto(mediaAssetId = "$asset", viewOnce = true)).messageId

    /** A sent-ready chat photo of the sender's, with its bytes in [store]. */
    private fun storedAsset(): UUID {
        val assetId = UUID.randomUUID()
        dataSource.exec(
            "INSERT INTO media_assets (id, owner_user_id, media_type, storage_provider, storage_bucket, storage_object_key, " +
                "content_type, byte_size, intended_album_kind, processing_status, moderation_status) " +
                "VALUES (?, ?, 'image', 'local', 'pynapli-dev', ?, 'image/jpeg', 4, 'message', 'ready', 'approved')",
            assetId,
            sender,
            "media/$assetId",
        )
        store.put("media/$assetId", byteArrayOf(0x50, 0x59, assetId.hashCode().toByte(), 0x4F))
        return assetId
    }

    private fun hide(
        blocker: UUID,
        target: UUID,
    ) = dataSource.exec(
        "INSERT INTO contact_blocks (id, blocker_user_id, email_token, target_token) VALUES (?, ?, ?, ?)",
        UUID.randomUUID(),
        blocker,
        "email-token-$target",
        com.pynapli.server.contactblocks.ContactBlockTokens
            .localDevelopment()
            .targetToken(target),
    )

    private fun reveals(messageId: String): Int = dataSource.count("SELECT count(*) FROM message_media_reveals WHERE message_id = '$messageId'")

    private suspend fun sweep() {
        JdbcMediaCleanupRepository(dataSource, objectDeleter = null).purgeStaleAssets(
            abandonedBefore = Instant.EPOCH,
            rejectedBefore = Instant.EPOCH,
            softDeletedBefore = Instant.now().plusSeconds(60),
        )
    }

    private fun DataSource.exec(
        sql: String,
        vararg params: Any,
    ) {
        connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                statement.executeUpdate()
            }
        }
    }

    private fun DataSource.count(sql: String): Int =
        connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }
        }

    private fun DataSource.queryBoolean(
        sql: String,
        param: String,
    ): Boolean =
        connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                statement.setString(1, param)
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getBoolean(1)
                }
            }
        }

    private fun DataSource.assetDeletedAt(assetId: UUID): java.sql.Timestamp? =
        connection.use { connection ->
            connection.prepareStatement("SELECT deleted_at FROM media_assets WHERE id = ?").use { statement ->
                statement.setObject(1, assetId)
                statement.executeQuery().use { rs -> if (rs.next()) rs.getTimestamp(1) else null }
            }
        }

    private fun DataSource.assetStoragePurged(assetId: UUID): Boolean =
        connection.use { connection ->
            connection.prepareStatement("SELECT storage_purged_at IS NOT NULL FROM media_assets WHERE id = ?").use { statement ->
                statement.setObject(1, assetId)
                statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
            }
        }

    private fun DataSource.insertUserWithProfile(
        userId: UUID,
        displayName: String,
    ) {
        exec("INSERT INTO users (id, status) VALUES (?, 'active')", userId)
        exec(
            "INSERT INTO profiles (user_id, display_name, moderation_status, visibility_status) VALUES (?, ?, 'approved', 'visible')",
            userId,
            displayName,
        )
        exec("INSERT INTO discovery_settings (user_id) VALUES (?)", userId)
    }
}

/** Object storage in memory, keyed by object key; never logs. */
private class InMemoryObjectStore : MediaObjectStore {
    private val objects = ConcurrentHashMap<String, ByteArray>()

    fun put(
        key: String,
        bytes: ByteArray,
    ) {
        objects[key] = bytes
    }

    fun bytesOf(assetId: UUID): ByteArray = objects.getValue("media/$assetId")

    override fun supports(storageProvider: String): Boolean = true

    override suspend fun read(
        storageBucket: String,
        objectKey: String,
        mediaAssetId: UUID,
        maxBytes: Long,
    ): ByteArray = objects[objectKey] ?: throw MediaObjectMissingException()

    override suspend fun readHead(
        storageBucket: String,
        objectKey: String,
        mediaAssetId: UUID,
        count: Int,
    ): ByteArray = read(storageBucket, objectKey, mediaAssetId, Long.MAX_VALUE).take(count).toByteArray()

    override suspend fun write(
        storageBucket: String,
        objectKey: String,
        mediaAssetId: UUID,
        bytes: ByteArray,
        contentType: String,
    ) {
        objects[objectKey] = bytes
    }

    override suspend fun writeDerived(
        storageBucket: String,
        objectKey: String,
        mediaAssetId: UUID,
        bytes: ByteArray,
    ) {
        objects[objectKey] = bytes
    }
}

/** Records every asset a URL is signed for, the private renditions (slice 3) included; the scheme names the object. */
private class RecordingResolver(
    private val signed: MutableList<UUID>,
) : MediaAssetUrlResolver {
    override fun publicContentUrl(mediaAssetId: UUID): String {
        signed += mediaAssetId
        return "url://$mediaAssetId"
    }

    override fun privateThumbnailContentUrl(mediaAssetId: UUID): String {
        signed += mediaAssetId
        return "thumb://$mediaAssetId"
    }

    override fun privateViewContentUrl(mediaAssetId: UUID): String {
        signed += mediaAssetId
        return "view://$mediaAssetId"
    }
}

private class PairUnmatchLookup(
    private val pairs: List<Pair<UUID, UUID>>,
) : UnmatchLookup {
    override suspend fun unmatchedWith(userId: UUID): Set<UUID> =
        pairs
            .mapNotNull { (a, b) ->
                when (userId) {
                    a -> b
                    b -> a
                    else -> null
                }
            }.toSet()
}
