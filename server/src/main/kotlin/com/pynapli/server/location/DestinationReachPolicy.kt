package com.pynapli.server.location

import com.pynapli.server.db.withConnection
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.shared.network.dto.SubscriptionTier
import java.util.UUID
import javax.sql.DataSource

/**
 * G3-C "what stays Select": reaching people in another city. Browsing a destination is free on every
 * plan (DestinationBrowseService), but on Free and Social starting a conversation, a Spark, an album
 * request or a like toward someone there is refused with `DESTINATION_SELECT_REQUIRED`.
 *
 * The rule never trusts the client (no browse marker on the action, which a client could drop). It
 * is the distance between where the two people really are, read on the server:
 *
 * - The actor is beyond reach of the target when the target's effective location (their Travel point
 *   while travelling, else home) is more than [REACH_METERS] cell to cell from the actor's effective
 *   location (their own Travel point while in Travel mode, else home). [REACH_METERS] is the largest
 *   Grid and Swipe radius, so everyone the actor can see nearby (sparse-area widening included) stays
 *   reachable, and a Social member in their Travel preview reaches people where they travel, as before.
 * - It never applies to an existing relationship: a direct conversation between the two (so a reply
 *   or a thread a match opened always works), a match, anything the target sent the actor (a view, a
 *   Spark, a like, a Pineapple Like, an album request, a match, an invite: activity_events), a like
 *   from the target, an active profile link, or a "Visiting soon" trip the target announced into the
 *   actor's area.
 * - It fails open when either person has no location row (no distance to judge), which matches
 *   every surface that can show them: none of the browsing surfaces answer without one.
 *
 * Select is never refused. Profile views use [isBeyondRealReach] for every plan, so opening a
 * destination profile while browsing never announces the browser to the person there.
 */
class DestinationReachPolicy(
    private val repository: DestinationReachRepository,
    private val subscriptionService: SubscriptionService? = null,
) {
    /** True when [actorUserId] needs Select to start contact with [targetUserId]. */
    suspend fun requiresSelect(
        actorUserId: UUID,
        targetUserId: UUID,
    ): Boolean {
        if (actorUserId == targetUserId) return false
        // Without a subscription service nothing is metered (tests, local wiring), as elsewhere.
        val policy = subscriptionService?.getPolicy(actorUserId) ?: return false
        if (policy.tier == SubscriptionTier.SELECT) return false
        return repository.isBeyondRealReach(actorUserId, targetUserId, REACH_METERS)
    }

    /** True when [targetUserId] is beyond [actorUserId]'s real reach with no relationship between them. */
    suspend fun isBeyondRealReach(
        actorUserId: UUID,
        targetUserId: UUID,
    ): Boolean = actorUserId != targetUserId && repository.isBeyondRealReach(actorUserId, targetUserId, REACH_METERS)

    companion object {
        /** The largest Grid / Swipe radius step (GridService and SWIPE_MAX_RADIUS_METERS). */
        const val REACH_METERS: Int = 100_000

        const val SELECT_REQUIRED_CODE: String = "DESTINATION_SELECT_REQUIRED"
    }
}

fun interface DestinationReachRepository {
    suspend fun isBeyondRealReach(
        actorUserId: UUID,
        targetUserId: UUID,
        reachMeters: Int,
    ): Boolean
}

class JdbcDestinationReachRepository(
    private val dataSource: DataSource,
) : DestinationReachRepository {
    override suspend fun isBeyondRealReach(
        actorUserId: UUID,
        targetUserId: UUID,
        reachMeters: Int,
    ): Boolean =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    WITH actor_center AS (
                        SELECT pynapli_location_cell(COALESCE(tl.geom, ul.geom)) AS geom
                        FROM user_locations ul
                        LEFT JOIN travel_locations tl
                          ON tl.user_id = ul.user_id
                         AND tl.status = 'active'
                         AND tl.active_until IS NULL
                        WHERE ul.user_id = ?
                    ),
                    target_center AS (
                        SELECT pynapli_location_cell(COALESCE(tl.geom, ul.geom)) AS geom
                        FROM user_locations ul
                        LEFT JOIN travel_locations tl
                          ON tl.user_id = ul.user_id
                         AND tl.status = 'active'
                         AND tl.active_until IS NULL
                        WHERE ul.user_id = ?
                    )
                    SELECT EXISTS (
                        SELECT 1
                        FROM actor_center a
                        CROSS JOIN target_center t
                        WHERE pynapli_coarse_distance_m(a.geom, t.geom) > ?
                          AND NOT EXISTS (
                              SELECT 1 FROM direct_conversations dc
                              WHERE (dc.user_a_id = ? AND dc.user_b_id = ?)
                                 OR (dc.user_a_id = ? AND dc.user_b_id = ?)
                          )
                          AND NOT EXISTS (
                              SELECT 1 FROM matches m
                              WHERE (m.user_a = ? AND m.user_b = ?)
                                 OR (m.user_a = ? AND m.user_b = ?)
                          )
                          AND NOT EXISTS (
                              SELECT 1 FROM activity_events ae
                              WHERE ae.actor_user_id = ?
                                AND ae.recipient_user_id = ?
                          )
                          AND NOT EXISTS (
                              SELECT 1 FROM swipe_actions sa
                              WHERE sa.actor_user_id = ?
                                AND sa.target_user_id = ?
                                AND sa.action <> 'pass'
                          )
                          AND NOT EXISTS (
                              SELECT 1 FROM user_profile_links upl
                              WHERE upl.status = 'active'
                                AND ((upl.user_id = ? AND upl.linked_user_id = ?)
                                  OR (upl.user_id = ? AND upl.linked_user_id = ?))
                          )
                          AND NOT EXISTS (
                              SELECT 1 FROM travel_trips trip
                              WHERE trip.user_id = ?
                                AND trip.status = 'planned'
                                AND trip.announce_to_locals = true
                                AND trip.ends_on >= current_date
                                AND trip.starts_on <= current_date + 14
                                AND pynapli_coarse_distance_m(
                                    a.geom,
                                    ST_SetSRID(ST_MakePoint(trip.longitude, trip.latitude), 4326)::geography
                                ) <= ?
                          )
                    )
                    """.trimIndent(),
                ).use { statement ->
                    var index = 1
                    statement.setObject(index++, actorUserId)
                    statement.setObject(index++, targetUserId)
                    statement.setDouble(index++, reachMeters.toDouble())
                    // Direct conversation, either order.
                    statement.setObject(index++, actorUserId)
                    statement.setObject(index++, targetUserId)
                    statement.setObject(index++, targetUserId)
                    statement.setObject(index++, actorUserId)
                    // Match, either order.
                    statement.setObject(index++, actorUserId)
                    statement.setObject(index++, targetUserId)
                    statement.setObject(index++, targetUserId)
                    statement.setObject(index++, actorUserId)
                    // Anything the target sent the actor.
                    statement.setObject(index++, targetUserId)
                    statement.setObject(index++, actorUserId)
                    // A like from the target.
                    statement.setObject(index++, targetUserId)
                    statement.setObject(index++, actorUserId)
                    // Linked partners.
                    statement.setObject(index++, actorUserId)
                    statement.setObject(index++, targetUserId)
                    statement.setObject(index++, targetUserId)
                    statement.setObject(index++, actorUserId)
                    // The target's announced trip into the actor's area.
                    statement.setObject(index++, targetUserId)
                    statement.setDouble(index, reachMeters.toDouble())
                    statement.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
                }
        }
}
