package com.pynapli.server.profile

import com.pynapli.server.account.JdbcAccountLifecycleRepository
import com.pynapli.server.auth.AUTH_PRIVACY_VERSION
import com.pynapli.server.auth.AUTH_TERMS_VERSION
import com.pynapli.server.auth.AuthService
import com.pynapli.server.auth.JdbcAuthRepository
import com.pynapli.server.auth.NewSocialIdentity
import com.pynapli.server.auth.security.PasswordHasher
import com.pynapli.server.auth.security.Sha256
import com.pynapli.server.auth.social.JdbcSocialIdentityRepository
import com.pynapli.server.auth.social.SocialAccountCreation
import com.pynapli.server.auth.social.SocialLinkOutcome
import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.db.inTransaction
import com.pynapli.server.metinperson.MetInPersonAccountData
import com.pynapli.server.safety.JdbcBlockRepository
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.testsupport.signUpVerified
import com.pynapli.server.verification.insertVerificationUser
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * RT-5 D4 (founder decision 2026-12-08): deleting the account and signing up again with the same email
 * address or Google / Apple account keeps a quarantine (risk 50 or more) and the blocks against it,
 * for up to 12 months, through a record sealed under the identifier itself (GenderLockFingerprints).
 */
class DeletionSafetyRecordIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val auth = AuthService(JdbcAuthRepository(dataSource), passwordHasher = PasswordHasher(iterations = 1_000))
    private val tokens = ContactBlockTokens.localDevelopment()
    private val fingerprints = GenderLockFingerprints(tokens)
    private val blocks = JdbcBlockRepository(dataSource)

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
    }

    private fun lifecycle() =
        JdbcAccountLifecycleRepository(
            dataSource,
            tokens,
            metInPersonAccountData = MetInPersonAccountData.localDevelopment(),
        )

    private suspend fun signUp(email: String): UUID = UUID.fromString(auth.signUpVerified(email, "safety-record-password-1").user.userId)

    @Test
    fun aQuarantinedMemberWhoDeletesAndSignsUpAgainIsStillQuarantinedAndStillBlocked() =
        runBlocking<Unit> {
            val blocker = dataSource.insertVerificationUser("Blocker")
            val goneBlocker = dataSource.insertVerificationUser("Gone")
            val first = signUp("quarantined@example.com")
            setRisk(first, score = 75, tier = "quarantine")
            block(blocker, first)
            block(goneBlocker, first)
            requireNotNull(lifecycle().deleteAccount(first))
            // This blocker deletes their own account after the record was sealed.
            execute("UPDATE users SET status = 'deleted', deleted_at = now() WHERE id = ?", goneBlocker)

            // Nothing readable on the row: the record is sealed, and the gender is unset.
            assertEquals(2, count("SELECT count(*) FROM gender_lock_fingerprints WHERE gender IS NULL AND safety_seal IS NOT NULL"))
            assertEquals(0, count("SELECT count(*) FROM gender_lock_fingerprints WHERE encode(safety_seal, 'escape') LIKE '%$blocker%'"))

            val again = signUp("quarantined@example.com")
            assertEquals("quarantine", riskTier(again))
            assertEquals(75, intQuery("SELECT admin_floor_score FROM account_risk_states WHERE user_id = ?", again))
            assertEquals(
                1,
                intQuery("SELECT count(*)::integer FROM account_risk_events WHERE user_id = ? AND source = 'deletion_fingerprint' AND score_after = 75", again),
            )
            // The blocker still never meets him, and their Blocked list doesn't reveal the new account.
            assertTrue(blocks.isBlockedEitherWay(blocker, again))
            assertFalse(blocks.listBlocks(blocker).any { it.blockedUserId == again })
            // A blocker who deleted their own account since is ignored.
            assertEquals(0, intQuery("SELECT count(*)::integer FROM user_blocks WHERE blocker_user_id = ? AND blocked_user_id = ?", goneBlocker, again))
        }

    @Test
    fun aDeletedAccountsGoogleIdentityBringsTheRecordToTheAccountThatLinksIt() =
        runBlocking<Unit> {
            val blocker = dataSource.insertVerificationUser("Blocker")
            val first = signUp("google-quarantined@example.com")
            execute(
                "INSERT INTO auth_identities (id, user_id, provider, provider_subject) VALUES (?, ?, 'google', 'google-subject-d4')",
                UUID.randomUUID(),
                first,
            )
            setRisk(first, score = 80, tier = "quarantine")
            block(blocker, first)
            requireNotNull(lifecycle().deleteAccount(first))

            // A live account with a different address links that Google account.
            val live = dataSource.insertVerificationUser("Live")
            val outcome =
                JdbcSocialIdentityRepository(dataSource, fingerprints).link(
                    live,
                    NewSocialIdentity(UUID.randomUUID(), "google", "google-subject-d4", emailVerified = true, emailHint = null),
                )
            assertEquals(SocialLinkOutcome.Linked, outcome)
            assertEquals("quarantine", riskTier(live))
            assertTrue(blocks.isBlockedEitherWay(blocker, live))
        }

    @Test
    fun signingUpWithTheDeletedAccountsGoogleIdentityRestoresTheRecord() =
        runBlocking<Unit> {
            val blocker = dataSource.insertVerificationUser("Blocker")
            val first = signUp("google-signup@example.com")
            execute(
                "INSERT INTO auth_identities (id, user_id, provider, provider_subject) VALUES (?, ?, 'google', 'google-subject-signup')",
                UUID.randomUUID(),
                first,
            )
            setRisk(first, score = 90, tier = "terminate")
            block(blocker, first)
            requireNotNull(lifecycle().deleteAccount(first))

            // A new account made with Continue with Google, no address shared by the provider.
            val newUserId = UUID.randomUUID()
            val created =
                JdbcSocialIdentityRepository(dataSource, fingerprints).createAccount(
                    userId = newUserId,
                    identity = NewSocialIdentity(UUID.randomUUID(), "google", "google-subject-signup", emailVerified = false, emailHint = null),
                    emailHash = null,
                    emailCanonicalHash = null,
                    birthdate = LocalDate.of(1990, 1, 1),
                    displayAge = 36,
                    acceptedAt = Instant.now(),
                    termsVersion = AUTH_TERMS_VERSION,
                    privacyVersion = AUTH_PRIVACY_VERSION,
                    emailVerifiedAt = null,
                )
            assertTrue(created is SocialAccountCreation.Created)
            assertEquals("terminate", riskTier(newUserId))
            assertTrue(blocks.isBlockedEitherWay(blocker, newUserId))
        }

    @Test
    fun aRecordComesBackThroughACanonicalAliasOfTheDeletedAddress() =
        runBlocking<Unit> {
            val blocker = dataSource.insertVerificationUser("Blocker")
            val first = signUp("alex@gmail.com")
            setRisk(first, score = 75, tier = "quarantine")
            block(blocker, first)
            requireNotNull(lifecycle().deleteAccount(first))

            // A Gmail-dot and +tag alias of the same mailbox: only the email_canonical row matches.
            val again = signUp("a.lex+1@gmail.com")
            assertEquals("quarantine", riskTier(again))
            assertTrue(blocks.isBlockedEitherWay(blocker, again))
        }

    @Test
    fun aLaterDeletionOnASharedAliasNeverWipesTheEarlierRecord() =
        runBlocking<Unit> {
            val blocker = dataSource.insertVerificationUser("Blocker")
            // While still clean, he also makes an alias account and gives it a gender.
            val first = signUp("sam@gmail.com")
            val alias = signUp("sam+2@gmail.com")
            execute("UPDATE profiles SET gender = 'man' WHERE user_id = ?", alias)
            setRisk(first, score = 75, tier = "quarantine")
            block(blocker, first)
            requireNotNull(lifecycle().deleteAccount(first))
            // The alias has a gender but no record of its own: its row on the shared canonical
            // fingerprint must keep the first account's seal.
            requireNotNull(lifecycle().deleteAccount(alias))

            val again = signUp("sam+3@gmail.com")
            assertEquals("quarantine", riskTier(again))
            assertEquals(75, intQuery("SELECT admin_floor_score FROM account_risk_states WHERE user_id = ?", again))
            assertTrue(blocks.isBlockedEitherWay(blocker, again))
        }

    @Test
    fun aSacrificialAliasWithALowerScoreNeverLowersTheRecord() =
        runBlocking<Unit> {
            val firstBlocker = dataSource.insertVerificationUser("First blocker")
            val aliasBlocker = dataSource.insertVerificationUser("Alias blocker")
            val first = signUp("kim@gmail.com")
            val alias = signUp("k.im+2@gmail.com")
            setRisk(first, score = 80, tier = "quarantine")
            block(firstBlocker, first)
            requireNotNull(lifecycle().deleteAccount(first))
            setRisk(alias, score = 55, tier = "friction")
            block(aliasBlocker, alias)
            requireNotNull(lifecycle().deleteAccount(alias))

            // The higher score and every blocker of both deletions.
            val again = signUp("kim+3@gmail.com")
            assertEquals(80, intQuery("SELECT admin_floor_score FROM account_risk_states WHERE user_id = ?", again))
            assertTrue(blocks.isBlockedEitherWay(firstBlocker, again))
            assertTrue(blocks.isBlockedEitherWay(aliasBlocker, again))
        }

    @Test
    fun belowFiftyOnlyTheBlocksCarry() =
        runBlocking<Unit> {
            val blocker = dataSource.insertVerificationUser("Blocker")
            val first = signUp("watch@example.com")
            setRisk(first, score = 45, tier = "watch")
            block(blocker, first)
            requireNotNull(lifecycle().deleteAccount(first))

            val again = signUp("watch@example.com")
            assertNotCarried(again)
            assertTrue(blocks.isBlockedEitherWay(blocker, again))
        }

    @Test
    fun aCarriedBlockIsHiddenUntilTheBlockerBlocksExplicitly() =
        runBlocking<Unit> {
            val blocker = dataSource.insertVerificationUser("Blocker")
            val first = signUp("hidden-block@example.com")
            block(blocker, first)
            requireNotNull(lifecycle().deleteAccount(first))
            val again = signUp("hidden-block@example.com")

            assertEquals(1, intQuery("SELECT count(*)::integer FROM user_blocks WHERE blocker_user_id = ? AND blocked_user_id = ? AND carried", blocker, again))
            assertFalse(blocks.listBlocks(blocker).any { it.blockedUserId == again })

            blocks.block(blocker, again, null) { UUID.randomUUID() }
            assertTrue(blocks.listBlocks(blocker).any { it.blockedUserId == again }, "an explicit block is an ordinary, visible one")
            assertEquals(0, intQuery("SELECT count(*)::integer FROM user_blocks WHERE blocker_user_id = ? AND carried", blocker))
        }

    @Test
    fun afterTwelveMonthsTheRecordNoLongerApplies() =
        runBlocking<Unit> {
            val blocker = dataSource.insertVerificationUser("Blocker")
            val first = signUp("expired@example.com")
            setRisk(first, score = 75, tier = "quarantine")
            block(blocker, first)
            requireNotNull(lifecycle().deleteAccount(first))
            execute("UPDATE gender_lock_fingerprints SET expires_at = now() - interval '1 day'")

            val again = signUp("expired@example.com")
            assertNotCarried(again)
            assertFalse(blocks.isBlockedEitherWay(blocker, again))
        }

    @Test
    fun theSealOpensOnlyWithItsOwnIdentifier() =
        runBlocking<Unit> {
            val blocker = dataSource.insertVerificationUser("Blocker")
            val first = signUp("sealed@example.com")
            setRisk(first, score = 72, tier = "quarantine")
            block(blocker, first)
            requireNotNull(lifecycle().deleteAccount(first))

            val own = fingerprints.of(emailHash = Sha256.hash("sealed@example.com")).single()
            val other = fingerprints.of(emailHash = Sha256.hash("someone-else@example.com")).single()
            val sealed =
                dataSource.connection.use { connection ->
                    connection.prepareStatement("SELECT safety_seal FROM gender_lock_fingerprints WHERE kind = 'email' AND fingerprint = ?").use { statement ->
                        statement.setString(1, own.fingerprint)
                        statement.executeQuery().use { rs ->
                            rs.next()
                            rs.getBytes(1)
                        }
                    }
                }
            val opened = assertNotNull(DeletionSafetySeal.open(own, sealed))
            assertEquals(72, opened.riskScore)
            assertEquals(setOf(blocker), opened.blockedBy)
            // Another identifier's key can't open it, even pointed at this row.
            assertNull(DeletionSafetySeal.open(own.copy(sealKey = other.sealKey), sealed))
            assertNull(DeletionSafetySeal.open(other, sealed))

            // And another address restores nothing.
            val stranger = signUp("someone-else@example.com")
            assertNotCarried(stranger)
            assertFalse(blocks.isBlockedEitherWay(blocker, stranger))
        }

    @Test
    fun aNewerGenderlessRowNeverHidesAnOlderLockedGender() =
        runBlocking<Unit> {
            val email = fingerprints.of(emailHash = Sha256.hash("older@example.com")).single()
            val google = fingerprints.of(emailHash = null, socialProvider = "google", socialSubject = "google-older").single()
            execute(
                "INSERT INTO gender_lock_fingerprints (fingerprint, kind, gender, created_at, expires_at) " +
                    "VALUES (?, 'email', 'woman', now() - interval '3 months', now() + interval '9 months')",
                email.fingerprint,
            )
            execute(
                "INSERT INTO gender_lock_fingerprints (fingerprint, kind, gender, safety_seal, created_at, expires_at) " +
                    "VALUES (?, 'google', NULL, '\\x00'::bytea, now() - interval '1 month', now() + interval '11 months')",
                google.fingerprint,
            )
            val fresh = dataSource.insertVerificationUser("Fresh")
            dataSource.connection.use { connection ->
                connection.inTransaction {
                    assertEquals("woman", connection.restoreLockedGender(fresh, listOf(email, google)))
                }
            }
        }

    // Sign-up itself may write a clean risk row; what matters is that nothing was carried.
    private fun assertNotCarried(userId: UUID) {
        assertTrue(riskTier(userId) in setOf(null, "clean"))
        assertEquals(0, intQuery("SELECT count(*)::integer FROM account_risk_events WHERE user_id = ? AND source = 'deletion_fingerprint'", userId))
    }

    private fun setRisk(
        userId: UUID,
        score: Int,
        tier: String,
    ) {
        execute(
            "INSERT INTO account_risk_states (user_id, score, tier) VALUES (?, ?, ?) ON CONFLICT (user_id) DO UPDATE SET score = EXCLUDED.score, tier = EXCLUDED.tier",
            userId,
            score,
            tier,
        )
    }

    private fun block(
        blocker: UUID,
        blocked: UUID,
    ) {
        execute("INSERT INTO user_blocks (id, blocker_user_id, blocked_user_id) VALUES (?, ?, ?)", UUID.randomUUID(), blocker, blocked)
    }

    private fun riskTier(userId: UUID): String? =
        dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT tier FROM account_risk_states WHERE user_id = ?").use { statement ->
                statement.setObject(1, userId)
                statement.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }
        }

    private fun count(sql: String): Int =
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }
        }

    private fun intQuery(
        sql: String,
        vararg params: Any,
    ): Int =
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                statement.executeQuery().use { rs ->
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
}
