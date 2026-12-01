package com.pynapli.server.tonight.checkin

import com.pynapli.shared.network.dto.TonightCheckInDelays
import java.time.Duration
import java.time.Instant
import java.util.Random

/** Product rules for Tonight venue check-in (T4b, PLAYING_TONIGHT_SPEC "Venue check-in (T4)"). */
internal object TonightCheckInRules {
    const val STATUS_PENDING_PARTNER = "pending_partner"
    const val STATUS_LIVE = "live"

    /** Checking in (and approving one): the member's own cell within this distance of the venue. */
    const val CHECK_IN_RADIUS_METERS: Double = 1_500.0

    /** Staying checked in, and reading the roster: own cell within this distance of the venue. */
    const val PRESENCE_RADIUS_METERS: Double = 3_000.0

    /** A check-in ends at the latest this long after it was made; extending a session never extends it. */
    val HARD_CAP: Duration = Duration.ofHours(6)

    /** A together session's partner has this long to approve before the sweep drops the proposal. */
    val PENDING_PARTNER_TTL: Duration = Duration.ofMinutes(15)

    /** Rows the "Here now" roster returns at most. */
    const val ROSTER_LIMIT = 200

    /**
     * Checking in, approving, reading the roster, and being listed or counted at a venue need an own
     * location the device reported within this long (`user_locations.updated_at`).
     */
    val LOCATION_FRESHNESS: Duration = Duration.ofMinutes(10)

    /** The sweep checks out a member who has to be there and hasn't reported a location for this long. */
    val LOCATION_STALE_AFTER: Duration = Duration.ofMinutes(30)

    /**
     * The visibility delay: a jitter of +/- 5 minutes around "about 15" (10-20 min) or "about 30"
     * (25-35 min), whole seconds from [random] (SecureRandom in production). Null for anything else:
     * there is no "visible now" option.
     */
    fun visibilityDelay(
        delay: String?,
        random: Random,
    ): Duration? {
        val base =
            when (delay?.trim()) {
                TonightCheckInDelays.ABOUT_15_MINUTES -> Duration.ofMinutes(15)
                TonightCheckInDelays.ABOUT_30_MINUTES -> Duration.ofMinutes(30)
                else -> return null
            }
        val spanSeconds = JITTER.seconds * 2
        val offsetSeconds = random.nextInt((spanSeconds + 1).toInt()).toLong() - JITTER.seconds
        return base.plusSeconds(offsetSeconds)
    }

    /** When a check-in made at [now] ends at the latest. */
    fun hardExpiresAt(now: Instant): Instant = now.plus(HARD_CAP)

    private val JITTER: Duration = Duration.ofMinutes(5)
}
