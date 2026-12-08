package com.pynapli.app.psync

import androidx.compose.runtime.Immutable
import com.pynapli.shared.distance.DiscoveryRadiusSteps
import com.pynapli.shared.distance.formatDistanceForUnit
import com.pynapli.shared.network.dto.PsyncDeckCardDto
import com.pynapli.shared.network.dto.PsyncRecapDto
import com.pynapli.shared.network.dto.PsyncSessionDto
import com.pynapli.shared.network.dto.SwipeCardDto
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * Where the viewer sits in the Psync flow, derived from the server-owned session status.
 * The server is the authority; this is a client convenience for routing the UI.
 */
enum class PsyncPhase {
    IDLE, // no current session
    INVITED, // an invite exists, awaiting approvals
    CONFIGURING, // filters were re-suggested, re-approval needed
    READY, // both approved, awaiting both to tap Start
    ACTIVE, // shared deck live
    PAUSED, // a partner paused
    COMPLETED, // resolved, recap available
    ENDED, // expired or cancelled
    ;

    companion object {
        /** Over, one way or another: nothing more to do in this session. */
        val FINISHED = setOf(COMPLETED, ENDED)
    }
}

/**
 * Immutable UI state for the Psync surfaces. DTOs never leak past this layer.
 *
 * The [Immutable] annotation makes that contract visible to the Compose compiler, which otherwise
 * infers the class unstable because `deck` is a `List` (an interface it cannot prove immutable) —
 * which in turn makes every composable taking this state non-skippable. Safe here: all fields are
 * `val`, and the deck is only ever replaced (`copy(deck = …map{})`), never mutated in place.
 */
@Immutable
data class PsyncUiState(
    val isLoading: Boolean = false,
    val isMutating: Boolean = false,
    val errorMessage: String? = null,
    // The server's code for [errorMessage], so the screen can offer the right way out (upgrade,
    // link a partner) instead of only showing text.
    val errorCode: String? = null,
    val session: PsyncSessionUi? = null,
    val deck: List<PsyncDeckCardUi> = emptyList(),
    val recap: PsyncRecapUi? = null,
    // A neutral, non-error line: "Nudge sent", "Pat is ready when you are", "You both liked Sam.".
    val notice: String? = null,
    // The partner has been through the whole deck (learned from the realtime channel; never which
    // way they swiped).
    val partnerFinished: Boolean = false,
    // P-2: the largest deck the couple's plan allows, for the setup before an invite (null: unknown).
    val setupMaxDeckSize: Int? = null,
) {
    val phase: PsyncPhase get() = session?.phase ?: PsyncPhase.IDLE

    /**
     * The next move is the partner's and nothing on this screen will change until they make it.
     * While this holds the screen refetches on a slow timer, so a missed realtime update (a dropped
     * socket, a backgrounded tab) can't leave the viewer waiting forever.
     */
    val waitingOnPartner: Boolean
        get() =
            when (phase) {
                PsyncPhase.INVITED, PsyncPhase.CONFIGURING -> session?.awaitingViewerApproval == false
                PsyncPhase.READY -> session?.viewerStarted == true
                PsyncPhase.ACTIVE -> deck.isNotEmpty() && remainingCards.isEmpty()
                PsyncPhase.PAUSED -> true
                else -> false
            }

    /** Cards the viewer has not decided on yet, in deck order. */
    val remainingCards: List<PsyncDeckCardUi> get() = deck.filter { it.viewerAction == null }
}

