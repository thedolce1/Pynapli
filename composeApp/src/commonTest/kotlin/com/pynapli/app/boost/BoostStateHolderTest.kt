package com.pynapli.app.boost

import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.BoostActivationDto
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

class BoostStateHolderTest {
    @Test
    fun loadShowsTheServerBalanceAndRunningBoost() =
        runTest {
            val repository = FakeBoostRepository(status = BoostStatus(available = 2, activeEndsAt = null))
            val holder = BoostStateHolder(repository)

            holder.load()

            assertTrue(holder.state.value.loaded)
            assertEquals(2, holder.state.value.available)
            assertNull(holder.state.value.activeEndsAt)
        }

    @Test
    fun usingABoostStartsTheCountdownFromTheServerWindowAndRefreshesTheBalance() =
        runTest {
            val repository = FakeBoostRepository(status = BoostStatus(available = 1, activeEndsAt = null))
            val holder = BoostStateHolder(repository)
            holder.load()
            repository.status = BoostStatus(available = 0, activeEndsAt = "2026-11-27T21:00:00Z")

            holder.useBoost()

            assertEquals(1, repository.activations)
            assertEquals("2026-11-27T21:00:00Z", holder.state.value.activeEndsAt)
            assertEquals(0, holder.state.value.available)
            assertEquals("Boost on: you're shown first to people nearby for the next 60 minutes.", holder.state.value.message)
            assertFalse(holder.state.value.isActivating)
        }

    @Test
    fun noBoostToSpendOffersTheStoreInsteadOfAnError() =
        runTest {
            val repository =
                FakeBoostRepository(
                    status = BoostStatus(available = 1, activeEndsAt = null),
                    activation = AppResult.Failure(AppError(code = "BOOST_INVENTORY_REQUIRED", message = "You do not have a Boost available.")),
                )
            val holder = BoostStateHolder(repository)
            holder.load()
            holder.openSheet()

            holder.useBoost()

            assertTrue(holder.state.value.needsBoost)
            assertEquals(0, holder.state.value.available)
            assertEquals("You don't have a Boost to use. Get one in the store.", holder.state.value.errorMessage)
        }

    @Test
    fun anotherServerRefusalShowsTheServerMessage() =
        runTest {
            val repository =
                FakeBoostRepository(
                    status = BoostStatus(available = 1, activeEndsAt = null),
                    activation = AppResult.Failure(AppError(code = "RATE_LIMITED", message = "Too many requests. Try again shortly.")),
                )
            val holder = BoostStateHolder(repository)
            holder.load()

            holder.useBoost()

            assertFalse(holder.state.value.needsBoost)
            assertEquals("Too many requests. Try again shortly.", holder.state.value.errorMessage)
        }

    @Test
    fun anAlreadyRunningBoostIsNotSpentTwice() =
        runTest {
            val repository =
                FakeBoostRepository(
                    status = BoostStatus(available = 1, activeEndsAt = "2026-11-27T21:00:00Z"),
                    activation = AppResult.Success(boostActivationForTest(alreadyActive = true)),
                )
            val holder = BoostStateHolder(repository)

            holder.useBoost()

            assertEquals("Your Boost is already on.", holder.state.value.message)
        }

    @Test
    fun signOutForgetsTheAccountsBoost() =
        runTest {
            val holder = BoostStateHolder(FakeBoostRepository(status = BoostStatus(available = 3, activeEndsAt = "2026-11-27T21:00:00Z")))
            holder.load()

            holder.clear()

            assertFalse(holder.state.value.loaded)
            assertEquals(0, holder.state.value.available)
            assertNull(holder.state.value.activeEndsAt)
        }

    @OptIn(ExperimentalTime::class)
    @Test
    fun theCountdownReadsMinutesAndSecondsAndStopsAtTheEnd() {
        val now = Instant.parse("2026-11-27T20:36:46Z")
        assertEquals(1_394L, boostSecondsLeft("2026-11-27T21:00:00Z", now))
        assertEquals("23:14", boostCountdownLabel(1_394L))
        assertEquals("60:00", boostCountdownLabel(3_600L))
        assertEquals("0:05", boostCountdownLabel(5L))
        assertNull(boostSecondsLeft("2026-11-27T20:36:46Z", now))
        assertNull(boostSecondsLeft("not a time", now))
        assertNull(boostSecondsLeft(null, now))
    }
}

private class FakeBoostRepository(
    var status: BoostStatus,
    var activation: AppResult<BoostActivationDto> = AppResult.Success(boostActivationForTest(alreadyActive = false)),
) : BoostRepository {
    var activations = 0
        private set

    override suspend fun loadStatus(): AppResult<BoostStatus> = AppResult.Success(status)

    override suspend fun activate(): AppResult<BoostActivationDto> {
        activations += 1
        return activation
    }
}

private fun boostActivationForTest(alreadyActive: Boolean): BoostActivationDto =
    BoostActivationDto(
        activationId = "boost-1",
        boostType = "boost",
        startsAt = "2026-11-27T20:00:00Z",
        endsAt = "2026-11-27T21:00:00Z",
        alreadyActive = alreadyActive,
    )
