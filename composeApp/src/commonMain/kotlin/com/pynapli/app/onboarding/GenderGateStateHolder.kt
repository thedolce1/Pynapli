package com.pynapli.app.onboarding

import androidx.compose.runtime.Immutable
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.profile.ProfileTaxonomies
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * The existing-member "Pick your gender" gate (S2-4c, founder decision 2026-12-03: gender is required,
 * one of five). New members pick it on the sign-up "Your profile" step; a member who signed up before
 * that, or who had self-described (cleared by V150), is asked once, full screen, before the main app.
 *
 * The shell calls [check] once the session is settled and the sign-up stepper is not running, and
 * shows the gate while [GenderGateUiState.showsFor] is true for the signed-in account. The decision is
 * [ProfileTaxonomies.needsGender] on the member's own `/me` (none, or a key outside the five).
 *
 * Fail open, never held: the check runs alongside the main surfaces rather than before them (holding
 * every cold start on a network call would undo the instant cached Grid), and a failed `/me` shows
 * nothing; the next start asks again. So a legacy member may see the Grid for a moment before the gate
 * takes the screen. The server stays the authority on the write (INVALID_GENDER).
 */
class GenderGateStateHolder(
    private val repository: OnboardingProfileRepository,
) {
    private val _state = MutableStateFlow(GenderGateUiState())
    val state: StateFlow<GenderGateUiState> = _state.asStateFlow()

    /** Decides whether [sessionUserId] must pick a gender. Leaves a gate already up for them alone. */
    suspend fun check(sessionUserId: String) {
        if (_state.value.requiredFor == sessionUserId) return
        val profile =
            when (val me = repository.getMe()) {
                is AppResult.Success -> me.value.profile
                is AppResult.Failure -> return
            }
        // Signed out or switched accounts while /me was in flight: not this session's answer.
        if (profile.userId != sessionUserId) return
        if (ProfileTaxonomies.needsGender(profile.gender)) {
            _state.update { GenderGateUiState(requiredFor = sessionUserId) }
        }
    }

    /** A chip tap: only one of the five keys is taken. */
    fun select(key: String) {
        if (key !in ProfileTaxonomies.genderKeys) return
        _state.update { it.copy(selected = key, errorMessage = null) }
    }

    /** Continue: saves the gender through the profile update path, then lets the main app show. */
    suspend fun save() {
        val current = _state.value
        if (current.requiredFor == null || current.isSubmitting) return
        if (current.selected !in ProfileTaxonomies.genderKeys) {
            _state.update { it.copy(errorMessage = GENDER_PICK_MESSAGE) }
            return
        }
        _state.update { it.copy(isSubmitting = true, errorMessage = null) }
        when (val result = repository.saveProfileStep(displayName = null, gender = current.selected, genderSource = GENDER_SOURCE_GATE)) {
            is AppResult.Success ->
                _state.update {
                    if (ProfileTaxonomies.needsGender(result.value.profile.gender)) {
                        it.copy(isSubmitting = false, errorMessage = GENDER_PICK_MESSAGE)
                    } else {
                        GenderGateUiState()
                    }
                }

            is AppResult.Failure ->
                _state.update { it.copy(isSubmitting = false, errorMessage = result.error.message) }
        }
    }

    /** Signed out: the next account is decided afresh. */
    fun reset() {
        _state.value = GenderGateUiState()
    }

    companion object {
        const val GENDER_PICK_MESSAGE = "Choose your gender to continue."
    }
}

// History labels for the server's profile_gender_changes rows (S2-4c lock). Only a label: the server
// decides whether a write is a first set (free) or the one change, whatever the client sends.
internal const val GENDER_SOURCE_ONBOARDING = "onboarding"
internal const val GENDER_SOURCE_GATE = "gate"

@Immutable
data class GenderGateUiState(
    // The account the gate is up for; null when no gate is needed (or not decided yet).
    val requiredFor: String? = null,
    val selected: String = "",
    val isSubmitting: Boolean = false,
    val errorMessage: String? = null,
) {
    /** The gate takes the screen for this signed-in account. */
    fun showsFor(sessionUserId: String?): Boolean = sessionUserId != null && requiredFor == sessionUserId

    /** Continue is offered once one of the five is picked. */
    val canContinue: Boolean
        get() = selected in ProfileTaxonomies.genderKeys && !isSubmitting
}
