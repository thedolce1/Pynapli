package com.pynapli.server.safety

import com.pynapli.server.auth.bearerTokenOrNull
import com.pynapli.server.auth.security.Sha256
import com.pynapli.server.plugins.userSafeMessage
import com.pynapli.shared.network.dto.ApiErrorDto
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.decodeURLPart
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.hooks.ReceiveRequestBytes
import io.ktor.server.application.install
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.util.AttributeKey
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writer
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import java.util.UUID

/**
 * Request-level abuse limits, on top of the per-feature limits services apply themselves.
 *
 * Counters live in Redis (via [RateLimitService]), so every replica shares them. Each request is
 * checked against:
 * - global ceilings (abuse-level, per minute): every request per client IP, requests with no bearer
 *   live session per client IP (a missing or junk bearer token alike), and every signed-in request
 *   per user. "Client IP" is [clientNetwork] everywhere: IPv6 per /64, IPv4 per address;
 * - rules are matched against [rateLimitPath], the path as the router resolves it;
 * - every matching rule in [REQUEST_LIMIT_RULES]: signed-in rules are keyed by the user the bearer
 *   token belongs to ([resolveUserId]), so signing in again doesn't reset a budget; sign-in-type
 *   rules that run before there is a session are keyed by client IP.
 * Over any limit the request is answered 429 RATE_LIMITED with Retry-After and never reaches its
 * handler. Redis trouble must not take the API down: the global ceilings and per-user rules fail open,
 * but the per-client-IP rules (sign-in, sign-up codes, password reset, appeals) fall back to the
 * in-process [RateLimitOutageFallback] (SEC-6, #55), so an outage doesn't lift the guessing limits.
 * After the first Redis failure in a request, only those fallback checks still run.
 *
 * Also caps request bodies at [maxBodyBytes] (413), both by Content-Length and on the bytes actually
 * read, so a chunked or header-less body can't slip past. The local media upload carries image
 * bytes and is exempt. Every JSON body in the API is far below the cap.
 */
