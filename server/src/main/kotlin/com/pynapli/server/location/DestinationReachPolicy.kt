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
 *   checks first, and [decide] caps FAR attempts per actor ([RateLimitedAction.DESTINATION_REFUSAL]):
 *   past 30 an hour a far target answers RATE_LIMITED instead of SELECT_REQUIRED, so scripted far
 *   probing stays bounded. S2-2 (2026-12-02): an action within reach is never refused because of far
 *   refusals (before, a Free member who swiped a city browse was locked out of every like, near ones
 *   too). The answer is no more than the Grid's own radius-step membership, which the Grid and the
 *   Swipe deck (`beyondReach`) already show up front, so the cap is defence in depth, not the
 *   privacy boundary.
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
     * - A target within reach (or not judged: hidden, no location) is always
     *   [DestinationReachDecision.ALLOWED], whatever the actor's far attempts (S2-2): the cap never
     *   blocks a near like, chat, Spark or album request.
     * - A target beyond reach is [DestinationReachDecision.SELECT_REQUIRED] and counts one far attempt;
     *   past the hourly cap ([RateLimitedAction.DESTINATION_REFUSAL], 30) it is
     *   [DestinationReachDecision.RATE_LIMITED] until the window resets.
     */
    suspend fun decide(
        actorUserId: UUID,
        targetUserId: UUID,
    ): DestinationReachDecision {
        val answer = metered(actorUserId, targetUserId) ?: return DestinationReachDecision.ALLOWED
        if (answer != DestinationReachAnswer.BEYOND) return DestinationReachDecision.ALLOWED
        if (rateLimitService?.peek(actorUserId, RateLimitedAction.DESTINATION_REFUSAL)?.allowed == false) {
            return DestinationReachDecision.RATE_LIMITED
        }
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

    /**
     * S2-2: which of [targetUserIds] the Swipe deck shows [actorUserId] as needing Select to like (the
     * per-card `beyondReach` hint), in one query. The distance rule is [requiresSelect]'s (discoverable
     * targets only, effective locations, the actor's real centre), but only the ties the actor can
     * already see count (a conversation visible in their inbox, a match, a profile link, an announced
     * trip). NOT "they liked, viewed or flirted with me", and not a conversation the target opened that
     * the actor can't see yet: unlocking a far card for those would reveal them (the paid Likes You).
     * So for such a target the hint says "needs Select" while the like itself ([decide]) is allowed;
     * the app sends the like anyway (founder decision 2026-12-02, "try it, match if mutual").
     * [reachMeters] is the actor's own [contactReachMetersFor]; the caller passes it so a deck page
     * reads the plan and sparse radius once. No side effects: nothing counts against the refusal cap.
     */
    suspend fun beyondReachAmong(
        actorUserId: UUID,
        targetUserIds: Collection<UUID>,
        reachMeters: Int,
    ): Set<UUID> {
        val targets = targetUserIds.filterNot { it == actorUserId }.distinct()
        if (targets.isEmpty()) return emptySet()
        return repository.beyondAmong(actorUserId, targets, reachMeters, actorWithoutLocationIsBeyond = true)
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

interface DestinationReachRepository {
    suspend fun reachOf(
        actorUserId: UUID,
        targetUserId: UUID,
        reachMeters: Int,
        actorWithoutLocationIsBeyond: Boolean,
    ): DestinationReachAnswer

    /**
     * S2-2: the Swipe deck's `beyondReach` hint for a page of targets: [reachOf]'s distance rule, but
     * counting only the ties the actor can already see (see [DestinationReachPolicy.beyondReachAmong]).
     * So a target [reachOf] answers TIED for because they liked, viewed or flirted with the actor (or
     * opened a conversation the actor can't see yet) is still in this set. No default built on
     * [reachOf]: its TIED does not say which tie, so it would disagree with the JDBC answer.
     */
    suspend fun beyondAmong(
        actorUserId: UUID,
        targetUserIds: List<UUID>,
        reachMeters: Int,
        actorWithoutLocationIsBeyond: Boolean,
    ): Set<UUID>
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

    /**
     * S2-2: the Swipe deck's `beyondReach` for a whole page in one statement. [reachOf]'s distance
     * rules, in the same order: a target that is not discoverable the way the Grid shows people (or has
     * no location) is never beyond; an actor without a location is beyond everyone else when
     * [actorWithoutLocationIsBeyond]; otherwise the target's EFFECTIVE point (Travel, else home) is
     * judged cell to cell against [reachMeters] from the actor's effective point. Only ties the actor
     * can already see exempt a target: a conversation visible in their inbox, a match, a profile link,
     * an announced trip. Never "they liked, viewed or flirted with me" (the paid Likes You), and never a
     * conversation the actor can't see yet (empty and opened by the target, or holding only messages
     * moderation holds back).
     */
    override suspend fun beyondAmong(
        actorUserId: UUID,
        targetUserIds: List<UUID>,
        reachMeters: Int,
        actorWithoutLocationIsBeyond: Boolean,
    ): Set<UUID> {
        if (targetUserIds.isEmpty()) return emptySet()
        return dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    WITH actor AS (
                        SELECT ?::uuid AS id
                    ),
                    actor_center AS (
                        SELECT pynapli_location_cell(COALESCE(tl.own_geom, tl.geom, ul.own_geom)) AS geom
                        FROM user_locations ul
                        LEFT JOIN travel_locations tl
                          ON tl.user_id = ul.user_id
                         AND tl.status = 'active'
                         AND tl.active_until IS NULL
                        WHERE ul.user_id = (SELECT id FROM actor)
                    ),
                    target AS (
                        SELECT u.id AS user_id,
                               ul.geom AS home_geom,
                               tl.geom AS travel_geom,
                               (
                                   ul.geom IS NOT NULL
                                   AND u.status = 'active'
                                   AND u.deleted_at IS NULL
                                   AND p.visibility_status = 'visible'
                                   AND ds.incognito = false
                                   AND (ds.grid_visible = true OR ds.swipe_visible = true)
                                   AND (tl.id IS NULL OR ds.visible_while_traveling = true)
                                   AND COALESCE(ars.tier, 'clean') NOT IN ('quarantine', 'terminate')
                               ) AS discoverable
                        FROM unnest(?::uuid[]) AS requested(user_id)
                        JOIN users u ON u.id = requested.user_id
                        JOIN profiles p ON p.user_id = u.id
                        JOIN discovery_settings ds ON ds.user_id = u.id
                        LEFT JOIN user_locations ul ON ul.user_id = u.id
                        LEFT JOIN travel_locations tl
                          ON tl.user_id = u.id
                         AND tl.status = 'active'
                         AND tl.active_until IS NULL
                        LEFT JOIN account_risk_states ars ON ars.user_id = u.id
                    )
                    SELECT DISTINCT t.user_id
                    FROM target t
                    CROSS JOIN actor a
                    WHERE t.discoverable
                      AND (t.home_geom IS NOT NULL OR t.travel_geom IS NOT NULL)
                      -- Ties the actor can already see: never beyond reach, whatever the distance.
                      -- A conversation counts only when the actor's inbox shows it (the inbox rule,
                      -- JdbcMessagingConversationLookupSql: they opened it, or it holds a message
                      -- visible to them; a match is its own tie below). An empty conversation the
                      -- target opened, or one whose only message moderation holds, is invisible to
                      -- the actor: unlocking the card for it would say "this person opened a chat".
                      AND NOT EXISTS (
                          SELECT 1
                          FROM direct_conversations dc
                          JOIN conversations c ON c.id = dc.conversation_id
                          WHERE ((dc.user_a_id = a.id AND dc.user_b_id = t.user_id)
                              OR (dc.user_a_id = t.user_id AND dc.user_b_id = a.id))
                            AND (
                                c.created_by_user_id = a.id
                                OR EXISTS (
                                    SELECT 1
                                    FROM messages hm
                                    WHERE hm.conversation_id = c.id
                                      AND (
                                          (hm.deleted_at IS NOT NULL AND hm.moderation_status = 'visible')
                                          OR (
                                              hm.deleted_at IS NULL
                                              AND (
                                                  hm.moderation_status = 'visible'
                                                  OR (hm.moderation_status = 'held' AND hm.sender_user_id = a.id)
                                              )
                                          )
                                      )
                                )
                            )
                      )
                      AND NOT EXISTS (
                          SELECT 1 FROM matches m
                          WHERE (m.user_a = a.id AND m.user_b = t.user_id)
                             OR (m.user_a = t.user_id AND m.user_b = a.id)
                      )
                      -- Deliberately NOT ties here: "they liked, viewed or flirted with me". A far card
                      -- shown unlocked for that reason would reveal who liked or viewed a Free member,
                      -- which is the paid Likes You reveal (S2-2 review). The like itself still honours
                      -- those ties (reachOf), and liking back from Activity is never refused for distance.
                      AND NOT EXISTS (
                          SELECT 1 FROM user_profile_links upl
                          WHERE upl.status = 'active'
                            AND ((upl.user_id = a.id AND upl.linked_user_id = t.user_id)
                              OR (upl.user_id = t.user_id AND upl.linked_user_id = a.id))
                      )
                      AND NOT EXISTS (
                          SELECT 1
                          FROM travel_trips trip
                          CROSS JOIN actor_center c
                          WHERE trip.user_id = t.user_id
                            AND trip.status = 'planned'
                            AND trip.announce_to_locals = true
                            AND trip.ends_on >= current_date
                            AND trip.starts_on <= current_date + 14
                            AND pynapli_coarse_distance_m(
                                c.geom,
                                ST_SetSRID(ST_MakePoint(trip.longitude, trip.latitude), 4326)::geography
                            ) <= ?
                      )
                      AND (
                          (NOT EXISTS (SELECT 1 FROM actor_center) AND ?::boolean)
                          OR EXISTS (
                              SELECT 1
                              FROM actor_center c
                              WHERE pynapli_coarse_distance_m(c.geom, COALESCE(t.travel_geom, t.home_geom)) > ?
                          )
                      )
                    """.trimIndent(),
                ).use { statement ->
                    var index = 1
                    statement.setObject(index++, actorUserId)
                    statement.setArray(index++, connection.createArrayOf("uuid", targetUserIds.toTypedArray()))
                    // The announced-trip tie: always 100 km, as in reachOf.
                    statement.setDouble(index++, DestinationReachPolicy.REACH_METERS.toDouble())
                    statement.setBoolean(index++, actorWithoutLocationIsBeyond)
                    statement.setDouble(index, reachMeters.toDouble())
                    statement.executeQuery().use { rs ->
                        buildSet {
                            while (rs.next()) add(rs.getObject(1, UUID::class.java))
                        }
                    }
                }
        }
    }
}
