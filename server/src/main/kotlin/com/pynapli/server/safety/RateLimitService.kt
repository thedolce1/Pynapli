package com.pynapli.server.safety

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

class RateLimitService(
    private val repository: RateLimitRepository,
    private val riskSignalPublisher: RateLimitRiskSignalPublisher? = null,
    /** Answers checks made with `fallbackOnOutage` while [repository] (Redis) is unreachable. */
    val outageFallback: RateLimitOutageFallback = RateLimitOutageFallback(),
    /**
     * The longest any check waits on [repository] before it counts as a failure (SEC-6 review). The
     * Redis repository awaits Lettuce's async API, whose futures never time out on their own, so without
     * this a Redis that stops answering would hold each request until it reconnected; and sign-in would
     * wait that long before the in-process fallback took over.
     */
    private val redisCallTimeout: Duration = DEFAULT_REDIS_CALL_TIMEOUT,
) {
    suspend fun check(
        userId: UUID,
        action: String,
    ): RateLimitDecision {
        val policy = POLICIES[action] ?: throw SafetyException("INVALID_RATE_LIMIT_ACTION")
        val counter =
            onRedis { store ->
                store.increment(
                    key = policy.keyFor(userId),
                    windowSeconds = policy.windowSeconds,
                )
            }
        val decision =
            RateLimitDecision(
                allowed = counter.count <= policy.limit,
                action = policy.action,
                count = counter.count,
                limit = policy.limit,
                ttlSeconds = counter.ttlSeconds,
                windowSeconds = policy.windowSeconds,
            )

        if (!decision.allowed) {
            riskSignalPublisher?.let { publisher ->
                runCatching {
                    publisher.recordRateLimitHit(
                        userId = userId,
                        action = policy.action,
                        count = decision.count,
                        limit = policy.limit,
                        windowSeconds = policy.windowSeconds,
                    )
                }.onFailure { error ->
                    logger.warn("Failed to record rate-limit risk signal for user {}", userId, error)
                }
            }
        }

        return decision
    }

    /**
     * Where [userId] stands against [action]'s limit without counting anything: allowed while the
     * counter is below the limit (one more counted attempt would still fit). G3-C uses it so an actor
     * past the destination-refusal cap gets RATE_LIMITED for every target beyond reach (S2-2: only far
     * attempts are capped; a target within reach, or tied, is still allowed).
     */
    suspend fun peek(
        userId: UUID,
        action: String,
    ): RateLimitDecision {
        val policy = POLICIES[action] ?: throw SafetyException("INVALID_RATE_LIMIT_ACTION")
        val counter = onRedis { store -> store.current(policy.keyFor(userId)) }
        val count = counter?.count ?: 0
        return RateLimitDecision(
            allowed = count < policy.limit,
            action = policy.action,
            count = count,
            limit = policy.limit,
            ttlSeconds = counter?.ttlSeconds ?: 0,
            windowSeconds = policy.windowSeconds,
        )
    }

    /**
     * Counts one [action] for [subject]. With [fallbackOnOutage], a Redis failure is answered by the
     * in-process [outageFallback] instead of throwing: for flows that must keep working (sign-in).
     */
    suspend fun checkSubject(
        subject: String,
        action: String,
        fallbackOnOutage: Boolean = false,
    ): RateLimitDecision = checkSubjectReportingFallback(subject, action, fallbackOnOutage).decision

    /**
     * [checkSubject], also saying whether THIS call was answered in-process. The request plugin decides
     * from it, never from the shared [RateLimitOutageFallback.active] flag, which another request can
     * flip at any moment (SEC-6 review).
     */
    internal suspend fun checkSubjectReportingFallback(
        subject: String,
        action: String,
        fallbackOnOutage: Boolean,
    ): SubjectCheck {
        val policy = POLICIES[action] ?: throw SafetyException("INVALID_RATE_LIMIT_ACTION")
        val answer =
            withOutageFallback(fallbackOnOutage) { store ->
                store.increment(key = policy.subjectKeyFor(subject), windowSeconds = policy.windowSeconds)
            }
        return SubjectCheck(policy.decisionFor(answer.value), answeredInProcess = answer.inProcess)
    }

    /**
     * Counts one [action] for [subject] on the in-process [outageFallback] only, without trying Redis:
     * for a caller that has already seen Redis fail while handling this request (SEC-6, #55), so one
     * request never waits on a dead Redis more than once. Counted as a fallback check like any other.
     */
    internal suspend fun checkSubjectInProcess(
        subject: String,
        action: String,
    ): RateLimitDecision {
        val policy = POLICIES[action] ?: throw SafetyException("INVALID_RATE_LIMIT_ACTION")
        outageFallback.failedOver(error = null)
        val counter = outageFallback.repository.increment(key = policy.subjectKeyFor(subject), windowSeconds = policy.windowSeconds)
        return policy.decisionFor(counter)
    }

    private fun RateLimitPolicy.decisionFor(counter: RateLimitCounter): RateLimitDecision =
        RateLimitDecision(
            allowed = counter.count <= limit,
            action = action,
            count = counter.count,
            limit = limit,
            ttlSeconds = counter.ttlSeconds,
            windowSeconds = windowSeconds,
        )

    /**
     * Where [subject] stands against [action]'s limit without counting anything: allowed while the
     * counter is below the limit, so one more counted attempt would still fit. Lets a caller check a
     * budget up front and spend it only when the attempt turns out to count (a failed sign-in).
     */
    suspend fun peekSubject(
        subject: String,
        action: String,
        fallbackOnOutage: Boolean = false,
    ): RateLimitDecision {
        val policy = POLICIES[action] ?: throw SafetyException("INVALID_RATE_LIMIT_ACTION")
        val counter = withOutageFallback(fallbackOnOutage) { store -> store.current(policy.subjectKeyFor(subject)) }.value
        val count = counter?.count ?: 0
        return RateLimitDecision(
            allowed = count < policy.limit,
            action = policy.action,
            count = count,
            limit = policy.limit,
            ttlSeconds = counter?.ttlSeconds ?: 0,
            windowSeconds = policy.windowSeconds,
        )
    }

    /** Runs [block] on Redis within [redisCallTimeout]; a timeout throws [RateLimitStoreTimeoutException]. */
    private suspend fun <T> onRedis(block: suspend (RateLimitRepository) -> T): T {
        // Boxed, so a legitimate null answer (no counter yet) is not mistaken for a timeout.
        val answer =
            withTimeoutOrNull(redisCallTimeout) { StoreAnswer(block(repository), inProcess = false) }
                ?: throw RateLimitStoreTimeoutException(redisCallTimeout)
        return answer.value
    }

    /**
     * Runs [block] on Redis ([onRedis]). Any answer from Redis ends an outage (the in-process counters
     * are dropped, whichever kind of check saw it fail); a failure or timeout is answered in-process when
     * [enabled], and rethrown otherwise.
     */
    private suspend fun <T> withOutageFallback(
        enabled: Boolean,
        block: suspend (RateLimitRepository) -> T,
    ): StoreAnswer<T> {
        val answer =
            try {
                StoreAnswer(onRedis(block), inProcess = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!enabled) throw error
                outageFallback.failedOver(error)
                return StoreAnswer(block(outageFallback.repository), inProcess = true)
            }
        outageFallback.recovered()
        return answer
    }

    private class StoreAnswer<T>(
        val value: T,
        val inProcess: Boolean,
    )

    companion object {
        /** Redis answers a rate-limit script in well under a millisecond on the VPC; 500 ms is an outage. */
        val DEFAULT_REDIS_CALL_TIMEOUT: Duration = 500.milliseconds

        private val logger = LoggerFactory.getLogger(RateLimitService::class.java)

        private val POLICIES =
            listOf(
                // Sign-up (EmailSignupService): per address + client IP, and per device.
                RateLimitPolicy(action = RateLimitedAction.AUTH_SIGNUP, limit = 10, windowSeconds = ONE_HOUR_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.AUTH_SIGNUP_RESEND, limit = 10, windowSeconds = ONE_HOUR_SECONDS),
                // Guessing a 6-digit sign-up code: each code also dies after 5 wrong tries.
                RateLimitPolicy(action = RateLimitedAction.AUTH_SIGNUP_VERIFY, limit = 15, windowSeconds = ONE_HOUR_SECONDS),
                // Silent caps on sign-up emails (code or "already registered" notice); the response never
                // changes when they trip, the email just isn't sent. Tight per address + client IP, so one
                // network can't starve the owner's own sign-up; looser per address family (+tags folded)
                // to cap a flood from many networks. EmailSignupService.ADDRESS_DAILY_EMAIL_CAP mirrors it.
                RateLimitPolicy(action = RateLimitedAction.AUTH_SIGNUP_EMAIL_HOURLY, limit = 3, windowSeconds = ONE_HOUR_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.AUTH_SIGNUP_EMAIL_DAILY, limit = 6, windowSeconds = ONE_DAY_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.AUTH_SIGNUP_EMAIL_ADDRESS_DAILY, limit = 20, windowSeconds = ONE_DAY_SECONDS),
                // Local-dev sign-up shortcut (loopback only): room for a full demo seed, still bounded.
                RateLimitPolicy(action = RateLimitedAction.AUTH_DEV_SIGNUP, limit = 2_000, windowSeconds = ONE_HOUR_SECONDS),
                // Failed sign-ins only (AuthRateLimitGuard). Per account + client IP: tight, so guessing
                // from one address stops fast, while someone elsewhere can't lock the real user out.
                RateLimitPolicy(action = RateLimitedAction.AUTH_LOGIN_FAILURE, limit = 10, windowSeconds = ONE_HOUR_SECONDS),
                // Per account from every address: past this, attempts are slowed, never refused.
                RateLimitPolicy(action = RateLimitedAction.AUTH_LOGIN_FAILURE_ACCOUNT, limit = 100, windowSeconds = ONE_HOUR_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.AUTH_REFRESH, limit = 120, windowSeconds = ONE_HOUR_SECONDS),
                // Forgot password (SEC-1). The hard budgets are per address + client network (IPv6 /64),
                // like failed sign-ins, so someone elsewhere can't use up the owner's. Each request sends
                // an email; a handful an hour covers a mistyped inbox.
                RateLimitPolicy(action = RateLimitedAction.AUTH_PASSWORD_RESET, limit = 5, windowSeconds = ONE_HOUR_SECONDS),
                // Checking an 8-digit code: each code also allows only 5 checks, spent atomically, and only
                // on the request handle it was issued to.
                RateLimitPolicy(action = RateLimitedAction.AUTH_PASSWORD_RESET_VERIFY, limit = 15, windowSeconds = ONE_HOUR_SECONDS),
                // Codes issued per address from every network (SEC-1 review). Soft: past either cap the
                // request still answers the same 2xx, it just sends no email, so the caps never tell anyone
                // anything. Guesses per account are bounded by issued codes x 5 (at most 150 a day).
                RateLimitPolicy(action = RateLimitedAction.AUTH_PASSWORD_RESET_ISSUE_HOURLY, limit = 10, windowSeconds = ONE_HOUR_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.AUTH_PASSWORD_RESET_ISSUE_DAILY, limit = 30, windowSeconds = ONE_DAY_SECONDS),
                // SEC-1 step-up (password re-check before linking a sign-in method, export or deletion):
                // a stolen bearer token must not become an unlimited password oracle.
                RateLimitPolicy(action = RateLimitedAction.AUTH_REAUTH, limit = 10, windowSeconds = ONE_HOUR_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.AUTH_PASSWORD_CHANGE, limit = 10, windowSeconds = ONE_HOUR_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.REPORT, limit = 30, windowSeconds = ONE_HOUR_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.FLIRT, limit = 60, windowSeconds = ONE_HOUR_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.ALBUM_REQUEST, limit = 20, windowSeconds = ONE_HOUR_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.PROFILE_VIEW, limit = 240, windowSeconds = ONE_HOUR_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.SWIPE_ACTION, limit = 500, windowSeconds = ONE_HOUR_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.FIRST_MESSAGE, limit = 30, windowSeconds = ONE_HOUR_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.GRID_QUERY, limit = 720, windowSeconds = ONE_HOUR_SECONDS),
                // SEC-5 (#40/#41): Swipe deck deals and Tonight feed loads, each a full ranking query, get
                // the Grid's budget: far above a real session (a deal is up to 60 cards), well under a scrape.
                RateLimitPolicy(action = RateLimitedAction.SWIPE_DECK_QUERY, limit = 720, windowSeconds = ONE_HOUR_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.TONIGHT_FEED_QUERY, limit = 720, windowSeconds = ONE_HOUR_SECONDS),
                // SEC-5 (#39): presence watch changes applied per user, across replicas and sockets. A socket
                // applies at most one a second (frames coalesce); the app sends one when the visible range
                // settles, so an hour of steady scrolling stays well inside, while a script cycling id sets
                // to sample online state stops after ~40 minutes a day of trying.
                RateLimitPolicy(action = RateLimitedAction.PRESENCE_SUBSCRIBE, limit = 2_400, windowSeconds = ONE_HOUR_SECONDS),
                // Grid pages reaching into the Section 3 locked window (paywall tiles past the tier depth),
                // counted on top of GRID_QUERY. G3-D made the window endless, so every Free page after the
                // first spends it, and a refresh or filter change starts the spend again. A page of 60 is 20
                // rows (3-4 phone screens); a brisk continuous fling is about a page every 7 s, so the old
                // 60 an hour ran out within ~7 minutes of ordinary browsing. 180 an hour covers ~20 minutes
                // of non-stop fast scrolling (10,800 thumbnail-only cards, no identity), stays well under
                // GRID_QUERY's 720, and still caps scripted re-ranking of the locked window. On a tablet or
                // web pane the client prefetches page two at first paint, so each Free load costs one too.
                RateLimitPolicy(action = RateLimitedAction.GRID_LOCKED_PAGE, limit = 180, windowSeconds = ONE_HOUR_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.MEDIA_UPLOAD, limit = 120, windowSeconds = ONE_HOUR_SECONDS),
                // Type-ahead: every debounced keystroke is a query, so the budget is generous.
                RateLimitPolicy(action = RateLimitedAction.TRAVEL_SEARCH, limit = 600, windowSeconds = ONE_HOUR_SECONDS),
                // G3-C "Browse a city" (every plan): destinations started per day. Since G3-F any point,
                // snapped to its ~1 km cell (the floor of what browsing reveals); the cap limits how many
                // centres one account samples, it does not by itself stop sampling.
                RateLimitPolicy(action = RateLimitedAction.TRAVEL_BROWSE, limit = 12, windowSeconds = ONE_DAY_SECONDS),
                // G3-F map picker search (PlaceSearchProvider). Debounced type-ahead, like TRAVEL_SEARCH; the
                // daily ceiling bounds directory scraping now and the bill if a paid provider is plugged in.
                // Resolving an id is rarer still (directory suggestions already carry their point).
                RateLimitPolicy(action = RateLimitedAction.PLACES_SEARCH, limit = 600, windowSeconds = ONE_HOUR_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.PLACES_SEARCH_DAILY, limit = 2_000, windowSeconds = ONE_DAY_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.PLACES_RESOLVE, limit = 120, windowSeconds = ONE_DAY_SECONDS),
                // G3-C: refusals for reaching someone beyond reach (DESTINATION_SELECT_REQUIRED) per actor.
                // Past it the answer is RATE_LIMITED, so moving one's own location to bisect someone's
                // cell stops after a handful of steps. Honest browsers rarely hit more than a few.
                RateLimitPolicy(action = RateLimitedAction.DESTINATION_REFUSAL, limit = 30, windowSeconds = ONE_HOUR_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.AGE_VERIFICATION_START, limit = 5, windowSeconds = ONE_HOUR_SECONDS),
                // Selfie verification: a new pose each challenge, so cap re-rolling for an easy pose.
                RateLimitPolicy(action = RateLimitedAction.PHOTO_VERIFICATION_CHALLENGE, limit = 10, windowSeconds = ONE_HOUR_SECONDS),
                // Each submission costs a reviewer's time; a handful a day covers honest retries.
                RateLimitPolicy(action = RateLimitedAction.PHOTO_VERIFICATION_SUBMIT, limit = 5, windowSeconds = ONE_DAY_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.STORE_PURCHASE, limit = 60, windowSeconds = ONE_HOUR_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.BOOST_ACTIVATE, limit = 60, windowSeconds = ONE_HOUR_SECONDS),
                // PSYNC_SPEC PS-4: nudge cooldown — one nudge per minute per user (≈one live session).
                RateLimitPolicy(action = RateLimitedAction.PSYNC_NUDGE, limit = 1, windowSeconds = NUDGE_COOLDOWN_SECONDS),
                // Psync P-2: "Try again" after a deal that found nobody runs a full ranking each time. Counted
                // per partner for each empty deal (both of them), checked before a Start tap is recorded.
                RateLimitPolicy(action = RateLimitedAction.PSYNC_EMPTY_DEAL, limit = 12, windowSeconds = ONE_HOUR_SECONDS),
                // Profile/settings edits run validation + the bio scanner on every call; generous
                // for legitimate editing, but caps scripted spam of the write/scan path.
                RateLimitPolicy(action = RateLimitedAction.PROFILE_UPDATE, limit = 60, windowSeconds = ONE_HOUR_SECONDS),
                // Request-level limits (RequestRateLimitPlugin). Per client IP before sign-in, sized for
                // a shared NAT (a venue's Wi-Fi), well below what scripted guessing needs.
                RateLimitPolicy(action = RateLimitedAction.AUTH_LOGIN_IP, limit = 100, windowSeconds = ONE_HOUR_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.AUTH_SIGNUP_IP, limit = 30, windowSeconds = ONE_HOUR_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.AUTH_SIGNUP_VERIFY_IP, limit = 60, windowSeconds = ONE_HOUR_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.AUTH_PASSWORD_RESET_IP, limit = 30, windowSeconds = ONE_HOUR_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.AUTH_PASSWORD_RESET_VERIFY_IP, limit = 30, windowSeconds = ONE_HOUR_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.ACCOUNT_APPEAL_IP, limit = 20, windowSeconds = ONE_HOUR_SECONDS),
                // Continue with Google / Apple. Nonces per client IP (one per attempt, a few retries);
                // token routes per client IP; and, once a token verified, per provider identity.
                RateLimitPolicy(action = RateLimitedAction.AUTH_SOCIAL_NONCE_IP, limit = 120, windowSeconds = ONE_HOUR_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.AUTH_SOCIAL_IP, limit = 100, windowSeconds = ONE_HOUR_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.AUTH_SOCIAL_SIGN_IN, limit = 30, windowSeconds = ONE_HOUR_SECONDS),
                // Linking/unlinking a sign-in method, per account.
                RateLimitPolicy(action = RateLimitedAction.SOCIAL_IDENTITY_CHANGE, limit = 20, windowSeconds = ONE_HOUR_SECONDS),
                // Per user, far above real use: a fast chatter sends a few messages a minute.
                RateLimitPolicy(action = RateLimitedAction.MESSAGE_SEND, limit = 600, windowSeconds = ONE_HOUR_SECONDS),
                // Per sender per conversation (text + media): three a minute sustained for an hour.
                RateLimitPolicy(action = RateLimitedAction.MESSAGE_SEND_CONVERSATION, limit = 180, windowSeconds = ONE_HOUR_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.THREAD_CREATE, limit = 100, windowSeconds = ONE_HOUR_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.TYPING, limit = 2_400, windowSeconds = ONE_HOUR_SECONDS),
                // MC-VO: view-once opens per user (a grace re-serve counts too). Every one loads a photo into memory;
                // far above anyone opening the photos sent to them.
                RateLimitPolicy(action = RateLimitedAction.VIEW_ONCE_OPEN, limit = 120, windowSeconds = ONE_HOUR_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.PROFILE_LINK_INVITE, limit = 20, windowSeconds = ONE_HOUR_SECONDS),
                // SEC-5 (#43): invites actually sent per day, on top of the hourly route limit above.
                RateLimitPolicy(action = RateLimitedAction.PROFILE_LINK_INVITE_DAILY, limit = 10, windowSeconds = ONE_DAY_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.SESSION_CREATE, limit = 30, windowSeconds = ONE_HOUR_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.BLOCK_OR_HIDE, limit = 120, windowSeconds = ONE_HOUR_SECONDS),
                // Unmatch (S2-1): far above real use; only stops a script hammering the pair lock.
                RateLimitPolicy(action = RateLimitedAction.UNMATCH, limit = 60, windowSeconds = ONE_HOUR_SECONDS),
                // Starring and un-starring: far above real use, low enough that toggling can't hammer the DB.
                RateLimitPolicy(action = RateLimitedAction.FAVORITE_UPDATE, limit = 300, windowSeconds = ONE_HOUR_SECONDS),
                // "Hide from people you know": adds per member per day (ContactBlockService.MAX_ADDS_PER_DAY).
                // Counts every add, member or not, so the budget never depends on membership.
                RateLimitPolicy(action = RateLimitedAction.CONTACT_BLOCK_ADD, limit = 100, windowSeconds = ONE_DAY_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.LOCATION_UPDATE, limit = 360, windowSeconds = ONE_HOUR_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.DATA_EXPORT, limit = 5, windowSeconds = ONE_DAY_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.APPEAL, limit = 10, windowSeconds = ONE_DAY_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.PUSH_REGISTER, limit = 60, windowSeconds = ONE_HOUR_SECONDS),
                // A private-album fetch per owner id; walking ids would enumerate who has albums.
                RateLimitPolicy(action = RateLimitedAction.PRIVATE_ALBUM_FETCH, limit = 300, windowSeconds = ONE_HOUR_SECONDS),
                // Opening someone's profile, per user: browsing opens a few dozen an hour; walking ids is a crawl.
                RateLimitPolicy(action = RateLimitedAction.PROFILE_FETCH, limit = 300, windowSeconds = ONE_HOUR_SECONDS),
                // "Met in person" menu fetches and confirm/take back, per user: a menu opens a few times
                // an hour; a script walking conversation or person ids is a crawl.
                RateLimitPolicy(action = RateLimitedAction.MET_IN_PERSON, limit = 240, windowSeconds = ONE_HOUR_SECONDS),
                // Safety check-in (TRUST_AND_SAFETY_SPEC "Safety check-in"): starting a night pushes the
                // partner, so starts are capped per day; check-ins per hour.
                RateLimitPolicy(action = RateLimitedAction.SAFETY_SHARE_START, limit = 12, windowSeconds = ONE_DAY_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.SAFETY_CHECK_IN, limit = 120, windowSeconds = ONE_HOUR_SECONDS),
                // Tonight venues (T4a): listing nearby venues per hour; suggestions and closure reports
                // are rare, deliberate acts, so per day.
                RateLimitPolicy(action = RateLimitedAction.TONIGHT_VENUE_LIST, limit = 120, windowSeconds = ONE_HOUR_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.TONIGHT_VENUE_SUGGEST, limit = 5, windowSeconds = ONE_DAY_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.TONIGHT_VENUE_REPORT_CLOSED, limit = 10, windowSeconds = ONE_DAY_SECONDS),
                // Tonight venue check-in (T4b): 6 check-ins a day, one per 30 minutes (the cooldown
                // between venue switches), and the "Here now" roster 60 times an hour. Keyed by member
                // only, never by venue. Check-out and quick exit are never limited.
                RateLimitPolicy(action = RateLimitedAction.TONIGHT_CHECK_IN, limit = 6, windowSeconds = ONE_DAY_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.TONIGHT_CHECK_IN_COOLDOWN, limit = 1, windowSeconds = TONIGHT_CHECK_IN_COOLDOWN_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.TONIGHT_VENUE_ROSTER, limit = 60, windowSeconds = ONE_HOUR_SECONDS),
                // Admin per-person lookups per client IP: a moderator works a queue, not a crawl.
                RateLimitPolicy(action = RateLimitedAction.ADMIN_PERSON_LOOKUP, limit = 300, windowSeconds = ONE_HOUR_SECONDS),
                // A manual Play sync spends Google Play API quota on up to 500 calls (SEC-2): a few an hour.
                RateLimitPolicy(action = RateLimitedAction.ADMIN_PLAY_STORE_SYNC, limit = 6, windowSeconds = ONE_HOUR_SECONDS),
                // Global abuse ceilings (RequestRateLimitPlugin), per minute so a burst is caught fast.
                // Per user: ten requests a second, sustained, is a script. Per client IP: room for a
                // venue's shared Wi-Fi. Without a session (sign-in, sign-up, reset): much lower.
                RateLimitPolicy(action = RateLimitedAction.GLOBAL_USER, limit = 600, windowSeconds = ONE_MINUTE_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.GLOBAL_IP, limit = 1_200, windowSeconds = ONE_MINUTE_SECONDS),
                RateLimitPolicy(action = RateLimitedAction.GLOBAL_ANONYMOUS_IP, limit = 120, windowSeconds = ONE_MINUTE_SECONDS),
            ).associateBy { it.action }

        private const val ONE_MINUTE_SECONDS = 60L
        private const val ONE_HOUR_SECONDS = 3_600L
        private const val ONE_DAY_SECONDS = 86_400L
        private const val NUDGE_COOLDOWN_SECONDS = 60L
        private const val TONIGHT_CHECK_IN_COOLDOWN_SECONDS = 30L * 60L
    }
}

