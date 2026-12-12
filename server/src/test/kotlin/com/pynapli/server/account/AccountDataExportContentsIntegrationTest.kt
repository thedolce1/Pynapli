package com.pynapli.server.account

import com.pynapli.server.auth.AuthService
import com.pynapli.server.auth.JdbcAuthRepository
import com.pynapli.server.auth.security.PasswordHasher
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.testsupport.signUpVerified
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The export runs every section against the real schema and leaves secrets out. */
class AccountDataExportContentsIntegrationTest {
    private val dataSource = PynapliTestDatabase.dataSource
    private val auth = AuthService(JdbcAuthRepository(dataSource), passwordHasher = PasswordHasher(iterations = 1_000))

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
    }

    private fun sql(
        statement: String,
        vararg params: Any,
    ) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(statement).use {
                params.forEachIndexed { index, value -> it.setObject(index + 1, value) }
                it.executeUpdate()
            }
        }
    }

    @Test
    fun theExportCoversEverySectionWithoutSecrets() =
        runBlocking<Unit> {
            val me = auth.signUpVerified("export@example.com", "export-password-1", platform = "android", appVersion = "1.0")
            val other = auth.signUpVerified("other@example.com", "export-password-1", platform = "android", appVersion = "1.0")
            val myId = UUID.fromString(me.user.userId)
            val otherId = UUID.fromString(other.user.userId)
            sql("INSERT INTO swipe_actions (id, actor_user_id, target_user_id, action) VALUES (?, ?, ?, 'like')", UUID.randomUUID(), myId, otherId)
            // Postgres orders uuids by their bytes (= the hex text), not by java.util.UUID.compareTo
            // (signed longs), so pick the canonical pair the way the matches check constraint does.
            val (first, second) = listOf(myId, otherId).sortedBy { it.toString() }
            sql("INSERT INTO matches (id, user_a, user_b) VALUES (?, ?, ?)", UUID.randomUUID(), first, second)
            sql("INSERT INTO user_blocks (id, blocker_user_id, blocked_user_id, reason) VALUES (?, ?, ?, 'qa')", UUID.randomUUID(), myId, otherId)
            sql("INSERT INTO favorite_profiles (user_id, favorite_user_id) VALUES (?, ?)", myId, otherId)
            // Someone else's star on this person is theirs, and must not show up here.
            sql("INSERT INTO favorite_profiles (user_id, favorite_user_id) VALUES (?, ?)", otherId, myId)
            sql(
                "INSERT INTO push_devices (id, user_id, platform, device_token) VALUES (?, ?, 'android', 'secret-push-token-123')",
                UUID.randomUUID(),
                myId,
            )

            val archive =
                JdbcAccountDataExportArchiver(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                    metInPersonAccountData =
                        com.pynapli.server.metinperson.MetInPersonAccountData
                            .localDevelopment(),
                    incomingActivity = com.pynapli.server.testsupport.NoIncomingActivity,
                ).buildArchive(myId)
            val text = archive.bytes.decodeToString()
            val document = Json.parseToJsonElement(text).jsonObject

            JdbcAccountDataExportArchiver.EXPORT_SECTIONS.forEach { (name, _) ->
                assertTrue(document[name] is JsonArray, "section $name present")
            }
            assertEquals(1, (document["likesAndPasses"] as JsonArray).size)
            assertTrue(text.contains(otherId.toString()), "the match names the other person")
            assertEquals(1, (document["blocks"] as JsonArray).size)
            assertEquals(1, (document["favorites"] as JsonArray).size)
            assertEquals(1, (document["signIns"] as JsonArray).size)
            assertEquals(1, (document["pushDevices"] as JsonArray).size)

            listOf("secret-push-token-123", "access_token_hash", "refresh_token_hash", "password_hash", "device_token", "storage_object_key")
                .forEach { secret -> assertFalse(text.contains(secret), "export must not contain $secret") }
        }

    @Test
    fun theExportListsGenderChangesAndLabelsLikesWithdrawnByAChange() =
        runBlocking<Unit> {
            val me = auth.signUpVerified("gender-export@example.com", "export-password-1")
            val other = auth.signUpVerified("gender-other@example.com", "export-password-1")
            val myId = UUID.fromString(me.user.userId)
            val otherId = UUID.fromString(other.user.userId)
            sql("INSERT INTO profile_gender_changes (user_id, from_gender, to_gender, source) VALUES (?, NULL, 'man', 'onboarding')", myId)
            sql("INSERT INTO profile_gender_changes (user_id, from_gender, to_gender, source) VALUES (?, NULL, 'man', 'restored')", myId)
            sql(
                "INSERT INTO profile_gender_changes (user_id, from_gender, to_gender, source, changed_by) VALUES (?, 'man', 'woman', 'support', 'ops-internal-admin-7')",
                myId,
            )
            sql(
                "INSERT INTO swipe_actions (id, actor_user_id, target_user_id, action, rewound_at, retired_reason) VALUES (?, ?, ?, 'like', now(), 'gender_changed')",
                UUID.randomUUID(),
                myId,
                otherId,
            )

            val text =
                JdbcAccountDataExportArchiver(
                    dataSource,
                    contactBlockTokens =
                        com.pynapli.server.contactblocks.ContactBlockTokens
                            .localDevelopment(),
                    metInPersonAccountData =
                        com.pynapli.server.metinperson.MetInPersonAccountData
                            .localDevelopment(),
                    incomingActivity = com.pynapli.server.testsupport.NoIncomingActivity,
                ).buildArchive(myId).bytes.decodeToString()
            val document = Json.parseToJsonElement(text).jsonObject

            val changes = document["genderChanges"] as JsonArray
            assertEquals(3, changes.size)
            assertTrue(text.contains("Set when you signed up"))
            // A restored gender reads neutrally: nothing says it came from a deleted account.
            assertTrue(text.contains("Set by Pynapli"))
            val changesText = changes.toString()
            assertFalse(changesText.contains("deleted", ignoreCase = true), "a restored gender never mentions a deleted account")
            assertFalse(changesText.contains("restored", ignoreCase = true))
            assertTrue(text.contains("Changed by Pynapli support"))
            assertFalse(text.contains("ops-internal-admin-7"), "the admin behind a support change is not exported")
            assertTrue(text.contains("withdrawn when you changed your gender"))
        }
}
