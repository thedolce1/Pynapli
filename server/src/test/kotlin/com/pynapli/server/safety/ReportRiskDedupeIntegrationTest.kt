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
            val reporter = user("reporter@example.com")
            val target = user("target@example.com")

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
            val reporter = user("cycler@example.com")
            val target = user("victim@example.com")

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
            val reporters = (1..5).map { user("r$it@example.com") }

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
    fun twoQualifiedReportersOnDistinctDevicesCanStillQuarantine() =
        runBlocking {
            val target = user("rival@example.com")
            val first = qualifiedUser("q1@example.com", deviceId = "phone-one")
            val second = qualifiedUser("q2@example.com", deviceId = "phone-two")

            listOf(
                ReportCategory.NON_CONSENSUAL_CONTENT,
                ReportCategory.PRIVATE_INFO_DOXXING,
                ReportCategory.HARASSMENT_OR_THREATS,
            ).forEach { report(first, target, it) }
            assertEquals(69, risk.getState(target)!!.score, "one reporter stops short of quarantine")

            report(second, target, ReportCategory.IMPERSONATION)
            assertEquals("quarantine", risk.getState(target)!!.tier)
        }

    @Test
    fun twoQualifiedReportersOnTheSameDeviceCountOnce() =
        runBlocking {
            val target = user("couple@example.com")
            val first = qualifiedUser("same1@example.com", deviceId = "shared-phone")
            val second = qualifiedUser("same2@example.com", deviceId = "shared-phone")

            listOf(
                ReportCategory.NON_CONSENSUAL_CONTENT,
                ReportCategory.PRIVATE_INFO_DOXXING,
                ReportCategory.HARASSMENT_OR_THREATS,
            ).forEach { report(first, target, it) }
            report(second, target, ReportCategory.IMPERSONATION)

            val state = risk.getState(target)!!
            assertEquals(69, state.score, "one phone is one reporter")
            assertTrue(state.tier !in setOf("quarantine", "terminate"))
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