object RateLimitedAction {
    const val AUTH_SIGNUP = "auth_signup"
    const val AUTH_SIGNUP_RESEND = "auth_signup_resend"
    const val AUTH_SIGNUP_VERIFY = "auth_signup_verify"
    const val AUTH_SIGNUP_EMAIL_HOURLY = "auth_signup_email_hourly"
    const val AUTH_SIGNUP_EMAIL_DAILY = "auth_signup_email_daily"
    const val AUTH_SIGNUP_EMAIL_ADDRESS_DAILY = "auth_signup_email_address_daily"
    const val AUTH_DEV_SIGNUP = "auth_dev_signup"
    const val AUTH_LOGIN_FAILURE = "auth_login_failure"
    const val AUTH_LOGIN_FAILURE_ACCOUNT = "auth_login_failure_account"
    const val AUTH_REFRESH = "auth_refresh"
    const val AUTH_PASSWORD_RESET = "auth_password_reset"
    const val AUTH_PASSWORD_RESET_VERIFY = "auth_password_reset_verify"
    const val AUTH_PASSWORD_RESET_ISSUE_HOURLY = "auth_password_reset_issue_hourly"
    const val AUTH_PASSWORD_RESET_ISSUE_DAILY = "auth_password_reset_issue_daily"
    const val AUTH_REAUTH = "auth_reauth"
    const val AUTH_PASSWORD_CHANGE = "auth_password_change"
    const val REPORT = "report"
    const val FLIRT = "flirt"
    const val ALBUM_REQUEST = "album_request"
    const val PROFILE_VIEW = "profile_view"
    const val SWIPE_ACTION = "swipe_action"
    const val FIRST_MESSAGE = "first_message"
    const val GRID_QUERY = "grid_query"
    const val GRID_LOCKED_PAGE = "grid_locked_page"
    const val SWIPE_DECK_QUERY = "swipe_deck_query"
    const val TONIGHT_FEED_QUERY = "tonight_feed_query"
    const val PRESENCE_SUBSCRIBE = "presence_subscribe"
    const val MEDIA_UPLOAD = "media_upload"
    const val TRAVEL_SEARCH = "travel_search"
    const val TRAVEL_BROWSE = "travel_browse"
    const val PLACES_SEARCH = "places_search"
    const val PLACES_SEARCH_DAILY = "places_search_daily"
    const val PLACES_RESOLVE = "places_resolve"
    const val DESTINATION_REFUSAL = "destination_refusal"
    const val AGE_VERIFICATION_START = "age_verification_start"
    const val PHOTO_VERIFICATION_CHALLENGE = "photo_verification_challenge"
    const val PHOTO_VERIFICATION_SUBMIT = "photo_verification_submit"
    const val STORE_PURCHASE = "store_purchase"
    const val BOOST_ACTIVATE = "boost_activate"
    const val PSYNC_NUDGE = "psync_nudge"
    const val PSYNC_EMPTY_DEAL = "psync_empty_deal"
    const val PROFILE_UPDATE = "profile_update"
    const val AUTH_LOGIN_IP = "auth_login_ip"
    const val AUTH_SIGNUP_IP = "auth_signup_ip"
    const val AUTH_SIGNUP_VERIFY_IP = "auth_signup_verify_ip"
    const val AUTH_PASSWORD_RESET_IP = "auth_password_reset_ip"
    const val AUTH_PASSWORD_RESET_VERIFY_IP = "auth_password_reset_verify_ip"
    const val ACCOUNT_APPEAL_IP = "account_appeal_ip"
    const val AUTH_SOCIAL_NONCE_IP = "auth_social_nonce_ip"
    const val AUTH_SOCIAL_IP = "auth_social_ip"
    const val AUTH_SOCIAL_SIGN_IN = "auth_social_sign_in"
    const val SOCIAL_IDENTITY_CHANGE = "social_identity_change"
    const val MESSAGE_SEND = "message_send"
    const val MESSAGE_SEND_CONVERSATION = "message_send_conversation"
    const val PROFILE_FETCH = "profile_fetch"
    const val MET_IN_PERSON = "met_in_person"
    const val SAFETY_SHARE_START = "safety_share_start"
    const val SAFETY_CHECK_IN = "safety_check_in"
    const val TONIGHT_VENUE_LIST = "tonight_venue_list"
    const val TONIGHT_VENUE_SUGGEST = "tonight_venue_suggest"
    const val TONIGHT_VENUE_REPORT_CLOSED = "tonight_venue_report_closed"
    const val TONIGHT_CHECK_IN = "tonight_check_in"
    const val TONIGHT_CHECK_IN_COOLDOWN = "tonight_check_in_cooldown"
    const val TONIGHT_VENUE_ROSTER = "tonight_venue_roster"
    const val THREAD_CREATE = "thread_create"
    const val TYPING = "typing"
    const val VIEW_ONCE_OPEN = "view_once_open"
    const val PROFILE_LINK_INVITE = "profile_link_invite"
    const val PROFILE_LINK_INVITE_DAILY = "profile_link_invite_daily"
    const val SESSION_CREATE = "session_create"
    const val BLOCK_OR_HIDE = "block_or_hide"
    const val UNMATCH = "unmatch"
    const val FAVORITE_UPDATE = "favorite_update"
    const val CONTACT_BLOCK_ADD = "contact_block_add"
    const val LOCATION_UPDATE = "location_update"
    const val DATA_EXPORT = "data_export"
    const val APPEAL = "appeal"
    const val PUSH_REGISTER = "push_register"
    const val PRIVATE_ALBUM_FETCH = "private_album_fetch"
    const val ADMIN_PERSON_LOOKUP = "admin_person_lookup"
    const val ADMIN_PLAY_STORE_SYNC = "admin_play_store_sync"
    const val GLOBAL_USER = "global_user"
    const val GLOBAL_IP = "global_ip"
    const val GLOBAL_ANONYMOUS_IP = "global_anonymous_ip"
}

/** A subject check's decision, and whether this call was answered by the in-process fallback. */
internal class SubjectCheck(
    val decision: RateLimitDecision,
    val answeredInProcess: Boolean,
)

/** Redis did not answer a rate-limit check in time: treated like any other Redis failure. */
class RateLimitStoreTimeoutException(
    timeout: Duration,
) : IllegalStateException("Rate-limit store did not answer within $timeout")

data class RateLimitDecision(
    val allowed: Boolean,
    val action: String,
    val count: Long,
    val limit: Long,
    val ttlSeconds: Long,
    val windowSeconds: Long,
)

private data class RateLimitPolicy(
    val action: String,
    val limit: Long,
    val windowSeconds: Long,
) {
    fun keyFor(userId: UUID): String = "pynapli:rate:$action:$userId"

    fun subjectKeyFor(subject: String): String = "pynapli:rate:$action:subject:${subject.rateLimitHash()}"
}

private fun String.rateLimitHash(): String {
    val normalized = trim().lowercase().takeIf { it.isNotEmpty() } ?: "unknown"
    val digest = MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray(Charsets.UTF_8))
    return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
}