fun Application.configureRequestLimits(
    rateLimitService: RateLimitService,
    trustedProxyHops: Int = 1,
    maxBodyBytes: Long = DEFAULT_MAX_BODY_BYTES,
    // Local dev: every QA script and seed run shares 127.0.0.1, so per-IP rules would trip them.
    perIpLimits: Boolean = true,
    // The user behind a bearer token, or null when it isn't a live session. Null resolver (tests,
    // tools): rules fall back to a hash of the token.
    resolveUserId: (suspend (String) -> UUID?)? = null,
    // The global ceilings are abuse-level backstops, off with the per-IP rules in local dev.
    globalCeilings: Boolean = perIpLimits,
) {
    val logger = LoggerFactory.getLogger("RequestLimits")
    install(
        createApplicationPlugin("PynapliRequestLimits") {
            on(ReceiveRequestBytes) { call, body ->
                if (rateLimitPath(call.request.path()).startsWith(LOCAL_MEDIA_UPLOAD_PREFIX)) body else call.cappedAt(body, maxBodyBytes)
            }
            onCall { call ->
                // The path as the router sees it, so a doubled slash, a percent-encoded letter or a
                // trailing slash can't reach a handler while missing its rule (SEC-1).
                val path = rateLimitPath(call.request.path())
                val declaredLength = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                if (declaredLength != null && declaredLength > maxBodyBytes && !path.startsWith(LOCAL_MEDIA_UPLOAD_PREFIX)) {
                    call.respondLimit(HttpStatusCode.PayloadTooLarge, "PAYLOAD_TOO_LARGE", retryAfterSeconds = null)
                    return@onCall
                }
                val method = call.request.httpMethod
                val rules =
                    REQUEST_LIMIT_RULES.filter { it.matches(method, path) && (perIpLimits || it.keyBy != LimitKey.CLIENT_IP) }
                val ceilingsApply =
                    globalCeilings && path !in GLOBAL_CEILING_EXEMPT_PATHS && GLOBAL_CEILING_EXEMPT_PREFIXES.none { path.startsWith(it) }
                if (rules.isEmpty() && !ceilingsApply) return@onCall

                // IPv6 per /64, IPv4 per address (SEC-1): one host usually holds a whole /64.
                val ip = "ip:" + call.clientNetwork(trustedProxyHops)
                val token = call.bearerTokenOrNull()
                val caller =
                    when {
                        token == null -> ip
                        resolveUserId == null -> "session:" + Sha256.hash(token)
                        // A token that isn't a live session gets the address's budget, not a fresh one.
                        else -> runCatching { resolveUserId(token) }.getOrNull()?.let { "user:$it" } ?: ip
                    }

                // (subject, action, answered by the in-process fallback while Redis is down)
                val checks =
                    buildList {
                        if (ceilingsApply) {
                            add(Triple(ip, RateLimitedAction.GLOBAL_IP, false))
                            // A bearer that matches no session is anonymous traffic (SEC-1): a junk
                            // token must not lift the address to the signed-in ceiling. A genuine but
                            // expired one resolves to its member (resolveUserId). Refresh is never put on
                            // the anonymous ceiling (SEC-1 review): it carries no bearer, has its own
                            // AUTH_REFRESH budget, and a crowd resuming behind one NAT must still refresh.
                            when {
                                caller != ip -> add(Triple(caller, RateLimitedAction.GLOBAL_USER, false))
                                path != REFRESH_PATH -> add(Triple(ip, RateLimitedAction.GLOBAL_ANONYMOUS_IP, false))
                            }
                        }
                        rules.forEach { rule ->
                            val subject =
                                when (rule.keyBy) {
                                    LimitKey.USER -> caller
                                    LimitKey.CLIENT_IP -> ip
                                }
                            val keyed = rule.subjectSuffix(path)?.let { "$subject:$it" } ?: subject
                            add(Triple(keyed, rule.action, rule.keyBy == LimitKey.CLIENT_IP))
                        }
                    }
                var redisFailed = false
                for ((subject, action, fallbackOnOutage) in checks) {
                    // One Redis wait per request at most (each bounded by the service's timeout): after a
                    // failure only the fallback-backed checks run, and those go straight to the in-process
                    // limiter. Whether THIS request failed over comes from its own checks, never from the
                    // replica-wide outage flag, which other requests flip (SEC-6 review).
                    if (redisFailed && !fallbackOnOutage) continue
                    val decision =
                        runCatching {
                            if (redisFailed) {
                                rateLimitService.checkSubjectInProcess(subject, action)
                            } else {
                                val outcome = rateLimitService.checkSubjectReportingFallback(subject, action, fallbackOnOutage)
                                if (outcome.answeredInProcess) redisFailed = true
                                outcome.decision
                            }
                        }.onFailure { error ->
                            if (error is CancellationException) throw error
                            redisFailed = true
                            // A ceiling check has no fallback, but the outage still shows on /metrics and
                            // the next Redis answer clears what this request counts in-process.
                            rateLimitService.outageFallback.markUnavailable(error)
                            logger.warn("Request limit check failed for {}: {}", action, error.javaClass.simpleName)
                        }.getOrNull() ?: continue
                    if (!decision.allowed) {
                        call.respondLimit(HttpStatusCode.TooManyRequests, "RATE_LIMITED", retryAfterSeconds = decision.ttlSeconds.coerceAtLeast(1))
                        return@onCall
                    }
                }
            }
        },
    )
}

/** Set on a call whose body ran past the request cap; StatusPages answers it 413. */
val RequestBodyCapExceeded = AttributeKey<Boolean>("PynapliRequestBodyCapExceeded")

