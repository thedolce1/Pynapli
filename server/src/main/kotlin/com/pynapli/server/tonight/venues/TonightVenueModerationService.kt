package com.pynapli.server.tonight.venues

import com.pynapli.server.moderation.ModerationException
import com.pynapli.shared.network.dto.TonightVenueKinds
import kotlinx.serialization.Serializable
import java.time.Clock
import java.time.Instant
import java.util.Base64
import java.util.UUID

/**
 * Admin side of the Tonight venue directory (T4a): review imported OSM venues, add venues from member
 * suggestions, edit, close and reopen. Operator-level (venues are public business data). Every
 * decision needs a reason and writes an `admin_audit_log` row in the same transaction; deciding a
 * suggestion drops its author.
 */
class TonightVenueModerationService internal constructor(
    private val repository: TonightVenueRepository,
    private val clock: Clock = Clock.systemUTC(),
) {
    /**
     * One page of venues. `flagged=true`: venues flagged for review (closure reports, OSM change or
     * absence), most recently flagged first; otherwise oldest first. `after` is the previous page's
     * `nextCursor`.
     */
    suspend fun list(
        statusText: String?,
        flaggedText: String?,
        limitText: String?,
        afterText: String? = null,
    ): AdminTonightVenueListDto {
        val status = statusText?.trim()?.takeIf { it.isNotEmpty() }
        if (status != null && status !in TonightVenueRules.STATUSES) throw ModerationException("INVALID_TONIGHT_VENUE_STATUS")
        val flagged = flaggedText?.trim()?.equals("true", ignoreCase = true) == true
        val limit = limit(limitText)
        val after = afterText?.trim()?.takeIf { it.isNotEmpty() }?.let(::decodeCursor)
        val rows = repository.list(status, flagged, after, limit + 1)
        val page = rows.take(limit)
        val next =
            if (rows.size > limit) {
                page.last().let { last -> encodeCursor(if (flagged) last.flaggedAt ?: last.createdAt else last.createdAt, last.id) }
            } else {
                null
            }
        return AdminTonightVenueListDto(items = page.map { it.toAdminDto() }, nextCursor = next)
    }

    /** Approving makes a venue visible to members: the admin must confirm it is a public business. */
    suspend fun approve(
        idText: String?,
        request: AdminTonightVenueApproveRequestDto?,
        actorId: String,
        reason: String?,
    ): AdminTonightVenueDto {
        if (request?.confirmedPublicBusiness != true) throw ModerationException(PUBLIC_BUSINESS_REQUIRED)
        return transition(
            idText,
            from = setOf(TonightVenueRules.STATUS_PENDING_REVIEW, TonightVenueRules.STATUS_ACTIVE),
            to = TonightVenueRules.STATUS_ACTIVE,
            auditAction = "tonight_venue.approve",
            actorId = actorId,
            reason = reason,
        )
    }

    suspend fun reject(
        idText: String?,
        actorId: String,
        reason: String?,
    ): AdminTonightVenueDto =
        transition(
            idText,
            from = setOf(TonightVenueRules.STATUS_PENDING_REVIEW),
            to = TonightVenueRules.STATUS_REJECTED,
            auditAction = "tonight_venue.reject",
            actorId = actorId,
            reason = reason,
        )

    suspend fun close(
        idText: String?,
        actorId: String,
        reason: String?,
    ): AdminTonightVenueDto =
        transition(
            idText,
            from = setOf(TonightVenueRules.STATUS_PENDING_REVIEW, TonightVenueRules.STATUS_ACTIVE),
            to = TonightVenueRules.STATUS_CLOSED,
            auditAction = "tonight_venue.close",
            actorId = actorId,
            reason = reason,
        )

    suspend fun reopen(
        idText: String?,
        actorId: String,
        reason: String?,
    ): AdminTonightVenueDto =
        transition(
            idText,
            from = setOf(TonightVenueRules.STATUS_CLOSED, TonightVenueRules.STATUS_REJECTED),
            to = TonightVenueRules.STATUS_ACTIVE,
            auditAction = "tonight_venue.reopen",
            actorId = actorId,
            reason = reason,
        )

    suspend fun edit(
        idText: String?,
        request: AdminTonightVenueEditRequestDto?,
        actorId: String,
        reason: String?,
    ): AdminTonightVenueDto {
        val id = venueId(idText)
        val body = request ?: throw ModerationException("INVALID_TONIGHT_VENUE")
        val edit =
            TonightVenueEdit(
                name = body.name?.let(::venueName),
                kind = body.kind?.let(::venueKind),
                latitude = body.latitude?.also { if (it !in -90.0..90.0) throw ModerationException("INVALID_TONIGHT_VENUE") },
                longitude = body.longitude?.also { if (it !in -180.0..180.0) throw ModerationException("INVALID_TONIGHT_VENUE") },
                cityName =
                    body.cityName
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?.take(TonightVenueRules.MAX_VENUE_NAME_LENGTH),
                countryCode = body.countryCode?.let(::countryCode),
            )
        if ((edit.latitude == null) != (edit.longitude == null)) throw ModerationException("INVALID_TONIGHT_VENUE")
        if (edit == TonightVenueEdit()) throw ModerationException("INVALID_TONIGHT_VENUE")
        return repository.edit(id, edit, decision(actorId, reason)).toDtoOrThrow()
    }

    suspend fun listSuggestions(
        statusText: String?,
        limitText: String?,
    ): AdminTonightVenueSuggestionListDto {
        val status = statusText?.trim()?.takeIf { it.isNotEmpty() } ?: TonightVenueRules.SUGGESTION_PENDING
        if (status !in TonightVenueRules.SUGGESTION_STATUSES) throw ModerationException("INVALID_TONIGHT_VENUE_STATUS")
        return AdminTonightVenueSuggestionListDto(items = repository.listSuggestions(status, limit(limitText)).map { it.toAdminDto() })
    }

    /** Creates an active venue from a pending suggestion. The admin places it: members never send a point. */
    suspend fun approveSuggestion(
        idText: String?,
        request: AdminTonightVenueSuggestionApproveRequestDto?,
        actorId: String,
        reason: String?,
    ): AdminTonightVenueSuggestionDecisionDto {
        val id = suggestionId(idText)
        val body = request ?: throw ModerationException("INVALID_TONIGHT_VENUE")
        // A public business only, never a private home or a house party (founder 2026-11-30).
        if (!body.confirmedPublicBusiness) throw ModerationException(PUBLIC_BUSINESS_REQUIRED)
        if (body.latitude !in -90.0..90.0 || body.longitude !in -180.0..180.0) throw ModerationException("INVALID_TONIGHT_VENUE")
        val decision = decision(actorId, reason)
        val pending = repository.suggestionById(id) ?: throw ModerationException("TONIGHT_VENUE_SUGGESTION_NOT_FOUND")
        val venue =
            NewAdminTonightVenue(
                id = UUID.randomUUID(),
                name = venueName(body.name ?: pending.name),
                kind = venueKind(body.kind ?: pending.kind),
                latitude = body.latitude,
                longitude = body.longitude,
                cityName =
                    body.cityName
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?.take(TonightVenueRules.MAX_VENUE_NAME_LENGTH),
                countryCode = body.countryCode?.let(::countryCode),
            )
        return when (val outcome = repository.approveSuggestion(id, venue, decision)) {
            is TonightVenueSuggestionTransition.Done ->
                AdminTonightVenueSuggestionDecisionDto(suggestion = outcome.suggestion.toAdminDto(), venue = outcome.venue?.toAdminDto())
            TonightVenueSuggestionTransition.NotFound -> throw ModerationException("TONIGHT_VENUE_SUGGESTION_NOT_FOUND")
            TonightVenueSuggestionTransition.NotPending -> throw ModerationException("TONIGHT_VENUE_SUGGESTION_NOT_PENDING")
        }
    }

    suspend fun rejectSuggestion(
        idText: String?,
        actorId: String,
        reason: String?,
    ): AdminTonightVenueSuggestionDecisionDto {
        val id = suggestionId(idText)
        return when (val outcome = repository.rejectSuggestion(id, decision(actorId, reason))) {
            is TonightVenueSuggestionTransition.Done -> AdminTonightVenueSuggestionDecisionDto(suggestion = outcome.suggestion.toAdminDto(), venue = null)
            TonightVenueSuggestionTransition.NotFound -> throw ModerationException("TONIGHT_VENUE_SUGGESTION_NOT_FOUND")
            TonightVenueSuggestionTransition.NotPending -> throw ModerationException("TONIGHT_VENUE_SUGGESTION_NOT_PENDING")
        }
    }

    private suspend fun transition(
        idText: String?,
        from: Set<String>,
        to: String,
        auditAction: String,
        actorId: String,
        reason: String?,
    ): AdminTonightVenueDto {
        val id = venueId(idText)
        return repository.transition(id, from, to, auditAction, decision(actorId, reason)).toDtoOrThrow()
    }

    private fun TonightVenueTransition.toDtoOrThrow(): AdminTonightVenueDto =
        when (this) {
            is TonightVenueTransition.Done -> venue.toAdminDto()
            TonightVenueTransition.NotFound -> throw ModerationException("TONIGHT_VENUE_NOT_FOUND")
            is TonightVenueTransition.Conflict -> throw ModerationException("TONIGHT_VENUE_STATE_CONFLICT")
        }

    private fun decision(
        actorId: String,
        reason: String?,
    ): TonightVenueDecision {
        val cleaned = reason?.trim()?.takeIf { it.isNotEmpty() } ?: throw ModerationException("MODERATION_REASON_REQUIRED")
        if (cleaned.length > TonightVenueRules.MAX_REASON_LENGTH) throw ModerationException("MODERATION_REASON_TOO_LONG")
        return TonightVenueDecision(actorId = actorId, reason = cleaned, now = clock.instant())
    }

    private fun venueId(text: String?): UUID = text?.trim()?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: throw ModerationException("INVALID_ID")

    private fun suggestionId(text: String?): UUID = venueId(text)

    private fun venueName(text: String): String {
        val name = text.trim()
        if (name.isEmpty() || name.length > TonightVenueRules.MAX_VENUE_NAME_LENGTH) throw ModerationException("INVALID_TONIGHT_VENUE")
        return name
    }

    private fun venueKind(text: String): String {
        val kind = text.trim()
        if (kind !in TonightVenueKinds.ALL) throw ModerationException("INVALID_TONIGHT_VENUE")
        return kind
    }

    private fun countryCode(text: String): String {
        val code = text.trim().uppercase()
        if (!COUNTRY_CODE.matches(code)) throw ModerationException("INVALID_TONIGHT_VENUE")
        return code
    }

    private fun limit(text: String?): Int {
        val limit = text?.let { it.toIntOrNull() ?: throw ModerationException("INVALID_REVIEW_LIMIT") } ?: DEFAULT_LIMIT
        if (limit !in 1..MAX_LIMIT) throw ModerationException("INVALID_REVIEW_LIMIT")
        return limit
    }

    private fun encodeCursor(
        at: Instant,
        id: UUID,
    ): String = Base64.getUrlEncoder().withoutPadding().encodeToString("$at|$id".toByteArray(Charsets.UTF_8))

    private fun decodeCursor(cursor: String): TonightVenueListCursor =
        runCatching {
            val (at, id) = String(Base64.getUrlDecoder().decode(cursor), Charsets.UTF_8).split('|', limit = 2)
            TonightVenueListCursor(Instant.parse(at), UUID.fromString(id))
        }.getOrElse { throw ModerationException("INVALID_REVIEW_CURSOR") }

    private companion object {
        const val DEFAULT_LIMIT = 50
        const val MAX_LIMIT = 200
        const val PUBLIC_BUSINESS_REQUIRED = "TONIGHT_VENUE_PUBLIC_BUSINESS_REQUIRED"
        val COUNTRY_CODE = Regex("[A-Z]{2}")
    }
}

