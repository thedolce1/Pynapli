package com.pynapli.server.location

import com.pynapli.server.db.withConnection
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.RateLimitedAction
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
 * - The target is beyond reach when their EFFECTIVE location (their Travel point while travelling,
 *   else home) is more than [REACH_METERS] cell to cell from the actor's effective location (their
 *   own Travel point while in Travel mode, else home). Only the effective point, exactly as the Grid:
 *   the Grid never reveals a traveller's home, and judging the home too would let anyone bisect it
 *   from these answers (re-review 2026-11-29). A local whose neighbour is away in Travel mode needs a
 *   tie to reach them. A Social member in their Travel preview reaches people where they travel.
 * - G3-G (rural and sparse areas): the threshold is max([REACH_METERS], the actor's HOME sparse
 *   radius), where the home sparse radius ([HomeSparseRadius]) is the step the Grid's sparse ladder
 *   reaches for the actor at home: 100 km in a town or city, 250 or 500 km where fewer than twelve
 *   people the actor's own Grid could show them live within 100 or 250 km of their home cell. So anyone
 *   a rural member's own widened home Grid shows them, they may contact; a city member's threshold
 *   stays 100 km, and so does a member in Travel mode. The step counts exactly the actor's own Grid
 *   (blocks either way, hides and contact blocks left out; accounts under 7 days old never count), so
 *   it moves only on people the actor already sees, never on someone who blocked or hid from them
 *   (privacy review 2026-11-30). It never depends on the target; the target is still judged only by
 *   the same cell-to-cell membership test at that step. The "Visiting soon" trip tie stays 100 km.
 * - It never applies to an existing tie: a direct conversation between the two, a match, anything
 *   the target sent the actor (activity_events), a like from the target, an active profile link, or a
 *   "Visiting soon" trip the target announced into the actor's area.
 * - **Not a location oracle** (privacy review 2026-11-27). The answer may only ever say what the
 *   Grid already says about someone: whether they are inside the largest radius step. So it is only
 *   computed for a target discoverable the way the Grid shows people (live account, visible profile,
 *   not incognito, on the Grid or Swipe, visible while travelling when travelling, not quarantined).
 *   For anyone else (and for a target with no location) it is constant: within reach, whatever the
 *   distance, and the action meets its own rules as before. Callers run their block, hide and rate
 *   checks first, and [decide] caps refusals per actor ([RateLimitedAction.DESTINATION_REFUSAL]), so
 *   moving one's own location to bisect someone's cell costs a refusal each step and stops at the cap.
 *   Hiding distance (show_distance = false) does not change it: such people are still in the Grid's
 *   radius membership, which is the same radius step.
 * - An actor with no location of their own is beyond reach of everyone who has one (they could
 *   otherwise clear their location and reach anyone), unless a tie exists. A target with no location
 *   stays reachable (nothing to judge).
 *
 * Select is never refused. Profile views use [isBeyondRealReach] for every plan, so opening a
 * destination profile while browsing never announces the browser to the person there.
 */
