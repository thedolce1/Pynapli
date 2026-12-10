package com.pynapli.server.profile

import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.verification.insertVerificationUser
import com.pynapli.shared.network.dto.UpdateProfileRequestDto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * SEC-1 birthdate lock against Postgres: a first birthdate is free, re-saving it is not a change, one
 * change per 30 days before age verification, none after it, and a refused change writes nothing.
 */
class BirthdateLockIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val clock = Clock.fixed(Instant.parse("2026-12-03T12:00:00Z"), ZoneOffset.UTC)

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
    }

    private fun service() = ProfileService(JdbcProfileRepository(dataSource), clock)

    @Test
    fun aFirstSetIsFreeThenOneChangePer30Days() =
        runBlocking {
            val userId = dataSource.insertVerificationUser("Alex")
            val service = service()

            service.updateProfile(userId, UpdateProfileRequestDto(birthdate = "1990-01-01"))
            assertNull(changedAt(userId), "a first birthdate is not a change")
            // Every editor save sends the birthdate: the same one again is not a change.
            service.updateProfile(userId, UpdateProfileRequestDto(birthdate = "1990-01-01", bio = "Hi"))
            assertNull(changedAt(userId))

            service.updateProfile(userId, UpdateProfileRequestDto(birthdate = "1991-01-01"))
            assertNotNull(changedAt(userId))

            val error =
                assertFailsWith<ProfileException> {
                    service.updateProfile(userId, UpdateProfileRequestDto(birthdate = "1992-01-01", bio = "Changed"))
                }
            assertEquals("BIRTHDATE_CHANGE_COOLDOWN", error.code)
            assertEquals(LocalDate.parse("1991-01-01"), birthdate(userId))
            assertEquals("Hi", bio(userId), "a refused change writes nothing")

            // Saving other fields (birthdate unchanged) still works inside the cooldown.
            service.updateProfile(userId, UpdateProfileRequestDto(bio = "Still me"))
            assertEquals("Still me", bio(userId))

            execute("UPDATE profiles SET birthdate_changed_at = now() - interval '31 days' WHERE user_id = ?", userId)
            service.updateProfile(userId, UpdateProfileRequestDto(birthdate = "1992-01-01"))
            assertEquals(LocalDate.parse("1992-01-01"), birthdate(userId))
        }

    @Test
    fun afterAgeVerificationTheBirthdateIsLocked() =
        runBlocking {
            val userId = dataSource.insertVerificationUser("Verified")
            val service = service()
            service.updateProfile(userId, UpdateProfileRequestDto(birthdate = "1990-01-01"))
            execute("UPDATE profiles SET age_verified_at = now() WHERE user_id = ?", userId)

            val error =
                assertFailsWith<ProfileException> {
                    service.updateProfile(userId, UpdateProfileRequestDto(birthdate = "1985-01-01"))
                }
            assertEquals("BIRTHDATE_LOCKED", error.code)
            assertEquals(LocalDate.parse("1990-01-01"), birthdate(userId))

            // The verified birthdate re-sent with an ordinary edit is fine.
            service.updateProfile(userId, UpdateProfileRequestDto(birthdate = "1990-01-01", bio = "Verified me"))
            assertEquals("Verified me", bio(userId))
        }

    @Test
    fun twoConcurrentChangesCannotBothUseTheOneChange() =
        runBlocking {
            val userId = dataSource.insertVerificationUser("Race")
            service().updateProfile(userId, UpdateProfileRequestDto(birthdate = "1990-01-01"))

            val outcomes =
                listOf("1980-01-01", "1981-01-01", "1982-01-01", "1983-01-01")
                    .map { date ->
                        async(Dispatchers.IO) {
                            runCatching { service().updateProfile(userId, UpdateProfileRequestDto(birthdate = date)) }
                        }
                    }.awaitAll()

            assertEquals(1, outcomes.count { it.isSuccess }, "exactly one change wins")
            assertTrue(
                outcomes.filter { it.isFailure }.all { (it.exceptionOrNull() as? ProfileException)?.code == "BIRTHDATE_CHANGE_COOLDOWN" },
            )
        }

    @Test
    fun theDecisionRules() {
        val now = Instant.parse("2026-12-03T12:00:00Z")
        val stored = LocalDate.parse("1990-01-01")
        val other = LocalDate.parse("1991-01-01")
        assertFalse(decideMemberBirthdateWrite(null, stored, ageVerified = true, lastChangedAt = null, now = now), "first set")
        assertFalse(decideMemberBirthdateWrite(stored, stored, ageVerified = true, lastChangedAt = now, now = now), "unchanged")
        assertFalse(decideMemberBirthdateWrite(stored, null, ageVerified = true, lastChangedAt = now, now = now), "not sent")
        assertTrue(decideMemberBirthdateWrite(stored, other, ageVerified = false, lastChangedAt = null, now = now))
        assertTrue(decideMemberBirthdateWrite(stored, other, ageVerified = false, lastChangedAt = now.minus(BIRTHDATE_CHANGE_COOLDOWN), now = now))
        assertEquals(
            "BIRTHDATE_CHANGE_COOLDOWN",
            assertFailsWith<ProfileException> {
                decideMemberBirthdateWrite(stored, other, ageVerified = false, lastChangedAt = now.minusSeconds(60), now = now)
            }.code,
        )
        assertEquals(
            "BIRTHDATE_LOCKED",
            assertFailsWith<ProfileException> {
                decideMemberBirthdateWrite(stored, other, ageVerified = true, lastChangedAt = null, now = now)
            }.code,
        )
    }

    private fun changedAt(userId: UUID): Instant? =
        dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT birthdate_changed_at FROM profiles WHERE user_id = ?").use { statement ->
                statement.setObject(1, userId)
                statement.executeQuery().use { rs -> if (rs.next()) rs.getTimestamp(1)?.toInstant() else null }
            }
        }

    private fun birthdate(userId: UUID): LocalDate? =
        dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT birthdate FROM profiles WHERE user_id = ?").use { statement ->
                statement.setObject(1, userId)
                statement.executeQuery().use { rs -> if (rs.next()) rs.getDate(1)?.toLocalDate() else null }
            }
        }

    private fun bio(userId: UUID): String? =
        dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT bio FROM profiles WHERE user_id = ?").use { statement ->
                statement.setObject(1, userId)
                statement.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }
        }

    private fun execute(
        sql: String,
        vararg args: Any,
    ) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                args.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                statement.executeUpdate()
            }
        }
    }
}
