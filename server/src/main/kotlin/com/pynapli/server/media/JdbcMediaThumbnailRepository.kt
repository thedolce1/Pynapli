package com.pynapli.server.media

import com.pynapli.server.db.withConnection
import java.util.UUID
import javax.sql.DataSource

/**
 * Rendition bookkeeping on `media_assets` (V130 Grid thumbnail, V148 card rendition). Deliberately
 * separate from [MediaAssetRecord] and its row mapper: no other query has to learn these columns.
 *
 * One job makes both renditions. `thumbnail_variant` / `card_variant` mark that the thumbnail / card
 * object MAY exist (both set by the claim, before any write; only [clearVariant] clears `card_variant`,
 * so a replica from before V148 can never orphan a card); `thumbnail_ready_at` / `card_ready_at` are set
 * together once both are written. A row with a ready thumbnail and no card (made before V148) is
 * claimed again for the card only.
 *
 * Every write that can make a thumbnail public re-checks [ELIGIBLE] in the same statement, so a photo
 * that was held, rejected, removed, deleted or taken out of the profile album meanwhile never gets
 * (or keeps) a ready thumbnail. Private-album, chat and verification media are never eligible: they
 * are not `intended_album_kind = 'profile'` items of a live profile album.
 */
interface MediaThumbnailRepository {
    /**
     * Atomically claims [mediaAssetId] for generation when it is eligible, is missing a ready card or
     * a ready thumbnail, has no terminal failure and no live lease. Records [variant] and the card
     * variant first, so a crash after an upload still leaves a row the reconciler cleans. Null when
     * there is nothing to do. [ThumbnailSource.thumbnailReady] tells the generator to make the card only.
     */
    suspend fun claim(
        mediaAssetId: UUID,
        variant: String,
    ): ThumbnailSource?

    /**
     * Marks the claimed renditions ready (the thumbnail, keeping an earlier ready time, and the card)
     * only if the asset is STILL eligible and the claim still stands (a retire that found the photo
     * eligible again releases it, since it may have deleted what this generator wrote). False =
     * delete what you wrote.
     */
    suspend fun markReady(
        mediaAssetId: UUID,
        variant: String,
    ): Boolean

    /** A transient failure: release the lease; after [maxAttempts] it becomes terminal. */
    suspend fun markAttemptFailed(
        mediaAssetId: UUID,
        maxAttempts: Int,
    )

    /**
     * Terminal: this original can't be made into renditions. Clears both variant markers (nothing was
     * written: the provider is unsupported, or the same original never rendered), except on a row
     * whose thumbnail is already ready (a card backfill) or whose card was ready: those objects exist,
     * so the row keeps the markers the reconciler needs to retire them later.
     */
    suspend fun markUnrenderable(mediaAssetId: UUID)

    /** Eligible assets still missing a ready card or a ready thumbnail, oldest first (backfill). */
    suspend fun listMissing(limit: Int): List<UUID>

    /** Assets that have (or may have) a thumbnail or card object, by id after [afterId] (reconciler walk). */
    suspend fun listWithVariant(
        afterId: UUID?,
        limit: Int,
    ): List<ThumbnailPresence>

    /**
     * Called only after both objects were deleted. When the asset is (still) not eligible, forgets
     * both renditions and returns true. When it became eligible again since the caller read it (a
     * re-approval racing the sweep), keeps both markers (a generator may have written again), clears
     * only readiness (nothing possibly deleted is served) and releases any claim (so a racing
     * generator's [markReady] fails and it retires), and returns false: the backfill makes both again.
     */
    suspend fun clearVariant(mediaAssetId: UUID): Boolean

    /** Of [mediaAssetIds], the ones whose [variant] is ready and that are still eligible to show. */
    suspend fun readyAmong(
        mediaAssetIds: Collection<UUID>,
        variant: String,
    ): Set<UUID>

    /**
     * One query for a page (S2-5b): of [mediaAssetIds], the eligible ones with a ready thumbnail of
     * [thumbnailVariant], and of those the ones whose card rendition is ready too.
     */
    suspend fun readyRenditionsAmong(
        mediaAssetIds: Collection<UUID>,
        thumbnailVariant: String,
    ): ReadyRenditions

    /**
     * One query for a stored Psync deck (S2-5b review): of [mediaAssetIds], the ones still eligible to
     * show at all, and of those the ones with ready renditions (same rules as [readyRenditionsAmong]).
     */
    suspend fun eligibleRenditionsAmong(
        mediaAssetIds: Collection<UUID>,
        thumbnailVariant: String,
    ): EligibleRenditions
}

