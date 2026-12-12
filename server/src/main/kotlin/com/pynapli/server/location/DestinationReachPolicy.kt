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
 * - It never applies to a tie the actor can already see ([DestinationReachSql.visibleTie]): a direct
 *   conversation in the actor's inbox (one they opened, or one holding a message visible to them), a
 *   match, an active profile link, or a "Visiting soon" trip the target announced into the actor's
 *   area. **Privacy rule (2026-12-02):** a far action is never allowed because of something the actor
 *   can't see. "They viewed, flirted with, Sparked or liked me" (activity_events, swipe_actions) is the
 *   paid Likes You / Viewed Me / Activity reveal, so it is never a tie: before, a Free member who could
 *   message or Spark a far person learned that person had viewed or liked them. An empty conversation
 *   the target opened, or one whose only messages moderation holds back, is invisible to the actor and
 *   is not a tie either.
 * - The one exception is a mutual like that matches on the spot ([DestinationReachAnswer.MUTUAL_LIKE],
 *   only when the caller passes `allowMutualLike`, which only the Swipe like and Pineapple Like do):
 *   the target's live like on the actor (not rewound, inside the 24h Travel tail, the pair not
 *   unmatched: exactly the match rule, [com.pynapli.server.swipe.SwipeLiveLikeSql]) lets the like
 *   through as [DestinationReachDecision.ALLOWED_IF_MATCH], and the swipe records it only if it matches
 *   in the same transaction ("try it, match if mutual", founder decision 2026-12-02). The match itself
 *   reveals that like, so this says nothing the actor won't see. Chat, Sparks, album requests and
 *   profile views never get it.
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
 *   Hiding distance (show_distance = false) is judged the way the Grid judges it (SEC-5): from the
 *   member's coarse 0.05-degree block ([CoarseLocation.HIDDEN_DISTANCE_CELL_DEGREES]), never their cell.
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
     * - A tie the actor can see (a thread in their inbox, a match, a profile link, the target's
     *   announced trip here) is always [DestinationReachDecision.ALLOWED]: it never consults distance.
     *   Nothing the target sent the actor (a view, flirt, Spark or like) is a tie.
     * - With [allowMutualLike] (the Swipe like and Pineapple Like only), a target beyond reach whose
     *   live like on the actor would match this like is [DestinationReachDecision.ALLOWED_IF_MATCH]: the
     *   caller must record the like only if it matches in the same transaction, and otherwise treat it
     *   as beyond reach. It is not counted against the cap (it is not a refusal).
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
        allowMutualLike: Boolean = false,
    ): DestinationReachDecision {
        val answer = metered(actorUserId, targetUserId, allowMutualLike) ?: return DestinationReachDecision.ALLOWED
        if (answer == DestinationReachAnswer.MUTUAL_LIKE) return DestinationReachDecision.ALLOWED_IF_MATCH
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
    ): Boolean = metered(actorUserId, targetUserId, allowMutualLike = false) == DestinationReachAnswer.BEYOND

    /**
     * True when [targetUserId] is beyond [actorUserId]'s real reach with no tie the actor can see (any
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
        allowMutualLike: Boolean,
    ): DestinationReachAnswer? {
        if (actorUserId == targetUserId) return null
        // Without a subscription service nothing is metered (tests, local wiring), as elsewhere.
        val policy = subscriptionService?.getPolicy(actorUserId) ?: return null
        if (policy.tier == SubscriptionTier.SELECT) return null
        return repository.reachOf(
            actorUserId,
            targetUserId,
            reachMetersFor(actorUserId),
            actorWithoutLocationIsBeyond = true,
            allowMutualLike = allowMutualLike,
        )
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
     * per-card `beyondReach` hint), in one query. Exactly [requiresSelect]'s rule (discoverable targets
     * only, effective locations, the actor's real centre, the same visible ties from
     * [DestinationReachSql.visibleTie]), so the hint and the refusal can't drift. A far card whose
     * person liked the viewer is still marked: the like itself ([decide] with `allowMutualLike`) is
     * allowed only because it matches on the spot, and the app sends it anyway (founder decision
     * 2026-12-02, "try it, match if mutual").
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

    /**
     * Beyond reach, but the target's live like on the actor makes this like a match: allowed only if
     * the caller records it with its match in one transaction (the Swipe like, `requireMatch`). Only
     * ever returned when the caller passed `allowMutualLike`.
     */
    ALLOWED_IF_MATCH,
    SELECT_REQUIRED,
    RATE_LIMITED,
}

/** What the server knows about reaching a target: a tie, reachable (or not judged), or beyond reach. */
enum class DestinationReachAnswer {
    TIED,
    REACHABLE,
    BEYOND,

