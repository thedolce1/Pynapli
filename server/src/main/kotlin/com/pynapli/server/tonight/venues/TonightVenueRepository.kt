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
     * Upserts the OSM dataset (never replaces, never overwrites the live name/point/city), under a
     * transaction lock so two instances booting together load it once. Null when [version] was already
     * loaded (checked again under the lock). See TonightVenueDatasetLoader for the rules.
     */
    suspend fun upsertOsmDataset(
        version: String,
        rows: List<TonightVenueDatasetRow>,
        now: Instant,
    ): TonightVenueUpsertSummary?

    // Admin.

    /**
     * One page of venues. [flaggedOnly]: flagged venues, most recently flagged first, keyed by
     * (flag time, id); otherwise oldest first, keyed by (created_at, id). [after] continues a page.
     */
    suspend fun list(
        status: String?,
        flaggedOnly: Boolean,
        after: TonightVenueListCursor?,
        limit: Int,
    ): List<TonightVenueRecord>

    /** Moves a venue in [from] to [to], clearing its flags and closure reports, with an audit row. */
    suspend fun transition(
        id: UUID,
        from: Set<String>,
        to: String,
        auditAction: String,
        decision: TonightVenueDecision,
    ): TonightVenueTransition

    /** Applies an edit; an edit is a decision too, so it clears the flags and closure reports. */
    suspend fun edit(
        id: UUID,
        edit: TonightVenueEdit,
        decision: TonightVenueDecision,
    ): TonightVenueTransition

    // Suggestions.
    suspend fun insertSuggestion(suggestion: NewTonightVenueSuggestion): TonightVenueSuggestionRecord

    suspend fun suggestionById(id: UUID): TonightVenueSuggestionRecord?

    /** Suggestions still naming [userId] created since [since] (the database backstop). */
    suspend fun countSuggestionsSince(
        userId: UUID,
        since: Instant,
    ): Int

    suspend fun listSuggestions(
        status: String,
        limit: Int,
    ): List<TonightVenueSuggestionRecord>

    /** Creates [venue] (active) from a pending suggestion; author, note, website and OSM link dropped. */
    suspend fun approveSuggestion(
        id: UUID,
        venue: NewAdminTonightVenue,
        decision: TonightVenueDecision,
    ): TonightVenueSuggestionTransition

    /** Rejects a pending suggestion; author, note, website and OSM link dropped. */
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

    /** Deletes report tokens stored before [before], decrementing each venue's count. Returns tokens deleted. */
    suspend fun purgeClosureReports(before: Instant): Int
}
