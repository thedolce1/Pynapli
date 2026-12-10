package com.pynapli.server.notifications

import com.google.firebase.internal.ApiClientUtils
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * AC-6 (A4): the FCM message as it goes on the wire. Firebase's builders are write-only, so the message
 * is serialized with the SDK's own JSON factory (the one FirebaseMessaging sends with) and the JSON is
 * asserted. Android must be data-only and HIGH, or the system draws the push itself (no deep link, the
 * real app icon and name under the discreet alias); iOS must carry the copy in the APNs alert.
 */
class FcmMessageBuilderTest {
    private val recipient = UUID.randomUUID()
    private val actor = UUID.randomUUID()

    private fun target(platform: String) =
        PushDeliveryTarget(deviceId = UUID.randomUUID(), userId = recipient, platform = platform, deviceToken = "token-$platform")

    private fun record(
        kind: String,
        subjectId: UUID? = null,
        title: String = "New activity",
        body: String = "Open Activity",
        payloadJson: String = """{"target":"activity","activityTab":"flirts","activityEventType":"$kind"}""",
    ) = NotificationDeliveryRecord(
        notificationId = UUID.randomUUID(),
        recipientUserId = recipient,
        actorUserId = actor,
        kind = kind,
        subjectId = subjectId,
        title = title,
        body = body,
        payloadJson = payloadJson,
        attemptCount = 1,
        createdAt = Instant.parse("2026-12-10T12:00:00Z"),
    )

    private fun wire(
        platform: String,
        record: NotificationDeliveryRecord,
    ): JsonObject {
        val json = ApiClientUtils.getDefaultJsonFactory().toString(fcmMessageFor(target(platform), record))
        return Json.parseToJsonElement(json).jsonObject
    }

    private fun JsonObject.obj(key: String): JsonObject = assertNotNull(this[key], "missing $key").jsonObject

    private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.content

    @Test
    fun androidMessagesHaveNoNotificationBlockForAnyKind() {
        for (kind in NOTIFICATION_KINDS) {
            val message = wire("android", record(kind))

            assertNull(message["notification"], "$kind: no top-level notification block")
            assertNull(message.obj("android")["notification"], "$kind: no android.notification block")
        }
    }

    @Test
    fun androidMessagesAreHighPriorityForEveryKind() {
        // A NORMAL data message can sit out Doze; low-urgency kinds (flirt, view) are HIGH on Android too.
        for (kind in NOTIFICATION_KINDS) {
            assertEquals("high", wire("android", record(kind)).obj("android").str("priority"), kind)
        }
    }

    @Test
    fun androidDataCarriesTheCopyAndTheRouting() {
        val data = wire("android", record(NotificationKind.MESSAGE, subjectId = UUID.randomUUID(), title = "New message", body = "Open messages")).obj("data")

        assertEquals("New message", data.str("title"))
        assertEquals("Open messages", data.str("body"))
        assertEquals(NotificationKind.MESSAGE, data.str("kind"))
        assertNotNull(data.str("payload"))
        // android.data would replace the top-level map (FCM v1), so it must stay unset.
        assertNull(wire("android", record(NotificationKind.MESSAGE)).obj("android")["data"])
    }

    @Test
    fun iosCarriesTheCopyInTheApnsAlertAndNotInData() {
        val message = wire("ios", record(NotificationKind.MATCH, title = "New match", body = "Open messages"))

        assertNull(message["notification"])
        val aps = message.obj("apns").obj("payload").obj("aps")
        val alert = aps.obj("alert")
        assertEquals("New match", alert.str("title"))
        assertEquals("Open messages", alert.str("body"))
        assertEquals("default", aps.str("sound"))
        assertEquals("10", message.obj("apns").obj("headers").str("apns-priority"))
        val data = message.obj("data")
        assertFalse("title" in data, "iOS shows the alert; data stays routing-only")
        assertFalse("body" in data)
    }

    @Test
    fun anonymousKindsStillCarryNoActorOnEitherPlatform() {
        // AC-1 rules survive the data-only switch: who liked, flirted, viewed or asked is a paid reveal.
        for (kind in NotificationKind.ANONYMOUS_ACTOR_KINDS) {
            val stored = """{"actorUserId":"$actor","viewerUserId":"$actor","target":"activity","activityEventType":"$kind"}"""
            for (platform in listOf("android", "ios")) {
                val message = wire(platform, record(kind, subjectId = actor, payloadJson = stored))
                val data = message.obj("data")

                assertFalse("actorUserId" in data, "$kind/$platform")
                assertFalse("subjectId" in data, "$kind/$platform")
                assertFalse(message.toString().contains(actor.toString()), "$kind/$platform: the actor's id is nowhere in the message")
            }
        }
    }

    @Test
    fun androidDataKeysAreTheRoutingKeysPlusTheCopy() {
        val data = wire("android", record(NotificationKind.LIKE)).obj("data")

        assertEquals(
            setOf("notificationId", "recipientUserId", "kind", "platform", "createdAt", "payload", "title", "body"),
            data.keys,
        )
        assertTrue(data.str("payload")!!.contains("activityEventType"))
    }
}
