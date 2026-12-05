package com.pynapli.server.swipe

import com.pynapli.server.notifications.NotificationEventDraft
import com.pynapli.server.notifications.NotificationKind
import com.pynapli.server.notifications.NotificationOutboxRecord
import com.pynapli.server.notifications.NotificationPublisher
import kotlinx.coroutines.runBlocking
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** S2-6a: which side effects push LIKE / PINEAPPLE_LIKE, and what the push carries. */
class MatchSideEffectLikePushTest {
    private val liker = UUID.randomUUID()
    private val target = UUID.randomUUID()

    private class Recording : NotificationPublisher {
        val drafts = mutableListOf<NotificationEventDraft>()

        override suspend fun enqueue(notification: NotificationEventDraft): NotificationOutboxRecord? {
            drafts += notification
            return null
        }
    }

    private fun liveness(likePushLive: Boolean) =
        object : MatchSideEffectLiveness {
            override suspend fun isLive(effect: MatchSideEffect): Boolean = true

            override suspend fun isLikePushLive(effect: MatchSideEffect): Boolean = likePushLive
        }

    @Test
    fun aLikePushesOneAnonymousLikeToActivity() =
        runBlocking {
            val publisher = Recording()
            val delivery = MatchSideEffectDelivery(null, publisher, null, liveness(true))

            delivery.deliverNow(MatchSideEffectPlans.forSwipe(liker, target, "like", match = null)) {}

            val draft = publisher.drafts.single()
            assertEquals(NotificationKind.LIKE, draft.kind)
            assertEquals(target, draft.recipientUserId)
            assertNull(draft.subjectId)
            assertEquals("activity", draft.payload["target"])
            assertEquals("flirts", draft.payload["activityTab"])
            assertFalse(draft.payload.values.any { it.contains(liker.toString()) }, "the payload never says who liked")
        }

    @Test
    fun aPineappleLikePushesPineappleLike() =
        runBlocking {
            val publisher = Recording()
            val delivery = MatchSideEffectDelivery(null, publisher, null, liveness(true))

            delivery.deliverNow(MatchSideEffectPlans.forSwipe(liker, target, "pineapple_like", match = null)) {}

            assertEquals(listOf(NotificationKind.PINEAPPLE_LIKE), publisher.drafts.map { it.kind })
        }

    @Test
    fun aLikeThatMatchedPushesMatchOnly() =
        runBlocking {
            val publisher = Recording()
            val delivery = MatchSideEffectDelivery(null, publisher, null, liveness(true))
            val match = MatchRecord(UUID.randomUUID(), liker, target, java.time.Instant.now())

            delivery.deliverNow(MatchSideEffectPlans.forSwipe(liker, target, "like", match)) {}

            assertEquals(listOf(NotificationKind.MATCH), publisher.drafts.map { it.kind })
        }

    @Test
    fun aPassPushesNothing() =
        runBlocking {
            val publisher = Recording()
            val delivery = MatchSideEffectDelivery(null, publisher, null, liveness(true))

            delivery.deliverNow(MatchSideEffectPlans.forSwipe(liker, target, "pass", match = null)) {}

            assertTrue(publisher.drafts.isEmpty())
        }

    @Test
    fun aLikeNoLongerLiveAtDeliveryPushesNothingButIsDelivered() =
        runBlocking {
            val publisher = Recording()
            val delivery = MatchSideEffectDelivery(null, publisher, null, liveness(false))
            val delivered = mutableListOf<UUID>()
            val effects = MatchSideEffectPlans.forSwipe(liker, target, "like", match = null)

            delivery.deliverNow(effects) { ids -> delivered += ids }

            assertTrue(publisher.drafts.isEmpty())
            assertEquals(effects.map { it.id }, delivered)
        }
}