data class PsyncSessionUi(
    val id: String,
    val status: String,
    val deckSize: Int,
    val isInitiator: Boolean,
    val partnerDisplayName: String?,
    val viewerApproved: Boolean,
    val partnerApproved: Boolean,
    // The setup both partners are agreeing to.
    val filters: SwipeDeckRequestDto = SwipeDeckRequestDto(),
    // Who has tapped Start once both approved.
    val viewerStarted: Boolean = false,
    val partnerStarted: Boolean = false,
    // The initiator's Travel mode destination the deck is dealt at, or null for around their home.
    val locationLabel: String? = null,
    // P-2 M3: both tapped Start and nobody matched this setup; they can change it or try again.
    val deckEmpty: Boolean = false,
    // P-2 M1: when a started session ends (24 hours from the deal). Null before the deal, when the
    // server's deadline is only the invite's.
    val endsAt: String? = null,
    // P-2: the largest deck the couple's plan allows, before the deal. Null: the server didn't say.
    val maxDeckSize: Int? = null,
    // P-4: the farthest radius the couple's plan reaches, before the deal. Null: the server didn't say.
    val maxRadiusMeters: Int? = null,
) {
    val phase: PsyncPhase
        get() =
            when (status) {
                "invited" -> PsyncPhase.INVITED
                "configuring" -> PsyncPhase.CONFIGURING
                "ready" -> PsyncPhase.READY
                "active" -> PsyncPhase.ACTIVE
                "paused" -> PsyncPhase.PAUSED
                "completed" -> PsyncPhase.COMPLETED
                else -> PsyncPhase.ENDED // expired | cancelled
            }

    /**
     * The viewer still needs to approve the current setup: they were invited, or their partner
     * suggested different filters (which resets everyone's approval but the suggester's).
     */
    val awaitingViewerApproval: Boolean
        get() = !viewerApproved && (status == "invited" || status == "configuring")

    /** The partner changed the filters and the viewer has not answered yet. */
    val partnerSuggestedChanges: Boolean
        get() = status == "configuring" && !viewerApproved && partnerApproved

    /**
     * P-4: the one-tap distance suggestion the deck-empty screen offers. The next radius step within the
     * couple's plan reach; at the plan's farthest (short of the largest step) the Store; else nothing.
     */
    val widenOffer: PsyncWidenOffer
        get() {
            val next = DiscoveryRadiusSteps.nextWiderWithin(filters.radiusMeters, maxRadiusMeters)
            return when {
                next != null -> PsyncWidenOffer.Widen(next)
                maxRadiusMeters != null && maxRadiusMeters < DiscoveryRadiusSteps.MAX_METERS -> PsyncWidenOffer.Upgrade
                else -> PsyncWidenOffer.None
            }
        }

    /** The setup in plain words, one line per fact, for both the inviter and the invitee. */
    fun setupSummary(distanceUnit: String): List<String> =
        buildList {
            add("$deckSize profiles")
            val radius = formatDistanceForUnit(filters.radiusMeters, fallbackLabel = null, distanceUnit = distanceUnit)
            // The deck is dealt around the initiator: say so, and say when that's a trip.
            add(
                when {
                    locationLabel != null -> "Within $radius of $locationLabel (Travel mode)"
                    isInitiator -> "Within $radius of you"
                    else -> "Within $radius of ${partnerDisplayName ?: "your partner"}"
                },
            )
            val lo = filters.minimumAge
            val hi = filters.maximumAge
            when {
                lo != null && hi != null -> add("Ages $lo to $hi")
                lo != null -> add("Ages $lo and up")
                hi != null -> add("Ages up to $hi")
            }
            if (filters.verifiedOnly) add("Verified only")
            if (filters.verifiedCouplesOnly) add("Verified couples only")
            if (filters.linkedOnly == true) add("Linked partners only")
            // Plan G2-3: applied from both partners' views (the stricter one wins).
            if (filters.excludeSingleMen) add("No single men")
            val partnerFilters =
                listOf(
                    filters.partnerGenders.isNotEmpty(),
                    filters.partnerMinimumAge != null || filters.partnerMaximumAge != null,
                    filters.partnerOrientations.isNotEmpty(),
                    filters.partnerVerifiedOnly,
                ).count { it }
            if (partnerFilters > 0) add(if (partnerFilters == 1) "1 partner filter" else "$partnerFilters partner filters")
            if (filters.withPhotosOnly) add("With photos")
            val more =
                filters.discoveryStyles.size + filters.intents.size + filters.lifestyleTags.size + filters.logisticsTags.size +
                    filters.genders.size + filters.orientations.size
            if (more > 0) add(if (more == 1) "1 more preference" else "$more more preferences")
        }
}

data class PsyncDeckCardUi(
    val cardToken: String,
    val userId: String,
    val displayName: String,
    val online: Boolean,
    val viewerAction: String?,
    // The full card as dealt (photos, age, distance, badges), rendered by the shared Swipe card.
    val card: SwipeCardDto,
    // P-3: the viewer and their partner both liked this card (server-decided, viewer-scoped: never set
    // from the partner's like alone).
    val bothLiked: Boolean = false,
)

