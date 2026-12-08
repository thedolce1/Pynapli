package com.pynapli.server.tonight.venues

import com.pynapli.server.db.inTransaction
import com.pynapli.server.db.lockForTransaction
import com.pynapli.server.db.withConnection
import com.pynapli.server.distance.CoarseLocation
import com.pynapli.server.moderation.insertAdminAuditLog
import com.pynapli.server.tonight.JdbcTonightFeedRepository
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.sql.DataSource
import kotlin.math.abs

internal class JdbcTonightVenueRepository(
    private val dataSource: DataSource,
) : TonightVenueRepository {
    override suspend fun nearby(
        userId: UUID,
        radiusMeters: Int,
        limit: Int,
    ): List<NearbyTonightVenueRow> =
        dataSource.withConnection { connection ->
            connection.prepareStatement(NEARBY_SQL).use { statement ->
                statement.setObject(1, userId)
                statement.setDouble(2, radiusMeters + CoarseLocation.CELL_PAD_METERS)
                statement.setDouble(3, radiusMeters.toDouble())
                statement.setInt(4, limit)
                statement.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                NearbyTonightVenueRow(
                                    id = rs.getObject("id", UUID::class.java),
                                    name = rs.getString("name"),
                                    kind = rs.getString("kind"),
                                    cityName = rs.getString("city_name"),
                                    cellDistanceMeters = rs.getDouble("cell_distance_m"),
                                ),
                            )
                        }
                    }
                }
            }
        }

    override suspend fun byId(id: UUID): TonightVenueRecord? = dataSource.withConnection { connection -> connection.venueById(id, forUpdate = false) }

    override suspend fun loadedDatasetVersion(): String? = dataSource.withConnection { connection -> connection.datasetState()?.version }

    override suspend fun upsertOsmDataset(
        version: String,
        rows: List<TonightVenueDatasetRow>,
        now: Instant,
    ): TonightVenueUpsertSummary? =
        dataSource.withConnection { connection ->
            connection.inTransaction {
                // Two instances booting together: the second waits here, then sees the version loaded.
                connection.lockForTransaction(LOAD_LOCK_NAMESPACE, LOAD_LOCK_KEY)
                val previous = connection.datasetState()
                if (previous?.version == version) return@inTransaction null
                val existing = existingOsmVenues(connection)
                // Last row wins for a repeated element.
                val dataset = LinkedHashMap<Pair<String, Long>, TonightVenueDatasetRow>()
                rows.forEach { dataset[it.osmType to it.osmId] = it }
                var inserted = 0
                var changed = 0
                var nudged = 0
                var reappeared = 0
                val seen = mutableListOf<UUID>()
                dataset.values.forEach { row ->
                    val current = existing[row.osmType to row.osmId]
                    if (current == null) {
                        inserted += insertOsmVenue(connection, row, now)
                        return@forEach
                    }
                    seen += current.id
                    if (current.osmMissingAt != null) reappeared++
                    if (current.differsFrom(row)) {
                        val significant =
                            current.osmName != row.name ||
                                current.osmLatitude == null ||
                                current.osmLongitude == null ||
                                connection.distanceMeters(current.osmLatitude, current.osmLongitude, row.latitude, row.longitude) >
                                TonightVenueRules.OSM_REVIEW_MOVE_METERS
                        updateOsmValues(connection, current, row, significant, now)
                        if (significant) changed++ else nudged++
                    } else if (current.osmMissingAt != null) {
                        setMissing(connection, current.id, null, now)
                    }
                }
                // An empty dataset says nothing about any venue: what was in the previous load counts as
                // still seen (so the next real dataset still flags a drop-out), what had already dropped
                // out stays out (so an answered absence is not raised again).
                val previousAt = previous?.loadedAt
                val stillSeen =
                    if (dataset.isNotEmpty()) {
                        seen
                    } else {
                        existing.values
                            .filter { venue -> previousAt != null && venue.osmLastSeenAt != null && !venue.osmLastSeenAt.isBefore(previousAt) }
                            .map { it.id }
                    }
                markSeen(connection, stillSeen, now)
                // Flagged missing only on the load it first drops out of (it was in the previous load).
                // An admin decision clears the flag; it is not raised again until the venue reappears
                // and drops out once more. An empty dataset is a failed export: nothing is flagged.
                var missing = 0
                val previousLoadedAt = previous?.loadedAt
                if (dataset.isNotEmpty() && previousLoadedAt != null) {
                    existing.values
                        .filter { venue ->
                            (venue.osmType to venue.osmId) !in dataset &&
                                venue.osmMissingAt == null &&
                                venue.osmLastSeenAt != null &&
                                !venue.osmLastSeenAt.isBefore(previousLoadedAt)
                        }.forEach { venue ->
                            setMissing(connection, venue.id, now, now)
                            missing++
                        }
                }
                connection
                    .prepareStatement(
                        """
                        INSERT INTO tonight_venues_dataset (singleton, version, loaded_at)
                        VALUES (TRUE, ?, ?)
                        ON CONFLICT (singleton) DO UPDATE SET version = EXCLUDED.version, loaded_at = EXCLUDED.loaded_at
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setString(1, version)
                        statement.setTimestamp(2, Timestamp.from(now))
                        statement.executeUpdate()
                    }
                TonightVenueUpsertSummary(inserted = inserted, changed = changed, nudged = nudged, missing = missing, reappeared = reappeared)
            }
        }

    override suspend fun list(
        status: String?,
        flaggedOnly: Boolean,
        after: TonightVenueListCursor?,
        limit: Int,
    ): List<TonightVenueRecord> =
        dataSource.withConnection { connection ->
            val conditions =
                buildList {
                    if (status != null) add("status = ?")
                    if (flaggedOnly) add("$FLAG_TIME_SQL IS NOT NULL")
                    if (after != null) add(if (flaggedOnly) "($FLAG_TIME_SQL, id) < (?, ?)" else "(created_at, id) > (?, ?)")
                }
            val where = if (conditions.isEmpty()) "" else "WHERE " + conditions.joinToString(" AND ")
            val order = if (flaggedOnly) "ORDER BY $FLAG_TIME_SQL DESC, id DESC" else "ORDER BY created_at ASC, id ASC"
            connection
                .prepareStatement("SELECT $VENUE_COLUMNS FROM tonight_venues $where $order LIMIT ?")
                .use { statement ->
                    var index = 1
                    if (status != null) statement.setString(index++, status)
                    if (after != null) {
                        statement.setTimestamp(index++, Timestamp.from(after.at))
                        statement.setObject(index++, after.id)
                    }
                    statement.setInt(index, limit)
                    statement.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toVenue()) } }
                }
        }

    override suspend fun transition(
        id: UUID,
        from: Set<String>,
        to: String,
        auditAction: String,
        decision: TonightVenueDecision,
    ): TonightVenueTransition =
        dataSource.withConnection { connection ->
            connection.inTransaction {
                val venue = connection.venueById(id, forUpdate = true) ?: return@inTransaction TonightVenueTransition.NotFound
                if (venue.status !in from) return@inTransaction TonightVenueTransition.Conflict(venue.status)
                connection.prepareStatement("UPDATE tonight_venues SET status = ? WHERE id = ?").use { statement ->
                    statement.setString(1, to)
                    statement.setObject(2, id)
                    statement.executeUpdate()
                }
                answerFlags(connection, id, decision)
                connection.insertAdminAuditLog(
                    actorId = decision.actorId,
                    action = auditAction,
                    targetType = AUDIT_TARGET_VENUE,
                    targetId = id,
                    reason = decision.reason,
                    metadataJson = """{"from":"${venue.status}","to":"$to"}""",
                )
                TonightVenueTransition.Done(connection.venueById(id, forUpdate = false) ?: error("venue vanished"))
            }
        }

    override suspend fun edit(
        id: UUID,
        edit: TonightVenueEdit,
        decision: TonightVenueDecision,
    ): TonightVenueTransition =
        dataSource.withConnection { connection ->
            connection.inTransaction {
                val venue = connection.venueById(id, forUpdate = true) ?: return@inTransaction TonightVenueTransition.NotFound
                val latitude = edit.latitude ?: venue.latitude
                val longitude = edit.longitude ?: venue.longitude
                val moved = edit.latitude != null || edit.longitude != null
                val nearest = if (moved && edit.cityName == null) connection.nearestCity(latitude, longitude) else null
                val cityName = edit.cityName ?: if (moved) nearest?.name else venue.cityName
                val countryCode = edit.countryCode ?: if (moved && edit.cityName == null) nearest?.countryCode else venue.countryCode
                connection
                    .prepareStatement(
                        """
                        UPDATE tonight_venues
                        SET name = ?, kind = ?, latitude = ?, longitude = ?,
                            geom = ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography,
                            city_name = ?, country_code = ?
                        WHERE id = ?
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setString(1, edit.name ?: venue.name)
                        statement.setString(2, edit.kind ?: venue.kind)
                        statement.setDouble(3, latitude)
                        statement.setDouble(4, longitude)
                        statement.setDouble(5, longitude)
                        statement.setDouble(6, latitude)
                        statement.setNullableString(7, cityName)
                        statement.setNullableString(8, countryCode)
                        statement.setObject(9, id)
                        statement.executeUpdate()
                    }
                answerFlags(connection, id, decision)
                val fields =
                    listOfNotNull(
                        "name".takeIf { edit.name != null },
                        "kind".takeIf { edit.kind != null },
                        "point".takeIf { moved },
                        "city".takeIf { edit.cityName != null || edit.countryCode != null },
                    )
                connection.insertAdminAuditLog(
                    actorId = decision.actorId,
                    action = "tonight_venue.edit",
                    targetType = AUDIT_TARGET_VENUE,
                    targetId = id,
                    reason = decision.reason,
                    metadataJson = fields.joinToString(prefix = """{"fields":[""", postfix = "]}") { "\"$it\"" },
                )
                TonightVenueTransition.Done(connection.venueById(id, forUpdate = false) ?: error("venue vanished"))
            }
        }

    override suspend fun insertSuggestion(suggestion: NewTonightVenueSuggestion): TonightVenueSuggestionRecord =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    INSERT INTO tonight_venue_suggestions (
                        id, suggested_by_user_id, name, city_place_id, city_name, country_code,
                        kind, website, osm_url, note, status, created_at
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'pending', ?)
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, suggestion.id)
                    statement.setObject(2, suggestion.userId)
                    statement.setString(3, suggestion.name)
                    statement.setString(4, suggestion.cityPlaceId)
                    statement.setNullableString(5, suggestion.cityName)
                    statement.setNullableString(6, suggestion.countryCode)
                    statement.setString(7, suggestion.kind)
                    statement.setNullableString(8, suggestion.website)
                    statement.setNullableString(9, suggestion.osmUrl)
                    statement.setNullableString(10, suggestion.note)
                    statement.setTimestamp(11, Timestamp.from(suggestion.now))
                    statement.executeUpdate()
                }
            connection.suggestionById(suggestion.id, forUpdate = false) ?: error("suggestion vanished")
        }

    override suspend fun suggestionById(id: UUID): TonightVenueSuggestionRecord? = dataSource.withConnection { connection -> connection.suggestionById(id, forUpdate = false) }

    override suspend fun countSuggestionsSince(
        userId: UUID,
        since: Instant,
    ): Int =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement("SELECT count(*) FROM tonight_venue_suggestions WHERE suggested_by_user_id = ? AND created_at >= ?")
                .use { statement ->
                    statement.setObject(1, userId)
                    statement.setTimestamp(2, Timestamp.from(since))
                    statement.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
                }
        }

    override suspend fun listSuggestions(
        status: String,
        limit: Int,
    ): List<TonightVenueSuggestionRecord> =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    "SELECT $SUGGESTION_COLUMNS FROM tonight_venue_suggestions WHERE status = ? ORDER BY created_at ASC, id ASC LIMIT ?",
                ).use { statement ->
                    statement.setString(1, status)
                    statement.setInt(2, limit)
                    statement.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toSuggestion()) } }
                }
        }

    override suspend fun approveSuggestion(
        id: UUID,
        venue: NewAdminTonightVenue,
        decision: TonightVenueDecision,
    ): TonightVenueSuggestionTransition =
        dataSource.withConnection { connection ->
            connection.inTransaction {
                val suggestion = connection.suggestionById(id, forUpdate = true) ?: return@inTransaction TonightVenueSuggestionTransition.NotFound
                if (suggestion.status != TonightVenueRules.SUGGESTION_PENDING) return@inTransaction TonightVenueSuggestionTransition.NotPending
                val nearest = if (venue.cityName == null) connection.nearestCity(venue.latitude, venue.longitude) else null
                connection
                    .prepareStatement(
                        """
                        INSERT INTO tonight_venues (
                            id, source, name, kind, city_name, country_code, latitude, longitude, geom,
                            status, reviewed_by_actor, reviewed_at, created_at, updated_at
                        )
                        VALUES (?, 'pynapli', ?, ?, ?, ?, ?, ?, ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography,
                                'active', ?, ?, ?, ?)
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setObject(1, venue.id)
                        statement.setString(2, venue.name)
                        statement.setString(3, venue.kind)
                        statement.setNullableString(4, venue.cityName ?: nearest?.name ?: suggestion.cityName)
                        statement.setNullableString(5, venue.countryCode ?: nearest?.countryCode ?: suggestion.countryCode)
                        statement.setDouble(6, venue.latitude)
                        statement.setDouble(7, venue.longitude)
                        statement.setDouble(8, venue.longitude)
                        statement.setDouble(9, venue.latitude)
                        statement.setString(10, decision.actorId)
                        statement.setTimestamp(11, Timestamp.from(decision.now))
                        statement.setTimestamp(12, Timestamp.from(decision.now))
                        statement.setTimestamp(13, Timestamp.from(decision.now))
                        statement.executeUpdate()
                    }
                decideSuggestion(connection, id, TonightVenueRules.SUGGESTION_APPROVED, venue.id, decision.now)
                connection.insertAdminAuditLog(
                    actorId = decision.actorId,
                    action = "tonight_venue_suggestion.approve",
                    targetType = AUDIT_TARGET_SUGGESTION,
                    targetId = id,
                    reason = decision.reason,
                    // Never the suggester: only what was created.
                    metadataJson = """{"venueId":"${venue.id}","confirmedPublicBusiness":true}""",
                )
                TonightVenueSuggestionTransition.Done(
                    suggestion = connection.suggestionById(id, forUpdate = false) ?: error("suggestion vanished"),
                    venue = connection.venueById(venue.id, forUpdate = false),
                )
            }
        }

    override suspend fun rejectSuggestion(
        id: UUID,
        decision: TonightVenueDecision,
    ): TonightVenueSuggestionTransition =
        dataSource.withConnection { connection ->
            connection.inTransaction {
                val suggestion = connection.suggestionById(id, forUpdate = true) ?: return@inTransaction TonightVenueSuggestionTransition.NotFound
                if (suggestion.status != TonightVenueRules.SUGGESTION_PENDING) return@inTransaction TonightVenueSuggestionTransition.NotPending
                decideSuggestion(connection, id, TonightVenueRules.SUGGESTION_REJECTED, null, decision.now)
                connection.insertAdminAuditLog(
                    actorId = decision.actorId,
                    action = "tonight_venue_suggestion.reject",
                    targetType = AUDIT_TARGET_SUGGESTION,
                    targetId = id,
                    reason = decision.reason,
                    metadataJson = "{}",
                )
                TonightVenueSuggestionTransition.Done(
                    suggestion = connection.suggestionById(id, forUpdate = false) ?: error("suggestion vanished"),
                    venue = null,
                )
            }
        }

    override suspend fun recordClosureReport(
        venueId: UUID,
        reporterToken: String,
        threshold: Int,
        now: Instant,
    ): TonightVenueClosureOutcome =
        dataSource.withConnection { connection ->
            connection.inTransaction {
                val venue = connection.venueById(venueId, forUpdate = true)
                if (venue == null || venue.status != TonightVenueRules.STATUS_ACTIVE) {
                    return@inTransaction TonightVenueClosureOutcome.NOT_FOUND
                }
                val inserted =
                    connection
                        .prepareStatement(
                            """
                            INSERT INTO tonight_venue_closure_reports (venue_id, reporter_token, created_at)
                            VALUES (?, ?, ?)
                            ON CONFLICT DO NOTHING
                            """.trimIndent(),
                        ).use { statement ->
                            statement.setObject(1, venueId)
                            statement.setString(2, reporterToken)
                            // By the day only: a report's exact time says nothing useful and could place someone.
                            statement.setTimestamp(3, Timestamp.from(now.truncatedTo(ChronoUnit.DAYS)))
                            statement.executeUpdate()
                        }
                if (inserted == 0) return@inTransaction TonightVenueClosureOutcome.DUPLICATE
                connection
                    .prepareStatement(
                        """
                        UPDATE tonight_venues
                        SET closed_report_count = closed_report_count + 1,
                            closure_flagged_at = CASE
                                WHEN closure_flagged_at IS NULL AND closed_report_count + 1 >= ? THEN ?
                                ELSE closure_flagged_at
                            END,
                            updated_at = ?
                        WHERE id = ?
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setInt(1, threshold)
                        statement.setTimestamp(2, Timestamp.from(now))
                        statement.setTimestamp(3, Timestamp.from(now))
                        statement.setObject(4, venueId)
                        statement.executeUpdate()
                    }
                TonightVenueClosureOutcome.RECORDED
            }
        }

    override suspend fun purgeClosureReports(before: Instant): Int =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    WITH deleted AS (
                        DELETE FROM tonight_venue_closure_reports WHERE created_at < ? RETURNING venue_id
                    ),
                    counts AS (
                        SELECT venue_id, count(*)::int AS n FROM deleted GROUP BY venue_id
                    ),
                    updated AS (
                        UPDATE tonight_venues v
                        SET closed_report_count = GREATEST(0, v.closed_report_count - counts.n)
                        FROM counts
                        WHERE v.id = counts.venue_id
                        RETURNING counts.n
                    )
                    SELECT COALESCE(sum(n), 0)::int FROM updated
                    """.trimIndent(),
                ).use { statement ->
                    statement.setTimestamp(1, Timestamp.from(before))
                    statement.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
                }
        }

    // --- OSM upsert helpers ---------------------------------------------------------------------

    private data class DatasetState(
        val version: String,
        val loadedAt: Instant,
    )

    private fun Connection.datasetState(): DatasetState? =
        prepareStatement("SELECT version, loaded_at FROM tonight_venues_dataset WHERE singleton").use { statement ->
            statement.executeQuery().use { rs ->
                if (rs.next()) DatasetState(rs.getString("version"), rs.getTimestamp("loaded_at").toInstant()) else null
            }
        }

    private data class ExistingOsmVenue(
        val id: UUID,
        val osmType: String,
        val osmId: Long,
        val status: String,
        val osmName: String?,
        val osmLatitude: Double?,
        val osmLongitude: Double?,
        val osmMissingAt: Instant?,
        val osmLastSeenAt: Instant?,
    ) {
        fun differsFrom(row: TonightVenueDatasetRow): Boolean =
            osmName != row.name ||
                osmLatitude == null ||
                osmLongitude == null ||
                abs(osmLatitude - row.latitude) > TonightVenueRules.COORDINATE_EPSILON ||
                abs(osmLongitude - row.longitude) > TonightVenueRules.COORDINATE_EPSILON
    }

    private fun existingOsmVenues(connection: Connection): Map<Pair<String, Long>, ExistingOsmVenue> =
        connection
            .prepareStatement(
                """
                SELECT id, osm_type, osm_id, status, osm_name, osm_latitude, osm_longitude, osm_missing_at, osm_last_seen_at
                FROM tonight_venues
                WHERE source = 'osm'
                FOR UPDATE
                """.trimIndent(),
            ).use { statement ->
                statement.executeQuery().use { rs ->
                    buildMap {
                        while (rs.next()) {
                            val venue =
                                ExistingOsmVenue(
                                    id = rs.getObject("id", UUID::class.java),
                                    osmType = rs.getString("osm_type"),
                                    osmId = rs.getLong("osm_id"),
                                    status = rs.getString("status"),
                                    osmName = rs.getString("osm_name"),
                                    osmLatitude = rs.getNullableDouble("osm_latitude"),
                                    osmLongitude = rs.getNullableDouble("osm_longitude"),
                                    osmMissingAt = rs.getTimestamp("osm_missing_at")?.toInstant(),
                                    osmLastSeenAt = rs.getTimestamp("osm_last_seen_at")?.toInstant(),
                                )
                            put(venue.osmType to venue.osmId, venue)
                        }
                    }
                }
            }

    /** Inserts a new OSM venue (pending review); 0 when another loader got there first. */
    private fun insertOsmVenue(
        connection: Connection,
        row: TonightVenueDatasetRow,
        now: Instant,
    ): Int {
        val city = connection.nearestCity(row.latitude, row.longitude)
        return connection
            .prepareStatement(
                """
                INSERT INTO tonight_venues (
                    id, source, osm_type, osm_id, name, kind, city_name, country_code,
                    latitude, longitude, geom, status, osm_name, osm_latitude, osm_longitude, osm_last_seen_at,
                    created_at, updated_at
                )
                VALUES (?, 'osm', ?, ?, ?, 'swinger_club', ?, ?, ?, ?, ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography,
                        'pending_review', ?, ?, ?, ?, ?, ?)
                ON CONFLICT (osm_type, osm_id) WHERE source = 'osm' DO NOTHING
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.randomUUID())
                statement.setString(2, row.osmType)
                statement.setLong(3, row.osmId)
                statement.setString(4, row.name)
                statement.setNullableString(5, city?.name)
                statement.setNullableString(6, city?.countryCode)
                statement.setDouble(7, row.latitude)
                statement.setDouble(8, row.longitude)
                statement.setDouble(9, row.longitude)
                statement.setDouble(10, row.latitude)
                statement.setString(11, row.name)
                statement.setDouble(12, row.latitude)
                statement.setDouble(13, row.longitude)
                statement.setTimestamp(14, Timestamp.from(now))
                statement.setTimestamp(15, Timestamp.from(now))
                statement.setTimestamp(16, Timestamp.from(now))
                statement.executeUpdate()
            }
    }

    /**
     * Records OSM's new values in the osm_* columns only: the live name, point and city stay as they
     * are (an admin may have edited them) until an admin applies the change by editing. A [significant]
     * change (renamed, or moved more than 75 m) flags the venue and sends an active one back to review,
     * with a loader audit row; a small nudge changes nothing else.
     */
    private fun updateOsmValues(
        connection: Connection,
        current: ExistingOsmVenue,
        row: TonightVenueDatasetRow,
        significant: Boolean,
        now: Instant,
    ) {
        connection
            .prepareStatement(
                """
                UPDATE tonight_venues
                SET osm_name = ?, osm_latitude = ?, osm_longitude = ?, osm_last_seen_at = ?,
                    osm_missing_at = NULL,
                    osm_changed_at = CASE WHEN ? THEN ? ELSE osm_changed_at END,
                    status = CASE WHEN ? AND status = 'active' THEN 'pending_review' ELSE status END,
                    updated_at = ?
                WHERE id = ?
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, row.name)
                statement.setDouble(2, row.latitude)
                statement.setDouble(3, row.longitude)
                statement.setTimestamp(4, Timestamp.from(now))
                statement.setBoolean(5, significant)
                statement.setTimestamp(6, Timestamp.from(now))
                statement.setBoolean(7, significant)
                statement.setTimestamp(8, Timestamp.from(now))
                statement.setObject(9, current.id)
                statement.executeUpdate()
            }
        if (significant && current.status == TonightVenueRules.STATUS_ACTIVE) {
            connection.insertAdminAuditLog(
                actorId = TonightVenueRules.LOADER_ACTOR,
                action = "tonight_venue.osm_changed_review",
                targetType = AUDIT_TARGET_VENUE,
                targetId = current.id,
                reason = "OpenStreetMap renamed or moved the venue",
                metadataJson = """{"from":"active","to":"pending_review"}""",
            )
        }
    }

    private fun markSeen(
        connection: Connection,
        ids: List<UUID>,
        now: Instant,
    ) {
        if (ids.isEmpty()) return
        connection.prepareStatement("UPDATE tonight_venues SET osm_last_seen_at = ? WHERE id = ANY(?)").use { statement ->
            statement.setTimestamp(1, Timestamp.from(now))
            statement.setArray(2, connection.createArrayOf("uuid", ids.toTypedArray()))
            statement.executeUpdate()
        }
    }

    private fun setMissing(
        connection: Connection,
        id: UUID,
        missingAt: Instant?,
        now: Instant,
    ) {
        connection.prepareStatement("UPDATE tonight_venues SET osm_missing_at = ?, updated_at = ? WHERE id = ?").use { statement ->
            if (missingAt == null) statement.setNull(1, Types.TIMESTAMP) else statement.setTimestamp(1, Timestamp.from(missingAt))
            statement.setTimestamp(2, Timestamp.from(now))
            statement.setObject(3, id)
            statement.executeUpdate()
        }
    }

    private fun Connection.distanceMeters(
        latitudeA: Double,
        longitudeA: Double,
        latitudeB: Double,
        longitudeB: Double,
    ): Double =
        prepareStatement(
            """
            SELECT ST_Distance(
                ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography,
                ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography
            )
            """.trimIndent(),
        ).use { statement ->
            statement.setDouble(1, longitudeA)
            statement.setDouble(2, latitudeA)
            statement.setDouble(3, longitudeB)
            statement.setDouble(4, latitudeB)
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getDouble(1)
            }
        }

    // --- Decisions -------------------------------------------------------------------------------

    /**
     * Every admin decision answers whatever flagged the venue: the markers clear, the closure count
     * resets and the report tokens are deleted (not kept any longer than needed).
     */
    private fun answerFlags(
        connection: Connection,
        id: UUID,
        decision: TonightVenueDecision,
    ) {
        connection
            .prepareStatement(
                """
                UPDATE tonight_venues
                SET closed_report_count = 0,
                    closure_flagged_at = NULL,
                    osm_changed_at = NULL,
                    osm_missing_at = NULL,
                    reviewed_by_actor = ?,
                    reviewed_at = ?,
                    updated_at = ?
                WHERE id = ?
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, decision.actorId)
                statement.setTimestamp(2, Timestamp.from(decision.now))
                statement.setTimestamp(3, Timestamp.from(decision.now))
                statement.setObject(4, id)
                statement.executeUpdate()
            }
        connection.prepareStatement("DELETE FROM tonight_venue_closure_reports WHERE venue_id = ?").use { statement ->
            statement.setObject(1, id)
            statement.executeUpdate()
        }
    }

    /** A decided suggestion keeps only the business facts: author and free text are dropped. */
    private fun decideSuggestion(
        connection: Connection,
        id: UUID,
        status: String,
        resultingVenueId: UUID?,
        now: Instant,
    ) {
        connection
            .prepareStatement(
                """
                UPDATE tonight_venue_suggestions
                SET status = ?, decided_at = ?, resulting_venue_id = ?,
                    suggested_by_user_id = NULL, note = NULL, website = NULL, osm_url = NULL
                WHERE id = ?
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, status)
                statement.setTimestamp(2, Timestamp.from(now))
                if (resultingVenueId == null) statement.setNull(3, Types.OTHER) else statement.setObject(3, resultingVenueId)
                statement.setObject(4, id)
                statement.executeUpdate()
            }
    }

    private data class NearestCity(
        val name: String,
        val countryCode: String?,
    )

    /** The nearest directory city, exactly as Tonight's "Just my city" places a session (T1). */
    private fun Connection.nearestCity(
        latitude: Double,
        longitude: Double,
    ): NearestCity? {
        val box = JdbcTonightFeedRepository.CITY_MATCH_DEGREES
        return prepareStatement(
            """
            SELECT tp.name, tp.country_code
            FROM travel_places tp
            WHERE tp.kind = 'city'
              AND tp.latitude BETWEEN ? AND ?
              AND tp.longitude BETWEEN ? AND ?
            ORDER BY (tp.latitude - ?) * (tp.latitude - ?)
                   + ((tp.longitude - ?) * cos(radians(?))) * ((tp.longitude - ?) * cos(radians(?))),
                     tp.name ASC
            LIMIT 1
            """.trimIndent(),
        ).use { statement ->
            statement.setDouble(1, latitude - box)
            statement.setDouble(2, latitude + box)
            statement.setDouble(3, longitude - box)
            statement.setDouble(4, longitude + box)
            statement.setDouble(5, latitude)
            statement.setDouble(6, latitude)
            statement.setDouble(7, longitude)
            statement.setDouble(8, latitude)
            statement.setDouble(9, longitude)
            statement.setDouble(10, latitude)
            statement.executeQuery().use { rs -> if (rs.next()) NearestCity(rs.getString(1), rs.getString(2)) else null }
        }
    }

    private fun Connection.venueById(
        id: UUID,
        forUpdate: Boolean,
    ): TonightVenueRecord? =
        prepareStatement("SELECT $VENUE_COLUMNS FROM tonight_venues WHERE id = ?" + if (forUpdate) " FOR UPDATE" else "").use { statement ->
            statement.setObject(1, id)
            statement.executeQuery().use { rs -> if (rs.next()) rs.toVenue() else null }
        }

    private fun Connection.suggestionById(
        id: UUID,
        forUpdate: Boolean,
    ): TonightVenueSuggestionRecord? =
        prepareStatement("SELECT $SUGGESTION_COLUMNS FROM tonight_venue_suggestions WHERE id = ?" + if (forUpdate) " FOR UPDATE" else "").use { statement ->
            statement.setObject(1, id)
            statement.executeQuery().use { rs -> if (rs.next()) rs.toSuggestion() else null }
        }

    private fun ResultSet.toVenue(): TonightVenueRecord =
        TonightVenueRecord(
            id = getObject("id", UUID::class.java),
            source = getString("source"),
            osmType = getString("osm_type"),
            osmId = getLong("osm_id").takeUnless { wasNull() },
            name = getString("name"),
            kind = getString("kind"),
            cityName = getString("city_name"),
            countryCode = getString("country_code"),
            latitude = getDouble("latitude"),
            longitude = getDouble("longitude"),
            status = getString("status"),
            closedReportCount = getInt("closed_report_count"),
            closureFlaggedAt = getTimestamp("closure_flagged_at")?.toInstant(),
            osmChangedAt = getTimestamp("osm_changed_at")?.toInstant(),
            osmMissingAt = getTimestamp("osm_missing_at")?.toInstant(),
            osmName = getString("osm_name"),
            osmLatitude = getNullableDouble("osm_latitude"),
            osmLongitude = getNullableDouble("osm_longitude"),
            reviewedByActor = getString("reviewed_by_actor"),
            reviewedAt = getTimestamp("reviewed_at")?.toInstant(),
            createdAt = getTimestamp("created_at").toInstant(),
            updatedAt = getTimestamp("updated_at").toInstant(),
        )

    private fun ResultSet.toSuggestion(): TonightVenueSuggestionRecord =
        TonightVenueSuggestionRecord(
            id = getObject("id", UUID::class.java),
            suggestedByUserId = getObject("suggested_by_user_id", UUID::class.java),
            name = getString("name"),
            cityPlaceId = getString("city_place_id"),
            cityName = getString("city_name"),
            countryCode = getString("country_code"),
            kind = getString("kind"),
            website = getString("website"),
            osmUrl = getString("osm_url"),
            note = getString("note"),
            status = getString("status"),
            createdAt = getTimestamp("created_at").toInstant(),
            decidedAt = getTimestamp("decided_at")?.toInstant(),
            resultingVenueId = getObject("resulting_venue_id", UUID::class.java),
        )

    private fun ResultSet.getNullableDouble(column: String): Double? = getDouble(column).takeUnless { wasNull() }

    private fun PreparedStatement.setNullableString(
        index: Int,
        value: String?,
    ) {
        if (value == null) setNull(index, Types.VARCHAR) else setString(index, value)
    }

    private companion object {
        const val AUDIT_TARGET_VENUE = "tonight_venue"
        const val AUDIT_TARGET_SUGGESTION = "tonight_venue_suggestion"
        const val LOAD_LOCK_NAMESPACE = "tonight_venues_dataset"
        const val LOAD_LOCK_KEY = "load"

        /** When a venue was last flagged (GREATEST skips NULLs); NULL when it is not flagged. */
        const val FLAG_TIME_SQL = "GREATEST(closure_flagged_at, osm_changed_at, osm_missing_at)"

        const val VENUE_COLUMNS =
            "id, source, osm_type, osm_id, name, kind, city_name, country_code, latitude, longitude, status, " +
                "closed_report_count, closure_flagged_at, osm_changed_at, osm_missing_at, osm_name, osm_latitude, " +
                "osm_longitude, reviewed_by_actor, reviewed_at, created_at, updated_at"

        const val SUGGESTION_COLUMNS =
            "id, suggested_by_user_id, name, city_place_id, city_name, country_code, kind, website, osm_url, note, " +
                "status, created_at, decided_at, resulting_venue_id"

        /**
         * The viewer's OWN discovery cell, exactly as the Tonight feed reads it (the Travel point while
         * travelling, else their own latest cell), never echoed. Venues are measured cell to cell: a
         * padded GiST prefilter on active venues, then the exact cell-to-cell radius test.
         */
        val NEARBY_SQL =
            """
            WITH viewer_location AS (
                SELECT pynapli_location_cell(COALESCE(tl.own_geom, tl.geom, ul.own_geom, ul.geom)) AS geom
                FROM user_locations ul
                LEFT JOIN travel_locations tl
                  ON tl.user_id = ul.user_id
                 AND tl.status = 'active'
                 AND tl.active_until IS NULL
                 AND pynapli_travel_held(tl.user_id)
                WHERE ul.user_id = ?
            )
            SELECT tv.id, tv.name, tv.kind, tv.city_name,
                   pynapli_coarse_distance_m(v.geom, tv.geom) AS cell_distance_m
            FROM viewer_location v
            JOIN tonight_venues tv
              ON tv.status = 'active'
             AND ST_DWithin(v.geom, tv.geom, ?)
            WHERE pynapli_coarse_distance_m(v.geom, tv.geom) <= ?
            ORDER BY cell_distance_m ASC, tv.name ASC, tv.id ASC
            LIMIT ?
            """.trimIndent()
    }
}
