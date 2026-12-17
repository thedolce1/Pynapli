package com.pynapli.app.messages

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/** The app's name in a browser tab, and the title a tab shows with nothing unread. */
const val APP_TAB_TITLE: String = "Pynapli"

private const val TAB_TITLE_MAX_COUNT = 99

/**
 * MC-6: the web tab's title for [unread] unread messages: "(3) Pynapli", "(99+) Pynapli", or plain "Pynapli" at zero.
 * Unread message counts are fine to show (MESSAGING_SPEC); a people count never is.
 */
fun unreadTabTitle(unread: Int): String =
    when {
        unread <= 0 -> APP_TAB_TITLE
        unread > TAB_TITLE_MAX_COUNT -> "($TAB_TITLE_MAX_COUNT+) $APP_TAB_TITLE"
        else -> "($unread) $APP_TAB_TITLE"
    }

/**
 * MC-6: the unread count a shell shows outside the app (the web tab title and the installed PWA's badge). Zero while
 * signed out, so a shared computer never shows the last account's count; emits only when the number changes.
 */
fun unreadBadgeCount(
    signedIn: Flow<Boolean>,
    unread: Flow<Int>,
): Flow<Int> =
    combine(signedIn, unread) { isSignedIn, count -> if (isSignedIn) count.coerceAtLeast(0) else 0 }
        .distinctUntilChanged()
