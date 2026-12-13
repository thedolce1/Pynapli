package com.pynapli.server.messaging

import com.pynapli.server.grid.insertActiveProfileLink
import com.pynapli.server.moderation.JdbcMessageModerationRepository
import com.pynapli.server.safety.JdbcBlockRepository
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.ConversationParticipantStatus
import com.pynapli.shared.network.dto.CreateDirectConversationRequestDto
import kotlinx.coroutines.runBlocking
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class MessagingRepositoryIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
    }

    @Test
    fun swipeOriginConversationRequiresMatch() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000801")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000802")
            dataSource.insertUserWithProfile(viewer, "Viewer")
            dataSource.insertUserWithProfile(target, "Target")
            val repository =
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                )

            val conversation =
                repository.getOrCreateDirectConversation(
                    viewerUserId = viewer,
                    targetUserId = target,
                    origin = "swipe",
                )

            assertNull(conversation)
        }

    @Test
    fun swipeOriginConversationIsAllowedForMutualMatch() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000811")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000812")
            dataSource.insertUserWithProfile(viewer, "Viewer")
            dataSource.insertUserWithProfile(target, "Target")
            dataSource.insertMatch(viewer, target)
            val repository =
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                )

            val conversation =
                repository.getOrCreateDirectConversation(
                    viewerUserId = viewer,
                    targetUserId = target,
                    origin = "swipe",
                )

            val created = assertNotNull(conversation)
            assertEquals("swipe", created.origin)
            assertEquals(setOf(viewer, target), created.participants.map { it.userId }.toSet())
        }

    @Test
    fun conversationParticipantsCarryPublicProfilePhotoAssetWhenPresent() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-0000000008f1")
            val target = UUID.fromString("00000000-0000-0000-0000-0000000008f2")
            dataSource.insertUserWithProfile(viewer, "Viewer")
            dataSource.insertUserWithProfile(target, "Target")
            dataSource.insertMatch(viewer, target)
            // Only the target has a public profile photo; the viewer has none.
            val targetPhotoAssetId = dataSource.insertApprovedProfilePhoto(target)
            val repository =
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                )

            val created =
                assertNotNull(
                    repository.getOrCreateDirectConversation(
                        viewerUserId = viewer,
                        targetUserId = target,
                        origin = "swipe",
                    ),
                )
            val detail =
                assertNotNull(
                    repository.getConversationDetail(viewer, created.conversationId, limit = 10),
                )

            val participants = detail.conversation.participants
            assertEquals(
                targetPhotoAssetId,
                participants.single { it.userId == target }.profilePhotoMediaAssetId,
            )
            assertNull(participants.single { it.userId == viewer }.profilePhotoMediaAssetId)
        }

    @Test
    fun concurrentDuplicateConversationCreateReplaysTheExistingConversation() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000841")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000842")
            dataSource.insertUserWithProfile(viewer, "Viewer")
            dataSource.insertUserWithProfile(target, "Target")
            dataSource.insertMatch(viewer, target)
            val repository =
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                )
            val rival =
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                )

            // Deterministically provoke the pair unique-index race: the id factory runs
            // after the existing-conversation lookup missed and before the insert, so a
            // rival create committed inside it forces the unique violation the replay
            // path must absorb (instead of surfacing a 500).
            var rivalConversationId: UUID? = null
            val conversation =
                repository.getOrCreateDirectConversation(
                    viewerUserId = viewer,
                    targetUserId = target,
                    origin = "swipe",
                    conversationIdFactory = {
                        rivalConversationId =
                            runBlocking {
                                rival
                                    .getOrCreateDirectConversation(
                                        viewerUserId = target,
                                        targetUserId = viewer,
                                        origin = "swipe",
                                    )?.conversationId
                            }
                        UUID.randomUUID()
                    },
                )

            val replayed = assertNotNull(conversation, "racing create must replay, not fail")
            assertEquals(assertNotNull(rivalConversationId), replayed.conversationId)
        }

    @Test
    fun introNoteOriginIsRejectedUntilEntitlementExists() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000821")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000822")
            dataSource.insertUserWithProfile(viewer, "Viewer")
            dataSource.insertUserWithProfile(target, "Target")
            val repository =
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                )

            val conversation =
                repository.getOrCreateDirectConversation(
                    viewerUserId = viewer,
                    targetUserId = target,
                    origin = "intro_note",
                )

            assertNull(conversation)
        }

    @Test
    fun gridOriginConversationRespectsMatchesOnlyPolicy() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000831")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000832")
            dataSource.insertUserWithProfile(viewer, "Viewer")
            dataSource.insertUserWithProfile(target, "Target")
            dataSource.setGridMessagePolicy(target, allowGridMessages = true, policy = "matches_only")
            val repository =
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                )

            val conversation =
                repository.getOrCreateDirectConversation(
                    viewerUserId = viewer,
                    targetUserId = target,
                    origin = "grid",
                )

            assertNull(conversation)
        }

    @Test
    fun gridOriginConversationAllowsMatchesOnlyPolicyForMutualMatch() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000841")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000842")
            dataSource.insertUserWithProfile(viewer, "Viewer")
            dataSource.insertUserWithProfile(target, "Target")
            dataSource.setGridMessagePolicy(target, allowGridMessages = true, policy = "matches_only")
            dataSource.insertMatch(viewer, target)
            val repository =
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                )

            val conversation =
                repository.getOrCreateDirectConversation(
                    viewerUserId = viewer,
                    targetUserId = target,
                    origin = "grid",
                )

            val created = assertNotNull(conversation)
            assertEquals("grid", created.origin)
        }

    @Test
    fun gridOriginConversationUnderVerifiedOnlyRefusesAnUnverifiedSenderLikeMatchesOnly() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-0000000008d1")
            val verifiedOnlyTarget = UUID.fromString("00000000-0000-0000-0000-0000000008d2")
            val matchesOnlyTarget = UUID.fromString("00000000-0000-0000-0000-0000000008d3")
            dataSource.insertUserWithProfile(viewer, "Viewer")
            dataSource.insertUserWithProfile(verifiedOnlyTarget, "Verified only")
            dataSource.insertUserWithProfile(matchesOnlyTarget, "Matches only")
            dataSource.setGridMessagePolicy(verifiedOnlyTarget, allowGridMessages = true, policy = "verified_only")
            dataSource.setGridMessagePolicy(matchesOnlyTarget, allowGridMessages = true, policy = "matches_only")
            val repository =
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                )
            val service = MessagingService(repository)

            assertNull(repository.getOrCreateDirectConversation(viewer, verifiedOnlyTarget, origin = "grid"))

            // Same refusal (code, and so status and message) as an excluded sender under matches_only.
            val verifiedOnlyRefusal =
                assertFailsWith<MessagingException> {
                    service.createDirectConversation(
                        viewer,
                        CreateDirectConversationRequestDto(targetUserId = verifiedOnlyTarget.toString(), origin = "grid"),
                    )
                }
            val matchesOnlyRefusal =
                assertFailsWith<MessagingException> {
                    service.createDirectConversation(
                        viewer,
                        CreateDirectConversationRequestDto(targetUserId = matchesOnlyTarget.toString(), origin = "grid"),
                    )
                }
            assertEquals("MESSAGING_NOT_ALLOWED", verifiedOnlyRefusal.code)
            assertEquals(matchesOnlyRefusal.code, verifiedOnlyRefusal.code)
        }

    @Test
    fun gridOriginConversationUnderVerifiedOnlyAllowsAPhotoVerifiedSender() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-0000000008d4")
            val target = UUID.fromString("00000000-0000-0000-0000-0000000008d5")
            dataSource.insertUserWithProfile(viewer, "Viewer")
            dataSource.insertUserWithProfile(target, "Target")
            dataSource.setGridMessagePolicy(target, allowGridMessages = true, policy = "verified_only")
            dataSource.setPhotoVerified(viewer)
            val repository =
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                )

            val created = assertNotNull(repository.getOrCreateDirectConversation(viewer, target, origin = "grid"))
            assertEquals("grid", created.origin)
        }

    @Test
    fun gridOriginConversationUnderVerifiedOnlyIgnoresTheRecipientsOwnVerification() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-0000000008d6")
            val target = UUID.fromString("00000000-0000-0000-0000-0000000008d7")
            dataSource.insertUserWithProfile(viewer, "Viewer")
            dataSource.insertUserWithProfile(target, "Target")
            dataSource.setGridMessagePolicy(target, allowGridMessages = true, policy = "verified_only")
            dataSource.setPhotoVerified(target)
            val repository =
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                )

            // Only the sender's verification counts.
            assertNull(repository.getOrCreateDirectConversation(viewer, target, origin = "grid"))
        }

    @Test
    fun gridOriginConversationUnderVerifiedOnlyStillRespectsTheMasterSwitch() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-0000000008d8")
            val target = UUID.fromString("00000000-0000-0000-0000-0000000008d9")
            dataSource.insertUserWithProfile(viewer, "Viewer")
            dataSource.insertUserWithProfile(target, "Target")
            dataSource.setGridMessagePolicy(target, allowGridMessages = false, policy = "verified_only")
            dataSource.setPhotoVerified(viewer)
            val repository =
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                )

            assertNull(repository.getOrCreateDirectConversation(viewer, target, origin = "grid"))
        }

    @Test
    fun blockRefusesAVerifiedSenderUnderVerifiedOnly() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-0000000008da")
            val target = UUID.fromString("00000000-0000-0000-0000-0000000008db")
            dataSource.insertUserWithProfile(viewer, "Viewer")
            dataSource.insertUserWithProfile(target, "Target")
            dataSource.setGridMessagePolicy(target, allowGridMessages = true, policy = "verified_only")
            dataSource.setPhotoVerified(viewer)
            val blockRepository = JdbcBlockRepository(dataSource)
            blockRepository.block(target, viewer, null) { UUID.randomUUID() }
            val service =
                MessagingService(
                    JdbcMessagingRepository(
                        dataSource,
                        contactBlockTokens =
                            com.pynapli.server.contactblocks.ContactBlockTokens
                                .localDevelopment(),
                    ),
                    blockRepository = blockRepository,
                )

            val error =
                assertFailsWith<MessagingException> {
                    service.createDirectConversation(
                        viewer,
                        CreateDirectConversationRequestDto(targetUserId = target.toString(), origin = "grid"),
                    )
                }
            assertEquals("MESSAGING_NOT_ALLOWED", error.code)
        }

    @Test
    fun swipeMatchConversationIsNeverGatedByTheGridMessagePolicy() =
        runBlocking {
            val repository =
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                )
            listOf("verified_only", "matches_only", "no_one").forEachIndexed { index, policy ->
                val viewer = UUID.fromString("00000000-0000-0000-0000-0000000008e${index * 2 + 1}")
                val target = UUID.fromString("00000000-0000-0000-0000-0000000008e${index * 2 + 2}")
                // Both unverified; the target has turned Grid first messages down to this policy.
                dataSource.insertUserWithProfile(viewer, "Viewer $policy")
                dataSource.insertUserWithProfile(target, "Target $policy")
                dataSource.setGridMessagePolicy(target, allowGridMessages = policy != "no_one", policy = policy)
                dataSource.insertMatch(viewer, target)

                val created =
                    assertNotNull(
                        repository.getOrCreateDirectConversation(viewer, target, origin = "swipe"),
                        "a match chat must open under $policy",
                    )
                assertEquals("swipe", created.origin)
            }
        }

    @Test
    fun existingGridConversationKeepsWorkingAfterTheRecipientSwitchesToVerifiedOnly() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-0000000008dc")
            val target = UUID.fromString("00000000-0000-0000-0000-0000000008dd")
            dataSource.insertUserWithProfile(viewer, "Viewer")
            dataSource.insertUserWithProfile(target, "Target")
            val repository =
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                )
            val conversation = assertNotNull(repository.getOrCreateDirectConversation(viewer, target, origin = "grid"))
            assertNotNull(repository.sendMessage(viewer, conversation.conversationId, "hello"))

            dataSource.setGridMessagePolicy(target, allowGridMessages = true, policy = "verified_only")

            // The thread stays: both sides can read it and keep sending.
            assertNotNull(repository.sendMessage(viewer, conversation.conversationId, "still here"))
            assertNotNull(repository.sendMessage(target, conversation.conversationId, "hi back"))
            assertEquals(3, repository.getConversationDetail(viewer, conversation.conversationId, limit = 10)?.messages?.size)
            // Opening it again from the Grid is gated, exactly as under matches_only.
            assertNull(repository.getOrCreateDirectConversation(viewer, target, origin = "grid"))
            dataSource.setGridMessagePolicy(target, allowGridMessages = true, policy = "matches_only")
            assertNull(repository.getOrCreateDirectConversation(viewer, target, origin = "grid"))
        }

    @Test
    fun heldFirstMessageIsQueuedAndHiddenFromRecipientThreadList() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000851")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000852")
            dataSource.insertUserWithProfile(viewer, "Viewer")
            dataSource.insertUserWithProfile(target, "Target")
            val repository =
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                )
            val conversation =
                repository.getOrCreateDirectConversation(
                    viewerUserId = viewer,
                    targetUserId = target,
                    origin = "grid",
                )!!

            val held =
                repository.sendMessage(
                    userId = viewer,
                    conversationId = conversation.conversationId,
                    body = "Find me at https://example.com",
                    moderationStatus = MessageModerationStatus.HELD,
                    bodyFingerprint = "held-message-fingerprint",
                    safetyReason = MessageSafetyReason.LINK_FIRST_MESSAGE,
                )!!

            assertEquals("held", held.status)
            assertEquals("held_for_review", held.deliveryStatus)
            assertEquals(1, dataSource.countMessageReviewQueueRows(held.messageId))
            assertEquals(1, repository.listConversations(viewer, limit = 10).size)
            assertEquals(emptyList(), repository.listConversations(target, limit = 10))
            assertEquals(1, repository.getConversationDetail(viewer, conversation.conversationId, limit = 10)?.messages?.size)
            assertEquals(emptyList(), repository.getConversationDetail(target, conversation.conversationId, limit = 10)?.messages)
        }

    @Test
    fun resendingWithSameIdempotencyKeyReturnsOriginalAndCreatesNoDuplicate() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000871")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000872")
            dataSource.insertUserWithProfile(viewer, "Viewer")
            dataSource.insertUserWithProfile(target, "Target")
            val repository =
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                )
            val conversation =
                repository.getOrCreateDirectConversation(
                    viewerUserId = viewer,
                    targetUserId = target,
                    origin = "grid",
                )!!

            val first =
                repository.sendMessage(
                    userId = viewer,
                    conversationId = conversation.conversationId,
                    body = "Drinks this week?",
                    clientIdempotencyKey = "retry-key-1",
                )!!
            // Simulated retry of a send whose response was lost: same key, same body.
            val retry =
                repository.sendMessage(
                    userId = viewer,
                    conversationId = conversation.conversationId,
                    body = "Drinks this week?",
                    clientIdempotencyKey = "retry-key-1",
                )!!

            assertEquals(first.messageId, retry.messageId, "Retry must return the original message")
            assertEquals(
                1,
                dataSource.countMessagesInConversation(conversation.conversationId),
                "Retry must not create a duplicate row",
            )
            assertEquals(
                1,
                repository.getConversationDetail(viewer, conversation.conversationId, limit = 10)?.messages?.size,
            )
        }

    @Test
    fun differentIdempotencyKeysCreateDistinctMessages() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000881")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000882")
            dataSource.insertUserWithProfile(viewer, "Viewer")
            dataSource.insertUserWithProfile(target, "Target")
            val repository =
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                )
            val conversation =
                repository.getOrCreateDirectConversation(
                    viewerUserId = viewer,
                    targetUserId = target,
                    origin = "grid",
                )!!

            val first =
                repository.sendMessage(
                    userId = viewer,
                    conversationId = conversation.conversationId,
                    body = "Same text",
                    clientIdempotencyKey = "key-a",
                )!!
            val second =
                repository.sendMessage(
                    userId = viewer,
                    conversationId = conversation.conversationId,
                    body = "Same text",
                    clientIdempotencyKey = "key-b",
                )!!

            assertNotEquals(first.messageId, second.messageId)
            assertEquals(2, dataSource.countMessagesInConversation(conversation.conversationId))
        }

    @Test
    fun releasedHeldMessageSurfacesForRecipientAndWritesAuditRows() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000861")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000862")
            dataSource.insertUserWithProfile(viewer, "Viewer")
            dataSource.insertUserWithProfile(target, "Target")
            val repository =
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                )
            val moderationRepository = JdbcMessageModerationRepository(dataSource)
            val conversation =
                repository.getOrCreateDirectConversation(
                    viewerUserId = viewer,
                    targetUserId = target,
                    origin = "grid",
                )!!
            val held =
                repository.sendMessage(
                    userId = viewer,
                    conversationId = conversation.conversationId,
                    body = "Find me at https://example.com",
                    moderationStatus = MessageModerationStatus.HELD,
                    bodyFingerprint = "released-message-fingerprint",
                    safetyReason = MessageSafetyReason.LINK_FIRST_MESSAGE,
                )!!

            val queueItems =
                moderationRepository.listOpenMessageReviews(
                    limit = 10,
                    actorId = "moderator-1",
                    reason = "reviewing held first messages",
                )
            assertEquals(listOf(held.messageId), queueItems.map { it.messageId })
            assertEquals(emptyList(), repository.listConversations(target, limit = 10))

            val action =
                moderationRepository.releaseHeldMessage(
                    messageId = held.messageId,
                    actorId = "moderator-1",
                    reason = "false positive",
                )

            assertNotNull(action)
            assertEquals("visible", action.messageStatus)
            assertEquals("released", action.queueStatus)
            assertEquals("released", dataSource.messageReviewQueueStatus(held.messageId))
            assertEquals(1, repository.listConversations(target, limit = 10).size)
            assertEquals(
                listOf("visible"),
                repository
                    .getConversationDetail(target, conversation.conversationId, limit = 10)
                    ?.messages
                    ?.map { it.status },
            )
            assertEquals(1, dataSource.countAdminAuditRows("message_review_queue.list"))
            assertEquals(1, dataSource.countAdminAuditRows("message_review.release"))
        }

    @Test
    fun removedHeldMessageStaysHiddenAndWritesAuditRow() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000871")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000872")
            dataSource.insertUserWithProfile(viewer, "Viewer")
            dataSource.insertUserWithProfile(target, "Target")
            val repository =
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                )
            val moderationRepository = JdbcMessageModerationRepository(dataSource)
            val conversation =
                repository.getOrCreateDirectConversation(
                    viewerUserId = viewer,
                    targetUserId = target,
                    origin = "grid",
                )!!
            val held =
                repository.sendMessage(
                    userId = viewer,
                    conversationId = conversation.conversationId,
                    body = "Find me at https://example.com",
                    moderationStatus = MessageModerationStatus.HELD,
                    bodyFingerprint = "removed-message-fingerprint",
                    safetyReason = MessageSafetyReason.LINK_FIRST_MESSAGE,
                )!!

            val action =
                moderationRepository.removeHeldMessage(
                    messageId = held.messageId,
                    actorId = "moderator-1",
                    reason = "external link spam",
                )

            assertNotNull(action)
            assertEquals("removed", action.messageStatus)
            assertEquals("removed", action.queueStatus)
            assertEquals("removed", dataSource.messageReviewQueueStatus(held.messageId))
            assertEquals(emptyList(), repository.listConversations(target, limit = 10))
            assertEquals(
                emptyList(),
                repository.getConversationDetail(viewer, conversation.conversationId, limit = 10)?.messages,
            )
            assertEquals(
                emptyList(),
                repository.getConversationDetail(target, conversation.conversationId, limit = 10)?.messages,
            )
            assertEquals(1, dataSource.countAdminAuditRows("message_review.remove"))
        }

    @Test
    fun deletingOwnVisibleMessageKeepsPlaceholderForParticipants() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000875")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000876")
            dataSource.insertUserWithProfile(viewer, "Viewer")
            dataSource.insertUserWithProfile(target, "Target")
            val repository =
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                )
            val conversation =
                repository.getOrCreateDirectConversation(
                    viewerUserId = viewer,
                    targetUserId = target,
                    origin = "grid",
                )!!
            val message =
                repository.sendMessage(
                    userId = viewer,
                    conversationId = conversation.conversationId,
                    body = "Delete this",
                    moderationStatus = MessageModerationStatus.VISIBLE,
                    bodyFingerprint = "delete-visible-message",
                    safetyReason = null,
                )!!

            val deleted = repository.deleteOwnMessage(viewer, message.messageId)
            val viewerMessages = repository.getConversationDetail(viewer, conversation.conversationId, limit = 10)?.messages
            val targetMessages = repository.getConversationDetail(target, conversation.conversationId, limit = 10)?.messages

            assertNotNull(deleted)
            assertEquals("", deleted.body)
            assertEquals("deleted", deleted.deliveryStatus)
            assertNotNull(deleted.deletedAt)
            assertEquals(listOf(""), viewerMessages?.map { it.body })
            assertEquals(listOf("deleted"), viewerMessages?.map { it.deliveryStatus })
            assertEquals(listOf(""), targetMessages?.map { it.body })
            assertEquals(listOf("deleted"), targetMessages?.map { it.deliveryStatus })
            assertNull(repository.deleteOwnMessage(target, message.messageId))
        }

    @Test
    fun deletingHeldMessageIsRejectedSoModerationReviewRemainsIntact() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000877")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000878")
            dataSource.insertUserWithProfile(viewer, "Viewer")
            dataSource.insertUserWithProfile(target, "Target")
            val repository =
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                )
            val conversation =
                repository.getOrCreateDirectConversation(
                    viewerUserId = viewer,
                    targetUserId = target,
                    origin = "grid",
                )!!
            val held =
                repository.sendMessage(
                    userId = viewer,
                    conversationId = conversation.conversationId,
                    body = "Find me at https://example.com",
                    moderationStatus = MessageModerationStatus.HELD,
                    bodyFingerprint = "held-delete-attempt",
                    safetyReason = MessageSafetyReason.LINK_FIRST_MESSAGE,
                )!!

            assertNull(repository.deleteOwnMessage(viewer, held.messageId))
            assertEquals(1, dataSource.countMessageReviewQueueRows(held.messageId))
        }

    @Test
    fun partnerChatInviteRequiresPartnerAndThirdPartyConsent() =
        runBlocking {
            val inviter = UUID.fromString("00000000-0000-0000-0000-000000000881")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000882")
            val partner = UUID.fromString("00000000-0000-0000-0000-000000000883")
            dataSource.insertUserWithProfile(inviter, "Inviter")
            dataSource.insertUserWithProfile(target, "Target")
            dataSource.insertUserWithProfile(partner, "Partner")
            // SEC-7 (#3): a partner invite only completes while the two are still linked.
            dataSource.insertActiveProfileLink(userId = inviter, linkedUserId = partner)
            dataSource.insertActiveProfileLink(userId = partner, linkedUserId = inviter)
            val repository =
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                )
            val conversation =
                repository.getOrCreateDirectConversation(
                    viewerUserId = inviter,
                    targetUserId = target,
                    origin = "grid",
                )!!

            val invited =
                repository.inviteLinkedPartner(
                    inviterUserId = inviter,
                    conversationId = conversation.conversationId,
                    partnerUserId = partner,
                ) as PartnerInviteResult.Invited

            assertEquals("pending", invited.conversation.partnerInvite?.partnerStatus)
            assertEquals("pending", invited.conversation.partnerInvite?.thirdPartyStatus)

            val partnerAccepted = repository.acceptPartnerInvite(partner, conversation.conversationId)!!
            assertEquals("accepted", partnerAccepted.conversation.partnerInvite?.partnerStatus)
            assertEquals("pending", partnerAccepted.conversation.partnerInvite?.thirdPartyStatus)
            assertNull(
                repository.sendMessage(
                    userId = partner,
                    conversationId = conversation.conversationId,
                    body = "Too soon",
                    moderationStatus = MessageModerationStatus.VISIBLE,
                    bodyFingerprint = null,
                    safetyReason = null,
                ),
            )

            val targetApproved = repository.acceptPartnerInvite(target, conversation.conversationId)!!
            assertEquals(null, targetApproved.conversation.partnerInvite)
            assertEquals(
                ConversationParticipantStatus.ACTIVE,
                targetApproved.conversation.participants
                    .first { it.userId == partner }
                    .status,
            )
            assertNotNull(
                repository.sendMessage(
                    userId = partner,
                    conversationId = conversation.conversationId,
                    body = "Joining",
                    moderationStatus = MessageModerationStatus.VISIBLE,
                    bodyFingerprint = null,
                    safetyReason = null,
                ),
            )
            Unit
        }

    @Test
    fun thirdPartyDeclineStartsPartnerInviteCooldown() =
        runBlocking {
            val inviter = UUID.fromString("00000000-0000-0000-0000-000000000891")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000892")
            val partner = UUID.fromString("00000000-0000-0000-0000-000000000893")
            dataSource.insertUserWithProfile(inviter, "Inviter")
            dataSource.insertUserWithProfile(target, "Target")
            dataSource.insertUserWithProfile(partner, "Partner")
            // SEC-7 review: an invite is only written while the two are still linked.
            dataSource.insertActiveProfileLink(userId = inviter, linkedUserId = partner)
            dataSource.insertActiveProfileLink(userId = partner, linkedUserId = inviter)
            val repository =
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                )
            val conversation =
                repository.getOrCreateDirectConversation(
                    viewerUserId = inviter,
                    targetUserId = target,
                    origin = "grid",
                )!!
            repository.inviteLinkedPartner(
                inviterUserId = inviter,
                conversationId = conversation.conversationId,
                partnerUserId = partner,
            )

            assertEquals(true, repository.declinePartnerInvite(target, conversation.conversationId))

            val retry =
                repository.inviteLinkedPartner(
                    inviterUserId = inviter,
                    conversationId = conversation.conversationId,
                    partnerUserId = partner,
                )
            assertEquals(PartnerInviteResult.CooldownActive, retry)
            assertEquals(null, repository.getConversationDetail(partner, conversation.conversationId, limit = 10))
        }

    @Test
    fun theInboxPagesNewestFirstWithoutGapsOrRepeats() =
        runBlocking<Unit> {
            val viewer = UUID.fromString("00000000-0000-0000-0000-0000000009b0")
            dataSource.insertUserWithProfile(viewer, "Viewer")
            val repository =
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                )
            val threads =
                (1..5).map { n ->
                    val other = UUID.fromString("00000000-0000-0000-0000-0000000009b$n")
                    dataSource.insertUserWithProfile(other, "Other $n")
                    val conversation = repository.getOrCreateDirectConversation(viewer, other, origin = "grid")!!
                    repository.sendMessage(viewer, conversation.conversationId, "hi $n")
                    conversation.conversationId
                }

            val seen = mutableListOf<UUID>()
            var after: ConversationPageCursor? = null
            do {
                val page = repository.listConversations(viewer, limit = 2, after = after)
                seen += page.map { it.conversationId }
                after = page.lastOrNull()?.let { ConversationPageCursor(it.updatedAt, it.conversationId) }
            } while (page.size == 2)

            // Newest activity first, every thread once.
            assertEquals(threads.reversed(), seen)
        }

    @Test
    fun expiryHidesOldUserMessagesButRetainsRowsAndKeepsSystemNotice() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-0000000008a1")
            val target = UUID.fromString("00000000-0000-0000-0000-0000000008a2")
            dataSource.insertUserWithProfile(viewer, "Viewer")
            dataSource.insertUserWithProfile(target, "Target")
            val repository =
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                )
            val conversation =
                repository.getOrCreateDirectConversation(viewer, target, origin = "grid")!!
            repository.sendMessage(viewer, conversation.conversationId, "older one")
            repository.sendMessage(viewer, conversation.conversationId, "older two")
            // Age both user messages two hours into the past.
            dataSource.ageUserMessages(conversation.conversationId, "2 hours")

            // Viewer sets a 1-hour timer; the older messages now fall outside it.
            val result =
                repository.setConversationExpiry(
                    userId = viewer,
                    conversationId = conversation.conversationId,
                    expirySeconds = 3_600,
                    systemMessageBody = "Disappearing messages set to 1 hour.",
                )!!
            assertEquals(3_600, result.conversation.effectiveExpirySeconds)
            assertEquals(3_600, result.conversation.viewerExpirySeconds)

            val detail = repository.getConversationDetail(viewer, conversation.conversationId, limit = 50)!!
            // The two aged user messages are hidden; only the fresh system notice shows.
            assertEquals(listOf("system"), detail.messages.map { it.messageType })
            assertEquals("Disappearing messages set to 1 hour.", detail.messages.single().body)
            // Rows are retained for moderation/legal (3 = 2 user + 1 system).
            assertEquals(3, dataSource.countMessages(conversation.conversationId))

            // A fresh message is still visible under the timer.
            repository.sendMessage(viewer, conversation.conversationId, "fresh")
            val afterFresh = repository.getConversationDetail(viewer, conversation.conversationId, limit = 50)!!
            assertEquals(
                setOf("fresh"),
                afterFresh.messages
                    .filter { it.messageType == "user" }
                    .map { it.body }
                    .toSet(),
            )
        }

    /**
     * SEC-7 (#11): a disappeared message never comes back: not when the person who set the timer leaves the
     * thread (or unmatches, which leaves it), and not when they turn their timer off. The expiry is the
     * conversation's and is stamped on each message.
     */
    @Test
    fun aDisappearedMessageStaysGoneWhenTheSetterLeavesOrTurnsTheTimerOff() =
        runBlocking<Unit> {
            val setter = UUID.fromString("00000000-0000-0000-0000-0000000008d1")
            val other = UUID.fromString("00000000-0000-0000-0000-0000000008d2")
            val third = UUID.fromString("00000000-0000-0000-0000-0000000008d3")
            listOf(setter to "Setter", other to "Other", third to "Third").forEach { (id, name) ->
                dataSource.insertUserWithProfile(id, name)
            }
            val repository =
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                )

            fun userBodies(
                viewer: UUID,
                conversationId: UUID,
            ): Set<String> =
                runBlocking {
                    repository
                        .getConversationDetail(viewer, conversationId, limit = 50)!!
                        .messages
                        .filter { it.messageType == "user" }
                        .map { it.body }
                        .toSet()
                }

            // Turning the timer off.
            val offChat = repository.getOrCreateDirectConversation(setter, other, origin = "grid")!!.conversationId
            repository.setConversationExpiry(setter, offChat, 3_600, "set 1h")
            repository.sendMessage(setter, offChat, "secret")
            dataSource.ageStampedMessages(offChat, "2 hours")
            assertEquals(emptySet(), userBodies(other, offChat))
            repository.setConversationExpiry(setter, offChat, null, "off")
            assertEquals(emptySet(), userBodies(other, offChat), "turning the timer off brings nothing back")
            repository.sendMessage(setter, offChat, "after")
            assertEquals(setOf("after"), userBodies(other, offChat), "only later messages are kept")

            // The setter leaving.
            val leftChat = repository.getOrCreateDirectConversation(setter, third, origin = "grid")!!.conversationId
            repository.setConversationExpiry(setter, leftChat, 3_600, "set 1h")
            repository.sendMessage(setter, leftChat, "photo caption")
            dataSource.ageStampedMessages(leftChat, "2 hours")
            assertEquals(true, repository.leaveConversation(setter, leftChat))
            assertEquals(emptySet(), userBodies(third, leftChat), "the setter leaving brings nothing back")
            assertEquals(3_600, dataSource.conversationTimerOf(leftChat), "the conversation keeps its timer")

            // SEC-7 review (#6): the member left behind can turn the inherited timer off; the recompute counts
            // only the people still in the thread. Nothing that already disappeared comes back.
            repository.setConversationExpiry(third, leftChat, null, "off")
            assertNull(dataSource.conversationTimerOf(leftChat), "the timer follows the members still in the thread")
            repository.sendMessage(third, leftChat, "kept")
            assertEquals(setOf("kept"), userBodies(third, leftChat))
            assertNull(dataSource.lastUserMessageExpiry(leftChat), "a message sent after the timer is off never expires")
        }

    /** SEC-7 review: a disappeared chat photo can't be revealed (or have a reveal recorded) by its message id. */
    @Test
    fun aDisappearedPhotoCannotBeRevealed() =
        runBlocking<Unit> {
            val sender = UUID.fromString("00000000-0000-0000-0000-0000000008e1")
            val recipient = UUID.fromString("00000000-0000-0000-0000-0000000008e2")
            dataSource.insertUserWithProfile(sender, "Sender")
            dataSource.insertUserWithProfile(recipient, "Recipient")
            val repository = messagingRepository()
            val chat = repository.getOrCreateDirectConversation(sender, recipient, origin = "grid")!!.conversationId
            repository.setConversationExpiry(sender, chat, 3_600, "set 1h")
            val assetId = UUID.fromString("00000000-0000-0000-0000-0000000008e9")
            dataSource.insertMessageMediaAsset(sender, assetId)
            val sent =
                repository.sendMediaMessage(
                    userId = sender,
                    conversationId = chat,
                    mediaAssetId = assetId,
                    contentType = "image/jpeg",
                    pixelWidth = 800,
                    pixelHeight = 600,
                    body = "",
                )!!
            dataSource.ageStampedMessages(chat, "2 hours")

            assertNull(repository.recordMediaReveal(recipient, sent.messageId))
            assertEquals(
                0,
                dataSource.connection.use { connection ->
                    connection.prepareStatement("SELECT count(*) FROM message_media_reveals WHERE message_id = ?").use { statement ->
                        statement.setObject(1, sent.messageId)
                        statement.executeQuery().use { rs ->
                            rs.next()
                            rs.getInt(1)
                        }
                    }
                },
                "no reveal is recorded for a disappeared photo",
            )
        }

    /**
     * SEC-7 review (#5/#10): V190's backfill follows the rule that was in effect. A leaver's timer covers only
     * what was sent while they were in the thread; the conversation's timer comes from the people still in it.
     */
    @Test
    fun theV190BackfillNeverAppliesALeaversTimerToMessagesSentAfterTheyLeft() =
        runBlocking<Unit> {
            val leaver = UUID.fromString("00000000-0000-0000-0000-0000000008f1")
            val stayer = UUID.fromString("00000000-0000-0000-0000-0000000008f2")
            val strict = UUID.fromString("00000000-0000-0000-0000-0000000008f3")
            listOf(leaver to "Leaver", stayer to "Stayer", strict to "Strict").forEach { (id, name) ->
                dataSource.insertUserWithProfile(id, name)
            }
            val repository = messagingRepository()
            // A 1:1 thread whose only timer belonged to the person who left.
            val untimed = repository.getOrCreateDirectConversation(leaver, stayer, origin = "grid")!!.conversationId
            // A thread whose remaining member keeps a looser timer of their own.
            val timed = repository.getOrCreateDirectConversation(leaver, strict, origin = "grid")!!.conversationId
            listOf(untimed, timed).forEach { chat ->
                dataSource.exec(
                    "UPDATE conversation_participants SET message_expiry_seconds = 3600, invitation_status = 'left', " +
                        "left_at = now() - interval '5 hours' WHERE conversation_id = ? AND user_id = ?",
                    chat,
                    leaver,
                )
            }
            dataSource.exec(
                "UPDATE conversation_participants SET message_expiry_seconds = 604800 WHERE conversation_id = ? AND user_id = ?",
                timed,
                strict,
            )
            // Everyone joined well before the messages below were sent.
            dataSource.exec(
                "UPDATE conversation_participants SET joined_at = now() - interval '1 day' WHERE conversation_id IN (?, ?)",
                untimed,
                timed,
            )
            val beforeLeave = mutableMapOf<UUID, UUID>()
            val afterLeave = mutableMapOf<UUID, UUID>()
            listOf(untimed to stayer, timed to strict).forEach { (chat, member) ->
                beforeLeave[chat] = dataSource.insertPreV190Message(chat, leaver, "before", "10 hours")
                afterLeave[chat] = dataSource.insertPreV190Message(chat, member, "after", "3 hours")
            }
            // As the database stood before V190: no conversation timer, nothing stamped.
            dataSource.exec("UPDATE conversations SET message_expiry_seconds = NULL WHERE id IN (?, ?)", untimed, timed)

            dataSource.runV190()

            assertNull(dataSource.conversationTimerOf(untimed), "a leaver's timer never becomes the thread's timer")
            assertEquals(604_800, dataSource.conversationTimerOf(timed), "the remaining member's timer is the thread's")
            assertEquals(3_600L, dataSource.stampedExpirySeconds(beforeLeave.getValue(untimed)), "sent while the leaver was there")
            assertNull(dataSource.stampedExpirySeconds(afterLeave.getValue(untimed)), "sent after the leaver left")
            assertEquals(3_600L, dataSource.stampedExpirySeconds(beforeLeave.getValue(timed)))
            assertEquals(604_800L, dataSource.stampedExpirySeconds(afterLeave.getValue(timed)))

            fun bodies(
                viewer: UUID,
                chat: UUID,
            ) = runBlocking {
                repository
                    .getConversationDetail(viewer, chat, limit = 50)!!
                    .messages
                    .filter { it.messageType == "user" }
                    .map { it.body }
            }
            assertEquals(listOf("after"), bodies(stayer, untimed), "the stayer's later messages are still there")
            assertEquals(listOf("after"), bodies(strict, timed))
        }

    /**
     * SEC-7 fix round 2: V190 counts only a seat's active stints. A re-invited seat carrying an old timer that is
     * then declined (V188's cleanup sets left_at = now()), a seat that left while only invited, and a member's
     * timer for messages sent before they joined never stamp a message.
     */
    @Test
    fun theV190BackfillCountsOnlyActiveStints() =
        runBlocking<Unit> {
            val sender = UUID.fromString("00000000-0000-0000-0000-0000000008f4")
            val declined = UUID.fromString("00000000-0000-0000-0000-0000000008f5")
            val leftInvited = UUID.fromString("00000000-0000-0000-0000-0000000008f6")
            val lateJoiner = UUID.fromString("00000000-0000-0000-0000-0000000008f7")
            listOf(sender to "Sender", declined to "Declined", leftInvited to "LeftInvited", lateJoiner to "LateJoiner")
                .forEach { (id, name) -> dataSource.insertUserWithProfile(id, name) }
            val repository = messagingRepository()
            val declinedChat = repository.getOrCreateDirectConversation(sender, declined, origin = "grid")!!.conversationId
            val leftInvitedChat = repository.getOrCreateDirectConversation(sender, leftInvited, origin = "grid")!!.conversationId
            val lateChat = repository.getOrCreateDirectConversation(sender, lateJoiner, origin = "grid")!!.conversationId
            dataSource.exec(
                "UPDATE conversation_participants SET joined_at = now() - interval '1 day' WHERE conversation_id IN (?, ?, ?)",
                declinedChat,
                leftInvitedChat,
                lateChat,
            )
            // Active a day ago with a 1h timer, left, re-invited 2 hours ago (the old timer kept), then declined
            // by a V188-style cleanup at migration time.
            dataSource.exec(
                "UPDATE conversation_participants SET message_expiry_seconds = 3600, invitation_status = 'declined', " +
                    "invited_at = now() - interval '2 hours', invitation_responded_at = now(), left_at = now() " +
                    "WHERE conversation_id = ? AND user_id = ?",
                declinedChat,
                declined,
            )
            // The same, but left the thread an hour ago while only invited.
            dataSource.exec(
                "UPDATE conversation_participants SET message_expiry_seconds = 3600, invitation_status = 'left', " +
                    "invited_at = now() - interval '2 hours', invitation_responded_at = now() - interval '1 hour', " +
                    "left_at = now() - interval '1 hour' WHERE conversation_id = ? AND user_id = ?",
                leftInvitedChat,
                leftInvited,
            )
            // Joined an hour ago with a 1h timer.
            dataSource.exec(
                "UPDATE conversation_participants SET message_expiry_seconds = 3600, joined_at = now() - interval '1 hour' " +
                    "WHERE conversation_id = ? AND user_id = ?",
                lateChat,
                lateJoiner,
            )
            val declinedEarly = dataSource.insertPreV190Message(declinedChat, sender, "early", "3 hours")
            val declinedLate = dataSource.insertPreV190Message(declinedChat, sender, "late", "30 minutes")
            val whileInvited = dataSource.insertPreV190Message(leftInvitedChat, sender, "while invited", "90 minutes")
            val beforeJoin = dataSource.insertPreV190Message(lateChat, sender, "before join", "3 hours")
            val afterJoin = dataSource.insertPreV190Message(lateChat, sender, "after join", "30 minutes")
            dataSource.exec(
                "UPDATE conversations SET message_expiry_seconds = NULL WHERE id IN (?, ?, ?)",
                declinedChat,
                leftInvitedChat,
                lateChat,
            )

            dataSource.runV190()

            assertNull(dataSource.conversationTimerOf(declinedChat))
            assertNull(dataSource.stampedExpirySeconds(declinedEarly), "a declined seat counts for nothing")
            assertNull(dataSource.stampedExpirySeconds(declinedLate), "a declined seat counts for nothing")
            assertNull(dataSource.conversationTimerOf(leftInvitedChat))
            assertNull(dataSource.stampedExpirySeconds(whileInvited), "a seat that left while only invited counts for nothing")
            assertEquals(3_600, dataSource.conversationTimerOf(lateChat))
            assertNull(dataSource.stampedExpirySeconds(beforeJoin), "sent before the member joined")
            assertEquals(3_600L, dataSource.stampedExpirySeconds(afterJoin), "sent while the member was there")
        }

    /**
     * SEC-7 fix round 2: a seat's timer is cleared when the member leaves, is re-invited, or becomes active again,
     * so a value from an earlier stint never drives the conversation's timer when someone else changes theirs.
     */
    @Test
    fun aReSeatedMembersOldTimerNeverDrivesTheConversationTimer() =
        runBlocking<Unit> {
            val inviter = UUID.fromString("00000000-0000-0000-0000-0000000008c4")
            val target = UUID.fromString("00000000-0000-0000-0000-0000000008c5")
            val partner = UUID.fromString("00000000-0000-0000-0000-0000000008c6")
            listOf(inviter to "Inviter", target to "Target", partner to "Partner").forEach { (id, name) ->
                dataSource.insertUserWithProfile(id, name)
            }
            dataSource.insertActiveProfileLink(userId = inviter, linkedUserId = partner)
            dataSource.insertActiveProfileLink(userId = partner, linkedUserId = inviter)
            val repository = messagingRepository()
            val chat = repository.getOrCreateDirectConversation(inviter, target, origin = "grid")!!.conversationId

            suspend fun seatPartner() {
                assertEquals(
                    true,
                    repository.inviteLinkedPartner(inviter, chat, partner) is PartnerInviteResult.Invited,
                    "the partner is invited",
                )
                repository.acceptPartnerInvite(partner, chat)
                repository.acceptPartnerInvite(target, chat)
            }

            seatPartner()
            assertEquals(true, dataSource.partnerSeat(chat, partner).first, "the partner is in")
            repository.setConversationExpiry(partner, chat, 3_600, "set 1h")
            assertEquals(true, repository.leaveConversation(partner, chat))
            assertNull(dataSource.partnerSeat(chat, partner).second, "leaving clears the seat's timer")
            // The others turn the inherited timer off.
            repository.setConversationExpiry(target, chat, null, "off")
            assertNull(dataSource.conversationTimerOf(chat))

            // A value left on the seat by a stint from before this fix.
            dataSource.setSeatTimer(chat, partner, 3_600)
            assertEquals(
                true,
                repository.inviteLinkedPartner(inviter, chat, partner) is PartnerInviteResult.Invited,
                "the partner is invited again",
            )
            assertNull(dataSource.partnerSeat(chat, partner).second, "a re-invite clears the seat's timer")
            dataSource.setSeatTimer(chat, partner, 3_600)
            repository.acceptPartnerInvite(partner, chat)
            repository.acceptPartnerInvite(target, chat)
            assertEquals(true, dataSource.partnerSeat(chat, partner).first, "the partner is in")
            assertNull(dataSource.partnerSeat(chat, partner).second, "becoming active again clears the seat's timer")

            // Someone else changing their timer: the recompute never picks up the partner's old 1h.
            repository.setConversationExpiry(inviter, chat, 86_400, "set 24h")
            assertEquals(86_400, dataSource.conversationTimerOf(chat))
        }

    /**
     * SEC-7 review (#8/#9): two members changing their timers at the same moment never leave the thread on the
     * looser one: the recompute runs under the conversation's row lock, so it always sees the other's setting.
     */
    @Test
    fun concurrentTimerChangesNeverLoseTheStricterTimer() =
        runBlocking<Unit> {
            val first = UUID.fromString("00000000-0000-0000-0000-0000000008a7")
            val second = UUID.fromString("00000000-0000-0000-0000-0000000008a8")
            dataSource.insertUserWithProfile(first, "First")
            dataSource.insertUserWithProfile(second, "Second")
            val repository = messagingRepository()
            val chat = repository.getOrCreateDirectConversation(first, second, origin = "grid")!!.conversationId
            repeat(10) { round ->
                repository.setConversationExpiry(first, chat, null, "off")
                repository.setConversationExpiry(second, chat, null, "off")
                val start = java.util.concurrent.CountDownLatch(1)
                val pool =
                    java.util.concurrent.Executors
                        .newFixedThreadPool(2)
                try {
                    val strictChange =
                        pool.submit<Unit> {
                            start.await()
                            runBlocking<Unit> { repository.setConversationExpiry(first, chat, 3_600, "set 1h") }
                        }
                    val looseChange =
                        pool.submit<Unit> {
                            start.await()
                            runBlocking<Unit> { repository.setConversationExpiry(second, chat, 86_400, "set 24h") }
                        }
                    start.countDown()
                    strictChange.get(30, java.util.concurrent.TimeUnit.SECONDS)
                    looseChange.get(30, java.util.concurrent.TimeUnit.SECONDS)
                } finally {
                    pool.shutdownNow()
                }
                assertEquals(3_600, dataSource.conversationTimerOf(chat), "round $round: the stricter timer wins")
            }
        }

    @Test
    fun strictestParticipantExpiryTimerWins() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-0000000008b1")
            val target = UUID.fromString("00000000-0000-0000-0000-0000000008b2")
            dataSource.insertUserWithProfile(viewer, "Viewer")
            dataSource.insertUserWithProfile(target, "Target")
            val repository =
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                )
            val conversation =
                repository.getOrCreateDirectConversation(viewer, target, origin = "grid")!!

            repository.setConversationExpiry(viewer, conversation.conversationId, 86_400, "set 24h")
            repository.setConversationExpiry(target, conversation.conversationId, 3_600, "set 1h")

            // Effective = strictest (smallest) of the two active participants' timers.
            val viewerView = repository.getConversationDetail(viewer, conversation.conversationId, limit = 1)!!
            assertEquals(3_600, viewerView.conversation.effectiveExpirySeconds)
            assertEquals(86_400, viewerView.conversation.viewerExpirySeconds)
        }

    @Test
    fun mediaMessageIsRevealedPerRecipientAndSenderAlwaysSeesOwn() =
        runBlocking {
            val sender = UUID.fromString("00000000-0000-0000-0000-0000000008c1")
            val recipient = UUID.fromString("00000000-0000-0000-0000-0000000008c2")
            dataSource.insertUserWithProfile(sender, "Sender")
            dataSource.insertUserWithProfile(recipient, "Recipient")
            val repository =
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                )
            val conversation =
                repository.getOrCreateDirectConversation(sender, recipient, origin = "grid")!!
            val assetId = UUID.fromString("00000000-0000-0000-0000-0000000008c9")
            dataSource.insertMessageMediaAsset(sender, assetId)

            val sent =
                repository.sendMediaMessage(
                    userId = sender,
                    conversationId = conversation.conversationId,
                    mediaAssetId = assetId,
                    contentType = "image/jpeg",
                    pixelWidth = 800,
                    pixelHeight = 600,
                    body = "",
                )!!
            assertEquals(assetId, sent.mediaAssetId)
            assertEquals(true, sent.mediaRevealedByViewer) // sender always sees own

            // Recipient sees the photo attached but not yet revealed.
            val beforeReveal =
                repository
                    .getConversationDetail(recipient, conversation.conversationId, limit = 10)!!
                    .messages
                    .single { it.mediaAssetId != null }
            assertEquals(assetId, beforeReveal.mediaAssetId)
            assertEquals("image/jpeg", beforeReveal.mediaContentType)
            assertEquals(false, beforeReveal.mediaRevealedByViewer)

            // After revealing, the recipient's ledger row flips them to revealed; a re-query confirms it.
            val revealed = repository.recordMediaReveal(recipient, sent.messageId)!!
            assertEquals(true, revealed.mediaRevealedByViewer)
            val recipientAfter =
                repository
                    .getConversationDetail(recipient, conversation.conversationId, limit = 10)!!
                    .messages
                    .single { it.mediaAssetId != null }
            assertEquals(true, recipientAfter.mediaRevealedByViewer)
            // The sender has no reveal row — repository-level mediaRevealedByViewer is false; the
            // DTO mapper grants the sender their own media URL (covered in MessagingServiceTest).
            val senderView =
                repository
                    .getConversationDetail(sender, conversation.conversationId, limit = 10)!!
                    .messages
                    .single { it.mediaAssetId != null }
            assertEquals(false, senderView.mediaRevealedByViewer)
        }

    /**
     * MC-1 (M2): a photo deleted for everyone reads with no media for anyone, a recipient who revealed it
     * included (thread page, inbox preview, and the delete's own record), and its asset is soft-deleted so the
     * media cleanup sweep removes the objects.
     */
    @Test
    fun deletedPhotoReturnsNoMediaUrlToRevealedRecipient() =
        runBlocking<Unit> {
            val sender = UUID.fromString("00000000-0000-0000-0000-0000000008a1")
            val recipient = UUID.fromString("00000000-0000-0000-0000-0000000008a2")
            dataSource.insertUserWithProfile(sender, "Sender")
            dataSource.insertUserWithProfile(recipient, "Recipient")
            val repository = messagingRepository()
            val chat = repository.getOrCreateDirectConversation(sender, recipient, origin = "grid")!!.conversationId
            val assetId = UUID.fromString("00000000-0000-0000-0000-0000000008a9")
            dataSource.insertMessageMediaAsset(sender, assetId)
            val sent =
                repository.sendMediaMessage(
                    userId = sender,
                    conversationId = chat,
                    mediaAssetId = assetId,
                    contentType = "image/jpeg",
                    pixelWidth = 800,
                    pixelHeight = 600,
                    body = "",
                )!!
            assertEquals(true, repository.recordMediaReveal(recipient, sent.messageId)?.mediaRevealedByViewer)

            assertNotNull(repository.deleteOwnMessage(sender, sent.messageId))

            listOf(recipient, sender).forEach { viewer ->
                val detail = repository.getConversationDetail(viewer, chat, limit = 10)!!
                val message = detail.messages.single { it.messageId == sent.messageId }
                assertNull(message.mediaAssetId, "no asset id in the thread")
                assertNull(message.mediaContentType, "no media facts in the thread")
                assertNull(detail.conversation.lastMessage?.mediaAssetId, "no asset id in the preview")
            }
            assertNotNull(dataSource.mediaAssetDeletedAt(assetId), "the asset is soft-deleted with the message")

            // The existing sweep then takes it (soft-deleted branch): the objects go, the row stays for the message.
            com.pynapli.server.media
                .JdbcMediaCleanupRepository(dataSource, objectDeleter = null)
                .purgeStaleAssets(
                    abandonedBefore = java.time.Instant.EPOCH,
                    rejectedBefore = java.time.Instant.EPOCH,
                    softDeletedBefore =
                        java.time.Instant
                            .now()
                            .plusSeconds(60),
                )
            assertEquals(true, dataSource.mediaAssetStoragePurged(assetId), "the cleanup sweep purged its objects")
        }

    /**
     * MC-1 (M2): deleting a photo soft-deletes its asset unless something still shows it (an album placement).
     * Evidence holds act at purge time instead: a photo under an open report (on the message, or on the media,
     * filed after the delete) is soft-deleted at once, but the cleanup sweep keeps its bytes until the report
     * closes, then purges them. A moderator can still take the reported media down after the owner deleted it.
     */
    @Test
    fun deletingPhotoSoftDeletesAssetUnlessUnderReport() =
        runBlocking<Unit> {
            val sender = UUID.fromString("00000000-0000-0000-0000-0000000008b1")
            val recipient = UUID.fromString("00000000-0000-0000-0000-0000000008b2")
            dataSource.insertUserWithProfile(sender, "Sender")
            dataSource.insertUserWithProfile(recipient, "Recipient")
            val repository = messagingRepository()
            val chat = repository.getOrCreateDirectConversation(sender, recipient, origin = "grid")!!.conversationId

            suspend fun sendPhoto(assetId: UUID): UUID {
                dataSource.insertMessageMediaAsset(sender, assetId)
                return repository
                    .sendMediaMessage(
                        userId = sender,
                        conversationId = chat,
                        mediaAssetId = assetId,
                        contentType = "image/jpeg",
                        pixelWidth = 800,
                        pixelHeight = 600,
                        body = "",
                    )!!
                    .messageId
            }

            fun fileReport(
                targetType: String,
                targetId: UUID,
                reportedUser: UUID = sender,
                targetText: String = targetId.toString(),
            ): UUID {
                val reportId = UUID.randomUUID()
                dataSource.exec(
                    "INSERT INTO safety_reports (id, reporter_user_id, reported_user_id, target_type, target_id, category, status) " +
                        "VALUES (?, ?, ?, ?, ?, 'harassment_or_threats', 'open')",
                    reportId,
                    recipient,
                    reportedUser,
                    targetType,
                    targetText,
                )
                return reportId
            }

            suspend fun sweep() =
                com.pynapli.server.media
                    .JdbcMediaCleanupRepository(dataSource, objectDeleter = null)
                    .purgeStaleAssets(
                        abandonedBefore = java.time.Instant.EPOCH,
                        rejectedBefore = java.time.Instant.EPOCH,
                        softDeletedBefore =
                            java.time.Instant
                                .now()
                                .plusSeconds(60),
                    )
            val reportedAsset = UUID.fromString("00000000-0000-0000-0000-0000000008b7")
            val albumAsset = UUID.fromString("00000000-0000-0000-0000-0000000008b8")
            val plainAsset = UUID.fromString("00000000-0000-0000-0000-0000000008b9")
            val mediaReportedAsset = UUID.fromString("00000000-0000-0000-0000-0000000008ba")
            val reported = sendPhoto(reportedAsset)
            val inAlbum = sendPhoto(albumAsset)
            val plain = sendPhoto(plainAsset)
            val mediaReported = sendPhoto(mediaReportedAsset)
            val spoofedAsset = UUID.fromString("00000000-0000-0000-0000-0000000008bb")
            val spoofed = sendPhoto(spoofedAsset)
            val bystander = UUID.fromString("00000000-0000-0000-0000-0000000008bc")
            dataSource.insertUserWithProfile(bystander, "Bystander")
            val messageReport = fileReport("message", reported)
            dataSource.placeInPrivateAlbum(sender, albumAsset)

            listOf(reported, inAlbum, plain, mediaReported, spoofed).forEach { assertNotNull(repository.deleteOwnMessage(sender, it)) }
            // Filed after the delete (a client that cached the asset id), id in upper case: the sweep still holds it.
            val mediaReport = fileReport("media", mediaReportedAsset, targetText = mediaReportedAsset.toString().uppercase())
            // A media report naming someone other than the owner can't pin a stranger's bytes.
            fileReport("media", spoofedAsset, reportedUser = bystander)

            assertNotNull(dataSource.mediaAssetDeletedAt(reportedAsset), "a reported photo is soft-deleted with its message")
            assertNull(dataSource.mediaAssetDeletedAt(albumAsset), "an album placement holds the asset")
            assertNotNull(dataSource.mediaAssetDeletedAt(plainAsset), "nothing holds it: soft-deleted")
            assertNotNull(dataSource.mediaAssetDeletedAt(mediaReportedAsset), "soft-deleted before its report was filed")

            sweep()
            assertEquals(false, dataSource.mediaAssetStoragePurged(reportedAsset), "an open message report keeps the bytes")
            assertEquals(false, dataSource.mediaAssetStoragePurged(mediaReportedAsset), "an open media report keeps the bytes")
            assertEquals(true, dataSource.mediaAssetStoragePurged(plainAsset), "nothing held it: purged")
            assertEquals(true, dataSource.mediaAssetStoragePurged(spoofedAsset), "a report naming another user holds nothing")
            assertEquals(false, dataSource.mediaAssetStoragePurged(albumAsset), "a live album photo is never purged")

            dataSource.exec("UPDATE safety_reports SET status = 'resolved' WHERE id = ?", messageReport)
            val takedown =
                com.pynapli.server.moderation
                    .JdbcAdminReportRepository(dataSource)
                    .resolveReportAndRemoveMedia(reportId = mediaReport, actorId = "moderator-1", reason = "policy")
            assertEquals("resolved", takedown?.status, "a moderator can take down media its owner already deleted")

            sweep()
            assertEquals(true, dataSource.mediaAssetStoragePurged(reportedAsset), "purged once the message report closed")
            assertEquals(true, dataSource.mediaAssetStoragePurged(mediaReportedAsset), "purged once the media report closed")
        }

    @Test
    fun chatPhotoIsBoundToOneMessageAndHeldCaptionIsQueued() =
        runBlocking {
            // RT-4 (R5): V171's ledger binds a chat photo to one message; a held first photo is queued.
            val sender = UUID.fromString("00000000-0000-0000-0000-0000000008d1")
            val first = UUID.fromString("00000000-0000-0000-0000-0000000008d2")
            val second = UUID.fromString("00000000-0000-0000-0000-0000000008d3")
            dataSource.insertUserWithProfile(sender, "Sender")
            dataSource.insertUserWithProfile(first, "First")
            dataSource.insertUserWithProfile(second, "Second")
            val repository =
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                )
            val firstConversation = repository.getOrCreateDirectConversation(sender, first, origin = "grid")!!
            val secondConversation = repository.getOrCreateDirectConversation(sender, second, origin = "grid")!!
            val assetId = UUID.fromString("00000000-0000-0000-0000-0000000008d9")
            dataSource.insertMessageMediaAsset(sender, assetId)

            val held =
                repository.sendMediaMessage(
                    userId = sender,
                    conversationId = firstConversation.conversationId,
                    mediaAssetId = assetId,
                    contentType = "image/jpeg",
                    pixelWidth = 800,
                    pixelHeight = 600,
                    body = "find me on telegram",
                    moderationStatus = MessageModerationStatus.HELD,
                    bodyFingerprint = "fp",
                    safetyReason = MessageSafetyReason.LINK_FIRST_MESSAGE,
                    clientIdempotencyKey = "key-1",
                )!!
            assertEquals(MessageModerationStatus.HELD, held.status)
            assertEquals(1, dataSource.countReviewQueueRows(held.messageId))
            // The recipient sees nothing of a held photo.
            assertEquals(
                0,
                repository
                    .getConversationDetail(first, firstConversation.conversationId, limit = 10)!!
                    .messages
                    .size,
            )

            // A replay of the same send is not a reuse, and returns the original.
            assertEquals(false, repository.isMediaAssetAlreadySent(sender, firstConversation.conversationId, assetId, "key-1"))
            val replay =
                repository.sendMediaMessage(
                    userId = sender,
                    conversationId = firstConversation.conversationId,
                    mediaAssetId = assetId,
                    contentType = "image/jpeg",
                    pixelWidth = 800,
                    pixelHeight = 600,
                    body = "find me on telegram",
                    clientIdempotencyKey = "key-1",
                )!!
            assertEquals(held.messageId, replay.messageId)
            // RT-4 review: a replay says so (the service publishes nothing for it) and carries the photo's facts.
            assertEquals(false, held.replayed)
            assertEquals(true, replay.replayed)
            assertEquals("image/jpeg", replay.mediaContentType)
            val keylessRetry =
                repository.sendMediaMessage(
                    userId = sender,
                    conversationId = firstConversation.conversationId,
                    mediaAssetId = assetId,
                    contentType = "image/jpeg",
                    pixelWidth = 800,
                    pixelHeight = 600,
                    body = "find me on telegram",
                )!!
            assertEquals(held.messageId, keylessRetry.messageId)
            assertEquals(true, keylessRetry.replayed)
            assertEquals("image/jpeg", keylessRetry.mediaContentType)

            // Any other send of the same photo is refused, and nothing is written.
            assertEquals(true, repository.isMediaAssetAlreadySent(sender, secondConversation.conversationId, assetId, null))
            val error =
                assertFailsWith<MessagingException> {
                    repository.sendMediaMessage(
                        userId = sender,
                        conversationId = secondConversation.conversationId,
                        mediaAssetId = assetId,
                        contentType = "image/jpeg",
                        pixelWidth = 800,
                        pixelHeight = 600,
                        body = "",
                    )
                }
            assertEquals("MEDIA_ALREADY_SENT", error.code)
            assertEquals(
                0,
                repository
                    .getConversationDetail(sender, secondConversation.conversationId, limit = 10)!!
                    .messages
                    .size,
            )
        }

    private fun DataSource.countReviewQueueRows(messageId: UUID): Int =
        connection.use { connection ->
            connection.prepareStatement("SELECT count(*) FROM message_review_queue WHERE message_id = ?").use { statement ->
                statement.setObject(1, messageId)
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }
        }

    private fun DataSource.mediaAssetDeletedAt(assetId: UUID): java.sql.Timestamp? =
        connection.use { connection ->
            connection.prepareStatement("SELECT deleted_at FROM media_assets WHERE id = ?").use { statement ->
                statement.setObject(1, assetId)
                statement.executeQuery().use { rs -> if (rs.next()) rs.getTimestamp(1) else null }
            }
        }

    private fun DataSource.mediaAssetStoragePurged(assetId: UUID): Boolean =
        connection.use { connection ->
            connection.prepareStatement("SELECT storage_purged_at IS NOT NULL FROM media_assets WHERE id = ?").use { statement ->
                statement.setObject(1, assetId)
                statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
            }
        }

    private fun DataSource.placeInPrivateAlbum(
        ownerUserId: UUID,
        assetId: UUID,
    ) {
        val albumId = UUID.randomUUID()
        exec(
            "INSERT INTO media_albums (id, owner_user_id, kind, title, visibility_status) VALUES (?, ?, 'private', 'Private', 'visible')",
            albumId,
            ownerUserId,
        )
        exec(
            "INSERT INTO media_album_items (album_id, media_asset_id, owner_user_id, sort_order) VALUES (?, ?, ?, 0)",
            albumId,
            assetId,
            ownerUserId,
        )
    }

    private fun DataSource.insertMessageMediaAsset(
        ownerUserId: UUID,
        mediaAssetId: UUID,
    ) {
        connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    INSERT INTO media_assets (
                        id, owner_user_id, media_type, storage_provider, storage_bucket,
                        storage_object_key, content_type, byte_size, intended_album_kind,
                        processing_status, moderation_status
                    )
                    VALUES (?, ?, 'image', 'local', 'pynapli-dev', ?, 'image/jpeg', 1024, 'message', 'ready', 'approved')
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, mediaAssetId)
                    statement.setObject(2, ownerUserId)
                    statement.setString(3, "media/$mediaAssetId")
                    statement.executeUpdate()
                }
        }
    }

    // Seeds one approved, visible public (profile-album) photo and returns the asset id. Mirrors the
    // canonical profile_photo projection the conversation query reuses for participant avatars.
    private fun DataSource.insertApprovedProfilePhoto(ownerUserId: UUID): UUID {
        val albumId = UUID.randomUUID()
        val assetId = UUID.randomUUID()
        connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    INSERT INTO media_assets (
                        id, owner_user_id, media_type, storage_provider, storage_bucket,
                        storage_object_key, content_type, byte_size, processing_status, moderation_status, intended_album_kind
                    )
                    VALUES (?, ?, 'image', 'gcs', 'pynapli-local-media', ?, 'image/jpeg', 1024, 'ready', 'approved', 'profile')
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, assetId)
                    statement.setObject(2, ownerUserId)
                    statement.setString(3, "media/$assetId")
                    statement.executeUpdate()
                }
            connection
                .prepareStatement(
                    "INSERT INTO media_albums (id, owner_user_id, kind, title, visibility_status) " +
                        "VALUES (?, ?, 'profile', 'Profile', 'visible')",
                ).use { statement ->
                    statement.setObject(1, albumId)
                    statement.setObject(2, ownerUserId)
                    statement.executeUpdate()
                }
            connection
                .prepareStatement(
                    "INSERT INTO media_album_items (album_id, media_asset_id, owner_user_id, sort_order) VALUES (?, ?, ?, 0)",
                ).use { statement ->
                    statement.setObject(1, albumId)
                    statement.setObject(2, assetId)
                    statement.setObject(3, ownerUserId)
                    statement.executeUpdate()
                }
        }
        return assetId
    }

    /** Moves user messages and their stamped expiry back together (SEC-7, V190). */
    private fun DataSource.ageStampedMessages(
        conversationId: UUID,
        interval: String,
    ) {
        connection.use { connection ->
            connection
                .prepareStatement(
                    "UPDATE messages SET created_at = created_at - ?::interval, expires_at = expires_at - ?::interval " +
                        "WHERE conversation_id = ? AND message_type = 'user'",
                ).use { statement ->
                    statement.setString(1, interval)
                    statement.setString(2, interval)
                    statement.setObject(3, conversationId)
                    statement.executeUpdate()
                }
        }
    }

    private fun messagingRepository() =
        JdbcMessagingRepository(
            dataSource,
            contactBlockTokens =
                com.pynapli.server.contactblocks.ContactBlockTokens
                    .localDevelopment(),
        )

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

    /** A user message as it stood before V190: no stamped expiry, sent [ago] (a Postgres interval) ago. */
    private fun DataSource.insertPreV190Message(
        conversationId: UUID,
        senderUserId: UUID,
        body: String,
        ago: String,
    ): UUID {
        val messageId = UUID.randomUUID()
        connection.use { connection ->
            connection
                .prepareStatement(
                    "INSERT INTO messages (id, conversation_id, sender_user_id, body, moderation_status, created_at) " +
                        "VALUES (?, ?, ?, ?, 'visible', now() - ?::interval)",
                ).use { statement ->
                    statement.setObject(1, messageId)
                    statement.setObject(2, conversationId)
                    statement.setObject(3, senderUserId)
                    statement.setString(4, body)
                    statement.setString(5, ago)
                    statement.executeUpdate()
                }
        }
        return messageId
    }

    /** The stamped expiry as seconds after the message was sent, or null when it has none. */
    private fun DataSource.stampedExpirySeconds(messageId: UUID): Long? =
        connection.use { connection ->
            connection
                .prepareStatement("SELECT EXTRACT(EPOCH FROM expires_at - created_at)::bigint FROM messages WHERE id = ?")
                .use { statement ->
                    statement.setObject(1, messageId)
                    statement.executeQuery().use { rs ->
                        rs.next()
                        rs.getLong(1).takeUnless { rs.wasNull() }
                    }
                }
        }

    /** Re-runs V190 (it is re-runnable: every DDL step is IF [NOT] EXISTS, the backfill only fills NULLs). */
    private fun DataSource.runV190() {
        val sql =
            requireNotNull(
                javaClass.classLoader.getResource("db/migration/V190__conversation_owned_message_expiry.sql"),
            ) { "V190 not on the classpath" }.readText()
        connection.use { connection -> connection.createStatement().use { it.execute(sql) } }
    }

    private fun DataSource.lastUserMessageExpiry(conversationId: UUID): java.sql.Timestamp? =
        connection.use { connection ->
            connection
                .prepareStatement(
                    "SELECT expires_at FROM messages WHERE conversation_id = ? AND message_type = 'user' ORDER BY created_at DESC LIMIT 1",
                ).use { statement ->
                    statement.setObject(1, conversationId)
                    statement.executeQuery().use { rs -> if (rs.next()) rs.getTimestamp(1) else null }
                }
        }

    private fun DataSource.setSeatTimer(
        conversationId: UUID,
        userId: UUID,
        seconds: Int,
    ) = exec(
        "UPDATE conversation_participants SET message_expiry_seconds = ? WHERE conversation_id = ? AND user_id = ?",
        seconds,
        conversationId,
        userId,
    )

    /** Whether [userId]'s seat in [conversationId] is active, and its own timer. */
    private fun DataSource.partnerSeat(
        conversationId: UUID,
        userId: UUID,
    ): Pair<Boolean, Int?> =
        connection.use { connection ->
            connection
                .prepareStatement(
                    "SELECT invitation_status = 'active' AND left_at IS NULL, message_expiry_seconds " +
                        "FROM conversation_participants WHERE conversation_id = ? AND user_id = ?",
                ).use { statement ->
                    statement.setObject(1, conversationId)
                    statement.setObject(2, userId)
                    statement.executeQuery().use { rs ->
                        rs.next()
                        val active = rs.getBoolean(1)
                        active to rs.getInt(2).takeUnless { rs.wasNull() }
                    }
                }
        }

    private fun DataSource.conversationTimerOf(conversationId: UUID): Int? =
        connection.use { connection ->
            connection
                .prepareStatement("SELECT message_expiry_seconds FROM conversations WHERE id = ?")
                .use { statement ->
                    statement.setObject(1, conversationId)
                    statement.executeQuery().use { rs -> if (rs.next()) rs.getInt(1).takeUnless { rs.wasNull() } else null }
                }
        }

    private fun DataSource.ageUserMessages(
        conversationId: UUID,
        interval: String,
    ) {
        connection.use { connection ->
            connection
                .prepareStatement(
                    "UPDATE messages SET created_at = now() - ?::interval WHERE conversation_id = ? AND message_type = 'user'",
                ).use { statement ->
                    statement.setString(1, interval)
                    statement.setObject(2, conversationId)
                    statement.executeUpdate()
                }
        }
    }

    private fun DataSource.countMessages(conversationId: UUID): Int =
        connection.use { connection ->
            connection
                .prepareStatement("SELECT COUNT(*) FROM messages WHERE conversation_id = ?")
                .use { statement ->
                    statement.setObject(1, conversationId)
                    statement.executeQuery().use { rs ->
                        rs.next()
                        rs.getInt(1)
                    }
                }
        }

    private fun DataSource.insertUserWithProfile(
        userId: UUID,
        displayName: String,
    ) {
        connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    INSERT INTO users (id, status)
                    VALUES (?, 'active')
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, userId)
                    statement.executeUpdate()
                }
            connection
                .prepareStatement(
                    """
                    INSERT INTO profiles (user_id, display_name, moderation_status, visibility_status)
                    VALUES (?, ?, 'approved', 'visible')
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, userId)
                    statement.setString(2, displayName)
                    statement.executeUpdate()
                }
            connection
                .prepareStatement(
                    """
                    INSERT INTO discovery_settings (user_id)
                    VALUES (?)
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, userId)
                    statement.executeUpdate()
                }
        }
    }

    private fun DataSource.insertMatch(
        userA: UUID,
        userB: UUID,
    ) {
        val (left, right) = if (userA.compareTo(userB) < 0) userA to userB else userB to userA
        connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    INSERT INTO matches (id, user_a, user_b)
                    VALUES (?, ?, ?)
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, UUID.randomUUID())
                    statement.setObject(2, left)
                    statement.setObject(3, right)
                    statement.executeUpdate()
                }
        }
    }

    private fun DataSource.setGridMessagePolicy(
        userId: UUID,
        allowGridMessages: Boolean,
        policy: String,
    ) {
        connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    UPDATE discovery_settings
                    SET allow_grid_messages = ?,
                        grid_message_policy = ?
                    WHERE user_id = ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setBoolean(1, allowGridMessages)
                    statement.setString(2, policy)
                    statement.setObject(3, userId)
                    statement.executeUpdate()
                }
        }
    }

    // Approved selfie photo verification writes profiles.verified_at (V103).
    private fun DataSource.setPhotoVerified(userId: UUID) {
        connection.use { connection ->
            connection
                .prepareStatement("UPDATE profiles SET face_photo_verified_at = now(), verified_at = now() WHERE user_id = ?")
                .use { statement ->
                    statement.setObject(1, userId)
                    statement.executeUpdate()
                }
        }
    }

    private fun DataSource.countMessagesInConversation(conversationId: UUID): Int =
        connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT COUNT(*) AS row_count
                    FROM messages
                    WHERE conversation_id = ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, conversationId)
                    statement.executeQuery().use { rs ->
                        rs.next()
                        rs.getInt("row_count")
                    }
                }
        }

    private fun DataSource.countMessageReviewQueueRows(messageId: UUID): Int =
        connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT COUNT(*) AS row_count
                    FROM message_review_queue
                    WHERE message_id = ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, messageId)
                    statement.executeQuery().use { rs ->
                        rs.next()
                        rs.getInt("row_count")
                    }
                }
        }

    private fun DataSource.messageReviewQueueStatus(messageId: UUID): String? =
        connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT status
                    FROM message_review_queue
                    WHERE message_id = ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, messageId)
                    statement.executeQuery().use { rs ->
                        if (rs.next()) rs.getString("status") else null
                    }
                }
        }

    private fun DataSource.countAdminAuditRows(action: String): Int =
        connection.use { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT COUNT(*) AS row_count
                    FROM admin_audit_log
                    WHERE action = ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, action)
                    statement.executeQuery().use { rs ->
                        rs.next()
                        rs.getInt("row_count")
                    }
                }
        }
}
