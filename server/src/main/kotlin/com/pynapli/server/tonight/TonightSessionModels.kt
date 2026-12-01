package com.pynapli.server.tonight

import java.time.Instant
import java.util.UUID

/**
 * Server-internal domain model mirroring `tonight_sessions`. Location is NEVER stored
 * on a session; the feed/map derive zone + distance live (zone-only), exactly like the
 * Grid.
 */
data class TonightSession(
    val id: UUID,
    val createdByUserId: UUID,
    val mode: String,
    val intent: String,
    val hostMode: String,
    val note: String?,
    val photoMediaAssetId: UUID?,
    val mapVisible: Boolean,
    val status: String,
    val createdAt: Instant,
    val startedAt: Instant?,
    val expiresAt: Instant,
    val endedAt: Instant?,
    val participants: List<TonightSessionParticipant>,
    // T1: how the session is placed on the Tonight map, `zone` (default) or `city`; never finer.
    val locationPrecision: String = TONIGHT_PRECISION_ZONE,
    // T2: when it goes live (null on pre-T2 rows: from createdAt), who it is looking for (empty =
    // anyone), and whether only photo-verified viewers may see it.
    val startsAt: Instant? = null,
    val lookingFor: List<String> = emptyList(),
    val verifiedOnly: Boolean = false,
) {
    /** When the session's window starts: [startsAt], or [createdAt] for rows written before T2. */
    val effectiveStart: Instant get() = startsAt ?: createdAt
}

/**
 * Server-internal domain model mirroring `tonight_session_participants`, plus the
 * joined display name used when projecting "my current session".
 */
data class TonightSessionParticipant(
    val userId: UUID,
    val role: String,
    val approvalStatus: String,
    val approvedAt: Instant?,
    val displayName: String? = null,
)
