package com.pynapli.server.profilelink

import com.pynapli.server.notifications.NotificationEventDraft
import com.pynapli.server.notifications.NotificationKind
import com.pynapli.server.notifications.NotificationOutboxRecord
import com.pynapli.server.notifications.NotificationPublisher
import com.pynapli.server.safety.BlockRecord
import com.pynapli.server.safety.BlockRepository
import com.pynapli.server.safety.BlockSummaryRecord
import com.pynapli.shared.network.dto.CreateProfileLinkInvitationRequestDto
import com.pynapli.shared.network.dto.ProfileLinkDirection
import com.pynapli.shared.network.dto.ProfileLinkStatus
import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ProfileLinkServiceTest {
    @Test
    fun createInvitationRejectsSelfTarget() =
        runBlocking {
            val user = uuid(1)
            val service = ProfileLinkService(InMemoryProfileLinkRepository(linkableUsers = setOf(user)))

            val error =
                assertFailsWith<ProfileLinkException> {
                    service.createInvitation(user, CreateProfileLinkInvitationRequestDto(targetUserId = user.toString()))
                }

            assertEquals("PROFILE_LINK_SELF_FORBIDDEN", error.code)
        }

    @Test
    fun createInvitationRejectsBlockedPair() =
        runBlocking {
            val requester = uuid(10)
            val target = uuid(11)
            val service =
                ProfileLinkService(
                    repository = InMemoryProfileLinkRepository(linkableUsers = setOf(requester, target)),
                    blockRepository = StaticBlockRepository(blockedPairs = setOf(requester to target)),
                )

            val error =
                assertFailsWith<ProfileLinkException> {
                    service.createInvitation(requester, CreateProfileLinkInvitationRequestDto(targetUserId = target.toString()))
                }

            assertEquals(LINK_INVITE_NOT_AVAILABLE, error.code)
        }

    /**
     * RT-1 (R6): every refusal that depends on the target answers the same code, so an invite never tells
     * a block, an unmatch, a hidden partner link, a recent breakup or a missing account apart.
     */
    @Test
    fun everyTargetDependentRefusalAnswersTheSameCode() =
        runBlocking {
            val requester = uuid(80)
            val missing = uuid(81)
            val blocked = uuid(82)
            val unmatched = uuid(83)
            val linked = uuid(84)
            val linkedPartner = uuid(85)
            val recentlyUnlinked = uuid(86)
            val exPartner = uuid(87)
            val repository =
                InMemoryProfileLinkRepository(
                    linkableUsers = setOf(requester, blocked, unmatched, linked, linkedPartner, recentlyUnlinked, exPartner),
                )
            val now = Instant.parse("2026-04-29T12:00:10Z")
            val setup = ProfileLinkService(repository = repository, clock = Clock.fixed(now, ZoneOffset.UTC))
            setup.createInvitation(linked, CreateProfileLinkInvitationRequestDto(targetUserId = linkedPartner.toString()))
            setup.acceptInvitation(
                linkedPartner,
                setup
                    .getSummary(linkedPartner)
                    .incomingInvites
                    .single()
                    .linkId,
            )
            setup.createInvitation(recentlyUnlinked, CreateProfileLinkInvitationRequestDto(targetUserId = exPartner.toString()))
            setup.acceptInvitation(
                exPartner,
                setup
                    .getSummary(exPartner)
                    .incomingInvites
                    .single()
                    .linkId,
            )
            setup.unlinkCurrent(recentlyUnlinked)

            val service =
                ProfileLinkService(
                    repository = repository,
                    blockRepository = StaticBlockRepository(blockedPairs = setOf(blocked to requester)),
                    clock = Clock.fixed(now, ZoneOffset.UTC),
                    unmatchLookup = StaticUnmatchLookup(setOf(requester to unmatched)),
                )
            val codes =
                listOf(missing, blocked, unmatched, linked, recentlyUnlinked).map { target ->
                    assertFailsWith<ProfileLinkException> {
                        service.createInvitation(requester, CreateProfileLinkInvitationRequestDto(targetUserId = target.toString()))
                    }.code
                }

            assertEquals(List(5) { LINK_INVITE_NOT_AVAILABLE }, codes)
        }

    @Test
    fun aDeclinedRequesterCantInviteTheSamePersonAgainForSevenDays() =
        runBlocking {
            val requester = uuid(90)
            val target = uuid(91)
            val repository = InMemoryProfileLinkRepository(linkableUsers = setOf(requester, target))
            val service =
                ProfileLinkService(repository = repository, clock = Clock.fixed(Instant.parse("2026-04-29T12:00:10Z"), ZoneOffset.UTC))
            service.createInvitation(requester, CreateProfileLinkInvitationRequestDto(targetUserId = target.toString()))
            service.declineInvitation(
                target,
                service
                    .getSummary(target)
                    .incomingInvites
                    .single()
                    .linkId,
            )

            val error =
                assertFailsWith<ProfileLinkException> {
                    service.createInvitation(requester, CreateProfileLinkInvitationRequestDto(targetUserId = target.toString()))
                }
            assertEquals(LINK_INVITE_NOT_AVAILABLE, error.code)

            // A week later the invite can be sent again.
            val later =
                ProfileLinkService(repository = repository, clock = Clock.fixed(Instant.parse("2026-05-07T12:00:00Z"), ZoneOffset.UTC))
            val summary = later.createInvitation(requester, CreateProfileLinkInvitationRequestDto(targetUserId = target.toString()))
            assertEquals(target.toString(), summary.outgoingInvites.single().otherUserId)
        }

    @Test
    fun createInvitationReturnsOutgoingAndRecipientCanSeeIncoming() =
        runBlocking {
            val requester = uuid(20)
            val target = uuid(21)
            val notifications = RecordingNotificationPublisher()
            val service =
                ProfileLinkService(
                    repository = InMemoryProfileLinkRepository(linkableUsers = setOf(requester, target)),
                    notificationPublisher = notifications,
                )

            val requesterSummary =
                service.createInvitation(
                    requester,
                    CreateProfileLinkInvitationRequestDto(targetUserId = target.toString()),
                )

            val outgoing = requesterSummary.outgoingInvites.single()
            assertEquals(target.toString(), outgoing.otherUserId)
            assertEquals(ProfileLinkDirection.OUTGOING, outgoing.direction)
            assertEquals(ProfileLinkStatus.PENDING, outgoing.status)

            val targetSummary = service.getSummary(target)
            val incoming = targetSummary.incomingInvites.single()
            assertEquals(requester.toString(), incoming.otherUserId)
            assertEquals(outgoing.linkId, incoming.linkId)
            assertEquals(ProfileLinkDirection.INCOMING, incoming.direction)
            assertEquals(NotificationKind.PROFILE_LINK_INVITE, notifications.events.single().kind)
            // Opens the linked-partner panel, where the invite is answered (it is not in Activity).
            assertEquals("partner", notifications.events.single().payload["target"])
            assertEquals(target, notifications.events.single().recipientUserId)
        }

    /** SEC-5 (#43): a far stranger with no tie reads the one neutral refusal, and gets no push. */
    @Test
    fun anInviteToSomeoneBeyondReachWithoutATieIsRefusedNeutrallyAndSendsNoPush() =
        runBlocking {
            val requester = uuid(200)
            val far = uuid(201)
            val tied = uuid(202)
            val notifications = RecordingNotificationPublisher()
            val service =
                ProfileLinkService(
                    repository = InMemoryProfileLinkRepository(linkableUsers = setOf(requester, far, tied)),
                    notificationPublisher = notifications,
                    destinationReachPolicy = reachPolicy(beyond = setOf(far), tied = setOf(tied)),
                )

            val error =
                assertFailsWith<ProfileLinkException> {
                    service.createInvitation(requester, CreateProfileLinkInvitationRequestDto(targetUserId = far.toString()))
                }
            assertEquals(LINK_INVITE_NOT_AVAILABLE, error.code)
            assertEquals(emptyList(), notifications.events)

            // A tie (a match or a thread) keeps long-distance couples able to link, push and all.
            service.createInvitation(requester, CreateProfileLinkInvitationRequestDto(targetUserId = tied.toString()))
            assertEquals(tied, notifications.events.single().recipientUserId)
        }

    /** SEC-5 (#43): at most three pending outgoing invites; incoming ones never count. */
    @Test
    fun pendingOutgoingInvitesAreCappedAtThree() =
        runBlocking<Unit> {
            val requester = uuid(210)
            val targets = (211..214).map { uuid(it) }
            val inviter = uuid(215)
            val repository = InMemoryProfileLinkRepository(linkableUsers = setOf(requester, inviter) + targets)
            val counters =
                com.pynapli.server.testsupport
                    .CountingRateLimitRepository()
            val service =
                ProfileLinkService(
                    repository = repository,
                    rateLimitService =
                        com.pynapli.server.safety
                            .RateLimitService(counters),
                )
            // Someone else's invite to the requester: incoming, not counted.
            service.createInvitation(inviter, CreateProfileLinkInvitationRequestDto(targetUserId = requester.toString()))

            targets.take(3).forEach { target ->
                service.createInvitation(requester, CreateProfileLinkInvitationRequestDto(targetUserId = target.toString()))
            }
            val error =
                assertFailsWith<ProfileLinkException> {
                    service.createInvitation(requester, CreateProfileLinkInvitationRequestDto(targetUserId = targets[3].toString()))
                }

            assertEquals(PROFILE_LINK_PENDING_LIMIT, error.code)
            assertEquals(3, service.getSummary(requester).outgoingInvites.size)
            // The refused fourth invite spent nothing from the day.
            assertEquals(3L, counters.counts["pynapli:rate:${com.pynapli.server.safety.RateLimitedAction.PROFILE_LINK_INVITE_DAILY}:$requester"])
            // The invite the requester received can still be accepted.
            service.acceptInvitation(
                requester,
                service
                    .getSummary(requester)
                    .incomingInvites
                    .single()
                    .linkId,
            )
        }

    /**
     * SEC-5 review #4: at the pending cap or out of budget, an invitable target and one that isn't (far, no
     * tie) get the very same answer, so the refusal reveals nothing about the target.
     */
    @Test
    fun atTheCapOrOutOfBudgetEveryTargetGetsTheSameRefusal() =
        runBlocking<Unit> {
            val requester = uuid(240)
            val earlier = (241..243).map { uuid(it) }
            val invitable = uuid(244)
            val far = uuid(245)
            val counters =
                com.pynapli.server.testsupport
                    .CountingRateLimitRepository()
            val service =
                ProfileLinkService(
                    repository = InMemoryProfileLinkRepository(linkableUsers = setOf(requester, invitable, far) + earlier),
                    destinationReachPolicy = reachPolicy(beyond = setOf(far), tied = emptySet()),
                    rateLimitService =
                        com.pynapli.server.safety
                            .RateLimitService(counters),
                )
            earlier.forEach { target ->
                service.createInvitation(requester, CreateProfileLinkInvitationRequestDto(targetUserId = target.toString()))
            }

            for (target in listOf(invitable, far)) {
                val error =
                    assertFailsWith<ProfileLinkException> {
                        service.createInvitation(requester, CreateProfileLinkInvitationRequestDto(targetUserId = target.toString()))
                    }
                assertEquals(PROFILE_LINK_PENDING_LIMIT, error.code, "target $target")
            }

            counters.counts["pynapli:rate:${com.pynapli.server.safety.RateLimitedAction.PROFILE_LINK_INVITE_DAILY}:$requester"] = 10
            for (target in listOf(invitable, far)) {
                val error =
                    assertFailsWith<ProfileLinkException> {
                        service.createInvitation(requester, CreateProfileLinkInvitationRequestDto(targetUserId = target.toString()))
                    }
                assertEquals(PROFILE_LINK_RATE_LIMITED, error.code, "target $target")
            }
        }

    /** SEC-5 (#43): a daily budget of invites actually sent, spent only when the invite would go out. */
    @Test
    fun theDailyInviteBudgetRefusesOnceSpent() =
        runBlocking {
            val requester = uuid(220)
            val target = uuid(221)
            val counters =
                com.pynapli.server.testsupport
                    .CountingRateLimitRepository()
            val key = "pynapli:rate:${com.pynapli.server.safety.RateLimitedAction.PROFILE_LINK_INVITE_DAILY}:$requester"
            counters.counts[key] = 10
            val notifications = RecordingNotificationPublisher()
            val service =
                ProfileLinkService(
                    repository = InMemoryProfileLinkRepository(linkableUsers = setOf(requester, target)),
                    notificationPublisher = notifications,
                    rateLimitService =
                        com.pynapli.server.safety
                            .RateLimitService(counters),
                )

            val error =
                assertFailsWith<ProfileLinkException> {
                    service.createInvitation(requester, CreateProfileLinkInvitationRequestDto(targetUserId = target.toString()))
                }
            assertEquals(PROFILE_LINK_RATE_LIMITED, error.code)
            assertEquals(emptyList(), notifications.events)
            assertEquals(emptyList(), service.getSummary(requester).outgoingInvites)

            // A refused self-invite never spends the budget; a sent invite spends one.
            counters.counts[key] = 0
            assertFailsWith<ProfileLinkException> {
                service.createInvitation(requester, CreateProfileLinkInvitationRequestDto(targetUserId = requester.toString()))
            }
            assertEquals(0L, counters.counts[key])
            service.createInvitation(requester, CreateProfileLinkInvitationRequestDto(targetUserId = target.toString()))
            assertEquals(1L, counters.counts[key])
            assertEquals(target, notifications.events.single().recipientUserId)
        }

    /** SEC-5 (#43): a target who hid the requester gets the neutral refusal and no push. */
    @Test
    fun aTargetWhoHidTheRequesterCantBeInvited() =
        runBlocking<Unit> {
            val requester = uuid(230)
            val hider = uuid(231)
            val notifications = RecordingNotificationPublisher()
            val hides =
                object : com.pynapli.server.safety.HiddenProfileRepository {
                    override suspend fun hideProfile(
                        hiderUserId: UUID,
                        hiddenUserId: UUID,
                        hideIdFactory: () -> UUID,
                    ): com.pynapli.server.safety.HiddenProfileRecord = throw UnsupportedOperationException()

                    override suspend fun unhideProfile(
                        hiderUserId: UUID,
                        hiddenUserId: UUID,
                    ): Boolean = false

                    override suspend fun listHiddenProfiles(hiderUserId: UUID): List<com.pynapli.server.safety.HiddenProfileSummaryRecord> = emptyList()

                    override suspend fun listHiddenProfileIds(hiderUserId: UUID): Set<UUID> = if (hiderUserId == hider) setOf(requester) else emptySet()
                }
            val service =
                ProfileLinkService(
                    repository = InMemoryProfileLinkRepository(linkableUsers = setOf(requester, hider)),
                    notificationPublisher = notifications,
                    hiddenProfileRepository = hides,
                )

            val error =
                assertFailsWith<ProfileLinkException> {
                    service.createInvitation(requester, CreateProfileLinkInvitationRequestDto(targetUserId = hider.toString()))
                }
            assertEquals(LINK_INVITE_NOT_AVAILABLE, error.code)
            assertEquals(emptyList(), notifications.events)
            // The other way round is untouched: the hider can still invite.
            service.createInvitation(hider, CreateProfileLinkInvitationRequestDto(targetUserId = requester.toString()))
        }

    @Test
    fun acceptInvitationCreatesCurrentLinkForBothUsers() =
        runBlocking {
            val requester = uuid(30)
            val recipient = uuid(31)
            val notifications = RecordingNotificationPublisher()
            val service =
                ProfileLinkService(
                    repository = InMemoryProfileLinkRepository(linkableUsers = setOf(requester, recipient)),
                    notificationPublisher = notifications,
                )
            service.createInvitation(requester, CreateProfileLinkInvitationRequestDto(targetUserId = recipient.toString()))
            val linkId =
                service
                    .getSummary(recipient)
                    .incomingInvites
                    .single()
                    .linkId

            val recipientSummary = service.acceptInvitation(recipient, linkId)

            val recipientCurrent = assertNotNull(recipientSummary.current)
            assertEquals(requester.toString(), recipientCurrent.otherUserId)
            assertEquals(ProfileLinkStatus.ACTIVE, recipientCurrent.status)
            assertEquals(ProfileLinkDirection.CURRENT, recipientCurrent.direction)
            assertEquals(emptyList(), recipientSummary.incomingInvites)
            assertEquals(emptyList(), recipientSummary.outgoingInvites)

            val requesterCurrent = assertNotNull(service.getSummary(requester).current)
            assertEquals(recipient.toString(), requesterCurrent.otherUserId)
            assertEquals(NotificationKind.PROFILE_LINK_ACCEPTED, notifications.events.last().kind)
            assertEquals("partner", notifications.events.last().payload["target"])
            assertEquals(requester, notifications.events.last().recipientUserId)
        }

    @Test
    fun declineInvitationClearsPendingForBothUsers() =
        runBlocking {
            val requester = uuid(40)
            val recipient = uuid(41)
            val service = ProfileLinkService(InMemoryProfileLinkRepository(linkableUsers = setOf(requester, recipient)))
            service.createInvitation(requester, CreateProfileLinkInvitationRequestDto(targetUserId = recipient.toString()))
            val linkId =
                service
                    .getSummary(recipient)
                    .incomingInvites
                    .single()
                    .linkId

            val recipientSummary = service.declineInvitation(recipient, linkId)

            assertEquals(emptyList(), recipientSummary.incomingInvites)
            assertEquals(emptyList(), service.getSummary(requester).outgoingInvites)
        }

    @Test
    fun unlinkCurrentClearsBothDirections() =
        runBlocking {
            val requester = uuid(50)
            val recipient = uuid(51)
            val service = ProfileLinkService(InMemoryProfileLinkRepository(linkableUsers = setOf(requester, recipient)))
            service.createInvitation(requester, CreateProfileLinkInvitationRequestDto(targetUserId = recipient.toString()))
            val linkId =
                service
                    .getSummary(recipient)
                    .incomingInvites
                    .single()
                    .linkId
            service.acceptInvitation(recipient, linkId)

            val requesterSummary = service.unlinkCurrent(requester)

            assertNull(requesterSummary.current)
            assertNull(service.getSummary(recipient).current)
        }

    @Test
    fun createInvitationRejectsRecentLinkCyclingAfterUnlink() =
        runBlocking {
            val userA = uuid(52)
            val userB = uuid(53)
            val userC = uuid(54)
            val repository = InMemoryProfileLinkRepository(linkableUsers = setOf(userA, userB, userC))
            val service =
                ProfileLinkService(
                    repository = repository,
                    clock = Clock.fixed(Instant.parse("2026-04-29T12:00:10Z"), ZoneOffset.UTC),
                    linkActivationCooldown = Duration.ofDays(7),
                )
            service.createInvitation(userA, CreateProfileLinkInvitationRequestDto(targetUserId = userB.toString()))
            val linkId =
                service
                    .getSummary(userB)
                    .incomingInvites
                    .single()
                    .linkId
            service.acceptInvitation(userB, linkId)
            service.unlinkCurrent(userA)

            val error =
                assertFailsWith<ProfileLinkException> {
                    service.createInvitation(userA, CreateProfileLinkInvitationRequestDto(targetUserId = userC.toString()))
                }

            assertEquals("PROFILE_LINK_COOLDOWN", error.code)
        }

    @Test
    fun acceptInvitationRejectsRecentLinkCyclingAfterUnlink() =
        runBlocking {
            val userA = uuid(55)
            val userB = uuid(56)
            val userC = uuid(57)
            val repository = InMemoryProfileLinkRepository(linkableUsers = setOf(userA, userB, userC))
            val service =
                ProfileLinkService(
                    repository = repository,
                    clock = Clock.fixed(Instant.parse("2026-04-29T12:00:10Z"), ZoneOffset.UTC),
                    linkActivationCooldown = Duration.ofDays(7),
                )
            service.createInvitation(userA, CreateProfileLinkInvitationRequestDto(targetUserId = userB.toString()))
            val activeInviteId =
                service
                    .getSummary(userB)
                    .incomingInvites
                    .single()
                    .linkId
            service.acceptInvitation(userB, activeInviteId)
            service.unlinkCurrent(userA)
            val oldInviteId = repository.seedPendingInvitation(userC, userA)

            val error =
                assertFailsWith<ProfileLinkException> {
                    service.acceptInvitation(userA, oldInviteId)
                }

            assertEquals("PROFILE_LINK_COOLDOWN", error.code)
        }

    @Test
    fun createInvitationAllowsLinkingAfterCooldownWindow() =
        runBlocking {
            val userA = uuid(58)
            val userB = uuid(59)
            val userC = uuid(60)
            val repository = InMemoryProfileLinkRepository(linkableUsers = setOf(userA, userB, userC))
            val service =
                ProfileLinkService(
                    repository = repository,
                    clock = Clock.fixed(Instant.parse("2026-05-07T12:00:00Z"), ZoneOffset.UTC),
                    linkActivationCooldown = Duration.ofDays(7),
                )
            service.createInvitation(userA, CreateProfileLinkInvitationRequestDto(targetUserId = userB.toString()))
            val linkId =
                service
                    .getSummary(userB)
                    .incomingInvites
                    .single()
                    .linkId
            service.acceptInvitation(userB, linkId)
            service.unlinkCurrent(userA)

            val summary = service.createInvitation(userA, CreateProfileLinkInvitationRequestDto(targetUserId = userC.toString()))

            assertEquals(userC.toString(), summary.outgoingInvites.single().otherUserId)
        }

    @Test
    fun createInvitationRejectsDuplicatePendingInvite() =
        runBlocking {
            val requester = uuid(61)
            val target = uuid(62)
            val service = ProfileLinkService(InMemoryProfileLinkRepository(linkableUsers = setOf(requester, target)))
            service.createInvitation(requester, CreateProfileLinkInvitationRequestDto(targetUserId = target.toString()))

            val error =
                assertFailsWith<ProfileLinkException> {
                    service.createInvitation(target, CreateProfileLinkInvitationRequestDto(targetUserId = requester.toString()))
                }

            assertEquals("PROFILE_LINK_INVITE_EXISTS", error.code)
        }

    @Test
    fun createInvitationRejectsAlreadyLinkedUsers() =
        runBlocking {
            val userA = uuid(70)
            val userB = uuid(71)
            val userC = uuid(72)
            val repository = InMemoryProfileLinkRepository(linkableUsers = setOf(userA, userB, userC))
            val service = ProfileLinkService(repository)
            service.createInvitation(userA, CreateProfileLinkInvitationRequestDto(targetUserId = userB.toString()))
            val linkId =
                service
                    .getSummary(userB)
                    .incomingInvites
                    .single()
                    .linkId
            service.acceptInvitation(userB, linkId)

            val error =
                assertFailsWith<ProfileLinkException> {
                    service.createInvitation(userA, CreateProfileLinkInvitationRequestDto(targetUserId = userC.toString()))
                }

            assertEquals("PROFILE_LINK_ALREADY_LINKED", error.code)
        }
}

