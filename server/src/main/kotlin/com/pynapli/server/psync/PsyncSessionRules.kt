package com.pynapli.server.psync

import com.pynapli.server.discovery.discoveryFiltersFrom
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import java.time.Duration

internal const val PSYNC_STATUS_INVITED = "invited"
internal const val PSYNC_STATUS_CONFIGURING = "configuring"
internal const val PSYNC_STATUS_READY = "ready"
internal const val PSYNC_STATUS_ACTIVE = "active"
internal const val PSYNC_STATUS_PAUSED = "paused"
internal const val PSYNC_STATUS_COMPLETED = "completed"
internal const val PSYNC_STATUS_CANCELLED = "cancelled"
internal const val PSYNC_ROLE_INITIATOR = "initiator"
internal const val PSYNC_ROLE_PARTNER = "partner"
internal const val PSYNC_CONSENT_PENDING = "pending"
internal const val PSYNC_CONSENT_ACCEPTED = "accepted"
internal const val PSYNC_CONSENT_DENIED = "denied"
internal const val PSYNC_MIN_DECK_SIZE = 1
internal const val PSYNC_MAX_DECK_SIZE = 50

// Oversample ceiling for the ranker so cross-partner filtering still yields deckSize.
internal const val PSYNC_MAX_RANK_LIMIT = 60

internal const val PSYNC_ACTION_PINEAPPLE_LIKE = "pineapple_like"

// P-2 M3: the deal found nobody for the agreed setup.
internal const val PSYNC_DECK_EMPTY = "PSYNC_DECK_EMPTY"
internal val PSYNC_VALID_ACTIONS = setOf("like", "pass", PSYNC_ACTION_PINEAPPLE_LIKE)

// Non-terminal: a session that still has a future (negotiating or live). Terminal =
// completed/expired/cancelled.
internal val PSYNC_NON_TERMINAL_STATUSES = setOf("invited", "configuring", "ready", "active", "paused")
internal val PSYNC_TERMINAL_STATUSES = setOf("completed", "expired", "cancelled")

// Filters can be re-suggested while negotiating or once ready (re-opens negotiation).
internal val PSYNC_SUGGESTABLE_STATUSES = setOf("invited", "configuring", "ready")

// Sweep these to 'expired' when past expires_at: sessions that never started, so nothing was swiped.
internal val PSYNC_EXPIRABLE_STATUSES = setOf("invited", "configuring", "ready")

// A started session has a deck and possibly decisions. Past its deadline, on leave, or when the
// partner link ends, it is resolved like a finished one instead of being discarded.
internal val PSYNC_STARTED_STATUSES = setOf(PSYNC_STATUS_ACTIVE, PSYNC_STATUS_PAUSED)

internal val PSYNC_NON_TERMINAL_STATUS_LIST = PSYNC_NON_TERMINAL_STATUSES.joinToString(", ") { "'$it'" }
internal val PSYNC_EXPIRABLE_STATUS_LIST = PSYNC_EXPIRABLE_STATUSES.joinToString(", ") { "'$it'" }

// PSYNC_SPEC Edge Cases: "Partner ignores invite -> Invite expires." An invite (and a setup that is
// agreed but never started) lapses 24 hours after it was sent: a day lets a partner in another time
// zone, or asleep, answer, and it frees the couple's one open-session slot within the same day.
internal val PSYNC_INVITE_TTL: Duration = Duration.ofHours(24)

// M1 (P-2): a started session has 24 hours from the deal (activation), however long the invite took.
// Pausing does not extend it: one fixed deadline both partners can see.
internal val PSYNC_SESSION_WINDOW: Duration = Duration.ofHours(24)

/** The deadline of a session dealt at [dealtAt]. The deal's card tokens and `expires_at` both use it. */
internal fun psyncSessionDeadline(dealtAt: java.time.Instant): java.time.Instant = dealtAt.plus(PSYNC_SESSION_WINDOW)

// The rolling window the per-couple session limit (EntitlementPolicy.psyncDailySessionLimit) counts over.
internal val PSYNC_SESSION_LIMIT_WINDOW: Duration = Duration.ofHours(24)

internal fun requirePsyncDeckSize(deckSize: Int) {
    if (deckSize !in PSYNC_MIN_DECK_SIZE..PSYNC_MAX_DECK_SIZE) {
        throw PsyncException("INVALID_PSYNC_DECK_SIZE")
    }
}

/**
 * Founder decision 2 (2026-11-26): every Psync filter is free, like the Grid and Swipe. The filters are
 * validated here, and lifestyle tags still need the age-verified suggester (safety, not payment).
 */
internal suspend fun requirePsyncFiltersAllowed(
    filters: SwipeDeckRequestDto,
    isAgeVerified: suspend () -> Boolean,
) {
    val discovery =
        discoveryFiltersFrom(
            minimumAge = filters.minimumAge,
            maximumAge = filters.maximumAge,
            relationshipContexts = filters.relationshipContexts,
            linkedOnly = filters.linkedOnly,
            verifiedOnly = filters.verifiedOnly,
            facePhotoVerifiedOnly = filters.facePhotoVerifiedOnly,
            ageVerifiedOnly = filters.ageVerifiedOnly,
            discoveryStyles = filters.discoveryStyles,
            lifestyleTags = filters.lifestyleTags,
            boundaryItems = filters.boundaryItems,
            logisticsTags = filters.logisticsTags,
            intents = filters.intents,
            verifiedPreferred = filters.verifiedPreferred,
            verifiedCouplesOnly = filters.verifiedCouplesOnly,
            partnerGenders = filters.partnerGenders,
            partnerMinimumAge = filters.partnerMinimumAge,
            partnerMaximumAge = filters.partnerMaximumAge,
            partnerOrientations = filters.partnerOrientations,
            partnerVerifiedOnly = filters.partnerVerifiedOnly,
            excludeSingleMen = filters.excludeSingleMen,
        ) { PsyncException("INVALID_PSYNC_FILTER") }
    if (discovery.lifestyleTags.isNotEmpty() && !isAgeVerified()) {
        throw PsyncException("AGE_VERIFICATION_REQUIRED")
    }
}
