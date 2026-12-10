package com.pynapli.app.notifications

import com.pynapli.app.AppDeepLinkStateHolder
import com.pynapli.app.activity.ActivityTabUi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** Where tapping a push lands: an [AppDeepLinkStateHolder] target plus the optional detail for it. */
data class PushDeepLink(
    val target: String,
    val activityTab: String? = null,
    val activityEventId: String? = null,
    val conversationId: String? = null,
    val openActorUserId: String? = null,
)

/** The text a drawn OS notification shows. */
data class PushCopy(
    val title: String,
    val body: String,
)

/**
 * Pure push rules for the platform shells (AC-6, A4/A24), kept here so they are unit-tested in
 * commonTest: androidApp has no test source set. The Android FirebaseMessagingService and MainActivity
 * are thin translations of these into a notification and an Intent.
 */
object PushNotificationRules {
    /**
     * Kinds the app already announces with its in-app banner while it is in front (AppEffects): a message
     * (the unread-count banner) and the Activity kinds whose event type is in ActivityBadgeRules.BADGE_EVENT_TYPES
     * (ActivityStateHolder.banners fires only when the newest badge time rises; push kind `like` is event
     * type `swipe_like`). Their OS notification is skipped in the foreground, so one flirt is one alert
     * (A24), as on Tinder and Grindr. Everything else still posts: `match` and `profile_view` are not
     * badge types so they never banner, and safety, Playing Tonight, Psync session and partner-link pushes
     * have no banner; an unknown kind fails open. Keep in step with BADGE_EVENT_TYPES.
     */
    private val bannerCoveredKinds =
        setOf(
            "message",
            "like",
            "pineapple_like",
            "flirt",
            "album_request",
            "album_granted",
            "partner_chat_invite",
            "psync_invite",
        )

    private val safetyKinds =
        setOf(
            "system_safety",
            "safety_check_in_due",
            "safety_overdue_self",
            "safety_partner_shared",
            "safety_partner_overdue",
            "safety_partner_ok",
        )

    /** Body every non-safety push shows under the discreet launcher alias: says nothing about the app. */
    const val DISCREET_BODY = "New update"

    /** True when a push of [kind] should not be drawn because the app is in front (A24). */
    fun suppressWhileForeground(
        kind: String?,
        appInForeground: Boolean,
    ): Boolean = appInForeground && kind in bannerCoveredKinds

    fun isSafetyKind(kind: String?): Boolean = kind in safetyKinds

    /**
     * The text to draw. AC-6: Android pushes are data-only, so the copy arrives as the `title`/`body`
     * data keys; [legacyTitle]/[legacyBody] are a notification block from an older server, then the
     * kind's own fallback. Under the discreet launcher alias the title is the alias's label (the
     * "Calculator" disguise) and the body is neutral, except safety kinds, whose copy is already neutral
     * and has to stay readable.
     */
    fun copyFor(
        data: Map<String, String>,
        legacyTitle: String? = null,
        legacyBody: String? = null,
        discreetLabel: String? = null,
    ): PushCopy {
        val kind = data["kind"]
        val body = data["body"]?.takeIf { it.isNotBlank() } ?: legacyBody?.takeIf { it.isNotBlank() } ?: fallbackBody(kind)
        if (discreetLabel != null) {
            return PushCopy(title = discreetLabel, body = if (isSafetyKind(kind)) body else DISCREET_BODY)
        }
        val title = data["title"]?.takeIf { it.isNotBlank() } ?: legacyTitle?.takeIf { it.isNotBlank() } ?: fallbackTitle(kind)
        return PushCopy(title = title, body = body)
    }

