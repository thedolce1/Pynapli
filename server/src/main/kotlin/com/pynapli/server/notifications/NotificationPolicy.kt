package com.pynapli.server.notifications

import com.pynapli.shared.network.dto.NotificationDetailLevel
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal fun NotificationPreferencesRecord.allows(kind: String): Boolean =
    when (kind) {
        NotificationKind.MESSAGE -> messagesEnabled
        NotificationKind.MATCH -> matchesEnabled
        NotificationKind.FLIRT -> activityEnabled && flirtsEnabled
        // S2-6a: likes land in Activity's Flirts tab, so they follow the same switches as flirts.
        NotificationKind.LIKE,
        NotificationKind.PINEAPPLE_LIKE,
        -> activityEnabled && flirtsEnabled
        NotificationKind.PROFILE_VIEW -> activityEnabled
        NotificationKind.ALBUM_REQUEST,
        NotificationKind.ALBUM_GRANTED,
        -> activityEnabled && albumRequestsEnabled
        NotificationKind.PROFILE_LINK_INVITE,
        NotificationKind.PROFILE_LINK_ACCEPTED,
        NotificationKind.PARTNER_CHAT_INVITE,
        NotificationKind.TONIGHT_INVITE,
        NotificationKind.TONIGHT_ACCEPTED,
        NotificationKind.TONIGHT_DECLINED,
        NotificationKind.TONIGHT_ENDED,
        NotificationKind.TONIGHT_CHECK_IN_PROPOSED,
        NotificationKind.TONIGHT_CHECK_IN_DECLINED,
        NotificationKind.PSYNC_INVITE,
        // P-3: the rest of a Psync session follows the same partner switch as its invite.
        NotificationKind.PSYNC_DECK_READY,
        NotificationKind.PSYNC_PARTNER_FINISHED,
        NotificationKind.PSYNC_RESULTS,
        -> partnerInvitesEnabled
        NotificationKind.TONIGHT_REMINDER -> activityEnabled
        NotificationKind.SYSTEM_SAFETY -> systemSafetyEnabled
        // The member armed this timer tonight: their own reminders always go through.
        NotificationKind.SAFETY_CHECK_IN_DUE,
        NotificationKind.SAFETY_OVERDUE_SELF,
        -> true
        // The partner's side follows their safety-notification switch (on by default).
        NotificationKind.SAFETY_PARTNER_SHARED,
        NotificationKind.SAFETY_PARTNER_OVERDUE,
        NotificationKind.SAFETY_PARTNER_OK,
        -> systemSafetyEnabled
        else -> false
    }

