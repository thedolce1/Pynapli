package com.pynapli.app.notifications

import com.pynapli.app.AppDeepLinkStateHolder
import com.pynapli.app.activity.ActivityTabUi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** AC-6 (A4, A24): what an Android push draws, whether it draws, and where a tap lands. */
class PushNotificationRulesTest {
    @Test
    fun socialAndActivityKindsAreSkippedOnlyWhileTheAppIsInFront() {
        for (kind in listOf("message", "like", "pineapple_like", "flirt", "album_request", "album_granted", "partner_chat_invite", "psync_invite")) {
            assertTrue(PushNotificationRules.suppressWhileForeground(kind, appInForeground = true), kind)
            assertFalse(PushNotificationRules.suppressWhileForeground(kind, appInForeground = false), "$kind: backgrounded or killed always draws")
        }
    }

    @Test
    fun kindsWithoutAnInAppBannerStillPostInTheForeground() {
        val kinds =
            listOf(
                // Not badge types, so ActivityStateHolder never banners them.
                "match",
                "profile_view",
                "system_safety",
                "safety_check_in_due",
                "safety_overdue_self",
                "safety_partner_overdue",
                "tonight_invite",
                "tonight_check_in_proposed",
                "psync_deck_ready",
                "psync_results",
                "profile_link_invite",
                "some_future_kind",
                null,
            )
        for (kind in kinds) {
            assertFalse(PushNotificationRules.suppressWhileForeground(kind, appInForeground = true), "$kind")
        }
    }

    @Test
    fun copyComesFromTheDataKeysThenALegacyBlockThenTheKind() {
        assertEquals(
            PushCopy("New message", "Open messages"),
            PushNotificationRules.copyFor(mapOf("kind" to "message", "title" to "New message", "body" to "Open messages")),
        )
        assertEquals(
            PushCopy("Old title", "Old body"),
            PushNotificationRules.copyFor(mapOf("kind" to "flirt"), legacyTitle = "Old title", legacyBody = "Old body"),
        )
        assertEquals(PushCopy("New activity", "Open Activity"), PushNotificationRules.copyFor(mapOf("kind" to "flirt")))
    }

    @Test
    fun noFallbackNamesTheApp() {
        val copy = PushNotificationRules.copyFor(mapOf("kind" to "unknown_kind"))
        assertFalse(copy.title.contains("Pynapli"))
        assertFalse(copy.body.contains("Pynapli"))
    }

    @Test
    fun theDiscreetAliasTitlesWithItsLabelAndBlanksNonSafetyCopy() {
        val flirt = PushNotificationRules.copyFor(mapOf("kind" to "flirt", "title" to "New flirt", "body" to "Someone sent a spark"), discreetLabel = "Calculator")
        assertEquals(PushCopy("Calculator", PushNotificationRules.DISCREET_BODY), flirt)

        val checkIn = PushNotificationRules.copyFor(mapOf("kind" to "safety_check_in_due", "title" to "Time to check in", "body" to "Tap I'm OK"), discreetLabel = "Calculator")
        assertEquals(PushCopy("Calculator", "Tap I'm OK"), checkIn)
    }

    @Test
    fun aDataPushDeepLinksByKindAndPayload() {
        val flirt = PushNotificationRules.deepLinkFor(mapOf("kind" to "flirt", "payload" to """{"target":"activity","activityTab":"flirts"}"""))
        assertEquals(PushDeepLink(target = AppDeepLinkStateHolder.TARGET_ACTIVITY, activityTab = ActivityTabUi.Flirts.apiValue), flirt)

        val message = PushNotificationRules.deepLinkFor(mapOf("kind" to "message", "subjectId" to "c-1", "payload" to "{}"))
        assertEquals(AppDeepLinkStateHolder.TARGET_MESSAGES, message.target)
        assertEquals("c-1", message.conversationId)

        val view = PushNotificationRules.deepLinkFor(mapOf("kind" to "profile_view"))
        assertEquals(ActivityTabUi.Views.apiValue, view.activityTab)
    }

    @Test
    fun aMatchAlwaysOpensMessagesEvenWithAnOldActivityTarget() {
        val link = PushNotificationRules.deepLinkFor(mapOf("kind" to "match", "payload" to """{"target":"activity","activityTab":"matches"}"""))
        assertEquals(AppDeepLinkStateHolder.TARGET_MESSAGES, link.target)
    }

    @Test
    fun albumGrantedOpensTheOwnersProfile() {
        val link = PushNotificationRules.deepLinkFor(mapOf("kind" to "album_granted", "payload" to """{"ownerUserId":"u-9"}"""))
        assertEquals("u-9", link.openActorUserId)
        assertNull(PushNotificationRules.deepLinkFor(mapOf("kind" to "flirt", "payload" to """{"ownerUserId":"u-9"}""")).openActorUserId)
    }

    @Test
    fun rawFcmExtrasFromASystemDrawnPushStillDeepLink() {
        // What a notification the system drew from an old notification block hands MainActivity on tap.
        val extras =
            mapOf(
                "google.message_id" to "0:123",
                "from" to "1234",
                "kind" to "psync_invite",
                "payload" to """{"target":"psync"}""",
            )
        assertEquals(PushDeepLink(target = AppDeepLinkStateHolder.TARGET_PSYNC, activityTab = ActivityTabUi.Requests.apiValue), PushNotificationRules.deepLinkFromRawExtras(extras))
        val tonight = PushNotificationRules.deepLinkFromRawExtras(mapOf("kind" to "tonight_invite"))
        assertEquals(AppDeepLinkStateHolder.TARGET_TONIGHT, tonight?.target)
    }

    @Test
    fun aPlainLauncherStartIsNotADeepLink() {
        assertNull(PushNotificationRules.deepLinkFromRawExtras(emptyMap()))
        assertNull(PushNotificationRules.deepLinkFromRawExtras(mapOf("from" to "1234", "kind" to " ")))
    }

    @Test
    fun anUnreadablePayloadFallsBackToTheKind() {
        val link = PushNotificationRules.deepLinkFor(mapOf("kind" to "safety_overdue_self", "payload" to "not json"))
        assertEquals(AppDeepLinkStateHolder.TARGET_SAFETY, link.target)
    }
}
