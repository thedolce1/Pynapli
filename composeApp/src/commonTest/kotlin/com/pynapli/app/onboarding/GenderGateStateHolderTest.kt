package com.pynapli.app.onboarding

import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.AuthUserDto
import com.pynapli.shared.network.dto.DiscoverySettingsDto
import com.pynapli.shared.network.dto.MeDto
import com.pynapli.shared.network.dto.ProfileDto
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** S2-4c: the existing-member "Pick your gender" gate. */
class GenderGateStateHolderTest {
    @Test
    fun theGateShowsForAProfileWithNoGender() =
        runTest {
            val gate = GenderGateStateHolder(FakeRepository(storedGender = null))

            gate.check("user-1")

            assertTrue(gate.state.value.showsFor("user-1"))
            assertFalse(gate.state.value.showsFor("user-2"), "only for the account it was decided for")
            assertFalse(gate.state.value.showsFor(null))
            assertFalse(gate.state.value.canContinue, "Continue waits for a pick")
        }

    @Test
    fun theGateShowsForALegacySelfDescribedGender() =
        runTest {
            val gate = GenderGateStateHolder(FakeRepository(storedGender = "self_describe"))

            gate.check("user-1")

            assertTrue(gate.state.value.showsFor("user-1"))
        }

    @Test
    fun theGateDoesNotShowForAProfileWithAGender() =
        runTest {
            listOf("man", "woman", "trans_man", "trans_woman", "non_binary").forEach { gender ->
                val gate = GenderGateStateHolder(FakeRepository(storedGender = gender))
                gate.check("user-1")
                assertFalse(gate.state.value.showsFor("user-1"), gender)
            }
        }

    @Test
    fun aFailedFetchOrAnotherAccountsAnswerFailsOpen() =
        runTest {
            val offline = GenderGateStateHolder(FakeRepository(storedGender = null, meFails = true))
            offline.check("user-1")
            assertFalse(offline.state.value.showsFor("user-1"))

            // /me answered for a different account than the session now signed in.
            val switched = GenderGateStateHolder(FakeRepository(storedGender = null, userId = "user-9"))
            switched.check("user-1")
            assertFalse(switched.state.value.showsFor("user-1"))
        }

    @Test
    fun pickingAndContinuingSavesTheGenderAndLiftsTheGate() =
        runTest {
            val repository = FakeRepository(storedGender = null)
            val gate = GenderGateStateHolder(repository)
            gate.check("user-1")

            gate.select("self_describe")
            assertEquals("", gate.state.value.selected, "a retired key is not a pick")
            gate.select("woman")
            assertTrue(gate.state.value.canContinue)

            gate.save()

            assertEquals("woman", repository.savedGender)
            assertEquals("gate", repository.savedSource, "the history row is labelled as the gate")
            assertNull(repository.savedName, "the gate never touches the display name")
            assertFalse(gate.state.value.showsFor("user-1"))
            // Started again (the next app start): the profile now has a gender, so no gate.
            gate.check("user-1")
            assertFalse(gate.state.value.showsFor("user-1"))
        }

    @Test
    fun aFailedSaveKeepsTheGateWithTheError() =
        runTest {
            val gate = GenderGateStateHolder(FakeRepository(storedGender = null, saveFails = true))
            gate.check("user-1")
            gate.select("man")

            gate.save()

            assertTrue(gate.state.value.showsFor("user-1"))
            assertEquals("Offline.", gate.state.value.errorMessage)
            assertFalse(gate.state.value.isSubmitting)
        }

    @Test
    fun signOutResetsTheGate() =
        runTest {
            val gate = GenderGateStateHolder(FakeRepository(storedGender = null))
            gate.check("user-1")

            gate.reset()

            assertFalse(gate.state.value.showsFor("user-1"))
        }

    private class FakeRepository(
        private var storedGender: String?,
        private val userId: String = "user-1",
        private val meFails: Boolean = false,
        private val saveFails: Boolean = false,
    ) : OnboardingProfileRepository {
        var savedGender: String? = null
            private set
        var savedName: String? = null
            private set

        var savedSource: String? = null
            private set

        override suspend fun saveProfileStep(
            displayName: String?,
            gender: String,
            genderSource: String,
        ): AppResult<MeDto> {
            if (saveFails) return AppResult.Failure(AppError("NETWORK", "Offline."))
            savedSource = genderSource
            savedName = displayName
            savedGender = gender
            storedGender = gender
            return AppResult.Success(me(userId, storedGender))
        }

        override suspend fun getMe(): AppResult<MeDto> =
            if (meFails) AppResult.Failure(AppError("NETWORK", "Offline.")) else AppResult.Success(me(userId, storedGender))
    }
}

private fun me(
    userId: String,
    gender: String?,
) = MeDto(
    user = AuthUserDto(userId = userId, status = "active"),
    profile =
        ProfileDto(
            userId = userId,
            displayName = "Alex",
            gender = gender,
            discoveryStyle = "solo",
            profileCompletenessScore = 10,
            moderationStatus = "approved",
            visibilityStatus = "visible",
        ),
    discoverySettings =
        DiscoverySettingsDto(
            gridVisible = true,
            swipeVisible = true,
            eventsVisible = true,
            showDistance = true,
            showInViewedLists = true,
            incognito = false,
            allowGridMessages = true,
            gridMessagePolicy = "everyone",
            allowFlirts = true,
            allowIntroNotes = true,
            allowAlbumRequests = true,
            soloEnabled = true,
            togetherEnabled = false,
            socialEnabled = false,
        ),
)
