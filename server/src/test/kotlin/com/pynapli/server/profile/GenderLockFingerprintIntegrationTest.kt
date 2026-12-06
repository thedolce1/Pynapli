package com.pynapli.server.profile

import com.pynapli.server.account.JdbcAccountLifecycleRepository
import com.pynapli.server.auth.AuthService
import com.pynapli.server.auth.JdbcAuthRepository
import com.pynapli.server.auth.security.PasswordHasher
import com.pynapli.server.auth.security.canonicalEmailHash
import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.db.inTransaction
import com.pynapli.server.metinperson.MetInPersonAccountData
import com.pynapli.server.retention.DataRetentionService
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.testsupport.signUpVerified
import com.pynapli.server.verification.insertVerificationUser
import com.pynapli.shared.network.dto.UpdateProfileRequestDto
import kotlinx.coroutines.runBlocking
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * S2-4c deletion fingerprint (founder decision 2026-12-03): deleting an account that has a gender keeps
 * keyed one-way codes of its identifiers with that gender for 12 months; signing up again with the same
 * address (or Google / Apple subject) starts with that gender, already locked. Different, expired or
 * gender-less: a normal sign-up.
 */
class GenderLockFingerprintIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val auth = AuthService(JdbcAuthRepository(dataSource), passwordHasher = PasswordHasher(iterations = 1_000))
    private val tokens = ContactBlockTokens.localDevelopment()

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
    }

    private fun profiles() = ProfileService(JdbcProfileRepository(dataSource))

    private fun lifecycle() =
        JdbcAccountLifecycleRepository(
            dataSource,
            tokens,
            metInPersonAccountData = MetInPersonAccountData.localDevelopment(),
        )

    private suspend fun signUp(email: String): UUID = UUID.fromString(auth.signUpVerified(email, "gender-lock-password-1").user.userId)

    private fun count(sql: String): Int =
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }
        }

    private fun execute(
        sql: String,
        vararg params: Any,
    ) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                statement.executeUpdate()
            }
        }
    }

    @Test
    fun reSigningUpWithTheSameAddressRestoresTheGenderAlreadyLocked() =
        runBlocking {
            val first = signUp("returning@example.com")
            profiles().updateProfile(first, UpdateProfileRequestDto(gender = "man", genderSource = "onboarding"))
            requireNotNull(lifecycle().deleteAccount(first))

            assertEquals(1, count("SELECT count(*) FROM gender_lock_fingerprints WHERE kind = 'email' AND gender = 'man'"))
            // Never the address or its plain hash, and no link back to the deleted account.
            assertEquals(0, count("SELECT count(*) FROM gender_lock_fingerprints g JOIN users u ON u.email_hash = g.fingerprint"))
            // Kept about a year. created_at is truncated to the month (see the timing test below), so the
            // expiry is 11 to 12 months away depending on the day of the month: a fixed "360 days" floor
            // (365 - 5) failed from the 6th of any month on (the 7th when the year ahead has a 29 February).
            // Eleven months always holds.
            assertEquals(
                0,
                count("SELECT count(*) FROM gender_lock_fingerprints WHERE fingerprint LIKE '%returning%' OR expires_at < now() + interval '11 months'"),
            )

            val again = signUp("returning@example.com")
            val me = requireNotNull(JdbcProfileRepository(dataSource).getMe(again)).profile
            assertEquals("man", me.gender, "the gender comes back with the address")
            assertFalse(me.genderChangeAvailable, "and the one in-app change is already used")
            val history = JdbcProfileRepository(dataSource).genderChanges(again)
            assertEquals(listOf(GENDER_SOURCE_RESTORED), history.map { it.source })
            assertNull(history.single().changedBy)
            assertNull(history.single().fromGender)

            // The onboarding step re-sending the same gender is fine; a different one is locked.
            profiles().updateProfile(again, UpdateProfileRequestDto(gender = "man", genderSource = "onboarding"))
            val locked =
                assertFailsWith<ProfileException> {
                    profiles().updateProfile(again, UpdateProfileRequestDto(gender = "woman", genderSource = "onboarding"))
                }
            assertEquals("GENDER_CHANGE_LOCKED", locked.code)
        }

    @Test
    fun aDifferentAddressAnExpiredRowAndAGenderlessDeletionAreNormal() =
        runBlocking {
            val withGender = signUp("one@example.com")
            profiles().updateProfile(withGender, UpdateProfileRequestDto(gender = "woman", genderSource = "onboarding"))
            requireNotNull(lifecycle().deleteAccount(withGender))

            // A different address: nothing restored.
            val other = signUp("two@example.com")
            val otherMe = requireNotNull(JdbcProfileRepository(dataSource).getMe(other)).profile
            assertNull(otherMe.gender)
            assertTrue(otherMe.genderChangeAvailable)

            // Expired: never read, and the retention job purges it.
            execute("UPDATE gender_lock_fingerprints SET expires_at = now() - interval '1 day'")
            val afterExpiry = signUp("one@example.com")
            assertNull(requireNotNull(JdbcProfileRepository(dataSource).getMe(afterExpiry)).profile.gender)
            // The address and its canonical form: two rows, both expired.
            assertEquals(2, DataRetentionService(dataSource).runOnce().genderLockFingerprints)
            assertEquals(0, count("SELECT count(*) FROM gender_lock_fingerprints"))

            // A deleted member who never had a gender leaves no row.
            val genderless = signUp("three@example.com")
            requireNotNull(lifecycle().deleteAccount(genderless))
            assertEquals(0, count("SELECT count(*) FROM gender_lock_fingerprints"))
        }

    @Test
    fun aGoogleSubjectIsFingerprintedAndRestoresOnlyAMissingGender() =
        runBlocking {
            val first = signUp("google-user@example.com")
            execute(
                "INSERT INTO auth_identities (id, user_id, provider, provider_subject) VALUES (?, ?, 'google', 'google-subject-1')",
                UUID.randomUUID(),
                first,
            )
            profiles().updateProfile(first, UpdateProfileRequestDto(gender = "trans_woman", genderSource = "gate"))
            requireNotNull(lifecycle().deleteAccount(first))
            assertEquals(
                setOf("email", "email_canonical", "google"),
                dataSource.connection.use { connection ->
                    connection.createStatement().use { statement ->
                        statement.executeQuery("SELECT kind FROM gender_lock_fingerprints").use { rs ->
                            buildSet { while (rs.next()) add(rs.getString(1)) }
                        }
                    }
                },
            )

            val fingerprints = GenderLockFingerprints(tokens).of(emailHash = null, socialProvider = "google", socialSubject = "google-subject-1")
            val fresh = dataSource.insertVerificationUser("Fresh")
            val withGender = dataSource.insertVerificationUser("Set")
            execute("UPDATE profiles SET gender = 'man' WHERE user_id = ?", withGender)
            dataSource.connection.use { connection ->
                connection.inTransaction {
                    assertEquals("trans_woman", connection.restoreLockedGender(fresh, fingerprints))
                    assertNull(connection.restoreLockedGender(withGender, fingerprints), "a gender already set is never changed")
                    assertNull(connection.restoreLockedGender(fresh, GenderLockFingerprints(tokens).of(null, "google", "someone-else")))
                }
            }
            val repository = JdbcProfileRepository(dataSource)
            assertFalse(requireNotNull(repository.getMe(fresh)).profile.genderChangeAvailable)
            assertEquals("man", requireNotNull(repository.getMe(withGender)).profile.gender)
            assertTrue(requireNotNull(repository.getMe(withGender)).profile.genderChangeAvailable)
        }

    @Test
    fun deletingTwiceWithTheSameAddressOverwritesTheRow() =
        runBlocking {
            val first = signUp("twice@example.com")
            profiles().updateProfile(first, UpdateProfileRequestDto(gender = "non_binary", genderSource = "onboarding"))
            requireNotNull(lifecycle().deleteAccount(first))
            val second = signUp("twice@example.com")
            // Support moved them on; the newest deletion's gender wins.
            requireNotNull(JdbcProfileRepository(dataSource).adminSetGender(second, "woman", adminActorId = "ops-1", reason = "ticket"))
            requireNotNull(lifecycle().deleteAccount(second))
            // One row per kind (the address and its canonical form), each overwritten.
            assertEquals(2, count("SELECT count(*) FROM gender_lock_fingerprints"))
            assertEquals(1, count("SELECT count(*) FROM gender_lock_fingerprints WHERE kind = 'email' AND gender = 'woman'"))
            assertEquals(1, count("SELECT count(*) FROM gender_lock_fingerprints WHERE kind = 'email_canonical' AND gender = 'woman'"))
        }

    @Test
    fun aFingerprintCannotBeJoinedToTheDeletedAccountByTime() =
        runBlocking {
            val first = signUp("timing@example.com")
            execute(
                "INSERT INTO auth_identities (id, user_id, provider, provider_subject) VALUES (?, ?, 'apple', 'apple-subject-timing')",
                UUID.randomUUID(),
                first,
            )
            profiles().updateProfile(first, UpdateProfileRequestDto(gender = "woman", genderSource = "onboarding"))
            requireNotNull(lifecycle().deleteAccount(first))

            assertEquals(3, count("SELECT count(*) FROM gender_lock_fingerprints"))
            // No fingerprint time equals the account's deleted_at (or any other time on the users row).
            assertEquals(
                0,
                count(
                    "SELECT count(*) FROM gender_lock_fingerprints g JOIN users u " +
                        "ON g.created_at = u.deleted_at OR g.expires_at = u.deleted_at + interval '12 months' " +
                        "OR g.created_at = u.updated_at",
                ),
            )
            // Month-truncated in UTC (a quiet day can't single out one deletion), expiry that month + 12 months.
            assertEquals(
                0,
                count(
                    "SELECT count(*) FROM gender_lock_fingerprints " +
                        "WHERE created_at <> (date_trunc('month', created_at AT TIME ZONE 'UTC') AT TIME ZONE 'UTC') " +
                        "OR expires_at <> created_at + interval '12 months'",
                ),
            )
            assertEquals(
                3,
                count(
                    "SELECT count(*) FROM gender_lock_fingerprints " +
                        "WHERE created_at = (date_trunc('month', now() AT TIME ZONE 'UTC') AT TIME ZONE 'UTC')",
                ),
            )
            // Written in its own transaction: no fingerprint shares a transaction id with the users row.
            assertEquals(0, count("SELECT count(*) FROM gender_lock_fingerprints g JOIN users u ON g.xmin = u.xmin"))
            // Random ids: not sequential, nothing in common with the deleted user's id.
            assertEquals(0, count("SELECT count(*) FROM gender_lock_fingerprints g JOIN users u ON u.id = g.id"))
        }

    @Test
    fun aPlusTagOrGmailDotAliasOfTheDeletedAddressRestoresTheGender() =
        runBlocking {
            val first = signUp("Alex.Smith+old@gmail.com")
            assertEquals(
                1,
                count("SELECT count(*) FROM users WHERE email_canonical_hash IS NOT NULL AND email_canonical_hash <> email_hash"),
                "an account made by email sign-up stores its canonical address hash",
            )
            profiles().updateProfile(first, UpdateProfileRequestDto(gender = "trans_man", genderSource = "onboarding"))
            requireNotNull(lifecycle().deleteAccount(first))
            assertEquals(0, count("SELECT count(*) FROM users WHERE email_canonical_hash IS NOT NULL"), "nulled with email_hash")
            assertEquals(1, count("SELECT count(*) FROM gender_lock_fingerprints WHERE kind = 'email_canonical'"))
            // The canonical hash itself is never stored in the fingerprint table.
            assertEquals(
                0,
                count(
                    "SELECT count(*) FROM gender_lock_fingerprints WHERE fingerprint = '" +
                        canonicalEmailHash("alexsmith@gmail.com") + "'",
                ),
            )

            val alias = signUp("alexsmith@googlemail.com")
            val me = requireNotNull(JdbcProfileRepository(dataSource).getMe(alias)).profile
            assertEquals("trans_man", me.gender, "an alias of the same mailbox gets the gender back")
            assertFalse(me.genderChangeAvailable)

            // Dots on another domain name another mailbox: nothing restored.
            val dotted = signUp("jo.doe@example.com")
            profiles().updateProfile(dotted, UpdateProfileRequestDto(gender = "man", genderSource = "onboarding"))
            requireNotNull(lifecycle().deleteAccount(dotted))
            val undotted = signUp("jodoe@example.com")
            assertNull(requireNotNull(JdbcProfileRepository(dataSource).getMe(undotted)).profile.gender)
            // But a plus tag there is the same mailbox.
            val tagged = signUp("jo.doe+again@example.com")
            assertEquals("man", requireNotNull(JdbcProfileRepository(dataSource).getMe(tagged)).profile.gender)
        }
}
