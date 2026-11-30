package com.pynapli.app.safetycheckin

import androidx.compose.runtime.Immutable
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.PynapliApiClient
import com.pynapli.shared.network.dto.SafetyCheckInRequestDto
import com.pynapli.shared.network.dto.SafetyContactInputDto
import com.pynapli.shared.network.dto.SafetyMessageKeys
import com.pynapli.shared.network.dto.SafetyOverviewDto
import com.pynapli.shared.network.dto.SafetyShareDto
import com.pynapli.shared.network.dto.StartSafetyShareRequestDto
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.datetime.TimeZone
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** ok / due / overdue, as the server computed it at read time. */
enum class SafetyStatusUi { Ok, Due, Overdue }

@Immutable
data class SafetyContactUi(
    val id: String,
    val label: String,
    // active | revoked | unsubscribed
    val state: String,
)

/** The viewer's own night. Times are parsed once here (epoch millis) so the screen only formats them. */
@Immutable
data class SafetyShareUi(
    val id: String,
    val displayName: String,
    val status: SafetyStatusUi,
    val lastCheckInAtMillis: Long?,
    val checkInDueAtMillis: Long?,
    val alertAtMillis: Long?,
    val alertCovered: Boolean,
    val endsAtMillis: Long?,
    val shareWithPartner: Boolean,
    val partnerIncluded: Boolean,
    val shareArea: Boolean,
    val messageKey: String,
    val contacts: List<SafetyContactUi>,
)

/** A linked partner's night, shared with the viewer. */
@Immutable
data class WatchedNightUi(
    val shareId: String,
    val displayName: String,
    val status: SafetyStatusUi,
    val lastCheckInAtMillis: Long?,
    val checkInDueAtMillis: Long?,
)

@Immutable
data class SafetyCheckInUiState(
    val isLoading: Boolean = false,
    val isMutating: Boolean = false,
    val loaded: Boolean = false,
    val share: SafetyShareUi? = null,
    val contactsAvailable: Boolean = false,
    // Two contact reports in 30 days paused email contacts for this member.
    val contactsSuspended: Boolean = false,
    // Email contacts need a photo-verified profile.
    val photoVerified: Boolean = false,
    val watching: List<WatchedNightUi> = emptyList(),
    val errorMessage: String? = null,
    val notice: String? = null,
)

/** What the "Share my night" form sends. Contacts are typed every night: no standing list. */
@Immutable
data class SafetyShareDraft(
    // Optional, shown only to the linked partner. Contacts always see the profile display name.
    val nickname: String = "",
    val checkInMinutes: Int,
    val shareWithPartner: Boolean,
    val contacts: List<SafetyContactDraft>,
    val shareArea: Boolean,
    val messageKey: String = SafetyMessageKeys.CHECK_ON_ME,
    val tonightSessionId: String? = null,
)

@Immutable
data class SafetyContactDraft(
    val email: String,
    val nickname: String = "",
)

/**
 * State holder for the safety check-in (TRUST_AND_SAFETY_SPEC "Safety check-in"), shared by the
 * Playing Tonight safety panel and the Safety center. The server is the authority for status and
 * timing; this holder only renders what `GET /v1/me/safety` says and refetches after every change.
 */
