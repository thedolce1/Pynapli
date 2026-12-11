package com.pynapli.app.profilehub

import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.DeleteAccountRequestDto
import com.pynapli.shared.network.dto.PasswordChangeDto
import com.pynapli.shared.network.dto.ReauthCredentialsDto
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

internal class ProfileHubAccountActions(
    private val repository: ProfileHubRepository,
    private val state: MutableStateFlow<ProfileHubUiState>,
) {
    /**
     * What a tap on the Data export row does. A ready export fetches its download link (SEC-1 review:
     * behind the same "Confirm it's you" as requesting one; the status read never carries it) and
     * returns it for the screen to open. One still being prepared refreshes its status instead, so
     * repeated taps don't queue duplicate exports. Anything else (none yet, failed, expired) requests a
     * new export.
     */
    suspend fun onDataExportTapped(): String? {
        val current = state.value
        if (current.isDataExportMutating) return null
        when (current.latestDataExport?.status) {
            "ready" -> return downloadDataExport()
            "requested", "processing" -> refreshDataExport()
            else -> requestDataExport()
        }
        return null
    }

    /**
     * Asks for the ready export's link with [reauth] (null on the first try: a password account is then
     * asked to confirm it's them). Returns the link to open, or null when the step-up opened instead, the
     * export is no longer ready (the status is refreshed) or the call failed.
     */
    private suspend fun downloadDataExport(reauth: ReauthCredentialsDto? = null): String? {
        if (state.value.isDataExportMutating) return null
        state.update { it.copy(isDataExportMutating = true, errorMessage = null, feedbackMessage = null) }
        return when (val result = repository.requestDataExportLink(reauth)) {
            is AppResult.Success -> {
                // The link is handed to the screen once, never kept in state.
                state.update { it.copy(isDataExportMutating = false, reauthPrompt = null, latestDataExport = result.value.copy(downloadUrl = null)) }
                result.value.downloadUrl
            }

            is AppResult.Failure -> {
                val prompt = stepUpPrompt(result.error, ReauthAction.DataExportDownload)
                state.update {
                    it.copy(
                        isDataExportMutating = false,
                        errorMessage = if (prompt == null && result.error.code != EXPORT_NOT_FOUND) result.error.message else null,
                        reauthPrompt = prompt,
                    )
                }
                // Expired or gone since the status was read: show where it stands now.
                if (result.error.code == EXPORT_NOT_FOUND) refreshDataExport()
                null
            }
        }
    }

    private suspend fun refreshDataExport() {
        state.update { it.copy(isDataExportMutating = true, errorMessage = null, feedbackMessage = null) }
        when (val result = repository.latestDataExportRequest()) {
            is AppResult.Success ->
                state.update {
                    it.copy(
                        latestDataExport = result.value,
                        isDataExportMutating = false,
                        feedbackMessage = result.value?.message,
                    )
                }

            is AppResult.Failure ->
                state.update { it.copy(isDataExportMutating = false, errorMessage = result.error.message) }
        }
    }

    suspend fun requestDataExport(reauth: ReauthCredentialsDto? = null) {
        val current = state.value
        if (current.isDataExportMutating) return

        state.update {
            it.copy(
                isDataExportMutating = true,
                errorMessage = null,
                feedbackMessage = null,
            )
        }

        when (val result = repository.requestDataExport(reauth)) {
            is AppResult.Success -> {
                state.update {
                    it.copy(
                        latestDataExport = result.value,
                        isDataExportMutating = false,
                        errorMessage = null,
                        feedbackMessage = result.value.message,
                        reauthPrompt = null,
                    )
                }
            }

            is AppResult.Failure -> {
                val prompt = stepUpPrompt(result.error, ReauthAction.DataExport)
                state.update {
                    it.copy(
                        isDataExportMutating = false,
                        errorMessage = if (prompt == null) result.error.message else null,
                        reauthPrompt = prompt,
                    )
                }
            }
        }
    }

    /**
     * Returns true once the account is deleted. When the server asks the member to confirm it's them
     * first (SEC-1), this returns false with [ProfileHubUiState.reauthPrompt] set; [confirmReauth]
     * retries with the same [confirmation].
     */
    suspend fun deleteAccount(
        confirmation: String,
        reauth: ReauthCredentialsDto? = null,
    ): Boolean {
        val current = state.value
        if (current.isDeletingAccount) return false

        state.update {
            it.copy(
                isDeletingAccount = true,
                errorMessage = null,
                feedbackMessage = null,
            )
        }

        return when (
            val result =
                repository.deleteAccount(
                    DeleteAccountRequestDto(confirmation = confirmation, reauth = reauth),
                )
        ) {
            is AppResult.Success -> {
                state.update {
                    it.copy(
                        isDeletingAccount = false,
                        errorMessage = null,
                        feedbackMessage = result.value.message,
                        reauthPrompt = null,
                    )
                }
                true
            }

            is AppResult.Failure -> {
                val prompt = stepUpPrompt(result.error, ReauthAction.DeleteAccount, deleteConfirmation = confirmation)
                state.update {
                    it.copy(
                        isDeletingAccount = false,
                        errorMessage = if (prompt == null) result.error.message else null,
                        reauthPrompt = prompt,
                    )
                }
                false
            }
        }
    }

    /**
     * Retries what [ProfileHubUiState.reauthPrompt] is waiting on with the member's email + password.
     * Says what the screen does next: sign out after a deletion, open a download link, or nothing.
     * A prompt that asks for a fresh sign-in instead ([ReauthPrompt.freshSignInRequired]) has no form, so
     * nothing is retried from it.
     */
    suspend fun confirmReauth(
        email: String,
        password: String,
    ): ReauthOutcome {
        val prompt = state.value.reauthPrompt ?: return ReauthOutcome.None
        if (prompt.freshSignInRequired) return ReauthOutcome.None
        val credentials = ReauthCredentialsDto(email = email.trim(), password = password)
        return when (prompt.action) {
            ReauthAction.DataExport -> {
                requestDataExport(credentials)
                ReauthOutcome.None
            }

            ReauthAction.DataExportDownload -> downloadDataExport(credentials)?.let(ReauthOutcome::OpenLink) ?: ReauthOutcome.None

            ReauthAction.DeleteAccount ->
                if (deleteAccount(prompt.deleteConfirmation.orEmpty(), credentials)) ReauthOutcome.Deleted else ReauthOutcome.None
        }
    }

    /**
     * Closes "Confirm it's you" without doing anything. Also the first step of "Sign in again" on a
     * [ReauthPrompt.freshSignInRequired] prompt: the screen then signs out; nothing is retried or deleted.
     */
    fun dismissReauth() {
        state.update { it.copy(reauthPrompt = null) }
    }

    // REAUTH_REQUIRED opens the form; REAUTH_FAILED keeps it open with the reason. RECENT_SIGN_IN_REQUIRED
    // (an account without a password whose sign-in is too old) has nothing to type: the sheet explains it
    // and offers "Sign in again" (SEC-1 review). Anything else is an ordinary, server-worded error.
    private fun stepUpPrompt(
        error: AppError,
        action: ReauthAction,
        deleteConfirmation: String? = null,
    ): ReauthPrompt? =
        when (error.code) {
            "REAUTH_REQUIRED" -> ReauthPrompt(action, deleteConfirmation)
            "REAUTH_FAILED" -> ReauthPrompt(action, deleteConfirmation, errorMessage = error.message)
            "RECENT_SIGN_IN_REQUIRED" -> ReauthPrompt(action, freshSignInRequired = true)
            else -> null
        }

    private companion object {
        const val EXPORT_NOT_FOUND = "EXPORT_NOT_FOUND"
    }

    /** Returns true when the password changed; other devices are signed out by the server. */
    suspend fun changePassword(
        currentPassword: String,
        newPassword: String,
    ): Boolean {
        if (state.value.isChangingPassword) return false
        state.update { it.copy(isChangingPassword = true, errorMessage = null, feedbackMessage = null) }
        return when (val result = repository.changePassword(PasswordChangeDto(currentPassword = currentPassword, newPassword = newPassword))) {
            is AppResult.Success -> {
                state.update {
                    it.copy(
                        isChangingPassword = false,
                        feedbackMessage = "Password changed. Any other devices were signed out.",
                    )
                }
                true
            }

            is AppResult.Failure -> {
                state.update { it.copy(isChangingPassword = false, errorMessage = result.error.message) }
                false
            }
        }
    }

    suspend fun loadSignedInDevices() {
        state.update { it.copy(isLoadingDevices = true) }
        when (val result = repository.listSignedInDevices()) {
            is AppResult.Success -> state.update { it.copy(isLoadingDevices = false, signedInDevices = result.value.devices) }
            is AppResult.Failure -> state.update { it.copy(isLoadingDevices = false, errorMessage = result.error.message) }
        }
    }

    suspend fun signOutDevice(sessionId: String) {
        if (sessionId in state.value.signingOutDeviceIds) return
        state.update { it.copy(signingOutDeviceIds = it.signingOutDeviceIds + sessionId, errorMessage = null, feedbackMessage = null) }
        val result = repository.signOutDevice(sessionId)
        // Already signed out elsewhere counts as done: the row goes either way.
        val gone = result is AppResult.Success || (result as? AppResult.Failure)?.error?.code == "SESSION_NOT_FOUND"
        state.update { current ->
            current.copy(
                signingOutDeviceIds = current.signingOutDeviceIds - sessionId,
                signedInDevices = if (gone) current.signedInDevices?.filterNot { it.sessionId == sessionId } else current.signedInDevices,
                feedbackMessage = if (gone) "Signed out of that device." else current.feedbackMessage,
                errorMessage = if (gone) null else (result as AppResult.Failure).error.message,
            )
        }
    }

    suspend fun signOutOtherDevices() {
        val others =
            state.value.signedInDevices
                .orEmpty()
                .filterNot { it.current }
                .map { it.sessionId }
                .toSet()
        state.update { it.copy(signingOutDeviceIds = it.signingOutDeviceIds + others, errorMessage = null, feedbackMessage = null) }
        when (val result = repository.signOutOtherDevices()) {
            is AppResult.Success ->
                state.update { current ->
                    current.copy(
                        signingOutDeviceIds = current.signingOutDeviceIds - others,
                        signedInDevices = current.signedInDevices?.filter { it.current },
                        feedbackMessage =
                            when (val count = result.value.signedOut) {
                                0 -> "You're only signed in here."
                                1 -> "Signed out of 1 other device."
                                else -> "Signed out of $count other devices."
                            },
                    )
                }

            is AppResult.Failure ->
                state.update { it.copy(signingOutDeviceIds = it.signingOutDeviceIds - others, errorMessage = result.error.message) }
        }
    }
}