internal fun notificationCopy(
    kind: String,
    detailLevel: String,
): NotificationCopy {
    if (detailLevel == NotificationDetailLevel.DISCREET) {
        return NotificationCopy(
            title = "Pynapli",
            body = "You have a new update.",
        )
    }

    return when (kind) {
        NotificationKind.MESSAGE -> NotificationCopy("New message", "Someone sent you a message.")
        NotificationKind.MATCH -> NotificationCopy("New match", "You have a new match.")
        NotificationKind.FLIRT -> NotificationCopy("New flirt", "Someone flirted with you.")
        NotificationKind.LIKE -> NotificationCopy("New like", "Someone liked you.")
        NotificationKind.PINEAPPLE_LIKE -> NotificationCopy("New Pineapple Like", "Someone sent you a Pineapple Like.")
        NotificationKind.PROFILE_VIEW -> NotificationCopy("New activity", "Someone viewed your profile.")
        NotificationKind.ALBUM_REQUEST ->
            NotificationCopy(
                "Private album request",
                "Someone requested access to your private album.",
            )
        NotificationKind.ALBUM_GRANTED ->
            NotificationCopy(
                "Private album shared",
                "Someone shared their private album with you.",
            )
        NotificationKind.PROFILE_LINK_INVITE ->
            NotificationCopy(
                "Profile link invite",
                "Someone invited you to link profiles.",
            )
        NotificationKind.PROFILE_LINK_ACCEPTED ->
            NotificationCopy(
                "Profile link accepted",
                "Your profile link invite was accepted.",
            )
        NotificationKind.PARTNER_CHAT_INVITE ->
            NotificationCopy(
                "Chat invite",
                "Your linked partner invited you to a chat.",
            )
        NotificationKind.TONIGHT_INVITE ->
            NotificationCopy(
                "Playing Tonight invite",
                "Your linked partner wants to go live tonight.",
            )
        NotificationKind.PSYNC_INVITE ->
            NotificationCopy(
                "Psync invite",
                "Your linked partner wants to swipe together.",
            )
        // P-3: calm and nameless (lock screens are public); the deck and the recap say who.
        NotificationKind.PSYNC_DECK_READY ->
            NotificationCopy(
                "Psync",
                "Your Psync deck is ready.",
            )
        NotificationKind.PSYNC_PARTNER_FINISHED ->
            NotificationCopy(
                "Psync",
                "Your partner has finished the deck.",
            )
        NotificationKind.PSYNC_RESULTS ->
            NotificationCopy(
                "Psync",
                "Your Psync results are in.",
            )
        NotificationKind.TONIGHT_ACCEPTED ->
            // Tonight T2: also sent when the partner approves a session planned for later, so the copy
            // says "joined", not "live now".
            NotificationCopy(
                "Your partner is in",
                "Your partner joined your Playing Tonight session.",
            )
        // Neutral on purpose (PLAYING_TONIGHT_SPEC: a decline is never a public signal).
        NotificationKind.TONIGHT_DECLINED ->
            NotificationCopy(
                "Playing Tonight",
                "Your partner can't join tonight.",
            )
        NotificationKind.TONIGHT_ENDED ->
            NotificationCopy(
                "Playing Tonight ended",
                "Your partner ended tonight's session.",
            )
        // T4b: neutral on purpose; never the venue (lock screens, shared devices).
        NotificationKind.TONIGHT_CHECK_IN_PROPOSED ->
            NotificationCopy(
                "Playing Tonight",
                "Your partner suggested a change to tonight's session.",
            )
        NotificationKind.TONIGHT_CHECK_IN_DECLINED ->
            NotificationCopy(
                "Playing Tonight",
                "Tonight's session is staying as it was.",
            )
        NotificationKind.TONIGHT_REMINDER ->
            NotificationCopy(
                "Playing Tonight ending soon",
                "Your session ends in about 15 minutes.",
            )
        NotificationKind.SYSTEM_SAFETY -> NotificationCopy("Pynapli safety", "You have a safety update.")
        // Calm and short: these can show on a lock screen.
        NotificationKind.SAFETY_CHECK_IN_DUE ->
            NotificationCopy("Time to check in", "Tap to let the people you chose know you're OK.")
        NotificationKind.SAFETY_OVERDUE_SELF ->
            NotificationCopy("Your check-in is overdue", "We've let the people you chose know. Tap if you're OK.")
        NotificationKind.SAFETY_PARTNER_SHARED ->
            NotificationCopy("Your partner shared their night", "You'll see their check-ins in Pynapli tonight.")
        NotificationKind.SAFETY_PARTNER_OVERDUE ->
            NotificationCopy("Your partner missed a check-in", "They haven't checked in yet. You may want to reach them.")
        NotificationKind.SAFETY_PARTNER_OK ->
            NotificationCopy("Your partner checked in", "They've let you know they're OK.")
        else -> NotificationCopy("Pynapli", "You have a new update.")
    }
}

internal fun Map<String, String>.toPayloadJson(
    kind: String,
    detailLevel: String,
): String {
    val payload =
        buildMap<String, JsonElement> {
            put("kind", JsonPrimitive(kind))
            put("detailLevel", JsonPrimitive(detailLevel))
            this@toPayloadJson.forEach { (key, value) ->
                put(key, JsonPrimitive(value))
            }
        }
    return JsonObject(payload).toString()
}

internal fun NotificationEventDraft.throttlePolicy(kind: String): NotificationThrottlePolicy? =
    when (kind) {
        NotificationKind.MESSAGE ->
            subjectId?.let { conversationId ->
                NotificationThrottlePolicy(
                    key = "message:$recipientUserId:conversation:$conversationId",
                    windowSeconds = MESSAGE_THREAD_WINDOW_SECONDS,
                )
            }
        NotificationKind.FLIRT ->
            actorUserId?.let { actorUserId ->
                NotificationThrottlePolicy(
                    key = "flirt:$recipientUserId:actor:$actorUserId",
                    windowSeconds = SOCIAL_ACTOR_WINDOW_SECONDS,
                )
            }
        NotificationKind.PROFILE_VIEW ->
            NotificationThrottlePolicy(
                key = "profile_view:$recipientUserId",
                windowSeconds = PROFILE_VIEW_WINDOW_SECONDS,
            )
        // S2-6a: at most one LIKE push per recipient per window (whoever liked; later likes in the window
        // send nothing); Pineapple Likes per sender, like flirts.
        NotificationKind.LIKE ->
            NotificationThrottlePolicy(
                key = "like:$recipientUserId",
                windowSeconds = LIKE_RECIPIENT_WINDOW_SECONDS,
            )
        NotificationKind.PINEAPPLE_LIKE ->
            actorUserId?.let { actorUserId ->
                NotificationThrottlePolicy(
                    key = "pineapple_like:$recipientUserId:actor:$actorUserId",
                    windowSeconds = SOCIAL_ACTOR_WINDOW_SECONDS,
                )
            }
        NotificationKind.ALBUM_REQUEST ->
            actorUserId?.let { actorUserId ->
                NotificationThrottlePolicy(
                    key = "album_request:$recipientUserId:actor:$actorUserId",
                    windowSeconds = SOCIAL_ACTOR_WINDOW_SECONDS,
                )
            }
        else -> null
    }
