package com.pynapli.app.safetycheckin

import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.SafetyCheckInRequestDto
import com.pynapli.shared.network.dto.SafetyOverviewDto
import com.pynapli.shared.network.dto.SafetyShareDto
import com.pynapli.shared.network.dto.StartSafetyShareRequestDto
import com.pynapli.shared.network.dto.WatchedSafetyShareDto
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun safetyShareDto(status: String = "ok"): SafetyShareDto =
    SafetyShareDto(
        id = "share-1",
        displayName = "Sam",
        status = status,
        lastCheckInAt = "2026-11-30T21:00:00Z",
        checkInDueAt = "2026-11-30T22:00:00Z",
        alertAt = "2026-11-30T22:10:00Z",
        endsAt = "2026-12-01T09:00:00Z",
        partnerIncluded = true,
    )

private class FakeSafetyCheckInRepository : SafetyCheckInRepository {
    var share: SafetyShareDto? = null
    var startError: AppError? = null
    var lastStart: StartSafetyShareRequestDto? = null
    var lastCheckIn: SafetyCheckInRequestDto? = null
    var watching: List<WatchedSafetyShareDto> = emptyList()
    var hasPartner: Boolean = true
    var soloShare: Boolean = false

    override suspend fun overview(): AppResult<SafetyOverviewDto> = AppResult.Success(SafetyOverviewDto(share = share, hasLinkedPartner = hasPartner, watching = watching))

    override suspend fun start(request: StartSafetyShareRequestDto): AppResult<SafetyShareDto> {
        lastStart = request
        startError?.let { return AppResult.Failure(it) }
        return AppResult.Success(safetyShareDto().copy(partnerIncluded = !soloShare).also { share = it })
    }

    override suspend fun checkIn(request: SafetyCheckInRequestDto): AppResult<SafetyShareDto> {
        lastCheckIn = request
        val current = share ?: return AppResult.Failure(AppError("SAFETY_SHARE_NOT_FOUND", "You're not sharing a night right now."))
        return AppResult.Success(current.copy(status = "ok").also { share = it })
    }

    override suspend fun end(): AppResult<SafetyOverviewDto> {
        share = null
        return overview()
    }
}

class SafetyCheckInStateHolderTest {
    @Test
    fun onlyASuccessfulCheckInSignalsCheckedIn() =
        runTest {
            val repository = FakeSafetyCheckInRepository()
            val holder = SafetyCheckInStateHolder(repository)
            var signals = 0
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { holder.checkedIn.collect { signals++ } }

            // No night shared: the check-in fails, so the reminders stay in the shade.
            holder.imOk()
            assertEquals(0, signals)

            repository.share = safetyShareDto(status = "overdue")
            holder.imOk()
            assertEquals(1, signals)
        }

    @Test
    fun startSendsTheIntervalNicknameAndArea() =
        runTest {
            val repository = FakeSafetyCheckInRepository()
            val holder = SafetyCheckInStateHolder(repository)

            val started = holder.start(SafetyShareDraft(checkInMinutes = 60, nickname = " Sammy ", shareArea = true))

            assertTrue(started)
            val sent = assertNotNull(repository.lastStart)
            assertEquals(60, sent.checkInMinutes)
            assertEquals("Sammy", sent.nickname)
            assertTrue(sent.shareArea)
            assertEquals(
                SafetyStatusUi.Ok,
                holder.state.value.share
                    ?.status,
            )
        }

    @Test
    fun serverErrorsSurfaceAndTheFormStaysOpen() =
        runTest {
            val repository = FakeSafetyCheckInRepository().apply { startError = AppError("SAFETY_NO_LINKED_PARTNER", "Link with your partner to share your night with them.") }
            val holder = SafetyCheckInStateHolder(repository)

            val started = holder.start(SafetyShareDraft(checkInMinutes = 60))

            assertFalse(started)
            assertEquals("Link with your partner to share your night with them.", holder.state.value.errorMessage)
        }

    @Test
    fun withoutAPartnerTheNightIsAPersonalTimer() =
        runTest {
            val repository = FakeSafetyCheckInRepository().apply { hasPartner = false }
            val holder = SafetyCheckInStateHolder(repository)
            holder.load()
            assertFalse(holder.state.value.hasLinkedPartner)

            repository.soloShare = true
            assertTrue(holder.start(SafetyShareDraft(checkInMinutes = 30)))
            assertEquals(
                false,
                holder.state.value.share
                    ?.partnerIncluded,
            )
            assertEquals("Your check-in timer is on.", holder.state.value.notice)
        }

    @Test
    fun overdueShowsAndImOkClearsIt() =
        runTest {
            val repository = FakeSafetyCheckInRepository().apply { share = safetyShareDto(status = "overdue") }
            val holder = SafetyCheckInStateHolder(repository)
            holder.load()
            assertEquals(
                SafetyStatusUi.Overdue,
                holder.state.value.share
                    ?.status,
            )

            holder.imOk(nextMinutes = 120)

            assertEquals(120, repository.lastCheckIn?.nextCheckInMinutes)
            assertEquals(
                SafetyStatusUi.Ok,
                holder.state.value.share
                    ?.status,
            )
        }

    @Test
    fun confirmFromNotificationChecksInOnlyWhenANightIsLive() =
        runTest {
            val repository = FakeSafetyCheckInRepository()
            val holder = SafetyCheckInStateHolder(repository)

            holder.confirmFromNotification()
            assertNull(repository.lastCheckIn)

            repository.share = safetyShareDto(status = "due")
            holder.confirmFromNotification()
            assertNotNull(repository.lastCheckIn)
            assertNull(repository.lastCheckIn?.nextCheckInMinutes)
        }

    @Test
    fun endingTheNightClearsItAndAPartnersNightIsListedWithItsArea() =
        runTest {
            val repository =
                FakeSafetyCheckInRepository().apply {
                    share = safetyShareDto()
                    watching =
                        listOf(
                            WatchedSafetyShareDto(
                                shareId = "p1",
                                displayName = "Alex",
                                status = "overdue",
                                lastCheckInAt = "2026-11-30T20:00:00Z",
                                checkInDueAt = "2026-11-30T21:00:00Z",
                                endsAt = "2026-12-01T08:00:00Z",
                                areaLabel = "In Toronto",
                            ),
                        )
                }
            val holder = SafetyCheckInStateHolder(repository)
            holder.load()
            assertEquals(
                listOf(SafetyStatusUi.Overdue),
                holder.state.value.watching
                    .map { it.status },
            )
            assertEquals(
                "In Toronto",
                holder.state.value.watching
                    .single()
                    .areaLabel,
            )

            holder.endNight()
            assertNull(holder.state.value.share)
        }
}