    /** The deep link for a push's data map (or the same keys as Intent extras). */
    fun deepLinkFor(data: Map<String, String>): PushDeepLink {
        val payload = data["payload"].orEmpty().toJsonMap()
        val kind = data["kind"] ?: payload["kind"]
        // Matches open in Messages (new-matches rail). Pushes queued before the server switched match
        // pushes to the messages target still say target=activity, activityTab=matches.
        val target =
            if (kind == "match") {
                AppDeepLinkStateHolder.TARGET_MESSAGES
            } else {
                data["target"] ?: payload["target"] ?: targetForKind(kind)
            }
        return PushDeepLink(
            target = target,
            activityTab = data["activityTab"] ?: payload["activityTab"] ?: activityTabForKind(kind),
            activityEventId = data["activityEventId"] ?: payload["activityEventId"],
            conversationId = data["conversationId"] ?: payload["conversationId"] ?: if (kind == "message") data["subjectId"] else null,
            // "X shared their private album" opens their profile with the album ready to view.
            openActorUserId = if (kind == "album_granted") data["ownerUserId"] ?: payload["ownerUserId"] else null,
        )
    }

    /**
     * Fallback for a launch Intent that carries a push's raw FCM data as extras instead of our deep-link
     * extras: a notification the system drew from an older server's notification block. Only when the
     * extras name a kind, so a plain launcher start is never sent to Activity.
     */
    fun deepLinkFromRawExtras(extras: Map<String, String>): PushDeepLink? =
        if (extras["kind"].isNullOrBlank()) null else deepLinkFor(extras)

    fun targetForKind(kind: String?): String =
        when (kind) {
            // Matches now open in Messages (new-matches rail), not Activity.
            "message",
            "match",
            -> AppDeepLinkStateHolder.TARGET_MESSAGES
            "flirt",
            "like",
            "pineapple_like",
            "profile_view",
            "album_request",
            "partner_chat_invite",
            -> AppDeepLinkStateHolder.TARGET_ACTIVITY
            // Pushes queued before the server sent an explicit target still land in the right place.
            "tonight_invite",
            "tonight_reminder",
            "tonight_accepted",
            "tonight_declined",
            "tonight_ended",
            "tonight_check_in_proposed",
            "tonight_check_in_declined",
            -> AppDeepLinkStateHolder.TARGET_TONIGHT
            // P-3: the session pushes carry target=psync too; this is only the fallback.
            "psync_invite",
            "psync_deck_ready",
            "psync_partner_finished",
            "psync_results",
            -> AppDeepLinkStateHolder.TARGET_PSYNC
            // Safety check-in: Playing Tonight with the safety sheet open.
            "safety_check_in_due",
            "safety_overdue_self",
            "safety_partner_shared",
            "safety_partner_overdue",
            "safety_partner_ok",
            -> AppDeepLinkStateHolder.TARGET_SAFETY
            // Link invites are answered in the linked-partner panel; they never appear in Activity.
            "profile_link_invite",
            "profile_link_accepted",
            -> AppDeepLinkStateHolder.TARGET_PARTNER
            else -> AppDeepLinkStateHolder.TARGET_ACTIVITY
        }

    fun activityTabForKind(kind: String?): String? =
        when (kind) {
            "profile_view" -> ActivityTabUi.Views.apiValue
            // S2-6a: likes and Pineapple Likes land in the Flirts tab (Likes You).
            "flirt", "like", "pineapple_like" -> ActivityTabUi.Flirts.apiValue
            "album_request",
            "album_granted",
            "partner_chat_invite",
            "psync_invite",
            -> ActivityTabUi.Requests.apiValue
            else -> null
        }

    fun fallbackTitle(kind: String?): String =
        when (kind) {
            "message" -> "New message"
            "match" -> "New match"
            "like" -> "New like"
            "pineapple_like" -> "New Pineapple Like"
            "flirt" -> "New activity"
            "profile_view" -> "New activity"
            "album_request" -> "Album request"
            "partner_chat_invite" -> "Chat invite"
            "safety_check_in_due" -> "Time to check in"
            "safety_overdue_self" -> "Your check-in is overdue"
            else -> "New update"
        }

    fun fallbackBody(kind: String?): String =
        when (kind) {
            "message" -> "Open messages"
            "match",
            "like",
            "pineapple_like",
            "flirt",
            "profile_view",
            "album_request",
            "partner_chat_invite",
            -> "Open Activity"
            else -> "Tap to open"
        }

    private fun String.toJsonMap(): Map<String, String> =
        runCatching {
            Json.parseToJsonElement(this).jsonObject.mapValues { (_, value) ->
                if (value is JsonPrimitive) value.content else value.toString()
            }
        }.getOrDefault(emptyMap())
}
