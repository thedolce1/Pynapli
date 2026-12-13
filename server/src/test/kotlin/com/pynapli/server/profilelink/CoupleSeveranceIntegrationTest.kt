package com.pynapli.server.profilelink

import com.pynapli.server.activity.ActivityRequestFixtures.seedOpenPartnerChatInvite
import com.pynapli.server.activity.ActivityRequestFixtures.seedPsyncInvite
import com.pynapli.server.activity.ActivityService
import com.pynapli.server.activity.JdbcActivityRepository
import com.pynapli.server.grid.insertActiveProfileLink
import com.pynapli.server.grid.insertBlock
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.messaging.JdbcMessagingRepository
import com.pynapli.server.messaging.MessagingException
import com.pynapli.server.messaging.MessagingService
import com.pynapli.server.messaging.PartnerInviteResult
import com.pynapli.server.psync.JdbcPsyncSessionRepository
import com.pynapli.server.psync.PSYNC_CONSENT_ACCEPTED
import com.pynapli.server.psync.PSYNC_ROLE_INITIATOR
import com.pynapli.server.psync.PSYNC_STATUS_INVITED
import com.pynapli.server.psync.PsyncException
import com.pynapli.server.psync.PsyncSession
import com.pynapli.server.psync.PsyncSessionParticipant
import com.pynapli.server.safety.JdbcBlockRepository
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.tonight.JdbcTonightSessionRepository
import com.pynapli.server.tonight.TONIGHT_APPROVAL_APPROVED
import com.pynapli.server.tonight.TONIGHT_APPROVAL_PENDING
import com.pynapli.server.tonight.TONIGHT_MODE_SOLO
import com.pynapli.server.tonight.TONIGHT_MODE_TOGETHER
import com.pynapli.server.tonight.TONIGHT_ROLE_OWNER
import com.pynapli.server.tonight.TONIGHT_ROLE_PARTNER
import com.pynapli.server.tonight.TONIGHT_STATUS_ACTIVE
import com.pynapli.server.tonight.TONIGHT_STATUS_PROPOSED
import com.pynapli.server.tonight.TonightSession
import com.pynapli.server.tonight.TonightSessionParticipant
import com.pynapli.server.tonight.TonightSessionRepository.InsertOutcome
import com.pynapli.shared.network.dto.CreateDirectConversationRequestDto
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * SEC-7 (#3, #4, #5, #8, #9, #10): nothing couple-only survives an unlink or a block between partners,
 * and a partner-link invite can't be accepted across a block, an unmatch or the inviter hiding the
 * acceptor (always the neutral refusal). Alex is linked with Jo, Sam with Riley; Kim and Lee are single.
 */
class CoupleSeveranceIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val alex = UUID.fromString("00000000-0000-0000-0000-000000007a01")
    private val jo = UUID.fromString("00000000-0000-0000-0000-000000007a02")
    private val sam = UUID.fromString("00000000-0000-0000-0000-000000007a03")
    private val riley = UUID.fromString("00000000-0000-0000-0000-000000007a04")
    private val kim = UUID.fromString("00000000-0000-0000-0000-000000007a05")
    private val lee = UUID.fromString("00000000-0000-0000-0000-000000007a06")
    private val links = JdbcProfileLinkRepository(dataSource)

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
        listOf(alex to "Alex", jo to "Jo", sam to "Sam", riley to "Riley", kim to "Kim", lee to "Lee")
            .forEachIndexed { index, (id, name) -> dataSource.insertDiscoverableUser(id, name, 30 + index, -79.38, 43.65) }
        link(alex, jo)
        link(sam, riley)
    }

    private fun link(
        userA: UUID,
        userB: UUID,
    ) {
        dataSource.insertActiveProfileLink(userId = userA, linkedUserId = userB)
        dataSource.insertActiveProfileLink(userId = userB, linkedUserId = userA)
    }

    private fun messaging(): MessagingService =
        MessagingService(
            JdbcMessagingRepository(
                dataSource,
                contactBlockTokens =
                    com.pynapli.server.contactblocks.ContactBlockTokens
                        .localDevelopment(),
            ),
            blockRepository = JdbcBlockRepository(dataSource),
        )

    private suspend fun MessagingService.alexSamThreadWithJoInvited(): String {
        val conversationId =
            createDirectConversation(alex, CreateDirectConversationRequestDto(targetUserId = sam.toString(), origin = "grid"))
                .conversation.conversationId
        inviteLinkedPartnerToConversation(alex, conversationId)
        val inviteId =
            getConversationDetail(alex, conversationId)
                .conversation.partnerInvites
                .single { it.invitedPartnerUserId == jo.toString() }
                .inviteId
        // Sam approves first, so Jo's own accept would complete it.
        acceptPartnerInvite(sam, conversationId, inviteId)
        return conversationId
    }

    private fun scalar(
        sql: String,
        vararg args: Any,
    ): String? =
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                args.forEachIndexed { index, arg -> statement.setObject(index + 1, arg) }
                statement.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }
        }

    private fun execute(
        sql: String,
        vararg args: Any,
    ) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                args.forEachIndexed { index, arg -> statement.setObject(index + 1, arg) }
                statement.executeUpdate()
            }
        }
    }

    private fun seatStatus(
        conversationId: String,
        userId: UUID,
    ): String? =
        scalar(
            "SELECT invitation_status FROM conversation_participants WHERE conversation_id = ? AND user_id = ?",
            UUID.fromString(conversationId),
            userId,
        )

    // --- #3: partner chat invites ---

    @Test
    fun unlinkingEndsAnOpenPartnerChatInviteSoTheExCanNeverJoin() =
        runBlocking<Unit> {
            val service = messaging()
            val conversationId = service.alexSamThreadWithJoInvited()

            assertEquals(true, links.unlinkCurrent(alex))

            assertEquals("declined", seatStatus(conversationId, jo), "Jo's invited seat goes with the link")
            val code = assertFailsWith<MessagingException> { service.acceptPartnerInvite(jo, conversationId) }.code
            assertEquals("PARTNER_INVITE_NOT_FOUND", code)
            assertEquals(
                "0",
                scalar("SELECT count(*) FROM partner_chat_invites WHERE resolved_at IS NULL AND invited_partner_user_id = ?", jo),
            )
        }

    @Test
    fun aPartnerChatInviteNeverCompletesOnceTheLinkIsGone() =
        runBlocking<Unit> {
            val service = messaging()
            val conversationId = service.alexSamThreadWithJoInvited()
            // A link ended without the unlink's cleanup (as rows written before SEC-7 could be).
            execute("UPDATE user_profile_links SET status = 'unlinked', unlinked_at = now() WHERE user_id IN (?, ?)", alex, jo)

            val code = assertFailsWith<MessagingException> { service.acceptPartnerInvite(jo, conversationId) }.code
            assertEquals("PARTNER_INVITE_NOT_FOUND", code)
            assertEquals("invited", seatStatus(conversationId, jo), "Jo never became a member")
        }

    // --- AC-6 (plan AC-9, A17): an ex-partner's Requests rows leave with the link ---

    @Test
    fun afterAnUnlinkTheExsRequestsServeNothingFromTheOtherPartner() =
        runBlocking<Unit> {
            val activity =
                ActivityService(
                    repository =
                        JdbcActivityRepository(
                            dataSource,
                            contactBlockTokens =
                                com.pynapli.server.contactblocks.ContactBlockTokens
                                    .localDevelopment(),
                        ),
                )
            val proposal = together(alex, jo)
            val inserted = JdbcTonightSessionRepository(dataSource).insertSessionIfAllowed(proposal, Instant.now(), null)
            assertEquals(InsertOutcome.Inserted::class, inserted::class)
            activity.recordTonightInvite(proposerUserId = alex, partnerUserId = jo, sessionId = proposal.id)
            val psyncInvite = dataSource.seedPsyncInvite(initiator = alex, invitee = jo)
            activity.recordPsyncSessionEvent(recipientUserId = jo, actorUserId = alex, eventType = "psync_invite", sessionId = psyncInvite)
            activity.recordPsyncSessionEvent(jo, alex, "psync_recap", UUID.randomUUID())
            val conversationId = dataSource.seedOpenPartnerChatInvite(inviter = alex, invitee = jo)
            activity.recordPartnerChatInvite(inviterUserId = alex, inviteeUserId = jo, conversationId = conversationId)
            val before =
                activity
                    .listActivity(jo, tabText = "requests")
                    .items
                    .map { it.type }
                    .toSet()
            assertEquals(setOf("tonight_invite", "psync_invite", "psync_recap", "partner_chat_invite"), before)

            assertEquals(true, links.unlinkCurrent(alex))

            val after = activity.listActivity(jo, tabText = "requests").items.filter { it.actorUserId == alex.toString() }
            assertEquals(emptyList(), after.map { it.type }, "nothing couple-only from the ex is served")
            assertEquals(0, activity.getActivitySummary(jo).badgeCount)
        }

    // --- #4: blocking a linked partner ---

    @Test
    fun blockingYourLinkedPartnerUnlinksAndEndsTheirChatInvite() =
        runBlocking<Unit> {
            val service = messaging()
            val conversationId = service.alexSamThreadWithJoInvited()

            JdbcBlockRepository(dataSource).block(alex, jo, null)

            assertNull(links.getSummary(alex).current, "the link is gone for the blocker")
            assertNull(links.getSummary(jo).current, "and for the blocked partner")
            assertEquals("declined", seatStatus(conversationId, jo))
        }

    @Test
    fun blockingSomeoneElseLeavesYourOwnLinkAlone() =
        runBlocking<Unit> {
            JdbcBlockRepository(dataSource).block(alex, sam, null)

            assertEquals(jo, links.getSummary(alex).current?.otherUserId)
            assertEquals(riley, links.getSummary(sam).current?.otherUserId)
        }

    // --- #8, #9: partner-link invites across a block, an unmatch or a hide ---

    @Test
    fun aBlockEndsAPendingPartnerInviteAtOnce() =
        runBlocking<Unit> {
            val invite = links.createInvitation(kim, lee)

            JdbcBlockRepository(dataSource).block(kim, lee, null)

            assertEquals(emptyList(), links.getSummary(lee).incomingInvites, "Lee no longer sees Kim's invite")
            assertEquals(ProfileLinkAcceptOutcome.NotFound, links.acceptInvitation(lee, invite.linkId))
        }

    @Test
    fun aBlockThatRacedTheInviteMakesTheAcceptUnavailableAndEndsIt() =
        runBlocking<Unit> {
            val invite = links.createInvitation(kim, lee)
            dataSource.insertBlock(blockerUserId = kim, blockedUserId = lee) // bypasses the block repository

            assertEquals(ProfileLinkAcceptOutcome.Unavailable, links.acceptInvitation(lee, invite.linkId))
            assertNull(links.getPendingInvitationForRecipient(lee, invite.linkId), "the invite is over")
            assertNull(links.getSummary(lee).current)
        }

    @Test
    fun anUnmatchAfterTheInviteMakesTheAcceptUnavailable() =
        runBlocking<Unit> {
            val invite = links.createInvitation(kim, lee)
            val (first, second) = listOf(kim, lee).sortedBy { it.toString() }
            execute("INSERT INTO swipe_unmatches (user_a, user_b, unmatched_by_user_id) VALUES (?, ?, ?)", first, second, kim)

            assertEquals(ProfileLinkAcceptOutcome.Unavailable, links.acceptInvitation(lee, invite.linkId))
        }

    @Test
    fun theInviterHidingTheAcceptorMakesTheAcceptUnavailableButNotTheOtherWayRound() =
        runBlocking<Unit> {
            val hidden = links.createInvitation(kim, lee)
            execute("INSERT INTO user_hidden_profiles (id, hider_user_id, hidden_user_id) VALUES (?, ?, ?)", UUID.randomUUID(), kim, lee)
            assertEquals(ProfileLinkAcceptOutcome.Unavailable, links.acceptInvitation(lee, hidden.linkId))

            execute("DELETE FROM user_hidden_profiles")
            val again = links.createInvitation(kim, lee)
            execute("INSERT INTO user_hidden_profiles (id, hider_user_id, hidden_user_id) VALUES (?, ?, ?)", UUID.randomUUID(), lee, kim)
            assertEquals(ProfileLinkAcceptOutcome.Accepted, links.acceptInvitation(lee, again.linkId))
        }

    // --- #5, #10: Psync and Tonight re-check the link in their own transaction ---

    @Test
    fun aPsyncSessionIsNeverCreatedOnAnUnlinkedLink() =
        runBlocking<Unit> {
            val linkId = UUID.fromString(scalar("SELECT id FROM user_profile_links WHERE user_id = ?", alex))
            links.unlinkCurrent(alex)
            val now = Instant.now()
            val session =
                PsyncSession(
                    id = UUID.randomUUID(),
                    partnerLinkId = linkId,
                    initiatorUserId = alex,
                    status = PSYNC_STATUS_INVITED,
                    filters = SwipeDeckRequestDto(radiusMeters = 25_000, limit = 20),
                    deckSize = 10,
                    deckSessionId = null,
                    createdAt = now,
                    startedAt = null,
                    expiresAt = now.plus(Duration.ofHours(1)),
                    endedAt = null,
                    participants = emptyList(),
                )
            val initiator =
                PsyncSessionParticipant(userId = alex, role = PSYNC_ROLE_INITIATOR, consentStatus = PSYNC_CONSENT_ACCEPTED, approved = true)

            val error = assertFailsWith<PsyncException> { JdbcPsyncSessionRepository(dataSource).insertSession(session, listOf(initiator)) }
            assertEquals("PSYNC_NO_LINKED_PARTNER", error.code)
            assertEquals("0", scalar("SELECT count(*) FROM psync_sessions WHERE partner_link_id = ?", linkId))
        }

    @Test
    fun aTogetherProposalIsRefusedOnceThePairIsUnlinked() =
        runBlocking<Unit> {
            links.unlinkCurrent(jo)

            val outcome = JdbcTonightSessionRepository(dataSource).insertSessionIfAllowed(together(alex, jo), Instant.now(), null)

            assertEquals(InsertOutcome.NoLinkedPartner, outcome)
        }

    @Test
    fun aTogetherProposalIsRefusedWhileThePartnerIsAlreadyLive() =
        runBlocking<Unit> {
            val tonight = JdbcTonightSessionRepository(dataSource)
            val now = Instant.now()
            assertEquals(InsertOutcome.Inserted::class, tonight.insertSessionIfAllowed(solo(riley, now), now, null)::class)

            assertEquals(InsertOutcome.PartnerAlreadyActive, tonight.insertSessionIfAllowed(together(sam, riley), now, null))
        }

    /**
     * SEC-7 review (#12): the race itself, not just the re-check. An unlink is held open mid-transaction while a
     * Psync create, a Tonight "together" proposal and a partner chat invite start on other connections: each
     * waits for it (no deadlock), and once it commits each finds no link, so nothing couple-only is written
     * after the unlink's cleanup ran.
     */
    @Test
    fun anUnlinkInFlightIsWaitedForAndNothingCoupleOnlyIsWrittenAfterIt() =
        runBlocking<Unit> {
            val linkId = UUID.fromString(scalar("SELECT id FROM user_profile_links WHERE user_id = ?", alex))
            val conversationId =
                UUID.fromString(
                    messaging()
                        .createDirectConversation(alex, CreateDirectConversationRequestDto(targetUserId = sam.toString(), origin = "grid"))
                        .conversation.conversationId,
                )
            val messagingRepository =
                JdbcMessagingRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                )
            val pool = Executors.newFixedThreadPool(3)
            val unlink = dataSource.connection
            try {
                unlink.autoCommit = false
                assertEquals(jo, unlink.severActiveLink(alex), "the unlink holds its locks, uncommitted")

                val psync =
                    pool.submit<String> {
                        runBlocking {
                            try {
                                JdbcPsyncSessionRepository(dataSource).insertSession(psyncSessionOn(linkId), listOf(psyncInitiator()))
                                "created"
                            } catch (error: PsyncException) {
                                error.code
                            }
                        }
                    }
                val tonight =
                    pool.submit<InsertOutcome> {
                        runBlocking {
                            JdbcTonightSessionRepository(dataSource).insertSessionIfAllowed(together(alex, jo), Instant.now(), null)
                        }
                    }
                val invite =
                    pool.submit<PartnerInviteResult> {
                        runBlocking { messagingRepository.inviteLinkedPartner(alex, conversationId, jo) }
                    }
                Thread.sleep(750)
                assertFalse(psync.isDone, "Psync create waits for the unlink")
                assertFalse(tonight.isDone, "the together proposal waits for the unlink")
                assertFalse(invite.isDone, "the partner chat invite waits for the unlink")

                unlink.commit()

                assertEquals("PSYNC_NO_LINKED_PARTNER", psync.get(30, TimeUnit.SECONDS))
                assertEquals(InsertOutcome.NoLinkedPartner, tonight.get(30, TimeUnit.SECONDS))
                assertEquals(PartnerInviteResult.NoLinkedPartner, invite.get(30, TimeUnit.SECONDS))
            } finally {
                if (!unlink.autoCommit) unlink.rollback()
                unlink.close()
                pool.shutdownNow()
            }
            assertEquals("0", scalar("SELECT count(*) FROM psync_sessions WHERE partner_link_id = ?", linkId))
            assertEquals(
                "0",
                scalar("SELECT count(*) FROM tonight_session_participants WHERE user_id IN (?, ?)", alex, jo),
                "no Tonight session for either of them",
            )
            assertEquals("0", scalar("SELECT count(*) FROM partner_chat_invites WHERE invited_partner_user_id = ?", jo))
            assertNull(seatStatus(conversationId.toString(), jo), "Jo never gets a seat in the thread")
        }

    private fun psyncSessionOn(linkId: UUID): PsyncSession {
        val now = Instant.now()
        return PsyncSession(
            id = UUID.randomUUID(),
            partnerLinkId = linkId,
            initiatorUserId = alex,
            status = PSYNC_STATUS_INVITED,
            filters = SwipeDeckRequestDto(radiusMeters = 25_000, limit = 20),
            deckSize = 10,
            deckSessionId = null,
            createdAt = now,
            startedAt = null,
            expiresAt = now.plus(Duration.ofHours(1)),
            endedAt = null,
            participants = emptyList(),
        )
    }

    private fun psyncInitiator() = PsyncSessionParticipant(userId = alex, role = PSYNC_ROLE_INITIATOR, consentStatus = PSYNC_CONSENT_ACCEPTED, approved = true)

    private fun together(
        owner: UUID,
        partner: UUID,
        now: Instant = Instant.now(),
    ): TonightSession =
        TonightSession(
            id = UUID.randomUUID(),
            createdByUserId = owner,
            mode = TONIGHT_MODE_TOGETHER,
            intent = "together",
            hostMode = "public_meet_first",
            note = null,
            photoMediaAssetId = null,
            mapVisible = false,
            status = TONIGHT_STATUS_PROPOSED,
            createdAt = now,
            startedAt = null,
            expiresAt = now.plus(Duration.ofHours(2)),
            endedAt = null,
            participants =
                listOf(
                    TonightSessionParticipant(owner, TONIGHT_ROLE_OWNER, TONIGHT_APPROVAL_APPROVED, approvedAt = now),
                    TonightSessionParticipant(partner, TONIGHT_ROLE_PARTNER, TONIGHT_APPROVAL_PENDING, approvedAt = null),
                ),
        )

    private fun solo(
        owner: UUID,
        now: Instant,
    ): TonightSession =
        together(owner, owner, now).copy(
            mode = TONIGHT_MODE_SOLO,
            intent = "solo",
            status = TONIGHT_STATUS_ACTIVE,
            startedAt = now,
            participants = listOf(TonightSessionParticipant(owner, TONIGHT_ROLE_OWNER, TONIGHT_APPROVAL_APPROVED, approvedAt = now)),
        )
}
