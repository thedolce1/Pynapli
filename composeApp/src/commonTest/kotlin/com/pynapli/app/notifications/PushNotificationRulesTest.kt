package com.pynapli.app.notifications

import com.pynapli.app.AppDeepLinkStateHolder
import com.pynapli.app.activity.ActivityStateHolder
import com.pynapli.app.activity.ActivityTabUi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** AC-6 (A4, A24): what an Android push draws, whether it draws, and where a tap lands. */
class PushNotificationRulesTest {
    private val bannerKinds =
        listOf(
            "message",
            "like",
            "pineapple_like",
            "flirt",
            "album_request",
            "album_granted",
            "partner_chat_invite",
            "psync_invite",
        )

    // Settled in front: well past the resume grace.
    private val settledSince = 1_000L
    private val settledNow = settledSince + PushNotificationRules.FOREGROUND_GRACE_MILLIS + 5_000L

    @Test
    fun socialAndActivityKindsAreSkippedOnlyWhileTheAppIsInFront() {
        for (kind in bannerKinds) {
            assertTrue(PushNotificationRules.suppressWhileForeground(kind, foregroundSinceMillis = settledSince, nowMillis = settledNow), kind)
            assertFalse(
                PushNotificationRules.suppressWhileForeground(kind, foregroundSinceMillis = null, nowMillis = settledNow),
                "$kind: backgrounded or killed always draws",
            )
        }
    }

    @Test
    fun bannerKindsStillDrawDuringTheResumeQuietWindow() {
        // The resume reconnect never banners inside this window, so the OS notification must announce it.
        assertEquals(ActivityStateHolder.RESUME_QUIET_WINDOW.inWholeMilliseconds, PushNotificationRules.FOREGROUND_GRACE_MILLIS)
        val since = 50_000L
        for (kind in bannerKinds) {
            assertFalse(PushNotificationRules.suppressWhileForeground(kind, foregroundSinceMillis = since, nowMillis = since), "$kind at resume")
            assertFalse(
                PushNotificationRules.suppressWhileForeground(kind, since, since + PushNotificationRules.FOREGROUND_GRACE_MILLIS - 1),
                "$kind just inside the window",
            )
            assertTrue(
                PushNotificationRules.suppressWhileForeground(kind, since, since + PushNotificationRules.FOREGROUND_GRACE_MILLIS),
                "$kind once the window has passed",
            )
        }
    }

    @Test
    fun aTonightInviteIsSkippedInFrontOnlyWhenTheServerWroteItsRequestsRow() {
        // AC-6 (plan AC-9): the row, and so the banner, exist only when the server flags it on the payload.
        val written = mapOf("kind" to "tonight_invite", "payload" to """{"target":"tonight","requestsRow":"true"}""")
        val notWritten = mapOf("kind" to "tonight_invite", "payload" to """{"target":"tonight"}""")
        val since = settledSince
        val now = settledNow
        assertTrue(PushNotificationRules.suppressWhileForeground("tonight_invite", since, now, data = written))
        assertFalse(PushNotificationRules.suppressWhileForeground("tonight_invite", since, now, data = notWritten))
        assertFalse(PushNotificationRules.suppressWhileForeground("tonight_invite", since, now))
        assertFalse(
            PushNotificationRules.suppressWhileForeground("tonight_invite", foregroundSinceMillis = null, nowMillis = now, data = written),
            "backgrounded always draws",
        )
        assertFalse(
            PushNotificationRules.suppressWhileForeground("tonight_invite", since, since, data = written),
            "inside the resume window it still draws",
        )
        // The flag only ever narrows: other banner kinds don't need it.
        assertTrue(PushNotificationRules.suppressWhileForeground("psync_invite", since, now, data = notWritten))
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
                "tonight_check_in_proposed",
                "psync_deck_ready",
                "psync_results",
                "profile_link_invite",
                "some_future_kind",
                null,
            )
        for (kind in kinds) {
            assertFalse(PushNotificationRules.suppressWhileForeground(kind, foregroundSinceMillis = settledSince, nowMillis = settledNow), "$kind")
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
        assertEquals(PushCopy("Calculator", "Check-in reminder. Tap to confirm you're OK."), checkIn)
    }

