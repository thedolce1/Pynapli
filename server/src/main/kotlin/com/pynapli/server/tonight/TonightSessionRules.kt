package com.pynapli.server.tonight

import java.time.Duration

internal const val TONIGHT_MODE_SOLO = "solo"
internal const val TONIGHT_MODE_TOGETHER = "together"
internal const val TONIGHT_ROLE_OWNER = "owner"
internal const val TONIGHT_ROLE_PARTNER = "partner"
internal const val TONIGHT_MAX_NOTE_LENGTH = 100
internal const val TONIGHT_DEFAULT_DURATION_HOURS = 2
internal const val TONIGHT_MIN_DURATION_HOURS = 1
internal const val TONIGHT_MAX_DURATION_HOURS = 24
internal const val TONIGHT_FREE_WEEKLY_LIMIT = 3
internal val TONIGHT_WEEKLY_WINDOW: Duration = Duration.ofDays(7)

// PLAYING_TONIGHT_SPEC: "Recommended reminder: 15 minutes before expiration."
internal val TONIGHT_REMINDER_LEAD_WINDOW: Duration = Duration.ofMinutes(15)

// PLAYING_TONIGHT_SPEC: "pause linked-together session briefly, then end if not restored."
internal val TONIGHT_PAUSE_GRACE: Duration = Duration.ofMinutes(5)

internal val TONIGHT_VALID_MODES = setOf(TONIGHT_MODE_SOLO, TONIGHT_MODE_TOGETHER)
internal val TONIGHT_VALID_HOST_MODES = setOf("hosting", "traveling", "public_meet_first")
internal val TONIGHT_VALID_INTENTS = setOf("solo", "together", "social", "event")
internal val TONIGHT_SOLO_INTENTS = setOf("solo", "social", "event")
internal val TONIGHT_TOGETHER_INTENTS = setOf("together", "social", "event")

// Tonight T1: map placement precision, only ever coarser than the ~2 km zone (server-enforced).
internal const val TONIGHT_PRECISION_ZONE = "zone"
internal const val TONIGHT_PRECISION_CITY = "city"
internal val TONIGHT_VALID_PRECISIONS = setOf(TONIGHT_PRECISION_ZONE, TONIGHT_PRECISION_CITY)

// Tonight T2 "Plan later tonight": a session may start at most this far ahead (server-enforced).
internal val TONIGHT_MAX_START_AHEAD: Duration = Duration.ofHours(12)

// A start this close to now is "now" (live at once): the client's clock and the request take a moment.
internal val TONIGHT_START_NOW_TOLERANCE: Duration = Duration.ofMinutes(1)

// A start this far in the past is still read as "now" (clock skew); anything earlier is refused.
internal val TONIGHT_START_PAST_TOLERANCE: Duration = Duration.ofMinutes(5)

// Tonight T2 "looking for": the member kinds (TonightMemberKinds); empty = anyone.
internal val TONIGHT_VALID_LOOKING_FOR: Set<String> =
    com.pynapli.shared.network.dto.TonightMemberKinds.all
        .toSet()
