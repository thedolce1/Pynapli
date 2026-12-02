package com.pynapli.shared.network

import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.MeDto
import com.pynapli.shared.network.dto.PublicProfileDto
import com.pynapli.shared.network.dto.UpdateDiscoverySettingsRequestDto
import com.pynapli.shared.network.dto.UpdateProfileRequestDto

/**
 * Profile slice of the API surface, split out of the monolithic [PynapliApiClient]
 * (which now composes the per-feature interfaces). Covers the current user (`me`),
 * profile + discovery-settings updates, and public profile lookup. Signatures are unchanged.
 */
interface ProfileApi {
    suspend fun getMe(): AppResult<MeDto>

    suspend fun updateProfile(request: UpdateProfileRequestDto): AppResult<MeDto>

    suspend fun updateDiscoverySettings(request: UpdateDiscoverySettingsRequestDto): AppResult<MeDto>

    suspend fun getPublicProfile(userId: String): AppResult<PublicProfileDto>

    /**
     * The same profile, opened from Swipe: it does not count as a visit (no Viewed Me row, founder
     * decision 2026-12-01). The server honours it only for someone recently dealt to the viewer.
     * Defaults to [getPublicProfile] so test fakes need nothing.
     */
    suspend fun getPublicProfileFromSwipe(userId: String): AppResult<PublicProfileDto> = getPublicProfile(userId)
}
