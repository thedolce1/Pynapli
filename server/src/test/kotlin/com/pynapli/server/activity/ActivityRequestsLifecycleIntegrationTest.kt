package com.pynapli.server.activity

import com.pynapli.server.activity.ActivityRequestFixtures.deletePrivateAlbum
import com.pynapli.server.activity.ActivityRequestFixtures.fixtureScalar
import com.pynapli.server.activity.ActivityRequestFixtures.fixtureUpdate
import com.pynapli.server.activity.ActivityRequestFixtures.insertRequestEvent
import com.pynapli.server.activity.ActivityRequestFixtures.linkPartners
import com.pynapli.server.activity.ActivityRequestFixtures.partnerChatInviteMetadata
import com.pynapli.server.activity.ActivityRequestFixtures.resolvePartnerChatInvite
import com.pynapli.server.activity.ActivityRequestFixtures.revokeAlbumGrant
import com.pynapli.server.activity.ActivityRequestFixtures.seedAlbumGrant
import com.pynapli.server.activity.ActivityRequestFixtures.seedAlbumRequest
import com.pynapli.server.activity.ActivityRequestFixtures.seedOpenPartnerChatInvite
import com.pynapli.server.activity.ActivityRequestFixtures.seedPsyncInvite
import com.pynapli.server.activity.ActivityRequestFixtures.sessionMetadata
import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.messaging.JdbcMessagingRepository
import com.pynapli.server.messaging.PartnerInviteResult
import com.pynapli.server.profilelink.JdbcProfileLinkRepository
import com.pynapli.server.safety.JdbcBlockRepository
import com.pynapli.server.subscriptions.EntitlementPolicy
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.tonight.JdbcTonightSessionRepository
import com.pynapli.server.tonight.TonightSessionService
import com.pynapli.shared.network.dto.ActivityEventDto
import com.pynapli.shared.network.dto.ProposeTonightSessionRequestDto
import com.pynapli.shared.network.dto.SubscriptionTier
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * AC-6 (plan AC-9; A17, founder Q2): a Requests row is listed, and badges, only while what it asks about is still
 * open; a partner's Playing Tonight proposal is one Requests row, never paywalled, gone once answered. The viewer is
 * on the Free plan throughout, so every assertion also holds for a capped member. Alex is linked with Jo.
 */
class ActivityRequestsLifecycleIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val alex = UUID.fromString("00000000-0000-0000-0000-00000000ac01")
    private val jo = UUID.fromString("00000000-0000-0000-0000-00000000ac02")
    private val sam = UUID.fromString("00000000-0000-0000-0000-00000000ac03")
    private val kim = UUID.fromString("00000000-0000-0000-0000-00000000ac04")
    private val lee = UUID.fromString("00000000-0000-0000-0000-00000000ac05")
    private val riley = UUID.fromString("00000000-0000-0000-0000-00000000ac06")
    private val repository = JdbcActivityRepository(dataSource, contactBlockTokens = ContactBlockTokens.localDevelopment())
    private val links = JdbcProfileLinkRepository(dataSource)
    private val blocks = JdbcBlockRepository(dataSource)

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
        seedMembers()
    }

    private fun seedMembers() {
        listOf(alex to "Alex", jo to "Jo", sam to "Sam", kim to "Kim", lee to "Lee", riley to "Riley")
            .forEachIndexed { index, (id, name) -> dataSource.insertDiscoverableUser(id, name, 30 + index, -79.38, 43.65) }
        dataSource.linkPartners(alex, jo)
    }

    private fun freePlan(): SubscriptionService {
        val subscriptions = mockk<SubscriptionService>(relaxed = true)
        coEvery { subscriptions.getPolicy(any()) } returns
            EntitlementPolicy(
                tier = SubscriptionTier.FREE,
                activityRevealLimit = 1,
                advancedFiltersAllowed = false,
                gridPageLimit = 60,
                gridResultDepthLimit = 60,
                psyncMaxDeckSize = 10,
            )
        return subscriptions
    }

    private val activity: ActivityService by lazy {
        ActivityService(repository = repository, blockRepository = blocks, subscriptionService = freePlan())
    }

    private fun tonight(): TonightSessionService =
        TonightSessionService(
            repository = JdbcTonightSessionRepository(dataSource),
            subscriptionService = null,
            activityService = activity,
        )

    private suspend fun requests(userId: UUID): List<ActivityEventDto> = activity.listActivity(userId, tabText = "requests").items

    private suspend fun all(userId: UUID): List<ActivityEventDto> = activity.listActivity(userId, tabText = "all").items

    private suspend fun proposeTogether(): UUID = UUID.fromString(tonight().propose(alex, ProposeTonightSessionRequestDto(mode = "together", intent = "together")).id)

    private suspend fun assertNoTonightInvite(why: String) {
        assertTrue(requests(jo).none { it.type == "tonight_invite" }, "$why: the row is gone")
        val summary = activity.getActivitySummary(jo)
        assertEquals(0, summary.partnerInviteCount, "$why: no invite badge")
        assertEquals(0, summary.badgeCount, "$why: no badge at all")
    }

    // --- Tonight (founder Q2) ---

    @Test
    fun aTogetherProposalIsOneUngatedRequestsRowForThePartnerOnly() =
        runBlocking<Unit> {
            val sessionId = proposeTogether()

            val page = activity.listActivity(jo, tabText = "requests")
            val row = page.items.single()
            assertEquals("tonight_invite", row.type)
            assertEquals(alex.toString(), row.actorUserId)
            assertFalse(row.seen)
            assertNull(row.psyncSessionId, "a Tonight row never carries an internal session id")
            assertFalse(page.hasGated, "Requests are never paywalled, Free included")
            val summary = activity.getActivitySummary(jo)
            assertEquals(1, summary.partnerInviteCount)
            assertEquals(1, summary.badgeCount)
            assertEquals("requests", summary.latestBadgeTab)
            assertTrue(requests(alex).isEmpty(), "the proposer gets no row")

            // Recording it again for the same session writes nothing new.
            activity.recordTonightInvite(proposerUserId = alex, partnerUserId = jo, sessionId = sessionId)
            assertEquals(
                "1",
                dataSource.fixtureScalar("SELECT count(*) FROM activity_events WHERE event_type = 'tonight_invite'"),
            )
        }

    @Test
    fun approvingRemovesTheTonightInvite() =
        runBlocking<Unit> {
            val sessionId = proposeTogether()
            tonight().approve(sessionId, jo)
            assertNoTonightInvite("approve")
        }

    @Test
    fun decliningRemovesTheTonightInvite() =
        runBlocking<Unit> {
            val sessionId = proposeTogether()
            tonight().decline(sessionId, jo)
            assertNoTonightInvite("decline")
        }

    @Test
    fun theOwnerEndingOrQuickExitingRemovesTheTonightInvite() =
        runBlocking<Unit> {
            val ended = proposeTogether()
            tonight().end(ended, alex)
            assertNoTonightInvite("owner end")

            proposeTogether()
            tonight().quickExit(alex)
            assertNoTonightInvite("quick exit")
        }

    @Test
    fun aLapsedProposalLeavesWithOrWithoutTheExpirySweep() =
        runBlocking<Unit> {
            val sessionId = proposeTogether()
            dataSource.fixtureUpdate("UPDATE tonight_sessions SET expires_at = now() - interval '1 minute' WHERE id = ?", sessionId)
            assertNoTonightInvite("past expires_at, no sweep yet")

            tonight().expireStale()
            assertEquals("expired", dataSource.fixtureScalar("SELECT status FROM tonight_sessions WHERE id = ?", sessionId))
            assertNoTonightInvite("after the sweep")
        }

    @Test
    fun anUnlinkRemovesTheTonightInvite() =
        runBlocking<Unit> {
            proposeTogether()
            assertTrue(links.unlinkCurrent(jo))
            assertNoTonightInvite("unlink")
        }

    @Test
    fun aBlockRemovesTheTonightInvite() =
        runBlocking<Unit> {
            proposeTogether()
            blocks.block(jo, alex, null)
            assertNoTonightInvite("block")
        }

    // --- psync_invite ---

    private suspend fun psyncInviteCase(
        why: String,
        exit: suspend (UUID) -> Unit,
    ) {
        val sessionId = dataSource.seedPsyncInvite(initiator = alex, invitee = jo)
        activity.recordPsyncSessionEvent(recipientUserId = jo, actorUserId = alex, eventType = "psync_invite", sessionId = sessionId)
        assertEquals(sessionId.toString(), requests(jo).single().psyncSessionId, "$why: listed while open")
        assertEquals(1, activity.getActivitySummary(jo).psyncInviteCount, "$why: badged while open")

        exit(sessionId)

        assertTrue(requests(jo).isEmpty(), "$why: gone from the feed")
        assertEquals(0, activity.getActivitySummary(jo).psyncInviteCount, "$why: and from the badge")
    }

    @Test
    fun aPsyncInviteLeavesOnceAnsweredCancelledLapsedOrUnlinked() =
        runBlocking<Unit> {
            psyncInviteCase("accept") { id ->
                dataSource.fixtureUpdate(
                    """
                    UPDATE psync_session_participants SET consent_status = 'accepted', approved = true
                    WHERE session_id = ? AND user_id = ?
                    """.trimIndent(),
                    id,
                    jo,
                )
                dataSource.fixtureUpdate("UPDATE psync_sessions SET status = 'configuring' WHERE id = ?", id)
            }
            psyncInviteCase("deny") { id ->
                dataSource.fixtureUpdate(
                    "UPDATE psync_session_participants SET consent_status = 'denied' WHERE session_id = ? AND user_id = ?",
                    id,
                    jo,
                )
                dataSource.fixtureUpdate("UPDATE psync_sessions SET status = 'cancelled', ended_at = now() WHERE id = ?", id)
            }
            psyncInviteCase("cancel") { id ->
                dataSource.fixtureUpdate("UPDATE psync_sessions SET status = 'cancelled', ended_at = now() WHERE id = ?", id)
            }
            psyncInviteCase("lapse") { id ->
                dataSource.fixtureUpdate("UPDATE psync_sessions SET expires_at = now() - interval '1 minute' WHERE id = ?", id)
            }
            psyncInviteCase("unlink") { assertTrue(links.unlinkCurrent(alex)) }
        }

    // --- psync_recap ---

    @Test
    fun aPsyncRecapIsListedOnlyWhileThePairIsStillLinked() =
        runBlocking<Unit> {
            repository.recordPsyncSessionEvent(jo, alex, "psync_recap", UUID.randomUUID())
            assertEquals("psync_recap", requests(jo).single().type)

            assertTrue(links.unlinkCurrent(alex))
            assertTrue(requests(jo).isEmpty(), "never names the ex-partner")

            // A session severed by the unlink completes afterwards and writes a late recap: still not served.
            assertTrue(repository.recordPsyncSessionEvent(jo, alex, "psync_recap", UUID.randomUUID()))
            assertTrue(requests(jo).isEmpty(), "a recap written after the unlink is not served")

            // Nor once Jo links with someone else.
            dataSource.linkPartners(jo, kim)
            assertTrue(requests(jo).isEmpty(), "nor after relinking with a new partner")
        }

    // --- partner_chat_invite ---

    @Test
    fun aPartnerChatInviteLeavesOnceDeclinedAcceptedOrUnlinked() =
        runBlocking<Unit> {
            val declined = dataSource.seedOpenPartnerChatInvite(inviter = alex, invitee = jo)
            repository.recordPartnerChatInvite(alex, jo, declined)
            assertEquals(declined.toString(), requests(jo).single().conversationId)
            assertEquals(1, activity.getActivitySummary(jo).partnerInviteCount)
            dataSource.resolvePartnerChatInvite(declined, jo, "declined")
            assertTrue(requests(jo).isEmpty(), "declined")
            assertEquals(0, activity.getActivitySummary(jo).partnerInviteCount)

            val accepted = dataSource.seedOpenPartnerChatInvite(inviter = alex, invitee = jo)
            repository.recordPartnerChatInvite(alex, jo, accepted)
            assertEquals(1, requests(jo).size)
            dataSource.resolvePartnerChatInvite(accepted, jo, "accepted")
            assertTrue(requests(jo).isEmpty(), "accepted")

            val severed = dataSource.seedOpenPartnerChatInvite(inviter = alex, invitee = jo)
            repository.recordPartnerChatInvite(alex, jo, severed)
            assertEquals(1, requests(jo).size)
            assertTrue(links.unlinkCurrent(alex))
            assertTrue(requests(jo).isEmpty(), "the unlink resolves the invite (SEC-7)")
            assertEquals(0, activity.getActivitySummary(jo).badgeCount)
        }

    @Test
    fun aPartnerChatInviteLeavesWhenTheInviteeOrTheInviterLeavesTheThread() =
        runBlocking<Unit> {
            val chats = JdbcMessagingRepository(dataSource, contactBlockTokens = ContactBlockTokens.localDevelopment())

            suspend fun threadWithJoInvited(third: UUID): UUID {
                val conversationId = chats.getOrCreateDirectConversation(alex, third, origin = "grid")!!.conversationId
                assertTrue(chats.inviteLinkedPartner(alex, conversationId, jo) is PartnerInviteResult.Invited)
                assertTrue(repository.recordPartnerChatInvite(alex, jo, conversationId))
                assertEquals(conversationId.toString(), requests(jo).single().conversationId)
                assertEquals(1, activity.getActivitySummary(jo).partnerInviteCount)
                return conversationId
            }

            fun seat(
                conversationId: UUID,
                userId: UUID,
            ): String? =
                dataSource.fixtureScalar(
                    "SELECT invitation_status FROM conversation_participants WHERE conversation_id = ? AND user_id = ?",
                    conversationId,
                    userId,
                )

            fun openInvites(conversationId: UUID): String? =
                dataSource.fixtureScalar(
                    "SELECT count(*) FROM partner_chat_invites WHERE thread_id = ? AND resolved_at IS NULL",
                    conversationId,
                )

            // Jo walks out of the invited seat: the invite is resolved with it.
            val inviteeLeft = threadWithJoInvited(sam)
            assertTrue(chats.leaveConversation(jo, inviteeLeft))
            assertTrue(requests(jo).isEmpty(), "the invitee left the thread")
            assertEquals(0, activity.getActivitySummary(jo).partnerInviteCount)
            assertEquals("0", openInvites(inviteeLeft))
            assertEquals("left", seat(inviteeLeft, jo))
            // Resolved as the invitee's decline (as the unlink does), so the usual 24-hour re-invite cooldown applies.
            assertEquals(PartnerInviteResult.CooldownActive, chats.inviteLinkedPartner(alex, inviteeLeft, jo))

            // Alex, who invited Jo, leaves: the invite ends and Jo's invited seat is declined.
            val inviterLeft = threadWithJoInvited(kim)
            assertEquals("invited", seat(inviterLeft, jo))
            assertTrue(chats.leaveConversation(alex, inviterLeft))
            assertTrue(requests(jo).isEmpty(), "the inviter left the thread")
            assertEquals(0, activity.getActivitySummary(jo).badgeCount)
            assertEquals("0", openInvites(inviterLeft))
            assertEquals("declined", seat(inviterLeft, jo), "Jo is no longer invited into a thread Alex left")
            assertEquals("active", seat(inviterLeft, kim), "Kim stays")
        }

    @Test
    fun aReInviteAfterADeclineComesBackUnseenAtItsNewTime() =
        runBlocking<Unit> {
            val conversationId = dataSource.seedOpenPartnerChatInvite(inviter = alex, invitee = jo)
            assertTrue(repository.recordPartnerChatInvite(alex, jo, conversationId))
            val first = requests(jo).single()
            activity.markActivityEventsSeen(jo, listOf(first.eventId))
            dataSource.resolvePartnerChatInvite(conversationId, jo, "declined")
            dataSource.fixtureUpdate(
                "UPDATE activity_events SET occurred_at = now() - interval '1 hour' WHERE id = ?",
                UUID.fromString(first.eventId),
            )

            dataSource.seedOpenPartnerChatInvite(inviter = alex, invitee = jo, conversationId = conversationId)
            assertTrue(repository.recordPartnerChatInvite(alex, jo, conversationId), "the one row is refreshed")

            val again = requests(jo).single()
            assertEquals(first.eventId, again.eventId)
            assertFalse(again.seen, "comes back as new")
            // The old row was an hour old; the re-invite dates it now.
            assertTrue(Instant.parse(again.occurredAt) > Instant.now().minusSeconds(600), "at the re-invite's time")
            assertEquals(1, activity.getActivitySummary(jo).partnerInviteCount, "and badges again")
        }

    // --- album_granted ---

    @Test
    fun anAlbumGrantIsListedOnlyWhileTheAlbumIsStillShared() =
        runBlocking<Unit> {
            dataSource.seedAlbumGrant(owner = sam, grantee = kim)
            repository.recordAlbumGranted(sam, kim)
            assertEquals("album_granted", requests(kim).single().type)
            assertEquals(1, activity.getActivitySummary(kim).albumGrantedCount)

            dataSource.revokeAlbumGrant(owner = sam, grantee = kim)
            assertTrue(requests(kim).isEmpty(), "revoked")
            assertEquals(0, activity.getActivitySummary(kim).albumGrantedCount)

            dataSource.seedAlbumGrant(owner = sam, grantee = kim)
            assertEquals(1, requests(kim).size, "a re-grant shows it again")

            dataSource.deletePrivateAlbum(sam)
            assertTrue(requests(kim).isEmpty(), "the album was deleted")
            assertEquals(0, activity.getActivitySummary(kim).badgeCount)
        }

    // --- album_request ---

    @Test
    fun anAlbumRequestIsListedOnlyWithAStatusItCanShow() =
        runBlocking<Unit> {
            dataSource.seedAlbumRequest(owner = kim, requester = alex, status = "pending")
            dataSource.seedAlbumRequest(owner = kim, requester = jo, status = "approved")
            dataSource.seedAlbumRequest(owner = kim, requester = sam, status = "denied")
            dataSource.seedAlbumRequest(owner = kim, requester = lee, status = "canceled")
            listOf(alex, jo, sam, lee, riley).forEach { requester -> dataSource.insertRequestEvent(kim, requester, "album_request") }

            val byActor = requests(kim).associate { it.actorUserId to it.albumRequestStatus }
            assertEquals(
                mapOf(alex.toString() to "pending", jo.toString() to "approved", sam.toString() to "denied"),
                byActor,
                "canceled and orphan (Riley: no request at all) rows are not served",
            )
            val summary = activity.getActivitySummary(kim)
            assertEquals(1, summary.albumRequestCount)
            assertEquals(1, summary.badgeCount, "only the pending request badges")
        }

    @Test
    fun anAlbumRequestForADeletedAlbumIsNeitherListedNorBadged() =
        runBlocking<Unit> {
            dataSource.seedAlbumRequest(owner = kim, requester = alex, status = "pending")
            dataSource.insertRequestEvent(kim, alex, "album_request")
            assertEquals(1, activity.getActivitySummary(kim).albumRequestCount)

            dataSource.deletePrivateAlbum(kim)

            assertTrue(requests(kim).isEmpty())
            assertEquals(0, activity.getActivitySummary(kim).badgeCount, "never badges forever")
        }

    // --- retired types, tab=all and the data export ---

    @Test
    fun retiredAndResolvedRowsAreLeftOutOfAllAndTheExport() =
        runBlocking<Unit> {
            val session = UUID.randomUUID()
            dataSource.insertRequestEvent(jo, alex, "psync_started", metadata = sessionMetadata(session))
            dataSource.insertRequestEvent(jo, alex, "psync_expired", metadata = sessionMetadata(session))
            dataSource.insertRequestEvent(jo, alex, "psync_invite", metadata = sessionMetadata(session))
            dataSource.insertRequestEvent(jo, alex, "partner_chat_invite", metadata = partnerChatInviteMetadata(UUID.randomUUID()))
            val openConversation = dataSource.seedOpenPartnerChatInvite(inviter = alex, invitee = jo)
            repository.recordPartnerChatInvite(alex, jo, openConversation)

            assertEquals(listOf("partner_chat_invite"), all(jo).map { it.type }, "tab=all lists only the open invite")
            val exported =
                ActivityFeedExport(activity).rowsFor(jo).rows.map {
                    it.jsonObject
                        .getValue("type")
                        .jsonPrimitive.content
                }
            assertEquals(listOf("partner_chat_invite"), exported, "the export is what the app shows")
            assertEquals(1, activity.getActivitySummary(jo).badgeCount)
        }
}