/** Still-eligible photos among stored ids, with their ready renditions. */
data class EligibleRenditions(
    val eligible: Set<UUID>,
    val ready: ReadyRenditions,
) {
    companion object {
        val NONE = EligibleRenditions(emptySet(), ReadyRenditions.NONE)
    }
}

/**
 * Ready renditions among a page's photos. Every card id is also a thumbnail id: the query only
 * returns a card whose thumbnail is ready too.
 */
data class ReadyRenditions(
    val thumbnails: Set<UUID>,
    val cards: Set<UUID>,
) {
    companion object {
        val NONE = ReadyRenditions(emptySet(), emptySet())
    }
}

data class ThumbnailPresence(
    val mediaAssetId: UUID,
    val storageProvider: String,
    val storageBucket: String,
    val eligible: Boolean,
    // A generator holds the lease right now: it cleans up after itself, so the reconciler waits.
    val leaseLive: Boolean,
)

class JdbcMediaThumbnailRepository(
    private val dataSource: DataSource,
    // A generator that holds a claim longer than this is presumed dead.
    private val leaseSeconds: Int = 300,
) : MediaThumbnailRepository {
    override suspend fun claim(
        mediaAssetId: UUID,
        variant: String,
    ): ThumbnailSource? =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    UPDATE media_assets m
                    SET thumbnail_variant = ?,
                        card_variant = ?,
                        thumbnail_claimed_at = now()
                    WHERE m.id = ?
                      AND (m.card_ready_at IS NULL OR m.thumbnail_ready_at IS NULL)
                      AND m.thumbnail_failed_at IS NULL
                      AND (m.thumbnail_claimed_at IS NULL OR m.thumbnail_claimed_at < now() - (?::integer * interval '1 second'))
                      AND $ELIGIBLE
                    RETURNING m.id, m.storage_provider, m.storage_bucket, m.storage_object_key, m.byte_size,
                              (m.thumbnail_ready_at IS NOT NULL) AS thumbnail_ready
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, variant)
                    statement.setString(2, MediaCardRenditions.VARIANT)
                    statement.setObject(3, mediaAssetId)
                    statement.setInt(4, leaseSeconds)
                    statement.executeQuery().use { rs ->
                        if (!rs.next()) {
                            null
                        } else {
                            ThumbnailSource(
                                mediaAssetId = rs.getObject("id", UUID::class.java),
                                storageProvider = rs.getString("storage_provider"),
                                storageBucket = rs.getString("storage_bucket"),
                                storageObjectKey = rs.getString("storage_object_key"),
                                byteSize = rs.getLong("byte_size"),
                                thumbnailReady = rs.getBoolean("thumbnail_ready"),
                            )
                        }
                    }
                }
        }

    override suspend fun markReady(
        mediaAssetId: UUID,
        variant: String,
    ): Boolean =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    UPDATE media_assets m
                    SET thumbnail_ready_at = COALESCE(m.thumbnail_ready_at, now()),
                        card_ready_at = now(),
                        thumbnail_claimed_at = NULL,
                        thumbnail_attempts = 0
                    WHERE m.id = ?
                      AND m.thumbnail_variant = ?
                      AND m.card_variant = ?
                      -- The claim still stands: a retire that found the photo eligible again
                      -- released it after deleting objects this generator may have written.
                      AND m.thumbnail_claimed_at IS NOT NULL
                      AND $ELIGIBLE
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, mediaAssetId)
                    statement.setString(2, variant)
                    statement.setString(3, MediaCardRenditions.VARIANT)
                    statement.executeUpdate() == 1
                }
        }

    override suspend fun markAttemptFailed(
        mediaAssetId: UUID,
        maxAttempts: Int,
    ) {
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    UPDATE media_assets
                    SET thumbnail_attempts = thumbnail_attempts + 1,
                        thumbnail_claimed_at = NULL,
                        thumbnail_failed_at = CASE WHEN thumbnail_attempts + 1 >= ? THEN now() ELSE thumbnail_failed_at END
                    WHERE id = ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setInt(1, maxAttempts)
                    statement.setObject(2, mediaAssetId)
                    statement.executeUpdate()
                }
        }
    }

    override suspend fun markUnrenderable(mediaAssetId: UUID) {
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    UPDATE media_assets
                    SET thumbnail_failed_at = now(),
                        thumbnail_claimed_at = NULL,
                        -- A ready thumbnail (card backfill) or a once-ready card stands: keep the
                        -- markers so the reconciler can retire them. Otherwise nothing was written
                        -- (unsupported provider, or an original that never rendered), and a marker
                        -- an unsupported store can never delete would block the purge forever.
                        thumbnail_variant = CASE WHEN thumbnail_ready_at IS NULL AND card_ready_at IS NULL THEN NULL ELSE thumbnail_variant END,
                        card_variant = CASE WHEN thumbnail_ready_at IS NULL AND card_ready_at IS NULL THEN NULL ELSE card_variant END,
                        card_ready_at = NULL
                    WHERE id = ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, mediaAssetId)
                    statement.executeUpdate()
                }
        }
    }

    override suspend fun listMissing(limit: Int): List<UUID> =
        dataSource.withConnection { connection ->
            // The leading predicates match idx_media_assets_card_backfill (V148): missing a ready card
            // (no thumbnail yet, or a thumbnail only) or a ready thumbnail (un-readied by a retire that
            // found the photo eligible again, or by a replica from before V148).
            connection
                .prepareStatement(
                    """
                    SELECT m.id
                    FROM media_assets m
                    WHERE (m.card_ready_at IS NULL OR m.thumbnail_ready_at IS NULL)
                      AND m.thumbnail_failed_at IS NULL
                      AND (m.thumbnail_claimed_at IS NULL OR m.thumbnail_claimed_at < now() - (?::integer * interval '1 second'))
                      AND $ELIGIBLE
                    ORDER BY m.created_at, m.id
                    LIMIT ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setInt(1, leaseSeconds)
                    statement.setInt(2, limit)
                    statement.executeQuery().use { rs ->
                        buildList { while (rs.next()) add(rs.getObject("id", UUID::class.java)) }
                    }
                }
        }

    override suspend fun listWithVariant(
        afterId: UUID?,
        limit: Int,
    ): List<ThumbnailPresence> =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT m.id,
                           m.storage_provider,
                           m.storage_bucket,
                           ($ELIGIBLE) AS eligible,
                           (m.thumbnail_claimed_at IS NOT NULL
                               AND m.thumbnail_claimed_at >= now() - (?::integer * interval '1 second')) AS lease_live
                    FROM media_assets m
                    -- Exactly the predicate of idx_media_assets_rendition_present (V148). card_variant
                    -- too: a replica from before V148 clears thumbnail_variant without knowing a card
                    -- exists, and its card object must still be retired (S2-5b review).
                    WHERE (thumbnail_variant IS NOT NULL OR card_variant IS NOT NULL)
                      AND (?::uuid IS NULL OR m.id > ?::uuid)
                    ORDER BY m.id
                    LIMIT ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setInt(1, leaseSeconds)
                    statement.setObject(2, afterId)
                    statement.setObject(3, afterId)
                    statement.setInt(4, limit)
                    statement.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                add(
                                    ThumbnailPresence(
                                        mediaAssetId = rs.getObject("id", UUID::class.java),
                                        storageProvider = rs.getString("storage_provider"),
                                        storageBucket = rs.getString("storage_bucket"),
                                        eligible = rs.getBoolean("eligible"),
                                        leaseLive = rs.getBoolean("lease_live"),
                                    ),
                                )
                            }
                        }
                    }
                }
        }

    override suspend fun clearVariant(mediaAssetId: UUID): Boolean =
        dataSource.withConnection { connection ->
            // One statement. Not strictly atomic: the derived table reads eligibility from the statement
            // snapshot and is not re-evaluated if the row changes while the UPDATE waits on its lock. Both
            // stale outcomes are safe: clearing a just-re-approved row leaves objects only if a generator
            // wrote after our deletes, and that generator's markReady then fails (no claim) and it
            // retires; un-readying a just-removed row keeps the markers, so the next walk retires it.
            // The eligible branch keeps both markers and thumbnail_failed_at/attempts, nulls readiness
            // (CHECKs hold: a NULL ready column needs nothing) and releases the claim (markReady requires it).
            connection
                .prepareStatement(
                    """
                    UPDATE media_assets t
                    SET thumbnail_variant = CASE WHEN s.eligible THEN t.thumbnail_variant END,
                        card_variant = CASE WHEN s.eligible THEN t.card_variant END,
                        thumbnail_ready_at = NULL,
                        card_ready_at = NULL,
                        thumbnail_claimed_at = NULL
                    FROM (
                        SELECT m.id, (($ELIGIBLE) IS TRUE) AS eligible
                        FROM media_assets m
                        WHERE m.id = ?
                    ) s
                    WHERE t.id = s.id
                    RETURNING s.eligible
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, mediaAssetId)
                    statement.executeQuery().use { rs ->
                        // No row (purged meanwhile): nothing left to forget.
                        if (!rs.next()) true else !rs.getBoolean("eligible")
                    }
                }
        }

    override suspend fun readyAmong(
        mediaAssetIds: Collection<UUID>,
        variant: String,
    ): Set<UUID> {
        if (mediaAssetIds.isEmpty()) return emptySet()
        return dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT m.id
                    FROM media_assets m
                    WHERE m.id = ANY(?::uuid[])
                      AND m.thumbnail_variant = ?
                      AND m.thumbnail_ready_at IS NOT NULL
                      -- Defence in depth: callers pass ids their own photo projection already
                      -- gated; a thumbnail URL still needs the photo to be showable right now.
                      AND $ELIGIBLE
                    """.trimIndent(),
                ).use { statement ->
                    statement.setArray(1, connection.createArrayOf("uuid", mediaAssetIds.toTypedArray()))
                    statement.setString(2, variant)
                    statement.executeQuery().use { rs ->
                        buildSet { while (rs.next()) add(rs.getObject("id", UUID::class.java)) }
                    }
                }
        }
    }

    override suspend fun readyRenditionsAmong(
        mediaAssetIds: Collection<UUID>,
        thumbnailVariant: String,
    ): ReadyRenditions {
        if (mediaAssetIds.isEmpty()) return ReadyRenditions.NONE
        return dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT m.id, (m.card_ready_at IS NOT NULL) AS card_ready
                    FROM media_assets m
                    WHERE m.id = ANY(?::uuid[])
                      AND m.thumbnail_variant = ?
                      AND m.thumbnail_ready_at IS NOT NULL
                      -- Defence in depth, as in readyAmong: still showable right now.
                      AND $ELIGIBLE
                    """.trimIndent(),
                ).use { statement ->
                    statement.setArray(1, connection.createArrayOf("uuid", mediaAssetIds.toTypedArray()))
                    statement.setString(2, thumbnailVariant)
                    statement.executeQuery().use { rs ->
                        val thumbnails = HashSet<UUID>()
                        val cards = HashSet<UUID>()
                        while (rs.next()) {
                            val id = rs.getObject("id", UUID::class.java)
                            thumbnails += id
                            if (rs.getBoolean("card_ready")) cards += id
                        }
                        ReadyRenditions(thumbnails = thumbnails, cards = cards)
                    }
                }
        }
    }

    override suspend fun eligibleRenditionsAmong(
        mediaAssetIds: Collection<UUID>,
        thumbnailVariant: String,
    ): EligibleRenditions {
        if (mediaAssetIds.isEmpty()) return EligibleRenditions.NONE
        return dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT m.id,
                           (m.thumbnail_variant = ? AND m.thumbnail_ready_at IS NOT NULL) AS thumbnail_ready,
                           (m.card_ready_at IS NOT NULL) AS card_ready
                    FROM media_assets m
                    WHERE m.id = ANY(?::uuid[])
                      AND $ELIGIBLE
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, thumbnailVariant)
                    statement.setArray(2, connection.createArrayOf("uuid", mediaAssetIds.toTypedArray()))
                    statement.executeQuery().use { rs ->
                        val eligible = HashSet<UUID>()
                        val thumbnails = HashSet<UUID>()
                        val cards = HashSet<UUID>()
                        while (rs.next()) {
                            val id = rs.getObject("id", UUID::class.java)
                            eligible += id
                            // As in readyRenditionsAmong: a card only with its thumbnail ready.
                            if (rs.getBoolean("thumbnail_ready")) {
                                thumbnails += id
                                if (rs.getBoolean("card_ready")) cards += id
                            }
                        }
                        EligibleRenditions(eligible = eligible, ready = ReadyRenditions(thumbnails = thumbnails, cards = cards))
                    }
                }
        }
    }

    companion object {
        /**
         * An approved, ready, live public profile image in a live, visible profile album: the photos the Grid,
         * Swipe and public profile may show (same definition as their photo projections). Alias `m`.
         */
        internal val ELIGIBLE =
            """
            m.deleted_at IS NULL
                      AND m.media_type = 'image'
                      AND m.processing_status = 'ready'
                      AND m.moderation_status = 'approved'
                      AND m.intended_album_kind = 'profile'
                      AND EXISTS (
                          SELECT 1
                          FROM media_album_items thumb_mai
                          JOIN media_albums thumb_ma
                            ON thumb_ma.id = thumb_mai.album_id
                           AND thumb_ma.owner_user_id = thumb_mai.owner_user_id
                          WHERE thumb_mai.media_asset_id = m.id
                            AND thumb_mai.owner_user_id = m.owner_user_id
                            AND thumb_mai.removed_at IS NULL
                            AND thumb_ma.kind = 'profile'
                            -- Parity with the photo projections: a hidden or archived album shows
                            -- no photo, so its thumbnails are retired too.
                            AND thumb_ma.visibility_status = 'visible'
                            AND thumb_ma.deleted_at IS NULL
                      )
            """.trimIndent()
    }
}
