package com.pynapli.server.notifications

/**
 * S2-6a review: whether a queued push still describes something true when it is about to be sent.
 * [NotificationDispatchService] skips one that no longer holds (`NO_LONGER_LIVE`) instead of sending it,
 * whether it waited for quiet hours, a retry or the next dispatch tick. Kinds an implementation does not
 * know answer true.
 */
fun interface NotificationDispatchLiveness {
    suspend fun stillOwed(notification: NotificationDeliveryRecord): Boolean
}