class DestinationReachPolicy(
    private val repository: DestinationReachRepository,
    private val subscriptionService: SubscriptionService? = null,
    private val rateLimitService: RateLimitService? = null,
    // G3-G: the actor's home sparse radius. Null keeps the flat 100 km threshold (tests, local wiring).
    private val homeSparseRadius: HomeSparseRadius? = null,
) {
    /**
     * The decision for an outbound action. Call it after the action's own block, hide and rate checks.
     *
     * - A tie (thread, match, something they sent, a like from them, a profile link, their announced
     *   trip here) is always [DestinationReachDecision.ALLOWED]: it never consults distance.
     * - Once the actor has used up the hourly refusal cap, EVERY other target answers
     *   [DestinationReachDecision.RATE_LIMITED] (near, far, hidden alike) until the window resets, so
     *   the cap can't be read as a distance answer either.
     * - Otherwise a target beyond reach is [DestinationReachDecision.SELECT_REQUIRED] (and counts one
     *   refusal), anyone else [DestinationReachDecision.ALLOWED].
     */
    suspend fun decide(
        actorUserId: UUID,
        targetUserId: UUID,
    ): DestinationReachDecision {
        val answer = metered(actorUserId, targetUserId) ?: return DestinationReachDecision.ALLOWED
        if (answer == DestinationReachAnswer.TIED) return DestinationReachDecision.ALLOWED
        if (rateLimitService?.peek(actorUserId, RateLimitedAction.DESTINATION_REFUSAL)?.allowed == false) {
            return DestinationReachDecision.RATE_LIMITED
        }
        if (answer != DestinationReachAnswer.BEYOND) return DestinationReachDecision.ALLOWED
        val capped = rateLimitService?.check(actorUserId, RateLimitedAction.DESTINATION_REFUSAL)?.allowed == false
        return if (capped) DestinationReachDecision.RATE_LIMITED else DestinationReachDecision.SELECT_REQUIRED
    }

    /** True when [actorUserId] needs Select to start contact with [targetUserId] (no side effects). */
    suspend fun requiresSelect(
        actorUserId: UUID,
        targetUserId: UUID,
    ): Boolean = metered(actorUserId, targetUserId) == DestinationReachAnswer.BEYOND

    /**
     * True when [targetUserId] is beyond [actorUserId]'s real reach with no tie between them (any
     * plan). For profile views: an actor with no location is never treated as beyond reach here.
     */
    suspend fun isBeyondRealReach(
        actorUserId: UUID,
        targetUserId: UUID,
    ): Boolean =
        actorUserId != targetUserId &&
            repository.reachOf(actorUserId, targetUserId, reachMetersFor(actorUserId), actorWithoutLocationIsBeyond = false) == DestinationReachAnswer.BEYOND

    /** The reach answer for a Free or Social actor; null when the rule does not apply (Select, self). */
    private suspend fun metered(
        actorUserId: UUID,
        targetUserId: UUID,
    ): DestinationReachAnswer? {
        if (actorUserId == targetUserId) return null
        // Without a subscription service nothing is metered (tests, local wiring), as elsewhere.
        val policy = subscriptionService?.getPolicy(actorUserId) ?: return null
        if (policy.tier == SubscriptionTier.SELECT) return null
        return repository.reachOf(actorUserId, targetUserId, reachMetersFor(actorUserId), actorWithoutLocationIsBeyond = true)
    }

    /**
     * G3-G: max(100 km, the actor's home sparse radius), always a radius step (100, 250 or 500 km). It
     * depends only on the actor's own cell, never on the target.
     */
    private suspend fun reachMetersFor(actorUserId: UUID): Int = maxOf(REACH_METERS, homeSparseRadius?.reachMetersFor(actorUserId) ?: REACH_METERS)

    /**
     * G3-G: how far [actorUserId] may start contact without a tie, for the "needs Select" line on a Grid
     * that shows people farther than that. Null when nothing is metered (Select, or no subscription
     * service). Only the actor's own reach: nothing about any target.
     */
    suspend fun contactReachMetersFor(actorUserId: UUID): Int? {
        val policy = subscriptionService?.getPolicy(actorUserId) ?: return null
        if (policy.tier == SubscriptionTier.SELECT) return null
        return reachMetersFor(actorUserId)
    }

    companion object {
        /**
         * The reach everywhere that is not sparse, and the floor of every actor's threshold (G3-G: rural
         * actors reach their home sparse radius, up to 500 km). Also the "Visiting soon" trip tie's area.
         */
        const val REACH_METERS: Int = 100_000

        const val SELECT_REQUIRED_CODE: String = "DESTINATION_SELECT_REQUIRED"
    }
}

enum class DestinationReachDecision {
    ALLOWED,
    SELECT_REQUIRED,
    RATE_LIMITED,
}

/** What the server knows about reaching a target: a tie, reachable (or not judged), or beyond reach. */
enum class DestinationReachAnswer {
    TIED,
    REACHABLE,
    BEYOND,
}

fun interface DestinationReachRepository {
    suspend fun reachOf(
        actorUserId: UUID,
        targetUserId: UUID,
        reachMeters: Int,
        actorWithoutLocationIsBeyond: Boolean,
    ): DestinationReachAnswer
}

