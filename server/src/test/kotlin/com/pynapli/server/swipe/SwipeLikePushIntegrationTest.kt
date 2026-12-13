package com.pynapli.server.swipe

import com.pynapli.server.activity.ActivityService
import com.pynapli.server.activity.JdbcActivityRepository
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.notifications.JdbcNotificationRepository
import com.pynapli.server.notifications.NotificationService
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.testsupport.insertLiveSession
import com.pynapli.shared.network.dto.RegisterPushDeviceRequestDto
import com.pynapli.shared.network.dto.SwipeAction
import com.pynapli.shared.network.dto.UpdateNotificationPreferencesRequestDto
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.runBlocking
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * S2-6a like pushes, end to end through the Swipe side-effect path and the real notification outbox:
 * LIKE is batched (one per recipient per 4 hours), PINEAPPLE_LIKE is per sender, a like that makes a match
 * pushes MATCH only, the Activity switches turn both off, and a like that no longer holds at delivery
 * (rewound, recipient gone) pushes nothing. The push never names or identifies the liker.
 */
class SwipeLikePushIntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        beforeTest {
            PynapliTestDatabase.reset()
        }

        val notifications by lazy { NotificationService(JdbcNotificationRepository(dataSource)) }
        val activity by lazy {
            ActivityService(
                JdbcActivityRepository(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                ),
            )
        }

        fun swipeService() =
            SwipeService(
                repository = JdbcSwipeRepository(dataSource),
                notificationPublisher = notifications,
                activityService = activity,
                matchSideEffectLiveness = JdbcMatchSideEffectLiveness(dataSource),
            )

        suspend fun seed(vararg names: String): List<UUID> =
            names.mapIndexed { index, name ->
                UUID.randomUUID().also { id ->
                    dataSource.insertDiscoverableUser(id, name, 30 + index, -79.38 - index * 0.001, 43.65)
                    // A push row is only written for someone with a device.
                    val device = RegisterPushDeviceRequestDto(platform = "android", deviceToken = "fcm-test-token-$id")
                    notifications.registerPushDevice(id, device, dataSource.insertLiveSession(id))
                }
            }

        "a like pushes one LIKE, and a second like within 4 hours is batched into it" {
            runBlocking {
                val (recipient, first, second) = seed("Riley", "Avery", "Casey")
                val service = swipeService()

                service.submitAction(first, service.dealtRequest(first, recipient, SwipeAction.LIKE, UUID.randomUUID()))
                service.submitAction(second, service.dealtRequest(second, recipient, SwipeAction.LIKE, UUID.randomUUID()))

                assertEquals(1, dataSource.pushes(recipient, "like"))
                val (jsonb, title, body) = dataSource.pushRow(recipient, "like")
                // jsonb::text prints `"key": "value"`; compare without the spaces.
                val payload = jsonb.replace(" ", "")
                assertFalse(payload.contains(first.toString()), "the payload never carries who liked")
                assertTrue(payload.contains("\"target\":\"activity\""))
                assertTrue(payload.contains("\"activityTab\":\"flirts\""))
                assertFalse(title.contains("Avery") || body.contains("Avery"), "no names")
            }
        }

        "a like that makes a match pushes MATCH, not LIKE" {
            runBlocking {
                val (a, b) = seed("Avery", "Blake")
                val service = swipeService()

                service.submitAction(a, service.dealtRequest(a, b, SwipeAction.LIKE, UUID.randomUUID()))
                service.submitAction(b, service.dealtRequest(b, a, SwipeAction.LIKE, UUID.randomUUID()))

                assertEquals(1, dataSource.pushes(b, "like"), "a's like, before the match")
                assertEquals(0, dataSource.pushes(a, "like"), "b's like made the match")
                assertEquals(1, dataSource.pushes(a, "match"))
            }
        }

        "a Pineapple Like pushes PINEAPPLE_LIKE, one per sender" {
            runBlocking {
                val (recipient, first, second) = seed("Riley", "Avery", "Casey")
                val service = swipeService()

                service.submitAction(first, service.dealtRequest(first, recipient, SwipeAction.PINEAPPLE_LIKE, UUID.randomUUID()))
                service.submitAction(second, service.dealtRequest(second, recipient, SwipeAction.PINEAPPLE_LIKE, UUID.randomUUID()))

                assertEquals(2, dataSource.pushes(recipient, "pineapple_like"), "throttled per sender, not per recipient")
                assertEquals(0, dataSource.pushes(recipient, "like"))
                assertFalse(dataSource.pushRow(recipient, "pineapple_like").first.contains(first.toString()))
            }
        }

        "Activity or Flirts notifications off: no like push" {
            runBlocking {
                val (recipient, liker, other) = seed("Riley", "Avery", "Casey")
                val service = swipeService()
                notifications.updatePreferences(recipient, UpdateNotificationPreferencesRequestDto(flirtsEnabled = false))

                service.submitAction(liker, service.dealtRequest(liker, recipient, SwipeAction.LIKE, UUID.randomUUID()))
                val activityOff = UpdateNotificationPreferencesRequestDto(flirtsEnabled = true, activityEnabled = false)
                notifications.updatePreferences(recipient, activityOff)
                service.submitAction(other, service.dealtRequest(other, recipient, SwipeAction.PINEAPPLE_LIKE, UUID.randomUUID()))

                assertEquals(0, dataSource.pushes(recipient, "like"))
                assertEquals(0, dataSource.pushes(recipient, "pineapple_like"))
            }
        }

        "a like rewound or a recipient gone before delivery pushes nothing" {
            runBlocking {
                val (recipient, rewound, live, toGone) = seed("Riley", "Avery", "Casey", "Gone")
                val repository = JdbcSwipeRepository(dataSource)
                val delivery = MatchSideEffectDelivery(activity, notifications, null, JdbcMatchSideEffectLiveness(dataSource))

                // Recorded (with its side effect in the outbox) but not yet delivered.
                val rewoundLike = repository.recordSwipeAction(UUID.randomUUID(), rewound, recipient, SwipeAction.LIKE)
                dataSource.rewindAllFrom(rewound)
                rewoundLike.sideEffects.orEmpty().forEach { delivery.deliver(it) }
                assertEquals(0, dataSource.pushes(recipient, "like"), "a rewound like")

                val goneLike = repository.recordSwipeAction(UUID.randomUUID(), live, toGone, SwipeAction.LIKE)
                dataSource.deleteAccount(toGone)
                goneLike.sideEffects.orEmpty().forEach { delivery.deliver(it) }
                assertEquals(0, dataSource.pushes(toGone, "like"), "a deleted recipient")

                // Control: a live like delivered the same way pushes.
                val liveLike = repository.recordSwipeAction(UUID.randomUUID(), live, recipient, SwipeAction.LIKE)
                liveLike.sideEffects.orEmpty().forEach { delivery.deliver(it) }
                assertEquals(1, dataSource.pushes(recipient, "like"))
            }
        }
    })