/** Passes [body] through, failing the read with [PayloadTooLargeException] once it exceeds [limit] bytes. */
private fun ApplicationCall.cappedAt(
    body: ByteReadChannel,
    limit: Long,
): ByteReadChannel =
    writer {
        val buffer = ByteArray(BODY_COPY_BUFFER_BYTES)
        var total = 0L
        while (true) {
            val read = body.readAvailable(buffer, 0, buffer.size)
            if (read == -1) break
            total += read
            if (total > limit) {
                // Marked before failing the read: however the reader reports the broken body, StatusPages
                // can tell it was the cap (the failure's cause chain isn't reliable across the channel).
                attributes.put(RequestBodyCapExceeded, true)
                throw PayloadTooLargeException(limit)
            }
            channel.writeFully(buffer, 0, read)
        }
    }.channel

/**
 * The client's IP. Behind Cloud Run / a load balancer the platform appends the address it saw to
 * X-Forwarded-For, so with [trustedProxyHops] trusted proxies the client is that many entries from
 * the end; anything further left was written by the client and can be forged. Without enough
 * entries (a direct connection, local dev, hops = 0) it is the socket peer's raw address
 * ([socketPeerIp]), never a reverse-resolved host name (SEC-6).
 *
 * Every X-Forwarded-For line counts, joined in order (RFC 9110 reads repeated lines as one list): a
 * proxy that adds its entry as a new line instead of appending to the client's must not leave the
 * hop count indexing into the client's own forged line (SEC-6 review).
 */
internal fun ApplicationCall.clientIp(trustedProxyHops: Int): String {
    val forwarded =
        request.headers
            .getAll(HttpHeaders.XForwardedFor)
            .orEmpty()
            .flatMap { it.split(',') }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    if (trustedProxyHops > 0 && forwarded.size >= trustedProxyHops) return forwarded[forwarded.size - trustedProxyHops]
    return socketPeerIp()
}

/**
 * The client's network as every per-client rate limit keys it: [rateLimitNetwork] of [clientIp], so
 * IPv6 is bucketed to its /64 and IPv4 stays per address. Use this, never the raw [clientIp], for a
 * rate-limit key.
 */
internal fun ApplicationCall.clientNetwork(trustedProxyHops: Int): String = rateLimitNetwork(clientIp(trustedProxyHops))

/**
 * The request path as Ktor's router resolves it (RoutingResolveContext.parse): empty segments (a
 * doubled or trailing slash) are dropped and each segment is percent-decoded on its own. A `/` that
 * was encoded inside a segment (`%2F`) stays escaped, so it is still one segment: the router hands it
 * to a `{id}` parameter whole, and an `[^/]+` rule must match it the same way. A path that doesn't
 * decode is returned unchanged (the router answers it 400).
 */
internal fun rateLimitPath(rawPath: String): String {
    val segments =
        rawPath
            .split('/')
            .filter { it.isNotEmpty() }
            .map { segment ->
                val decoded = runCatching { segment.decodeURLPart() }.getOrNull() ?: return rawPath
                decoded.replace("/", "%2F")
            }
    return "/" + segments.joinToString("/")
}

/**
 * A client address as every per-client budget sees it: IPv4 as is, IPv6 bucketed to its /64
 * ("2001:db8:1:2::/64"). One host usually controls a whole /64, so keying on the full IPv6 address
 * would hand it billions of "networks". An IPv4-mapped IPv6 address (::ffff:a.b.c.d) is its IPv4
 * address; brackets and a zone suffix (%eth0) are dropped. Pure string work, no DNS. Anything that
 * doesn't parse is returned trimmed, unchanged.
 */
internal fun rateLimitNetwork(clientIp: String): String {
    val trimmed = clientIp.trim()
    val raw =
        trimmed
            .removePrefix("[")
            .substringBefore("]")
            .substringBefore('%')
    if (!raw.contains(':')) return trimmed
    val groups = ipv6Groups(raw) ?: return trimmed.lowercase()
    if (groups.take(5).all { it == 0 } && groups[5] == 0xffff) {
        return "${groups[6] shr 8}.${groups[6] and 0xff}.${groups[7] shr 8}.${groups[7] and 0xff}"
    }
    return groups.take(4).joinToString(":") { it.toString(16) } + "::/64"
}

