package com.pynapli.app.boost

import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.PynapliApiClient
import com.pynapli.shared.network.dto.BoostActivationDto
import com.pynapli.shared.network.dto.PremiumInventoryType

/** The Grid's Boost control: the balance, the running Boost, and turning one on. The server decides all of it. */
interface BoostRepository {
    suspend fun loadStatus(): AppResult<BoostStatus>

    /** Spends one Boost (POST /v1/boosts); answers the running Boost without spending another if one is on. */
    suspend fun activate(): AppResult<BoostActivationDto>
}

/** How many Boosts the viewer can spend and, while one runs, when it ends (ISO-8601). */
data class BoostStatus(
    val available: Int,
    val activeEndsAt: String?,
)

class ApiBoostRepository(
    private val apiClient: PynapliApiClient,
) : BoostRepository {
    override suspend fun loadStatus(): AppResult<BoostStatus> =
        when (val result = apiClient.getSubscriptionInventory()) {
            is AppResult.Success ->
                AppResult.Success(
                    BoostStatus(
                        available =
                            result.value.balances
                                .firstOrNull { it.inventoryType == PremiumInventoryType.BOOST }
                                ?.quantity ?: 0,
                        activeEndsAt = result.value.activeBoostEndsAt,
                    ),
                )
            is AppResult.Failure -> result
        }

    override suspend fun activate(): AppResult<BoostActivationDto> = apiClient.activateBoost()
}
