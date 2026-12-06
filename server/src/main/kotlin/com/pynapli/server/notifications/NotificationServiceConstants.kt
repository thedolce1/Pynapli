package com.pynapli.server.notifications

import com.pynapli.shared.network.dto.NotificationDetailLevel

internal const val MIN_PUSH_TOKEN_LENGTH = 16
internal const val MAX_PUSH_TOKEN_LENGTH = 4096
internal const val MAX_APP_VERSION_LENGTH = 40
internal const val MAX_LOCALE_LENGTH = 32
internal const val MAX_TIMEZONE_LENGTH = 64
internal const val MIN_QUIET_HOURS_MINUTE = 0
internal const val MAX_QUIET_HOURS_MINUTE = 1439
internal const val MESSAGE_THREAD_WINDOW_SECONDS = 90L
internal const val SOCIAL_ACTOR_WINDOW_SECONDS = 6L * 60L * 60L
internal const val PROFILE_VIEW_WINDOW_SECONDS = 6L * 60L * 60L

// S2-6a: at most one LIKE push per recipient per 4 hours (later likes in the window send nothing).
internal const val LIKE_RECIPIENT_WINDOW_SECONDS = 4L * 60L * 60L

internal val NOTIFICATION_DETAIL_LEVELS =
    setOf(
        NotificationDetailLevel.DISCREET,
        NotificationDetailLevel.STANDARD,
    )
internal val PUSH_PLATFORMS = setOf("android", "ios")
internal val NOTIFICATION_KINDS =
    setOf(
        NotificationKind.MESSAGE,
        NotificationKind.MATCH,
        NotificationKind.LIKE,
        NotificationKind.PINEAPPLE_LIKE,
        NotificationKind.FLIRT,
        NotificationKind.PROFILE_VIEW,
        NotificationKind.ALBUM_REQUEST,
        NotificationKind.ALBUM_GRANTED,
        NotificationKind.PROFILE_LINK_INVITE,
        NotificationKind.PROFILE_LINK_ACCEPTED,
        NotificationKind.PARTNER_CHAT_INVITE,
        NotificationKind.TONIGHT_INVITE,
        NotificationKind.TONIGHT_REMINDER,
        NotificationKind.TONIGHT_ACCEPTED,
        NotificationKind.TONIGHT_DECLINED,
        NotificationKind.TONIGHT_ENDED,
        NotificationKind.TONIGHT_CHECK_IN_PROPOSED,
        NotificationKind.TONIGHT_CHECK_IN_DECLINED,
        NotificationKind.PSYNC_INVITE,
        NotificationKind.PSYNC_DECK_READY,
        NotificationKind.PSYNC_PARTNER_FINISHED,
        NotificationKind.PSYNC_RESULTS,
        NotificationKind.SYSTEM_SAFETY,
        NotificationKind.SAFETY_CHECK_IN_DUE,
        NotificationKind.SAFETY_OVERDUE_SELF,
        NotificationKind.SAFETY_PARTNER_SHARED,
        NotificationKind.SAFETY_PARTNER_OVERDUE,
        NotificationKind.SAFETY_PARTNER_OK,
    )