class SafetyCheckInStateHolder(
    private val repository: SafetyCheckInRepository,
    private val timeZoneId: () -> String = { TimeZone.currentSystemDefault().id },
) {
    private val _state = MutableStateFlow(SafetyCheckInUiState())
    val state: StateFlow<SafetyCheckInUiState> = _state.asStateFlow()

    suspend fun load() {
        _state.update { it.copy(isLoading = true, errorMessage = null) }
        when (val result = repository.overview()) {
            is AppResult.Success -> _state.update { it.withOverview(result.value).copy(isLoading = false) }
            is AppResult.Failure -> _state.update { it.copy(isLoading = false, errorMessage = result.error.message) }
        }
    }

    /** Quiet refetch for timers: keeps what is shown on failure. */
    suspend fun refreshSilently() {
        val result = repository.overview()
        if (result is AppResult.Success) _state.update { it.withOverview(result.value) }
    }

    /** "Share my night". Returns true when the night started, so the form can close. */
    suspend fun start(draft: SafetyShareDraft): Boolean {
        val contacts = draft.contacts.filter { it.email.isNotBlank() }
        if (!draft.shareWithPartner && contacts.isEmpty()) {
            _state.update { it.copy(errorMessage = "Choose your partner or add at least one contact.") }
            return false
        }
        _state.update { it.copy(isMutating = true, errorMessage = null) }
        val request =
            StartSafetyShareRequestDto(
                nickname = draft.nickname.trim().ifEmpty { null },
                checkInMinutes = draft.checkInMinutes,
                shareWithPartner = draft.shareWithPartner,
                contacts = contacts.map { SafetyContactInputDto(email = it.email.trim(), nickname = it.nickname.trim().ifEmpty { null }) },
                shareArea = draft.shareArea,
                messageKey = draft.messageKey,
                timeZone = runCatching { timeZoneId() }.getOrNull(),
                tonightSessionId = draft.tonightSessionId,
            )
        return when (val result = repository.start(request)) {
            is AppResult.Success -> {
                _state.update { it.copy(isMutating = false, share = result.value.toUi(), notice = "You're sharing your night.") }
                refreshSilently()
                true
            }
            is AppResult.Failure -> {
                _state.update { it.copy(isMutating = false, errorMessage = result.error.message) }
                false
            }
        }
    }

    /** "I'm OK". [nextMinutes] null keeps the same interval. Works from a notification too. */
    suspend fun imOk(nextMinutes: Int? = null) {
        _state.update { it.copy(isMutating = true, errorMessage = null) }
        when (val result = repository.checkIn(SafetyCheckInRequestDto(nextCheckInMinutes = nextMinutes))) {
            is AppResult.Success ->
                _state.update { it.copy(isMutating = false, share = result.value.toUi(), notice = "Checked in. Thanks for letting them know.") }
            is AppResult.Failure ->
                _state.update { it.copy(isMutating = false, errorMessage = result.error.message) }
        }
    }

    /** The "I'm OK" action on a check-in notification: refetch first, then confirm if a night is live. */
    suspend fun confirmFromNotification() {
        refreshSilently()
        if (_state.value.share != null) imOk()
    }

    /** "End my night": stops the timer and turns every contact link off. */
    suspend fun endNight() {
        _state.update { it.copy(isMutating = true, errorMessage = null) }
        when (val result = repository.end()) {
            is AppResult.Success ->
                _state.update { it.withOverview(result.value).copy(isMutating = false, notice = "Your night has ended. Links are off.") }
            is AppResult.Failure ->
                _state.update { it.copy(isMutating = false, errorMessage = result.error.message) }
        }
    }

    suspend fun removeContact(contactId: String) {
        _state.update { it.copy(isMutating = true, errorMessage = null) }
        when (val result = repository.removeContact(contactId)) {
            is AppResult.Success -> _state.update { it.copy(isMutating = false, share = result.value.toUi()) }
            is AppResult.Failure -> _state.update { it.copy(isMutating = false, errorMessage = result.error.message) }
        }
    }

    fun clearError() {
        _state.update { it.copy(errorMessage = null) }
    }

    fun clearNotice() {
        _state.update { it.copy(notice = null) }
    }

    private fun SafetyCheckInUiState.withOverview(overview: SafetyOverviewDto): SafetyCheckInUiState =
        copy(
            loaded = true,
            share = overview.share?.toUi(),
            contactsAvailable = overview.contactsAvailable,
            contactsSuspended = overview.contactsSuspended,
            photoVerified = overview.photoVerified,
            watching =
                overview.watching.map {
                    WatchedNightUi(
                        shareId = it.shareId,
                        displayName = it.displayName,
                        status = statusOf(it.status),
                        lastCheckInAtMillis = parseEpochMillis(it.lastCheckInAt),
                        checkInDueAtMillis = parseEpochMillis(it.checkInDueAt),
                    )
                },
        )

    companion object {
        /** "I'm OK" interval presets (minutes): 30 min to 4 h. */
        val CHECK_IN_PRESETS: List<Int> = listOf(30, 60, 120, 180, 240)
        const val MAX_CONTACTS = 3
    }
}

internal fun SafetyShareDto.toUi(): SafetyShareUi =
    SafetyShareUi(
        id = id,
        displayName = displayName,
        status = statusOf(status),
        lastCheckInAtMillis = parseEpochMillis(lastCheckInAt),
        checkInDueAtMillis = parseEpochMillis(checkInDueAt),
        alertAtMillis = parseEpochMillis(alertAt),
        alertCovered = alertCovered,
        endsAtMillis = parseEpochMillis(endsAt),
        shareWithPartner = shareWithPartner,
        partnerIncluded = partnerIncluded,
        shareArea = shareArea,
        messageKey = messageKey,
        contacts = contacts.map { SafetyContactUi(id = it.id, label = it.label, state = it.state) },
    )

internal fun statusOf(wire: String): SafetyStatusUi =
    when (wire) {
        "overdue" -> SafetyStatusUi.Overdue
        "due" -> SafetyStatusUi.Due
        else -> SafetyStatusUi.Ok
    }

@OptIn(ExperimentalTime::class)
private fun parseEpochMillis(raw: String?): Long? = raw?.let { runCatching { Instant.parse(it).toEpochMilliseconds() }.getOrNull() }

/** Repository seam so tests can use a fake without the Ktor client. */
interface SafetyCheckInRepository {
    suspend fun overview(): AppResult<SafetyOverviewDto>

    suspend fun start(request: StartSafetyShareRequestDto): AppResult<SafetyShareDto>

    suspend fun checkIn(request: SafetyCheckInRequestDto): AppResult<SafetyShareDto>

    suspend fun end(): AppResult<SafetyOverviewDto>

    suspend fun removeContact(contactId: String): AppResult<SafetyShareDto>
}

class ApiSafetyCheckInRepository(
    private val apiClient: PynapliApiClient,
) : SafetyCheckInRepository {
    override suspend fun overview(): AppResult<SafetyOverviewDto> = apiClient.getSafetyOverview()

    override suspend fun start(request: StartSafetyShareRequestDto): AppResult<SafetyShareDto> = apiClient.startSafetyShare(request)

    override suspend fun checkIn(request: SafetyCheckInRequestDto): AppResult<SafetyShareDto> = apiClient.safetyCheckIn(request)

    override suspend fun end(): AppResult<SafetyOverviewDto> = apiClient.endSafetyShare()

    override suspend fun removeContact(contactId: String): AppResult<SafetyShareDto> = apiClient.removeSafetyContact(contactId)
}
