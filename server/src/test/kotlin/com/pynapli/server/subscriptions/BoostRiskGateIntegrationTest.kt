package com.pynapli.server.subscriptions

import com.pynapli.server.safety.JdbcRiskRepository
import com.pynapli.server.safety.RiskPolicyService
import com.pynapli.server.safety.RiskService
import com.pynapli.server.testsupport.PynapliTestDatabase
import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * A quarantined or terminated account can't start a Boost (the social-action rule flirts, likes and
 * messages follow) and keeps the Boost it tried to spend; friction is not restricted for Boost.
 */
class BoostRiskGateIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val now: Instant = Instant.now().truncatedTo(ChronoUnit.SECONDS)

    private val service: SubscriptionService
        get() =
            SubscriptionService(
                repository = JdbcSubscriptionRepository(dataSource),
                clock = Clock.fixed(now, ZoneOffset.UTC),
                riskPolicyService = RiskPolicyService(RiskService(JdbcRiskRepository(dataSource))),
            )

    @BeforeTest
    fun resetDatabase() {
        PynapliTestDatabase.reset()
    }

    @Test
    fun quarantinedAndTerminatedAccountsCantStartABoostAndKeepTheirBoost() {
        runBlocking {
            for (tier in listOf("quarantine", "terminate")) {
                val user = gateUserWithBoosts(quantity = 1)
                gateRiskTier(user, tier)

                val refused = assertFailsWith<SubscriptionException> { service.activateBoost(user) }

                assertEquals("RISK_RESTRICTED", refused.code, tier)
                assertEquals(1, gateBoostsLeft(user), "$tier: nothing spent")
                assertEquals(0, gateBoostRows(user), "$tier: no Boost started")
            }
        }
    }

    @Test
    fun frictionAndCleanAccountsStillBoost() {
        runBlocking {
            val friction = gateUserWithBoosts(quantity = 1)
            gateRiskTier(friction, "friction")
            val clean = gateUserWithBoosts(quantity = 1)

            service.activateBoost(friction)
            service.activateBoost(clean)

            assertEquals(0, gateBoostsLeft(friction))
            assertEquals(1, gateBoostRows(friction))
            assertEquals(0, gateBoostsLeft(clean))
        }
    }

    private fun gateUserWithBoosts(quantity: Int): UUID {
        val userId = UUID.randomUUID()
        gateExec("INSERT INTO users (id, status) VALUES (?, 'active')", userId)
        gateExec(
            "INSERT INTO premium_inventory (id, user_id, inventory_type, quantity, source) VALUES (?, ?, 'boost', ?, 'dev')",
            UUID.randomUUID(),
            userId,
            quantity,
        )
        return userId
    }

    private fun gateRiskTier(
        userId: UUID,
        tier: String,
    ) = gateExec(
        "INSERT INTO account_risk_states (user_id, score, tier, last_event_at, updated_at) VALUES (?, 75, ?, now(), now())",
        userId,
        tier,
    )

    private fun gateBoostsLeft(userId: UUID): Int =
        gateCount("SELECT COALESCE(sum(quantity), 0)::integer FROM premium_inventory WHERE user_id = ? AND inventory_type = 'boost'", userId)

    private fun gateBoostRows(userId: UUID): Int = gateCount("SELECT COUNT(*)::integer FROM boost_activations WHERE user_id = ?", userId)

    private fun gateCount(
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

    private fun gateExec(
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