/** [Immutable] for the same reason as [PsyncUiState]: `togetherMatches` is a `List`. */
@Immutable
data class PsyncRecapUi(
    val profilesReviewed: Int,
    val bothLikedCount: Int,
    val togetherMatchCount: Int,
    val soloMatchCount: Int,
    // The partner's solo matches, only when they chose to share them.
    val partnerSoloMatchCount: Int? = null,
    val filtersSummary: String,
    val togetherMatches: List<PsyncMatchUi>,
)

data class PsyncMatchUi(
    val userId: String,
    val displayName: String?,
    // P-8: the couple's group with this person, when the viewer is in it (server-named; opened by id).
    val conversationId: String? = null,
)

fun PsyncSessionDto.toUi(viewerUserId: String?): PsyncSessionUi {
    val viewer = participants.firstOrNull { it.userId == viewerUserId }
    val partner = participants.firstOrNull { it.userId != viewerUserId }
    return PsyncSessionUi(
        id = id,
        status = status,
        deckSize = deckSize,
        isInitiator = initiatorUserId == viewerUserId,
        partnerDisplayName = partner?.displayName,
        viewerApproved = viewer?.approved ?: false,
        partnerApproved = partner?.approved ?: false,
        filters = filters,
        viewerStarted = viewer?.started ?: false,
        partnerStarted = partner?.started ?: false,
        locationLabel = locationLabel,
        deckEmpty = deckEmpty,
        endsAt = expiresAt.takeIf { status == "active" || status == "paused" },
        maxDeckSize = maxDeckSize,
        maxRadiusMeters = maxRadiusMeters,
    )
}

/** P-4: what "Widen distance" can offer on the deck-empty screen. */
sealed interface PsyncWidenOffer {
    /** Suggest [radiusMeters] (the partner approves it, as any suggestion). */
    data class Widen(
        val radiusMeters: Int,
    ) : PsyncWidenOffer

    /** Already at the plan's farthest: a higher plan reaches farther. */
    data object Upgrade : PsyncWidenOffer

    /** Already at the largest radius: nothing to offer. */
    data object None : PsyncWidenOffer
}

/**
 * P-2: the deck sizes a setup may offer: [sizes] up to the plan's [maxDeckSize] (all of them when the
 * server didn't say; it still checks). The server owns the cap; this only hides what it would refuse.
 */
fun psyncOfferedDeckSizes(
    sizes: List<Int>,
    maxDeckSize: Int?,
): List<Int> = if (maxDeckSize == null) sizes else sizes.filter { it <= maxDeckSize }

/**
 * P-2 M1: how long a started session has left, calmly ("Ends in 5 h", "Ends in under an hour"): whole
 * hours rounded down, so it never promises more time than there is, and no minutes or seconds ticking.
 * Null when there is no deadline, it can't be read, or it has passed (the next refetch shows the recap).
 * This is the session window the couple needs to plan around, not a like refill time.
 */
@OptIn(ExperimentalTime::class)
fun psyncTimeLeftLabel(
    endsAt: String?,
    now: Instant,
): String? {
    val end = endsAt?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return null
    val left = end - now
    if (!left.isPositive()) return null
    val hours = left.inWholeHours
    return if (hours >= 1) "Ends in $hours h" else "Ends in under an hour"
}

fun PsyncDeckCardDto.toUi(): PsyncDeckCardUi =
    PsyncDeckCardUi(
        cardToken = cardToken,
        userId = card.userId,
        displayName = card.displayName,
        online = card.online,
        viewerAction = viewerAction,
        card = card,
        bothLiked = bothLiked,
    )

fun PsyncRecapDto.toUi(): PsyncRecapUi =
    PsyncRecapUi(
        profilesReviewed = profilesReviewed,
        bothLikedCount = bothLikedCount,
        togetherMatchCount = togetherMatchCount,
        soloMatchCount = soloMatchCount,
        partnerSoloMatchCount = partnerSoloMatchCount,
        filtersSummary = filtersSummary,
        togetherMatches = togetherMatches.map { PsyncMatchUi(it.targetUserId, it.displayName, conversationId = it.conversationId) },
    )

/** P-3: the calm, passing "You both liked" line, by first name only. */
fun psyncBothLikedNotice(displayName: String): String {
    val firstName = displayName.trim().substringBefore(' ').ifBlank { "them" }
    return "You both liked $firstName."
}