    /** Beyond reach with no visible tie, but a like now would match the target's live like (`allowMutualLike` only). */
    MUTUAL_LIKE,
}

interface DestinationReachRepository {
    /**
     * TIED only for a tie the actor can see ([DestinationReachSql.visibleTie]). [allowMutualLike]: a
     * target that would otherwise be BEYOND answers MUTUAL_LIKE when their live like on the actor would
     * match a like now ([com.pynapli.server.swipe.SwipeLiveLikeSql], the pair not unmatched).
     */
    suspend fun reachOf(
        actorUserId: UUID,
        targetUserId: UUID,
        reachMeters: Int,
        actorWithoutLocationIsBeyond: Boolean,
        allowMutualLike: Boolean = false,
    ): DestinationReachAnswer

    /**
     * S2-2: the Swipe deck's `beyondReach` hint for a page of targets: [reachOf]'s answer is BEYOND
     * (without `allowMutualLike`), in one statement. Same visible ties, same distance rule.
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
        allowMutualLike: Boolean,
    ): DestinationReachAnswer =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    WITH actor AS (
                        SELECT ?::uuid AS id
                    ),
                    peer AS (
                        SELECT ?::uuid AS id
                    ),
                    ${DestinationReachSql.ACTOR_CENTER_CTE},
                    -- The target as the Grid would show them: only a discoverable target's distance is
                    -- ever judged, so the answer never says more than the Grid's radius membership.
                    target AS (
                        SELECT ul.geom AS home_geom,
                               tl.geom AS travel_geom,
                               ds.show_distance,
                               ${DestinationReachSql.TARGET_DISCOVERABLE} AS discoverable
                        FROM users u
                        JOIN profiles p ON p.user_id = u.id
                        JOIN discovery_settings ds ON ds.user_id = u.id
                        LEFT JOIN user_locations ul ON ul.user_id = u.id
                        LEFT JOIN travel_locations tl
                          ON tl.user_id = u.id
                         AND tl.status = 'active'
                         AND tl.active_until IS NULL
                         AND pynapli_travel_held(tl.user_id)
                        LEFT JOIN account_risk_states ars ON ars.user_id = u.id
                        WHERE u.id = (SELECT id FROM peer)
                    ),
                    -- Only ties the actor can already see (the privacy rule in DestinationReachPolicy).
                    tie AS (
                        SELECT ${DestinationReachSql.visibleTie(actorExpr = "a.id", targetExpr = "pr.id")} AS tied
                        FROM actor a
                        CROSS JOIN peer pr
                    ),
                    -- The one exception, for a Swipe like only: the target's like on the actor that this
                    -- like would match on the spot (the match rule itself, so the match reveals it anyway).
                    mutual_like AS (
                        SELECT (
                            ?::boolean
                            AND ${com.pynapli.server.swipe.SwipeLiveLikeSql.liveLikeExists(likerExpr = "pr.id", likedExpr = "a.id")}
                            ${com.pynapli.server.swipe.SwipeUnmatchSql.notUnmatchedClause("a.id", "pr.id")}
                        ) AS liked
                        FROM actor a
                        CROSS JOIN peer pr
                    )
                    SELECT CASE
                        WHEN (SELECT tied FROM tie) THEN 'tied'
                        -- Not discoverable (or gone): constant, whatever the distance.
                        WHEN NOT EXISTS (SELECT 1 FROM target t WHERE t.discoverable) THEN 'reachable'
                        -- No location to judge.
                        WHEN NOT EXISTS (SELECT 1 FROM target t WHERE t.home_geom IS NOT NULL OR t.travel_geom IS NOT NULL) THEN 'reachable'
                        -- Within reach. The actor without a location of their own is beyond everyone when
                        -- the flag says so. Otherwise the target's EFFECTIVE location only (Travel point,
                        -- else home), as on the Grid: a traveller's home is never judged, so these answers
                        -- can't locate it.
                        WHEN NOT EXISTS (SELECT 1 FROM target t WHERE ${DestinationReachSql.BEYOND_DISTANCE}) THEN 'reachable'
                        WHEN (SELECT liked FROM mutual_like) THEN 'mutual_like'
                        ELSE 'beyond'
                    END
                    """.trimIndent(),
                ).use { statement ->
                    var index = 1
                    statement.setObject(index++, actorUserId)
                    statement.setObject(index++, targetUserId)
                    // The mutual-like exception (Swipe likes only).
                    statement.setBoolean(index++, allowMutualLike)
                    // Actor without a location.
                    statement.setBoolean(index++, actorWithoutLocationIsBeyond)
                    // The effective-location distance.
                    statement.setDouble(index, reachMeters.toDouble())
                    statement.executeQuery().use { rs ->
                        when (if (rs.next()) rs.getString(1) else null) {
                            "tied" -> DestinationReachAnswer.TIED
                            "beyond" -> DestinationReachAnswer.BEYOND
                            "mutual_like" -> DestinationReachAnswer.MUTUAL_LIKE
                            else -> DestinationReachAnswer.REACHABLE
                        }
                    }
                }
        }

    /**
     * S2-2: the Swipe deck's `beyondReach` for a whole page in one statement: [reachOf]'s rule, in the
     * same order, from the same fragments ([DestinationReachSql]). A target that is not discoverable the
     * way the Grid shows people (or has no location) is never beyond; a tie the actor can see exempts a
     * target; an actor without a location is beyond everyone else when [actorWithoutLocationIsBeyond];
     * otherwise the target's EFFECTIVE point (Travel, else home) is judged cell to cell against
     * [reachMeters] from the actor's effective point.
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
                    ${DestinationReachSql.ACTOR_CENTER_CTE},
                    target AS (
                        SELECT u.id AS user_id,
                               ul.geom AS home_geom,
                               tl.geom AS travel_geom,
                               ds.show_distance,
                               ${DestinationReachSql.TARGET_DISCOVERABLE} AS discoverable
                        FROM unnest(?::uuid[]) AS requested(user_id)
                        JOIN users u ON u.id = requested.user_id
                        JOIN profiles p ON p.user_id = u.id
                        JOIN discovery_settings ds ON ds.user_id = u.id
                        LEFT JOIN user_locations ul ON ul.user_id = u.id
                        LEFT JOIN travel_locations tl
                          ON tl.user_id = u.id
                         AND tl.status = 'active'
                         AND tl.active_until IS NULL
                         AND pynapli_travel_held(tl.user_id)
                        LEFT JOIN account_risk_states ars ON ars.user_id = u.id
                    )
                    SELECT DISTINCT t.user_id
                    FROM target t
                    CROSS JOIN actor a
                    WHERE t.discoverable
                      AND (t.home_geom IS NOT NULL OR t.travel_geom IS NOT NULL)
                      -- Ties the actor can already see: never beyond reach, whatever the distance.
                      AND NOT ${DestinationReachSql.visibleTie(actorExpr = "a.id", targetExpr = "t.user_id")}
                      AND ${DestinationReachSql.BEYOND_DISTANCE}
                    """.trimIndent(),
                ).use { statement ->
                    var index = 1
                    statement.setObject(index++, actorUserId)
                    statement.setArray(index++, connection.createArrayOf("uuid", targetUserIds.toTypedArray()))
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

/**
 * The SQL [JdbcDestinationReachRepository.reachOf] and [JdbcDestinationReachRepository.beyondAmong]
 * share, so the like/chat/Spark rule and the Swipe deck's `beyondReach` hint can't drift. Each query
 * has an `actor` CTE (`SELECT ?::uuid AS id`), [ACTOR_CENTER_CTE], and a `target t` row with
 * `home_geom` / `travel_geom`. No fragment adds a positional bind except [BEYOND_DISTANCE] (two, in
 * order: actorWithoutLocationIsBeyond, then the reach in metres).
 */
internal object DestinationReachSql {
    /** The actor's effective centre (their Travel point while travelling, else home), as a cell. */
    val ACTOR_CENTER_CTE: String =
        """
        actor_center AS (
            SELECT pynapli_location_cell(COALESCE(tl.own_geom, tl.geom, ul.own_geom)) AS geom
            FROM user_locations ul
            LEFT JOIN travel_locations tl
              ON tl.user_id = ul.user_id
             AND tl.status = 'active'
             AND tl.active_until IS NULL
             AND pynapli_travel_held(tl.user_id)
            WHERE ul.user_id = (SELECT id FROM actor)
        )
        """.trimIndent()

