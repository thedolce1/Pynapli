package com.pynapli.server.grid

import com.pynapli.server.discovery.DiscoveryFilters
import com.pynapli.server.testsupport.PynapliTestDatabase
import io.kotest.core.spec.style.StringSpec
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Dense pre-cut (JdbcGridRankSql.rankWithPrecut): the cut rank must return exactly the rows the full
 * rank returns (ids, order, keys, distances) on every page shape, and must actually be the pass that
 * answers a dense first page. The seed is a dense cluster skewed to the centre with a sparser ring out
 * past the radius, mixing every rank tier (boosted, pictured and active, no photo, dormant), people who
 * hide distance (whose order bucket ignores where they are), filtered-out and blocked members, a
 * quarantined member and travellers both ways, plus a second, photo-less cluster where every member is
 * demoted (the synthetic load seed's shape). The reference is the same function with `precut = false`,
 * which runs the full rank SQL unchanged.
 */
class GridRankPrecutEquivalenceTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        val viewer = UUID.fromString("00000000-0000-0000-0000-0000000f0000")
        val demotedViewer = UUID.fromString("00000000-0000-0000-0000-0000000f0001")
        val farBoosted = UUID.fromString("00000000-0000-0000-0000-0000000f0002")
        val travellerIn = UUID.fromString("00000000-0000-0000-0000-0000000f0003")
        val travellerOut = UUID.fromString("00000000-0000-0000-0000-0000000f0004")
        val packedViewer = UUID.fromString("00000000-0000-0000-0000-0000000f0005")
        val farHidden =(1..30).map { UUID.fromString("00000000-0000-0000-0000-0000000f1%03d".format(it)) }
        val baseLongitude = -122.0
        val baseLatitude = 37.0
        val radius = 25_000

        fun memberId(
            tag: String,
            index: Int,
        ): UUID =
            dataSource.connection.use { connection ->
                connection.prepareStatement("SELECT md5(?::text || ?::integer)::uuid").use { statement ->
                    statement.setString(1, tag)
                    statement.setInt(2, index)
                    statement.executeQuery().use { rs ->
                        rs.next()
                        rs.getObject(1, UUID::class.java)
                    }
                }
            }

        // Eligible, pictured, active core members (index % 10 == 0 sits nearest the centre).
        val blocked by lazy { listOf(10, 20, 30, 40).map { memberId("precut-a-", it) } }

        beforeSpec {
            PynapliTestDatabase.reset()
            dataSource.insertDiscoverableUser(viewer, "Viewer", age = 30, longitude = baseLongitude, latitude = baseLatitude)
            dataSource.seedPrecutCluster("precut-a-", count = 3_000, baseLongitude, baseLatitude, withPhotos = true)

            // Hidden-distance members ~20 km out: their order bucket is uniform over 0-24 km wherever
            // they are, so some must surface on the first page from far outside any small cut.
            farHidden.forEachIndexed { index, id ->
                dataSource.insertDiscoverableUser(id, "Far $index", age = 31, longitude = baseLongitude + 0.002 * index, latitude = baseLatitude + 0.18)
                dataSource.insertApprovedProfilePhoto(id)
            }
            dataSource.connection.use { connection ->
                connection.prepareStatement("UPDATE discovery_settings SET show_distance = false WHERE user_id = ANY(?)").use { statement ->
                    statement.setArray(1, connection.createArrayOf("uuid", farHidden.toTypedArray()))
                    statement.executeUpdate()
                }
            }
            // A boost 20 km south outranks everyone nearer.
            dataSource.insertDiscoverableUser(farBoosted, "Far boosted", age = 32, longitude = baseLongitude, latitude = baseLatitude - 0.18)
            dataSource.insertBoostActivation(farBoosted)
            listOf(5, 1_709, 2_999).forEach { dataSource.insertBoostActivation(memberId("precut-a-", it)) }
            // Home far away, travelling next to the viewer: ranked where they travel.
            dataSource.insertDiscoverableUser(travellerIn, "Traveller in", age = 33, longitude = -100.0, latitude = 40.0)
            dataSource.insertApprovedProfilePhoto(travellerIn)
            dataSource.insertActiveTravelLocation(travellerIn, city = "Here", latitude = baseLatitude + 0.004, longitude = baseLongitude + 0.003)
            // Home next to the viewer, travelling far away: never ranked by home.
            dataSource.insertDiscoverableUser(travellerOut, "Traveller out", age = 34, longitude = baseLongitude + 0.001, latitude = baseLatitude)
            dataSource.insertApprovedProfilePhoto(travellerOut)
            dataSource.insertActiveTravelLocation(travellerOut, city = "Away", latitude = 40.0, longitude = -100.0)
            // Blocks both ways (on otherwise eligible members) and a quarantine.
            blocked.forEachIndexed { index, id ->
                if (index % 2 == 0) dataSource.insertBlock(viewer, id) else dataSource.insertBlock(id, viewer)
            }
            dataSource.setRiskState(memberId("precut-a-", 4), score = 90, tier = "quarantine")

            // A photo-less cluster: every member demoted, as in the synthetic load seed.
            dataSource.insertDiscoverableUser(demotedViewer, "Demoted viewer", age = 30, longitude = 10.0, latitude = 50.0)
            dataSource.seedPrecutCluster("precut-b-", count = 800, 10.0, 50.0, withPhotos = false)

            // The load seed's shape (scripts/grid-api-load-test.ps1): everyone packed 0.00008 degrees
            // apart, so almost all of them share bucket 0 and only the tiebreak can cut them.
            dataSource.insertDiscoverableUser(packedViewer, "Packed viewer", age = 30, longitude = 20.0, latitude = 45.0)
            dataSource.insertDenseDiscoverableUsers(count = 2_000, baseLongitude = 20.0, baseLatitude = 45.0)
            dataSource.analyzeGridPlannerTables()
        }

        fun rank(
            who: UUID,
            limit: Int,
            precut: Boolean,
            filters: DiscoveryFilters = DiscoveryFilters(),
            perViewer: Boolean = false,
            cursor: GridCursorAnchor? = null,
            radiusMeters: Int = radius,
        ): GridRankResult =
            dataSource.connection.use { connection ->
                val key = assertNotNull(connection.findGridViewerLocationCacheKey(who))
                connection.queryGridRankTraced(
                    viewerUserId = who,
                    radiusMeters = radiusMeters,
                    limit = limit,
                    filters = filters,
                    userSpecificViewerId = if (perViewer) who else null,
                    orderSeed = key.orderSeed,
                    cursor = cursor,
                    precut = precut,
                )
            }

        // The cut answer must equal the full rank row for row; returns the cut result.
        fun assertSameAsFull(
            who: UUID = viewer,
            limit: Int,
            filters: DiscoveryFilters = DiscoveryFilters(),
            perViewer: Boolean = false,
            cursor: GridCursorAnchor? = null,
            radiusMeters: Int = radius,
        ): GridRankResult {
            val reference = rank(who, limit, precut = false, filters, perViewer, cursor, radiusMeters)
            assertEquals(GridRankPass.FULL, reference.pass)
            val cut = rank(who, limit, precut = true, filters, perViewer, cursor, radiusMeters)
            assertEquals(reference.rows.map { it.userId }, cut.rows.map { it.userId }, "ids and order (pass ${cut.pass})")
            assertEquals(reference.rows, cut.rows, "keys and distances (pass ${cut.pass})")
            return cut
        }

        fun GridRankRow.anchor(): GridCursorAnchor =
            GridCursorAnchor(boostBucket = boostBucket, orderBucket = orderBucket, userId = userId, orderTiebreak = orderTiebreak)

        "a dense first page is answered by the cut and equals the full rank" {
            val window = assertSameAsFull(limit = 128)
            assertEquals(GridRankPass.PRECUT, window.pass)
            val cutKm = assertNotNull(window.cutKm)
            assertTrue(cutKm * 1_000 < radius)
            val farBoostedRow = assertNotNull(window.rows.firstOrNull { it.userId == farBoosted }, "a boost 20 km away is on page one")
            assertEquals(0, farBoostedRow.boostBucket)
            assertTrue(farBoostedRow.distanceMeters > cutKm * 1_000, "the boost lies outside the cut")
            // Per viewer (uncached path): self and blocks both ways excluded in SQL, limit + 1.
            val perViewer = assertSameAsFull(limit = 129, perViewer = true)
            assertEquals(GridRankPass.PRECUT, perViewer.pass)
            // The rank joins ran over a few hundred people, not the 3,000 in the cluster.
            assertTrue(assertNotNull(window.cutSize) < 1_000, "cut size ${window.cutSize}")
        }

        "deep pages past the window, including a tier-2 cursor, equal the full rank" {
            val everyone = rank(viewer, limit = 3_500, precut = false, perViewer = true).rows
            assertTrue(everyone.size > 1_000)
            val everyoneIds = everyone.map { it.userId }
            assertTrue(travellerIn in everyoneIds, "a traveller is ranked where they travel")
            assertFalse(travellerOut in everyoneIds, "a traveller is never ranked by home")
            blocked.forEach { assertFalse(it in everyoneIds, "blocked either way") }
            val exclusionFree = rank(viewer, limit = 3_500, precut = false).rows.map { it.userId }
            blocked.forEach { assertTrue(it in exclusionFree, "a block is per viewer, never in the shared window SQL") }
            val firstDemoted = everyone.indexOfFirst { it.boostBucket == 2 }
            assertTrue(firstDemoted > 0)
            listOf(127, 300, firstDemoted + 50, everyone.size - 60).forEach { at ->
                assertSameAsFull(limit = 129, perViewer = true, cursor = everyone[at].anchor())
            }
        }

        "a selective filter equals the full rank" {
            val women = DiscoveryFilters(genders = setOf("woman"))
            assertSameAsFull(limit = 128, filters = women)
            assertSameAsFull(limit = 129, filters = women, perViewer = true)
            assertSameAsFull(limit = 129, filters = DiscoveryFilters(minimumAge = 48, genders = setOf("woman")), perViewer = true)
        }

        "a count-sized window equals the full rank" {
            val window = assertSameAsFull(limit = 501, perViewer = true)
            // People hiding distance sit at a bucket unrelated to where they are, and still match.
            assertTrue(window.rows.any { !it.showDistance && it.distanceMeters >= it.orderBucket + 1_000 })
        }

        "a 250 km step equals the full rank" {
            assertSameAsFull(limit = 128, radiusMeters = 250_000)
            assertSameAsFull(limit = 129, radiusMeters = 250_000, perViewer = true)
        }

        "an all-demoted cluster is answered by the cut and equals the full rank" {
            val window = assertSameAsFull(who = demotedViewer, limit = 128)
            assertEquals(GridRankPass.PRECUT, window.pass)
            assertTrue(window.rows.all { it.boostBucket == 2 })
            assertSameAsFull(who = demotedViewer, limit = 129, perViewer = true)
        }

        "a cluster packed into one cell is cut by tiebreak and equals the full rank" {
            val window = assertSameAsFull(who = packedViewer, limit = 128)
            assertEquals(GridRankPass.PRECUT, window.pass)
            assertTrue(assertNotNull(window.cutSize) < 1_000, "cut size ${window.cutSize}")
            assertSameAsFull(who = packedViewer, limit = 129, perViewer = true)
            val everyone = rank(packedViewer, limit = 2_100, precut = false, perViewer = true).rows
            assertSameAsFull(who = packedViewer, limit = 129, perViewer = true, cursor = everyone[700].anchor())
        }
    })

