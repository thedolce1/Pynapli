package com.pynapli.server.grid

import com.pynapli.server.discovery.DiscoveryFilters
import com.pynapli.server.location.BrowseCenter
import com.pynapli.server.testsupport.PynapliTestDatabase
import io.kotest.core.spec.style.StringSpec
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Dense pre-cut (JdbcGridRankSql.rankWithPrecut): the cut rank must return exactly the rows the full
 * rank returns (ids, order, keys, distances) on every page shape. A comparison only proves something
 * when the CUT answered, so every risky shape below also asserts `pass == PRECUT`, under each driver of
 * the hidden-distance set and the tier-1 probe (default, location lookups forced, global set forced).
 *
 * Clusters, each around its own viewer and far from the others (the cut's K counts every stored home):
 *  - A (-122, 37): a dense cluster skewed to the centre with a sparser ring out past the radius, mixing
 *    every rank tier (boosted, pictured and active, no photo, dormant), hidden distance, filtered-out,
 *    blocked and quarantined members and travellers both ways (deep pages, tier 0->1, concurrency);
 *  - B (10, 50): photo-less, every member demoted (the synthetic load seed's shape);
 *  - packed (20, 45): the load seed's one-cell shape, cut by tiebreak;
 *  - W (30, 0): women-heavy, so a gender filter is still accepted by the cut;
 *  - D (40, 0): a pictured active core and a ring of pictured DORMANT and photo-less members, so the
 *    window reaches tier 2 and only the probe (with its dormancy test) can certify it;
 *  - wide (60, 0): over 5,000 homes beyond 100 km so the 250 km step's nearest-first pools cut, with
 *    boosted and hidden-distance members beyond 100 km inside and outside the pools;
 *  - T (80, 0): travellers (home and travel point both in the scan, invisible while travelling,
 *    hiding distance), a travelling viewer and a browse-centre viewer.
 * The reference is the same function with `precut = false`, which runs the full rank SQL unchanged.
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
        val womenViewer = UUID.fromString("00000000-0000-0000-0000-0000000f0006")
        val probeViewer = UUID.fromString("00000000-0000-0000-0000-0000000f0007")
        val probeYes = UUID.fromString("00000000-0000-0000-0000-0000000f0008")
        val wideViewer = UUID.fromString("00000000-0000-0000-0000-0000000f0009")
        val wideBoostIn = UUID.fromString("00000000-0000-0000-0000-0000000f000a")
        val wideBoostOut = UUID.fromString("00000000-0000-0000-0000-0000000f000b")
        val travelViewer = UUID.fromString("00000000-0000-0000-0000-0000000f000c")
        val travelBoth = UUID.fromString("00000000-0000-0000-0000-0000000f000d")
        val travelInvisible = UUID.fromString("00000000-0000-0000-0000-0000000f000e")
        val travelHidden = UUID.fromString("00000000-0000-0000-0000-0000000f000f")
        val travellingViewer = UUID.fromString("00000000-0000-0000-0000-0000000f0010")
        val farHidden = (1..30).map { UUID.fromString("00000000-0000-0000-0000-0000000f1%03d".format(it)) }
        val wideHiddenIn = (1..12).map { UUID.fromString("00000000-0000-0000-0000-0000000f2%03d".format(it)) }
        val wideHiddenOut = (1..12).map { UUID.fromString("00000000-0000-0000-0000-0000000f3%03d".format(it)) }
        val baseLongitude = -122.0
        val baseLatitude = 37.0
        val radius = 25_000
        val wideRadius = 250_000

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

        fun pictured(
            id: UUID,
            name: String,
            longitude: Double,
            latitude: Double,
        ) {
            dataSource.insertDiscoverableUser(id, name, age = 35, longitude = longitude, latitude = latitude)
            dataSource.insertApprovedProfilePhoto(id)
        }

        beforeSpec {
            PynapliTestDatabase.reset()
            dataSource.insertDiscoverableUser(viewer, "Viewer", age = 30, longitude = baseLongitude, latitude = baseLatitude)
            dataSource.seedPrecutCluster("precut-a-", count = 3_000, baseLongitude, baseLatitude, withPhotos = true)

            // Hidden-distance members ~20 km out: their order bucket is uniform over 0-24 km wherever
            // they are, so some must surface on the first page from far outside any small cut.
            farHidden.forEachIndexed { index, id -> pictured(id, "Far $index", longitude = baseLongitude + 0.002 * index, latitude = baseLatitude + 0.18) }
            dataSource.hideDistance(farHidden)
            // A boost 20 km south outranks everyone nearer.
            dataSource.insertDiscoverableUser(farBoosted, "Far boosted", age = 32, longitude = baseLongitude, latitude = baseLatitude - 0.18)
            dataSource.insertBoostActivation(farBoosted)
            listOf(5, 1_709, 2_999).forEach { dataSource.insertBoostActivation(memberId("precut-a-", it)) }
            // Home far away, travelling next to the viewer: ranked where they travel.
            pictured(travellerIn, "Traveller in", longitude = -100.0, latitude = 40.0)
            dataSource.insertActiveTravelLocation(travellerIn, city = "Here", latitude = baseLatitude + 0.004, longitude = baseLongitude + 0.003)
            // Home next to the viewer, travelling far away: never ranked by home.
            pictured(travellerOut, "Traveller out", longitude = baseLongitude + 0.001, latitude = baseLatitude)
            dataSource.insertActiveTravelLocation(travellerOut, city = "Away", latitude = 40.0, longitude = -100.0)
            // Blocks both ways (on otherwise eligible members) and a quarantine.
            blocked.forEachIndexed { index, id ->
                if (index % 2 == 0) dataSource.insertBlock(viewer, id) else dataSource.insertBlock(id, viewer)
            }
            dataSource.setRiskState(memberId("precut-a-", 4), score = 90, tier = "quarantine")

            // B: a photo-less cluster, every member demoted, as in the synthetic load seed.
            dataSource.insertDiscoverableUser(demotedViewer, "Demoted viewer", age = 30, longitude = 10.0, latitude = 50.0)
            dataSource.seedPrecutCluster("precut-b-", count = 800, 10.0, 50.0, withPhotos = false)

            // The load seed's shape (scripts/grid-api-load-test.ps1): everyone packed 0.00008 degrees
            // apart, so almost all of them share bucket 0 and only the tiebreak can cut them.
            dataSource.insertDiscoverableUser(packedViewer, "Packed viewer", age = 30, longitude = 20.0, latitude = 45.0)
            dataSource.insertDenseDiscoverableUsers(count = 2_000, baseLongitude = 20.0, baseLatitude = 45.0)

            // W: 1,200 pictured, active members within ~5.5 km, 40% women.
            dataSource.insertDiscoverableUser(womenViewer, "Women viewer", age = 30, longitude = 30.0, latitude = 0.0)
            dataSource.seedPrecutSquare("precut-w-", count = 1_200, 30.0, 0.0, halfSpanDegrees = 0.05, womenPercent = 40)

            // D: 60 pictured, active members in the viewer's cell (all tier 1), then 1,000 pictured but
            // dormant and 1,000 photo-less members out to ~11 km (all tier 2).
            dataSource.insertDiscoverableUser(probeViewer, "Probe viewer", age = 30, longitude = 40.0, latitude = 0.0)
            dataSource.seedPrecutSquare("precut-d-core-", count = 60, 40.0, 0.0, halfSpanDegrees = 0.003)
            dataSource.seedPrecutSquare("precut-d-dormant-", count = 1_000, 40.0, 0.0, halfSpanDegrees = 0.1, dormant = true)
            dataSource.seedPrecutSquare("precut-d-bare-", count = 1_000, 40.0, 0.0, halfSpanDegrees = 0.1, pictured = false)

            // Wide: 1,000 pictured, active members within ~5.5 km; 5,500 homes 122-200 km out (no
            // profile: they only fill the 5,000-nearest pool); boosted and hidden-distance members at
            // ~105 km (nearer than every ring home: inside the pool) and ~230 km (beyond every ring home:
            // outside it, though inside the 250 km circle).
            dataSource.insertDiscoverableUser(wideViewer, "Wide viewer", age = 30, longitude = 60.0, latitude = 0.0)
            dataSource.seedPrecutSquare("precut-wide-", count = 1_000, 60.0, 0.0, halfSpanDegrees = 0.05)
            dataSource.seedPrecutRing("precut-ring-", count = 5_500, 60.0, 0.0, innerDegrees = 1.1, outerDegrees = 1.8)
            pictured(wideBoostIn, "Wide boost in", longitude = 60.0 - 0.945, latitude = 0.0)
            dataSource.insertBoostActivation(wideBoostIn)
            pictured(wideBoostOut, "Wide boost out", longitude = 62.07, latitude = 0.0)
            dataSource.insertBoostActivation(wideBoostOut)
            wideHiddenIn.forEachIndexed { index, id -> pictured(id, "Wide hidden in $index", longitude = 60.0, latitude = -0.945 - 0.003 * index) }
            wideHiddenOut.forEachIndexed { index, id -> pictured(id, "Wide hidden out $index", longitude = 60.0, latitude = 2.07 + 0.003 * index) }
            dataSource.hideDistance(wideHiddenIn + wideHiddenOut)

            // T: 800 pictured, active members within ~5.5 km, and travellers.
            dataSource.insertDiscoverableUser(travelViewer, "Travel viewer", age = 30, longitude = 80.0, latitude = 0.0)
            dataSource.seedPrecutSquare("precut-t-", count = 800, 80.0, 0.0, halfSpanDegrees = 0.05)
            // Home 3.3 km out and travel point in the viewer's cell: both in the scan, ranked at the travel point.
            pictured(travelBoth, "Travel both", longitude = 80.03, latitude = 0.0)
            dataSource.insertActiveTravelLocation(travelBoth, city = "Here", latitude = 0.001, longitude = 80.002)
            // Travelling next door but not visible while travelling: never ranked.
            pictured(travelInvisible, "Travel invisible", longitude = 80.004, latitude = 0.0)
            dataSource.insertActiveTravelLocation(travelInvisible, city = "Here", latitude = 0.004, longitude = 80.0)
            dataSource.setVisibleWhileTraveling(travelInvisible, false)
            // Home far away, travelling 3 km out, hiding distance: only the hidden-distance set can add them.
            pictured(travelHidden, "Travel hidden", longitude = 100.0, latitude = 10.0)
            dataSource.insertActiveTravelLocation(travelHidden, city = "Here", latitude = 0.02, longitude = 80.02)
            dataSource.hideDistance(listOf(travelHidden))
            // A viewer whose home is 1,100 km away, travelling into T.
            dataSource.insertDiscoverableUser(travellingViewer, "Travelling viewer", age = 30, longitude = 90.0, latitude = 0.0)
            dataSource.insertActiveTravelLocation(travellingViewer, city = "T", latitude = 0.01, longitude = 80.01)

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
            browseCenter: BrowseCenter? = null,
            seam: GridPrecutSeam = GridPrecutSeam.DEFAULT,
        ): GridRankResult =
            dataSource.connection.use { connection ->
                val key = assertNotNull(connection.findGridViewerLocationCacheKey(who, browseCenter))
                connection.queryGridRankTraced(
                    viewerUserId = who,
                    radiusMeters = radiusMeters,
                    limit = limit,
                    filters = filters,
                    userSpecificViewerId = if (perViewer) who else null,
                    orderSeed = key.orderSeed,
                    cursor = cursor,
                    browseCenter = browseCenter,
                    precut = precut,
                    seam = seam,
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
            browseCenter: BrowseCenter? = null,
            seam: GridPrecutSeam = GridPrecutSeam.DEFAULT,
        ): GridRankResult {
            val reference = rank(who, limit, precut = false, filters, perViewer, cursor, radiusMeters, browseCenter)
            assertEquals(GridRankPass.FULL, reference.pass)
            val cut = rank(who, limit, precut = true, filters, perViewer, cursor, radiusMeters, browseCenter, seam)
            assertEquals(reference.rows.map { it.userId }, cut.rows.map { it.userId }, "ids and order (pass ${cut.pass})")
            assertEquals(reference.rows, cut.rows, "keys and distances (pass ${cut.pass})")
            return cut
        }

        // Each source of the hidden-distance set and the probe: default, location lookups, global set.
        val drivers = listOf(GridPrecutSeam.DEFAULT, GridPrecutSeam(globalDriverCap = -1), GridPrecutSeam(globalDriverCap = Int.MAX_VALUE))

        // assertSameAsFull under every driver, and the CUT must have answered (else it proves nothing).
        // [probed]: whether the tier-1 probe must have been what certified it. Returns the default run.
        fun assertCertified(
            who: UUID = viewer,
            limit: Int,
            filters: DiscoveryFilters = DiscoveryFilters(),
            perViewer: Boolean = false,
            cursor: GridCursorAnchor? = null,
            radiusMeters: Int = radius,
            browseCenter: BrowseCenter? = null,
            probed: Boolean? = null,
        ): GridRankResult =
            drivers
                .map { seam ->
                    val cut = assertSameAsFull(who, limit, filters, perViewer, cursor, radiusMeters, browseCenter, seam)
                    assertEquals(GridRankPass.PRECUT, cut.pass, "the cut answered (driver cap ${seam.globalDriverCap})")
                    if (probed != null) assertEquals(probed, cut.probed, "certified by the probe (driver cap ${seam.globalDriverCap})")
                    cut
                }.first()

        // Equal to the full rank under every driver, whichever pass answered.
        fun assertSameAsFullEveryDriver(
            who: UUID = viewer,
            limit: Int,
            filters: DiscoveryFilters = DiscoveryFilters(),
            perViewer: Boolean = false,
            cursor: GridCursorAnchor? = null,
            radiusMeters: Int = radius,
        ): List<GridRankResult> = drivers.map { seam -> assertSameAsFull(who, limit, filters, perViewer, cursor, radiusMeters, seam = seam) }

        fun everyone(
            who: UUID,
            radiusMeters: Int = radius,
        ): List<GridRankRow> = rank(who, limit = 10_000, precut = false, perViewer = true, radiusMeters = radiusMeters).rows

        fun GridRankRow.anchor(): GridCursorAnchor = GridCursorAnchor(boostBucket = boostBucket, orderBucket = orderBucket, userId = userId, orderTiebreak = orderTiebreak)

        "a dense first page is answered by the cut and equals the full rank" {
            val window = assertCertified(limit = 128)
            val cutKm = assertNotNull(window.cutKm)
            assertTrue(cutKm * 1_000 < radius)
            val farBoostedRow = assertNotNull(window.rows.firstOrNull { it.userId == farBoosted }, "a boost 20 km away is on page one")
            assertEquals(0, farBoostedRow.boostBucket)
            assertTrue(farBoostedRow.distanceMeters > cutKm * 1_000, "the boost lies outside the cut")
            // Per viewer (uncached path): self and blocks both ways excluded in SQL, limit + 1.
            assertCertified(limit = 129, perViewer = true)
            // The rank joins ran over a few hundred people, not the 3,000 in the cluster.
            assertTrue(assertNotNull(window.cutSize) < 1_000, "cut size ${window.cutSize}")
        }

        "deep pages are answered by the cut and equal the full rank" {
            val all = everyone(viewer)
            assertTrue(all.size > 1_000)
            val allIds = all.map { it.userId }
            assertTrue(travellerIn in allIds, "a traveller is ranked where they travel")
            assertFalse(travellerOut in allIds, "a traveller is never ranked by home")
            blocked.forEach { assertFalse(it in allIds, "blocked either way") }
            val exclusionFree = rank(viewer, limit = 10_000, precut = false).rows.map { it.userId }
            blocked.forEach { assertTrue(it in exclusionFree, "a block is per viewer, never in the shared window SQL") }
            val firstDemoted = all.indexOfFirst { it.boostBucket == 2 }
            assertTrue(firstDemoted > 300)
            // Tier-1 cursors leaving far more than a page: accepted on the cut's bound.
            listOf(127, 300).forEach { at ->
                assertEquals(1, all[at].boostBucket)
                assertCertified(limit = 129, perViewer = true, cursor = all[at].anchor(), probed = false)
            }
            // A tier-2 cursor: every outsider still to come is tier 2, so no probe is needed.
            assertCertified(limit = 129, perViewer = true, cursor = all[firstDemoted + 50].anchor(), probed = false)
            // Fewer rows left than a page: never accepted (a short window means "this is everyone").
            val tail = assertSameAsFull(limit = 129, perViewer = true, cursor = all[all.size - 60].anchor())
            assertEquals(GridRankPass.FULL, tail.pass)
        }

        "a cursor exactly at the tier 0 to 1 boundary is answered by the cut" {
            val all = everyone(viewer)
            val lastBoosted = all.indexOfLast { it.boostBucket == 0 }
            assertTrue(lastBoosted >= 1, "the seed boosts several members")
            assertEquals(1, all[lastBoosted + 1].boostBucket)
            assertCertified(limit = 129, perViewer = true, cursor = all[lastBoosted].anchor())
        }

        "a selective filter equals the full rank" {
            val women = DiscoveryFilters(genders = setOf("woman"))
            assertSameAsFullEveryDriver(limit = 128, filters = women)
            assertSameAsFullEveryDriver(limit = 129, filters = women, perViewer = true)
            assertSameAsFullEveryDriver(limit = 129, filters = DiscoveryFilters(minimumAge = 48, genders = setOf("woman")), perViewer = true)
        }

        "a selective filter in a women-heavy cluster is answered by the cut" {
            val women = DiscoveryFilters(genders = setOf("woman"))
            val window = assertCertified(who = womenViewer, limit = 128, filters = women)
            assertEquals(128, window.rows.size)
            assertCertified(who = womenViewer, limit = 129, filters = women, perViewer = true)
        }

        "a count-sized window equals the full rank" {
            val window = assertSameAsFull(limit = 501, perViewer = true)
            // People hiding distance sit at a bucket unrelated to where they are, and still match.
            assertTrue(window.rows.any { !it.showDistance && it.distanceMeters >= it.orderBucket + 1_000 })
        }

        "a 250 km step equals the full rank" {
            assertSameAsFullEveryDriver(limit = 128, radiusMeters = wideRadius)
            assertSameAsFullEveryDriver(limit = 129, radiusMeters = wideRadius, perViewer = true)
        }

        "a 250 km step whose pools cut is answered by the cut and keeps the pool membership" {
            val all = everyone(wideViewer, radiusMeters = wideRadius).map { it.userId }
            // The pools cut: members inside the 250 km circle but beyond the 5,000 nearest homes are out.
            assertTrue(wideBoostIn in all, "a boost ~105 km out is in the pool")
            assertFalse(wideBoostOut in all, "a boost ~230 km out is beyond the pool")
            wideHiddenIn.forEach { assertTrue(it in all, "a hidden-distance member ~105 km out is in the pool") }
            wideHiddenOut.forEach { assertFalse(it in all, "a hidden-distance member ~230 km out is beyond the pool") }
            val window = assertCertified(who = wideViewer, limit = 128, radiusMeters = wideRadius)
            assertEquals(wideBoostIn, window.rows.first().userId)
            assertTrue(assertNotNull(window.cutKm) < 100)
            assertCertified(who = wideViewer, limit = 129, radiusMeters = wideRadius, perViewer = true)
        }

        "an all-demoted cluster is answered by the cut, certified by the probe" {
            val window = assertCertified(who = demotedViewer, limit = 128, probed = true)
            assertTrue(window.rows.all { it.boostBucket == 2 })
            assertCertified(who = demotedViewer, limit = 129, perViewer = true, probed = true)
            // The same on a 250 km step (the probe's wide candidate set).
            assertCertified(who = demotedViewer, limit = 128, radiusMeters = wideRadius, probed = true)
        }

        "pictured but dormant members outside the cut do not block the probe" {
            val window = assertCertified(who = probeViewer, limit = 128, probed = true)
            assertEquals(60, window.rows.count { it.boostBucket == 1 }, "the pictured, active core is tier 1")
            assertEquals(2, window.rows.last().boostBucket)
            assertTrue(assertNotNull(window.cutSize) < 1_500, "cut size ${window.cutSize}")
            assertCertified(who = probeViewer, limit = 129, perViewer = true, probed = true)
        }

        "a cursor exactly at the tier 1 to 2 boundary is certified by the probe" {
            val all = everyone(probeViewer)
            val lastTierOne = all.indexOfLast { it.boostBucket == 1 }
            assertEquals(59, lastTierOne)
            assertEquals(2, all[lastTierOne + 1].boostBucket)
            assertCertified(who = probeViewer, limit = 129, perViewer = true, cursor = all[lastTierOne].anchor(), probed = true)
            // A late tier-1 cursor whose page crosses from tier 1 into tier 2: certified by the probe.
            assertCertified(who = probeViewer, limit = 129, perViewer = true, cursor = all[lastTierOne - 10].anchor(), probed = true)
        }

        "a pictured, active member just outside the cut forces a bigger cut or the full rank, still exact" {
            pictured(probeYes, "Probe yes", longitude = 40.09, latitude = 0.0)
            try {
                assertSameAsFullEveryDriver(who = probeViewer, limit = 128).forEach { result ->
                    val row = assertNotNull(result.rows.firstOrNull { it.userId == probeYes }, "the far tier-1 member is on page one")
                    assertEquals(1, row.boostBucket)
                    assertTrue(row.orderBucket >= 9_000, "it sits ~10 km out")
                    if (result.pass == GridRankPass.PRECUT) assertTrue(assertNotNull(result.cutKm) * 1_000 > row.orderBucket)
                }
                assertSameAsFullEveryDriver(who = probeViewer, limit = 129, perViewer = true)
            } finally {
                // Dormant from here on (no activity row), so it no longer counts as tier 1 anywhere.
                dataSource.setUserCreatedDaysAgo(probeYes, 90)
            }
        }

        "travellers and travelling or browsing viewers are answered by the cut" {
            val window = assertCertified(who = travelViewer, limit = 128)
            val both = assertNotNull(window.rows.firstOrNull { it.userId == travelBoth }, "ranked at the travel point in the viewer's cell")
            assertTrue(both.visiting)
            // V187: a same-cell member who shows distance sorts in the "1 km" label bucket.
            assertEquals(1_000, both.orderBucket)
            assertCertified(who = travelViewer, limit = 129, perViewer = true)
            val all = everyone(travelViewer).map { it.userId }
            assertFalse(travelInvisible in all, "not visible while travelling")
            assertTrue(travelHidden in all, "a hidden-distance traveller is ranked where they travel")
            // A travelling viewer is ranked from the travel point.
            assertCertified(who = travellingViewer, limit = 128)
            assertCertified(who = travellingViewer, limit = 129, perViewer = true)
            // A browse centre replaces the viewer's own centre (viewer A browsing T).
            val browse = BrowseCenter(latitude = 0.0, longitude = 80.0)
            assertCertified(limit = 128, browseCenter = browse)
            assertCertified(limit = 129, perViewer = true, browseCenter = browse)
        }

        "a cluster packed into one cell is cut by tiebreak and equals the full rank" {
            val window = assertCertified(who = packedViewer, limit = 128)
            assertTrue(assertNotNull(window.cutSize) < 1_000, "cut size ${window.cutSize}")
            assertCertified(who = packedViewer, limit = 129, perViewer = true)
            val all = everyone(packedViewer)
            assertSameAsFull(who = packedViewer, limit = 129, perViewer = true, cursor = all[700].anchor())
        }

        // SEC-5 review #6: the cut snaps up to an order-bucket edge (2 km at least), so a cap strictly inside
        // the radius sent every 2 km request to the full rank, in exactly the dense metros the cut is for.
        "the 2 km step in a dense cluster is answered by the cut" {
            val window = assertCertified(who = packedViewer, limit = 128, radiusMeters = 2_000)
            assertEquals(2, window.cutKm)
            assertTrue(assertNotNull(window.cutSize) < 1_000, "cut size ${window.cutSize}")
            assertCertified(who = packedViewer, limit = 129, perViewer = true, radiusMeters = 2_000)
        }

        "a move or a boost committed between the cut and the rank leaves no holes (one snapshot)" {
            val before = rank(viewer, limit = 128, precut = false)
            // A tier-1 member on the page, so inside the cut: boosting it would reorder the page.
            val inCut = before.rows.first { it.boostBucket == 1 }.userId
            var fired = 0
            val seam =
                GridPrecutSeam(
                    afterCut = {
                        if (fired++ == 0) {
                            // Another connection, autocommit: committed before the cut is ranked.
                            dataSource.moveHome(viewer, longitude = baseLongitude, latitude = baseLatitude + 0.2)
                            dataSource.insertBoostActivation(inCut)
                        }
                    },
                )
            try {
                val during = rank(viewer, limit = 128, precut = true, seam = seam)
                assertEquals(1, fired, "the hook ran once, between the cut and its rank")
                assertEquals(GridRankPass.PRECUT, during.pass)
                assertEquals(before.rows, during.rows, "the page is the full rank of the snapshot at transaction start")
                val after = rank(viewer, limit = 128, precut = false)
                assertNotEquals(before.rows, after.rows, "the committed change is visible afterwards")
            } finally {
                dataSource.moveHome(viewer, longitude = baseLongitude, latitude = baseLatitude)
                dataSource.deleteBoosts(inCut)
            }
            assertEquals(before.rows, rank(viewer, limit = 128, precut = false).rows, "state restored")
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
            connection.insertBulkProfilePhotos(tag, count, onlyWhere = "i % 3 <> 0")
        }
    }
}

/**
 * [count] members spread evenly over a square of half-side [halfSpanDegrees] around a point, in bulk.
 * Ids are md5([tag] || index) as uuid. All show distance, are Grid-visible and not incognito, aged
 * 30-49; [womenPercent] of them are women (the rest men); with [pictured] each has an approved public
 * photo; with [dormant] each was created 90 days ago with no activity (tier 2), else created now.
 */
private fun DataSource.seedPrecutSquare(
    tag: String,
    count: Int,
    centerLongitude: Double,
    centerLatitude: Double,
    halfSpanDegrees: Double,
    womenPercent: Int = 0,
    pictured: Boolean = true,
    dormant: Boolean = false,
) {
    connection.use { connection ->
        connection.execBinds(
            """
            INSERT INTO users (id, status, created_at)
            SELECT md5(?::text || i)::uuid, 'active',
                   CASE WHEN ?::boolean THEN now() - interval '90 days' ELSE now() END
            FROM generate_series(1, ?::integer) AS i
            """.trimIndent(),
            tag,
            dormant,
            count,
        )
        connection.execBinds(
            """
            INSERT INTO profiles (user_id, display_name, display_age, relationship_context, moderation_status, visibility_status, gender)
            SELECT md5(?::text || i)::uuid, 'S' || i, 30 + i % 20, 'single', 'approved', 'visible',
                   CASE WHEN i % 100 < ?::integer THEN 'woman' ELSE 'man' END
            FROM generate_series(1, ?::integer) AS i
            """.trimIndent(),
            tag,
            womenPercent,
            count,
        )
        connection.execBinds(
            """
            INSERT INTO discovery_settings (user_id, grid_visible, swipe_visible, incognito, show_distance)
            SELECT md5(?::text || i)::uuid, true, true, false, true
            FROM generate_series(1, ?::integer) AS i
            """.trimIndent(),
            tag,
            count,
        )
        connection.execBinds(
            """
            INSERT INTO user_locations (user_id, geom, location_source, accuracy_meters)
            SELECT md5(?::text || i)::uuid,
                   ST_SetSRID(
                       ST_MakePoint(
                           ?::double precision
                               + ((((i * 7919) % 1000) / 1000.0 - 0.5)::double precision * 2.0::double precision * ?::double precision),
                           ?::double precision
                               + ((((i * 104729) % 997) / 997.0 - 0.5)::double precision * 2.0::double precision * ?::double precision)
                       ),
                       4326
                   )::geography,
                   'gps', 12
            FROM generate_series(1, ?::integer) AS i
            """.trimIndent(),
            tag,
            centerLongitude,
            halfSpanDegrees,
            centerLatitude,
            halfSpanDegrees,
            count,
        )
        if (pictured) connection.insertBulkProfilePhotos(tag, count, onlyWhere = "true")
    }
}

/**
 * [count] bare homes (a users row and a location, no profile, so never ranked) on a ring between
 * [innerDegrees] and [outerDegrees] around a point: they only fill a wide step's nearest-first pool.
 */
private fun DataSource.seedPrecutRing(
    tag: String,
    count: Int,
    centerLongitude: Double,
    centerLatitude: Double,
    innerDegrees: Double,
    outerDegrees: Double,
) {
    connection.use { connection ->
        connection.execBinds(
            """
            INSERT INTO users (id, status)
            SELECT md5(?::text || i)::uuid, 'active'
            FROM generate_series(1, ?::integer) AS i
            """.trimIndent(),
            tag,
            count,
        )
        connection.execBinds(
            """
            INSERT INTO user_locations (user_id, geom, location_source, accuracy_meters)
            SELECT ring.id,
                   ST_SetSRID(
                       ST_MakePoint(?::double precision + ring.r * cos(ring.theta), ?::double precision + ring.r * sin(ring.theta)),
                       4326
                   )::geography,
                   'gps', 12
            FROM (
                SELECT md5(?::text || i)::uuid AS id,
                       ?::double precision + (?::double precision - ?::double precision)
                           * (((i * 7919) % 1000) / 1000.0)::double precision AS r,
                       2.0::double precision * pi() * (((i * 104729) % 997) / 997.0)::double precision AS theta
                FROM generate_series(1, ?::integer) AS i
            ) ring
            """.trimIndent(),
            centerLongitude,
            centerLatitude,
            tag,
            innerDegrees,
            outerDegrees,
            innerDegrees,
            count,
        )
    }
}

/** One approved, ready, visible public photo for each md5([tag] || i) member matching [onlyWhere] (SQL on i). */
private fun java.sql.Connection.insertBulkProfilePhotos(
    tag: String,
    count: Int,
    onlyWhere: String,
) {
    // Same rows insertApprovedProfilePhoto writes, in bulk.
    execBinds(
        """
        INSERT INTO media_assets (
            id, owner_user_id, media_type, storage_provider, storage_bucket,
            storage_object_key, content_type, byte_size, processing_status, moderation_status, intended_album_kind
        )
        SELECT md5('asset-' || ?::text || i)::uuid, md5(?::text || i)::uuid, 'image', 'gcs', 'pynapli-local-media',
               'media/precut/' || ?::text || '/' || i, 'image/jpeg', 1024, 'ready', 'approved', 'profile'
        FROM generate_series(1, ?::integer) AS i
        WHERE $onlyWhere
        """.trimIndent(),
        tag,
        tag,
        tag,
        count,
    )
    execBinds(
        """
        INSERT INTO media_albums (id, owner_user_id, kind, title, visibility_status)
        SELECT md5('album-' || ?::text || i)::uuid, md5(?::text || i)::uuid, 'profile', 'Profile', 'visible'
        FROM generate_series(1, ?::integer) AS i
        WHERE $onlyWhere
        """.trimIndent(),
        tag,
        tag,
        count,
    )
    execBinds(
        """
        INSERT INTO media_album_items (album_id, media_asset_id, owner_user_id, sort_order)
        SELECT md5('album-' || ?::text || i)::uuid, md5('asset-' || ?::text || i)::uuid, md5(?::text || i)::uuid, 0
        FROM generate_series(1, ?::integer) AS i
        WHERE $onlyWhere
        """.trimIndent(),
        tag,
        tag,
        tag,
        count,
    )
}

private fun java.sql.Connection.execBinds(
    sql: String,
    vararg binds: Any,
) {
    prepareStatement(sql).use { statement ->
        binds.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
        statement.executeUpdate()
    }
}

private fun DataSource.hideDistance(ids: List<UUID>) {
    connection.use { connection ->
        connection.prepareStatement("UPDATE discovery_settings SET show_distance = false WHERE user_id = ANY(?)").use { statement ->
            statement.setArray(1, connection.createArrayOf("uuid", ids.toTypedArray()))
            statement.executeUpdate()
        }
    }
}

/** A direct placement (only geom written): public and own cell at once (V134 trigger). */
private fun DataSource.moveHome(
    userId: UUID,
    longitude: Double,
    latitude: Double,
) {
    connection.use { connection ->
        connection
            .prepareStatement("UPDATE user_locations SET geom = ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography WHERE user_id = ?")
            .use { statement ->
                statement.setDouble(1, longitude)
                statement.setDouble(2, latitude)
                statement.setObject(3, userId)
                statement.executeUpdate()
            }
    }
}

private fun DataSource.deleteBoosts(userId: UUID) {
    connection.use { connection ->
        connection.prepareStatement("DELETE FROM boost_activations WHERE user_id = ?").use { statement ->
            statement.setObject(1, userId)
            statement.executeUpdate()
        }
    }
}
