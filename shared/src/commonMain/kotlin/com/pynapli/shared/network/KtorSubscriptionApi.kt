package com.pynapli.shared.network

import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.BoostActivationDto
import com.pynapli.shared.network.dto.StorePurchaseResponseDto
import com.pynapli.shared.network.dto.SubmitDevStorePurchaseRequestDto
import com.pynapli.shared.network.dto.SubmitPlayStoreSubscriptionPurchaseRequestDto
import com.pynapli.shared.network.dto.SubscriptionEntitlementDto
import com.pynapli.shared.network.dto.SubscriptionInventoryResponseDto
import com.pynapli.shared.network.dto.SubscriptionPurchaseSyncResponseDto
import io.ktor.client.request.get
import io.ktor.http.HttpMethod
import io.ktor.http.encodeURLPathPart

/** Ktor implementation of [SubscriptionApi], composed into `KtorPynapliApiClient` via delegation. */
internal class KtorSubscriptionApi(
    private val support: KtorApiSupport,
) : SubscriptionApi {
    override suspend fun getSubscriptionEntitlement(): AppResult<SubscriptionEntitlementDto> = support.authGet("/v1/subscriptions/entitlement")

    override suspend fun getSubscriptionInventory(): AppResult<SubscriptionInventoryResponseDto> = support.authGet("/v1/subscriptions/inventory")

    override suspend fun submitPlayStoreSubscriptionPurchase(
        request: SubmitPlayStoreSubscriptionPurchaseRequestDto,
    ): AppResult<SubscriptionPurchaseSyncResponseDto> = support.authSend(HttpMethod.Post, "/v1/subscriptions/play-store/purchases", request)

    override suspend fun submitDevStorePurchase(request: SubmitDevStorePurchaseRequestDto): AppResult<StorePurchaseResponseDto> = support.authSend(HttpMethod.Post, "/v1/subscriptions/dev/purchases", request)

    override suspend fun activateBoost(): AppResult<BoostActivationDto> = support.authPost("/v1/boosts")

    override suspend fun getLatestBoostReport(): AppResult<com.pynapli.shared.network.dto.BoostReportDto> = support.authGet("/v1/boosts/latest/report")

    override suspend fun markBoostReportSeen(activationId: String): AppResult<com.pynapli.shared.network.dto.BoostReportDto> = support.authPost("/v1/boosts/${activationId.encodeURLPathPart()}/report/seen")

    override suspend fun submitPlayStoreProductPurchase(
        request: com.pynapli.shared.network.dto.SubmitPlayStoreProductPurchaseRequestDto,
    ): AppResult<com.pynapli.shared.network.dto.StorePurchaseResponseDto> = support.authSend(HttpMethod.Post, "/v1/store/play-store/purchases/one-time", request)
}
