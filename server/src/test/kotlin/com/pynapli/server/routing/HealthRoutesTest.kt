package com.pynapli.server.routing

import com.pynapli.server.plugins.configureSerialization
import com.pynapli.shared.network.dto.DependencyHealthDto
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HealthRoutesTest {
    @Test
    fun healthReturnsOk() =
        testApplication {
            application {
                configureSerialization()
                configureHealthRoutes("test") { emptyList() }
            }

            val response = client.get("/health")

            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(response.body<String>().contains("pynapli-api"))
        }

    @Test
    fun deepHealthReturnsOkWhenNoDependencyProbesAreConfigured() =
        testApplication {
            application {
                configureSerialization()
                configureHealthRoutes("test") { emptyList() }
            }

            val response = client.get("/health/deep")

            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(response.body<String>().contains("\"dependencies\":[]"))
        }

    @Test
    fun deepHealthIsUnavailableWhenAProbeFails() =
        testApplication {
            application {
                configureSerialization()
                configureHealthRoutes("test") {
                    listOf(
                        DependencyHealthDto(name = "postgres", status = "ok"),
                        DependencyHealthDto(name = "redis", status = "down", detail = "connection refused"),
                    )
                }
            }

            val response = client.get("/health/deep")

            assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
            assertTrue(response.body<String>().contains("\"status\":\"degraded\""))
        }

    @Test
    fun deepHealthAnswersStatusNamesOnlyNeverExceptionText() =
        testApplication {
            application {
                configureSerialization()
                configureHealthRoutes("test") {
                    listOf(
                        DependencyHealthDto(name = "postgres", status = "failed", detail = "Connection to 10.1.2.3:5432 refused for user pynapli"),
                        DependencyHealthDto(name = "redis", status = "ok"),
                    )
                }
            }

            val body = client.get("/health/deep").body<String>()

            // SEC-2: anonymous callers learn ok/degraded per dependency, nothing about hosts or users.
            assertTrue(body.contains("{\"name\":\"postgres\",\"status\":\"degraded\"}"), body)
            assertTrue(body.contains("{\"name\":\"redis\",\"status\":\"ok\"}"), body)
            assertFalse(body.contains("10.1.2.3"), body)
            assertFalse(body.contains("refused"), body)
            assertFalse(body.contains("detail"), body)
        }
}
