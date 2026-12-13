package com.pynapli.server.notifications

import com.pynapli.server.account.JdbcAccountLifecycleRepository
import com.pynapli.server.auth.AuthException
import com.pynapli.server.auth.AuthService
import com.pynapli.server.auth.JdbcAuthRepository
import com.pynapli.server.auth.security.PasswordHasher
import com.pynapli.server.retention.DataRetentionService
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.testsupport.signUpVerified
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** A phone stops getting notifications when the session that registered it ends, for good (SEC-7 #6). */
class PushDeviceSessionIntegrationTest {
    private val dataSource = PynapliTestDatabase.dataSource
    private val auth = AuthService(JdbcAuthRepository(dataSource), passwordHasher = PasswordHasher(iterations = 1_000))
    private val notifications = JdbcNotificationRepository(dataSource)

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
    }

    private suspend fun signUp() = auth.signUpVerified("push@example.com", "push-password-1", platform = "android", appVersion = "1.0")

    private suspend fun register(
        userId: UUID,
        token: String,
        sessionId: UUID?,
    ) = notifications.upsertPushDevice(
        userId = userId,
        registration = PushDeviceRegistration("android", token, "1.0", null, null, true, sessionId = sessionId),
        deviceIdFactory = UUID::randomUUID,
    )

    private suspend fun tokens(userId: UUID) = notifications.listActivePushTargets(userId).map { it.deviceToken }.toSet()

    /**
     * SEC-7 review: a registration always carries its session. A token rotated mid-request answers
     * UNAUTHENTICATED (the client refreshes and registers again) instead of a sessionless row that never gets a
     * push; the refreshed token resolves to the same session, which survives the rotation.
     */
    @Test
    fun aRegistrationWithARotatedTokenIsRefusedNotStoredWithoutItsSession() =
        runBlocking<Unit> {
            val phone = signUp()
            val (user, sessionId) = auth.authenticateWithSessionWithoutActivity(phone.accessToken)
            assertEquals(UUID.fromString(phone.user.userId), user.id)

            val refreshed = auth.refresh(phone.refreshToken)

            val refused = assertFailsWith<AuthException> { auth.authenticateWithSessionWithoutActivity(phone.accessToken) }
            assertEquals("UNAUTHENTICATED", refused.code)
            assertEquals(sessionId, auth.authenticateWithSessionWithoutActivity(refreshed.accessToken).second)
        }

    @Test
    fun aDeviceStopsReceivingWhenItsSessionIsSignedOut() =
        runBlocking<Unit> {
            val phone = signUp()
            val userId = UUID.fromString(phone.user.userId)
            val tablet = auth.loginEmail("push@example.com", "push-password-1", null, "android", "1.0")
            register(userId, "phone-token-0000000000", auth.sessionIdFor(phone.accessToken))
            register(userId, "tablet-token-000000000", auth.sessionIdFor(tablet.accessToken))
            assertEquals(setOf("phone-token-0000000000", "tablet-token-000000000"), tokens(userId))
            assertEquals(2, notifications.getDeliveryGate(userId)?.activeDeviceCount)

            auth.logout(tablet.accessToken)

            assertEquals(setOf("phone-token-0000000000"), tokens(userId))
            assertEquals(1, notifications.getDeliveryGate(userId)?.activeDeviceCount)
        }

    @Test
    fun signingInAgainOnTheSamePhoneMovesTheDeviceToTheNewSession() =
        runBlocking<Unit> {
            val first = signUp()
            val userId = UUID.fromString(first.user.userId)
            register(userId, "phone-token-0000000000", auth.sessionIdFor(first.accessToken))
            auth.logout(first.accessToken)
            assertTrue(tokens(userId).isEmpty())

            val again = auth.loginEmail("push@example.com", "push-password-1", null, "android", "1.0")
            register(userId, "phone-token-0000000000", auth.sessionIdFor(again.accessToken))

            assertEquals(setOf("phone-token-0000000000"), tokens(userId))
        }

    /** SEC-7 (#6): a device without a session (legacy, or a bug) never receives: there is no NULL branch. */
    @Test
    fun aDeviceWithoutASessionNeverReceives() =
        runBlocking<Unit> {
            val phone = signUp()
            val userId = UUID.fromString(phone.user.userId)
            register(userId, "legacy-token-000000000", sessionId = null)

            assertTrue(tokens(userId).isEmpty())
            assertEquals(0, notifications.getDeliveryGate(userId)?.activeDeviceCount)
        }

    /**
     * SEC-7 (#6): the retention purge of a long-revoked session used to null the device's session_id, and
     * NULL meant "always deliver": a signed-out phone got the account's pushes again a month later. The
     * device now goes with its session.
     */
    @Test
    fun purgingARevokedSessionNeverBringsItsDeviceBack() =
        runBlocking<Unit> {
            val phone = signUp()
            val userId = UUID.fromString(phone.user.userId)
            register(userId, "stolen-token-000000000", auth.sessionIdFor(phone.accessToken))
            auth.logout(phone.accessToken)

            DataRetentionService(dataSource, deadSessionGrace = Duration.ZERO).runOnce()

            assertEquals(0, count("SELECT count(*) FROM user_sessions WHERE user_id = ?", userId), "the session was purged")
            assertEquals(0, count("SELECT count(*) FROM push_devices WHERE user_id = ?", userId), "and its device with it")
            assertTrue(tokens(userId).isEmpty())
        }

    /** SEC-7 (#6): any revoke path disables the device at once (V189 trigger), not only the sign-out route. */
    @Test
    fun revokingASessionAnyWayDisablesItsDevice() =
        runBlocking<Unit> {
            val phone = signUp()
            val userId = UUID.fromString(phone.user.userId)
            val sessionId = requireNotNull(auth.sessionIdFor(phone.accessToken))
            register(userId, "revoked-token-00000000", sessionId)

            execute("UPDATE user_sessions SET revoked_at = now() WHERE id = ?", sessionId)

            assertEquals(1, count("SELECT count(*) FROM push_devices WHERE user_id = ? AND disabled_at IS NOT NULL", userId))
            // Even if the session row were somehow un-revoked, the device stays off until the app registers again.
            execute("UPDATE user_sessions SET revoked_at = NULL WHERE id = ?", sessionId)
            assertTrue(tokens(userId).isEmpty())
        }

    @Test
    fun devicesStopWhenTheAccountIsDeleted() =
        runBlocking<Unit> {
            val phone = signUp()
            val userId = UUID.fromString(phone.user.userId)
            register(userId, "deleted-token-00000000", auth.sessionIdFor(phone.accessToken))
            assertEquals(setOf("deleted-token-00000000"), tokens(userId))

            JdbcAccountLifecycleRepository(
                dataSource,
                com.pynapli.server.contactblocks.ContactBlockTokens
                    .localDevelopment(),
                metInPersonAccountData =
                    com.pynapli.server.metinperson.MetInPersonAccountData
                        .localDevelopment(),
            ).deleteAccount(userId)

            assertTrue(tokens(userId).isEmpty())
        }

    private fun count(
        sql: String,
        userId: UUID,
    ): Int =
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                statement.setObject(1, userId)
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }
        }

    private fun execute(
        sql: String,
        id: UUID,
    ) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                statement.setObject(1, id)
                statement.executeUpdate()
            }
        }
    }
}