private fun DataSource.pushes(
    recipient: UUID,
    kind: String,
): Int =
    connection.use { c ->
        c.prepareStatement("SELECT COUNT(*) FROM notification_outbox WHERE recipient_user_id = ? AND kind = ?").use { s ->
            s.setObject(1, recipient)
            s.setString(2, kind)
            s.executeQuery().use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }
    }

/** (payload, title, body) of the one push of [kind] to [recipient]. */
private fun DataSource.pushRow(
    recipient: UUID,
    kind: String,
): Triple<String, String, String> =
    connection.use { c ->
        c.prepareStatement("SELECT payload::text, title, body FROM notification_outbox WHERE recipient_user_id = ? AND kind = ?").use { s ->
            s.setObject(1, recipient)
            s.setString(2, kind)
            s.executeQuery().use { rs ->
                check(rs.next()) { "no $kind push" }
                Triple(rs.getString(1), rs.getString(2), rs.getString(3))
            }
        }
    }

private fun DataSource.rewindAllFrom(actor: UUID) {
    connection.use { c ->
        c.prepareStatement("UPDATE swipe_actions SET rewound_at = now() WHERE actor_user_id = ?").use { s ->
            s.setObject(1, actor)
            s.executeUpdate()
        }
    }
}

private fun DataSource.deleteAccount(userId: UUID) {
    connection.use { c ->
        c.prepareStatement("UPDATE users SET deleted_at = now() WHERE id = ?").use { s ->
            s.setObject(1, userId)
            s.executeUpdate()
        }
    }
}
