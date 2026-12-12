package com.pynapli.server.auth

import com.pynapli.server.safety.clientIp
import com.pynapli.shared.network.dto.DevSignupCodeDto
import com.pynapli.shared.network.dto.DevSignupCodeRequestDto
import com.pynapli.shared.network.dto.EmailSignupCodeResentDto
import com.pynapli.shared.network.dto.EmailSignupRequestDto
import com.pynapli.shared.network.dto.EmailSignupResendRequestDto
import com.pynapli.shared.network.dto.EmailSignupVerifyRequestDto
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.netty.NettyApplicationRequest
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.RoutingPipelineCall
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import java.net.InetSocketAddress

/**
 * Email sign-up (ONBOARDING_AUTH_SPEC, "Membership privacy"). The sign-up and resend answers are
 * the same for every syntactically valid request, whether or not the address has an account; the
 * session only comes from verify.
 *
 * [devMailbox] turns on two local-development-only helpers under `/v1/dev/auth/...` (create a
 * verified account at once; read the last code the local file mailer "sent"). The caller passes it
 * only when PYNAPLI_DEV_SIGNUP_SHORTCUTS_ENABLED=true (off by default), PYNAPLI_ENV is local and the
 * local file mailer is wired; startup validation refuses the flag in production-like environments.
 * Even then they answer 404 to anything but a direct loopback request ([isDirectLoopbackRequest]),
 * so a tunnel or proxy in front of a local server never reaches them.
 */
fun Application.configureEmailSignupRoutes(
    signupService: EmailSignupService,
    trustedProxyHops: Int = 1,
    devMailbox: LocalFileSignupMailer? = null,
) {
    routing {
        post("/v1/auth/email/signup") {
            val request = call.receive<EmailSignupRequestDto>()
            call.respond(
                HttpStatusCode.Accepted,
                signupService.startSignup(
                    email = request.email,
                    password = request.password,
                    birthdate = request.birthdate,
                    confirmedAdult = request.confirmedAdult,
                    acceptedTerms = request.acceptedTerms,
                    acceptedPrivacy = request.acceptedPrivacy,
                    deviceId = request.deviceId,
                    clientIp = call.clientIp(trustedProxyHops),
                ),
            )
        }

        post("/v1/auth/email/signup/resend") {
            val request = call.receive<EmailSignupResendRequestDto>()
            signupService.resendCode(
                email = request.email,
                signupToken = request.signupToken,
                deviceId = request.deviceId,
                clientIp = call.clientIp(trustedProxyHops),
            )
            call.respond(HttpStatusCode.Accepted, EmailSignupCodeResentDto(sent = true))
        }

        post("/v1/auth/email/signup/verify") {
            val request = call.receive<EmailSignupVerifyRequestDto>()
            call.respond(
                signupService.verify(
                    email = request.email,
                    code = request.code,
                    signupToken = request.signupToken,
                    deviceId = request.deviceId,
                    platform = request.platform,
                    appVersion = request.appVersion,
                    clientIp = call.clientIp(trustedProxyHops),
                ),
            )
        }

        devMailbox?.let { mailbox ->
            // Seeds and load tests: a verified account at once, through the same account-creation
            // function as verify. 409 EMAIL_ALREADY_EXISTS for an existing address (local only).
            post("/v1/dev/auth/email/signup") {
                if (!call.isDirectLoopbackRequest()) {
                    call.respond(HttpStatusCode.NotFound)
                    return@post
                }
                val request = call.receive<EmailSignupRequestDto>()
                call.respond(
                    signupService.createVerifiedAccountForLocalDev(
                        email = request.email,
                        password = request.password,
                        birthdate = request.birthdate,
                        confirmedAdult = request.confirmedAdult,
                        acceptedTerms = request.acceptedTerms,
                        acceptedPrivacy = request.acceptedPrivacy,
                        deviceId = request.deviceId,
                        platform = request.platform,
                        appVersion = request.appVersion,
                    ),
                )
            }

            // UI QA (scripts/android-onboarding-qa.ps1): the code a developer would read in
            // .pynapli-local-mail/signup-codes.txt, without depending on the server's working directory.
            // Codes only: it never says whether an address got the "already registered" notice.
            post("/v1/dev/auth/email/signup/latest-code") {
                if (!call.isDirectLoopbackRequest()) {
                    call.respond(HttpStatusCode.NotFound)
                    return@post
                }
                val request = call.receive<DevSignupCodeRequestDto>()
                call.respond(DevSignupCodeDto(code = mailbox.latestCodeFor(request.email)))
            }
        }
    }
}

