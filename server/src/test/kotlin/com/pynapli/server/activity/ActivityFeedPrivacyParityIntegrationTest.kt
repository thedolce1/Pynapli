package com.pynapli.server.activity

import com.pynapli.server.activity.ActivityRequestFixtures.seedAlbumRequest
import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.contactblocks.JdbcContactBlockVisibility
import com.pynapli.server.safety.JdbcBlockRepository
import com.pynapli.server.safety.RiskPolicyService
import com.pynapli.server.subscriptions.JdbcSubscriptionRepository
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.ActivityEventDto
import kotlinx.coroutines.runBlocking
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * AC-7 (plan AC-10, A26): the feed's privacy filters live in SQL alone. Every service here is built with no risk,
 * block or contact-hide service, so what each test sees is what JdbcActivityFeedSql (and the summary SQL) leave
 * out on their own: risk-suppressed actors, blocks either way, contact hides (active and tombstoned) on every tab;
 * a couple card that never names a blocked or hiding partner; and lossless paging past all of them. Only
 * connectionCheckoutsDoNotGrowWithRows wires those services, to prove the feed no longer calls them per row.
 */
class ActivityFeedPrivacyParityIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val tokens = ContactBlockTokens.localDevelopment()
    private val now: Instant = Instant.now().truncatedTo(ChronoUnit.SECONDS)

    @BeforeTest
    fun resetDatabase() {
        PynapliTestDatabase.reset()
    }

    // No plan service: every row is revealed.
    private val activity: ActivityService
        get() = ActivityService(repository = JdbcActivityRepository(dataSource, contactBlockTokens = tokens))

    // No subscription row: Free (Likes You reveal 1).
    private val capped: ActivityService
        get() =
            ActivityService(
                repository = JdbcActivityRepository(dataSource, contactBlockTokens = tokens),
                subscriptionService = SubscriptionService(JdbcSubscriptionRepository(dataSource)),
            )

    @Test
    fun riskSuppressedActorsAreAbsentOnEveryTab() =
        runBlocking<Unit> {
            val recipient = person("recipient")
            val byTier = listOf("quarantine", "terminate", "watch", "friction").associateWith { person(it) }
            byTier.entries.forEachIndexed { index, (tier, actor) ->
                event(recipient, actor, "flirt", minutesAgo = 10L + index)
                event(recipient, actor, "profile_view", minutesAgo = 20L + index)
                event(recipient, actor, "album_request", minutesAgo = 30L + index)
                dataSource.seedAlbumRequest(owner = recipient, requester = actor, status = "pending")
                risk(actor, tier)
            }
            val suppressed = setOf(byTier.getValue("quarantine"), byTier.getValue("terminate")).map { it.toString() }
            val shown = setOf(byTier.getValue("watch"), byTier.getValue("friction")).map { it.toString() }

            for (tab in listOf("all", "flirts", "views", "requests")) {
                val actors = actorsOn(activity, recipient, tab)
                assertTrue(actors.none { it in suppressed }, "$tab never lists a quarantined or terminated actor: $actors")
                assertTrue(actors.containsAll(shown), "$tab still lists watch and friction actors: $actors")
            }
        }

    @Test
    fun blocksEitherWayAreAbsentOnEveryTab() =
        runBlocking<Unit> {
            val blockedRecipient = person("blocked-recipient")
            val control = person("control-recipient")
            val blockedByRecipient = person("a")
            val blocksRecipient = person("b")
            val visible = person("c")
            for (recipient in listOf(blockedRecipient, control)) {
                listOf(blockedByRecipient, blocksRecipient).forEachIndexed { index, actor ->
                    event(recipient, actor, "flirt", minutesAgo = 10L + index)
                    event(recipient, actor, "profile_view", minutesAgo = 20L + index)
                    event(recipient, actor, "swipe_like", minutesAgo = 30L + index)
                    event(recipient, actor, "album_request", minutesAgo = 40L + index)
                    dataSource.seedAlbumRequest(owner = recipient, requester = actor, status = "pending")
                }
            }
            event(blockedRecipient, visible, "flirt", minutesAgo = 5)
            block(blocker = blockedRecipient, blocked = blockedByRecipient)
            block(blocker = blocksRecipient, blocked = blockedRecipient)
            val hidden = setOf(blockedByRecipient, blocksRecipient).map { it.toString() }

            for (tab in listOf("all", "flirts", "views", "requests")) {
                val actors = actorsOn(activity, blockedRecipient, tab)
                assertTrue(actors.none { it in hidden }, "$tab never lists a block either way: $actors")
            }
            assertEquals(listOf(visible.toString()), actorsOn(activity, blockedRecipient, "flirts"), "positive control")
            assertEquals(hidden.toSet(), actorsOn(activity, control, "flirts").toSet(), "unblocked, both list")
            assertEquals(hidden.toSet(), actorsOn(activity, control, "requests").toSet(), "unblocked, both album requests list")

            val blockedSummary = activity.getActivitySummary(blockedRecipient)
            val controlSummary = activity.getActivitySummary(control)
            assertEquals(Triple(2, 2, 2), Triple(controlSummary.flirtCount, controlSummary.likeCount, controlSummary.profileViewCount))
            assertEquals(Triple(1, 0, 0), Triple(blockedSummary.flirtCount, blockedSummary.likeCount, blockedSummary.profileViewCount))
        }

    @Test
    fun contactHideActiveAndTombstone() =
        runBlocking<Unit> {
            val recipient = person("recipient")
            val hiding = person("hiding")
            val released = person("released")
            val asking = person("asking")
            event(recipient, hiding, "flirt", minutesAgo = 5)
            event(recipient, hiding, "album_request", minutesAgo = 6)
            dataSource.seedAlbumRequest(owner = recipient, requester = hiding, status = "pending")
            event(recipient, asking, "album_request", minutesAgo = 7)
            dataSource.seedAlbumRequest(owner = recipient, requester = asking, status = "pending")
            contactBlock(blocker = hiding, viewer = recipient)
            // Released an hour ago: the flirt before the release never shows, the view after it does.
            event(recipient, released, "flirt", minutesAgo = 120)
            val newView = event(recipient, released, "profile_view", minutesAgo = 10)
            contactBlock(blocker = released, viewer = recipient, releasedHoursAgo = 1)

            val all = activity.listActivity(recipient, limit = 100, tabText = "all").items
            assertTrue(all.none { it.actorUserId == hiding.toString() }, "an active hide removes the actor")
            assertEquals(listOf(newView.toString()), all.filter { it.actorUserId == released.toString() }.map { it.eventId })
            assertTrue(actorsOn(activity, recipient, "flirts").isEmpty(), "neither flirt lists")
            assertEquals(listOf(released.toString()), actorsOn(activity, recipient, "views"))
            assertEquals(listOf(asking.toString()), actorsOn(activity, recipient, "requests"), "a hide removes the album request too")
        }

    @Test
    fun coupleCardNeverNamesABlockedOrHidingPartner() =
        runBlocking<Unit> {
            val baseline = coupleLikes()
            val card = activity.listActivity(baseline.recipient, limit = 100, tabText = "flirts").items.single()
            assertEquals(baseline.maya.toString(), card.actorUserId)
            assertEquals(baseline.alex.toString(), card.pairUserId)
            assertEquals("Alex", card.pairDisplayName)

            val recipientBlocksAlex = coupleLikes()
            block(blocker = recipientBlocksAlex.recipient, blocked = recipientBlocksAlex.alex)
            assertMayaStandsAlone(recipientBlocksAlex, flirts(activity, recipientBlocksAlex.recipient))

            val alexBlocksRecipient = coupleLikes()
            block(blocker = alexBlocksRecipient.alex, blocked = alexBlocksRecipient.recipient)
            assertMayaStandsAlone(alexBlocksRecipient, flirts(activity, alexBlocksRecipient.recipient))

            val alexHides = coupleLikes()
            contactBlock(blocker = alexHides.alex, viewer = alexHides.recipient)
            assertMayaStandsAlone(alexHides, flirts(activity, alexHides.recipient))

            // Capped (Free): the window still counts Alex's like (the recipient's own block keeps its slot), so the
            // couple is one revealed row; the page shows Maya alone and nothing waits behind the gate.
            val cappedBlocksAlex = coupleLikes()
            block(blocker = cappedBlocksAlex.recipient, blocked = cappedBlocksAlex.alex)
            val cappedPage = capped.listActivity(cappedBlocksAlex.recipient, limit = 100, tabText = "flirts")
            assertMayaStandsAlone(cappedBlocksAlex, cappedPage.items)
            assertFalse(cappedPage.hasGated)
        }

    @Test
    fun pagingIsLossless() =
        runBlocking<Unit> {
            val recipient = person("recipient")
            val maya = person("Maya")
            val alex = person("Alex")
            val session = UUID.randomUUID()
            val blocked = person("blocked")
            val quarantined = person("quarantined")
            val hiding = person("hiding")
            // Nine Flirts rows interleaved by time; the couple's two likes are not adjacent.
            event(recipient, person("p1"), "flirt", minutesAgo = 1)
            event(recipient, blocked, "swipe_like", minutesAgo = 2)
            event(recipient, maya, "swipe_like", minutesAgo = 3, metadata = pairMetadata(alex, session))
            event(recipient, quarantined, "flirt", minutesAgo = 4)
            event(recipient, person("p2"), "flirt", minutesAgo = 5)
            event(recipient, alex, "swipe_like", minutesAgo = 6, metadata = pairMetadata(maya, session))
            event(recipient, hiding, "flirt", minutesAgo = 7)
            event(recipient, person("p3"), "swipe_like", minutesAgo = 8)
            event(recipient, person("p4"), "flirt", minutesAgo = 9)
            block(blocker = recipient, blocked = blocked)
            risk(quarantined, "quarantine")
            contactBlock(blocker = hiding, viewer = recipient)

            val whole = activity.listActivity(recipient, limit = 100, tabText = "flirts")
            assertNull(whole.nextCursor)
            assertEquals(5, whole.items.size, "p1, the couple card, p2, p3, p4: ${whole.items.map { it.actorUserId }}")

            val paged = mutableListOf<String>()
            var cursor: String? = null
            var pages = 0
            do {
                val page = activity.listActivity(recipient, limit = 2, tabText = "flirts", cursorText = cursor)
                paged += page.items.map { it.eventId }
                cursor = page.nextCursor
                pages += 1
            } while (cursor != null && pages < 20)

            assertNull(cursor, "paging ends")
            assertEquals(whole.items.map { it.eventId }, paged, "no duplicates and no gaps")
        }

    @Test
    fun connectionCheckoutsDoNotGrowWithRows() =
        runBlocking<Unit> {
            // AC-7 (A26): everything that once ran per row or per page is wired, on a pool that counts checkouts;
            // a page of 60 rows and its summary take exactly as many connections as a page of 5.
            val counting = CountingDataSource(dataSource)
            val service =
                ActivityService(
                    repository = JdbcActivityRepository(counting, contactBlockTokens = tokens),
                    blockRepository = JdbcBlockRepository(counting),
                    contactBlockVisibility = JdbcContactBlockVisibility(counting, tokens),
                    riskPolicyService =
                        RiskPolicyService { _ ->
                            counting.connection.close()
                            null
                        },
                )
            val few = person("few")
            val many = person("many")
            (1..5).forEach { index -> event(few, person("f$index"), "flirt", minutesAgo = index.toLong()) }
            (1..60).forEach { index -> event(many, person("m$index"), "flirt", minutesAgo = index.toLong()) }

            val checkouts =
                listOf(few, many).map { recipient ->
                    counting.checkouts.set(0)
                    val page = service.listActivity(recipient, limit = 100, tabText = "flirts")
                    service.getActivitySummary(recipient)
                    assertTrue(page.items.isNotEmpty(), "positive control: the page lists its flirts")
                    counting.checkouts.get()
                }

            assertEquals(checkouts[0], checkouts[1], "checkouts for 5 rows vs 60 rows")
        }

    @Test
    fun revealWindowIsNeverServerPrepared() =
        runBlocking<Unit> {
            // AC-7 (A27): the window statement is planned with its bound values on every run (prepareThreshold 0).
            // pgjdbc server-prepares a statement after 5 runs on one connection (then Postgres may switch to a
            // generic plan, ~10 ms vs 0.3 ms at 5k rows). On a single connection, after 9 capped reads, the feed
            // statement is in pg_prepared_statements (positive control) and the window statement is not.
            val single = SingleConnectionDataSource(dataSource.connection)
            single.use {
                val service =
                    ActivityService(
                        repository = JdbcActivityRepository(single, contactBlockTokens = tokens),
                        subscriptionService = SubscriptionService(JdbcSubscriptionRepository(dataSource)),
                    )
                val recipient = person("recipient")
                event(recipient, person("newest"), "flirt", minutesAgo = 1)
                event(recipient, person("older"), "flirt", minutesAgo = 2)
                repeat(9) { service.listActivity(recipient, limit = 100, tabText = "flirts") }

                val prepared = single.preparedStatements().filter { it.contains("recipient_location") }
                assertTrue(prepared.any { it.contains("user_hidden_profiles") }, "the feed statement is server-prepared")
                assertTrue(prepared.none { it.contains("interval '30 days'") }, "the window statement never is")
            }
        }

    @Test
    fun revealWindowIsStableAcrossRepeatedReads() =
        runBlocking<Unit> {
            // AC-7 (A27): behaviour across pgjdbc's switch to a server-prepared statement after 5 runs: every read agrees.
            val recipient = person("recipient")
            val newest = person("newest")
            event(recipient, newest, "flirt", minutesAgo = 1)
            event(recipient, person("older"), "flirt", minutesAgo = 2)
            event(recipient, person("oldest"), "swipe_like", minutesAgo = 3)

            val first = capped.listActivity(recipient, limit = 100, tabText = "flirts")
            val firstSummary = capped.getActivitySummary(recipient)
            assertEquals(listOf(newest.toString()), first.items.map { it.actorUserId }, "Free reveals the newest liker")
            assertTrue(first.hasGated, "the rest wait behind the gate")

            repeat(8) { run ->
                val page = capped.listActivity(recipient, limit = 100, tabText = "flirts")
                assertEquals(first.items.map { it.eventId }, page.items.map { it.eventId }, "read ${run + 2}")
                assertEquals(first.hasGated, page.hasGated, "read ${run + 2}")
                assertEquals(firstSummary, capped.getActivitySummary(recipient), "summary ${run + 2}")
            }
        }

    /** Hands out one real connection (close is a no-op) so pg_prepared_statements shows that session's statements. */
    private class SingleConnectionDataSource(
        private val connection: Connection,
    ) : DataSource by PynapliTestDatabase.dataSource,
        AutoCloseable {
        private val shared: Connection =
            Proxy.newProxyInstance(Connection::class.java.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
                if (method.name == "close") {
                    null
                } else {
                    try {
                        method.invoke(connection, *(args ?: emptyArray()))
                    } catch (error: InvocationTargetException) {
                        throw error.targetException
                    }
                }
            } as Connection

        override fun getConnection(): Connection = shared

        fun preparedStatements(): List<String> =
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT statement FROM pg_prepared_statements").use { rows ->
                    buildList { while (rows.next()) add(rows.getString(1)) }
                }
            }

        override fun close() = connection.close()
    }

    /** Counts every pooled connection checkout. */
    private class CountingDataSource(
        private val delegate: DataSource,
    ) : DataSource by delegate {
        val checkouts = AtomicInteger()

        override fun getConnection(): Connection = delegate.connection.also { checkouts.incrementAndGet() }
    }

    private data class Couple(
        val recipient: UUID,
        val maya: UUID,
        val alex: UUID,
    )

    /** Maya and Alex like a fresh recipient in one Psync session; Maya's like is the newer (the card's lead). */
    private fun coupleLikes(): Couple {
        val recipient = person("recipient")
        val maya = person("Maya")
        val alex = person("Alex")
        val session = UUID.randomUUID()
        event(recipient, maya, "swipe_like", minutesAgo = 1, metadata = pairMetadata(alex, session))
        event(recipient, alex, "swipe_like", minutesAgo = 2, metadata = pairMetadata(maya, session))
        return Couple(recipient, maya, alex)
    }

    private fun pairMetadata(
        partner: UUID,
        session: UUID,
    ): String = """{"pairUserId":"$partner","pairSessionId":"$session"}"""

    private fun assertMayaStandsAlone(
        couple: Couple,
        items: List<ActivityEventDto>,
    ) {
        val row = items.single()
        assertEquals(couple.maya.toString(), row.actorUserId)
        assertNull(row.pairUserId, "the card never names Alex")
        assertNull(row.pairDisplayName, "the card never names Alex")
    }

    private suspend fun flirts(
        service: ActivityService,
        recipient: UUID,
    ): List<ActivityEventDto> = service.listActivity(recipient, limit = 100, tabText = "flirts").items

    private suspend fun actorsOn(
        service: ActivityService,
        recipient: UUID,
        tab: String,
    ): List<String> = service.listActivity(recipient, limit = 100, tabText = tab).items.map { it.actorUserId }

    private fun risk(
        user: UUID,
        tier: String,
    ) {
        val score =
            when (tier) {
                "terminate" -> 100
                "quarantine" -> 90
                "friction" -> 50
                else -> 30
            }
        exec(
            "INSERT INTO account_risk_states (user_id, score, tier, last_event_at, updated_at) VALUES (?, ?, ?, now(), now())",
            user,
            score,
            tier,
        )
    }

    private fun person(name: String): UUID {
        val id = UUID.randomUUID()
        exec("INSERT INTO users (id, status) VALUES (?, 'active')", id)
        exec("INSERT INTO discovery_settings (user_id, incognito, show_in_viewed_lists) VALUES (?, false, true)", id)
        exec(
            """
            INSERT INTO profiles (user_id, display_name, moderation_status, visibility_status, profile_completeness_score)
            VALUES (?, ?, 'approved', 'visible', 80)
            ON CONFLICT (user_id) DO UPDATE SET display_name = EXCLUDED.display_name, visibility_status = 'visible'
            """.trimIndent(),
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
        metadata: String = "{}",
    ): UUID {
        val id = UUID.randomUUID()
        val at = Timestamp.from(now.minus(Duration.ofMinutes(minutesAgo)))
        exec(
            """
            INSERT INTO activity_events (
                id, recipient_user_id, actor_user_id, event_type, target_user_id, aggregate_count,
                first_occurred_at, last_counted_at, occurred_at, updated_at, metadata
            )
            VALUES (?, ?, ?, ?, ?, 1, ?, ?, ?, ?, ?::jsonb)
            """.trimIndent(),
            id,
            recipient,
            actor,
            type,
            recipient,
            at,
            at,
            at,
            at,
            metadata,
        )
        return id
    }

    private fun block(
        blocker: UUID,
        blocked: UUID,
    ) = exec(
        "INSERT INTO user_blocks (id, blocker_user_id, blocked_user_id, created_at) VALUES (?, ?, ?, now())",
        UUID.randomUUID(),
        blocker,
        blocked,
    )

    /** [blocker] hides from [viewer] ("hide from people you know"); a tombstone released [releasedHoursAgo] hours ago when set. */
    private fun contactBlock(
        blocker: UUID,
        viewer: UUID,
        releasedHoursAgo: Int? = null,
    ) {
        val released = if (releasedHoursAgo == null) "NULL" else "now() - interval '$releasedHoursAgo hours'"
        exec(
            "INSERT INTO contact_blocks (id, blocker_user_id, email_token, target_token, released_at) VALUES (?, ?, ?, ?, $released)",
            UUID.randomUUID(),
            blocker,
            "email-token-${UUID.randomUUID()}",
            tokens.targetToken(viewer),
        )
    }

    private fun exec(
        sql: String,
        vararg params: Any?,
    ) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                statement.executeUpdate()
            }
        }
    }
}