    /**
     * Whether the target is shown the way the Grid shows people (aliases `u` users, `p` profiles, `ds`
     * discovery_settings, `ul` user_locations, `tl` active travel_locations, `ars` account_risk_states).
     * The Grid inner-joins the home location, so no home row means not shown.
     */
    val TARGET_DISCOVERABLE: String =
        """
        (
            ul.geom IS NOT NULL
            AND u.status = 'active'
            AND u.deleted_at IS NULL
            AND p.visibility_status = 'visible'
            AND ds.incognito = false
            AND (ds.grid_visible = true OR ds.swipe_visible = true)
            AND (tl.id IS NULL OR ds.visible_while_traveling = true)
            AND COALESCE(ars.tier, 'clean') NOT IN ('quarantine', 'terminate')
        )
        """.trimIndent()

    /**
     * True when the target `t` is beyond reach: the actor has no location and the first bind
     * (actorWithoutLocationIsBeyond) is true, or the target's EFFECTIVE point (Travel, else home) is
     * more than the second bind (metres) cell to cell from the actor's centre.
     */
    val BEYOND_DISTANCE: String =
        """
        (
            (NOT EXISTS (SELECT 1 FROM actor_center) AND ?::boolean)
            OR EXISTS (
                SELECT 1
                FROM actor_center beyond_ac
                -- SEC-5 (#31): a target hiding distance is judged from their coarse block, as on the Grid.
                WHERE pynapli_membership_distance_m(t.show_distance, beyond_ac.geom, COALESCE(t.travel_geom, t.home_geom)) > ?
            )
        )
        """.trimIndent()