internal fun TonightVenueRecord.toAdminDto(): AdminTonightVenueDto =
    AdminTonightVenueDto(
        id = id.toString(),
        source = source,
        osmType = osmType,
        osmId = osmId,
        name = name,
        kind = kind,
        cityName = cityName,
        countryCode = countryCode,
        latitude = latitude,
        longitude = longitude,
        status = status,
        closedReportCount = closedReportCount,
        closureFlaggedAt = closureFlaggedAt?.toString(),
        osmChangedAt = osmChangedAt?.toString(),
        osmMissingAt = osmMissingAt?.toString(),
        flaggedAt = flaggedAt?.toString(),
        osmName = osmName,
        osmLatitude = osmLatitude,
        osmLongitude = osmLongitude,
        reviewedByActor = reviewedByActor,
        reviewedAt = reviewedAt?.toString(),
        createdAt = createdAt.toString(),
        updatedAt = updatedAt.toString(),
    )

// The suggester is never shown, even while pending: the admin reviews a business, not a member.
internal fun TonightVenueSuggestionRecord.toAdminDto(): AdminTonightVenueSuggestionDto =
    AdminTonightVenueSuggestionDto(
        id = id.toString(),
        name = name,
        cityPlaceId = cityPlaceId,
        cityName = cityName,
        countryCode = countryCode,
        kind = kind,
        website = website,
        osmUrl = osmUrl,
        note = note,
        status = status,
        createdAt = createdAt.toString(),
        decidedAt = decidedAt?.toString(),
        resultingVenueId = resultingVenueId?.toString(),
    )

