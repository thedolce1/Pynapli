package com.pynapli.server.presence

import com.pynapli.server.db.withConnection
import com.pynapli.server.distance.CoarseLocation
import com.pynapli.server.location.DestinationReachSql
import java.util.UUID
import javax.sql.DataSource

/**
 * SEC-5 (#36/#39): which Grid ids a viewer may follow live. Only members the viewer's own Grid could
 * reach (their effective point within the largest radius step of the viewer's own centre, a member
 * hiding distance judged from their coarse block exactly as the Grid's radius membership judges them),
 * or members the viewer already has a tie with that they can see (an inbox conversation, a match, a
 * profile link, an announced trip here: [DestinationReachSql.visibleTie]). Anyone else reads "offline"
 * and gets no transitions, exactly like an ineligible member, so a stalker in another city can no longer
 * log someone's online times from a remembered id. Visibility itself (active, Grid-visible, not
 * incognito, not quarantined), blocks and contact hides are still applied by [PresenceVisibility] and
 * the stream, on top of this.
 *
 * SEC-5 review (#1-#3, #8): a FAVORITE is followed too (starring is the viewer's explicit follow; adding one
 * now needs this same scope at the moment of adding, FavoriteService.add). The same scope gates presence on
 * every HTTP surface outside Browse-a-city (profile detail, Favorites, Activity). A Browse-a-city tile is
 * beyond the viewer's own reach: its HTTP dot stands (Grindr Explore parity, budgeted by browse limits) and
 * the socket answers it "unknown", never "offline", until a tie exists.
 */
class JdbcGridPresenceWatchScope(
    private val dataSource: DataSource,
    private val reachMeters: Int = CoarseLocation.MAX_RADIUS_METERS,
) : GridPresenceWatchScope {
    override suspend fun followableAmong(
        viewerId: UUID,
        userIds: Set<UUID>,
    ): Set<UUID> {
        if (userIds.isEmpty()) return emptySet()
        return dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    WITH actor AS (
                        SELECT ?::uuid AS id
                    ),
                    ${DestinationReachSql.ACTOR_CENTER_CTE},
                    requested AS (
                        SELECT DISTINCT unnest(?::uuid[]) AS user_id
                    )
                    SELECT r.user_id
                    FROM requested r
                    CROSS JOIN actor a
                    LEFT JOIN discovery_settings ds ON ds.user_id = r.user_id
                    LEFT JOIN user_locations ul ON ul.user_id = r.user_id
                    LEFT JOIN travel_locations tl
                      ON tl.user_id = r.user_id
                     AND tl.status = 'active'
                     AND tl.active_until IS NULL
                     AND pynapli_travel_held(tl.user_id)
                    WHERE r.user_id <> a.id
                      AND (
                          EXISTS (
                              SELECT 1
                              FROM actor_center reach_ac
                              WHERE COALESCE(tl.geom, ul.geom) IS NOT NULL
                                AND pynapli_membership_distance_m(ds.show_distance, reach_ac.geom, COALESCE(tl.geom, ul.geom)) <= ?
                          )
                          OR ${DestinationReachSql.visibleTie(actorExpr = "a.id", targetExpr = "r.user_id")}
                          OR EXISTS (
                              SELECT 1
                              FROM favorite_profiles fav
                              WHERE fav.user_id = a.id
                                AND fav.favorite_user_id = r.user_id
                          )
                      )
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, viewerId)
                    statement.setArray(2, connection.createArrayOf("uuid", userIds.toTypedArray()))
                    statement.setDouble(3, reachMeters.toDouble())
                    statement.executeQuery().use { rs ->
                        buildSet {
                            while (rs.next()) add(rs.getObject(1, UUID::class.java))
                        }
                    }
                }
        }
    }
}
