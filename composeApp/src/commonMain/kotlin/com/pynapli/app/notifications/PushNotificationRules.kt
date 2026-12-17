package com.pynapli.app.notifications

import com.pynapli.app.AppDeepLinkStateHolder
import com.pynapli.app.activity.ActivityStateHolder
import com.pynapli.app.activity.ActivityTabUi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** Where tapping a push lands: an [AppDeepLinkStateHolder] target plus the optional detail for it. */
data class PushDeepLink(
    val target: String,
    val activityTab: String? = null,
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
     * badge types so they never banner, and safety, other Playing Tonight, Psync session and partner-link
     * pushes have no banner; an unknown kind fails open. Keep in step with BADGE_EVENT_TYPES.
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
            // AC-6 (plan AC-9): a partner's Tonight proposal is a Requests badge row now, so its banner covers it,
            // but only when the server says the row was written (rowFlaggedKinds).
            "tonight_invite",
        )

    /**
     * Banner-covered kinds whose Requests row the server writes best effort: their push is skipped in the
     * foreground only when its payload carries [REQUESTS_ROW_KEY] = "true" (the row, and so the banner, exist).
     * Without the flag the OS notification draws, so a failed row write never leaves the member unalerted.
     */
    private val rowFlaggedKinds = setOf("tonight_invite")

    /** Payload key the server sets ("true") when the push's Requests row was written (TonightProposalCoordinator). */
    const val REQUESTS_ROW_KEY = "requestsRow"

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

    /**
     * How long after the app comes to the front banner-covered kinds still post as OS notifications. It is
     * the in-app banner's own quiet window ([ActivityStateHolder.RESUME_QUIET_WINDOW]: the resume reconnect
     * never banners inside it), so a push landing right after a resume is announced by one of the two, never
     * by neither. One constant: change it there and both move together.
     */
    val FOREGROUND_GRACE_MILLIS: Long = ActivityStateHolder.RESUME_QUIET_WINDOW.inWholeMilliseconds

    /**
     * True when a push of [kind] should not be drawn because the app is in front and its banner announces it
     * (A24). [foregroundSinceMillis] is when the app last came to the front (null while it is stopped) and
     * [nowMillis] is the same monotonic clock now (Android: SystemClock.elapsedRealtime). Within
     * [FOREGROUND_GRACE_MILLIS] of that resume the push still draws. [data] is the push's raw data map; it
     * matters only for [rowFlaggedKinds], which are skipped only when its `payload` JSON carries [REQUESTS_ROW_KEY].
     * MC-5: the [MISSED_NOTIFICATIONS_KIND] entry is skipped the same way: the app in front refetches every surface.
     */
    fun suppressWhileForeground(
        kind: String?,
        foregroundSinceMillis: Long?,
        nowMillis: Long,
        data: Map<String, String> = emptyMap(),
    ): Boolean =
        foregroundSinceMillis != null &&
            nowMillis - foregroundSinceMillis >= FOREGROUND_GRACE_MILLIS &&
            (kind == MISSED_NOTIFICATIONS_KIND || bannerCovers(kind, data))

    /** A24: the in-app banner announces a push of [kind]; a [rowFlaggedKinds] one only when its Requests row exists. */
    private fun bannerCovers(
        kind: String?,
        data: Map<String, String>,
    ): Boolean =
        kind in bannerCoveredKinds &&
            (kind !in rowFlaggedKinds || data["payload"].orEmpty().toJsonMap()[REQUESTS_ROW_KEY] == "true")

    fun isSafetyKind(kind: String?): Boolean = kind in safetyKinds

    /**
     * The text to draw. AC-6: Android pushes are data-only, so the copy arrives as the `title`/`body`
     * data keys; [legacyTitle]/[legacyBody] are a notification block from an older server, then the
     * kind's own fallback. Under the discreet launcher alias the title is the alias's label (the
     * "Calculator" disguise) and the body never comes from the push: a safety kind gets a fixed neutral
     * line from [discreetSafetyBody] (server copy may name the app), everything else [DISCREET_BODY].
     */
    fun copyFor(
        data: Map<String, String>,
        legacyTitle: String? = null,
        legacyBody: String? = null,
        discreetLabel: String? = null,
    ): PushCopy {
        val kind = data["kind"]
        if (discreetLabel != null) {
            return PushCopy(title = discreetLabel, body = discreetSafetyBody(kind) ?: DISCREET_BODY)
        }
        val body = data["body"]?.takeIf { it.isNotBlank() } ?: legacyBody?.takeIf { it.isNotBlank() } ?: fallbackBody(kind)
        val title = data["title"]?.takeIf { it.isNotBlank() } ?: legacyTitle?.takeIf { it.isNotBlank() } ?: fallbackTitle(kind)
        return PushCopy(title = title, body = body)
    }

    /**
     * The body a safety kind shows under the discreet launcher alias: readable enough to act on, but it never
     * names the app or dating. Null for a non-safety kind.
     */
    fun discreetSafetyBody(kind: String?): String? =
        when (kind) {
            "safety_check_in_due" -> "Check-in reminder. Tap to confirm you're OK."
            "safety_overdue_self" -> "Check-in overdue. Tap to confirm you're OK."
            "safety_partner_shared" -> "Check-ins are on tonight."
            "safety_partner_overdue" -> "A check-in was missed. Tap to see it."
            "safety_partner_ok" -> "A check-in came in. All OK."
            "system_safety" -> "Safety update. Tap to open."
            else -> null
        }

    /**
     * MC-5 (M22): the tray tag a drawn push is posted under, or null for the push's own entry. A message is tagged per
     * chat ([messageTrayTag]), so two chats show two entries, a chat's newer push replaces its older one, and opening
     * the chat clears it ([MessageNotificationTray]). A message without a chat id keeps its own entry.
     */
    fun trayTagFor(data: Map<String, String>): String? {
        val kind = data["kind"] ?: data["payload"].orEmpty().toJsonMap()["kind"]
        if (kind != "message") return null
        return deepLinkFor(data).conversationId?.takeIf { it.isNotBlank() }?.let(::messageTrayTag)
    }

    /** MC-5 (M22): the tray tag of one chat's message notification. */
    fun messageTrayTag(conversationId: String): String = "$MESSAGE_TRAY_TAG_PREFIX$conversationId"

    /** MC-5: every message entry's tray tag starts with this. */
    const val MESSAGE_TRAY_TAG_PREFIX = "message:"

    /**
     * MC-5: the one entry drawn when FCM tells the device it deleted pushes it held (more than 100 waited for an offline
     * device, or it stayed offline about a month). Which kinds were lost is unknown, so it is not a message entry.
     */
    const val MISSED_NOTIFICATIONS_TRAY_TAG = "missed"

    /** MC-5: the missed-notifications entry's own kind; no server push carries it. */
    const val MISSED_NOTIFICATIONS_KIND = "missed_notifications"

    /**
     * MC-5: the data map Android draws when FCM deleted held pushes. Kind-neutral copy (the lost pushes may be likes,
     * Tonight or safety, and message notifications may be off), no chat; it opens the Messages tab, where most lost pushes
     * are from (message pushes are the only non-collapsible kind). [copyFor] still applies the discreet alias. Drawn
     * under [MISSED_NOTIFICATIONS_TRAY_TAG], so a second drop replaces it, reading any chat clears it, and so does sign-out.
     */
    fun missedNotificationsData(): Map<String, String> =
        mapOf(
            "kind" to MISSED_NOTIFICATIONS_KIND,
            "target" to AppDeepLinkStateHolder.TARGET_MESSAGES,
            "title" to MISSED_NOTIFICATIONS_TITLE,
            "body" to fallbackBody(MISSED_NOTIFICATIONS_KIND),
        )

    /** MC-5: the missed-notifications entry's title; says nothing about what, who or how many. */
    const val MISSED_NOTIFICATIONS_TITLE = "New notifications"

    /** The deep link for a push's data map (our own data-only push, drawn by the app). */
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
            conversationId = data["conversationId"] ?: payload["conversationId"] ?: if (kind == "message") data["subjectId"] else null,
            // "X shared their private album" opens their profile with the album ready to view.
            openActorUserId = if (kind == "album_granted") data["ownerUserId"] ?: payload["ownerUserId"] else null,
        )
    }

    /**
     * Fallback for a launch that carries a push's raw FCM data as extras: a notification the system drew
     * from an older server's notification block, which starts the app through its exported launcher alias.
     * Any installed app can start that alias with any extras, so this is navigation only: the target and the
     * tab come from `kind` alone ([targetForKind], [activityTabForKind]). A raw `target`, `payload`, event,
     * conversation or actor id is ignored, so it never opens a specific profile or conversation, and it never
     * yields [AppDeepLinkStateHolder.TARGET_SAFETY_OK] (a safety kind only opens the safety sheet). Null
     * without a kind, so a plain launcher start is never sent to Activity.
     */
    fun deepLinkFromRawExtras(extras: Map<String, String>): PushDeepLink? {
        val kind = extras["kind"]?.takeIf { it.isNotBlank() } ?: return null
        val target =
            targetForKind(kind).takeUnless { it == AppDeepLinkStateHolder.TARGET_SAFETY_OK }
                ?: AppDeepLinkStateHolder.TARGET_SAFETY
        return PushDeepLink(target = target, activityTab = activityTabForKind(kind))
    }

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
