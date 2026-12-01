package com.pynapli.shared.network

import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.CurrentTonightSessionDto
import com.pynapli.shared.network.dto.ProposeTonightSessionRequestDto
import com.pynapli.shared.network.dto.ReportTonightVenueClosedRequestDto
import com.pynapli.shared.network.dto.ReportTonightVenueClosedResponseDto
import com.pynapli.shared.network.dto.SuggestTonightVenueRequestDto
import com.pynapli.shared.network.dto.SuggestTonightVenueResponseDto
import com.pynapli.shared.network.dto.TonightCheckInRequestDto
import com.pynapli.shared.network.dto.TonightFeedFiltersDto
import com.pynapli.shared.network.dto.TonightFeedQueryRequestDto
import com.pynapli.shared.network.dto.TonightFeedResponseDto
import com.pynapli.shared.network.dto.TonightSessionDto
import com.pynapli.shared.network.dto.TonightVenueNearbyRequestDto
import com.pynapli.shared.network.dto.TonightVenueNearbyResponseDto
import com.pynapli.shared.network.dto.TonightVenueRosterRequestDto
import com.pynapli.shared.network.dto.UpdateTonightCheckInRequestDto
import io.ktor.http.HttpMethod

/** Ktor implementation of [TonightApi], composed into `KtorPynapliApiClient` via delegation. */
internal class KtorTonightApi(
    private val support: KtorApiSupport,
) : TonightApi {
    override suspend fun getTonightFeed(
        radiusMeters: Int,
        intent: String?,
    ): AppResult<TonightFeedResponseDto> = getTonightFeed(radiusMeters, intent, TonightFeedFiltersDto())

    override suspend fun getTonightFeed(
        radiusMeters: Int,
        intent: String?,
        filters: TonightFeedFiltersDto,
    ): AppResult<TonightFeedResponseDto> = getTonightFeed(radiusMeters, intent, filters, showEveryone = false)

    override suspend fun getTonightFeed(
        radiusMeters: Int,
        intent: String?,
        filters: TonightFeedFiltersDto,
        showEveryone: Boolean,
    ): AppResult<TonightFeedResponseDto> =
        support.authSend(
            HttpMethod.Post,
            "/v1/tonight/feed/query",
            TonightFeedQueryRequestDto(radiusMeters = radiusMeters, intent = intent, filters = filters, showEveryone = showEveryone),
        )

    override suspend fun getCurrentTonightSession(): AppResult<CurrentTonightSessionDto> = support.authGet("/v1/me/tonight/session")

    override suspend fun proposeTonightSession(request: ProposeTonightSessionRequestDto): AppResult<TonightSessionDto> = support.authSend(HttpMethod.Post, "/v1/tonight/sessions", request)

    override suspend fun approveTonightSession(sessionId: String): AppResult<TonightSessionDto> = support.authPost("/v1/tonight/sessions/$sessionId/approve")

    override suspend fun declineTonightSession(sessionId: String): AppResult<TonightSessionDto> = support.authPost("/v1/tonight/sessions/$sessionId/decline")

    override suspend fun endTonightSession(sessionId: String): AppResult<TonightSessionDto> = support.authDelete("/v1/tonight/sessions/$sessionId")

    override suspend fun quickExitTonight(): AppResult<CurrentTonightSessionDto> = support.authPost("/v1/me/tonight/quick-exit")

    override suspend fun nearbyTonightVenues(radiusMeters: Int?): AppResult<TonightVenueNearbyResponseDto> = support.authSend(HttpMethod.Post, "/v1/tonight/venues/nearby", TonightVenueNearbyRequestDto(radiusMeters = radiusMeters))

    override suspend fun suggestTonightVenue(request: SuggestTonightVenueRequestDto): AppResult<SuggestTonightVenueResponseDto> = support.authSend(HttpMethod.Post, "/v1/tonight/venues/suggest", request)

    override suspend fun reportTonightVenueClosed(venueId: String): AppResult<ReportTonightVenueClosedResponseDto> = support.authSend(HttpMethod.Post, "/v1/tonight/venues/report-closed", ReportTonightVenueClosedRequestDto(venueId = venueId))

    // Tonight T4b venue check-in: JSON bodies only, so no venue id ever sits in a URL.
    override suspend fun checkInTonightVenue(request: TonightCheckInRequestDto): AppResult<CurrentTonightSessionDto> = support.authSend(HttpMethod.Post, "/v1/me/tonight/check-in", request)

    override suspend fun checkOutTonightVenue(): AppResult<CurrentTonightSessionDto> = support.authPost("/v1/me/tonight/check-out")

    override suspend fun approveTonightCheckIn(): AppResult<CurrentTonightSessionDto> = support.authPost("/v1/me/tonight/check-in/approve")

    override suspend fun declineTonightCheckIn(): AppResult<CurrentTonightSessionDto> = support.authPost("/v1/me/tonight/check-in/decline")

    override suspend fun updateTonightCheckIn(request: UpdateTonightCheckInRequestDto): AppResult<CurrentTonightSessionDto> = support.authSend(HttpMethod.Patch, "/v1/me/tonight/check-in", request)

    override suspend fun tonightVenueRoster(venueId: String): AppResult<TonightFeedResponseDto> = support.authSend(HttpMethod.Post, "/v1/tonight/venues/here", TonightVenueRosterRequestDto(venueId = venueId))
}
