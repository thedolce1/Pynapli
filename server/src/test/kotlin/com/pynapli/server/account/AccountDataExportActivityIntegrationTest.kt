package com.pynapli.server.account

import com.pynapli.server.activity.ActivityFeedExport
import com.pynapli.server.activity.ActivityService
import com.pynapli.server.activity.JdbcActivityRepository
import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.metinperson.MetInPersonAccountData
import com.pynapli.server.safety.JdbcBlockRepository
import com.pynapli.server.subscriptions.JdbcSubscriptionRepository
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.server.testsupport.PynapliTestDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * SEC-7 (#15): the data export lists incoming activity only as the app shows it. On Free, the one revealed
 * liker is named; locked likers, a viewer who blocked the member, an incognito viewer and someone the member
 * blocked are not in it at all, and the export says only that more is locked.
 */
class AccountDataExportActivityIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val now: Instant = Instant.now()

    @BeforeTest
    fun resetDatabase() {
        PynapliTestDatabase.reset()
    }

    @Test
    fun theExportNamesOnlyWhatTheFeedShows() =
        runBlocking<Unit> {
            val member = person("member")
            val revealed = person("revealed-liker")
            val locked = listOf(person("locked-1"), person("locked-2"))
            val blockerViewer = person("blocker-viewer")
            val incognitoViewer = person("incognito-viewer", incognito = true)
            val blockedByMember = person("blocked-by-member")
            event(member, revealed, "swipe_like", minutesAgo = 1)
            event(member, locked[0], "swipe_like", minutesAgo = 2)
            event(member, locked[1], "pineapple_like", minutesAgo = 3)
            event(member, blockedByMember, "swipe_like", minutesAgo = 4)
            event(member, blockerViewer, "profile_view", minutesAgo = 0)
            event(member, incognitoViewer, "profile_view", minutesAgo = 0)
            val block = "INSERT INTO user_blocks (id, blocker_user_id, blocked_user_id) VALUES (?, ?, ?)"
            exec(block, UUID.randomUUID(), blockerViewer, member)
            exec(block, UUID.randomUUID(), member, blockedByMember)

            val activity =
                ActivityService(
                    repository = JdbcActivityRepository(dataSource, contactBlockTokens = ContactBlockTokens.localDevelopment()),
                    blockRepository = JdbcBlockRepository(dataSource),
                    subscriptionService = SubscriptionService(repository = JdbcSubscriptionRepository(dataSource)),
                )
            val archive =
                JdbcAccountDataExportArchiver(
                    dataSource,
                    contactBlockTokens = ContactBlockTokens.localDevelopment(),
                    metInPersonAccountData = MetInPersonAccountData.localDevelopment(),
                    incomingActivity = ActivityFeedExport(activity),
                ).buildArchive(member)
            val document = Json.parseToJsonElement(archive.bytes.decodeToString()).jsonObject
            val rows = document["activity"] as JsonArray
            val actors = rows.map { it.jsonObject["actor_user_id"]?.jsonPrimitive?.content }.toSet()

            assertTrue(revealed.toString() in actors, "the revealed liker is named, as in the app")
            (locked + blockerViewer + incognitoViewer + blockedByMember).forEach { hidden ->
                assertFalse(hidden.toString() in actors, "no identity the app would not show")
            }
            assertFalse(archive.bytes.decodeToString().contains(locked[0].toString()), "a locked liker appears nowhere")
            assertEquals("true", document["activityLockedOnYourPlan"]?.jsonPrimitive?.content)
            rows.forEach { row ->
                assertFalse("actor_photo_url" in row.jsonObject.keys || "metadata" in row.jsonObject.keys, "fields are listed one by one")
            }
        }

    private fun person(
        name: String,
        incognito: Boolean = false,
    ): UUID {
        val id = UUID.randomUUID()
        exec("INSERT INTO users (id, status) VALUES (?, 'active')", id)
        exec("INSERT INTO discovery_settings (user_id, incognito, show_in_viewed_lists) VALUES (?, ?, true)", id, incognito)
        exec(
            "INSERT INTO profiles (user_id, display_name, moderation_status, visibility_status, profile_completeness_score) " +
                "VALUES (?, ?, 'approved', 'visible', 80)",
            id,
            name,
        )
        return id
    }

    private fun event(
        recipient: UUID,
        actor: UUID,
        type: String,
        minutesAgo: Long,
    ) {
        val at = Timestamp.from(now.minus(Duration.ofMinutes(minutesAgo)).minusSeconds(5))
        exec(
            "INSERT INTO activity_events (id, recipient_user_id, actor_user_id, event_type, target_user_id, aggregate_count, " +
                "first_occurred_at, last_counted_at, occurred_at, updated_at) VALUES (?, ?, ?, ?, ?, 1, ?, ?, ?, ?)",
            UUID.randomUUID(),
            recipient,
            actor,
            type,
            recipient,
            at,
            at,
            at,
            at,
        )
    }

    private fun exec(
        sql: String,
        vararg args: Any?,
    ) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                args.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                statement.executeUpdate()
            }
        }
    }
}