    @Test
    fun underTheDiscreetAliasNoSafetyPushNamesTheApp() {
        // The server's real safety copy (NotificationPolicy.notificationCopy), including an older build's
        // "Pynapli" wording, and the per-kind fallbacks (no body at all).
        val serverCopy =
            mapOf(
                "system_safety" to ("Pynapli safety" to "You have a safety update."),
                "safety_check_in_due" to ("Time to check in" to "Tap to let the people you chose know you're OK."),
                "safety_overdue_self" to ("Your check-in is overdue" to "We've let the people you chose know. Tap if you're OK."),
                "safety_partner_shared" to ("Your partner shared their night" to "You'll see their check-ins in Pynapli tonight."),
                "safety_partner_overdue" to ("Your partner missed a check-in" to "They haven't checked in yet. You may want to reach them."),
                "safety_partner_ok" to ("Your partner checked in" to "They've let you know they're OK."),
            )
        for ((kind, copy) in serverCopy) {
            val inputs =
                listOf(
                    mapOf("kind" to kind, "title" to copy.first, "body" to copy.second),
                    mapOf("kind" to kind),
                )
            for (data in inputs) {
                val drawn = PushNotificationRules.copyFor(data, legacyTitle = "Pynapli", legacyBody = "Open Pynapli", discreetLabel = "Calculator")
                assertEquals("Calculator", drawn.title, kind)
                assertEquals(PushNotificationRules.discreetSafetyBody(kind), drawn.body, kind)
                for (word in listOf("Pynapli", "dating", "partner", "swing")) {
                    assertFalse(drawn.body.contains(word, ignoreCase = true), "$kind body names '$word': ${drawn.body}")
                }
            }
        }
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
    fun messagePushesTakeOneTrayEntryPerChat() {
        // MC-5 (M22): two chats, two entries; a chat's newer push replaces its own; opening a chat clears its tag.
        val chatA = PushNotificationRules.trayTagFor(mapOf("kind" to "message", "payload" to """{"conversationId":"chat-a"}"""))
        val chatAAgain = PushNotificationRules.trayTagFor(mapOf("kind" to "message", "subjectId" to "chat-a", "payload" to "{}"))
        val chatB = PushNotificationRules.trayTagFor(mapOf("kind" to "message", "payload" to """{"conversationId":"chat-b"}"""))

        assertEquals("message:chat-a", chatA)
        assertEquals(chatA, chatAAgain)
        assertEquals(PushNotificationRules.messageTrayTag("chat-b"), chatB)
        assertTrue(chatA != chatB)
        // Every other kind, and a message with no chat id, keeps its own entry.
        assertNull(PushNotificationRules.trayTagFor(mapOf("kind" to "flirt", "payload" to """{"conversationId":"chat-a"}""")))
        assertNull(PushNotificationRules.trayTagFor(mapOf("kind" to "message", "payload" to "{}")))
    }

    @Test
    fun droppedPushesDrawOneKindNeutralMissedNotificationsEntry() {
        // MC-5: FCM deleted held pushes of unknown kinds; one kind-neutral entry under a fixed tag opens Messages.
        val data = PushNotificationRules.missedNotificationsData()
        val link = PushNotificationRules.deepLinkFor(data)
        assertEquals(AppDeepLinkStateHolder.TARGET_MESSAGES, link.target)
        assertNull(link.conversationId)
        assertEquals("missed", PushNotificationRules.MISSED_NOTIFICATIONS_TRAY_TAG)
        assertFalse(PushNotificationRules.MISSED_NOTIFICATIONS_TRAY_TAG.startsWith(PushNotificationRules.MESSAGE_TRAY_TAG_PREFIX))
        assertNull(PushNotificationRules.trayTagFor(data), "not a message entry")
        assertEquals(PushCopy(title = "New notifications", body = "Tap to open"), PushNotificationRules.copyFor(data))
        // Under the discreet launcher alias it says nothing about the app.
        assertEquals(
            PushCopy(title = "Calculator", body = PushNotificationRules.DISCREET_BODY),
            PushNotificationRules.copyFor(data, discreetLabel = "Calculator"),
        )
        // The app in front refetches every surface, so it is skipped there; it still draws inside the resume grace.
        assertTrue(PushNotificationRules.suppressWhileForeground(data["kind"], foregroundSinceMillis = 0, nowMillis = 60_000))
        assertFalse(PushNotificationRules.suppressWhileForeground(data["kind"], foregroundSinceMillis = 0, nowMillis = 0))
        assertFalse(PushNotificationRules.suppressWhileForeground(data["kind"], foregroundSinceMillis = null, nowMillis = 60_000))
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
        // AC-6 (plan AC-9): a tap on the (background) push still opens Tonight, where the proposal is answered.
        assertEquals(AppDeepLinkStateHolder.TARGET_TONIGHT, PushNotificationRules.targetForKind("tonight_invite"))
    }

    @Test
    fun rawExtrasNeverCarryARawTargetOrAnAction() {
        // Any installed app can start the exported launcher alias with these extras.
        for (kind in listOf("flirt", "album_request", "message", "some_future_kind")) {
            val link = PushNotificationRules.deepLinkFromRawExtras(mapOf("kind" to kind, "target" to AppDeepLinkStateHolder.TARGET_SAFETY_OK))
            assertEquals(PushNotificationRules.targetForKind(kind), link?.target, kind)
        }
        val viaPayload = PushNotificationRules.deepLinkFromRawExtras(mapOf("kind" to "flirt", "payload" to """{"target":"safety_ok","kind":"safety_check_in_due"}"""))
        assertEquals(PushDeepLink(target = AppDeepLinkStateHolder.TARGET_ACTIVITY, activityTab = ActivityTabUi.Flirts.apiValue), viaPayload)
        // A safety kind only opens the safety sheet; it never checks the member in.
        for (kind in listOf("safety_check_in_due", "safety_overdue_self", "system_safety")) {
            assertTrue(PushNotificationRules.deepLinkFromRawExtras(mapOf("kind" to kind))?.target != AppDeepLinkStateHolder.TARGET_SAFETY_OK, kind)
        }
        assertEquals(AppDeepLinkStateHolder.TARGET_SAFETY, PushNotificationRules.deepLinkFromRawExtras(mapOf("kind" to "safety_overdue_self"))?.target)
    }

    @Test
    fun rawExtrasNeverOpenASpecificPersonConversationOrRow() {
        val album =
            PushNotificationRules.deepLinkFromRawExtras(
                mapOf(
                    "kind" to "album_granted",
                    "ownerUserId" to "u-9",
                    "activityEventId" to "e-1",
                    "payload" to """{"ownerUserId":"u-9","activityEventId":"e-1"}""",
                ),
            )
        assertEquals(PushDeepLink(target = AppDeepLinkStateHolder.TARGET_ACTIVITY, activityTab = ActivityTabUi.Requests.apiValue), album)

        val message = PushNotificationRules.deepLinkFromRawExtras(mapOf("kind" to "message", "subjectId" to "c-1", "conversationId" to "c-1"))
        assertEquals(PushDeepLink(target = AppDeepLinkStateHolder.TARGET_MESSAGES), message)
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