@Serializable
data class AdminTonightVenueDto(
    val id: String,
    val source: String,
    val osmType: String? = null,
    val osmId: Long? = null,
    val name: String,
    val kind: String,
    val cityName: String? = null,
    val countryCode: String? = null,
    val latitude: Double,
    val longitude: Double,
    val status: String,
    val closedReportCount: Int,
    val closureFlaggedAt: String? = null,
    val osmChangedAt: String? = null,
    val osmMissingAt: String? = null,
    // The latest flag time (closure reports, OSM change or absence); null when not flagged.
    val flaggedAt: String? = null,
    // What OSM now says, beside the live values above: apply a change by editing the venue.
    val osmName: String? = null,
    val osmLatitude: Double? = null,
    val osmLongitude: Double? = null,
    val reviewedByActor: String? = null,
    val reviewedAt: String? = null,
    val createdAt: String,
    val updatedAt: String,
)

@Serializable
data class AdminTonightVenueListDto(
    val items: List<AdminTonightVenueDto>,
    // Pass as `after` for the next page; null on the last page.
    val nextCursor: String? = null,
)

/** Approving makes a venue visible to members: the admin confirms it is a public business. */
@Serializable
data class AdminTonightVenueApproveRequestDto(
    val confirmedPublicBusiness: Boolean = false,
)

