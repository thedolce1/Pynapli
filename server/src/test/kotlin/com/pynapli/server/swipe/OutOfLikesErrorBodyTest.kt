package com.pynapli.server.swipe

import com.pynapli.server.plugins.configureSerialization
import com.pynapli.server.plugins.configureStatusPages
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * S2-6a, founder rule 2026-12-04: the OUT_OF_LIKES error body, as the app receives it through StatusPages,
 * says nothing about when the likes refill (no reset key, no time, no countdown).
 */
class OutOfLikesErrorBodyTest {
    @Test
    fun theOutOfLikesBodyCarriesNoRefillTime() =
        testApplication {
            application {
                configureSerialization()
                configureStatusPages()
                routing {
                    post("/like") { throw outOfLikes() }
                }
            }

            val response = client.post("/like")
            val body = response.bodyAsText()

            assertEquals(HttpStatusCode.Conflict, response.status)
            assertTrue(body.contains("OUT_OF_LIKES"), body)
            assertFalse(body.contains("reset", ignoreCase = true), "no reset key: $body")
            assertFalse(body.contains("refill", ignoreCase = true), "no refill wording: $body")
            assertFalse(Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}""").containsMatchIn(body), "no timestamp: $body")
        }
}
