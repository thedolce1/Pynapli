package com.pynapli.app.safetycheckin

import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.SafetyCheckInRequestDto
import com.pynapli.shared.network.dto.SafetyContactDto
import com.pynapli.shared.network.dto.SafetyOverviewDto
import com.pynapli.shared.network.dto.SafetyShareDto
import com.pynapli.shared.network.dto.StartSafetyShareRequestDto
import com.pynapli.shared.network.dto.WatchedSafetyShareDto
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
        shareWithPartner = true,
        partnerIncluded = true,
        messageKey = "check_on_me",
        contacts = listOf(SafetyContactDto(id = "c1", label = "Jo", state = "active")),
    )

private class FakeSafetyCheckInRepository : SafetyCheckInRepository {
    var share: SafetyShareDto? = null
    var startError: AppError? = null
    var lastStart: StartSafetyShareRequestDto? = null
    var lastCheckIn: SafetyCheckInRequestDto? = null
    var watching: List<WatchedSafetyShareDto> = emptyList()

    override suspend fun overview(): AppResult<SafetyOverviewDto> = AppResult.Success(SafetyOverviewDto(share = share, contactsAvailable = true, watching = watching))

    override suspend fun start(request: StartSafetyShareRequestDto): AppResult<SafetyShareDto> {
        lastStart = request
        startError?.let { return AppResult.Failure(it) }
        return AppResult.Success(safetyShareDto().also { share = it })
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

    override suspend fun removeContact(contactId: String): AppResult<SafetyShareDto> {
        val current = share ?: return AppResult.Failure(AppError("SAFETY_SHARE_NOT_FOUND", "Not sharing."))
        return AppResult.Success(current.copy(contacts = current.contacts.map { if (it.id == contactId) it.copy(state = "revoked") else it }).also { share = it })
    }
}

class SafetyCheckInStateHolderTest {
    @Test
    fun startSendsTheDraftWithTheDeviceTimeZoneAndDropsBlankContacts() =
        runTest {
            val repository = FakeSafetyCheckInRepository()
            val holder = SafetyCheckInStateHolder(repository, timeZoneId = { "Europe/London" })

            val started =
                holder.start(
                    SafetyShareDraft(
                        displayName = " Sam ",
                        checkInMinutes = 60,
                        shareWithPartner = true,
                        contacts = listOf(SafetyContactDraft(email = "jo@example.com", nickname = "Jo"), SafetyContactDraft(email = " ")),
                        shareArea = false,
                    ),
                )

            assertTrue(started)
            val sent = assertNotNull(repository.lastStart)
            assertEquals("Sam", sent.displayName)
            assertEquals("Europe/London", sent.timeZone)
            assertEquals(listOf("jo@example.com"), sent.contacts.map { it.email })
            assertEquals(SafetyStatusUi.Ok, holder.state.value.share?.status)
        }

    @Test
    fun aNightNeedsSomeoneToTell() =
        runTest {
            val repository = FakeSafetyCheckInRepository()
            val holder = SafetyCheckInStateHolder(repository, timeZoneId = { "UTC" })

            val started = holder.start(SafetyShareDraft(displayName = "Sam", checkInMinutes = 60, shareWithPartner = false, contacts = emptyList(), shareArea = false))

            assertFalse(started)
            assertNull(repository.lastStart)
            assertNotNull(holder.state.value.errorMessage)
        }

    @Test
    fun serverErrorsSurfaceAndTheFormStaysOpen() =
        runTest {
            val repository = FakeSafetyCheckInRepository().apply { startError = AppError("SAFETY_CONTACTS_UNAVAILABLE", "Email contacts aren't available right now.") }
            val holder = SafetyCheckInStateHolder(repository, timeZoneId = { "UTC" })

            val started = holder.start(SafetyShareDraft(displayName = "Sam", checkInMinutes = 60, shareWithPartner = true, contacts = emptyList(), shareArea = false))

            assertFalse(started)
            assertEquals("Email contacts aren't available right now.", holder.state.value.errorMessage)
        }

    @Test
    fun overdueShowsAndImOkClearsIt() =
        runTest {
            val repository = FakeSafetyCheckInRepository().apply { share = safetyShareDto(status = "overdue") }
            val holder = SafetyCheckInStateHolder(repository, timeZoneId = { "UTC" })
            holder.load()
            assertEquals(SafetyStatusUi.Overdue, holder.state.value.share?.status)

            holder.imOk(nextMinutes = 120)

            assertEquals(120, repository.lastCheckIn?.nextCheckInMinutes)
            assertEquals(SafetyStatusUi.Ok, holder.state.value.share?.status)
        }

    @Test
    fun confirmFromNotificationChecksInOnlyWhenANightIsLive() =
        runTest {
            val repository = FakeSafetyCheckInRepository()
            val holder = SafetyCheckInStateHolder(repository, timeZoneId = { "UTC" })

            holder.confirmFromNotification()
            assertNull(repository.lastCheckIn)

            repository.share = safetyShareDto(status = "due")
            holder.confirmFromNotification()
            assertNotNull(repository.lastCheckIn)
            assertNull(repository.lastCheckIn?.nextCheckInMinutes)
        }

    @Test
    fun endingTheNightClearsItAndAPartnersNightIsListed() =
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
                            ),
                        )
                }
            val holder = SafetyCheckInStateHolder(repository, timeZoneId = { "UTC" })
            holder.load()
            assertEquals(listOf(SafetyStatusUi.Overdue), holder.state.value.watching.map { it.status })

            holder.removeContact("c1")
            assertEquals("revoked", holder.state.value.share?.contacts?.single()?.state)

            holder.endNight()
            assertNull(holder.state.value.share)
        }
}
