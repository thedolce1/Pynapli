package com.pynapli.server.testsupport

import com.pynapli.server.admin.AdminMfaAttemptStore
import com.pynapli.server.admin.AdminMfaGuard
import com.pynapli.server.config.ServerConfig
import java.time.Instant

/** An in-process [AdminMfaAttemptStore] for route tests; [failing] makes every call throw (Redis down). */
internal class InMemoryAdminMfaAttemptStore(
    var failing: Boolean = false,
) : AdminMfaAttemptStore {
    val failures = mutableMapOf<String, Long>()
    val lastSteps = mutableMapOf<String, Long>()

    override suspend fun failureCount(actorId: String): Long {
        failIfDown()
        return failures[actorId] ?: 0L
    }

    override suspend fun recordFailure(
        actorId: String,
        windowSeconds: Long,
    ): Long {
        failIfDown()
        val count = (failures[actorId] ?: 0L) + 1
        failures[actorId] = count
        return count
    }

    override suspend fun claimStep(
        actorId: String,
        step: Long,
        ttlSeconds: Long,
    ): Boolean {
        failIfDown()
        val last = lastSteps[actorId]
        if (last != null && last >= step) return false
        lastSteps[actorId] = step
        return true
    }

    private fun failIfDown() {
        if (failing) error("attempt store unavailable")
    }
}

/** An [AdminMfaGuard] over a fresh in-memory store, for tests that mount admin routes. */
internal fun testAdminMfaGuard(
    config: ServerConfig,
    store: AdminMfaAttemptStore = InMemoryAdminMfaAttemptStore(),
    nowSeconds: () -> Long = { Instant.now().epochSecond },
): AdminMfaGuard = AdminMfaGuard(config, store, nowSeconds)
