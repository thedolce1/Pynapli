package com.pynapli.server.subscriptions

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
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import java.time.Instant
import java.util.Base64
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SubscriptionAdminRoutesTest {
    @Test
    fun playStoreSyncRequiresAdminToken() =
        testApplication {
            application {
                configureSerialization()
                configureStatusPages()
                configureSubscriptionAdminRoutes(testConfig(), SubscriptionService(RouteSubscriptionRepository()), adminMfaGuard = testAdminMfaGuard(testConfig()))
            }

            val response =
                client.post("/v1/admin/subscriptions/play-store/sync") {
                    header("X-Admin-Id", "billing-ops")
                }

            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }

    @Test
    fun playStoreSyncRunsProtectedAdminRoute() =
        testApplication {
            val repository = RouteSubscriptionRepository()
            application {
                configureSerialization()
                configureStatusPages()
                configureSubscriptionAdminRoutes(testConfig(), SubscriptionService(repository), adminMfaGuard = testAdminMfaGuard(testConfig()))
            }

            val noReason =
                client.post("/v1/admin/subscriptions/play-store/sync") {
                    header("X-Admin-Token", "test-admin-token")
                    header("X-Admin-Id", "billing-ops")
                }
            assertEquals(HttpStatusCode.BadRequest, noReason.status, "a reason is required")
            assertEquals(emptyList(), repository.syncAudits)

            val response =
                client.post("/v1/admin/subscriptions/play-store/sync?limit=25") {
                    header("X-Admin-Token", "test-admin-token")
                    header("X-Admin-Id", "billing-ops")
                    header("X-Admin-Reason", "missed renewals")
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(0, response.decodeBody<PlayStoreSubscriptionSyncSummaryDto>().scanned)
            assertEquals(listOf("billing-ops|missed renewals|25"), repository.syncAudits, "the sync is audited")
        }

    @Test
    fun playStoreSyncTakesTheSeniorReasonAndMfaGate() =
        testApplication {
            val repository = RouteSubscriptionRepository()
            val now = Instant.now().epochSecond
            val config = gatedConfig()
            application {
                configureSerialization()
                configureStatusPages()
                configureSubscriptionAdminRoutes(config, SubscriptionService(repository), adminMfaGuard = testAdminMfaGuard(config, nowSeconds = { now }))
            }

            suspend fun sync(
                actorId: String,
                reason: String?,
                mfa: String?,
            ) = client.post("/v1/admin/subscriptions/play-store/sync") {
                header("X-Admin-Token", "test-admin-token")
                header("X-Admin-Id", actorId)
                reason?.let { header("X-Admin-Reason", it) }
                mfa?.let { header("X-Admin-MFA", it) }
            }
            val code = AdminTotp.generate(MFA_SECRET, now)

            val operator = sync("ops-1", "missed renewals", code)
            assertEquals(HttpStatusCode.Forbidden, operator.status)
            assertTrue(operator.bodyAsText().contains("ADMIN_ROLE_REQUIRED"))
            val noCode = sync("boss", "missed renewals", null)
            assertEquals(HttpStatusCode.Forbidden, noCode.status)
            assertTrue(noCode.bodyAsText().contains("ADMIN_MFA_REQUIRED"))
            assertEquals(emptyList(), repository.syncAudits, "nothing ran without the gate")

            assertEquals(HttpStatusCode.OK, sync("boss", "missed renewals", code).status)
            assertEquals(1, repository.syncAudits.size)
            assertTrue(repository.syncAudits.single().startsWith("boss|missed renewals|"))
        }

    @Test
    fun aBadReasonOrMalformedBodyNeverSpendsTheMfaCode() =
        testApplication {
            // SEC-2 review: every cheap check runs before the one-time code is claimed, so the
            // corrected request still works with the same code.
            val user = uuid(104)
            val repository = RouteSubscriptionRepository(validUsers = setOf(user))
            val store = InMemoryAdminMfaAttemptStore()
            val now = 1_700_000_000L
            val config = gatedConfig()
            application {
                configureSerialization()
                configureStatusPages()
                configureSubscriptionAdminRoutes(config, SubscriptionService(repository), adminMfaGuard = testAdminMfaGuard(config, store, nowSeconds = { now }))
            }
            val code = AdminTotp.generate(MFA_SECRET, now)

            suspend fun list(reason: String) =
                client.get("/v1/admin/subscriptions/users/$user/entitlements") {
                    header("X-Admin-Token", "test-admin-token")
                    header("X-Admin-Id", "boss")
                    header("X-Admin-Reason", reason)
                    header("X-Admin-MFA", code)
                }

            val tooShort = list("x")
            assertEquals(HttpStatusCode.BadRequest, tooShort.status)
            assertTrue(tooShort.bodyAsText().contains("ADMIN_REASON_REQUIRED"))
            assertEquals(HttpStatusCode.BadRequest, list("r".repeat(501)).status, "a reason over 500 characters")
            assertTrue(store.lastSteps.isEmpty(), "no code was claimed")
            assertEquals(0L, store.failures["boss"] ?: 0L, "and no attempt was counted")

            suspend fun grant(body: String) =
                client.post("/v1/admin/subscriptions/entitlements") {
                    header("X-Admin-Token", "test-admin-token")
                    header("X-Admin-Id", "boss")
                    header("X-Admin-Reason", "launch comp")
                    header("X-Admin-MFA", code)
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }

            assertEquals(HttpStatusCode.BadRequest, grant("""{"userId":"$user","tier":""").status, "malformed JSON")
            val badTier = grant("""{"userId":"$user","tier":"platinum","source":"admin"}""")
            assertEquals(HttpStatusCode.BadRequest, badTier.status)
            assertTrue(badTier.bodyAsText().contains("INVALID_ENTITLEMENT_TIER"))
            assertTrue(store.lastSteps.isEmpty(), "still no code claimed")

            // The corrected request goes through with the very same code.
            assertEquals(HttpStatusCode.OK, grant("""{"userId":"$user","tier":"select","source":"admin"}""").status)
            assertEquals(now / 30, store.lastSteps["boss"])
        }

    @Test
    fun grantEntitlementRequiresAdminReason() =
        testApplication {
            val user = uuid(101)
            application {
                configureSerialization()
                configureStatusPages()
                configureSubscriptionAdminRoutes(testConfig(), SubscriptionService(RouteSubscriptionRepository(validUsers = setOf(user))), adminMfaGuard = testAdminMfaGuard(testConfig()))
            }

            val response =
                client.post("/v1/admin/subscriptions/entitlements") {
                    header("X-Admin-Token", "test-admin-token")
                    header("X-Admin-Id", "billing-ops")
                    contentType(ContentType.Application.Json)
                    setBody("""{"userId":"$user","tier":"select","source":"admin"}""")
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
        }

    @Test
    fun grantListAndRevokeEntitlementUseProtectedAdminRoutes() =
        testApplication {
            val user = uuid(102)
            val repository = RouteSubscriptionRepository(validUsers = setOf(user))
            application {
                configureSerialization()
                configureStatusPages()
                configureSubscriptionAdminRoutes(testConfig(), SubscriptionService(repository), adminMfaGuard = testAdminMfaGuard(testConfig()))
            }

            val grant =
                client.post("/v1/admin/subscriptions/entitlements") {
                    header("X-Admin-Token", "test-admin-token")
                    header("X-Admin-Id", "billing-ops")
                    header("X-Admin-Reason", "launch comp")
                    contentType(ContentType.Application.Json)
                    setBody(
                        """
                        {
                          "userId":"$user",
                          "tier":"select",
                          "source":"admin",
                          "startsAt":"2026-05-07T00:00:00Z",
                          "endsAt":"2026-06-07T00:00:00Z"
                        }
                        """.trimIndent(),
                    )
                }

            assertEquals(HttpStatusCode.OK, grant.status)
            val granted = grant.decodeBody<AdminEntitlementDto>()
            assertEquals("select", granted.tier)
            assertEquals("active", granted.status)

            val list =
                client.get("/v1/admin/subscriptions/users/$user/entitlements") {
                    header("X-Admin-Token", "test-admin-token")
                    header("X-Admin-Id", "billing-ops")
                    header("X-Admin-Reason", "billing ticket")
                }
            assertEquals(HttpStatusCode.OK, list.status)
            assertEquals(1, list.decodeBody<AdminEntitlementListDto>().entitlements.size)
            assertEquals(listOf("billing-ops|$user|billing ticket"), repository.listAudits, "the listing is audited")

            val revoke =
                client.post("/v1/admin/subscriptions/entitlements/${granted.entitlementId}/revoke") {
                    header("X-Admin-Token", "test-admin-token")
                    header("X-Admin-Id", "billing-ops")
                    header("X-Admin-Reason", "support correction")
                }
            assertEquals(HttpStatusCode.OK, revoke.status)
            assertEquals("revoked", revoke.decodeBody<AdminEntitlementDto>().status)
        }

    @Test
    fun entitlementListingTakesTheSeniorReasonAndMfaGate() =
        testApplication {
            val user = uuid(103)
            val repository = RouteSubscriptionRepository(validUsers = setOf(user))
            val config =
                testConfig().copy(
                    adminRoles = mapOf("boss" to "senior", "ops-1" to "operator"),
                    adminMfaEnforced = true,
                    adminMfaSecrets = mapOf("boss" to MFA_SECRET),
                )
            application {
                configureSerialization()
                configureStatusPages()
                configureSubscriptionAdminRoutes(config, SubscriptionService(repository), adminMfaGuard = testAdminMfaGuard(config))
            }

            suspend fun list(
                actorId: String,
                reason: String?,
                mfa: String?,
            ) = client.get("/v1/admin/subscriptions/users/$user/entitlements") {
                header("X-Admin-Token", "test-admin-token")
                header("X-Admin-Id", actorId)
                reason?.let { header("X-Admin-Reason", it) }
                mfa?.let { header("X-Admin-MFA", it) }
            }
            val code = AdminTotp.generate(MFA_SECRET, Instant.now().epochSecond)

            val operator = list("ops-1", "billing ticket", code)
            assertEquals(HttpStatusCode.Forbidden, operator.status)
            assertTrue(operator.bodyAsText().contains("ADMIN_ROLE_REQUIRED"))
            assertEquals(HttpStatusCode.Forbidden, list("stranger", "billing ticket", code).status, "an unconfigured actor is refused")
            assertEquals(HttpStatusCode.BadRequest, list("boss", null, code).status, "a reason is required")
            val noCode = list("boss", "billing ticket", null)
            assertEquals(HttpStatusCode.Forbidden, noCode.status)
            assertTrue(noCode.bodyAsText().contains("ADMIN_MFA_REQUIRED"))
            assertEquals(emptyList(), repository.listAudits, "nothing was revealed or audited yet")

            assertEquals(HttpStatusCode.OK, list("boss", "billing ticket", code).status)
            assertEquals(listOf("boss|$user|billing ticket"), repository.listAudits)
        }

    @Test
    fun rtdnWebhookRequiresConfiguredToken() =
        testApplication {
            application {
                configureSerialization()
                configureStatusPages()
                configurePlayStoreRtdnRoutes(testConfig(rtdnEnabled = true), SubscriptionService(RouteSubscriptionRepository()))
            }

            val response =
                client.post("/v1/webhooks/play-store/rtdn") {
                    contentType(ContentType.Application.Json)
                    setBody(pubSubBody(testRtdnPayload()))
                }

            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }

    @Test
    fun rtdnWebhookProcessesTestNotification() =
        testApplication {
            application {
                configureSerialization()
                configureStatusPages()
                configurePlayStoreRtdnRoutes(testConfig(rtdnEnabled = true), SubscriptionService(RouteSubscriptionRepository()))
            }

            val response =
                client.post("/v1/webhooks/play-store/rtdn") {
                    header(PLAY_STORE_RTDN_TOKEN_HEADER, "test-rtdn-token")
                    contentType(ContentType.Application.Json)
                    setBody(pubSubBody(testRtdnPayload()))
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("processed", response.decodeBody<PlayStoreRtdnProcessingResultDto>().status)
        }

    @Test
    fun rtdnWebhookRefusesTheTokenInTheQueryString() =
        testApplication {
            // SEC-4 (#14, #59): the right token in ?token= is not accepted (URLs land in platform logs).
            application {
                configureSerialization()
                configureStatusPages()
                configurePlayStoreRtdnRoutes(testConfig(rtdnEnabled = true), SubscriptionService(RouteSubscriptionRepository()))
            }

            val response =
                client.post("/v1/webhooks/play-store/rtdn?token=test-rtdn-token") {
                    contentType(ContentType.Application.Json)
                    setBody(pubSubBody(testRtdnPayload()))
                }

            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }

    @Test
    fun rtdnWebhookRefusesAWrongHeaderToken() =
        testApplication {
            application {
                configureSerialization()
                configureStatusPages()
                configurePlayStoreRtdnRoutes(testConfig(rtdnEnabled = true), SubscriptionService(RouteSubscriptionRepository()))
            }

            val response =
                client.post("/v1/webhooks/play-store/rtdn") {
                    header(PLAY_STORE_RTDN_TOKEN_HEADER, "test-rtdn-token-wrong")
                    contentType(ContentType.Application.Json)
                    setBody(pubSubBody(testRtdnPayload()))
                }

            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }

    private fun gatedConfig(): ServerConfig =
        testConfig().copy(
            adminRoles = mapOf("boss" to "senior", "ops-1" to "operator"),
            adminMfaEnforced = true,
            adminMfaSecrets = mapOf("boss" to MFA_SECRET),
        )

    private fun testConfig(rtdnEnabled: Boolean = false): ServerConfig =
        testServerConfig().copy(
            playStoreRtdnEnabled = rtdnEnabled,
            playStoreRtdnWebhookToken = "test-rtdn-token",
            adminApiToken = "test-admin-token",
        )

    private fun pubSubBody(payload: String): String {
        val encoded = Base64.getEncoder().encodeToString(payload.toByteArray(Charsets.UTF_8))
        return """{"message":{"messageId":"route-rtdn-message","data":"$encoded"}}"""
    }

    private fun testRtdnPayload(): String = """{"version":"1.0","packageName":"com.pynapli.app","eventTimeMillis":"1770000000000","testNotification":{}}"""
}

private const val MFA_SECRET = "JBSWY3DPEHPK3PXP"

private suspend inline fun <reified T> HttpResponse.decodeBody(): T = Json.decodeFromString(bodyAsText())

private class RouteSubscriptionRepository(
    private val validUsers: Set<UUID> = emptySet(),
) : SubscriptionRepository {
    private val entitlements = mutableMapOf<UUID, StoredEntitlementRecord>()
    val listAudits = mutableListOf<String>()
    val syncAudits = mutableListOf<String>()

    override suspend fun recordPlayStoreSyncAudit(
        actorId: String,
        reason: String,
        limit: Int,
    ) {
        syncAudits += "$actorId|$reason|$limit"
    }

    override suspend fun recordEntitlementListAudit(
        actorId: String,
        userId: UUID,
        reason: String,
    ) {
        listAudits += "$actorId|$userId|$reason"
    }

    override suspend fun findBestActiveOwnSubscription(
        userId: UUID,
        now: Instant,
    ): SubscriptionRecord? = null

    override suspend fun findBestActiveLinkedPartnerSubscription(
        userId: UUID,
        now: Instant,
    ): LinkedPartnerSubscriptionRecord? = null

    override suspend fun findBestActiveStoredEntitlement(
        userId: UUID,
        now: Instant,
    ): StoredEntitlementRecord? = null

    override suspend fun listStoredEntitlementsForUser(
        userId: UUID,
        limit: Int,
    ): List<StoredEntitlementRecord> = entitlements.values.filter { it.userId == userId }.take(limit)

    override suspend fun grantStoredEntitlement(
        userId: UUID,
        tier: String,
        source: String,
        startsAt: Instant,
        endsAt: Instant?,
        actorId: String,
        reason: String,
    ): StoredEntitlementRecord? {
        if (userId !in validUsers) return null
        val record =
            StoredEntitlementRecord(
                entitlementId = UUID.randomUUID(),
                userId = userId,
                tier = tier,
                source = source,
                sourceId = null,
                startsAt = startsAt,
                endsAt = endsAt,
                status = "active",
            )
        entitlements[record.entitlementId] = record
        return record
    }

    override suspend fun revokeStoredEntitlement(
        entitlementId: UUID,
        actorId: String,
        reason: String,
    ): StoredEntitlementRecord? {
        val current = entitlements[entitlementId]?.takeIf { it.status == "active" } ?: return null
        val revoked = current.copy(status = "revoked")
        entitlements[entitlementId] = revoked
        return revoked
    }
}

private fun uuid(value: Int): UUID = UUID.fromString("00000000-0000-0000-0000-${value.toString().padStart(12, '0')}")
