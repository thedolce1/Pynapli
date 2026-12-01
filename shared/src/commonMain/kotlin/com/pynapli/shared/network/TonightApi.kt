package com.pynapli.shared.network

import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.CurrentTonightSessionDto
import com.pynapli.shared.network.dto.ProposeTonightSessionRequestDto
import com.pynapli.shared.network.dto.ReportTonightVenueClosedResponseDto
import com.pynapli.shared.network.dto.SuggestTonightVenueRequestDto
import com.pynapli.shared.network.dto.SuggestTonightVenueResponseDto
import com.pynapli.shared.network.dto.TonightFeedFiltersDto
import com.pynapli.shared.network.dto.TonightFeedResponseDto
import com.pynapli.shared.network.dto.TonightSessionDto
import com.pynapli.shared.network.dto.TonightVenueNearbyResponseDto

/**
 * Playing-Tonight slice of the API surface, split out of the monolithic [PynapliApiClient]
 * (which now composes the per-feature interfaces). Covers the zone feed and session
 * propose/approve/decline/end. Signatures are unchanged.
 */
interface TonightApi {
    suspend fun getTonightFeed(
        radiusMeters: Int = 50_000,
        intent: String? = null,
    ): AppResult<TonightFeedResponseDto>

    /** Filtered feed; the default ignores filters so test fakes need not implement it. */
    suspend fun getTonightFeed(
        radiusMeters: Int,
        intent: String?,
        filters: TonightFeedFiltersDto,
    ): AppResult<TonightFeedResponseDto> = getTonightFeed(radiusMeters, intent)

    /**
     * Tonight T2: the filtered feed, "Matches you" ([showEveryone] false) or "Everyone". Defaults to
     * the filtered call (which the server answers as "Matches you") so test fakes need not implement it.
     */
    suspend fun getTonightFeed(
        radiusMeters: Int,
        intent: String?,
        filters: TonightFeedFiltersDto,
        showEveryone: Boolean,
    ): AppResult<TonightFeedResponseDto> = getTonightFeed(radiusMeters, intent, filters)

    suspend fun getCurrentTonightSession(): AppResult<CurrentTonightSessionDto>

    suspend fun proposeTonightSession(request: ProposeTonightSessionRequestDto): AppResult<TonightSessionDto>

    suspend fun approveTonightSession(sessionId: String): AppResult<TonightSessionDto>

    suspend fun declineTonightSession(sessionId: String): AppResult<TonightSessionDto>

    suspend fun endTonightSession(sessionId: String): AppResult<TonightSessionDto>

    /**
     * Quick exit: ends whatever session the caller is in, at once (TRUST_AND_SAFETY_SPEC "Safety
     * check-in"). Defaults to a failure so test fakes need not implement it.
     */
    suspend fun quickExitTonight(): AppResult<CurrentTonightSessionDto> =
        AppResult.Failure(
            com.pynapli.shared.core.result
                .AppError(code = "UNSUPPORTED", message = "Quick exit isn't available here."),
        )

    /**
     * Tonight venues near the viewer's own cell (T4a, PLAYING_TONIGHT_SPEC "Venue check-in (T4)").
     * Defaults to a failure so test fakes need not implement it.
     */
    suspend fun nearbyTonightVenues(radiusMeters: Int? = null): AppResult<TonightVenueNearbyResponseDto> = tonightVenuesUnsupported()

    /** Suggests a venue by name and city (no coordinates). */
    suspend fun suggestTonightVenue(request: SuggestTonightVenueRequestDto): AppResult<SuggestTonightVenueResponseDto> = tonightVenuesUnsupported()

    /** Reports that a venue has closed; the same answer whether or not it was a repeat. */
    suspend fun reportTonightVenueClosed(venueId: String): AppResult<ReportTonightVenueClosedResponseDto> = tonightVenuesUnsupported()
}

private fun tonightVenuesUnsupported(): AppResult.Failure =
    AppResult.Failure(
        com.pynapli.shared.core.result
            .AppError(code = "UNSUPPORTED", message = "Venues aren't available here."),
    )
