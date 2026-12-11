package com.pynapli.server.moderation

import com.pynapli.server.config.ServerConfig
import com.pynapli.server.plugins.configureSerialization
import com.pynapli.server.plugins.configureStatusPages
import com.pynapli.server.testsupport.testAdminMfaGuard
import com.pynapli.server.testsupport.testServerConfig
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

class AdminReportRoutesTest {
    @Test
    fun reportsQueueRequiresAdminToken() =
        testApplication {
            application {
                configureSerialization()
                configureStatusPages()
                configureAdminReportRoutes(testConfig(), AdminReportService(RouteAdminReportRepository()), adminMfaGuard = testAdminMfaGuard(testConfig()))
            }

            val response =
                client.get("/v1/admin/reports") {
                    header("X-Admin-Id", "moderator-1")
                    header("X-Admin-Reason", "queue review")
                }

            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }

    @Test
    fun reportsQueueRequiresReasonForSensitiveList() =
        testApplication {
            application {
                configureSerialization()
                configureStatusPages()
                configureAdminReportRoutes(testConfig(), AdminReportService(RouteAdminReportRepository()), adminMfaGuard = testAdminMfaGuard(testConfig()))
            }

            val response =
                client.get("/v1/admin/reports") {
                    header("X-Admin-Token", "test-admin-token")
                    header("X-Admin-Id", "moderator-1")
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
        }

    @Test
    fun resolveReportUsesProtectedAdminRoute() =
        testApplication {
            val reportId = UUID.fromString("00000000-0000-0000-0000-000000000911")
            val repository =
                RouteAdminReportRepository(
                    action =
                        AdminReportActionRecord(
                            reportId = reportId,
                            status = "resolved",
                            actedAt = Instant.parse("2026-04-24T18:00:00Z"),
                        ),
                )
            application {
                configureSerialization()
                configureStatusPages()
                configureAdminReportRoutes(testConfig(), AdminReportService(repository), adminMfaGuard = testAdminMfaGuard(testConfig()))
            }

            val response =
                client.post("/v1/admin/reports/$reportId/resolve") {
                    header("X-Admin-Token", "test-admin-token")
                    header("X-Admin-Id", "moderator-1")
                    contentType(ContentType.Application.Json)
                    setBody("""{"reason":"action taken"}""")
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("moderator-1", repository.lastActorId)
            assertEquals("action taken", repository.lastReason)
        }

    @Test
    fun resolveRemoveMediaUsesProtectedAdminRoute() =
        testApplication {
            val reportId = UUID.fromString("00000000-0000-0000-0000-000000000912")
            val repository =
                RouteAdminReportRepository(
                    action =
                        AdminReportActionRecord(
                            reportId = reportId,
                            status = "resolved",
                            actedAt = Instant.parse("2026-04-24T18:00:00Z"),
                        ),
                )
            application {
                configureSerialization()
                configureStatusPages()
                configureAdminReportRoutes(testConfig(), AdminReportService(repository), adminMfaGuard = testAdminMfaGuard(testConfig()))
            }

            val response =
                client.post("/v1/admin/reports/$reportId/resolve-remove-media") {
                    header("X-Admin-Token", "test-admin-token")
                    header("X-Admin-Id", "moderator-1")
                    contentType(ContentType.Application.Json)
                    setBody("""{"reason":"remove reported media"}""")
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("moderator-1", repository.lastActorId)
            assertEquals("remove reported media", repository.lastReason)
            assertEquals(true, repository.resolveRemoveMediaCalled)
        }

    private fun testConfig(): ServerConfig =
        testServerConfig().copy(
            adminApiToken = "test-admin-token",
        )
}

private class RouteAdminReportRepository(
    private val action: AdminReportActionRecord? = null,
) : AdminReportRepository {
    var lastActorId: String? = null
    var lastReason: String? = null
    var lastLane: String? = null
    var resolveRemoveMediaCalled: Boolean = false

    override suspend fun listReports(
        status: String,
        limit: Int,
        actorId: String,
        reason: String,
        lane: String?,
    ): List<AdminReportRecord> {
        lastLane = lane
        lastActorId = actorId
        lastReason = reason
        return emptyList()
    }

    override suspend fun updateReportStatus(
        reportId: UUID,
        status: String,
        actorId: String,
        reason: String,
    ): AdminReportActionRecord? {
        lastActorId = actorId
        lastReason = reason
        return action
    }

    override suspend fun resolveReportAndRemoveMedia(
        reportId: UUID,
        actorId: String,
        reason: String,
    ): AdminReportActionRecord? {
        resolveRemoveMediaCalled = true
        lastActorId = actorId
        lastReason = reason
        return action
    }
}