    /**
     * A tie the actor can already see between [actorExpr] and [targetExpr] (SQL expressions naming user
     * ids), as one parenthesised boolean. Needs the query's `actor_center` CTE for the trip tie.
     *
     * - A direct conversation the actor's inbox shows (the inbox rule,
     *   JdbcMessagingConversationLookupSql: they opened it, or it holds a message visible to them). An
     *   empty conversation the target opened, or one whose only message moderation holds, is invisible
     *   to the actor: counting it would say "this person opened a chat with you".
     * - A match, an active profile link, or a "Visiting soon" trip the target announced within
     *   [DestinationReachPolicy.REACH_METERS] of the actor's centre (always 100 km: G3-G widens only the
     *   distance test, never what counts as a trip into the actor's area).
     *
     * Deliberately NOT ties: anything the target sent the actor (activity_events: views, flirts,
     * Sparks, album requests) and their likes (swipe_actions). Those are the paid Likes You / Viewed Me
     * / Activity reveal; a far action allowed because of them would reveal them to a Free member.
     *
     * Not mirrored from the inbox: its contact-block filters (messages from a sender hiding from the
     * actor). Every caller that answers the actor (chat, Spark, album request, Swipe like) refuses a
     * target hiding from the actor BEFORE asking for reach, and the profile-view check answers the
     * actor nothing, so a thread visible only through such a sender is never reached here.
     */
    fun visibleTie(
        actorExpr: String,
        targetExpr: String,
    ): String =
        """
        (
            EXISTS (
                SELECT 1
                FROM direct_conversations tie_dc
                JOIN conversations tie_c ON tie_c.id = tie_dc.conversation_id
                WHERE ((tie_dc.user_a_id = $actorExpr AND tie_dc.user_b_id = $targetExpr)
                    OR (tie_dc.user_a_id = $targetExpr AND tie_dc.user_b_id = $actorExpr))
                  AND (
                      tie_c.created_by_user_id = $actorExpr
                      OR EXISTS (
                          SELECT 1
                          FROM messages tie_msg
                          WHERE tie_msg.conversation_id = tie_c.id
                            AND (
                                (tie_msg.deleted_at IS NOT NULL AND tie_msg.moderation_status = 'visible')
                                OR (
                                    tie_msg.deleted_at IS NULL
                                    AND (
                                        tie_msg.moderation_status = 'visible'
                                        OR (tie_msg.moderation_status = 'held' AND tie_msg.sender_user_id = $actorExpr)
                                    )
                                )
                            )
                      )
                  )
            )
            OR EXISTS (
                SELECT 1 FROM matches tie_m
                WHERE (tie_m.user_a = $actorExpr AND tie_m.user_b = $targetExpr)
                   OR (tie_m.user_a = $targetExpr AND tie_m.user_b = $actorExpr)
            )
            OR EXISTS (
                SELECT 1 FROM user_profile_links tie_upl
                WHERE tie_upl.status = 'active'
                  AND ((tie_upl.user_id = $actorExpr AND tie_upl.linked_user_id = $targetExpr)
                    OR (tie_upl.user_id = $targetExpr AND tie_upl.linked_user_id = $actorExpr))
            )
            OR EXISTS (
                SELECT 1
                FROM travel_trips tie_trip
                CROSS JOIN actor_center tie_ac
                WHERE tie_trip.user_id = $targetExpr
                  AND tie_trip.status = 'planned'
                  AND tie_trip.announce_to_locals = true
                  AND tie_trip.ends_on >= current_date
                  AND tie_trip.starts_on <= current_date + 14
                  AND pynapli_trips_held(tie_trip.user_id)
                  AND pynapli_coarse_distance_m(
                      tie_ac.geom,
                      ST_SetSRID(ST_MakePoint(tie_trip.longitude, tie_trip.latitude), 4326)::geography
                  ) <= ${DestinationReachPolicy.REACH_METERS}
            )
        )
        """.trimIndent()
}