private class InMemoryProfileLinkRepository(
    private val linkableUsers: Set<UUID>,
) : ProfileLinkRepository {
    private val rows = mutableListOf<LinkRow>()
    private val baseTime = Instant.parse("2026-04-29T12:00:00Z")
    private var sequence = 0L

    override suspend fun getSummary(viewerUserId: UUID): ProfileLinksSummaryRecord =
        ProfileLinksSummaryRecord(
            current =
                rows
                    .filter { it.userId == viewerUserId && it.status == ProfileLinkStatus.ACTIVE && it.unlinkedAt == null }
                    .maxByOrNull { it.createdAt }
                    ?.toRecord(ProfileLinkDirection.CURRENT, viewerUserId),
            incomingInvites =
                rows
                    .filter { it.linkedUserId == viewerUserId && it.status == ProfileLinkStatus.PENDING && it.unlinkedAt == null }
                    .sortedByDescending { it.createdAt }
                    .map { it.toRecord(ProfileLinkDirection.INCOMING, viewerUserId) },
            outgoingInvites =
                rows
                    .filter { it.userId == viewerUserId && it.status == ProfileLinkStatus.PENDING && it.unlinkedAt == null }
                    .sortedByDescending { it.createdAt }
                    .map { it.toRecord(ProfileLinkDirection.OUTGOING, viewerUserId) },
        )

    override suspend fun isLinkableUser(userId: UUID): Boolean = userId in linkableUsers

    override suspend fun hasActiveLink(userId: UUID): Boolean =
        rows.any {
            it.status == ProfileLinkStatus.ACTIVE &&
                it.unlinkedAt == null &&
                (it.userId == userId || it.linkedUserId == userId)
        }

    override suspend fun getPendingInvitationForRecipient(
        recipientUserId: UUID,
        linkId: UUID,
    ): PendingProfileLinkInvitationRecord? =
        rows
            .firstOrNull {
                it.linkId == linkId &&
                    it.linkedUserId == recipientUserId &&
                    it.status == ProfileLinkStatus.PENDING &&
                    it.unlinkedAt == null
            }?.toPendingRecord()

    override suspend fun findPendingBetween(
        userIdA: UUID,
        userIdB: UUID,
    ): PendingProfileLinkInvitationRecord? =
        rows
            .firstOrNull {
                it.status == ProfileLinkStatus.PENDING &&
                    it.unlinkedAt == null &&
                    (
                        (it.userId == userIdA && it.linkedUserId == userIdB) ||
                            (it.userId == userIdB && it.linkedUserId == userIdA)
                    )
            }?.toPendingRecord()

    override suspend fun findRecentUnlinkForEitherUser(
        userIdA: UUID,
        userIdB: UUID,
        since: Instant,
    ): ProfileLinkCooldownRecord? =
        rows
            .filter {
                it.status == ProfileLinkStatus.UNLINKED &&
                    it.unlinkedAt != null &&
                    !it.unlinkedAt!!.isBefore(since) &&
                    (it.userId in setOf(userIdA, userIdB) || it.linkedUserId in setOf(userIdA, userIdB))
            }.maxByOrNull { checkNotNull(it.unlinkedAt) }
            ?.let {
                ProfileLinkCooldownRecord(
                    userId = it.userId,
                    linkedUserId = it.linkedUserId,
                    unlinkedAt = checkNotNull(it.unlinkedAt),
                )
            }

    override suspend fun countLivePendingOutgoing(
        requesterUserId: UUID,
        excludingTargetUserId: UUID,
    ): Int = rows.count { it.userId == requesterUserId && it.linkedUserId != excludingTargetUserId && it.status == ProfileLinkStatus.PENDING }

    override suspend fun createInvitation(
        requesterUserId: UUID,
        targetUserId: UUID,
        maxPendingOutgoing: Int,
        linkIdFactory: () -> UUID,
    ): ProfileLinkRecord {
        val pending = rows.count { it.userId == requesterUserId && it.linkedUserId != targetUserId && it.status == ProfileLinkStatus.PENDING }
        if (pending >= maxPendingOutgoing) throw ProfileLinkException(PROFILE_LINK_PENDING_LIMIT)
        val existing = rows.firstOrNull { it.userId == requesterUserId && it.linkedUserId == targetUserId }
        val row =
            if (existing != null && existing.status in setOf(ProfileLinkStatus.DECLINED, ProfileLinkStatus.UNLINKED)) {
                existing.status = ProfileLinkStatus.PENDING
                existing.acceptedAt = null
                existing.unlinkedAt = null
                existing
            } else {
                LinkRow(
                    linkId = linkIdFactory(),
                    userId = requesterUserId,
                    linkedUserId = targetUserId,
                    status = ProfileLinkStatus.PENDING,
                    createdAt = nextInstant(),
                ).also { rows.add(it) }
            }
        return row.toRecord(ProfileLinkDirection.OUTGOING, requesterUserId)
    }

    fun seedPendingInvitation(
        requesterUserId: UUID,
        targetUserId: UUID,
    ): String =
        LinkRow(
            linkId = UUID.randomUUID(),
            userId = requesterUserId,
            linkedUserId = targetUserId,
            status = ProfileLinkStatus.PENDING,
            createdAt = nextInstant(),
        ).also { rows.add(it) }.linkId.toString()

    override suspend fun acceptInvitation(
        recipientUserId: UUID,
        linkId: UUID,
        reciprocalLinkIdFactory: () -> UUID,
    ): ProfileLinkAcceptOutcome {
        val row =
            rows.firstOrNull {
                it.linkId == linkId &&
                    it.linkedUserId == recipientUserId &&
                    it.status == ProfileLinkStatus.PENDING &&
                    it.unlinkedAt == null
            } ?: return ProfileLinkAcceptOutcome.NotFound

        if (hasActiveLink(row.userId) || hasActiveLink(row.linkedUserId)) {
            return ProfileLinkAcceptOutcome.AlreadyLinked
        }

        val acceptedAt = nextInstant()
        row.status = ProfileLinkStatus.ACTIVE
        row.acceptedAt = acceptedAt
        rows.add(
            LinkRow(
                linkId = reciprocalLinkIdFactory(),
                userId = row.linkedUserId,
                linkedUserId = row.userId,
                status = ProfileLinkStatus.ACTIVE,
                createdAt = row.createdAt,
                acceptedAt = acceptedAt,
            ),
        )
        rows
            .filter {
                it.status == ProfileLinkStatus.PENDING &&
                    it.unlinkedAt == null &&
                    (
                        it.userId in setOf(row.userId, row.linkedUserId) ||
                            it.linkedUserId in setOf(row.userId, row.linkedUserId)
                    )
            }.forEach { it.status = ProfileLinkStatus.DECLINED }

        return ProfileLinkAcceptOutcome.Accepted
    }

    override suspend fun declineInvitation(
        recipientUserId: UUID,
        linkId: UUID,
    ): Boolean {
        val row =
            rows.firstOrNull {
                it.linkId == linkId &&
                    it.linkedUserId == recipientUserId &&
                    it.status == ProfileLinkStatus.PENDING &&
                    it.unlinkedAt == null
            } ?: return false
        row.status = ProfileLinkStatus.DECLINED
        row.declinedAt = nextInstant()
        return true
    }

    override suspend fun hasRecentDeclinedInvite(
        requesterUserId: UUID,
        targetUserId: UUID,
        since: Instant,
    ): Boolean =
        rows.any {
            it.userId == requesterUserId &&
                it.linkedUserId == targetUserId &&
                it.status == ProfileLinkStatus.DECLINED &&
                it.declinedAt?.isBefore(since) == false
        }

    override suspend fun unlinkCurrent(userId: UUID): Boolean {
        val current =
            rows.firstOrNull {
                it.userId == userId &&
                    it.status == ProfileLinkStatus.ACTIVE &&
                    it.unlinkedAt == null
            } ?: return false
        val unlinkedAt = nextInstant()
        rows
            .filter {
                it.status == ProfileLinkStatus.ACTIVE &&
                    it.unlinkedAt == null &&
                    (
                        (it.userId == current.userId && it.linkedUserId == current.linkedUserId) ||
                            (it.userId == current.linkedUserId && it.linkedUserId == current.userId)
                    )
            }.forEach {
                it.status = ProfileLinkStatus.UNLINKED
                it.unlinkedAt = unlinkedAt
            }
        return true
    }

    private fun LinkRow.toRecord(
        direction: String,
        viewerUserId: UUID,
    ): ProfileLinkRecord {
        val otherUserId =
            when (direction) {
                ProfileLinkDirection.INCOMING -> userId
                else -> linkedUserId
            }
        require(viewerUserId == userId || viewerUserId == linkedUserId)
        return ProfileLinkRecord(
            linkId = linkId,
            otherUserId = otherUserId,
            otherDisplayName = null,
            otherPhotoMediaAssetId = null,
            status = status,
            direction = direction,
            createdAt = createdAt,
            acceptedAt = acceptedAt,
            unlinkedAt = unlinkedAt,
        )
    }

    private fun LinkRow.toPendingRecord(): PendingProfileLinkInvitationRecord =
        PendingProfileLinkInvitationRecord(
            linkId = linkId,
            requesterUserId = userId,
            recipientUserId = linkedUserId,
        )

    private fun nextInstant(): Instant = baseTime.plusMillis(sequence++)
}

