package com.pynapli.server.notifications

import com.pynapli.shared.network.dto.NotificationDetailLevel
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** S2-6a: the LIKE and PINEAPPLE_LIKE push kinds: copy, preferences, throttles and what reaches the device. */
class NotificationLikeKindsTest {
    private val recipient = UUID.randomUUID()
    private val liker = UUID.randomUUID()

    private fun draft(kind: String) =
        NotificationEventDraft(
            recipientUserId = recipient,
            actorUserId = liker,
            kind = kind,
            subjectId = null,
            idempotencyKey = "$kind:test",
        )

    private val preferences =
        NotificationPreferencesRecord(
            userId = recipient,
            detailLevel = NotificationDetailLevel.STANDARD,
            messagesEnabled = true,
            matchesEnabled = true,
            activityEnabled = true,
            flirtsEnabled = true,
            albumRequestsEnabled = true,
            partnerInvitesEnabled = true,
            systemSafetyEnabled = true,
            quietHoursEnabled = false,
            quietHoursStartMinute = 22 * 60,
            quietHoursEndMinute = 8 * 60,
            quietHoursTimezone = "UTC",
        )

    @Test
    fun copyIsDiscreetAndNamesNobody() {
        assertEquals(
            NotificationCopy("New like", "Someone liked you."),
            notificationCopy(NotificationKind.LIKE, NotificationDetailLevel.STANDARD),
        )
        assertEquals(
            NotificationCopy("New Pineapple Like", "Someone sent you a Pineapple Like."),
            notificationCopy(NotificationKind.PINEAPPLE_LIKE, NotificationDetailLevel.STANDARD),
        )
        assertEquals(
            NotificationCopy("Pynapli", "You have a new update."),
            notificationCopy(NotificationKind.LIKE, NotificationDetailLevel.DISCREET),
        )
    }

    @Test
    fun likesFollowTheActivityAndFlirtsSwitches() {
        for (kind in listOf(NotificationKind.LIKE, NotificationKind.PINEAPPLE_LIKE)) {
            assertTrue(preferences.allows(kind), kind)
            assertFalse(preferences.copy(activityEnabled = false).allows(kind), kind)
            assertFalse(preferences.copy(flirtsEnabled = false).allows(kind), kind)
            assertTrue(preferences.copy(matchesEnabled = false, messagesEnabled = false).allows(kind), kind)
        }
    }

    @Test
    fun likesAreBatchedPerRecipientEveryFourHours() {
        val policy = assertNotNull(draft(NotificationKind.LIKE).throttlePolicy(NotificationKind.LIKE))
        assertEquals("like:$recipient", policy.key)
        assertEquals(4L * 60L * 60L, policy.windowSeconds)
        // Another liker lands in the same batch.
        assertEquals(policy, draft(NotificationKind.LIKE).copy(actorUserId = UUID.randomUUID()).throttlePolicy(NotificationKind.LIKE))
    }

    @Test
    fun pineappleLikesAreThrottledPerSenderEverySixHours() {
        val policy = assertNotNull(draft(NotificationKind.PINEAPPLE_LIKE).throttlePolicy(NotificationKind.PINEAPPLE_LIKE))
        assertEquals("pineapple_like:$recipient:actor:$liker", policy.key)
        assertEquals(6L * 60L * 60L, policy.windowSeconds)
    }

    @Test
    fun bothKindsAreKnownAndNeverSendTheLikerToTheDevice() {
        assertTrue(NotificationKind.LIKE in NOTIFICATION_KINDS)
        assertTrue(NotificationKind.PINEAPPLE_LIKE in NOTIFICATION_KINDS)
        // AC-1: who liked, flirted or viewed is a paid reveal, and an album request sits beside them, so
        // none of these kinds ever sends the actor to the device.
        assertEquals(
            setOf(
                NotificationKind.LIKE,
                NotificationKind.PINEAPPLE_LIKE,
                NotificationKind.FLIRT,
                NotificationKind.PROFILE_VIEW,
                NotificationKind.ALBUM_REQUEST,
            ),
            NotificationKind.ANONYMOUS_ACTOR_KINDS,
        )
        assertTrue(NotificationKind.ANONYMOUS_ACTOR_KINDS.all { it in NOTIFICATION_KINDS })
    }
}
