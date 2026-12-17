package com.pynapli.app.notifications

/**
 * MC-5 (M22): the OS notification tray, as the common graph needs it. The platform shell implements it (Android:
 * NotificationManager, by the per-chat tag in [PushNotificationRules.messageTrayTag]); the common graph clears a chat's
 * entry once it is read or ends, so an old "New message" never lingers after the chat was opened.
 */
interface MessageNotificationTray {
    /**
     * Clears [conversationId]'s message entry and the [PushNotificationRules.MISSED_NOTIFICATIONS_TRAY_TAG] one (reading
     * any chat answers "New notifications"). Nothing of the other kinds.
     */
    fun clear(conversationId: String)

    /**
     * MC-5: every notification this app posted, of every kind (messages, likes, Tonight, partner link, safety, the
     * missed one). Called on sign-out ([PushRegistrationCoordinator.forgetRegistration]), so the next account or
     * whoever holds the phone never sees the last account's entries.
     */
    fun clearAccountNotifications()
}

/** Shells with no drawn notifications of their own to clear (web, desktop; iOS until its shell clears by id). */
object NoOpMessageNotificationTray : MessageNotificationTray {
    override fun clear(conversationId: String) = Unit

    override fun clearAccountNotifications() = Unit
}
