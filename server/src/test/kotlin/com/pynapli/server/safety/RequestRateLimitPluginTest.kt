package com.pynapli.server.safety

import com.pynapli.server.plugins.configureSerialization
import com.pynapli.server.plugins.configureStatusPages
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.request
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.awaitCancellation
import kotlinx.serialization.Serializable
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class RequestRateLimitPluginTest {
    /** Counts per key like Redis INCR; the window never ends during a test. */
    private class CountingRepository : RateLimitRepository {
        val counts = mutableMapOf<String, Long>()

        override suspend fun increment(
            key: String,
            windowSeconds: Long,
        ): RateLimitCounter {
            val next = (counts[key] ?: 0) + 1
            counts[key] = next
            return RateLimitCounter(count = next, ttlSeconds = 1_234)
        }

        override suspend fun current(key: String) = counts[key]?.let { RateLimitCounter(count = it, ttlSeconds = 1_234) }
    }

    @Test
    fun aSessionOverItsMessageBudgetGets429WithRetryAfterWhileOthersAreUnaffected() =
        testApplication {
            application {
                configureSerialization()
                configureRequestLimits(RateLimitService(CountingRepository()))
                routing { post("/v1/messages/threads/{id}/messages") { call.respond("sent") } }
            }

            // Spread over conversations so only the account-wide send budget is in play.
            repeat(600) { index ->
                val ok = client.post("/v1/messages/threads/t${index % 10}/messages") { header(HttpHeaders.Authorization, "Bearer spammer-token") }
                assertEquals(HttpStatusCode.OK, ok.status)
            }
            val limited = client.post("/v1/messages/threads/t1/messages") { header(HttpHeaders.Authorization, "Bearer spammer-token") }
            assertEquals(HttpStatusCode.TooManyRequests, limited.status)
            assertEquals("1234", limited.headers[HttpHeaders.RetryAfter])
            assertTrue(limited.bodyAsText().contains("RATE_LIMITED"))

            val other = client.post("/v1/messages/threads/t1/messages") { header(HttpHeaders.Authorization, "Bearer someone-else") }
            assertEquals(HttpStatusCode.OK, other.status)
        }

    @Test
    fun loginIsLimitedPerClientIpTakenFromTheTrustedProxyHop() =
        testApplication {
            val repository = CountingRepository()
            application {
                configureSerialization()
                configureRequestLimits(RateLimitService(repository), trustedProxyHops = 1)
                routing { post("/v1/auth/email/login") { call.respond("ok") } }
            }

            // The client forges the left-most entry; the proxy appended the real address last.
            repeat(100) {
                client.post("/v1/auth/email/login") { header(HttpHeaders.XForwardedFor, "1.1.1.$it, 203.0.113.7") }
            }
            val limited = client.post("/v1/auth/email/login") { header(HttpHeaders.XForwardedFor, "9.9.9.9, 203.0.113.7") }
            assertEquals(HttpStatusCode.TooManyRequests, limited.status)
            assertNotNull(repository.counts.keys.singleOrNull { it.contains("auth_login_ip") }, "one IP counter, not one per forged entry")
        }

    /** Redis is down: every call fails, and each one is counted so a test can see how often it is tried. */
    private class DeadRepository : RateLimitRepository {
        var calls = 0

        override suspend fun increment(
            key: String,
            windowSeconds: Long,
        ): RateLimitCounter {
            calls += 1
            error("redis down")
        }

        override suspend fun current(key: String): RateLimitCounter? {
            calls += 1
            error("redis down")
        }
    }

    @Test
    fun aRedisOutageKeepsThePerIpSignInLimitInProcessAndWaitsOnRedisOncePerRequest() =
        testApplication {
            // SEC-6 (#55): the per-IP sign-in rule used to fail open with the global ceilings.
            val repository = DeadRepository()
            val service = RateLimitService(repository)
            application {
                configureSerialization()
                configureRequestLimits(service, trustedProxyHops = 1)
                routing {
                    post("/v1/auth/email/login") { call.respond("ok") }
                    get("/v1/grid") { call.respond("ok") }
                }
            }

            repeat(100) {
                val ok = client.post("/v1/auth/email/login") { header(HttpHeaders.XForwardedFor, "203.0.113.7") }
                assertEquals(HttpStatusCode.OK, ok.status)
            }
            assertEquals(100, repository.calls, "one Redis attempt per request, then in-process only")
            // SEC-6 review: the request-level fallback shows on /metrics like the service-level one.
            assertTrue(service.outageFallback.active)
            assertEquals(100, service.outageFallback.fallbackChecks)
            val limited = client.post("/v1/auth/email/login") { header(HttpHeaders.XForwardedFor, "203.0.113.7") }
            assertEquals(HttpStatusCode.TooManyRequests, limited.status)
            // Another address keeps its own budget; unlimited routes still fail open.
            val otherAddress = client.post("/v1/auth/email/login") { header(HttpHeaders.XForwardedFor, "198.51.100.9") }
            assertEquals(HttpStatusCode.OK, otherAddress.status)
            assertEquals(HttpStatusCode.OK, client.get("/v1/grid") { header(HttpHeaders.XForwardedFor, "203.0.113.7") }.status)
        }

    @Test
    fun aRequestLevelOutageEndsAtTheNextRedisAnswerAndDropsItsInProcessCounters() =
        testApplication {
            // SEC-6 review: the ceiling check fails first, so no fallback-enabled check ever saw Redis fail.
            val repository = FlakyRepository()
            val service = RateLimitService(repository)
            application {
                configureSerialization()
                configureRequestLimits(service, trustedProxyHops = 1)
                routing {
                    post("/v1/auth/email/login") { call.respond("ok") }
                    get("/v1/grid") { call.respond("ok") }
                }
            }

            repository.down = true
            assertEquals(HttpStatusCode.OK, client.post("/v1/auth/email/login") { header(HttpHeaders.XForwardedFor, "203.0.113.7") }.status)
            assertTrue(service.outageFallback.active)
            assertEquals(1, service.outageFallback.repository.size())

            repository.down = false
            assertEquals(HttpStatusCode.OK, client.get("/v1/grid") { header(HttpHeaders.XForwardedFor, "198.51.100.9") }.status)
            assertFalse(service.outageFallback.active)
            assertEquals(0, service.outageFallback.repository.size(), "in-process counters don't outlive the outage")
        }

    /** Redis that never answers: every call suspends until the service's timeout cancels it. */
    private class HungRepository : RateLimitRepository {
        var calls = 0

        override suspend fun increment(
            key: String,
            windowSeconds: Long,
        ): RateLimitCounter {
            calls += 1
            awaitCancellation()
        }

        override suspend fun current(key: String): RateLimitCounter? {
            calls += 1
            awaitCancellation()
        }
    }

    @Test
    fun aHungRedisIsWaitedOnOnceAndOnlyUntilTheTimeout() =
        testApplication {
            // SEC-6 review: a Redis that stops answering (failover) must not hold sign-in for Lettuce's 60 s.
            val repository = HungRepository()
            val service = RateLimitService(repository, redisCallTimeout = 50.milliseconds)
            application {
                configureSerialization()
                configureRequestLimits(service, trustedProxyHops = 1)
                routing { post("/v1/auth/email/login") { call.respond("ok") } }
            }

            repeat(3) {
                val ok = client.post("/v1/auth/email/login") { header(HttpHeaders.XForwardedFor, "203.0.113.7") }
                assertEquals(HttpStatusCode.OK, ok.status)
            }
            assertEquals(3, repository.calls, "one bounded Redis wait per request, then in-process")
            assertEquals(3, service.outageFallback.fallbackChecks)
        }

    /** Redis that can go down and come back: counts like [CountingRepository] while up. */
    private class FlakyRepository : RateLimitRepository {
        var down = false
        private val counting = CountingRepository()

        override suspend fun increment(
            key: String,
            windowSeconds: Long,
        ): RateLimitCounter {
            check(!down) { "redis down" }
            return counting.increment(key, windowSeconds)
        }

        override suspend fun current(key: String): RateLimitCounter? {
            check(!down) { "redis down" }
            return counting.current(key)
        }
    }

    @Test
    fun afterAnOutageEndsTheGlobalCeilingsAreEnforcedThroughRedisAgain() =
        testApplication {
            // SEC-6 review: the outage flag outlives the outage until a fallback-enabled check clears it,
            // so a ceiling check must never read it as "Redis is down".
            val repository = FlakyRepository()
            val service = RateLimitService(repository)
            application {
                configureSerialization()
                configureRequestLimits(service, trustedProxyHops = 1)
                routing {
                    post("/v1/auth/email/login") { call.respond("ok") }
                    get("/v1/grid") { call.respond("ok") }
                }
            }

            // An outage seen by a sign-in check (AuthRateLimitGuard uses the fallback) leaves the flag set.
            repository.down = true
            service.checkSubject("ip:203.0.113.7", RateLimitedAction.AUTH_LOGIN_FAILURE, fallbackOnOutage = true)
            client.post("/v1/auth/email/login") { header(HttpHeaders.XForwardedFor, "203.0.113.7") }
            assertTrue(service.outageFallback.active)
            repository.down = false

            repeat(120) {
                assertEquals(HttpStatusCode.OK, client.get("/v1/grid") { header(HttpHeaders.XForwardedFor, "198.51.100.9") }.status)
            }
            val limited = client.get("/v1/grid") { header(HttpHeaders.XForwardedFor, "198.51.100.9") }
            assertEquals(HttpStatusCode.TooManyRequests, limited.status, "the anonymous ceiling counts in Redis again")
        }

    @Test
    fun loginRulesStillApplyThroughDoubledSlashesEncodedLettersAndTrailingSlashes() =
        testApplication {
            val repository = CountingRepository()
            application {
                configureSerialization()
                configureRequestLimits(RateLimitService(repository), trustedProxyHops = 1, globalCeilings = false)
                routing { post("/v1/auth/email/login") { call.respond("ok") } }
            }

            // SEC-1: every spelling the router sends to the login handler spends the same budget.
            // Absolute URLs, so a leading "//" isn't read as a host.
            val spellings =
                listOf(
                    "/v1/auth/email/login",
                    "//v1/auth/email/login",
                    "/v1//auth/email/login",
                    "/v1/auth/email/%6Cogin",
                    "/v1/auth/email/login/",
                ).map { "http://localhost$it" }
            repeat(100) { index ->
                client.post(spellings[index % spellings.size]) { header(HttpHeaders.XForwardedFor, "203.0.113.70") }
            }
            spellings.forEach { spelling ->
                val limited = client.post(spelling) { header(HttpHeaders.XForwardedFor, "203.0.113.70") }
                assertEquals(HttpStatusCode.TooManyRequests, limited.status, spelling)
            }
            assertEquals(1, repository.counts.keys.count { it.contains("auth_login_ip") })
        }

    @Test
    fun routerPathMatchesHowKtorResolvesSegments() {
        assertEquals("/v1/auth/email/login", rateLimitPath("//v1/auth/email/login"))
        assertEquals("/v1/auth/email/login", rateLimitPath("/v1/auth//email/login/"))
        assertEquals("/v1/auth/email/login", rateLimitPath("/v1/auth/email/%6c%6F%67in"))
        // An encoded slash is part of one segment (the router hands it to `{id}` whole), so it stays one.
        assertEquals("/v1/profiles/a%2Fb", rateLimitPath("/v1/profiles/a%2Fb"))
        assertTrue(REQUEST_LIMIT_RULES.any { it.matches(io.ktor.http.HttpMethod.Get, rateLimitPath("/v1/profiles/a%2Fb")) })
        // ...and doesn't fake a route of its own.
        assertEquals("/v1%2Fauth/email/login", rateLimitPath("/v1%2Fauth/email/login"))
        assertEquals("/", rateLimitPath("/"))
        assertEquals("/", rateLimitPath("//"))
        // Undecodable: left alone (the router answers 400).
        assertEquals("/v1/bad%zz", rateLimitPath("/v1/bad%zz"))
    }

    @Test
    fun anIpv6ClientIsOneBudgetAcrossItsWholeSlash64() =
        testApplication {
            application {
                configureSerialization()
                configureRequestLimits(RateLimitService(CountingRepository()), trustedProxyHops = 1, globalCeilings = false)
                routing { post("/v1/auth/password/reset") { call.respond("ok") } }
            }

            // A new source address per guess inside one /64 is still one client.
            repeat(30) { index ->
                val ok = client.post("/v1/auth/password/reset") { header(HttpHeaders.XForwardedFor, "2001:db8:5:6:${index.toString(16)}::1") }
                assertEquals(HttpStatusCode.OK, ok.status)
            }
            val limited = client.post("/v1/auth/password/reset") { header(HttpHeaders.XForwardedFor, "2001:db8:5:6:ffff:1:2:3") }
            assertEquals(HttpStatusCode.TooManyRequests, limited.status)
            // Another /64, and IPv4 per address, are their own clients.
            assertEquals(HttpStatusCode.OK, client.post("/v1/auth/password/reset") { header(HttpHeaders.XForwardedFor, "2001:db8:5:7::1") }.status)
            assertEquals(HttpStatusCode.OK, client.post("/v1/auth/password/reset") { header(HttpHeaders.XForwardedFor, "198.51.100.77") }.status)
        }

    @Test
    fun aJunkBearerTokenGetsTheAnonymousCeilingNotTheSignedInOne() =
        testApplication {
            application {
                configureSerialization()
                configureRequestLimits(RateLimitService(CountingRepository()), trustedProxyHops = 1, resolveUserId = { null })
                routing { get("/v1/anything") { call.respond("ok") } }
            }

            repeat(120) {
                client.get("/v1/anything") {
                    header(HttpHeaders.Authorization, "Bearer junk-$it")
                    header(HttpHeaders.XForwardedFor, "198.51.100.40")
                }
            }
            val limited =
                client.get("/v1/anything") {
                    header(HttpHeaders.Authorization, "Bearer more-junk")
                    header(HttpHeaders.XForwardedFor, "198.51.100.40")
                }
            assertEquals(HttpStatusCode.TooManyRequests, limited.status)
        }

    @Test
    fun refreshIsNeverHeldByTheAnonymousCeilingButStillCountsPerIp() =
        testApplication {
            val repository = CountingRepository()
            application {
                configureSerialization()
                configureRequestLimits(RateLimitService(repository), trustedProxyHops = 1, resolveUserId = { null })
                routing {
                    post("/v1/auth/refresh") { call.respond("ok") }
                    get("/v1/anything") { call.respond("ok") }
                }
            }

            // SEC-1 review: a crowd behind one NAT filling the anonymous ceiling must still be able to
            // refresh; refresh has its own AUTH_REFRESH budget in the service.
            repeat(120) { client.get("/v1/anything") { header(HttpHeaders.XForwardedFor, "198.51.100.41") } }
            assertEquals(HttpStatusCode.TooManyRequests, client.get("/v1/anything") { header(HttpHeaders.XForwardedFor, "198.51.100.41") }.status)
            repeat(5) {
                assertEquals(HttpStatusCode.OK, client.post("/v1/auth/refresh") { header(HttpHeaders.XForwardedFor, "198.51.100.41") }.status)
            }
            // GLOBAL_IP still sees every refresh.
            assertTrue(repository.counts.keys.any { it.contains("global_ip") })
        }

    @Test
    fun oversizedBodiesAreRefusedButMediaUploadsAndUnlistedRoutesPass() =
        testApplication {
            application {
                configureSerialization()
                configureRequestLimits(RateLimitService(CountingRepository()), maxBodyBytes = 16)
                routing {
                    post("/v1/profile") { call.respond("ok") }
                    post("/v1/media/uploads/local/abc") { call.respond("ok") }
                    get("/v1/grid") { call.respond("ok") }
                }
            }

            assertEquals(HttpStatusCode.PayloadTooLarge, client.post("/v1/profile") { setBody("x".repeat(64)) }.status)
            assertEquals(HttpStatusCode.OK, client.post("/v1/media/uploads/local/abc") { setBody("x".repeat(64)) }.status)
            assertEquals(HttpStatusCode.OK, client.get("/v1/grid").status)
        }

    /** A body sent chunked, with no Content-Length header for the cap to look at. */
    private fun chunkedBody(text: String) =
        object : OutgoingContent.WriteChannelContent() {
            override val contentType = ContentType.Application.Json

            override suspend fun writeTo(channel: ByteWriteChannel) {
                channel.writeFully(text.toByteArray())
            }
        }

    @Serializable
    private data class NoteDto(
        val note: String,
    )

    @Test
    fun aChunkedBodyWithNoContentLengthIsCappedOnTheBytesActuallyRead() =
        testApplication {
            application {
                configureSerialization()
                configureStatusPages()
                configureRequestLimits(RateLimitService(CountingRepository()), maxBodyBytes = 64)
                routing { post("/v1/profile") { call.respond(call.receive<NoteDto>().note) } }
            }

            val oversized = client.post("/v1/profile") { setBody(chunkedBody("""{"note":"${"x".repeat(500)}"}""")) }
            assertEquals(null, oversized.request.headers[HttpHeaders.ContentLength])
            assertEquals(HttpStatusCode.PayloadTooLarge, oversized.status)
            assertTrue(oversized.bodyAsText().contains("PAYLOAD_TOO_LARGE"))

            val small = client.post("/v1/profile") { setBody(chunkedBody("""{"note":"hi"}""")) }
            assertEquals(HttpStatusCode.OK, small.status)
        }

    @Test
    fun authenticatedRulesFollowTheUserAcrossSignInsNotTheSession() =
        testApplication {
            val sameUser = UUID.randomUUID()
            application {
                configureSerialization()
                configureRequestLimits(RateLimitService(CountingRepository()), resolveUserId = { token -> sameUser.takeIf { token.startsWith("alex-") } })
                routing { post("/v1/messages/threads/{id}/messages") { call.respond("sent") } }
            }

            // Spread over many threads so only the account-wide budget is in play.
            repeat(600) { index ->
                client.post("/v1/messages/threads/t$index/messages") { header(HttpHeaders.Authorization, "Bearer alex-session-1") }
            }
            // Signing in again (a new session token) must not hand out a fresh budget.
            val again = client.post("/v1/messages/threads/new/messages") { header(HttpHeaders.Authorization, "Bearer alex-session-2") }
            assertEquals(HttpStatusCode.TooManyRequests, again.status)
        }

    @Test
    fun oneSenderHasATighterBudgetInEachConversation() =
        testApplication {
            application {
                configureSerialization()
                configureRequestLimits(RateLimitService(CountingRepository()), resolveUserId = { UUID.nameUUIDFromBytes(it.toByteArray()) })
                routing {
                    post("/v1/messages/threads/{id}/messages") { call.respond("sent") }
                    post("/v1/messages/threads/{id}/media") { call.respond("sent") }
                }
            }

            suspend fun send(
                thread: String,
                kind: String = "messages",
                token: String = "flooder",
            ) = client.post("/v1/messages/threads/$thread/$kind") { header(HttpHeaders.Authorization, "Bearer $token") }

            repeat(90) { assertEquals(HttpStatusCode.OK, send("target").status) }
            repeat(90) { assertEquals(HttpStatusCode.OK, send("target", kind = "media").status) }
            assertEquals(HttpStatusCode.TooManyRequests, send("target").status, "text and media share the conversation budget")
            assertEquals(HttpStatusCode.OK, send("another").status, "other conversations are unaffected")
            assertEquals(HttpStatusCode.OK, send("target", token = "the-other-member").status, "so is the other member")
        }

    @Test
    fun profileFetchesAndLocationUpdatesFollowTheUserAcrossSessions() =
        testApplication {
            val alex = UUID.randomUUID()
            application {
                configureSerialization()
                configureRequestLimits(
                    RateLimitService(CountingRepository()),
                    resolveUserId = { token -> alex.takeIf { token.startsWith("alex-") } },
                    globalCeilings = false,
                )
                routing {
                    get("/v1/profiles/{id}") { call.respond("profile") }
                    post("/v1/location/current") { call.respond("ok") }
                }
            }

            repeat(300) { index ->
                assertEquals(HttpStatusCode.OK, client.get("/v1/profiles/p$index") { header(HttpHeaders.Authorization, "Bearer alex-session-${index % 3}") }.status)
            }
            assertEquals(HttpStatusCode.TooManyRequests, client.get("/v1/profiles/next") { header(HttpHeaders.Authorization, "Bearer alex-session-new") }.status)

            repeat(360) { index ->
                assertEquals(HttpStatusCode.OK, client.post("/v1/location/current") { header(HttpHeaders.Authorization, "Bearer alex-session-${index % 2}") }.status)
            }
            assertEquals(HttpStatusCode.TooManyRequests, client.post("/v1/location/current") { header(HttpHeaders.Authorization, "Bearer alex-session-new") }.status)
        }

    @Test
    fun viewOnceOpensHaveTheirOwnPerUserBudgetCountedBeforeTheRoute() =
        testApplication {
            var routeRuns = 0
            application {
                configureSerialization()
                configureRequestLimits(
                    RateLimitService(CountingRepository()),
                    resolveUserId = { token -> UUID.nameUUIDFromBytes(token.toByteArray()) },
                    globalCeilings = false,
                )
                routing {
                    post("/v1/messages/{id}/view-once/open") {
                        routeRuns += 1
                        call.respond("bytes")
                    }
                }
            }

            // MC-VO: each open reads a whole photo; one user's opens are capped across photos.
            repeat(120) { index ->
                val ok = client.post("/v1/messages/m$index/view-once/open") { header(HttpHeaders.Authorization, "Bearer opener") }
                assertEquals(HttpStatusCode.OK, ok.status)
            }
            val limited = client.post("/v1/messages/next/view-once/open") { header(HttpHeaders.Authorization, "Bearer opener") }
            assertEquals(HttpStatusCode.TooManyRequests, limited.status)
            assertEquals(120, routeRuns, "a refused open never reaches the route, so nothing is read")
            val other = client.post("/v1/messages/next/view-once/open") { header(HttpHeaders.Authorization, "Bearer someone-else") }
            assertEquals(HttpStatusCode.OK, other.status)
        }

    @Test
    fun adminPersonLookupsArePerAddressSoALeakedTokenCantCrawlEveryone() =
        testApplication {
            application {
                configureSerialization()
                // Ceilings off so only the lookup rule is in play.
                configureRequestLimits(RateLimitService(CountingRepository()), trustedProxyHops = 1, globalCeilings = false)
                routing { get("/v1/admin/users/{id}") { call.respond("ok") } }
            }

            repeat(300) { index ->
                assertEquals(HttpStatusCode.OK, client.get("/v1/admin/users/u$index") { header(HttpHeaders.XForwardedFor, "192.0.2.1") }.status)
            }
            assertEquals(HttpStatusCode.TooManyRequests, client.get("/v1/admin/users/next") { header(HttpHeaders.XForwardedFor, "192.0.2.1") }.status)
            assertEquals(HttpStatusCode.OK, client.get("/v1/admin/users/next") { header(HttpHeaders.XForwardedFor, "192.0.2.2") }.status)
        }

    @Test
    fun anonymousTrafficFromOneAddressHitsAGlobalCeiling() =
        testApplication {
            application {
                configureSerialization()
                configureRequestLimits(RateLimitService(CountingRepository()), trustedProxyHops = 1)
                routing {
                    get("/v1/anything") { call.respond("ok") }
                    get("/health") { call.respond("ok") }
                    get("/health/deep") { call.respond("ok") }
                }
            }

            repeat(120) {
                assertEquals(HttpStatusCode.OK, client.get("/v1/anything") { header(HttpHeaders.XForwardedFor, "198.51.100.4") }.status)
            }
            assertEquals(HttpStatusCode.TooManyRequests, client.get("/v1/anything") { header(HttpHeaders.XForwardedFor, "198.51.100.4") }.status)
            assertEquals(HttpStatusCode.OK, client.get("/v1/anything") { header(HttpHeaders.XForwardedFor, "198.51.100.5") }.status)
            assertEquals(HttpStatusCode.OK, client.get("/health") { header(HttpHeaders.XForwardedFor, "198.51.100.4") }.status, "probes are exempt")
            // SEC-2: only the plain probe is exempt; /health/deep touches Postgres and Redis.
            assertEquals(
                HttpStatusCode.TooManyRequests,
                client.get("/health/deep") { header(HttpHeaders.XForwardedFor, "198.51.100.4") }.status,
                "the deep check is under the anonymous ceiling",
            )
        }

    @Test
    fun theAdminEntitlementListingIsAPersonLookup() {
        // SEC-2: the per-user entitlement history takes the same per-IP budget as the support view.
        assertTrue(
            REQUEST_LIMIT_RULES.any {
                it.action == RateLimitedAction.ADMIN_PERSON_LOOKUP &&
                    it.keyBy == LimitKey.CLIENT_IP &&
                    it.matches(io.ktor.http.HttpMethod.Get, "/v1/admin/subscriptions/users/abc/entitlements")
            },
        )
    }

    @Test
    fun theManualPlayStoreSyncGetsAFewCallsAnHourPerAddress() =
        testApplication {
            // SEC-2: each manual sync spends Google Play API quota, so one address gets a few an hour.
            application {
                configureSerialization()
                configureRequestLimits(RateLimitService(CountingRepository()), trustedProxyHops = 1, globalCeilings = false)
                routing { post("/v1/admin/subscriptions/play-store/sync") { call.respond("ok") } }
            }

            repeat(6) {
                assertEquals(
                    HttpStatusCode.OK,
                    client.post("/v1/admin/subscriptions/play-store/sync") { header(HttpHeaders.XForwardedFor, "192.0.2.1") }.status,
                )
            }
            assertEquals(
                HttpStatusCode.TooManyRequests,
                client.post("/v1/admin/subscriptions/play-store/sync") { header(HttpHeaders.XForwardedFor, "192.0.2.1") }.status,
            )
            assertEquals(
                HttpStatusCode.OK,
                client.post("/v1/admin/subscriptions/play-store/sync") { header(HttpHeaders.XForwardedFor, "192.0.2.2") }.status,
            )
        }

    @Test
    fun signedInTrafficHitsAPerUserCeilingAndAPerAddressCeiling() =
        testApplication {
            application {
                configureSerialization()
                configureRequestLimits(RateLimitService(CountingRepository()), trustedProxyHops = 1, resolveUserId = { token -> UUID.nameUUIDFromBytes(token.toByteArray()) })
                routing { get("/v1/anything") { call.respond("ok") } }
            }

            repeat(600) {
                client.get("/v1/anything") {
                    header(HttpHeaders.Authorization, "Bearer busy")
                    header(HttpHeaders.XForwardedFor, "203.0.113.9")
                }
            }
            val busy =
                client.get("/v1/anything") {
                    header(HttpHeaders.Authorization, "Bearer busy")
                    header(HttpHeaders.XForwardedFor, "203.0.113.10")
                }
            assertEquals(HttpStatusCode.TooManyRequests, busy.status, "per user, whatever the address")

            // Many signed-in users behind one address share a much larger per-address ceiling.
            repeat(600) { index ->
                client.get("/v1/anything") {
                    header(HttpHeaders.Authorization, "Bearer user-$index")
                    header(HttpHeaders.XForwardedFor, "203.0.113.9")
                }
            }
            val crowded =
                client.get("/v1/anything") {
                    header(HttpHeaders.Authorization, "Bearer fresh")
                    header(HttpHeaders.XForwardedFor, "203.0.113.9")
                }
            assertEquals(HttpStatusCode.TooManyRequests, crowded.status)
        }
}