private data class LinkRow(
    val linkId: UUID,
    val userId: UUID,
    val linkedUserId: UUID,
    var status: String,
    val createdAt: Instant,
    var acceptedAt: Instant? = null,
    var unlinkedAt: Instant? = null,
    var declinedAt: Instant? = null,
)

private class StaticUnmatchLookup(
    private val pairs: Set<Pair<UUID, UUID>>,
) : com.pynapli.server.swipe.UnmatchLookup {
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

private class StaticBlockRepository(
    private val blockedPairs: Set<Pair<UUID, UUID>>,
) : BlockRepository {
    override suspend fun block(
        blockerUserId: UUID,
        blockedUserId: UUID,
        reason: String?,
        blockIdFactory: () -> UUID,
    ): BlockRecord = throw UnsupportedOperationException("not used")

    override suspend fun unblock(
        blockerUserId: UUID,
        blockedUserId: UUID,
    ): Boolean = false

    override suspend fun listBlocks(blockerUserId: UUID): List<BlockSummaryRecord> = emptyList()

    override suspend fun isBlockedEitherWay(
        userIdA: UUID,
        userIdB: UUID,
    ): Boolean = blockedPairs.contains(userIdA to userIdB) || blockedPairs.contains(userIdB to userIdA)

    override suspend fun listBlockedRelatedUserIds(userId: UUID): Set<UUID> = emptySet()
}

private fun uuid(value: Int): UUID = UUID.fromString("00000000-0000-0000-0000-${value.toString().padStart(12, '0')}")

private class RecordingNotificationPublisher : NotificationPublisher {
    val events = mutableListOf<NotificationEventDraft>()

    override suspend fun enqueue(notification: NotificationEventDraft): NotificationOutboxRecord? {
        events += notification
        return null
    }
}

/** A reach policy for a Free requester: [beyond] are out of reach, [tied] are far but tied. */
private fun reachPolicy(
    beyond: Set<UUID>,
    tied: Set<UUID>,
): com.pynapli.server.location.DestinationReachPolicy =
    com.pynapli.server.location.DestinationReachPolicy(
        repository =
            object : com.pynapli.server.location.DestinationReachRepository {
                override suspend fun reachOf(
                    actorUserId: UUID,
                    targetUserId: UUID,
                    reachMeters: Int,
                    actorWithoutLocationIsBeyond: Boolean,
                    allowMutualLike: Boolean,
                ) = when (targetUserId) {
                    in tied -> com.pynapli.server.location.DestinationReachAnswer.TIED
                    in beyond -> com.pynapli.server.location.DestinationReachAnswer.BEYOND
                    else -> com.pynapli.server.location.DestinationReachAnswer.REACHABLE
                }

                override suspend fun beyondAmong(
                    actorUserId: UUID,
                    targetUserIds: List<UUID>,
                    reachMeters: Int,
                    actorWithoutLocationIsBeyond: Boolean,
                ): Set<UUID> = targetUserIds.filterTo(mutableSetOf()) { it in beyond }
            },
        subscriptionService =
            com.pynapli.server.subscriptions.SubscriptionService(
                com.pynapli.server.testsupport
                    .StaticSubscriptionRepository(),
            ),
    )
