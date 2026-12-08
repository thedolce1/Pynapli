package com.pynapli.server.safety

import com.pynapli.server.auth.AuthService
import com.pynapli.server.auth.JdbcAuthRepository
import com.pynapli.server.auth.security.PasswordHasher
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.testsupport.signUpVerified
import com.pynapli.shared.network.dto.CreateReportRequestDto
import com.pynapli.shared.network.dto.ReportCategory
import com.pynapli.shared.network.dto.ReportTargetType
import kotlinx.coroutines.runBlocking
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * AUDIT-15: reports alone must not let one account (or a handful) push someone into quarantine or
 * termination. A reporter counts once per reason per window; quarantine needs two distinct reporters;
 * terminate needs a human moderator.
 */
class ReportRiskDedupeIntegrationTest {
    private val dataSource = PynapliTestDatabase.dataSource
    private val auth = AuthService(JdbcAuthRepository(dataSource), passwordHasher = PasswordHasher(iterations = 1_000))
    private val risk = RiskService(JdbcRiskRepository(dataSource))
    private val reports = ReportService(repository = JdbcReportRepository(dataSource), riskSignalPublisher = risk)

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
    }

    private suspend fun user(
        email: String,
        deviceId: String? = null,
    ) = UUID.fromString(
        auth.signUpVerified(email, "report-password-1", deviceId = deviceId, platform = "android", appVersion = "1.0").user.userId,
    )

    /** RT-4 (R8): a reporter whose reports count: at least 7 days old and photo-verified. */
    private fun qualify(userId: UUID) {
        dataSource.connection.use { connection ->
            connection.prepareStatement("UPDATE users SET created_at = now() - interval '8 days' WHERE id = ?").use {
                it.setObject(1, userId)
                it.executeUpdate()
            }
            connection.prepareStatement("UPDATE profiles SET face_photo_verified_at = now() WHERE user_id = ?").use {
                it.setObject(1, userId)
                it.executeUpdate()
            }
        }
    }

    private suspend fun qualifiedUser(
        email: String,
        deviceId: String? = null,
    ): UUID = user(email, deviceId).also { qualify(it) }

    /** RT-4 review: the reported person matched the reporter (contact they took part in). */
    private fun contact(
        reporter: UUID,
        target: UUID,
    ) {
        dataSource.connection.use { connection ->
            connection.prepareStatement("INSERT INTO matches (id, user_a, user_b) VALUES (?, ?, ?)").use {
                val (a, b) = if (reporter.toString() < target.toString()) reporter to target else target to reporter
                it.setObject(1, UUID.randomUUID())
                it.setObject(2, a)
                it.setObject(3, b)
                it.executeUpdate()
            }
        }
    }

    private fun execute(
        sql: String,
        vararg args: Any?,
    ) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                args.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                statement.executeUpdate()
            }
        }
    }

    private suspend fun report(
        reporter: UUID,
        target: UUID,
        category: String,
    ) = reports.submitReport(
        reporter,
        CreateReportRequestDto(reportedUserId = target.toString(), targetType = ReportTargetType.PROFILE, category = category),
    )

    private fun count(
        sql: String,
        vararg args: Any?,
    ): Int =
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                args.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }
        }

    @Test
    fun oneReporterFilingTheSameReasonThreeTimesCountsOnceButEveryReportIsKept() =
        runBlocking {
            val target = user("target@example.com")
            // RT-4: only a qualified reporter's report adds points (contact with the target), underage included.
            val reporter = user("reporter@example.com").also { contact(it, target) }

            repeat(3) {
                val accepted = report(reporter, target, ReportCategory.UNDERAGE_USER)
                assertEquals("open", accepted.status)
            }

            val state = risk.getState(target)!!
            assertEquals(35, state.score)
            assertEquals("watch", state.tier)
            assertEquals(3, count("SELECT count(*) FROM safety_reports WHERE reported_user_id = ?", target), "moderators still see every report")
        }

    @Test
    fun oneReporterCyclingThroughCategoriesCannotQuarantineOrTerminate() =
        runBlocking {
            val target = user("victim@example.com")
            val reporter = user("cycler@example.com").also { contact(it, target) }

            listOf(
                ReportCategory.UNDERAGE_USER,
                ReportCategory.NON_CONSENSUAL_CONTENT,
                ReportCategory.PRIVATE_INFO_DOXXING,
                ReportCategory.HARASSMENT_OR_THREATS,
                ReportCategory.IMPERSONATION,
            ).forEach { report(reporter, target, it) }

            val state = risk.getState(target)!!
            assertTrue(state.score < 70, "a single reporter stopped short of quarantine, got ${state.score}")
            assertTrue(state.tier !in setOf("quarantine", "terminate"), "tier was ${state.tier}")
        }

    @Test
    fun twoDistinctReportersCanQuarantineButReportsAloneNeverTerminate() =
        runBlocking {
            val target = user("reported@example.com")
            // Qualified (contact with the target) and on distinct phones (RT-4: reporters that share a device
            // count as one).
            val reporters = (1..5).map { user("r$it@example.com", deviceId = "phone-r$it").also { r -> contact(r, target) } }

            report(reporters[0], target, ReportCategory.UNDERAGE_USER)
            report(reporters[0], target, ReportCategory.NON_CONSENSUAL_CONTENT)
            assertTrue(risk.getState(target)!!.score < 70)

            report(reporters[1], target, ReportCategory.UNDERAGE_USER)
            assertEquals("quarantine", risk.getState(target)!!.tier, "two distinct reporters may quarantine")

            reporters.forEach { reporter ->
                listOf(ReportCategory.UNDERAGE_USER, ReportCategory.PRIVATE_INFO_DOXXING, ReportCategory.HARASSMENT_OR_THREATS)
                    .forEach { report(reporter, target, it) }
            }
            val state = risk.getState(target)!!
            assertEquals("quarantine", state.tier, "terminate needs a moderator decision")
            assertTrue(state.score < 90)
        }

    @Test
    fun aRepeatReportCountsAgainOnceTheWindowHasPassed() =
        runBlocking {
            val reporter = qualifiedUser("patient@example.com")
            val target = user("subject@example.com")
            report(reporter, target, ReportCategory.SPAM_OR_FAKE_PROFILE)
            dataSource.connection.use { connection ->
                connection
                    .prepareStatement("UPDATE account_risk_events SET created_at = now() - interval '31 days' WHERE user_id = ?")
                    .use {
                        it.setObject(1, target)
                        it.executeUpdate()
                    }
            }

            report(reporter, target, ReportCategory.SPAM_OR_FAKE_PROFILE)

            assertEquals(30, risk.getState(target)!!.score)
        }

    @Test
    fun twoFreshUnverifiedReportersWithNoContactCannotQuarantine() =
        runBlocking {
            // RT-4 (R8): report brigading. Throwaways' reports reach the moderation queue but add no points.
            val target = user("woman@example.com")
            val throwaways = listOf(user("t1@example.com"), user("t2@example.com"))
            throwaways.forEach { reporter ->
                listOf(
                    ReportCategory.NON_CONSENSUAL_CONTENT,
                    ReportCategory.PRIVATE_INFO_DOXXING,
                    ReportCategory.HARASSMENT_OR_THREATS,
                    ReportCategory.IMPERSONATION,
                    ReportCategory.SPAM_OR_FAKE_PROFILE,
                ).forEach { report(reporter, target, it) }
            }

            val state = risk.getState(target)
            assertTrue(state == null || state.score == 0, "unqualified reports add no points, got ${state?.score}")
            assertEquals(10, count("SELECT count(*) FROM safety_reports WHERE reported_user_id = ?", target), "moderators still see every report")
            assertEquals(
                10,
                count(
                    "SELECT count(*) FROM account_risk_events WHERE user_id = ? AND source = 'report' AND metadata ->> 'countsTowardRisk' = 'false'",
                    target,
                ),
                "every report is in the ledger at zero weight",
            )
        }

    @Test
    fun qualifiedReportersOnDistinctDevicesCanStillQuarantine() =
        runBlocking {
            val target = user("rival@example.com")
            val reporters = (1..3).map { user("q$it@example.com", deviceId = "phone-q$it").also { r -> contact(r, target) } }

            listOf(
                ReportCategory.NON_CONSENSUAL_CONTENT,
                ReportCategory.PRIVATE_INFO_DOXXING,
                ReportCategory.HARASSMENT_OR_THREATS,
            ).forEach { report(reporters[0], target, it) }
            // RT-4 review: one reporter's points stop at their largest single report, not the sum.
            assertEquals(30, risk.getState(target)!!.score, "one reporter can't stack categories")

            report(reporters[1], target, ReportCategory.NON_CONSENSUAL_CONTENT)
            assertEquals(60, risk.getState(target)!!.score)
            report(reporters[2], target, ReportCategory.NON_CONSENSUAL_CONTENT)
            assertEquals("quarantine", risk.getState(target)!!.tier)
        }

    @Test
    fun qualifiedReportersOnTheSameDeviceCountOnce() =
        runBlocking {
            val target = user("couple@example.com")
            val reporters = (1..3).map { user("same$it@example.com", deviceId = "shared-phone").also { r -> contact(r, target) } }

            reporters.forEach { report(it, target, ReportCategory.NON_CONSENSUAL_CONTENT) }

            val state = risk.getState(target)!!
            assertEquals(69, state.score, "one phone is one reporter")
            assertTrue(state.tier !in setOf("quarantine", "terminate"))
        }

    @Test
    fun linkedPartnersCountAsOneReporter() =
        runBlocking {
            // RT-4 review: a "couple" one person may run is one reporter, even on two phones.
            val target = user("linked-target@example.com")
            val first = user("lp1@example.com", deviceId = "phone-lp1").also { contact(it, target) }
            val second = user("lp2@example.com", deviceId = "phone-lp2").also { contact(it, target) }
            execute(
                "INSERT INTO user_profile_links (id, user_id, linked_user_id, status, accepted_at) VALUES (?, ?, ?, 'active', now())",
                UUID.randomUUID(),
                first,
                second,
            )

            report(first, target, ReportCategory.UNDERAGE_USER)
            report(second, target, ReportCategory.UNDERAGE_USER)

            assertEquals(69, risk.getState(target)!!.score)
        }

    @Test
    fun tenureOnlyReportersCountOnceTowardQuarantine() =
        runBlocking {
            // RT-4 review: aged, verified accounts with no contact are one reporter at most; quarantine
            // also needs someone the reported person was in contact with.
            val target = user("tenure-target@example.com")
            val aged = (1..3).map { qualifiedUser("aged$it@example.com", deviceId = "phone-aged$it") }
            aged.forEach { report(it, target, ReportCategory.NON_CONSENSUAL_CONTENT) }
            assertEquals(69, risk.getState(target)!!.score, "three tenure-only reporters stop short of quarantine")
            assertEquals(
                3,
                count(
                    "SELECT count(*) FROM account_risk_events WHERE user_id = ? AND metadata ->> 'qualifiedBy' = 'tenure' AND metadata ->> 'tenureOnly' = 'true'",
                    target,
                ),
            )

            val contacted = user("contacted@example.com", deviceId = "phone-contacted").also { contact(it, target) }
            report(contacted, target, ReportCategory.NON_CONSENSUAL_CONTENT)
            assertEquals("quarantine", risk.getState(target)!!.tier)
        }

    @Test
    fun aQuarantinedAccountDoesNotQualifyThroughTenure() =
        runBlocking {
            val target = user("t-of-quarantined@example.com")
            val reporter = qualifiedUser("quarantined@example.com")
            execute(
                "INSERT INTO account_risk_states (user_id, score, tier) VALUES (?, 75, 'quarantine') " +
                    "ON CONFLICT (user_id) DO UPDATE SET score = 75, tier = 'quarantine'",
                reporter,
            )

            report(reporter, target, ReportCategory.SPAM_OR_FAKE_PROFILE)

            val state = risk.getState(target)
            assertTrue(state == null || state.score == 0, "got ${state?.score}")
        }

    @Test
    fun onlyMessagesTheReporterCouldReadQualifyThem() =
        runBlocking {
            // RT-4 review: a pending invitee, or a joiner for messages from before they joined, never
            // qualifies on the reported person's messages.
            val target = user("w@example.com")
            val man = user("m@example.com")
            val invitee = user("invitee@example.com")
            val conversationId = UUID.randomUUID()
            execute(
                "INSERT INTO conversations (id, kind, origin, created_by_user_id) VALUES (?, 'direct', 'grid', ?)",
                conversationId,
                man,
            )
            execute("INSERT INTO conversation_participants (conversation_id, user_id) VALUES (?, ?)", conversationId, man)
            execute("INSERT INTO conversation_participants (conversation_id, user_id) VALUES (?, ?)", conversationId, target)
            execute(
                "INSERT INTO messages (id, conversation_id, sender_user_id, body, created_at) " +
                    "VALUES (?, ?, ?, 'hello', now() - interval '1 hour')",
                UUID.randomUUID(),
                conversationId,
                target,
            )
            execute(
                "INSERT INTO conversation_participants (conversation_id, user_id, invitation_status, invited_at, joined_at) " +
                    "VALUES (?, ?, 'invited', now(), now())",
                conversationId,
                invitee,
            )

            report(invitee, target, ReportCategory.SPAM_OR_FAKE_PROFILE)
            assertTrue(risk.getState(target).let { it == null || it.score == 0 }, "a pending invitee doesn't qualify")

            // Joined now: the earlier message was never theirs to read.
            execute(
                "UPDATE conversation_participants SET invitation_status = 'active', joined_at = now() " +
                    "WHERE conversation_id = ? AND user_id = ?",
                conversationId,
                invitee,
            )
            report(invitee, target, ReportCategory.IMPERSONATION)
            assertTrue(risk.getState(target).let { it == null || it.score == 0 }, "history before joining doesn't qualify")

            // A message from the reported person after they joined does.
            execute(
                "INSERT INTO messages (id, conversation_id, sender_user_id, body) VALUES (?, ?, ?, 'hi again')",
                UUID.randomUUID(),
                conversationId,
                target,
            )
            report(invitee, target, ReportCategory.HARASSMENT_OR_THREATS)
            assertEquals(20, risk.getState(target)!!.score)
        }

    @Test
    fun adminReportLanesRankOnlyQualifiedSevereReportsFirst() =
        runBlocking {
            // RT-4 review: an unqualified "severe" report sorts by age with the rest; each lane is reachable.
            val target = user("lanes@example.com")
            val stranger = user("stranger@example.com")
            val contacted = user("contact-lane@example.com").also { contact(it, target) }
            val minorReporter = user("minor-lane@example.com")
            val admin =
                com.pynapli.server.moderation
                    .JdbcAdminReportRepository(dataSource)

            report(stranger, target, ReportCategory.HARASSMENT_OR_THREATS) // unqualified: normal lane
            report(contacted, target, ReportCategory.SPAM_OR_FAKE_PROFILE) // normal lane
            report(contacted, target, ReportCategory.NON_CONSENSUAL_CONTENT) // qualified severe
            report(minorReporter, target, ReportCategory.UNDERAGE_USER) // unqualified underage: normal lane, like any category

            val all = admin.listReports(status = "open", limit = 10, actorId = "moderator-1", reason = "queue review")
            assertEquals(
                listOf(
                    ReportCategory.NON_CONSENSUAL_CONTENT,
                    ReportCategory.HARASSMENT_OR_THREATS,
                    ReportCategory.SPAM_OR_FAKE_PROFILE,
                    ReportCategory.UNDERAGE_USER,
                ),
                all.map { it.category },
            )
            val severe = admin.listReports(status = "open", limit = 10, actorId = "moderator-1", reason = "queue review", lane = "severe")
            assertEquals(listOf(ReportCategory.NON_CONSENSUAL_CONTENT), severe.map { it.category })
            val normal = admin.listReports(status = "open", limit = 10, actorId = "moderator-1", reason = "queue review", lane = "normal")
            assertEquals(
                listOf(ReportCategory.HARASSMENT_OR_THREATS, ReportCategory.SPAM_OR_FAKE_PROFILE, ReportCategory.UNDERAGE_USER),
                normal.map { it.category },
            )
        }

    @Test
    fun aSevereSystemReportIsInTheSevereLane() =
        runBlocking {
            // RT-4 review: a machine report (e.g. a severe media-scan flag) has no qualified reporter
            // behind it and still ranks severe.
            val target = user("scanned@example.com")
            JdbcReportRepository(dataSource).createSystemReport(
                reportedUserId = target,
                targetType = ReportTargetType.MEDIA,
                targetId = UUID.randomUUID().toString(),
                category = ReportCategory.HARASSMENT_OR_THREATS,
                note = "Automated media moderation flagged severe content.",
            )
            report(user("stranger-scan@example.com"), target, ReportCategory.SPAM_OR_FAKE_PROFILE)
            val admin =
                com.pynapli.server.moderation
                    .JdbcAdminReportRepository(dataSource)

            val severe = admin.listReports(status = "open", limit = 10, actorId = "moderator-1", reason = "queue review", lane = "severe")
            assertEquals(listOf(ReportCategory.HARASSMENT_OR_THREATS), severe.map { it.category })
            assertEquals(listOf("system"), severe.map { it.source })
            val normal = admin.listReports(status = "open", limit = 10, actorId = "moderator-1", reason = "queue review", lane = "normal")
            assertEquals(listOf(ReportCategory.SPAM_OR_FAKE_PROFILE), normal.map { it.category })
        }

    @Test
    fun priorContactFromTheReportedPersonQualifiesAFreshReporter() =
        runBlocking {
            val target = user("matched@example.com")
            val reporter = user("fresh@example.com")
            dataSource.connection.use { connection ->
                connection.prepareStatement("INSERT INTO matches (id, user_a, user_b) VALUES (?, ?, ?)").use {
                    val (a, b) = if (reporter.toString() < target.toString()) reporter to target else target to reporter
                    it.setObject(1, UUID.randomUUID())
                    it.setObject(2, a)
                    it.setObject(3, b)
                    it.executeUpdate()
                }
            }

            report(reporter, target, ReportCategory.SPAM_OR_FAKE_PROFILE)

            assertEquals(15, risk.getState(target)!!.score)
        }

    @Test
    fun otherRiskSignalsStillReachTerminateOnTheirOwn() =
        runBlocking {
            val target = user("flagged@example.com")
            risk.recordSevereMediaModerationFlag(UUID.randomUUID(), target, UUID.randomUUID(), "public", "csam_suspected", "underage_user")
            risk.recordImpossibleTravel(target, distanceKm = 5_000.0, elapsedSeconds = 600, speedKmh = 30_000.0)

            assertEquals("terminate", risk.getState(target)!!.tier)
        }
}