/**
 * The dev routes serve only a request made on this machine, straight to the server: the socket peer
 * is a loopback address AND the request carries no proxy or tunnel header. A tunnel (cloudflared
 * runs on this machine, so its peer IS loopback) or any reverse proxy adds forwarding headers, so its
 * requests are refused even though they arrive from 127.0.0.1. The peer is the socket address, never
 * a header, so it can't be spoofed; a client could only add headers, which makes it more likely to
 * be refused, never less.
 */
internal fun ApplicationCall.isDirectLoopbackRequest(): Boolean {
    val socketPeerIsLoopback = socketPeerIsLoopback()
    if (socketPeerIsLoopback != null) {
        return socketPeerIsLoopback && hasNoForwardingHeaders(request.headers.names())
    }
    return isDirectLoopbackRequest(
        remoteAddress = request.local.remoteAddress,
        headerNames = request.headers.names(),
    )
}

/**
 * The socket peer's raw address under Netty, or null on another engine (the in-process test engine).
 * `request.local.remoteAddress` is `InetSocketAddress.hostString`, which turns into a host NAME once
 * anything has reverse-resolved the peer: "kubernetes.docker.internal" for 127.0.0.1 on a machine with
 * Docker Desktop's hosts entry, and whatever a remote attacker's own PTR record says ("localhost") for
 * theirs. So the Netty path checks the address bytes and never a name.
 */
private fun ApplicationCall.socketPeerIsLoopback(): Boolean? {
    val engineRequest =
        when (this) {
            is RoutingCall -> pipelineCall.engineCall.request
            is RoutingPipelineCall -> engineCall.request
            else -> request
        }
    val nettyRequest = engineRequest as? NettyApplicationRequest ?: return null
    val address = (nettyRequest.context.channel().remoteAddress() as? InetSocketAddress)?.address ?: return false
    return address.isLoopbackAddress
}

internal fun isDirectLoopbackRequest(
    remoteAddress: String,
    headerNames: Collection<String>,
): Boolean {
    // An IPv6 peer may carry a zone ("::1%0", "0:0:0:0:0:0:0:1%lo"); the zone never makes a
    // non-loopback address loopback, so dropping it only stops a real loopback peer being refused.
    val peer =
        remoteAddress
            .trim()
            .removePrefix("/")
            .removePrefix("[")
            .substringBefore("]")
            .substringBefore('%')
            .lowercase()
    if (peer !in LOOPBACK_PEERS && !isIpv4Loopback(peer)) return false
    return hasNoForwardingHeaders(headerNames)
}

private fun hasNoForwardingHeaders(headerNames: Collection<String>): Boolean =
    headerNames.none { name ->
        val header = name.lowercase()
        header in FORWARDING_HEADERS || FORWARDING_HEADER_PREFIXES.any { header.startsWith(it) }
    }

// "localhost" is what Ktor's in-process test engine reports for its own (loopback) peer.
private val LOOPBACK_PEERS = setOf("127.0.0.1", "::1", "0:0:0:0:0:0:0:1", "localhost")

// 127.0.0.0/8, as four decimal octets only (so "127.evil.example" is not loopback).
private fun isIpv4Loopback(peer: String): Boolean {
    val octets = peer.split('.')
    return octets.size == 4 && octets[0] == "127" && octets.all { octet -> octet.toIntOrNull()?.let { it in 0..255 } == true }
}

private val FORWARDING_HEADERS =
    setOf(
        "forwarded",
        "via",
        "x-real-ip",
        "true-client-ip",
        "x-client-ip",
        "x-cluster-client-ip",
        "fly-client-ip",
        "fastly-client-ip",
        "cdn-loop",
        "x-original-forwarded-for",
    )

// x-forwarded-for/-host/-proto/-port, and Cloudflare's cf-connecting-ip, cf-ray, cf-visitor, cf-ipcountry...
private val FORWARDING_HEADER_PREFIXES = listOf("x-forwarded-", "cf-")
