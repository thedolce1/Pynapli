package com.pynapli.app.activity

import com.pynapli.app.time.relativeTimeLabel
import com.pynapli.shared.activity.ActivityBadgeRules
import com.pynapli.shared.network.dto.ActivityEventDto
import kotlinx.datetime.TimeZone
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

internal fun ActivityEventDto.activityText(): String =
    when (type) {
        "profile_view" -> if (count > 1) "viewed you ${count}x" else "viewed you"
        "flirt" -> if (count > 1) "sent Sparks ${count}x" else "sent a Spark"
        "album_request" -> if (count > 1) "requested album access ${count}x" else "requested album access"
        "swipe_like" -> if (pairDisplayName != null) "liked you together" else "liked you"
        "pineapple_like" ->
            when {
                pairDisplayName != null -> "sent you Pineapples together"
                noteText != null -> "sent a Pineapple with a note"
                else -> "sent a Pineapple"
            }
        "match" -> "matched with you"
        "album_granted" -> "shared their private album with you"
        "partner_chat_invite" -> "sent a chat invite"
        "psync_invite" -> "invited you to Psync"
        "psync_started" -> "started Psync with you"
        "psync_recap" -> "finished Psync with you. Your recap is ready"
        "psync_expired" -> "Psync session expired"
        else -> "interacted with you"
    }

/**
 * A21: a Likes You / Viewed Me tile's caption: what they did (naming a couple, whose tile shows one photo) and how
 * long ago, on the viewer's clock ("viewed you" · "2h"). Two parts, so a long "what" ellipsizes and the time never
 * does. [nowMillis] and [zone] are for tests.
 */
@OptIn(ExperimentalTime::class)
internal fun ActivityEventDto.tileCaption(
    nowMillis: Long = Clock.System.now().toEpochMilliseconds(),
    zone: TimeZone = TimeZone.currentSystemDefault(),
): ActivityTileCaption =
    ActivityTileCaption(
        what = if (pairDisplayName != null) "${displayNames()} ${activityText()}" else activityText(),
        ago = relativeTimeLabel(occurredAt, nowMillis, zone),
    )

/** A21: a tile caption's two parts; [ago] is empty when the time can't be read. */
internal data class ActivityTileCaption(
    val what: String,
    val ago: String,
)

/** "Maya & Alex" for a like a linked couple made together in Psync; otherwise the actor's name. */
internal fun ActivityEventDto.displayNames(): String = pairDisplayName?.let { "$actorDisplayName & $it" } ?: actorDisplayName

/**
 * P-3b: what answering this like said, naming exactly who matched (the response's `match` and
 * `pairMatch`): "It's a match with Maya & Alex", "It's a match with Maya" when only Maya went through,
 * or "You liked … back" when nobody matched. A second match outside the row (a together match made by
 * liking one partner back) reads as "… and their partner".
 */
internal fun ActivityEventDto.likeBackFeedback(response: com.pynapli.shared.network.dto.SwipeActionResponseDto): String {
    val matchedIds = listOfNotNull(response.match?.matchedUserId, response.pairMatch?.matchedUserId).distinct()
    if (matchedIds.isEmpty()) return "You liked ${displayNames()} back."
    val names =
        matchedIds
            .sortedBy { it != actorUserId }
            .map { id ->
                when (id) {
                    actorUserId -> actorDisplayName
                    pairUserId -> pairDisplayName ?: "their partner"
                    else -> "their partner"
                }
            }
    val who = if (names.size == 2 && names[1] == "their partner") "${names[0]} and their partner" else names.joinToString(" & ")
    return "It's a match with $who. Say hi in Messages."
}

/** P-3b R4: a like row can still be answered (older servers send no state: offer it). */
internal fun ActivityEventDto.likeBackOffered(): Boolean = !matched && likeBackAvailable != false

/**
 * AC-2 badges (A16): a row renders as new exactly when it lights the badge: an unseen row of the shared badge list
 * (ActivityBadgeRules, which the server's summary reads too); an album request only while pending. A Psync invite
 * carries no session state yet (AC-9), so an unseen one renders as new until the tab is opened.
 */
internal fun ActivityEventDto.isUnreadBadgeActivity(): Boolean =
    !seen &&
        type in ActivityBadgeRules.BADGE_EVENT_TYPES &&
        (type != ActivityBadgeRules.ALBUM_REQUEST || albumRequestStatus == null || albumRequestStatus == "pending")