class JdbcDestinationReachRepository(
    private val dataSource: DataSource,
) : DestinationReachRepository {
    override suspend fun reachOf(
        actorUserId: UUID,
        targetUserId: UUID,
        reachMeters: Int,
        actorWithoutLocationIsBeyond: Boolean,
    ): DestinationReachAnswer =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    WITH actor_center AS (
                        SELECT pynapli_location_cell(COALESCE(tl.own_geom, tl.geom, ul.own_geom)) AS geom
                        FROM user_locations ul
                        LEFT JOIN travel_locations tl
                          ON tl.user_id = ul.user_id
                         AND tl.status = 'active'
                         AND tl.active_until IS NULL
                        WHERE ul.user_id = ?
                    ),
                    -- The target as the Grid would show them: only a discoverable target's distance is
                    -- ever judged, so the answer never says more than the Grid's radius membership.
                    target AS (
                        SELECT ul.geom AS home_geom,
                               tl.geom AS travel_geom,
                               (
                                   -- The Grid inner-joins the home location, so no home row means not shown.
                                   ul.geom IS NOT NULL
                                   AND u.status = 'active'
                                   AND u.deleted_at IS NULL
                                   AND p.visibility_status = 'visible'
                                   AND ds.incognito = false
                                   AND (ds.grid_visible = true OR ds.swipe_visible = true)
                                   AND (tl.id IS NULL OR ds.visible_while_traveling = true)
                                   AND COALESCE(ars.tier, 'clean') NOT IN ('quarantine', 'terminate')
                               ) AS discoverable
                        FROM users u
                        JOIN profiles p ON p.user_id = u.id
                        JOIN discovery_settings ds ON ds.user_id = u.id
                        LEFT JOIN user_locations ul ON ul.user_id = u.id
                        LEFT JOIN travel_locations tl
                          ON tl.user_id = u.id
                         AND tl.status = 'active'
                         AND tl.active_until IS NULL
                        LEFT JOIN account_risk_states ars ON ars.user_id = u.id
                        WHERE u.id = ?
                    ),
                    tie AS (
                        SELECT (
                            EXISTS (
                                SELECT 1 FROM direct_conversations dc
                                WHERE (dc.user_a_id = ? AND dc.user_b_id = ?)
                                   OR (dc.user_a_id = ? AND dc.user_b_id = ?)
                            )
                            OR EXISTS (
                                SELECT 1 FROM matches m
                                WHERE (m.user_a = ? AND m.user_b = ?)
                                   OR (m.user_a = ? AND m.user_b = ?)
                            )
                            OR EXISTS (
                                SELECT 1 FROM activity_events ae
                                WHERE ae.actor_user_id = ?
                                  AND ae.recipient_user_id = ?
                            )
                            OR EXISTS (
                                SELECT 1 FROM swipe_actions sa
                                WHERE sa.actor_user_id = ?
                                  AND sa.target_user_id = ?
                                  AND sa.action <> 'pass'
                            )
                            OR EXISTS (
                                SELECT 1 FROM user_profile_links upl
                                WHERE upl.status = 'active'
                                  AND ((upl.user_id = ? AND upl.linked_user_id = ?)
                                    OR (upl.user_id = ? AND upl.linked_user_id = ?))
                            )
                            OR EXISTS (
                                SELECT 1
                                FROM travel_trips trip
                                CROSS JOIN actor_center a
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
                        ) AS tied
                    )
                    SELECT CASE
                        WHEN (SELECT tied FROM tie) THEN 'tied'
                        -- Not discoverable (or gone): constant, whatever the distance.
                        WHEN NOT EXISTS (SELECT 1 FROM target t WHERE t.discoverable) THEN 'reachable'
                        -- No location to judge.
                        WHEN NOT EXISTS (SELECT 1 FROM target t WHERE t.home_geom IS NOT NULL OR t.travel_geom IS NOT NULL) THEN 'reachable'
                        -- The actor has no location of their own.
                        WHEN NOT EXISTS (SELECT 1 FROM actor_center) THEN CASE WHEN ?::boolean THEN 'beyond' ELSE 'reachable' END
                        -- The target's EFFECTIVE location only (Travel point, else home), as on the Grid: a
                        -- traveller's home is never judged, so these answers can't locate it.
                        WHEN EXISTS (
                            SELECT 1
                            FROM actor_center a
                            CROSS JOIN target t
                            WHERE pynapli_coarse_distance_m(a.geom, COALESCE(t.travel_geom, t.home_geom)) > ?
                        ) THEN 'beyond'
                        ELSE 'reachable'
                    END
                    """.trimIndent(),
                ).use { statement ->
                    var index = 1
                    statement.setObject(index++, actorUserId)
                    statement.setObject(index++, targetUserId)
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
                    // The target's announced trip into the actor's area: always 100 km (G3-G widens only
                    // the distance test below, never what counts as a trip into the actor's area).
                    statement.setObject(index++, targetUserId)
                    statement.setDouble(index++, DestinationReachPolicy.REACH_METERS.toDouble())
                    // Actor without a location.
                    statement.setBoolean(index++, actorWithoutLocationIsBeyond)
                    // The effective-location distance.
                    statement.setDouble(index, reachMeters.toDouble())
                    statement.executeQuery().use { rs ->
                        when (if (rs.next()) rs.getString(1) else null) {
                            "tied" -> DestinationReachAnswer.TIED
                            "beyond" -> DestinationReachAnswer.BEYOND
                            else -> DestinationReachAnswer.REACHABLE
                        }
                    }
                }
        }
}
