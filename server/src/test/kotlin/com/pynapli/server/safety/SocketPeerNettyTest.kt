package com.pynapli.server.safety

import com.pynapli.server.testsupport.CountingRateLimitRepository
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * SEC-6 review: every other rate-limit test runs on the in-process test engine, where [socketPeerIp]
 * falls back to `request.local.remoteAddress`. This one serves over a real Netty socket on 127.0.0.1,
 * so a change that stops [socketPeerIp] finding the Netty request (from an application plugin's call or
 * a route handler's RoutingCall) fails here instead of silently going back to a host name.
 */
class SocketPeerNettyTest {
    @Test
    fun underNettyThePeerIsTheSocketAddressInPluginsAndRouteHandlersAndKeysTheIpLimits() {
        val repository = CountingRateLimitRepository()
        val seenByPlugin = AtomicReference<String>()
        val loopback = InetAddress.getByName("127.0.0.1")
        val port = ServerSocket(0, 0, loopback).use { it.localPort }
        val server =
            embeddedServer(Netty, port = port, host = "127.0.0.1") {
                install(
                    createApplicationPlugin("PeerProbe") {
                        onCall { call -> seenByPlugin.set("${call.socketPeerIp()}|${call.isNettyCall()}") }
                    },
                )
                configureRequestLimits(RateLimitService(repository), trustedProxyHops = 0)
                routing {
                    get("/peer") { call.respondText("${call.socketPeerIp()}|${call.isNettyCall()}") }
                    post("/v1/auth/email/login") { call.respondText("ok") }
                }
            }.start(wait = false)
        try {
            val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
            val peerRequest = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/peer")).GET().build()
            val peer = client.send(peerRequest, HttpResponse.BodyHandlers.ofString())
            assertEquals("127.0.0.1|true", peer.body(), "a route handler's RoutingCall reaches the Netty socket")
            assertEquals("127.0.0.1|true", seenByPlugin.get(), "an application plugin's call reaches the Netty socket")

            val login =
                HttpRequest
                    .newBuilder(URI("http://127.0.0.1:$port/v1/auth/email/login"))
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build()
            assertEquals(200, client.send(login, HttpResponse.BodyHandlers.ofString()).statusCode())
            // The key the same subject gets from a fresh service: the hash is the service's own business.
            val reference = CountingRateLimitRepository()
            runBlocking { RateLimitService(reference).checkSubject("ip:127.0.0.1", RateLimitedAction.AUTH_LOGIN_IP) }
            val expectedKey = reference.counts.keys.single()
            assertTrue(expectedKey in repository.counts.keys, "the per-IP sign-in limit is keyed by the socket's address")
        } finally {
            server.stop(gracePeriodMillis = 0, timeoutMillis = 1_000)
        }
    }

    @Test
    fun everyForwardedForLineCountsSoAProxysSeparateLineIsTheOneTrusted() {
        // SEC-6 review: reading only the first line let a client's own forged line pick its address. Over
        // a real socket, because Ktor's test client folds repeated header values into one line.
        val loopback = InetAddress.getByName("127.0.0.1")
        val port = ServerSocket(0, 0, loopback).use { it.localPort }
        val server =
            embeddedServer(Netty, port = port, host = "127.0.0.1") {
                routing {
                    get("/client-ip") {
                        val lines =
                            call.request.headers
                                .getAll("X-Forwarded-For")
                                .orEmpty()
                                .size
                        call.respondText("${call.clientIp(trustedProxyHops = 1)}|$lines")
                    }
                }
            }.start(wait = false)
        try {
            val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
            val request =
                HttpRequest
                    .newBuilder(URI("http://127.0.0.1:$port/client-ip"))
                    .header("X-Forwarded-For", "1.2.3.4")
                    .header("X-Forwarded-For", "203.0.113.7")
                    .GET()
                    .build()
            val answer = client.send(request, HttpResponse.BodyHandlers.ofString()).body()
            assertEquals("203.0.113.7|2", answer, "the proxy's own line, the last entry across both lines")
        } finally {
            server.stop(gracePeriodMillis = 0, timeoutMillis = 1_000)
        }
    }
}
