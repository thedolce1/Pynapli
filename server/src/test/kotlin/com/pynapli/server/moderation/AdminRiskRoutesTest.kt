package com.pynapli.server.moderation

import com.pynapli.server.admin.ADMIN_MFA_HEADER
import com.pynapli.server.admin.AdminTotp
import com.pynapli.server.config.ServerConfig
import com.pynapli.server.plugins.configureSerialization
import com.pynapli.server.plugins.configureStatusPages
import com.pynapli.server.testsupport.InMemoryAdminMfaAttemptStore
import com.pynapli.server.testsupport.testAdminMfaGuard
import com.pynapli.server.testsupport.testServerConfig
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AdminRiskRoutesTest {
    @Test
    fun riskStatesRequireAdminToken() =
        testApplication {
            application {
                configureSerialization()
                configureStatusPages()
                configureAdminRiskRoutes(testConfig(), AdminRiskService(RouteAdminRiskRepository()), revokeSessions = {}, adminMfaGuard = testAdminMfaGuard(testConfig()))
            }

            val response =
                client.get("/v1/admin/risk/states") {
                    header("X-Admin-Id", "moderator-1")
                    header("X-Admin-Reason", "risk review")
                }

            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }

    @Test
    fun riskEventsRequireReasonForSensitiveList() =
        testApplication {
            val userId = UUID.randomUUID()
            application {
                configureSerialization()
                configureStatusPages()
                configureAdminRiskRoutes(testConfig(), AdminRiskService(RouteAdminRiskRepository()), revokeSessions = {}, adminMfaGuard = testAdminMfaGuard(testConfig()))
            }

            val response =
                client.get("/v1/admin/risk/users/$userId/events") {
                    header("X-Admin-Token", "test-admin-token")
                    header("X-Admin-Id", "moderator-1")
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
        }

    @Test
    fun setTierUsesProtectedAdminRoute() =
        testApplication {
            val userId = UUID.fromString("00000000-0000-0000-0000-000000000921")
            val repository =
                RouteAdminRiskRepository(
                    action =
                        AdminRiskActionRecord(
                            userId = userId,
                            score = 70,
                            tier = "quarantine",
                            lastReviewedAt = Instant.parse("2026-04-24T18:00:00Z"),
                            updatedAt = Instant.parse("2026-04-24T18:00:00Z"),
                        ),
                )
            application {
                configureSerialization()
                configureStatusPages()
                configureAdminRiskRoutes(testConfig(), AdminRiskService(repository), revokeSessions = {}, adminMfaGuard = testAdminMfaGuard(testConfig()))
            }

            val response =
                client.post("/v1/admin/risk/users/$userId/set-tier") {
                    header("X-Admin-Token", "test-admin-token")
                    header("X-Admin-Id", "moderator-1")
                    contentType(ContentType.Application.Json)
                    setBody("""{"tier":"quarantine","reason":"confirmed spam behavior"}""")
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("quarantine", repository.lastTier)
            assertEquals("moderator-1", repository.lastActorId)
            assertEquals("confirmed spam behavior", repository.lastReason)
        }

    @Test
    fun lockAccountUsesProtectedAdminRoute() =
        testApplication {
            val userId = UUID.fromString("00000000-0000-0000-0000-000000000922")
            val repository =
                RouteAdminRiskRepository(
                    action =
                        AdminRiskActionRecord(
                            userId = userId,
                            score = 90,
                            tier = "terminate",
                            lastReviewedAt = Instant.parse("2026-04-24T18:00:00Z"),
                            updatedAt = Instant.parse("2026-04-24T18:00:00Z"),
                            accountStatus = "suspended",
                        ),
                )
            application {
                configureSerialization()
                configureStatusPages()
                configureAdminRiskRoutes(testConfig(), AdminRiskService(repository), revokeSessions = {}, adminMfaGuard = testAdminMfaGuard(testConfig()))
            }

            val response =
                client.post("/v1/admin/risk/users/$userId/lock") {
                    header("X-Admin-Token", "test-admin-token")
                    header("X-Admin-Id", "moderator-1")
                    contentType(ContentType.Application.Json)
                    setBody("""{"reason":"confirmed severe spam"}""")
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("lock", repository.lastEnforcementAction)
            assertEquals("moderator-1", repository.lastActorId)
            assertEquals("confirmed severe spam", repository.lastReason)
        }

    @Test
    fun lockBanAndSetTierNeedASeniorAdminWithAValidMfaCode() =
        testApplication {
            val userId = UUID.fromString("00000000-0000-0000-0000-000000000923")
            val repository = RouteAdminRiskRepository(action = enforcedAction(userId))
            val revoked = mutableListOf<UUID>()
            var now = Instant.now().epochSecond
            val config =
                testConfig().copy(
                    adminRoles = mapOf("senior-1" to "senior", "operator-1" to "operator"),
                    adminMfaEnforced = true,
                    adminMfaSecrets = mapOf("senior-1" to MFA_SECRET),
                )
            application {
                configureSerialization()
                configureStatusPages()
                configureAdminRiskRoutes(
                    config,
                    AdminRiskService(repository),
                    revokeSessions = { revoked += it },
                    adminMfaGuard = testAdminMfaGuard(config, nowSeconds = { now }),
                )
            }

            for (action in listOf("lock", "ban", "set-tier")) {
                val body = if (action == "set-tier") """{"tier":"terminate","reason":"confirmed abuse"}""" else """{"reason":"confirmed abuse"}"""
                val asOperator = adminPost("/v1/admin/risk/users/$userId/$action", "operator-1", mfa = null, body)
                assertEquals(HttpStatusCode.Forbidden, asOperator.status, "$action as operator")
                assertTrue(asOperator.bodyAsText().contains("ADMIN_ROLE_REQUIRED"))

                val noCode = adminPost("/v1/admin/risk/users/$userId/$action", "senior-1", mfa = null, body)
                assertEquals(HttpStatusCode.Forbidden, noCode.status, "$action without MFA")
                assertTrue(noCode.bodyAsText().contains("ADMIN_MFA_REQUIRED"))
            }
            assertEquals(null, repository.lastEnforcementAction, "nothing ran without the step-up")
            assertEquals(null, repository.lastTier)

            val code = AdminTotp.generate(MFA_SECRET, now)
            assertEquals(HttpStatusCode.OK, adminPost("/v1/admin/risk/users/$userId/ban", "senior-1", code, """{"reason":"confirmed abuse"}""").status)
            assertEquals("ban", repository.lastEnforcementAction)
            assertEquals(listOf(userId), revoked, "a ban signs the account out everywhere at once")
            // SEC-2: one code buys one action; the next action takes the next 30-second code.
            now += 30
            val nextCode = AdminTotp.generate(MFA_SECRET, now)
            assertEquals(HttpStatusCode.OK, adminPost("/v1/admin/risk/users/$userId/lock", "senior-1", nextCode, """{"reason":"confirmed abuse"}""").status)
            assertEquals(listOf(userId, userId), revoked)
        }

    @Test
    fun clearAndReviewedNeedASeniorAReasonAndAValidMfaCode() =
        testApplication {
            val userId = UUID.fromString("00000000-0000-0000-0000-000000000924")
            val repository = RouteAdminRiskRepository(action = enforcedAction(userId))
            var now = Instant.now().epochSecond
            val config = gatedConfig()
            application {
                configureSerialization()
                configureStatusPages()
                configureAdminRiskRoutes(
                    config,
                    AdminRiskService(repository),
                    revokeSessions = {},
                    adminMfaGuard = testAdminMfaGuard(config, nowSeconds = { now }),
                )
            }

            for (action in listOf("clear", "reviewed")) {
                val path = "/v1/admin/risk/users/$userId/$action"
                val code = AdminTotp.generate(MFA_SECRET, now)
                val asOperator = adminPost(path, "operator-1", mfa = code, body = "{}", reason = "lift quarantine")
                assertEquals(HttpStatusCode.Forbidden, asOperator.status, "$action as operator")
                assertTrue(asOperator.bodyAsText().contains("ADMIN_ROLE_REQUIRED"))

                val unknown = adminPost(path, "someone-else", mfa = code, body = "{}", reason = "lift quarantine")
                assertEquals(HttpStatusCode.Forbidden, unknown.status, "$action as an unconfigured actor")
                assertTrue(unknown.bodyAsText().contains("ADMIN_FORBIDDEN"))

                val noReason = adminPost(path, "senior-1", mfa = code, body = """{"reason":"in the body only"}""")
                assertEquals(HttpStatusCode.BadRequest, noReason.status, "$action without X-Admin-Reason")
                assertTrue(noReason.bodyAsText().contains("MODERATION_REASON_REQUIRED"))

                val noCode = adminPost(path, "senior-1", mfa = null, body = "{}", reason = "lift quarantine")
                assertEquals(HttpStatusCode.Forbidden, noCode.status, "$action without MFA")
                assertTrue(noCode.bodyAsText().contains("ADMIN_MFA_REQUIRED"))
                assertEquals(null, repository.lastActorId, "nothing ran without the gate")

                // The header reason is audited when the body has none.
                assertEquals(HttpStatusCode.OK, adminPost(path, "senior-1", mfa = code, body = "{}", reason = "lift quarantine").status)
                assertEquals("senior-1", repository.lastActorId)
                assertEquals("lift quarantine", repository.lastReason)
                repository.lastActorId = null
                now += 30
            }
        }

    @Test
    fun anMfaCodeIsAcceptedOnceAndFiveWrongCodesLockTheActor() =
        testApplication {
            val userId = UUID.fromString("00000000-0000-0000-0000-000000000925")
            val repository = RouteAdminRiskRepository(action = enforcedAction(userId))
            val store = InMemoryAdminMfaAttemptStore()
            val now = Instant.now().epochSecond
            val config = gatedConfig()
            application {
                configureSerialization()
                configureStatusPages()
                configureAdminRiskRoutes(
                    config,
                    AdminRiskService(repository),
                    revokeSessions = {},
                    adminMfaGuard = testAdminMfaGuard(config, store, nowSeconds = { now }),
                )
            }
            val path = "/v1/admin/risk/users/$userId/clear"
            val code = AdminTotp.generate(MFA_SECRET, now)

            assertEquals(HttpStatusCode.OK, adminPost(path, "senior-1", code, "{}", reason = "first").status)
            val replay = adminPost(path, "senior-1", code, "{}", reason = "replayed")
            assertEquals(HttpStatusCode.Forbidden, replay.status)
            assertTrue(replay.bodyAsText().contains("ADMIN_MFA_CODE_REUSED"))
            assertEquals(0L, store.failures["senior-1"] ?: 0L, "a replay is not a guess")

            val validNow = (-1..1).map { AdminTotp.generate(MFA_SECRET, now + it * 30) }.toSet()
            val wrong = listOf("000000", "111111", "222222", "333333").first { it !in validNow }
            repeat(5) {
                val guess = adminPost(path, "senior-1", wrong, "{}", reason = "guess")
                assertEquals(HttpStatusCode.Forbidden, guess.status)
                assertTrue(guess.bodyAsText().contains("ADMIN_MFA_REQUIRED"))
            }
            // Locked: even the right code for a fresh step is refused until the window ends.
            store.lastSteps.clear()
            val locked = adminPost(path, "senior-1", code, "{}", reason = "after lockout")
            assertEquals(HttpStatusCode.TooManyRequests, locked.status)
            assertTrue(locked.bodyAsText().contains("ADMIN_MFA_LOCKED"))
            assertEquals("first", repository.lastReason, "only the first call ran")
        }

    @Test
    fun aBadReasonIdOrBodyIsRefusedBeforeTheMfaCodeIsSpent() =
        testApplication {
            // SEC-2 review: a typo used to burn the one-time code, so the retry waited for the next one.
            val userId = UUID.fromString("00000000-0000-0000-0000-000000000927")
            val repository = RouteAdminRiskRepository(action = enforcedAction(userId))
            val store = InMemoryAdminMfaAttemptStore()
            val now = 1_700_000_000L
            val config = gatedConfig()
            application {
                configureSerialization()
                configureStatusPages()
                configureAdminRiskRoutes(
                    config,
                    AdminRiskService(repository),
                    revokeSessions = {},
                    adminMfaGuard = testAdminMfaGuard(config, store, nowSeconds = { now }),
                )
            }
            val code = AdminTotp.generate(MFA_SECRET, now)
            val base = "/v1/admin/risk/users/$userId"

            val shortReason = adminPost("$base/clear", "senior-1", code, "{}", reason = "x")
            assertEquals(HttpStatusCode.BadRequest, shortReason.status)
            assertTrue(shortReason.bodyAsText().contains("MODERATION_REASON_REQUIRED"))
            val longBodyReason = adminPost("$base/reviewed", "senior-1", code, """{"reason":"${"r".repeat(501)}"}""", reason = "ok reason")
            assertEquals(HttpStatusCode.BadRequest, longBodyReason.status)
            assertTrue(longBodyReason.bodyAsText().contains("MODERATION_REASON_TOO_LONG"))
            val badId = adminPost("/v1/admin/risk/users/not-a-uuid/lock", "senior-1", code, """{"reason":"confirmed abuse"}""")
            assertEquals(HttpStatusCode.BadRequest, badId.status)
            assertEquals(HttpStatusCode.BadRequest, adminPost("$base/lock", "senior-1", code, """{"reason":""").status, "malformed JSON")
            assertEquals(HttpStatusCode.BadRequest, adminPost("$base/lock", "senior-1", code, """{"reason":" "}""").status, "blank reason")
            val badTier = adminPost("$base/set-tier", "senior-1", code, """{"tier":"nuke","reason":"confirmed abuse"}""")
            assertEquals(HttpStatusCode.BadRequest, badTier.status)
            assertTrue(badTier.bodyAsText().contains("INVALID_RISK_TIER"))

            assertTrue(store.lastSteps.isEmpty(), "no code was claimed")
            assertEquals(0L, store.failures["senior-1"] ?: 0L, "and no attempt was counted")
            assertEquals(null, repository.lastActorId, "nothing ran")

            // The corrected request goes through with the very same code.
            assertEquals(HttpStatusCode.OK, adminPost("$base/lock", "senior-1", code, """{"reason":"confirmed abuse"}""").status)
            assertEquals("lock", repository.lastEnforcementAction)
            assertEquals(now / 30, store.lastSteps["senior-1"])
        }

    @Test
    fun theMfaGateFailsClosedInProductionLikeEnvironmentsWhenTheStoreIsDown() =
        testApplication {
            val userId = UUID.fromString("00000000-0000-0000-0000-000000000926")
            val repository = RouteAdminRiskRepository(action = enforcedAction(userId))
            val now = Instant.now().epochSecond
            val stagingConfig = gatedConfig().copy(environment = "staging")
            val localConfig = gatedConfig()
            application {
                configureSerialization()
                configureStatusPages()
                configureAdminRiskRoutes(
                    stagingConfig,
                    AdminRiskService(repository),
                    revokeSessions = {},
                    adminMfaGuard = testAdminMfaGuard(stagingConfig, InMemoryAdminMfaAttemptStore(failing = true), nowSeconds = { now }),
                )
            }
            val code = AdminTotp.generate(MFA_SECRET, now)

            val refused = adminPost("/v1/admin/risk/users/$userId/clear", "senior-1", code, "{}", reason = "redis down")
            assertEquals(HttpStatusCode.ServiceUnavailable, refused.status)
            assertTrue(refused.bodyAsText().contains("ADMIN_MFA_UNAVAILABLE"))
            assertEquals(null, repository.lastActorId)

            // Local/test keep working on the stateless check.
            val localGuard = testAdminMfaGuard(localConfig, InMemoryAdminMfaAttemptStore(failing = true), nowSeconds = { now })
            localGuard.requireValidCode("senior-1", code)
        }

    private fun gatedConfig(): ServerConfig =
        testConfig().copy(
            adminRoles = mapOf("senior-1" to "senior", "operator-1" to "operator"),
            adminMfaEnforced = true,
            adminMfaSecrets = mapOf("senior-1" to MFA_SECRET),
        )

    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.adminPost(
        path: String,
        actorId: String,
        mfa: String?,
        body: String,
        reason: String? = null,
    ) = client.post(path) {
        header("X-Admin-Token", "test-admin-token")
        header("X-Admin-Id", actorId)
        mfa?.let { header(ADMIN_MFA_HEADER, it) }
        reason?.let { header("X-Admin-Reason", it) }
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private fun enforcedAction(userId: UUID) =
        AdminRiskActionRecord(
            userId = userId,
            score = 90,
            tier = "terminate",
            lastReviewedAt = Instant.parse("2026-04-24T18:00:00Z"),
            updatedAt = Instant.parse("2026-04-24T18:00:00Z"),
            accountStatus = "banned",
        )

    private fun testConfig(): ServerConfig =
        testServerConfig().copy(
            adminApiToken = "test-admin-token",
        )

    private companion object {
        const val MFA_SECRET = "JBSWY3DPEHPK3PXP"
    }
}

private class RouteAdminRiskRepository(
    private val action: AdminRiskActionRecord? = null,
) : AdminRiskRepository {
    var lastTier: String? = null
    var lastActorId: String? = null
    var lastReason: String? = null
    var lastEnforcementAction: String? = null

    override suspend fun listRiskStates(
        tierFilter: String,
        limit: Int,
        actorId: String,
        reason: String,
    ): List<AdminRiskStateRecord> {
        lastTier = tierFilter
        lastActorId = actorId
        lastReason = reason
        return emptyList()
    }

    override suspend fun listRiskEvents(
        userId: UUID,
        limit: Int,
        actorId: String,
        reason: String,
    ): List<AdminRiskEventRecord> {
        lastActorId = actorId
        lastReason = reason
        return emptyList()
    }

    override suspend fun setRiskTier(
        userId: UUID,
        tier: String,
        actorId: String,
        reason: String,
    ): AdminRiskActionRecord? {
        lastTier = tier
        lastActorId = actorId
        lastReason = reason
        return action
    }

    override suspend fun markRiskReviewed(
        userId: UUID,
        actorId: String,
        reason: String,
    ): AdminRiskActionRecord? {
        lastActorId = actorId
        lastReason = reason
        return action
    }

    override suspend fun lockAccount(
        userId: UUID,
        actorId: String,
        reason: String,
    ): AdminRiskActionRecord? {
        lastEnforcementAction = "lock"
        lastActorId = actorId
        lastReason = reason
        return action
    }

    override suspend fun banAccount(
        userId: UUID,
        actorId: String,
        reason: String,
    ): AdminRiskActionRecord? {
        lastEnforcementAction = "ban"
        lastActorId = actorId
        lastReason = reason
        return action
    }
}
