package com.pynapli.server.notifications

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Covers the platform-agnostic push-delivery decisions ([PushDeliveryConfig]) that drive the
 * per-platform FCM APNs/Android configs. These rules are what make the server APNs/Android-ready;
 * the native iOS shell and a live APNs round-trip are separate macOS/Xcode steps. The Firebase
 * config objects themselves are write-only builders, so the testable logic lives in PushDeliveryConfig
 * and the *Config builders are a thin translation that also compiles here.
 */
class FirebaseMessageConfigTest {
    @Test
    fun highUrgencyKindsResolveToImmediateDelivery() {
        listOf(
            NotificationKind.SYSTEM_SAFETY,
            NotificationKind.MESSAGE,
            NotificationKind.MATCH,
            NotificationKind.PARTNER_CHAT_INVITE,
        ).forEach { kind ->
            val config = PushDeliveryConfig.forKind(kind)
            assertTrue(config.highUrgency, "$kind should be high urgency")
            assertEquals("10", config.apnsPriority)
        }
    }

    @Test
    fun lowUrgencyKindsResolveToThrottledDelivery() {
        listOf(NotificationKind.FLIRT, NotificationKind.PROFILE_VIEW, NotificationKind.ALBUM_REQUEST).forEach { kind ->
            val config = PushDeliveryConfig.forKind(kind)
            assertFalse(config.highUrgency, "$kind should not be high urgency")
            assertEquals("5", config.apnsPriority)
        }
    }

    @Test
    fun collapseKeyIsTheKindAndFallsBackForBlank() {
        assertEquals(NotificationKind.MESSAGE, PushDeliveryConfig.forKind(NotificationKind.MESSAGE).collapseKey)
        assertEquals("notification", PushDeliveryConfig.forKind("").collapseKey)
    }

    @Test
    fun messageCollapseIdIsPerConversation() {
        val chatA = UUID.fromString("00000000-0000-0000-0000-00000000000a")
        val chatB = UUID.fromString("00000000-0000-0000-0000-00000000000b")
        val a = PushDeliveryConfig.forKind(NotificationKind.MESSAGE, subjectId = chatA)
        val b = PushDeliveryConfig.forKind(NotificationKind.MESSAGE, subjectId = chatB)

        // MC-5 (M21): two chats never replace each other's push; one chat's pushes still coalesce on iOS.
        assertEquals("message:$chatA", a.collapseKey)
        assertNotEquals(a.collapseKey, b.collapseKey)
        assertTrue(a.collapseKey.length <= 64)
        assertTrue(a.highUrgency)
        // FCM keeps at most four collapse keys per device, so a message is non-collapsible on Android.
        assertNull(a.androidCollapseKey)
        // Every other kind keeps its kind key on both platforms.
        val flirt = PushDeliveryConfig.forKind(NotificationKind.FLIRT, subjectId = chatA)
        assertEquals(NotificationKind.FLIRT, flirt.collapseKey)
        assertEquals(NotificationKind.FLIRT, flirt.androidCollapseKey)
        androidConfigFor(NotificationKind.MESSAGE, chatA)
        apnsConfigFor(NotificationKind.MESSAGE, title = "New message", body = "Open messages", subjectId = chatA)
    }

    @Test
    fun messagePushesExpireOnAndroidAfterFourHours() {
        val chat = UUID.fromString("00000000-0000-0000-0000-00000000000a")
        // MC-5: FCM drops every stored non-collapsible push past 100 for an offline device, so a message expires first.
        assertEquals(4 * 60 * 60 * 1_000L, PushDeliveryConfig.MESSAGE_ANDROID_TTL_MILLIS)
        assertEquals(
            PushDeliveryConfig.MESSAGE_ANDROID_TTL_MILLIS,
            PushDeliveryConfig.forKind(NotificationKind.MESSAGE, subjectId = chat).androidTtlMillis,
        )
        assertEquals(PushDeliveryConfig.MESSAGE_ANDROID_TTL_MILLIS, PushDeliveryConfig.forKind(NotificationKind.MESSAGE).androidTtlMillis)
        // Every other kind keeps FCM's default.
        assertNull(PushDeliveryConfig.forKind(NotificationKind.FLIRT, subjectId = chat).androidTtlMillis)
        assertNull(PushDeliveryConfig.forKind(NotificationKind.SYSTEM_SAFETY).androidTtlMillis)
        androidConfigFor(NotificationKind.MESSAGE, chat)
    }

    @Test
    fun collapseKeyIsCappedAtApnsLimit() {
        assertTrue(PushDeliveryConfig.forKind("a".repeat(200)).collapseKey.length <= 64)
    }

    @Test
    fun configBuildersConstructWithoutFirebaseInit() {
        // Smoke check: the builders translate without throwing (no Firebase app needed).
        apnsConfigFor(NotificationKind.MESSAGE, title = "New message", body = "Open messages")
        androidConfigFor(NotificationKind.FLIRT)
    }
}