/** The eight 16-bit groups of an IPv6 literal (compressed "::" and a dotted IPv4 tail allowed), or null. */
private fun ipv6Groups(address: String): List<Int>? {
    var text = address
    val lastColon = text.lastIndexOf(':')
    val last = text.substring(lastColon + 1)
    if (last.contains('.')) {
        val octets = last.split('.').map { it.toIntOrNull() ?: return null }
        if (octets.size != 4 || octets.any { it !in 0..255 }) return null
        val high = ((octets[0] shl 8) or octets[1]).toString(16)
        val low = ((octets[2] shl 8) or octets[3]).toString(16)
        text = text.substring(0, lastColon + 1) + high + ":" + low
    }
    val halves = text.split("::")
    if (halves.size > 2) return null
    val head = hexGroups(halves[0]) ?: return null
    if (halves.size == 1) return head.takeIf { it.size == 8 }
    val tail = hexGroups(halves[1]) ?: return null
    val missing = 8 - head.size - tail.size
    if (missing < 1) return null
    return head + List(missing) { 0 } + tail
}

private fun hexGroups(part: String): List<Int>? {
    if (part.isEmpty()) return emptyList()
    return part.split(':').map { group ->
        if (group.length !in 1..4) return null
        group.toIntOrNull(16) ?: return null
    }
}

private suspend fun ApplicationCall.respondLimit(
    status: HttpStatusCode,
    code: String,
    retryAfterSeconds: Long?,
) {
    retryAfterSeconds?.let { response.header(HttpHeaders.RetryAfter, it.toString()) }
    respond(status, ApiErrorDto(code = code, message = userSafeMessage(code), requestId = request.headers["X-Request-Id"] ?: "unknown"))
}

internal enum class LimitKey { USER, CLIENT_IP }

internal data class RequestLimitRule(
    val method: HttpMethod,
    val path: Regex,
    val action: String,
    val keyBy: LimitKey = LimitKey.USER,
    // Narrows the budget to one object on the path (the first capture group), e.g. one conversation.
    val perPathObject: Boolean = false,
) {
    fun matches(
        requestMethod: HttpMethod,
        requestPath: String,
    ): Boolean = requestMethod == method && path.matches(requestPath)

    fun subjectSuffix(requestPath: String): String? =
        if (perPathObject) {
            path
                .matchEntire(requestPath)
                ?.groupValues
                ?.getOrNull(1)
                ?.let { "obj:$it" }
        } else {
            null
        }
}

private const val ID = "[^/]+"
private const val LOCAL_MEDIA_UPLOAD_PREFIX = "/v1/media/uploads/local/"

// Exempt from GLOBAL_ANONYMOUS_IP only (still under GLOBAL_IP); compared with the router-resolved path.
private const val REFRESH_PATH = "/v1/auth/refresh"
private const val BODY_COPY_BUFFER_BYTES = 8_192
const val DEFAULT_MAX_BODY_BYTES: Long = 1_048_576L

// The plain liveness probe (Cloud Run) never counts toward the global ceilings. It is an exact match:
// /health/deep touches Postgres and Redis, so it stays under the anonymous per-IP ceiling (SEC-2).
private val GLOBAL_CEILING_EXEMPT_PATHS = setOf("/health")

// The metrics scrape and server-to-server callbacks (authenticated by their own tokens/signatures)
// never count toward the global ceilings. Nor do the two Tonight safety exits (T3 quick exit, T4b
// venue check-out): leaving must never be refused.
private val GLOBAL_CEILING_EXEMPT_PREFIXES =
    listOf(
        "/metrics",
        "/v1/webhooks",
        "/v1/verification/callback",
        LOCAL_MEDIA_UPLOAD_PREFIX,
        "/v1/me/tonight/quick-exit",
        "/v1/me/tonight/check-out",
    )

