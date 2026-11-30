package com.pynapli.server.safetycheckin

import com.pynapli.server.plugins.configureSecurityHeaders
import com.pynapli.server.testsupport.PynapliTestDatabase
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The contacts' status page over HTTP: every answer is uncached, unindexed, unframeable, sends no
 * referrer and runs no script, and a dead link looks the same whichever way it is dead. A malformed
 * token never reaches the database.
 */
class SafetyStatusPageRoutesTest {
    private fun withPage(block: suspend (io.ktor.client.HttpClient) -> Unit) =
        testApplication {
            application {
                configureSecurityHeaders("local")
                configureSafetyStatusPageRoutes(SafetyStatusPageService(JdbcSafetyCheckInRepository(PynapliTestDatabase.dataSource)))
            }
            block(client)
        }

    @Test
    fun aDeadLinkAnswersTheSame404WithEveryPrivacyHeader() =
        withPage { client ->
            val response = client.get("/safety/not-a-token")
            assertEquals(HttpStatusCode.NotFound, response.status)
            assertEquals("no-store", response.headers["Cache-Control"])
            assertEquals("noindex, nofollow", response.headers["X-Robots-Tag"])
            assertEquals("no-referrer", response.headers["Referrer-Policy"])
            assertEquals("DENY", response.headers["X-Frame-Options"])
            val csp = response.headers["Content-Security-Policy"].orEmpty()
            assertTrue("default-src 'none'" in csp && "frame-ancestors 'none'" in csp && "form-action 'self'" in csp, csp)
            assertTrue(response.headers["Content-Type"].orEmpty().startsWith("text/html"))
            val body = response.bodyAsText()
            assertTrue("This link isn't available" in body)
            assertFalse("<script" in body)
        }

    @Test
    fun theFormsAnswerTheSame404ForADeadLink() =
        withPage { client ->
            listOf("unsubscribe", "unsubscribe-all", "report").forEach { action ->
                val response = client.post("/safety/not-a-token/$action")
                assertEquals(HttpStatusCode.NotFound, response.status, action)
                assertEquals("no-store", response.headers["Cache-Control"], action)
            }
        }
}
