package com.pynapli.app.boost

import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.BoostActivationDto
import com.pynapli.shared.network.dto.BoostReportDto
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

    @Test
    fun anEndedBoostsUnseenReportOpensOnceAndIsMarkedSeenOnClose() =
        runTest {
            val repository = FakeBoostRepository(status = BoostStatus(available = 0, activeEndsAt = null), report = boostReportForTest())
            val holder = BoostStateHolder(repository, nowMillis = { JUST_AFTER_THE_BOOST_MILLIS })

            holder.load()
            assertTrue(holder.state.value.reportSheetVisible)
            assertEquals(
                "42 views, 6 Sparks, 3 new chats",
                holder.state.value.report
                    ?.summaryLine(),
            )

            holder.dismissReport()
            assertFalse(holder.state.value.reportSheetVisible)
            assertEquals(listOf("boost-1"), repository.markedSeen)

            holder.load()
            assertFalse(holder.state.value.reportSheetVisible, "a report shown once does not open again")
        }

    @Test
    fun aReportTheServerAlreadyMarkedSeenStaysClosed() =
        runTest {
            val repository = FakeBoostRepository(status = BoostStatus(available = 0, activeEndsAt = null), report = boostReportForTest(reportSeen = true))
            val holder = BoostStateHolder(repository, nowMillis = { JUST_AFTER_THE_BOOST_MILLIS })

            holder.load()

            assertFalse(holder.state.value.reportSheetVisible)
            assertEquals(
                true,
                holder.state.value.report
                    ?.reportSeen,
            )
        }

    @Test
    fun aRunningBoostNeverOpensItsReportByItself() =
        runTest {
            // The local clock says it ended; the server says it still runs. The server wins.
            val repository = FakeBoostRepository(status = BoostStatus(available = 0, activeEndsAt = "2026-11-27T21:00:00Z"), report = boostReportForTest(active = true))
            val holder = BoostStateHolder(repository, nowMillis = { JUST_AFTER_THE_BOOST_MILLIS })

            holder.onCountdownEnded()

            assertFalse(holder.state.value.reportSheetVisible)
            holder.dismissReport()
            assertTrue(repository.markedSeen.isEmpty(), "a running Boost's report is never marked seen")
        }

    @Test
    fun aClockAheadOfTheServerStillGetsTheReportOnceTheServerSaysItEnded() =
        runTest {
            val repository =
                FakeBoostRepository(
                    status = BoostStatus(available = 0, activeEndsAt = "2026-11-27T21:00:00Z"),
                    report = boostReportForTest(active = true),
                    reportAfterRead = boostReportForTest(active = false),
                )
            val holder = BoostStateHolder(repository, nowMillis = { JUST_AFTER_THE_BOOST_MILLIS })

            holder.onCountdownEnded()

            assertTrue(holder.state.value.reportSheetVisible)
            assertEquals(
                false,
                holder.state.value.report
                    ?.active,
            )
        }

    @Test
    fun aReportFromLongAgoIsNotPushedButCanStillBeOpened() =
        runTest {
            val repository =
                FakeBoostRepository(
                    status = BoostStatus(available = 1, activeEndsAt = null),
                    report = boostReportForTest(endsAt = "2026-11-01T21:00:00Z"),
                )
            val holder = BoostStateHolder(repository, nowMillis = { JUST_AFTER_THE_BOOST_MILLIS })

            holder.load()
            assertFalse(holder.state.value.reportSheetVisible)

            holder.openSheet()
            holder.openReport()
            assertTrue(holder.state.value.reportSheetVisible)
            assertFalse(holder.state.value.sheetVisible)
        }

    @Test
    fun boostAgainClosesTheReportAndOpensTheBoostFlow() =
        runTest {
            val repository = FakeBoostRepository(status = BoostStatus(available = 1, activeEndsAt = null), report = boostReportForTest())
            val holder = BoostStateHolder(repository, nowMillis = { JUST_AFTER_THE_BOOST_MILLIS })
            holder.load()

            holder.boostAgain()

            assertFalse(holder.state.value.reportSheetVisible)
            assertTrue(holder.state.value.sheetVisible)
            assertEquals(listOf("boost-1"), repository.markedSeen)
        }

    @Test
    fun aQuietBoostSaysSoInsteadOfZeroes() {
        val quiet = boostReportForTest().copy(profileViews = 0, sparks = 0, likes = 0, newConversations = 0)
        assertEquals("No views, Sparks or chats this time.", quiet.summaryLine())
        assertEquals("1 view, 1 like", quiet.copy(profileViews = 1, likes = 1).summaryLine())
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
    var report: BoostReportDto? = null,
    // Answered from the second report read on (the server catching up with a device clock).
    private var reportAfterRead: BoostReportDto? = null,
) : BoostRepository {
    var activations = 0
        private set
    val markedSeen = mutableListOf<String>()

    override suspend fun loadStatus(): AppResult<BoostStatus> = AppResult.Success(status)

    override suspend fun activate(): AppResult<BoostActivationDto> {
        activations += 1
        return activation
    }

    override suspend fun latestReport(): AppResult<BoostReportDto?> {
        val answer = report
        reportAfterRead?.let { next ->
            report = next
            reportAfterRead = null
        }
        return AppResult.Success(answer)
    }

    override suspend fun markReportSeen(activationId: String): AppResult<BoostReportDto?> {
        markedSeen += activationId
        report = report?.copy(reportSeen = true)
        return AppResult.Success(report)
    }
}

private fun boostReportForTest(
    active: Boolean = false,
    reportSeen: Boolean = false,
    endsAt: String = "2026-11-27T21:00:00Z",
): BoostReportDto =
    BoostReportDto(
        activationId = "boost-1",
        startsAt = "2026-11-27T20:00:00Z",
        endsAt = endsAt,
        active = active,
        reportSeen = reportSeen,
        profileViews = 42,
        sparks = 6,
        likes = 0,
        newConversations = 3,
    )

// 2026-11-27T21:05:00Z: five minutes after the test Boost ended.
private const val JUST_AFTER_THE_BOOST_MILLIS: Long = 1_795_813_500_000L

private fun boostActivationForTest(alreadyActive: Boolean): BoostActivationDto =
    BoostActivationDto(
        activationId = "boost-1",
        boostType = "boost",
        startsAt = "2026-11-27T20:00:00Z",
        endsAt = "2026-11-27T21:00:00Z",
        alreadyActive = alreadyActive,
    )
