package com.pynapli.shared.network

import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.AgeVerificationRequirementsDto
import com.pynapli.shared.network.dto.AgeVerificationStatusDto
import com.pynapli.shared.network.dto.CreatePhotoVerificationUploadRequestDto
import com.pynapli.shared.network.dto.PhotoVerificationStatusDto
import com.pynapli.shared.network.dto.PhotoVerificationUploadSlotDto
import com.pynapli.shared.network.dto.StartAgeVerificationRequestDto
import com.pynapli.shared.network.dto.SubmitPhotoVerificationRequestDto
import io.ktor.client.request.get
import io.ktor.http.HttpMethod

/** Ktor implementation of [VerificationApi], composed into `KtorPynapliApiClient` via delegation. */
internal class KtorVerificationApi(
    private val support: KtorApiSupport,
) : VerificationApi {
    override suspend fun getAgeVerificationRequirements(): AppResult<AgeVerificationRequirementsDto> = support.authGet("/v1/verification/requirements")

    override suspend fun getAgeVerificationStatus(): AppResult<AgeVerificationStatusDto> = support.authGet("/v1/verification/status")

    override suspend fun startAgeVerification(
        request: StartAgeVerificationRequestDto,
    ): AppResult<AgeVerificationStatusDto> = support.authSend(HttpMethod.Post, "/v1/verification/start", request)

    override suspend fun getPhotoVerificationStatus(couple: Boolean): AppResult<PhotoVerificationStatusDto> = support.authGet(photoBase(couple))

    override suspend fun requestPhotoVerificationChallenge(couple: Boolean): AppResult<PhotoVerificationStatusDto> =
        support.authPost("${photoBase(couple)}/challenge")

    override suspend fun createPhotoVerificationUpload(
        request: CreatePhotoVerificationUploadRequestDto,
        couple: Boolean,
    ): AppResult<PhotoVerificationUploadSlotDto> = support.authSend(HttpMethod.Post, "${photoBase(couple)}/uploads", request)

    override suspend fun submitPhotoVerification(
        request: SubmitPhotoVerificationRequestDto,
        couple: Boolean,
    ): AppResult<PhotoVerificationStatusDto> = support.authSend(HttpMethod.Post, "${photoBase(couple)}/submit", request)

    // RT-5 D1: the joint couple selfie shares the flow and DTOs, under its own path.
    private fun photoBase(couple: Boolean): String = if (couple) "/v1/verification/couple" else "/v1/verification/photo"
}