internal val REQUEST_LIMIT_RULES =
    listOf(
        // Before there is a session: per client IP, on top of the existing per-email/device limits,
        // so one address can't spray guesses across many accounts.
        RequestLimitRule(HttpMethod.Post, Regex("/v1/auth/email/login"), RateLimitedAction.AUTH_LOGIN_IP, LimitKey.CLIENT_IP),
        RequestLimitRule(HttpMethod.Post, Regex("/v1/auth/email/signup"), RateLimitedAction.AUTH_SIGNUP_IP, LimitKey.CLIENT_IP),
        // Resend shares the sign-up budget; code checks get their own.
        RequestLimitRule(HttpMethod.Post, Regex("/v1/auth/email/signup/resend"), RateLimitedAction.AUTH_SIGNUP_IP, LimitKey.CLIENT_IP),
        RequestLimitRule(HttpMethod.Post, Regex("/v1/auth/email/signup/verify"), RateLimitedAction.AUTH_SIGNUP_VERIFY_IP, LimitKey.CLIENT_IP),
        RequestLimitRule(HttpMethod.Post, Regex("/v1/auth/password/reset-request"), RateLimitedAction.AUTH_PASSWORD_RESET_IP, LimitKey.CLIENT_IP),
        // Checking a reset code (SEC-1): guesses from one address (IPv6: one /64) are capped as well.
        RequestLimitRule(HttpMethod.Post, Regex("/v1/auth/password/reset"), RateLimitedAction.AUTH_PASSWORD_RESET_VERIFY_IP, LimitKey.CLIENT_IP),
        RequestLimitRule(HttpMethod.Post, Regex("/v1/auth/account-appeal"), RateLimitedAction.ACCOUNT_APPEAL_IP, LimitKey.CLIENT_IP),
        RequestLimitRule(HttpMethod.Post, Regex("/v1/auth/account-appeal/social/$ID"), RateLimitedAction.ACCOUNT_APPEAL_IP, LimitKey.CLIENT_IP),
        // Continue with Google / Apple (the service adds a per-identity limit once a token verifies).
        RequestLimitRule(HttpMethod.Post, Regex("/v1/auth/social/nonce"), RateLimitedAction.AUTH_SOCIAL_NONCE_IP, LimitKey.CLIENT_IP),
        RequestLimitRule(HttpMethod.Post, Regex("/v1/auth/social/(?:google|apple)"), RateLimitedAction.AUTH_SOCIAL_IP, LimitKey.CLIENT_IP),
        // Signed in: per user.
        RequestLimitRule(HttpMethod.Post, Regex("/v1/messages/threads/$ID/messages"), RateLimitedAction.MESSAGE_SEND),
        RequestLimitRule(HttpMethod.Post, Regex("/v1/messages/threads/$ID/media"), RateLimitedAction.MESSAGE_SEND),
        // ...and a tighter budget per conversation, so one thread can't be flooded (text + media).
        RequestLimitRule(
            HttpMethod.Post,
            Regex("/v1/messages/threads/($ID)/(?:messages|media)"),
            RateLimitedAction.MESSAGE_SEND_CONVERSATION,
            perPathObject = true,
        ),
        RequestLimitRule(HttpMethod.Post, Regex("/v1/messages/threads"), RateLimitedAction.THREAD_CREATE),
        RequestLimitRule(HttpMethod.Post, Regex("/v1/messages/threads/$ID/typing"), RateLimitedAction.TYPING),
        // MC-VO: each open reads a whole photo into memory, so it is counted here, before the route reads anything.
        RequestLimitRule(HttpMethod.Post, Regex("/v1/messages/$ID/view-once/open"), RateLimitedAction.VIEW_ONCE_OPEN),
        RequestLimitRule(HttpMethod.Post, Regex("/v1/profile-links/invitations"), RateLimitedAction.PROFILE_LINK_INVITE),
        RequestLimitRule(HttpMethod.Post, Regex("/v1/tonight/sessions"), RateLimitedAction.SESSION_CREATE),
        RequestLimitRule(HttpMethod.Post, Regex("/v1/me/safety/share/check-in"), RateLimitedAction.SAFETY_CHECK_IN),
        RequestLimitRule(HttpMethod.Post, Regex("/v1/psync/sessions"), RateLimitedAction.SESSION_CREATE),
        RequestLimitRule(HttpMethod.Post, Regex("/v1/blocks/$ID"), RateLimitedAction.BLOCK_OR_HIDE),
        RequestLimitRule(HttpMethod.Post, Regex("/v1/hidden-profiles/$ID"), RateLimitedAction.BLOCK_OR_HIDE),
        RequestLimitRule(HttpMethod.Post, Regex("/v1/me/contact-blocks"), RateLimitedAction.BLOCK_OR_HIDE),
        RequestLimitRule(HttpMethod.Post, Regex("/v1/me/contact-blocks/remove"), RateLimitedAction.BLOCK_OR_HIDE),
        RequestLimitRule(HttpMethod.Delete, Regex("/v1/me/contact-blocks"), RateLimitedAction.BLOCK_OR_HIDE),
        RequestLimitRule(HttpMethod.Post, Regex("/v1/location/current"), RateLimitedAction.LOCATION_UPDATE),
        // "Met in person": one budget for the menu fetch and confirm/take back (ids in the body only).
        RequestLimitRule(HttpMethod.Post, Regex("/v1/met-in-person/(?:offers|confirmations)"), RateLimitedAction.MET_IN_PERSON),
        // POST /v1/account/data-export is charged DATA_EXPORT by AccountLifecycleService once the step-up
        // passed (SEC-1 review), so a challenge or a mistyped password never spends an export.
        RequestLimitRule(HttpMethod.Post, Regex("/v1/appeals"), RateLimitedAction.APPEAL),
        RequestLimitRule(HttpMethod.Post, Regex("/v1/notifications/devices"), RateLimitedAction.PUSH_REGISTER),
        RequestLimitRule(HttpMethod.Post, Regex("/v1/auth/identities/$ID"), RateLimitedAction.SOCIAL_IDENTITY_CHANGE),
        RequestLimitRule(HttpMethod.Delete, Regex("/v1/auth/identities/$ID"), RateLimitedAction.SOCIAL_IDENTITY_CHANGE),
        // Reads where walking ids would enumerate other people's data.
        RequestLimitRule(HttpMethod.Get, Regex("/v1/profiles/$ID"), RateLimitedAction.PROFILE_FETCH),
        RequestLimitRule(HttpMethod.Get, Regex("/v1/media/users/$ID/albums/private"), RateLimitedAction.PRIVATE_ALBUM_FETCH),
        // Admin per-person lookups (PII, subscriptions, partner links): admin calls carry the shared
        // token, not a session, so these are per client IP. Bounds what a leaked token can scrape.
        RequestLimitRule(HttpMethod.Get, Regex("/v1/admin/users/$ID"), RateLimitedAction.ADMIN_PERSON_LOOKUP, LimitKey.CLIENT_IP),
        RequestLimitRule(HttpMethod.Get, Regex("/v1/admin/subscriptions/support/$ID"), RateLimitedAction.ADMIN_PERSON_LOOKUP, LimitKey.CLIENT_IP),
        RequestLimitRule(HttpMethod.Get, Regex("/v1/admin/subscriptions/users/$ID/entitlements"), RateLimitedAction.ADMIN_PERSON_LOOKUP, LimitKey.CLIENT_IP),
        RequestLimitRule(HttpMethod.Get, Regex("/v1/admin/partner-links/$ID"), RateLimitedAction.ADMIN_PERSON_LOOKUP, LimitKey.CLIENT_IP),
        // A manual Play sync (SEC-2) spends Google Play API quota, which purchase checks need too.
        RequestLimitRule(HttpMethod.Post, Regex("/v1/admin/subscriptions/play-store/sync"), RateLimitedAction.ADMIN_PLAY_STORE_SYNC, LimitKey.CLIENT_IP),
    )