@Serializable
data class AdminTonightVenueEditRequestDto(
    val name: String? = null,
    val kind: String? = null,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val cityName: String? = null,
    val countryCode: String? = null,
)

@Serializable
data class AdminTonightVenueSuggestionDto(
    val id: String,
    val name: String,
    val cityPlaceId: String,
    val cityName: String? = null,
    val countryCode: String? = null,
    val kind: String,
    val website: String? = null,
    val osmUrl: String? = null,
    val note: String? = null,
    val status: String,
    val createdAt: String,
    val decidedAt: String? = null,
    val resultingVenueId: String? = null,
)

@Serializable
data class AdminTonightVenueSuggestionListDto(
    val items: List<AdminTonightVenueSuggestionDto>,
)

/** The admin places the venue; name and kind default to the suggestion's. */
@Serializable
data class AdminTonightVenueSuggestionApproveRequestDto(
    val latitude: Double,
    val longitude: Double,
    // Required true: a public business, never a private home or a house party.
    val confirmedPublicBusiness: Boolean = false,
    val name: String? = null,
    val kind: String? = null,
    val cityName: String? = null,
    val countryCode: String? = null,
)

@Serializable
data class AdminTonightVenueSuggestionDecisionDto(
    val suggestion: AdminTonightVenueSuggestionDto,
    val venue: AdminTonightVenueDto? = null,
)
