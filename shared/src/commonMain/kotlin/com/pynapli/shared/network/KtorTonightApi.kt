package com.pynapli.shared.network

import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.CurrentTonightSessionDto
import com.pynapli.shared.network.dto.ProposeTonightSessionRequestDto
import com.pynapli.shared.network.dto.ReportTonightVenueClosedRequestDto
import com.pynapli.shared.network.dto.ReportTonightVenueClosedResponseDto
import com.pynapli.shared.network.dto.SuggestTonightVenueRequestDto
import com.pynapli.shared.network.dto.SuggestTonightVenueResponseDto
import com.pynapli.shared.network.dto.TonightFeedFiltersDto
import com.pynapli.shared.network.dto.TonightFeedQueryRequestDto
import com.pynapli.shared.network.dto.TonightFeedResponseDto
import com.pynapli.shared.network.dto.TonightSessionDto
import com.pynapli.shared.network.dto.TonightVenueNearbyRequestDto
import com.pynapli.shared.network.dto.TonightVenueNearbyResponseDto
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

    override suspend fun nearbyTonightVenues(radiusMeters: Int?): AppResult<TonightVenueNearbyResponseDto> =
        support.authSend(HttpMethod.Post, "/v1/tonight/venues/nearby", TonightVenueNearbyRequestDto(radiusMeters = radiusMeters))

    override suspend fun suggestTonightVenue(request: SuggestTonightVenueRequestDto): AppResult<SuggestTonightVenueResponseDto> =
        support.authSend(HttpMethod.Post, "/v1/tonight/venues/suggest", request)

    override suspend fun reportTonightVenueClosed(venueId: String): AppResult<ReportTonightVenueClosedResponseDto> =
        support.authSend(HttpMethod.Post, "/v1/tonight/venues/report-closed", ReportTonightVenueClosedRequestDto(venueId = venueId))
}
