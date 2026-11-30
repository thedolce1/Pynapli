package com.pynapli.shared.network

import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.SafetyCheckInRequestDto
import com.pynapli.shared.network.dto.SafetyOverviewDto
import com.pynapli.shared.network.dto.SafetyShareDto
import com.pynapli.shared.network.dto.StartSafetyShareRequestDto
import io.ktor.http.HttpMethod

/**
 * Safety check-in slice of the API surface (TRUST_AND_SAFETY_SPEC "Safety check-in"): "Share my
 * night", "I'm OK", end the night, and remove a contact. Every method has a default so hand-written
 * test fakes of [PynapliApiClient] keep compiling; the Ktor client overrides them all.
 */
interface SafetyCheckInApi {
    suspend fun getSafetyOverview(): AppResult<SafetyOverviewDto> = safetyCheckInUnsupported()

    suspend fun startSafetyShare(request: StartSafetyShareRequestDto): AppResult<SafetyShareDto> = safetyCheckInUnsupported()

    suspend fun safetyCheckIn(request: SafetyCheckInRequestDto): AppResult<SafetyShareDto> = safetyCheckInUnsupported()

    suspend fun endSafetyShare(): AppResult<SafetyOverviewDto> = safetyCheckInUnsupported()

    suspend fun removeSafetyContact(contactId: String): AppResult<SafetyShareDto> = safetyCheckInUnsupported()
}

private fun safetyCheckInUnsupported(): AppResult<Nothing> = AppResult.Failure(AppError(code = "UNSUPPORTED", message = "Safety check-in isn't available here."))

/** Ktor implementation of [SafetyCheckInApi], composed into `KtorPynapliApiClient` via delegation. */
internal class KtorSafetyCheckInApi(
    private val support: KtorApiSupport,
) : SafetyCheckInApi {
    override suspend fun getSafetyOverview(): AppResult<SafetyOverviewDto> = support.authGet("/v1/me/safety")

    override suspend fun startSafetyShare(request: StartSafetyShareRequestDto): AppResult<SafetyShareDto> = support.authSend(HttpMethod.Post, "/v1/me/safety/share", request)

    override suspend fun safetyCheckIn(request: SafetyCheckInRequestDto): AppResult<SafetyShareDto> = support.authSend(HttpMethod.Post, "/v1/me/safety/share/check-in", request)

    override suspend fun endSafetyShare(): AppResult<SafetyOverviewDto> = support.authDelete("/v1/me/safety/share")

    override suspend fun removeSafetyContact(contactId: String): AppResult<SafetyShareDto> = support.authDelete("/v1/me/safety/share/contacts/$contactId")
}
