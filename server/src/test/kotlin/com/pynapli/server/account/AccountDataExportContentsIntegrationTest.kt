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
            assertTrue(text.contains(otherId.toString()), "the block names the other person")
            assertEquals(1, (document["blocks"] as JsonArray).size)
            assertEquals(1, (document["favorites"] as JsonArray).size)
            assertEquals(1, (document["signIns"] as JsonArray).size)
            assertEquals(1, (document["pushDevices"] as JsonArray).size)

            listOf("secret-push-token-123", "access_token_hash", "refresh_token_hash", "password_hash", "device_token", "storage_object_key")
                .forEach { secret -> assertFalse(text.contains(secret), "export must not contain $secret") }
        }

    /**
     * SEC-7 review: the export follows the app's read rules. Unsent messages keep their row without their text,
     * disappeared ones are gone, and a match or conversation with someone blocked either way is left out, so a
     * blocked person can't tell a block from an unmatch.
     */
    @Test
    fun theExportAppliesTheReadRulesToMessagesMatchesAndConversations() =
        runBlocking<Unit> {
            val me = auth.signUpVerified("rules-export@example.com", "export-password-1")
            val blocker = auth.signUpVerified("rules-blocker@example.com", "export-password-1")
            val friend = auth.signUpVerified("rules-friend@example.com", "export-password-1")
            val myId = UUID.fromString(me.user.userId)
            val blockerId = UUID.fromString(blocker.user.userId)
            val friendId = UUID.fromString(friend.user.userId)

            fun conversationWith(otherId: UUID): UUID {
                val conversationId = UUID.randomUUID()
                sql(
                    "INSERT INTO conversations (id, kind, origin, created_by_user_id) VALUES (?, 'direct', 'grid', ?)",
                    conversationId,
                    myId,
                )
                sql(
                    "INSERT INTO conversation_participants (conversation_id, user_id) VALUES (?, ?), (?, ?)",
                    conversationId,
                    myId,
                    conversationId,
                    otherId,
                )
                val (first, second) = listOf(myId, otherId).sortedBy { it.toString() }
                sql("INSERT INTO matches (id, user_a, user_b) VALUES (?, ?, ?)", UUID.randomUUID(), first, second)
                return conversationId
            }
            val blockedChat = conversationWith(blockerId)
            val friendChat = conversationWith(friendId)
            // The other person blocked this one.
            sql(
                "INSERT INTO user_blocks (id, blocker_user_id, blocked_user_id, reason) VALUES (?, ?, ?, 'qa')",
                UUID.randomUUID(),
                blockerId,
                myId,
            )
            // SEC-7 fix round 2: a group thread with the friend, where a former partner seat (declined, then
            // blocked by this person) is no longer in it. The inbox keeps it, so the export does too.
            val ex = auth.signUpVerified("rules-ex@example.com", "export-password-1")
            val exId = UUID.fromString(ex.user.userId)
            val groupChat = UUID.randomUUID()
            sql("INSERT INTO conversations (id, kind, origin, created_by_user_id) VALUES (?, 'group', 'grid', ?)", groupChat, myId)
            sql(
                "INSERT INTO conversation_participants (conversation_id, user_id) VALUES (?, ?), (?, ?)",
                groupChat,
                myId,
                groupChat,
                friendId,
            )
            sql(
                "INSERT INTO conversation_participants (conversation_id, user_id, invitation_status, invited_at, left_at) " +
                    "VALUES (?, ?, 'declined', now(), now())",
                groupChat,
                exId,
            )
            sql(
                "INSERT INTO user_blocks (id, blocker_user_id, blocked_user_id, reason) VALUES (?, ?, ?, 'qa')",
                UUID.randomUUID(),
                myId,
                exId,
            )
            val insertMessage =
                "INSERT INTO messages (id, conversation_id, sender_user_id, body, moderation_status, deleted_at, expires_at) " +
                    "VALUES (?, ?, ?, ?, 'visible', CASE WHEN ? THEN now() END, CASE WHEN ? THEN now() - interval '1 hour' END)"
            sql(insertMessage, UUID.randomUUID(), friendChat, myId, "kept-message-text", false, false)
            sql(insertMessage, UUID.randomUUID(), friendChat, myId, "unsent-message-text", true, false)
            sql(insertMessage, UUID.randomUUID(), friendChat, myId, "disappeared-message-text", false, true)
            // MC-1 (M2): a photo unsent for everyone keeps no asset id in the export's sent messages.
            val unsentPhotoAsset = UUID.randomUUID()
            sql(
                "INSERT INTO media_assets (id, owner_user_id, media_type, storage_provider, storage_bucket, storage_object_key, " +
                    "content_type, byte_size, intended_album_kind, processing_status, moderation_status, deleted_at) " +
                    "VALUES (?, ?, 'image', 'local', 'pynapli-dev', ?, 'image/jpeg', 1024, 'message', 'ready', 'approved', now())",
                unsentPhotoAsset,
                myId,
                "media/$unsentPhotoAsset",
            )
            sql(
                "INSERT INTO messages (id, conversation_id, sender_user_id, body, moderation_status, deleted_at, media_asset_id) " +
                    "VALUES (?, ?, ?, '', 'visible', now(), ?)",
                UUID.randomUUID(),
                friendChat,
                myId,
                unsentPhotoAsset,
            )

            val document =
                Json
                    .parseToJsonElement(
                        JdbcAccountDataExportArchiver(
                            dataSource,
                            contactBlockTokens =
                                com.pynapli.server.contactblocks.ContactBlockTokens
                                    .localDevelopment(),
                            metInPersonAccountData =
                                com.pynapli.server.metinperson.MetInPersonAccountData
                                    .localDevelopment(),
                            incomingActivity = com.pynapli.server.testsupport.NoIncomingActivity,
                        ).buildArchive(myId).bytes.decodeToString(),
                    ).jsonObject

            val sent = (document["sentMessages"] as JsonArray).toString()
            assertEquals(3, (document["sentMessages"] as JsonArray).size, "the disappeared message is left out")
            assertFalse(sent.contains(unsentPhotoAsset.toString()), "an unsent photo keeps no asset id")
            assertTrue(sent.contains("kept-message-text"))
            assertFalse(sent.contains("unsent-message-text"), "an unsent message keeps no text")
            assertFalse(sent.contains("disappeared-message-text"), "a disappeared message is gone")
            assertFalse(sent.contains("body_fingerprint"))
            val matches = (document["matches"] as JsonArray).toString()
            assertTrue(matches.contains(friendId.toString()))
            assertFalse(matches.contains(blockerId.toString()), "no match with someone blocked either way")
            val conversations = (document["conversations"] as JsonArray).toString()
            assertTrue(conversations.contains(friendChat.toString()))
            assertFalse(conversations.contains(blockedChat.toString()), "no conversation with someone blocked either way")
            assertTrue(conversations.contains(groupChat.toString()), "a block with someone no longer in the thread doesn't hide it")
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
