package com.pynapli.app.notifications

/**
 * MC-5 (M22): the OS notification tray's message entries, one per chat. The platform shell implements it (Android:
 * NotificationManager, by the per-chat tag in [PushNotificationRules.messageTrayTag]); the common graph clears a chat's
 * entry once it is read or ends, so an old "New message" never lingers after the chat was opened.
 */
interface MessageNotificationTray {
    fun clear(conversationId: String)

    /**
     * MC-5: every message entry (each chat's and the missed-messages one, every [PushNotificationRules.isMessageTrayTag]
     * tag). Called on sign-out ([PushRegistrationCoordinator.forgetRegistration]), so the next account or whoever holds
     * the phone never sees the last account's entries.
     */
    fun clearAll()
}

/** Shells with no drawn message notifications of their own (web, desktop; iOS until its shell clears by id). */
object NoOpMessageNotificationTray : MessageNotificationTray {
    override fun clear(conversationId: String) = Unit

    override fun clearAll() = Unit
}
