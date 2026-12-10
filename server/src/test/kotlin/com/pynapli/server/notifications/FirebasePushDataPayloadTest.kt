package com.pynapli.server.notifications

import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** S2-6a review: what a push carries to the device. A like push never says who liked. */
class FirebasePushDataPayloadTest {
    private val recipient = UUID.randomUUID()
    private val liker = UUID.randomUUID()
    private val target = PushDeliveryTarget(deviceId = UUID.randomUUID(), userId = recipient, platform = "android", deviceToken = "token")

    private fun record(
        kind: String,
        subjectId: UUID? = null,
        payloadJson: String = """{"target":"activity","activityTab":"flirts","activityEventType":"swipe_like"}""",
    ) = NotificationDeliveryRecord(
        notificationId = UUID.randomUUID(),
        recipientUserId = recipient,
        actorUserId = liker,
        kind = kind,
        subjectId = subjectId,
        title = "New like",
        body = "Someone liked you.",
        payloadJson = payloadJson,
        attemptCount = 1,
        createdAt = Instant.parse("2026-12-04T12:00:00Z"),
    )

    @Test
    fun likeAndPineappleLikePushesCarryNoActorSubjectOrName() {
        for (kind in listOf(NotificationKind.LIKE, NotificationKind.PINEAPPLE_LIKE)) {
            val data = record(kind).toDataPayload(target)

            assertFalse("actorUserId" in data, kind)
            assertFalse("subjectId" in data, kind)
            assertFalse(data.values.any { it.contains(liker.toString()) }, "$kind: the liker's id is nowhere in the push")
            assertEquals(setOf("notificationId", "recipientUserId", "kind", "platform", "createdAt", "payload"), data.keys, kind)
            assertEquals(kind, data["kind"])
        }
    }

    @Test
    fun flirtViewAndAlbumRequestPushesCarryNoActorOrSubject() {
        // AC-1: who flirted or viewed is a paid reveal, and an album request sits beside them. A row queued
        // with a subject (before the drafts stopped setting one) still sends neither id.
        for (kind in listOf(NotificationKind.FLIRT, NotificationKind.PROFILE_VIEW, NotificationKind.ALBUM_REQUEST)) {
            val data = record(kind, subjectId = liker, payloadJson = """{"target":"activity","activityEventType":"$kind"}""").toDataPayload(target)

            assertFalse("actorUserId" in data, kind)
            assertFalse("subjectId" in data, kind)
            assertFalse(data.values.any { it.contains(liker.toString()) }, "$kind: the actor's id is nowhere in the push")
            assertEquals(setOf("notificationId", "recipientUserId", "kind", "platform", "createdAt", "payload"), data.keys, kind)
        }
    }

    @Test
    fun aPushQueuedBeforeAc1DropsTheActorFromItsStoredPayload() {
        // AC-1 review: rows enqueued before the drafts changed stored the actor in payload_json
        // (`actorUserId` on a flirt, `viewerUserId` on a view, `requesterUserId` on an album request).
        val legacy =
            mapOf(
                NotificationKind.FLIRT to "actorUserId",
                NotificationKind.PROFILE_VIEW to "viewerUserId",
                NotificationKind.ALBUM_REQUEST to "requesterUserId",
            )
        for ((kind, key) in legacy) {
            val stored = """{"$key":"$liker","target":"activity","activityTab":"views","activityEventType":"$kind","kind":"$kind"}"""
            val data = record(kind, payloadJson = stored).toDataPayload(target)

            assertFalse(data.values.any { it.contains(liker.toString()) }, "$kind: the stored $key never reaches the device")
            val payload = assertNotNull(data["payload"])
            assertFalse(key in payload, kind)
            assertTrue("\"activityEventType\":\"$kind\"" in payload, "$kind: routing keys stay")
        }
    }

    @Test
    fun anAnonymousPushWithAnUnreadablePayloadSendsAnEmptyOne() {
        val data = record(NotificationKind.PROFILE_VIEW, payloadJson = "not json $liker").toDataPayload(target)

        assertEquals("{}", data["payload"])
    }

    @Test
    fun otherKindsStillCarryTheirActor() {
        val data = record(NotificationKind.MATCH, subjectId = UUID.randomUUID()).toDataPayload(target)

        assertEquals(liker.toString(), data["actorUserId"])
        assertTrue("subjectId" in data)
    }
}
