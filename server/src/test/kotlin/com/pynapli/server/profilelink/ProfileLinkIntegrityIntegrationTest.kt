package com.pynapli.server.profilelink

import com.pynapli.server.account.JdbcAccountLifecycleRepository
import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.grid.insertApprovedProfilePhoto
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.grid.setProfileGender
import com.pynapli.server.metinperson.MetInPersonAccountData
import com.pynapli.server.psync.JdbcPsyncSessionRepository
import com.pynapli.server.safety.JdbcRiskRepository
import com.pynapli.server.safety.RiskPolicyService
import com.pynapli.server.safety.RiskService
import com.pynapli.server.swipe.loadSwipeMutualMatch
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.CreateProfileLinkInvitationRequestDto
import com.pynapli.shared.network.dto.TonightMemberKinds
import kotlinx.coroutines.runBlocking
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * RT-3 link integrity (docs/RED_TEAM_2026_12.md R3, R4, C1, C2, C4): accept re-checks both accounts,
 * deletion leaves no cooldown on invitees, couple status needs a partner who stands (not their privacy,
 * only their account and risk tier), a shared device is flagged once per pair, the cooldown escalates,
 * partner hopping survives throwaways deleting themselves, and a system decline never starts RT-1's
 * re-invite rule.
 */
class ProfileLinkIntegrityIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val riskService = RiskService(JdbcRiskRepository(dataSource))
    private val repository = JdbcProfileLinkRepository(dataSource)
    private val service =
        ProfileLinkService(
            repository = repository,
            riskPolicyService = RiskPolicyService(riskService),
            linkRiskSignalPublisher = riskService,
        )

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
    }

    // ---- R3: accept checks risk on both sides --------------------------------------------------------

    @Test
    fun aRestrictedAcceptorIsToldTheirOwnStateAndTheInviteStays() =
        runBlocking {
            val inviter = member(1)
            val acceptor = member(2)
            val linkId = invite(inviter, acceptor)
            quarantine(acceptor)

            val error = assertFailsWith<ProfileLinkException> { service.acceptInvitation(acceptor, linkId) }

            assertEquals("RISK_RESTRICTED", error.code)
            assertEquals("pending", linkStatus(inviter, acceptor))
        }

    @Test
    fun aRestrictedInviterGetsTheNeutralCodeAndTheInviteIsDeclined() =
        runBlocking {
            val inviter = member(3)
            val acceptor = member(4)
            val linkId = invite(inviter, acceptor)
            quarantine(inviter)

            val error = assertFailsWith<ProfileLinkException> { service.acceptInvitation(acceptor, linkId) }

            assertEquals(LINK_ACCEPT_NOT_AVAILABLE, error.code)
            assertEquals("declined", linkStatus(inviter, acceptor))
            assertFalse(repository.hasActiveLink(acceptor))
        }

    // ---- C1: a link needs a real partner account -----------------------------------------------------

    @Test
    fun acceptNeedsTheAcceptorsOwnPhotoAndGender() =
        runBlocking {
            val inviter = member(5)
            val noPhoto = member(6, photo = false)
            val noGender = member(7, gender = null)
            val first = invite(inviter, noPhoto)
            val second = invite(inviter, noGender)

            assertEquals(
                "PROFILE_LINK_PHOTO_REQUIRED",
                assertFailsWith<ProfileLinkException> { service.acceptInvitation(noPhoto, first) }.code,
            )
            assertEquals(
                "PROFILE_LINK_GENDER_REQUIRED",
                assertFailsWith<ProfileLinkException> { service.acceptInvitation(noGender, second) }.code,
            )
            assertEquals("pending", linkStatus(inviter, noPhoto), "the acceptor can add a photo and accept")
        }

    @Test
    fun anInviterWhoLostTheirPhotoGetsTheNeutralCodeAndAnInviterNeedsTheirOwn() =
        runBlocking {
            val inviter = member(8)
            val acceptor = member(9)
            val linkId = invite(inviter, acceptor)
            exec("UPDATE media_assets SET deleted_at = now() WHERE owner_user_id = ?", inviter)

            val error = assertFailsWith<ProfileLinkException> { service.acceptInvitation(acceptor, linkId) }
            assertEquals(LINK_ACCEPT_NOT_AVAILABLE, error.code)
            assertEquals("declined", linkStatus(inviter, acceptor))

            // At invite time the requester's own missing photo is told plainly.
            val other = member(10)
            val inviteError =
                assertFailsWith<ProfileLinkException> {
                    service.createInvitation(inviter, CreateProfileLinkInvitationRequestDto(targetUserId = other.toString()))
                }
            assertEquals("PROFILE_LINK_PHOTO_REQUIRED", inviteError.code)
        }

    @Test
    fun coupleStatusSurvivesThePartnersPrivacyButNotTheirQuarantine() =
        runBlocking {
            val viewer = member(11)
            val partner = member(12)
            service.acceptInvitation(partner, invite(viewer, partner))
            val psync = JdbcPsyncSessionRepository(dataSource)

            assertEquals(setOf(TonightMemberKinds.COUPLE), ownKinds(viewer))
            assertTrue(psync.partnerStands(partner))

            // The partner's privacy toward other people never changes what the member IS.
            for (visibility in listOf("hidden", "paused")) {
                exec("UPDATE profiles SET visibility_status = '$visibility' WHERE user_id = ?", partner)
                assertEquals(setOf(TonightMemberKinds.COUPLE), ownKinds(viewer), "a $visibility partner keeps the couple")
                assertTrue(psync.partnerStands(partner), "and Psync start ($visibility)")
            }
            exec("UPDATE profiles SET visibility_status = 'visible' WHERE user_id = ?", partner)
            exec("UPDATE discovery_settings SET incognito = true WHERE user_id = ?", partner)
            assertEquals(setOf(TonightMemberKinds.COUPLE), ownKinds(viewer), "an incognito partner keeps the couple")
            assertTrue(psync.partnerStands(partner), "and Psync start (incognito)")

            // The fake-partner defence: a quarantined partner makes no couple.
            quarantine(partner)
            assertEquals(setOf(TonightMemberKinds.SINGLE_WOMAN), ownKinds(viewer), "a quarantined partner makes no couple")
            assertFalse(psync.partnerStands(partner), "nor a Psync couple")
        }

    // ---- RT-3 review: a system decline doesn't start RT-1's re-invite rule -----------------------------

    @Test
    fun aSystemDeclineLetsTheInviterInviteAgainButTheTargetsOwnDeclineStillBinds() =
        runBlocking {
            val inviter = member(40)
            val acceptor = member(41)
            val linkId = invite(inviter, acceptor)
            exec("UPDATE media_assets SET deleted_at = now() WHERE owner_user_id = ?", inviter)

            val refused = assertFailsWith<ProfileLinkException> { service.acceptInvitation(acceptor, linkId) }
            assertEquals(LINK_ACCEPT_NOT_AVAILABLE, refused.code)
            assertEquals("declined", linkStatus(inviter, acceptor))

            // The inviter re-adds the photo and invites again at once.
            exec("UPDATE media_assets SET deleted_at = NULL WHERE owner_user_id = ?", inviter)
            val again = invite(inviter, acceptor)
            assertEquals("pending", linkStatus(inviter, acceptor))

            // The target's own decline still starts the 7-day rule.
            service.declineInvitation(acceptor, again)
            val blocked =
                assertFailsWith<ProfileLinkException> {
                    service.createInvitation(inviter, CreateProfileLinkInvitationRequestDto(targetUserId = acceptor.toString()))
                }
            assertEquals(LINK_INVITE_NOT_AVAILABLE, blocked.code)
        }

    // ---- R4: delete-account griefing -----------------------------------------------------------------

    @Test
    fun deletionDeclinesPendingInvitesAndLeavesNoCooldownOnInvitees() =
        runBlocking {
            val throwaway = member(13)
            val invitee = member(14)
            val realPartner = member(15)
            invite(throwaway, invitee)

            assertNotNull(
                JdbcAccountLifecycleRepository(
                    dataSource,
                    ContactBlockTokens.localDevelopment(),
                    metInPersonAccountData = MetInPersonAccountData.localDevelopment(),
                ).deleteAccount(throwaway),
            )

            assertEquals("declined", linkStatus(throwaway, invitee))
            assertEquals(0, count("SELECT count(*) FROM profile_link_unlinks WHERE user_id = ?", invitee))
            // The invitee links a real partner at once.
            service.acceptInvitation(realPartner, invite(invitee, realPartner))
            assertTrue(repository.hasActiveLink(invitee))
        }

    // ---- C2: device overlap at activation ------------------------------------------------------------

    @Test
    fun aSharedDeviceFlagsTheLinkAndRaisesTheSignalWithoutBlocking() =
        runBlocking {
            val inviter = member(16)
            val acceptor = member(17)
            exec("INSERT INTO account_device_links (device_hash, user_id) VALUES ('rt3-hash', ?)", inviter)
            exec("INSERT INTO account_device_links (device_hash, user_id) VALUES ('rt3-hash', ?)", acceptor)

            service.acceptInvitation(acceptor, invite(inviter, acceptor))

            assertTrue(repository.hasActiveLink(acceptor), "never blocks the link")
            assertEquals(
                2,
                count(
                    "SELECT count(*) FROM user_profile_links WHERE device_overlap AND status = 'active' AND (user_id = ? OR linked_user_id = ?)",
                    inviter,
                    inviter,
                ),
            )
            for (user in listOf(inviter, acceptor)) {
                assertEquals(
                    1,
                    count(
                        "SELECT count(*) FROM account_risk_events WHERE user_id = ? AND reason = '${RiskService.REASON_LINK_DEVICE_OVERLAP}'",
                        user,
                    ),
                )
            }
        }

    @Test
    fun noSharedDeviceNoFlag() =
        runBlocking {
            val inviter = member(18)
            val acceptor = member(19)
            service.acceptInvitation(acceptor, invite(inviter, acceptor))

            assertEquals(0, count("SELECT count(*) FROM user_profile_links WHERE device_overlap AND user_id = ?", inviter))
            assertEquals(0, count("SELECT count(*) FROM account_risk_events WHERE user_id = ? AND source = 'partner_link'", inviter))
        }

    @Test
    fun relinkingTheSameDeviceSharingPairRaisesTheSignalOnce() =
        runBlocking {
            val a = member(38)
            val b = member(39)
            exec("INSERT INTO account_device_links (device_hash, user_id) VALUES ('rt3-hash-relink', ?)", a)
            exec("INSERT INTO account_device_links (device_hash, user_id) VALUES ('rt3-hash-relink', ?)", b)

            service.acceptInvitation(b, invite(a, b))
            service.unlinkCurrent(a)
            // Step past the 7-day cooldown without waiting.
            exec("UPDATE profile_link_unlinks SET unlinked_at = unlinked_at - interval '8 days' WHERE user_id IN (?, ?)", a, b)
            service.acceptInvitation(b, invite(a, b))

            assertTrue(repository.hasActiveLink(a))
            assertEquals(
                2,
                count(
                    "SELECT count(*) FROM user_profile_links WHERE device_overlap AND status = 'active' AND (user_id = ? OR linked_user_id = ?)",
                    a,
                    a,
                ),
                "the relinked rows are still flagged",
            )
            for (user in listOf(a, b)) {
                assertEquals(
                    1,
                    count(
                        "SELECT count(*) FROM account_risk_events WHERE user_id = ? AND reason = '${RiskService.REASON_LINK_DEVICE_OVERLAP}'",
                        user,
                    ),
                    "once per pair, ever",
                )
            }
        }

    // ---- C4: escalating cooldown and partner hopping --------------------------------------------------

    @Test
    fun theCooldownEscalatesSevenFourteenThirty() =
        runBlocking {
            val hopper = member(20)
            val target = member(21)
            val ex = member(22)

            fun canInvite(): Boolean =
                runBlocking {
                    runCatching {
                        service.createInvitation(hopper, CreateProfileLinkInvitationRequestDto(targetUserId = target.toString()))
                    }.fold(
                        onSuccess = {
                            exec("DELETE FROM user_profile_links WHERE user_id = ? AND linked_user_id = ?", hopper, target)
                            true
                        },
                        onFailure = { error ->
                            assertEquals("PROFILE_LINK_COOLDOWN", (error as ProfileLinkException).code)
                            false
                        },
                    )
                }

            fun unlinkedDaysAgo(days: Int) =
                exec(
                    "INSERT INTO profile_link_unlinks (user_id, linked_user_id, unlinked_at) VALUES (?, ?, now() - make_interval(days => $days))",
                    hopper,
                    ex,
                )

            unlinkedDaysAgo(6)
            assertFalse(canInvite(), "1st unlink: 7 days")
            exec("DELETE FROM profile_link_unlinks WHERE user_id = ?", hopper)
            unlinkedDaysAgo(8)
            assertTrue(canInvite(), "1st unlink, 8 days on")

            unlinkedDaysAgo(40)
            assertFalse(canInvite(), "2nd unlink in 90 days: 14 days")
            exec("DELETE FROM profile_link_unlinks WHERE user_id = ?", hopper)
            unlinkedDaysAgo(40)
            unlinkedDaysAgo(15)
            assertTrue(canInvite(), "2nd unlink, 15 days on")

            unlinkedDaysAgo(60)
            assertFalse(canInvite(), "3rd unlink in 90 days: 30 days")
            exec("DELETE FROM profile_link_unlinks WHERE user_id = ?", hopper)
            unlinkedDaysAgo(60)
            unlinkedDaysAgo(40)
            unlinkedDaysAgo(31)
            assertTrue(canInvite(), "3rd unlink, 31 days on")

            // An unlink older than 90 days no longer counts toward the step.
            exec("DELETE FROM profile_link_unlinks WHERE user_id = ?", hopper)
            unlinkedDaysAgo(120)
            unlinkedDaysAgo(100)
            unlinkedDaysAgo(8)
            assertTrue(canInvite(), "only one unlink inside 90 days: 7 days")
        }

    @Test
    fun aRealUnlinkIsLoggedAndCountsForBoth() =
        runBlocking {
            val a = member(23)
            val b = member(24)
            service.acceptInvitation(b, invite(a, b))
            service.unlinkCurrent(a)

            assertEquals(1, count("SELECT count(*) FROM profile_link_unlinks WHERE user_id = ?", a))
            assertEquals(1, count("SELECT count(*) FROM profile_link_unlinks WHERE user_id = ?", b))
            val other = member(25)
            val error =
                assertFailsWith<ProfileLinkException> {
                    service.createInvitation(a, CreateProfileLinkInvitationRequestDto(targetUserId = other.toString()))
                }
            assertEquals("PROFILE_LINK_COOLDOWN", error.code)
        }

    @Test
    fun anExPartnerDeletingThemselvesDoesNotResetTheCooldown() =
        runBlocking {
            val a = member(30)
            val throwaway = member(31)
            service.acceptInvitation(throwaway, invite(a, throwaway))
            service.unlinkCurrent(a)

            JdbcAccountLifecycleRepository(
                dataSource,
                ContactBlockTokens.localDevelopment(),
                metInPersonAccountData = MetInPersonAccountData.localDevelopment(),
            ).deleteAccount(throwaway)

            assertEquals(1, count("SELECT count(*) FROM profile_link_unlinks WHERE user_id = ? AND linked_user_id IS NULL", a))
            assertEquals(0, count("SELECT count(*) FROM profile_link_unlinks WHERE user_id = ?", throwaway))
            val other = member(32)
            val error =
                assertFailsWith<ProfileLinkException> {
                    service.createInvitation(a, CreateProfileLinkInvitationRequestDto(targetUserId = other.toString()))
                }
            assertEquals("PROFILE_LINK_COOLDOWN", error.code)
        }

    @Test
    fun aThirdDistinctPartnerIn90DaysRaisesPartnerHopping() =
        runBlocking {
            val hopper = member(26)
            val earlier1 = member(27)
            val earlier2 = member(28)
            val third = member(29)
            // Two earlier links that ended inside 90 days, past the cooldown (14 days after the second).
            exec(
                "INSERT INTO profile_link_unlinks (user_id, linked_user_id, unlinked_at) VALUES (?, ?, now() - interval '60 days')",
                hopper,
                earlier1,
            )
            exec(
                "INSERT INTO profile_link_unlinks (user_id, linked_user_id, unlinked_at) VALUES (?, ?, now() - interval '30 days')",
                hopper,
                earlier2,
            )

            service.acceptInvitation(third, invite(hopper, third))

            val reason = RiskService.REASON_PARTNER_HOPPING
            assertEquals(1, count("SELECT count(*) FROM account_risk_events WHERE user_id = ? AND reason = '$reason'", hopper))
            assertEquals(0, count("SELECT count(*) FROM account_risk_events WHERE user_id = ? AND reason = '$reason'", third))
        }

    @Test
    fun throwawaysThatDeleteThemselvesStillCountTowardPartnerHoppingAndItIsRaisedOnce() =
        runBlocking {
            val hopper = member(33)
            val lifecycle =
                JdbcAccountLifecycleRepository(
                    dataSource,
                    ContactBlockTokens.localDevelopment(),
                    metInPersonAccountData = MetInPersonAccountData.localDevelopment(),
                )
            val reason = RiskService.REASON_PARTNER_HOPPING
            // Each step moves every unlink back just past the cooldown it set (7, 14, 30 days), so all
            // three stay inside 90 days (54, 46 and 31 days ago at the end).
            for ((n, stepDays) in listOf(34 to 8, 35 to 15, 36 to 31)) {
                val throwaway = member(n)
                service.acceptInvitation(throwaway, invite(hopper, throwaway))
                service.unlinkCurrent(hopper)
                assertNotNull(lifecycle.deleteAccount(throwaway))
                exec(
                    "UPDATE profile_link_unlinks SET unlinked_at = unlinked_at - make_interval(days => $stepDays) WHERE user_id = ?",
                    hopper,
                )
            }

            assertEquals(0, count("SELECT count(*) FROM profile_link_history WHERE user_id = ? OR linked_user_id = ?", hopper, hopper))
            assertEquals(
                3,
                repository.distinctPartnersActivatedSince(
                    hopper,
                    java.time.Instant
                        .now()
                        .minus(java.time.Duration.ofDays(90)),
                ),
            )
            assertEquals(
                1,
                count("SELECT count(*) FROM account_risk_events WHERE user_id = ? AND reason = '$reason'", hopper),
                "raised at the third throwaway, whose two predecessors had already deleted themselves",
            )

            // A fourth partner inside the same 90 days doesn't raise it again.
            val fourth = member(37)
            service.acceptInvitation(fourth, invite(hopper, fourth))
            assertEquals(1, count("SELECT count(*) FROM account_risk_events WHERE user_id = ? AND reason = '$reason'", hopper))
        }

    // ---- fixtures ------------------------------------------------------------------------------------

    private fun member(
        n: Int,
        photo: Boolean = true,
        gender: String? = "woman",
    ): UUID {
        val id = UUID.fromString("00000000-0000-0000-0000-0000000${(30_000 + n).toString().padStart(5, '0')}")
        dataSource.insertDiscoverableUser(id, "Member $n", age = 30 + n % 10, longitude = -122.08 + n * 0.0001, latitude = 37.42)
        if (photo) dataSource.insertApprovedProfilePhoto(id)
        if (gender != null) dataSource.setProfileGender(id, gender)
        return id
    }

    private suspend fun invite(
        inviter: UUID,
        target: UUID,
    ): String =
        service
            .createInvitation(inviter, CreateProfileLinkInvitationRequestDto(targetUserId = target.toString()))
            .outgoingInvites
            .first { it.otherUserId == target.toString() }
            .linkId

    private fun quarantine(userId: UUID) =
        exec(
            "INSERT INTO account_risk_states (user_id, score, tier) VALUES (?, 75, 'quarantine') " +
                "ON CONFLICT (user_id) DO UPDATE SET tier = 'quarantine', score = 75",
            userId,
        )

    private fun ownKinds(userId: UUID): Set<String> = dataSource.connection.use { connection -> connection.loadSwipeMutualMatch(userId, showEveryone = false).viewerKinds }

    private fun linkStatus(
        requester: UUID,
        target: UUID,
    ): String =
        dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT status FROM user_profile_links WHERE user_id = ? AND linked_user_id = ?").use { statement ->
                statement.setObject(1, requester)
                statement.setObject(2, target)
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getString(1)
                }
            }
        }

    private fun exec(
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

    private fun count(
        sql: String,
        vararg args: Any,
    ): Int =
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                args.forEachIndexed { index, arg -> statement.setObject(index + 1, arg) }
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }
        }
}