/**
 * [count] members around a point in bulk: a dense core (within ~9 km, denser toward the centre) and,
 * for every tenth member, a ring out to ~30 km (some past a 25 km radius). Deterministic per index:
 * every 13th hides distance, every 17th is a woman (the rest men), every 7th is dormant (created 90
 * days ago, no activity), every 50th (+1) incognito and (+2) off the Grid, and with [withPhotos] two in
 * three have an approved public photo. Ids are md5([tag] || index) as uuid.
 */
private fun DataSource.seedPrecutCluster(
    tag: String,
    count: Int,
    baseLongitude: Double,
    baseLatitude: Double,
    withPhotos: Boolean,
) {
    connection.use { connection ->
        fun exec(
            sql: String,
            tagBinds: Int,
            withBase: Boolean = false,
        ) {
            connection.prepareStatement(sql).use { statement ->
                var index = 1
                repeat(tagBinds) { statement.setString(index++, tag) }
                if (withBase) {
                    statement.setDouble(index++, baseLongitude)
                    statement.setDouble(index++, baseLatitude)
                }
                statement.setInt(index, count)
                statement.executeUpdate()
            }
        }
        exec(
            """
            INSERT INTO users (id, status, created_at)
            SELECT md5(?::text || i)::uuid, 'active',
                   CASE WHEN i % 7 = 0 THEN now() - interval '90 days' ELSE now() END
            FROM generate_series(1, ?) AS i
            """.trimIndent(),
            tagBinds = 1,
        )
        exec(
            """
            INSERT INTO profiles (user_id, display_name, display_age, relationship_context, moderation_status, visibility_status, gender)
            SELECT md5(?::text || i)::uuid, 'M' || i, 30 + i % 20, 'single', 'approved', 'visible',
                   CASE WHEN i % 17 = 0 THEN 'woman' ELSE 'man' END
            FROM generate_series(1, ?) AS i
            """.trimIndent(),
            tagBinds = 1,
        )
        exec(
            """
            INSERT INTO discovery_settings (user_id, grid_visible, swipe_visible, incognito, show_distance)
            SELECT md5(?::text || i)::uuid, i % 50 <> 2, true, i % 50 = 1, i % 13 <> 0
            FROM generate_series(1, ?) AS i
            """.trimIndent(),
            tagBinds = 1,
        )
        exec(
            """
            INSERT INTO user_locations (user_id, geom, location_source, accuracy_meters)
            SELECT md5(?::text || i)::uuid,
                   ST_SetSRID(
                       ST_MakePoint(
                           ?::double precision + ((((i * 7919) % 1000) / 1000.0 - 0.5)
                               * CASE WHEN i % 10 = 9 THEN 0.5 ELSE 0.2 * ((i % 10) + 1) / 10.0 END)::double precision,
                           ?::double precision + ((((i * 104729) % 997) / 997.0 - 0.5)
                               * CASE WHEN i % 10 = 9 THEN 0.4 ELSE 0.16 * ((i % 10) + 1) / 10.0 END)::double precision
                       ),
                       4326
                   )::geography,
                   'gps', 12
            FROM generate_series(1, ?) AS i
            """.trimIndent(),
            tagBinds = 1,
            withBase = true,
        )
        if (withPhotos) {
            // Same rows insertApprovedProfilePhoto writes, in bulk.
            exec(
                """
                INSERT INTO media_assets (
                    id, owner_user_id, media_type, storage_provider, storage_bucket,
                    storage_object_key, content_type, byte_size, processing_status, moderation_status, intended_album_kind
                )
                SELECT md5('asset-' || ?::text || i)::uuid, md5(?::text || i)::uuid, 'image', 'gcs', 'pynapli-local-media',
                       'media/precut/' || ?::text || '/' || i, 'image/jpeg', 1024, 'ready', 'approved', 'profile'
                FROM generate_series(1, ?) AS i
                WHERE i % 3 <> 0
                """.trimIndent(),
                tagBinds = 3,
            )
            exec(
                """
                INSERT INTO media_albums (id, owner_user_id, kind, title, visibility_status)
                SELECT md5('album-' || ?::text || i)::uuid, md5(?::text || i)::uuid, 'profile', 'Profile', 'visible'
                FROM generate_series(1, ?) AS i
                WHERE i % 3 <> 0
                """.trimIndent(),
                tagBinds = 2,
            )
            exec(
                """
                INSERT INTO media_album_items (album_id, media_asset_id, owner_user_id, sort_order)
                SELECT md5('album-' || ?::text || i)::uuid, md5('asset-' || ?::text || i)::uuid, md5(?::text || i)::uuid, 0
                FROM generate_series(1, ?) AS i
                WHERE i % 3 <> 0
                """.trimIndent(),
                tagBinds = 3,
            )
        }
    }
}
