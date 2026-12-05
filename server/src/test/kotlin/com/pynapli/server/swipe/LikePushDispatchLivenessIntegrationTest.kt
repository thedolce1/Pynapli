package com.pynapli.server.swipe

import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.notifications.NotificationDeliveryRecord
import com.pynapli.server.notifications.NotificationEventDraft
import com.pynapli.server.notifications.NotificationKind
import com.pynapli.server.notifications.NotificationOutboxRecord
import com.pynapli.server.notifications.NotificationPublisher
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.SwipeAction
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * S2-6a review: a like push is owed only while its like holds, checked when the side effect is delivered
 * (also on the drainer path) and again when the push is sent, so one held for quiet hours is dropped after
 * a rewind, a block, a match, or the liker being banned or quarantined.
 */
class LikePushDispatchLivenessIntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource
        val dispatch = JdbcLikePushDispatchLiveness(dataSource)
        val delivery = JdbcMatchSideEffectLiveness(dataSource)

        beforeTest {
            PynapliTestDatabase.reset()
        }

        fun seedLike(action: String = SwipeAction.LIKE): Pair<UUID, UUID> {
            val liker = UUID.randomUUID()
            val recipient = UUID.randomUUID()
            dataSource.insertDiscoverableUser(liker, "Liker", 34, -79.38, 43.65)
            dataSource.insertDiscoverableUser(recipient, "Recipient", 35, -79.381, 43.651)
            dataSource.sqlS6a(
                "INSERT INTO swipe_actions (id, actor_user_id, target_user_id, action) VALUES (?, ?, ?, ?)",
                UUID.randomUUID(),
                liker,
                recipient,
                action,
            )
            return liker to recipient
        }

        fun push(
            liker: UUID,
            recipient: UUID,
            kind: String = NotificationKind.LIKE,
        ) = NotificationDeliveryRecord(
            notificationId = UUID.randomUUID(),
            recipientUserId = recipient,
            actorUserId = liker,
            kind = kind,
            subjectId = null,
            title = "New like",
            body = "Someone liked you.",
            payloadJson = "{}",
            attemptCount = 1,
            createdAt = Instant.now(),
        )

        fun effect(
            liker: UUID,
            recipient: UUID,
        ) = MatchSideEffect(
            id = UUID.randomUUID(),
            kind = MatchSideEffectKind.SWIPE_INTEREST,
            actorUserId = liker,
            targetUserId = recipient,
            eventType = "swipe_like",
        )

        "a live like still owes its push, at delivery and at send time" {
            runBlocking {
                val (liker, recipient) = seedLike()
                assertTrue(dispatch.stillOwed(push(liker, recipient)))
                assertTrue(delivery.isLikePushLive(effect(liker, recipient)))
                val (pineappleLiker, pineappleRecipient) = seedLike(SwipeAction.PINEAPPLE_LIKE)
                assertTrue(dispatch.stillOwed(push(pineappleLiker, pineappleRecipient, NotificationKind.PINEAPPLE_LIKE)))
            }
        }

        "a like rewound while its push waited for quiet hours sends nothing" {
            runBlocking {
                val (liker, recipient) = seedLike()
                dataSource.sqlS6a(
                    "UPDATE swipe_actions SET rewound_at = now() WHERE actor_user_id = ? AND target_user_id = ?",
                    liker,
                    recipient,
                )
                assertFalse(dispatch.stillOwed(push(liker, recipient)))
            }
        }

        "a block either way drops the push" {
            runBlocking {
                val (liker, recipient) = seedLike()
                dataSource.sqlS6a(
                    "INSERT INTO user_blocks (id, blocker_user_id, blocked_user_id, reason) VALUES (?, ?, ?, 'qa')",
                    UUID.randomUUID(),
                    recipient,
                    liker,
                )
                assertFalse(dispatch.stillOwed(push(liker, recipient)))
                assertFalse(delivery.isLikePushLive(effect(liker, recipient)))
            }
        }

        "a banned or quarantined liker pushes nothing" {
            runBlocking {
                val (banned, recipientOfBanned) = seedLike()
                dataSource.sqlS6a("UPDATE users SET status = 'banned' WHERE id = ?", banned)
                assertFalse(dispatch.stillOwed(push(banned, recipientOfBanned)))
                assertFalse(delivery.isLikePushLive(effect(banned, recipientOfBanned)))

                val (quarantined, recipientOfQuarantined) = seedLike()
                dataSource.sqlS6a("INSERT INTO account_risk_states (user_id, tier) VALUES (?, 'quarantine')", quarantined)
                assertFalse(dispatch.stillOwed(push(quarantined, recipientOfQuarantined)))
                assertFalse(delivery.isLikePushLive(effect(quarantined, recipientOfQuarantined)))
            }
        }

        "a quarantined recipient gets nothing" {
            runBlocking {
                val (liker, recipient) = seedLike()
                dataSource.sqlS6a("INSERT INTO account_risk_states (user_id, tier) VALUES (?, 'quarantine')", recipient)
                assertFalse(dispatch.stillOwed(push(liker, recipient)))
            }
        }

        "a like that became a match sends no like push, at send time or from the drainer" {
            runBlocking {
                val (liker, recipient) = seedLike()
                JdbcSwipeRepository(dataSource).recordSwipeAction(UUID.randomUUID(), recipient, liker, SwipeAction.LIKE)
                assertFalse(dispatch.stillOwed(push(liker, recipient)))

                // The drainer delivers one effect at a time (no MATCH effect beside it): the liveness check
                // alone keeps the like push back.
                val published = mutableListOf<NotificationEventDraft>()
                val publisher =
                    object : NotificationPublisher {
                        override suspend fun enqueue(notification: NotificationEventDraft): NotificationOutboxRecord? {
                            published += notification
                            return null
                        }
                    }
                MatchSideEffectDelivery(null, publisher, null, delivery).deliver(effect(liker, recipient))
                assertTrue(published.none { it.kind == NotificationKind.LIKE }, "published: ${published.map { it.kind }}")
            }
        }

        "other kinds are never held back" {
            runBlocking {
                val (liker, recipient) = seedLike()
                dataSource.sqlS6a("UPDATE swipe_actions SET rewound_at = now() WHERE actor_user_id = ?", liker)
                assertTrue(dispatch.stillOwed(push(liker, recipient, NotificationKind.MESSAGE)))
            }
        }
    })

private fun DataSource.sqlS6a(
    sql: String,
    vararg args: Any,
) {
    connection.use { c ->
        c.prepareStatement(sql).use { s ->
            args.forEachIndexed { index, value -> s.setObject(index + 1, value) }
            s.executeUpdate()
        }
    }
}
