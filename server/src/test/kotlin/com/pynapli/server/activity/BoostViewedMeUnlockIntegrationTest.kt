package com.pynapli.server.activity

import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.subscriptions.BoostPolicy
import com.pynapli.server.subscriptions.JdbcSubscriptionRepository
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.server.testsupport.PynapliTestDatabase
import kotlinx.coroutines.runBlocking
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Founder decision 2026-11-27: a Boost reveals the booster's whole Viewed Me, whatever their plan,
 * from the Boost's start until 24 hours after it ends. Before and after that window the plan's
 * reveal applies (Free: 1); other Activity tabs are never unlocked by it.
 */
class BoostViewedMeUnlockIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val realNow: Instant = Instant.now().truncatedTo(ChronoUnit.SECONDS)
    private val boostStart: Instant = realNow.minus(Duration.ofHours(3))
    private val boostEnd: Instant = boostStart.plus(BoostPolicy.DURATION)

    @BeforeTest
    fun resetDatabase() {
        PynapliTestDatabase.reset()
    }

    private fun activityServiceAt(at: Instant): ActivityService =
        ActivityService(
            repository = JdbcActivityRepository(dataSource, contactBlockTokens = ContactBlockTokens.localDevelopment()),
            subscriptionService =
                SubscriptionService(
                    repository = JdbcSubscriptionRepository(dataSource),
                    clock = Clock.fixed(at, ZoneOffset.UTC),
                ),
        )

    @Test
    fun aBoostRevealsTheWholeViewedMeUntilADayAfterItEnds() {
        runBlocking {
            val booster = unlockPerson("booster")
            repeat(3) { index -> unlockEvent(booster, unlockPerson("viewer$index"), "profile_view", realNow.minus(Duration.ofMinutes(30L + index))) }
            unlockBoost(booster, boostStart, boostEnd)

            val before = activityServiceAt(boostStart.minus(Duration.ofMinutes(5))).listActivity(booster, tabText = "views")
            assertEquals(1, before.items.size, "before the Boost: Free's reveal")
            assertTrue(before.gatedCount > 0)

            val during = activityServiceAt(boostStart.plus(Duration.ofMinutes(20))).listActivity(booster, tabText = "views")
            assertEquals(3, during.items.size, "during the Boost: everyone")
            assertEquals(0, during.gatedCount)
            assertNull(during.revealLimit)

            val dayAfter = activityServiceAt(boostEnd.plus(Duration.ofHours(23))).listActivity(booster, tabText = "views")
            assertEquals(3, dayAfter.items.size, "within 24 hours after it ends: everyone")

            val expired = activityServiceAt(boostEnd.plus(BoostPolicy.VIEWED_ME_UNLOCK_AFTER_END).plusSeconds(60)).listActivity(booster, tabText = "views")
            assertEquals(1, expired.items.size, "after the unlock: Free's reveal again")
            assertTrue(expired.gatedCount > 0)
        }
    }

    @Test
    fun theUnlockIsViewedMeOnlyAndKeepsItsPrivacyRules() {
        runBlocking {
            val booster = unlockPerson("booster")
            unlockEvent(booster, unlockPerson("viewer"), "profile_view", realNow.minus(Duration.ofMinutes(30)))
            unlockEvent(booster, unlockPerson("incognito", incognito = true), "profile_view", realNow.minus(Duration.ofMinutes(31)))
            repeat(3) { index -> unlockEvent(booster, unlockPerson("flirter$index"), "flirt", realNow.minus(Duration.ofMinutes(40L + index))) }
            unlockBoost(booster, boostStart, boostEnd)
            val during = activityServiceAt(boostStart.plus(Duration.ofMinutes(20)))

            val views = during.listActivity(booster, tabText = "views")
            assertEquals(1, views.items.size, "an incognito viewer stays out of Viewed Me")

            val flirts = during.listActivity(booster, tabText = "flirts")
            assertEquals(1, flirts.items.size, "Sparks and likes keep the plan's reveal")
            assertTrue(flirts.gatedCount > 0)
        }
    }

    @Test
    fun aCanceledDuplicateBoostUnlocksNothing() {
        runBlocking {
            val booster = unlockPerson("booster")
            repeat(2) { index -> unlockEvent(booster, unlockPerson("viewer$index"), "profile_view", realNow.minus(Duration.ofMinutes(30L + index))) }
            unlockBoost(booster, boostStart, boostEnd, status = "canceled")

            val response = activityServiceAt(boostStart.plus(Duration.ofMinutes(20))).listActivity(booster, tabText = "views")

            assertEquals(1, response.items.size)
        }
    }

    @Test
    fun aQuarantinedOrTerminatedBoosterGetsNoUnlock() {
        runBlocking {
            for (tier in listOf("quarantine", "terminate")) {
                val booster = unlockPerson("booster-$tier")
                repeat(2) { index -> unlockEvent(booster, unlockPerson("viewer-$tier-$index"), "profile_view", realNow.minus(Duration.ofMinutes(30L + index))) }
                unlockBoost(booster, boostStart, boostEnd)
                unlockExec(
                    "INSERT INTO account_risk_states (user_id, score, tier, last_event_at, updated_at) VALUES (?, 75, ?, now(), now())",
                    booster,
                    tier,
                )

                val response = activityServiceAt(boostStart.plus(Duration.ofMinutes(20))).listActivity(booster, tabText = "views")

                assertEquals(1, response.items.size, "$tier: the plan's reveal, no Boost unlock")
            }
        }
    }

    @Test
    fun someoneElsesBoostUnlocksNothingForYou() {
        runBlocking {
            val viewer = unlockPerson("viewer")
            repeat(2) { index -> unlockEvent(viewer, unlockPerson("visitor$index"), "profile_view", realNow.minus(Duration.ofMinutes(30L + index))) }
            // The booster even viewed this person: their Boost still unlocks only their own list.
            val booster = unlockPerson("booster")
            unlockEvent(viewer, booster, "profile_view", realNow.minus(Duration.ofMinutes(20)))
            unlockBoost(booster, boostStart, boostEnd)

            val response = activityServiceAt(boostStart.plus(Duration.ofMinutes(20))).listActivity(viewer, tabText = "views")

            assertEquals(1, response.items.size)
            assertTrue(response.gatedCount > 0)
        }
    }

    private fun unlockPerson(
        name: String,
        incognito: Boolean = false,
    ): UUID {
        val id = UUID.randomUUID()
        unlockExec("INSERT INTO users (id, status) VALUES (?, 'active')", id)
        unlockExec("INSERT INTO discovery_settings (user_id, incognito, show_in_viewed_lists) VALUES (?, ?, true)", id, incognito)
        unlockExec(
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

    private fun unlockBoost(
        userId: UUID,
        startsAt: Instant,
        endsAt: Instant,
        status: String = "expired",
    ) = unlockExec(
        "INSERT INTO boost_activations (id, user_id, boost_type, source, starts_at, ends_at, status) VALUES (?, ?, 'boost', 'dev', ?, ?, ?)",
        UUID.randomUUID(),
        userId,
        Timestamp.from(startsAt),
        Timestamp.from(endsAt),
        status,
    )

    private fun unlockEvent(
        recipient: UUID,
        actor: UUID,
        type: String,
        at: Instant,
    ) = unlockExec(
        """
        INSERT INTO activity_events (
            id, recipient_user_id, actor_user_id, event_type, target_user_id, aggregate_count,
            first_occurred_at, last_counted_at, occurred_at, updated_at
        )
        VALUES (?, ?, ?, ?, ?, 1, ?, ?, ?, ?)
        """.trimIndent(),
        UUID.randomUUID(),
        recipient,
        actor,
        type,
        recipient,
        Timestamp.from(at),
        Timestamp.from(at),
        Timestamp.from(at),
        Timestamp.from(at),
    )

    private fun unlockExec(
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
