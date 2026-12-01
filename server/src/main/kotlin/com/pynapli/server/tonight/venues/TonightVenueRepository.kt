package com.pynapli.server.tonight.venues

import java.time.Instant
import java.util.UUID

/** Storage for the Tonight venue directory. Services enforce every rule; this only reads and writes. */
internal interface TonightVenueRepository {
    /**
     * Active venues within [radiusMeters] (cell to cell) of [userId]'s own discovery cell (the Travel
     * point while travelling), nearest first. Empty when the member has no location.
     */
    suspend fun nearby(
        userId: UUID,
        radiusMeters: Int,
        limit: Int,
    ): List<NearbyTonightVenueRow>

    suspend fun byId(id: UUID): TonightVenueRecord?

    // OSM dataset.
    suspend fun loadedDatasetVersion(): String?

    /**
     * Upserts the OSM dataset (never replaces): new elements are `pending_review`; a changed name or
     * point updates the venue, sets `osm_changed_at` and sends an active venue back to review; elements
     * gone from a non-empty dataset get `osm_missing_at`. Admin decisions otherwise survive. Records
     * [version].
     */
    suspend fun upsertOsmDataset(
        version: String,
        rows: List<TonightVenueDatasetRow>,
        now: Instant,
    ): TonightVenueUpsertSummary

    // Admin.
    suspend fun list(
        status: String?,
        flaggedOnly: Boolean,
        limit: Int,
    ): List<TonightVenueRecord>

    /** Moves a venue in [from] to [to], clearing its closure reports and flags, with an audit row. */
    suspend fun transition(
        id: UUID,
        from: Set<String>,
        to: String,
        auditAction: String,
        decision: TonightVenueDecision,
    ): TonightVenueTransition

    suspend fun edit(
        id: UUID,
        edit: TonightVenueEdit,
        decision: TonightVenueDecision,
    ): TonightVenueTransition

    // Suggestions.
    suspend fun insertSuggestion(suggestion: NewTonightVenueSuggestion): TonightVenueSuggestionRecord

    suspend fun suggestionById(id: UUID): TonightVenueSuggestionRecord?

    suspend fun listSuggestions(
        status: String,
        limit: Int,
    ): List<TonightVenueSuggestionRecord>

    /** Creates [venue] (active) from a pending suggestion; the suggester is dropped. */
    suspend fun approveSuggestion(
        id: UUID,
        venue: NewAdminTonightVenue,
        decision: TonightVenueDecision,
    ): TonightVenueSuggestionTransition

    /** Rejects a pending suggestion; the suggester is dropped. */
    suspend fun rejectSuggestion(
        id: UUID,
        decision: TonightVenueDecision,
    ): TonightVenueSuggestionTransition

    // Closure reports.
    suspend fun recordClosureReport(
        venueId: UUID,
        reporterToken: String,
        threshold: Int,
        now: Instant,
    ): TonightVenueClosureOutcome
}
