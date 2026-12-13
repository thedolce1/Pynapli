package com.pynapli.server.tonight

import com.pynapli.server.grid.insertActiveTravelLocation
import com.pynapli.server.grid.insertApprovedProfilePhoto
import com.pynapli.server.grid.moveUser
import com.pynapli.server.grid.setProfileBoundaries
import com.pynapli.server.grid.setProfileExperienceLevel
import com.pynapli.server.grid.setProfileLifestyleTags
import com.pynapli.server.grid.setProfileOrientation
import com.pynapli.server.media.MediaAssetUrlResolver
import com.pynapli.server.presence.PresenceService
import com.pynapli.server.safety.JdbcBlockRepository
import com.pynapli.server.safety.JdbcHiddenProfileRepository
import com.pynapli.server.testsupport.PynapliTestDatabase
import io.kotest.core.spec.style.StringSpec
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * PT-3 Playing Tonight feed integration tests. Mirrors the Grid repository test
 * setup (PostGIS Testcontainer + Flyway) and exercises [TonightFeedService] over a
 * real [JdbcTonightFeedRepository], with MockK presence + a fake media resolver.
 */
class TonightFeedServiceIntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        beforeTest {
            PynapliTestDatabase.reset()
        }

        // Viewer + nearby reference point (Paris-ish). Owners are placed near or far.
        val viewerLon = 2.3522
        val viewerLat = 48.8566

        fun service(
            online: Set<UUID> = emptySet(),
            presenceVisibility: com.pynapli.server.presence.PresenceVisibility? = null,
        ): TonightFeedService {
            val presence = mockk<PresenceService>()
            coEvery { presence.onlineUserIds(any()) } answers {
                val ids = firstArg<Collection<UUID>>()
                ids.filterTo(mutableSetOf()) { it in online }
            }
            return TonightFeedService(
                repository = JdbcTonightFeedRepository(dataSource),
                presenceService = presence,
                mediaAssetUrlResolver = FakeMediaResolver,
                blockRepository = JdbcBlockRepository(dataSource),
                hiddenProfileRepository = JdbcHiddenProfileRepository(dataSource),
                presenceVisibility = presenceVisibility,
            )
        }

        "SEC-7 (#16): a together partner's dot passes the Grid's presence gate; an incognito partner shows none" {
            runBlocking {
                val viewer = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                val cleanOwner = UUID.randomUUID()
                val cleanPartner = UUID.randomUUID()
                val incognitoOwner = UUID.randomUUID()
                val incognitoPartner = UUID.randomUUID()
                dataSource.seedDiscoverableUser(cleanOwner, "Clean", viewerLon + 0.001, viewerLat)
                dataSource.seedDiscoverableUser(cleanPartner, "Clean P", viewerLon + 0.001, viewerLat)
                dataSource.seedDiscoverableUser(incognitoOwner, "Owner", viewerLon + 0.001, viewerLat)
                dataSource.seedDiscoverableUser(incognitoPartner, "Incognito P", viewerLon + 0.001, viewerLat)
                dataSource.setTonightTestIncognito(incognitoPartner)
                dataSource.insertActiveTogetherSession(cleanOwner, cleanPartner, intent = "together")
                dataSource.insertActiveTogetherSession(incognitoOwner, incognitoPartner, intent = "together")
                val everyone = setOf(cleanOwner, cleanPartner, incognitoOwner, incognitoPartner)

                val gated =
                    service(
                        online = everyone,
                        presenceVisibility =
                            com.pynapli.server.presence
                                .JdbcPresenceVisibility(dataSource),
                    ).feed(viewer, radiusMeters = 50_000, intent = null, limit = 100)
                        .items
                        .associateBy { it.person.userId }
                assertEquals(true, gated.getValue(cleanOwner.toString()).linkedPartner?.online, "a visible partner keeps the dot")
                assertEquals(true, gated.getValue(incognitoOwner.toString()).person.online, "the owner's dot is unchanged")
                val incognitoMini = gated.getValue(incognitoOwner.toString()).linkedPartner
                assertNotNull(incognitoMini, "the feed still shows an incognito partner's mini (age and gender withheld)")
                assertEquals(false, incognitoMini.online, "an incognito partner who is online shows no dot")

                // No gate wired: no partner dot at all (fails closed).
                val ungated =
                    service(online = everyone)
                        .feed(viewer, radiusMeters = 50_000, intent = null, limit = 100)
                        .items
                assertTrue(ungated.mapNotNull { it.linkedPartner }.none { it.online })
            }
        }

        "SEC-5: radius steps can't bracket a hidden-distance owner finer than their 0.05-degree block" {
            runBlocking {
                // Two places ~3.6 km apart in different cells of one 0.05-degree block (centre 2.35, 48.85).
                val placeA = 2.337 to 48.841
                val placeB = 2.368 to 48.866
                val viewer = UUID.randomUUID()
                val owner = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                dataSource.seedDiscoverableUser(owner, "Private", placeA.first, placeA.second, showDistance = false)
                dataSource.insertActiveSoloSession(owner, intent = "solo")
                var seenIn = 0
                (0..5).forEach { i ->
                    (0..5).forEach { j ->
                        val lon = 2.30 + i * 0.02
                        val lat = 48.81 + j * 0.016
                        dataSource.moveUser(viewer, longitude = lon, latitude = lat)
                        listOf(2_000, 5_000, 10_000).forEach { radius ->
                            fun shown() =
                                runBlocking {
                                    service().feed(viewer, radiusMeters = radius, intent = null, limit = 100, showEveryone = true).items.any {
                                        it.person.userId == owner.toString()
                                    }
                                }
                            dataSource.moveUser(owner, longitude = placeA.first, latitude = placeA.second)
                            val atA = shown()
                            dataSource.moveUser(owner, longitude = placeB.first, latitude = placeB.second)
                            val atB = shown()
                            assertEquals(atA, atB, "Tonight membership told the cells apart at $lon,$lat r=$radius")
                            if (atA) seenIn++
                        }
                    }
                }
                assertTrue(seenIn > 0)
            }
        }

        "returns a nearby live solo session anchored on the owner" {
            runBlocking {
                val viewer = UUID.randomUUID()
                val owner = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                dataSource.seedDiscoverableUser(owner, "Owner Olive", viewerLon + 0.001, viewerLat)
                dataSource.insertActiveSoloSession(owner, intent = "solo")

                val response = service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100)

                assertEquals(1, response.items.size)
                val item = response.items.single()
                assertEquals("solo", item.mode)
                assertEquals(owner.toString(), item.person.userId)
                assertEquals("Owner Olive", item.person.displayName)
                assertNotNull(item.person.zoneKey)
                assertNull(item.linkedPartner)
            }
        }

        "excludes proposed, declined, ended and expired sessions" {
            runBlocking {
                val viewer = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)

                val proposedOwner = UUID.randomUUID()
                val declinedOwner = UUID.randomUUID()
                val endedOwner = UUID.randomUUID()
                val expiredOwner = UUID.randomUUID()
                dataSource.seedDiscoverableUser(proposedOwner, "Prop", viewerLon + 0.001, viewerLat)
                dataSource.seedDiscoverableUser(declinedOwner, "Decl", viewerLon + 0.001, viewerLat)
                dataSource.seedDiscoverableUser(endedOwner, "Ended", viewerLon + 0.001, viewerLat)
                dataSource.seedDiscoverableUser(expiredOwner, "Expired", viewerLon + 0.001, viewerLat)
                dataSource.insertSoloSession(proposedOwner, status = "proposed", expiresInHours = 2)
                dataSource.insertSoloSession(declinedOwner, status = "declined", expiresInHours = 2)
                dataSource.insertSoloSession(endedOwner, status = "ended", expiresInHours = 2)
                // active but already past expiry.
                dataSource.insertSoloSession(expiredOwner, status = "active", expiresInHours = -1)

                val response = service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100)

                assertTrue(response.items.isEmpty(), "expected no items, got ${response.items.size}")
            }
        }

        "excludes map_visible=false sessions" {
            runBlocking {
                val viewer = UUID.randomUUID()
                val owner = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                dataSource.seedDiscoverableUser(owner, "Hidden Hank", viewerLon + 0.001, viewerLat)
                dataSource.insertActiveSoloSession(owner, intent = "solo", mapVisible = false)

                val response = service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100)

                assertTrue(response.items.isEmpty())
            }
        }

        "excludes out-of-radius owners" {
            runBlocking {
                val viewer = UUID.randomUUID()
                val owner = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                // ~1 degree of longitude away => far more than 50km.
                dataSource.seedDiscoverableUser(owner, "Far Fred", viewerLon + 1.5, viewerLat)
                dataSource.insertActiveSoloSession(owner, intent = "solo")

                val response = service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100)

                assertTrue(response.items.isEmpty())
            }
        }

        "excludes the viewer's own session" {
            runBlocking {
                val viewer = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                dataSource.insertActiveSoloSession(viewer, intent = "solo")

                val response = service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100)

                assertTrue(response.items.isEmpty())
            }
        }

        "drops a blocked owner and a hidden owner but keeps a clean one" {
            runBlocking {
                val viewer = UUID.randomUUID()
                val blockedOwner = UUID.randomUUID()
                val hiddenOwner = UUID.randomUUID()
                val cleanOwner = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                dataSource.seedDiscoverableUser(blockedOwner, "Blocked", viewerLon + 0.001, viewerLat)
                dataSource.seedDiscoverableUser(hiddenOwner, "Hidden", viewerLon + 0.001, viewerLat)
                dataSource.seedDiscoverableUser(cleanOwner, "Clean", viewerLon + 0.001, viewerLat)
                dataSource.insertActiveSoloSession(blockedOwner, intent = "solo")
                dataSource.insertActiveSoloSession(hiddenOwner, intent = "solo")
                dataSource.insertActiveSoloSession(cleanOwner, intent = "solo")
                dataSource.insertBlock(viewer, blockedOwner)
                dataSource.insertHidden(viewer, hiddenOwner)

                val response = service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100)

                assertEquals(setOf(cleanOwner.toString()), response.items.map { it.person.userId }.toSet())
            }
        }

        "together session surfaces the partner mini; a blocked partner nulls the mini but keeps the row" {
            runBlocking {
                val viewer = UUID.randomUUID()
                val ownerA = UUID.randomUUID()
                val partnerA = UUID.randomUUID()
                val ownerB = UUID.randomUUID()
                val partnerB = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                dataSource.seedDiscoverableUser(ownerA, "Owner A", viewerLon + 0.001, viewerLat)
                dataSource.seedDiscoverableUser(partnerA, "Partner A", viewerLon + 0.001, viewerLat)
                dataSource.seedDiscoverableUser(ownerB, "Owner B", viewerLon + 0.002, viewerLat)
                dataSource.seedDiscoverableUser(partnerB, "Partner B", viewerLon + 0.002, viewerLat)
                dataSource.insertActiveTogetherSession(ownerA, partnerA, intent = "together")
                dataSource.insertActiveTogetherSession(ownerB, partnerB, intent = "together")
                // Viewer blocked partnerB -> ownerB row stays, but the mini must be nulled.
                dataSource.insertBlock(viewer, partnerB)

                val response = service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100)

                val byOwner = response.items.associateBy { it.person.userId }
                val rowA = byOwner.getValue(ownerA.toString())
                assertNotNull(rowA.linkedPartner)
                assertEquals(partnerA.toString(), rowA.linkedPartner!!.userId)
                assertEquals("Partner A", rowA.linkedPartner!!.displayName)

                val rowB = byOwner.getValue(ownerB.toString())
                assertNull(rowB.linkedPartner)
            }
        }

        "excludes a paused together session, and it returns once resumed" {
            runBlocking {
                val viewer = UUID.randomUUID()
                val owner = UUID.randomUUID()
                val partner = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                dataSource.seedDiscoverableUser(owner, "Paused Pam", viewerLon + 0.001, viewerLat)
                dataSource.seedDiscoverableUser(partner, "Partner Pat", viewerLon + 0.001, viewerLat)
                dataSource.insertActiveTogetherSession(owner, partner, intent = "together")

                // Visible while running.
                assertEquals(1, service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100).items.size)

                // Pause it -> hidden from the feed even though status stays 'active'.
                dataSource.setPausedAt(owner, Instant.now())
                assertTrue(service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100).items.isEmpty())

                // Resume it -> reappears.
                dataSource.setPausedAt(owner, null)
                assertEquals(1, service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100).items.size)
            }
        }

        "intent filter narrows results" {
            runBlocking {
                val viewer = UUID.randomUUID()
                val soloOwner = UUID.randomUUID()
                val socialOwner = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                dataSource.seedDiscoverableUser(soloOwner, "Solo", viewerLon + 0.001, viewerLat)
                dataSource.seedDiscoverableUser(socialOwner, "Social", viewerLon + 0.001, viewerLat)
                dataSource.insertActiveSoloSession(soloOwner, intent = "solo")
                dataSource.insertActiveSoloSession(socialOwner, intent = "social")

                val response = service().feed(viewer, radiusMeters = 50_000, intent = "social", limit = 100)

                assertEquals(setOf(socialOwner.toString()), response.items.map { it.person.userId }.toSet())
            }
        }

        "orientation, swap/room/experience and boundary filters match the session owner like Grid and Swipe" {
            runBlocking {
                val viewer = UUID.randomUUID()
                val bi = UUID.randomUUID()
                val straight = UUID.randomUUID()
                val partnerOfStraight = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                dataSource.seedDiscoverableUser(bi, "Bi Bea", viewerLon + 0.001, viewerLat)
                dataSource.seedDiscoverableUser(straight, "Straight Sam", viewerLon + 0.002, viewerLat)
                dataSource.seedDiscoverableUser(partnerOfStraight, "Partner Pia", viewerLon + 0.002, viewerLat)
                dataSource.setProfileOrientation(bi, "bisexual")
                dataSource.setProfileOrientation(straight, "straight")
                // The partner's own values never stand in for the session owner's.
                dataSource.setProfileOrientation(partnerOfStraight, "bisexual")
                dataSource.setProfileLifestyleTags(bi, listOf("soft_swap", "same_room"))
                dataSource.setProfileLifestyleTags(straight, listOf("full_swap", "same_room"))
                dataSource.setProfileExperienceLevel(bi, "some_experience")
                dataSource.setProfileBoundaries(straight, listOf("same_day:not_for_me"))
                dataSource.insertActiveSoloSession(bi, intent = "solo")
                dataSource.insertActiveTogetherSession(straight, partnerOfStraight, intent = "together")

                suspend fun owners(
                    orientations: List<String> = emptyList(),
                    lifestyleTags: List<String> = emptyList(),
                    boundaryItems: List<String> = emptyList(),
                ): Set<UUID> =
                    service()
                        .feed(viewer, 50_000, null, 100, orientations, lifestyleTags, boundaryItems)
                        .items
                        .map { UUID.fromString(it.person.userId) }
                        .toSet()

                assertEquals(setOf(bi, straight), owners())
                // The partner preview fields belong to the profile detail only, never the feed mini.
                val mini =
                    service()
                        .feed(viewer, 50_000, null, 100)
                        .items
                        .single { it.person.userId == straight.toString() }
                        .linkedPartner
                assertNotNull(mini)
                assertNull(mini.orientation)
                assertTrue(mini.lifestyleTags.isEmpty())
                assertEquals(setOf(bi), owners(orientations = listOf("bisexual")))
                assertEquals(setOf(straight), owners(lifestyleTags = listOf("full_swap", "same_room")))
                assertEquals(setOf(bi), owners(lifestyleTags = listOf("some_experience")))
                assertEquals(setOf(bi), owners(boundaryItems = listOf("same_day")))
            }
        }

        "Tonight lifestyle filters keep the Grid's age-verification gate" {
            runBlocking {
                val viewer = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                val gated =
                    TonightFeedService(
                        repository = JdbcTonightFeedRepository(dataSource),
                        viewerTrustRepository =
                            object : com.pynapli.server.grid.GridViewerTrustRepository {
                                override suspend fun isAgeVerified(userId: UUID): Boolean = false
                            },
                    )
                val error =
                    assertFailsWith<TonightSessionException> {
                        gated.feed(viewer, 50_000, null, 100, lifestyleTags = listOf("soft_swap"))
                    }
                assertEquals("AGE_VERIFICATION_REQUIRED", error.code)
                // Orientation and boundaries are not age-gated.
                gated.feed(viewer, 50_000, null, 100, orientations = listOf("gay"), boundaryItems = listOf("photos"))
                val bad =
                    assertFailsWith<TonightSessionException> {
                        gated.feed(viewer, 50_000, null, 100, boundaryItems = listOf("anything"))
                    }
                assertEquals("INVALID_TONIGHT_FILTER", bad.code)
            }
        }

        "an invalid intent is rejected with INVALID_TONIGHT_INTENT" {
            runBlocking {
                val viewer = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                val error =
                    assertFailsWith<TonightSessionException> {
                        service().feed(viewer, radiusMeters = 50_000, intent = "bogus", limit = 100)
                    }
                assertEquals("INVALID_TONIGHT_INTENT", error.code)
            }
        }

        "distance is omitted when the owner hides distance" {
            runBlocking {
                val viewer = UUID.randomUUID()
                val owner = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                dataSource.seedDiscoverableUser(owner, "Private", viewerLon + 0.001, viewerLat, showDistance = false)
                dataSource.insertActiveSoloSession(owner, intent = "solo")

                val response = service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100)

                val item = response.items.single()
                assertNull(item.person.distanceLabel)
                assertNull(item.person.distanceMeters)
                // L-11: the zone is location too, so it is withheld with the distance.
                assertNull(item.person.zoneKey)
            }
        }

        "distance is present when the owner shows distance" {
            runBlocking {
                val viewer = UUID.randomUUID()
                val owner = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                dataSource.seedDiscoverableUser(owner, "Open", viewerLon + 0.001, viewerLat, showDistance = true)
                dataSource.insertActiveSoloSession(owner, intent = "solo")

                val response = service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100)

                val item = response.items.single()
                assertNotNull(item.person.distanceLabel)
                assertNotNull(item.person.distanceMeters)
            }
        }

        "online reflects the presence set" {
            runBlocking {
                val viewer = UUID.randomUUID()
                val onlineOwner = UUID.randomUUID()
                val offlineOwner = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                dataSource.seedDiscoverableUser(onlineOwner, "On", viewerLon + 0.001, viewerLat)
                dataSource.seedDiscoverableUser(offlineOwner, "Off", viewerLon + 0.002, viewerLat)
                dataSource.insertActiveSoloSession(onlineOwner, intent = "solo")
                dataSource.insertActiveSoloSession(offlineOwner, intent = "solo")

                val response =
                    service(online = setOf(onlineOwner))
                        .feed(viewer, radiusMeters = 50_000, intent = null, limit = 100)

                val byOwner = response.items.associateBy { it.person.userId }
                assertTrue(byOwner.getValue(onlineOwner.toString()).person.online)
                assertTrue(!byOwner.getValue(offlineOwner.toString()).person.online)
            }
        }

        "zoneKey is a 0.02-degree zone: owners kilometres apart inside one zone are indistinguishable" {
            runBlocking {
                val viewer = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                // Zone 117_2442 holds the cells centred on 2.34 / 2.35 east and 48.84 / 48.85 north, i.e.
                // raw points in [2.335, 2.355) x [48.835, 48.855). Opposite corners: ~2.5 km apart.
                val owners =
                    listOf(2.3355 to 48.8355, 2.3545 to 48.8545, 2.3500 to 48.8500).map { (lon, lat) ->
                        UUID.randomUUID().also { owner ->
                            dataSource.seedDiscoverableUser(owner, "Owner", lon, lat)
                            dataSource.insertActiveSoloSession(owner, intent = "solo")
                        }
                    }

                val zones = service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100).items.map { it.person.zoneKey }

                assertEquals(owners.size, zones.size)
                assertEquals(listOf("117_2442"), zones.distinct(), "zones must not separate owners inside one zone: $zones")
            }
        }

        // The half-cell leak: zones used to be cut from the RAW point on edges at even hundredths,
        // which run through the middle of every second cell, so a zone plus a coarse distance said
        // which half of a cell someone was in. Zones now come from the cell itself.
        "two owners in different halves of one cell get the same zone" {
            runBlocking {
                val viewer = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                // Both snap to the cell centred on (2.34, 48.85); 2.34 is a zone edge. The raw-point
                // zoning put the west one in zone 116 and the east one in 117.
                val west = UUID.randomUUID()
                val east = UUID.randomUUID()
                dataSource.seedDiscoverableUser(west, "West", 2.3351, 48.8451)
                dataSource.seedDiscoverableUser(east, "East", 2.3449, 48.8549)
                dataSource.insertActiveSoloSession(west, intent = "solo")
                dataSource.insertActiveSoloSession(east, intent = "solo")

                val zones =
                    service()
                        .feed(viewer, radiusMeters = 50_000, intent = null, limit = 100)
                        .items
                        .associate { it.person.userId to it.person.zoneKey }

                assertEquals("117_2442", zones[west.toString()])
                assertEquals("117_2442", zones[east.toString()])
            }
        }

        "zones are floor(cell hundredths / 2): edge cells go east and north, negative coordinates included" {
            runBlocking {
                // Buenos Aires: both coordinates negative.
                val viewer = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", -58.3816, -34.6037)
                val points =
                    mapOf(
                        // Opposite halves of the cell centred on (-58.38, -34.60) (k = -5838, -3460: both
                        // on zone edges). Raw-point zoning split them (-2920_-1731 vs -2919_-1730).
                        "edgeSouthWest" to (-58.3849 to -34.6049),
                        "edgeNorthEast" to (-58.3751 to -34.5951),
                        // k = -5837 (odd): the east half of the same zone.
                        "oddEast" to (-58.3700 to -34.6000),
                        // k = -5839 (odd): the zone to the west, -2920.
                        "westZone" to (-58.3900 to -34.6000),
                    )
                val placed =
                    points.mapValues { (name, point) ->
                        UUID.randomUUID().also { owner ->
                            dataSource.seedDiscoverableUser(owner, name, point.first, point.second)
                            dataSource.insertActiveSoloSession(owner, intent = "solo")
                        }
                    }

                val zones =
                    service()
                        .feed(viewer, radiusMeters = 50_000, intent = null, limit = 100)
                        .items
                        .associate { it.person.userId to it.person.zoneKey }

                assertEquals("-2919_-1730", zones[placed.getValue("edgeSouthWest").toString()])
                assertEquals("-2919_-1730", zones[placed.getValue("edgeNorthEast").toString()])
                assertEquals("-2919_-1730", zones[placed.getValue("oddEast").toString()])
                assertEquals("-2920_-1730", zones[placed.getValue("westZone").toString()])
            }
        }

        "a travelling owner is placed, zoned and measured by their travel point, never their home" {
            runBlocking {
                val viewer = UUID.randomUUID()
                val owner = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                // Home ~70 m from the viewer; travelling ~6 km north-west.
                dataSource.seedDiscoverableUser(owner, "Traveller", viewerLon + 0.001, viewerLat)
                dataSource.insertActiveTravelLocation(owner, "Elsewhere", latitude = 48.9050, longitude = 2.3050)
                dataSource.insertActiveSoloSession(owner, intent = "solo")

                val person =
                    service()
                        .feed(viewer, radiusMeters = 50_000, intent = null, limit = 100)
                        .items
                        .single()
                        .person
                assertEquals("115_2445", person.zoneKey)
                assertTrue(assertNotNull(person.distanceMeters) >= 5_000, "home distance leaked: ${person.distanceMeters}")
                // Matched only where they travel: a 2 km radius around the viewer (their home) misses them.
                assertTrue(service().feed(viewer, radiusMeters = 2_000, intent = null, limit = 100).items.isEmpty())
            }
        }

        "an owner who hides distance has a list position that does not depend on where they are" {
            runBlocking {
                val viewer = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                val hidden = UUID.randomUUID()
                dataSource.seedDiscoverableUser(hidden, "Hidden", viewerLon + 0.001, viewerLat, showDistance = false)
                dataSource.insertActiveSoloSession(hidden, intent = "solo")
                listOf(0.004, 0.02, 0.05, 0.09, 0.15).forEach { offset ->
                    val owner = UUID.randomUUID()
                    dataSource.seedDiscoverableUser(owner, "Shown", viewerLon + offset, viewerLat)
                    dataSource.insertActiveSoloSession(owner, intent = "solo")
                }

                fun order() = runBlocking { service().feed(viewer, radiusMeters = 25_000, intent = null, limit = 100).items.map { it.person.userId } }
                val near = order()
                dataSource.moveUser(hidden, longitude = viewerLon + 0.12, latitude = viewerLat)
                val far = order()
                assertEquals(near, far, "a hidden owner moving ~9 km changed their place in the feed")
            }
        }

        // Tonight T1: map bubbles

        "map bubbles sit at zone centres, group the zone's sessions, and show a count even at 1" {
            runBlocking {
                val viewer = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                // Three owners in zone 117_2442 (raw points ~2.5 km apart) and one alone in 118_2442.
                val zoneOwners =
                    listOf(2.3355 to 48.8355, 2.3545 to 48.8545, 2.3500 to 48.8500).map { (lon, lat) ->
                        UUID.randomUUID().also { owner ->
                            dataSource.seedDiscoverableUser(owner, "Zoned", lon, lat)
                            dataSource.insertActiveSoloSession(owner, intent = "solo")
                        }
                    }
                val loner = UUID.randomUUID()
                dataSource.seedDiscoverableUser(loner, "Loner", 2.3700, 48.8500)
                val lonerSession = dataSource.insertActiveSoloSession(loner, intent = "solo")

                val response = service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100)

                val byKey = response.bubbles.associateBy { it.bubbleKey }
                assertEquals(setOf("z:117_2442", "z:118_2442"), byKey.keys)
                val shared = byKey.getValue("z:117_2442")
                assertEquals(zoneOwners.size, shared.count)
                // The zone CENTRE: zone n spans cells 2n and 2n+1, so its centre is (2n + 0.5) hundredths.
                assertEquals(48.845, shared.latitude, 1e-9)
                assertEquals(2.345, shared.longitude, 1e-9)
                val single = byKey.getValue("z:118_2442")
                assertEquals(1, single.count)
                assertEquals(listOf(lonerSession.toString()), single.sessionIds)
                assertEquals(48.845, single.latitude, 1e-9)
                assertEquals(2.365, single.longitude, 1e-9)
                // Never finer than a zone centre: every bubble point is an odd multiple of 0.005 degree.
                response.bubbles.forEach { bubble ->
                    listOf(bubble.latitude, bubble.longitude).forEach { degrees ->
                        val halfHundredths = degrees * 200
                        assertEquals(kotlin.math.round(halfHundredths), halfHundredths, 1e-6)
                        assertEquals(1L, kotlin.math.abs(kotlin.math.round(halfHundredths).toLong()) % 2)
                    }
                }
                // Each row names the bubble that lists it, and the bubbles hold exactly the rows.
                response.items.forEach { item -> assertTrue(item.sessionId in byKey.getValue(assertNotNull(item.bubbleKey)).sessionIds) }
                assertEquals(response.items.size, response.bubbles.sumOf { it.count })
            }
        }

        "an owner who hides distance is list-only: in no bubble and no count" {
            runBlocking {
                val viewer = UUID.randomUUID()
                val hidden = UUID.randomUUID()
                val shown = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                dataSource.seedDiscoverableUser(hidden, "Hidden", viewerLon + 0.001, viewerLat, showDistance = false)
                dataSource.seedDiscoverableUser(shown, "Shown", viewerLon + 0.001, viewerLat)
                dataSource.insertActiveSoloSession(hidden, intent = "solo")
                dataSource.insertActiveSoloSession(shown, intent = "solo")

                val response = service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100)

                assertEquals(2, response.items.size)
                val hiddenItem = response.items.single { it.person.userId == hidden.toString() }
                assertNull(hiddenItem.bubbleKey)
                assertNull(hiddenItem.person.zoneKey)
                assertEquals(1, response.bubbles.sumOf { it.count })
                assertTrue(response.bubbles.none { bubble -> hiddenItem.sessionId in bubble.sessionIds })
            }
        }

        "Just my city moves a session to the directory city's point and into that city's bubble" {
            runBlocking {
                val viewer = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                dataSource.insertTonightDirectoryCity("Paris", latitude = 48.8566, longitude = 2.3522)
                dataSource.insertTonightDirectoryCity("Versailles", latitude = 48.8049, longitude = 2.1204)
                // Two owners in different zones (117_2442 and 120_2444), both nearest Paris.
                val southWest = UUID.randomUUID()
                val northEast = UUID.randomUUID()
                val zoned = UUID.randomUUID()
                dataSource.seedDiscoverableUser(southWest, "SouthWest", 2.3355, 48.8355)
                dataSource.seedDiscoverableUser(northEast, "NorthEast", 2.4000, 48.8800)
                dataSource.seedDiscoverableUser(zoned, "Zoned", 2.3355, 48.8355)
                dataSource.insertActiveSoloSession(southWest, intent = "solo", locationPrecision = "city")
                dataSource.insertActiveSoloSession(northEast, intent = "solo", locationPrecision = "city")
                dataSource.insertActiveSoloSession(zoned, intent = "solo")

                val response = service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100)

                val city = response.bubbles.single { it.bubbleKey.startsWith("c:") }
                assertEquals("c:4886_235", city.bubbleKey)
                assertEquals(2, city.count)
                assertEquals(48.86, city.latitude, 1e-9)
                assertEquals(2.35, city.longitude, 1e-9)
                assertEquals("Paris", city.placeLabel)
                val people = response.items.associateBy { it.person.userId }
                listOf(southWest, northEast).forEach { owner ->
                    val item = people.getValue(owner.toString())
                    assertEquals("c:4886_235", item.bubbleKey)
                    // The row's zone is the CITY point's zone, never the owner's own.
                    assertEquals("117_2443", item.person.zoneKey)
                }
                // The zone session next door keeps its own zone bubble.
                assertEquals("z:117_2442", people.getValue(zoned.toString()).bubbleKey)
            }
        }

        "Just my city with no directory city nearby falls back to a coarse 0.05-degree cell" {
            runBlocking {
                val viewer = UUID.randomUUID()
                val owner = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                dataSource.seedDiscoverableUser(owner, "Rural", 2.3700, 48.8700)
                dataSource.insertActiveSoloSession(owner, intent = "solo", locationPrecision = "city")

                val bubble = service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100).bubbles.single()

                assertEquals("c:4885_235", bubble.bubbleKey)
                assertEquals(48.85, bubble.latitude, 1e-9)
                assertEquals(2.35, bubble.longitude, 1e-9)
                assertNull(bubble.placeLabel)
            }
        }

        "blocked (either way) and hidden owners are in neither bubble counts nor thumbnails" {
            runBlocking {
                val viewer = UUID.randomUUID()
                val blockedByViewer = UUID.randomUUID()
                val blockedViewer = UUID.randomUUID()
                val hiddenOwner = UUID.randomUUID()
                val cleanOwner = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                listOf(blockedByViewer, blockedViewer, hiddenOwner, cleanOwner).forEach { owner ->
                    dataSource.seedDiscoverableUser(owner, "Owner", viewerLon + 0.001, viewerLat)
                    dataSource.insertApprovedProfilePhoto(owner)
                    dataSource.insertActiveSoloSession(owner, intent = "solo")
                }
                dataSource.insertBlock(viewer, blockedByViewer)
                dataSource.insertBlock(blockedViewer, viewer)
                dataSource.insertHidden(viewer, hiddenOwner)

                val response = service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100)

                val clean = response.items.single()
                assertEquals(cleanOwner.toString(), clean.person.userId)
                val bubble = response.bubbles.single()
                assertEquals(1, bubble.count)
                assertEquals(listOf(clean.sessionId), bubble.sessionIds)
                // Thumbnails are only photos the list already shows for the rows in the bubble.
                assertEquals(listOfNotNull(clean.person.thumbnailUrl), bubble.thumbnails.map { it.url })
                assertEquals(1, bubble.thumbnails.size)
            }
        }

        "bubbles follow the feed's filters" {
            runBlocking {
                val viewer = UUID.randomUUID()
                val social = UUID.randomUUID()
                val solo = UUID.randomUUID()
                val straightSocial = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                dataSource.seedDiscoverableUser(social, "Social", viewerLon + 0.001, viewerLat)
                dataSource.seedDiscoverableUser(solo, "Solo", viewerLon + 0.001, viewerLat)
                dataSource.seedDiscoverableUser(straightSocial, "Straight", viewerLon + 0.001, viewerLat)
                dataSource.setProfileOrientation(social, "bisexual")
                dataSource.setProfileOrientation(straightSocial, "straight")
                dataSource.insertActiveSoloSession(social, intent = "social")
                dataSource.insertActiveSoloSession(solo, intent = "solo")
                dataSource.insertActiveSoloSession(straightSocial, intent = "social")

                val byIntent = service().feed(viewer, radiusMeters = 50_000, intent = "social", limit = 100)
                assertEquals(2, byIntent.bubbles.sumOf { it.count })

                val byOrientation =
                    service().feed(
                        viewer,
                        radiusMeters = 50_000,
                        intent = "social",
                        limit = 100,
                        orientations = listOf("bisexual"),
                    )
                val bubble = byOrientation.bubbles.single()
                assertEquals(1, bubble.count)
                assertEquals(byOrientation.items.map { it.sessionId }, bubble.sessionIds)
                assertEquals(
                    social.toString(),
                    byOrientation.items
                        .single()
                        .person.userId,
                )
            }
        }

        "a travelling owner's bubble sits at their public travel point, never at home" {
            runBlocking {
                val viewer = UUID.randomUUID()
                val zoneTraveller = UUID.randomUUID()
                val cityTraveller = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                dataSource.insertTonightDirectoryCity("Paris", latitude = 48.8566, longitude = 2.3522)
                dataSource.insertTonightDirectoryCity("Saint-Denis", latitude = 48.9362, longitude = 2.3574)
                // Both live next to the viewer (Paris) and travel to the same point ~6 km north-west,
                // which is nearer Saint-Denis than Paris.
                listOf(zoneTraveller, cityTraveller).forEach { owner ->
                    dataSource.seedDiscoverableUser(owner, "Traveller", viewerLon + 0.001, viewerLat)
                    dataSource.insertActiveTravelLocation(owner, "Elsewhere", latitude = 48.9050, longitude = 2.3050)
                }
                dataSource.insertActiveSoloSession(zoneTraveller, intent = "solo")
                dataSource.insertActiveSoloSession(cityTraveller, intent = "solo", locationPrecision = "city")

                val response = service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100)

                val bubbles = response.bubbles.associateBy { it.bubbleKey }
                val zone = bubbles.getValue("z:115_2445")
                assertEquals(48.905, zone.latitude, 1e-9)
                assertEquals(2.305, zone.longitude, 1e-9)
                val city = bubbles.getValue("c:4894_236")
                assertEquals("Saint-Denis", city.placeLabel)
                assertEquals(setOf("z:115_2445", "c:4894_236"), bubbles.keys)
            }
        }

        // Privacy review 2026-11-30: a "Just my city" row must not measure the owner's real cell, or
        // a viewer moving their own cell could pin the owner down while the bubble says "Paris".
        "a Just my city row's distance, order and radius membership do not move with the owner's cell" {
            runBlocking {
                val viewer = UUID.randomUUID()
                val cityOwner = UUID.randomUUID()
                val nearZone = UUID.randomUUID()
                val farZone = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                dataSource.insertTonightDirectoryCity("Paris", latitude = 48.8566, longitude = 2.3522)
                // ~4 km south-west of the viewer; Paris is the only (so the nearest) directory city.
                dataSource.seedDiscoverableUser(cityOwner, "City", 2.3300, 48.8300)
                dataSource.seedDiscoverableUser(nearZone, "Near", 2.3600, 48.8600)
                dataSource.seedDiscoverableUser(farZone, "Far", 2.4300, 48.8600)
                val citySession = dataSource.insertActiveSoloSession(cityOwner, intent = "solo", locationPrecision = "city")
                dataSource.insertActiveSoloSession(nearZone, intent = "solo")
                dataSource.insertActiveSoloSession(farZone, intent = "solo")

                fun snapshot() = runBlocking { service().feed(viewer, radiusMeters = 5_000, intent = null, limit = 100) }

                val before = snapshot()
                // ~6 km away: outside a 5 km radius by their own cell, inside it by the Paris point.
                dataSource.moveUser(cityOwner, longitude = 2.4100, latitude = 48.9000)
                val after = snapshot()

                // The zone owner ~6 km away shows that the radius is real.
                assertTrue(after.items.none { it.person.userId == farZone.toString() })
                listOf(before, after).forEach { response ->
                    val row = response.items.single { it.sessionId == citySession.toString() }
                    assertEquals("c:4886_235", row.bubbleKey)
                    assertTrue(assertNotNull(row.person.distanceLabel).startsWith("Paris area · "))
                }
                val rowBefore = before.items.single { it.sessionId == citySession.toString() }
                val rowAfter = after.items.single { it.sessionId == citySession.toString() }
                assertEquals(rowBefore.person.distanceMeters, rowAfter.person.distanceMeters)
                assertEquals(rowBefore.person.distanceLabel, rowAfter.person.distanceLabel)
                assertEquals(rowBefore.person.zoneKey, rowAfter.person.zoneKey)
                assertEquals(before.items.map { it.sessionId }, after.items.map { it.sessionId })
                assertEquals(before.bubbles, after.bubbles)
            }
        }

        "a together session is list-only with no distance when a partner hides, is incognito or is gone" {
            runBlocking {
                val viewer = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                val cleanOwner = UUID.randomUUID()
                val cleanPartner = UUID.randomUUID()
                val hidingOwner = UUID.randomUUID()
                val hidingPartner = UUID.randomUUID()
                val incognitoOwner = UUID.randomUUID()
                val incognitoPartner = UUID.randomUUID()
                dataSource.seedDiscoverableUser(cleanOwner, "Clean", viewerLon + 0.001, viewerLat)
                dataSource.seedDiscoverableUser(cleanPartner, "Clean P", viewerLon + 0.001, viewerLat)
                dataSource.seedDiscoverableUser(hidingOwner, "Hiding", viewerLon + 0.001, viewerLat)
                dataSource.seedDiscoverableUser(hidingPartner, "Hiding P", viewerLon + 0.001, viewerLat, showDistance = false)
                dataSource.seedDiscoverableUser(incognitoOwner, "Incognito", viewerLon + 0.001, viewerLat)
                dataSource.seedDiscoverableUser(incognitoPartner, "Incognito P", viewerLon + 0.001, viewerLat)
                dataSource.setTonightTestIncognito(incognitoPartner)
                // A partner the feed can't resolve (deleted here) fails closed like a hiding one.
                val goneOwner = UUID.randomUUID()
                val gonePartner = UUID.randomUUID()
                dataSource.seedDiscoverableUser(goneOwner, "Gone", viewerLon + 0.001, viewerLat)
                dataSource.seedDiscoverableUser(gonePartner, "Gone P", viewerLon + 0.001, viewerLat)
                dataSource.insertActiveTogetherSession(cleanOwner, cleanPartner, intent = "together")
                dataSource.insertActiveTogetherSession(hidingOwner, hidingPartner, intent = "together")
                dataSource.insertActiveTogetherSession(incognitoOwner, incognitoPartner, intent = "together")
                dataSource.insertActiveTogetherSession(goneOwner, gonePartner, intent = "together")
                dataSource.markTonightTestUserDeleted(gonePartner)

                val response = service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100)

                val byOwner = response.items.associateBy { it.person.userId }
                assertEquals(4, byOwner.size)
                val clean = byOwner.getValue(cleanOwner.toString())
                assertNotNull(clean.bubbleKey)
                assertNotNull(clean.person.distanceLabel)
                assertNotNull(clean.person.distanceMeters)
                listOf(hidingOwner, incognitoOwner, goneOwner).forEach { owner ->
                    val row = byOwner.getValue(owner.toString())
                    assertNull(row.bubbleKey)
                    assertNull(row.person.zoneKey)
                    // The owner's distance would place the co-located partner.
                    assertNull(row.person.distanceLabel)
                    assertNull(row.person.distanceMeters)
                    assertTrue(response.bubbles.none { row.sessionId in it.sessionIds })
                }
                assertNull(byOwner.getValue(goneOwner.toString()).linkedPartner)
                assertEquals(1, response.bubbles.sumOf { it.count })
            }
        }

        "surfaces a session photo only once it is moderation-approved" {
            runBlocking {
                val viewer = UUID.randomUUID()
                val approvedOwner = UUID.randomUUID()
                val pendingOwner = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                dataSource.seedDiscoverableUser(approvedOwner, "Approved Amy", viewerLon + 0.001, viewerLat)
                dataSource.seedDiscoverableUser(pendingOwner, "Pending Pat", viewerLon + 0.001, viewerLat)

                val approvedPhoto = UUID.randomUUID()
                val pendingPhoto = UUID.randomUUID()
                dataSource.insertMediaAsset(approvedOwner, approvedPhoto, processing = "ready", moderation = "approved")
                dataSource.insertMediaAsset(pendingOwner, pendingPhoto, processing = "ready", moderation = "held")
                dataSource.insertActiveSoloSessionWithPhoto(approvedOwner, approvedPhoto)
                dataSource.insertActiveSoloSessionWithPhoto(pendingOwner, pendingPhoto)

                val items = service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100).items
                val byOwner = items.associateBy { it.person.userId }

                // Approved photo is surfaced; the unreviewed one is nulled but the session still shows.
                assertNotNull(byOwner[approvedOwner.toString()]?.photoUrl)
                assertNotNull(byOwner[pendingOwner.toString()])
                assertNull(byOwner[pendingOwner.toString()]?.photoUrl)
            }
        }

        // ---- Tonight T2: looking-for match, verified only, plan later tonight ----

        "T2 default feed shows sessions looking for anyone or for someone like the viewer; Everyone shows all" {
            runBlocking {
                val viewer = UUID.randomUUID()
                val anyone = UUID.randomUUID()
                val wantsWomen = UUID.randomUUID()
                val wantsCouples = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                dataSource.setTonightTestGender(viewer, "woman")
                dataSource.seedDiscoverableUser(anyone, "Anyone Ann", viewerLon + 0.001, viewerLat)
                dataSource.seedDiscoverableUser(wantsWomen, "Wants Women", viewerLon + 0.002, viewerLat)
                dataSource.seedDiscoverableUser(wantsCouples, "Wants Couples", viewerLon + 0.003, viewerLat)
                dataSource.insertT2Session(anyone)
                dataSource.insertT2Session(wantsWomen, lookingFor = listOf("single_woman"))
                dataSource.insertT2Session(wantsCouples, lookingFor = listOf("couple"))

                val matches = service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100)
                assertEquals(
                    setOf(anyone.toString(), wantsWomen.toString()),
                    matches.items.map { it.person.userId }.toSet(),
                )
                // Bubbles are grouped from exactly the matching rows.
                assertEquals(
                    matches.items.map { it.sessionId }.toSet(),
                    matches.bubbles.flatMap { it.sessionIds }.toSet(),
                )

                val everyone = service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100, showEveryone = true)
                assertEquals(
                    setOf(anyone.toString(), wantsWomen.toString(), wantsCouples.toString()),
                    everyone.items.map { it.person.userId }.toSet(),
                )
                assertEquals(3, everyone.bubbles.sumOf { it.count })
            }
        }

        "T2 a viewer with no declared gender only matches sessions looking for anyone" {
            runBlocking {
                val viewer = UUID.randomUUID()
                val anyone = UUID.randomUUID()
                val wantsOther = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                dataSource.seedDiscoverableUser(anyone, "Anyone", viewerLon + 0.001, viewerLat)
                dataSource.seedDiscoverableUser(wantsOther, "Wants Other", viewerLon + 0.002, viewerLat)
                dataSource.insertT2Session(anyone)
                dataSource.insertT2Session(wantsOther, lookingFor = listOf("single_other"))

                val items = service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100).items
                assertEquals(listOf(anyone.toString()), items.map { it.person.userId })
            }
        }

        "T2 mutual: the viewer's own session's looking-for narrows the owners; trans women count as women and trans" {
            runBlocking {
                val viewer = UUID.randomUUID()
                val woman = UUID.randomUUID()
                val man = UUID.randomUUID()
                val transWoman = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                dataSource.setTonightTestGender(viewer, "man")
                dataSource.seedDiscoverableUser(woman, "Woman", viewerLon + 0.001, viewerLat)
                dataSource.setTonightTestGender(woman, "woman")
                dataSource.seedDiscoverableUser(man, "Man", viewerLon + 0.002, viewerLat)
                dataSource.setTonightTestGender(man, "man")
                dataSource.seedDiscoverableUser(transWoman, "Trans Woman", viewerLon + 0.003, viewerLat)
                dataSource.setTonightTestGender(transWoman, "trans_woman")
                dataSource.insertT2Session(woman)
                dataSource.insertT2Session(man)
                dataSource.insertT2Session(transWoman, lookingFor = listOf("single_man"))
                // The viewer's own live session is looking for single women.
                dataSource.insertT2Session(viewer, lookingFor = listOf("single_woman"))

                val matches = service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100)
                assertEquals(
                    setOf(woman.toString(), transWoman.toString()),
                    matches.items.map { it.person.userId }.toSet(),
                )

                val everyone = service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100, showEveryone = true)
                assertEquals(
                    setOf(woman.toString(), man.toString(), transWoman.toString()),
                    everyone.items.map { it.person.userId }.toSet(),
                )
            }
        }

        "T2 a together session is a couple; a solo owner is a couple only through a partner the viewer can see" {
            runBlocking {
                val viewer = UUID.randomUUID()
                val togetherOwner = UUID.randomUUID()
                val togetherPartner = UUID.randomUUID()
                val linkedOwner = UUID.randomUUID()
                val linkedPartner = UUID.randomUUID()
                val hiddenLinkOwner = UUID.randomUUID()
                val hiddenPartner = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                dataSource.setTonightTestGender(viewer, "woman")
                listOf(togetherOwner, togetherPartner, linkedOwner, linkedPartner, hiddenLinkOwner, hiddenPartner)
                    .forEachIndexed { index, id ->
                        dataSource.seedDiscoverableUser(id, "Member $index", viewerLon + 0.001 * (index + 1), viewerLat)
                        dataSource.setTonightTestGender(id, "man")
                    }
                dataSource.insertActiveTogetherSession(togetherOwner, togetherPartner, intent = "together")
                dataSource.insertTonightTestLink(linkedOwner, linkedPartner)
                dataSource.insertT2Session(linkedOwner)
                dataSource.insertTonightTestLink(hiddenLinkOwner, hiddenPartner)
                dataSource.setTonightTestPartnerVisibility(hiddenLinkOwner, "hidden")
                dataSource.insertT2Session(hiddenLinkOwner)
                // The viewer is looking for couples tonight.
                dataSource.insertT2Session(viewer, lookingFor = listOf("couple"))

                val items = service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100).items
                assertEquals(
                    setOf(togetherOwner.toString(), linkedOwner.toString()),
                    items.map { it.person.userId }.toSet(),
                    "a hidden partner must never make the owner a couple to this viewer",
                )
            }
        }

        "T2 a linked viewer is a couple to sessions looking for couples" {
            runBlocking {
                val viewer = UUID.randomUUID()
                val viewerPartner = UUID.randomUUID()
                val wantsCouples = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                dataSource.setTonightTestGender(viewer, "woman")
                dataSource.seedDiscoverableUser(viewerPartner, "Viewer Partner", viewerLon, viewerLat + 0.001)
                dataSource.seedDiscoverableUser(wantsCouples, "Wants Couples", viewerLon + 0.001, viewerLat)
                dataSource.insertT2Session(wantsCouples, lookingFor = listOf("couple"))

                assertTrue(service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100).items.isEmpty())

                // Linked in either direction: the viewer is now a couple.
                dataSource.insertTonightTestLink(viewerPartner, viewer)
                val items = service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100).items
                assertEquals(listOf(wantsCouples.toString()), items.map { it.person.userId })
            }
        }

        "T2 verified-only sessions are invisible to unverified viewers, in the list and the bubbles, either mode" {
            runBlocking {
                val viewer = UUID.randomUUID()
                val owner = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                dataSource.seedDiscoverableUser(owner, "Verified Vic", viewerLon + 0.001, viewerLat)
                dataSource.markTonightTestPhotoVerified(owner)
                dataSource.insertT2Session(owner, verifiedOnly = true)

                listOf(false, true).forEach { showEveryone ->
                    val hidden = service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100, showEveryone = showEveryone)
                    assertTrue(hidden.items.isEmpty(), "showEveryone=$showEveryone")
                    assertTrue(hidden.bubbles.isEmpty(), "showEveryone=$showEveryone")
                    // No "hidden session" hint either.
                    assertEquals(false, hidden.everyoneWouldShowMore)
                    assertEquals(false, hidden.viewerPhotoVerified)
                }

                dataSource.markTonightTestPhotoVerified(viewer)
                val shown = service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100)
                assertEquals(listOf(owner.toString()), shown.items.map { it.person.userId })
                assertEquals(1, shown.bubbles.sumOf { it.count })
                assertTrue(shown.viewerPhotoVerified)
            }
        }

        "T2 a session planned for later is a list-only Later row after the live ones" {
            runBlocking {
                val viewer = UUID.randomUUID()
                val later = UUID.randomUUID()
                val live = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                // The later owner is nearer, so only the live-first rule puts the live row first.
                dataSource.seedDiscoverableUser(later, "Later Lee", viewerLon + 0.001, viewerLat)
                dataSource.seedDiscoverableUser(live, "Live Liv", viewerLon + 0.2, viewerLat)
                val startsAt = Instant.now().plus(Duration.ofHours(3))
                dataSource.insertT2Session(later, status = "scheduled", startsAt = startsAt)
                dataSource.insertT2Session(live)

                val response = service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100)
                assertEquals(listOf(live.toString(), later.toString()), response.items.map { it.person.userId })
                val laterRow = response.items.last()
                assertNotNull(laterRow.startsAt)
                assertNull(laterRow.person.zoneKey, "a Later row is never on the map")
                assertNull(laterRow.bubbleKey)
                assertNull(response.items.first().startsAt)
                assertEquals(listOf(response.items.first().sessionId), response.bubbles.flatMap { it.sessionIds })
            }
        }

        "T2 a scheduled session whose start has come is live before the worker flips it" {
            runBlocking {
                val viewer = UUID.randomUUID()
                val owner = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                dataSource.seedDiscoverableUser(owner, "Due Dee", viewerLon + 0.001, viewerLat)
                dataSource.insertT2Session(owner, status = "scheduled", startsAt = Instant.now().minus(Duration.ofMinutes(2)))

                val response = service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100)
                val row = response.items.single()
                assertNull(row.startsAt)
                assertNotNull(row.bubbleKey)
            }
        }

        "T2 the empty state offers Everyone only when Everyone would list someone" {
            runBlocking {
                val viewer = UUID.randomUUID()
                val owner = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                dataSource.setTonightTestGender(viewer, "woman")

                val nobody = service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100)
                assertTrue(nobody.items.isEmpty())
                assertEquals(false, nobody.everyoneWouldShowMore)

                dataSource.seedDiscoverableUser(owner, "Couples Only", viewerLon + 0.001, viewerLat)
                dataSource.insertT2Session(owner, lookingFor = listOf("couple"))
                val noMatch = service().feed(viewer, radiusMeters = 50_000, intent = null, limit = 100)
                assertTrue(noMatch.items.isEmpty())
                assertTrue(noMatch.everyoneWouldShowMore)
            }
        }

        "the partner mini carries the partner's own age and gender mark only where the Grid would show that partner" {
            runBlocking {
                val viewer = UUID.randomUUID()
                val linkedOwner = UUID.randomUUID()
                val linkedPartner = UUID.randomUUID()
                val unlinkedOwner = UUID.randomUUID()
                val unlinkedPartner = UUID.randomUUID()
                dataSource.seedDiscoverableUser(viewer, "Viewer", viewerLon, viewerLat)
                dataSource.seedDiscoverableUser(linkedOwner, "Linked Owner", viewerLon + 0.001, viewerLat)
                dataSource.seedDiscoverableUser(linkedPartner, "Linked Partner", viewerLon + 0.001, viewerLat)
                dataSource.seedDiscoverableUser(unlinkedOwner, "Unlinked Owner", viewerLon + 0.002, viewerLat)
                dataSource.seedDiscoverableUser(unlinkedPartner, "Unlinked Partner", viewerLon + 0.002, viewerLat)
                dataSource.setTonightTestGender(linkedPartner, "woman")
                dataSource.setTonightTestGender(unlinkedPartner, "man")
                dataSource.insertTonightTestLink(linkedOwner, linkedPartner)
                dataSource.insertActiveTogetherSession(linkedOwner, linkedPartner, intent = "together")
                dataSource.insertActiveTogetherSession(unlinkedOwner, unlinkedPartner, intent = "together")

                suspend fun mini(owner: UUID) =
                    service()
                        .feed(viewer, radiusMeters = 50_000, intent = null, limit = 100)
                        .items
                        .single { it.person.userId == owner.toString() }
                        .linkedPartner

                val shown = assertNotNull(mini(linkedOwner))
                assertEquals(30, shown.age)
                assertEquals("woman", shown.gender)
                // No active link between them: the mini still shows (the session says they are together),
                // but the Grid would show no partner on that owner's card, so no marks.
                val unlinked = assertNotNull(mini(unlinkedOwner))
                assertNull(unlinked.age)
                assertNull(unlinked.gender)

                // Verified-only (and matches-only, hidden): the owner limits who sees their partner; no marks.
                dataSource.setTonightTestPartnerVisibility(linkedOwner, "verified_only")
                assertNull(mini(linkedOwner)?.age)
                dataSource.setTonightTestPartnerVisibility(linkedOwner, "public")
                assertEquals(30, mini(linkedOwner)?.age)

                // An incognito partner is never marked (the row turns list-only but stays).
                dataSource.setTonightTestIncognito(linkedPartner)
                assertNull(mini(linkedOwner)?.gender)
            }
        }
    })

private fun DataSource.setTonightTestGender(
    userId: UUID,
    gender: String,
) {
    connection.use { connection ->
        connection.prepareStatement("UPDATE profiles SET gender = ? WHERE user_id = ?").use { statement ->
            statement.setString(1, gender)
            statement.setObject(2, userId)
            statement.executeUpdate()
        }
    }
}

private fun DataSource.markTonightTestPhotoVerified(userId: UUID) {
    connection.use { connection ->
        connection
            .prepareStatement("UPDATE profiles SET face_photo_verified_at = now(), verified_at = now() WHERE user_id = ?")
            .use { statement ->
                statement.setObject(1, userId)
                statement.executeUpdate()
            }
    }
}

private fun DataSource.setTonightTestPartnerVisibility(
    userId: UUID,
    visibility: String,
) {
    connection.use { connection ->
        connection.prepareStatement("UPDATE discovery_settings SET partner_visibility = ? WHERE user_id = ?").use { statement ->
            statement.setString(1, visibility)
            statement.setObject(2, userId)
            statement.executeUpdate()
        }
    }
}

/** An active link from [userId] to [linkedUserId] (the direction the partner gate reads). */
private fun DataSource.insertTonightTestLink(
    userId: UUID,
    linkedUserId: UUID,
) {
    connection.use { connection ->
        connection
            .prepareStatement(
                "INSERT INTO user_profile_links (id, user_id, linked_user_id, status, accepted_at) VALUES (?, ?, ?, 'active', now())",
            ).use { statement ->
                statement.setObject(1, UUID.randomUUID())
                statement.setObject(2, userId)
                statement.setObject(3, linkedUserId)
                statement.executeUpdate()
            }
    }
}

/** A solo session with the T2 columns: live now by default, or `scheduled` from [startsAt]. */
private fun DataSource.insertT2Session(
    ownerUserId: UUID,
    status: String = "active",
    lookingFor: List<String> = emptyList(),
    verifiedOnly: Boolean = false,
    startsAt: Instant = Instant.now(),
): UUID {
    val sessionId = UUID.randomUUID()
    val now = Instant.now()
    connection.use { connection ->
        connection
            .prepareStatement(
                """
                INSERT INTO tonight_sessions (
                    id, created_by_user_id, mode, intent, host_mode, map_visible, status,
                    created_at, started_at, starts_at, expires_at, looking_for, verified_only
                )
                VALUES (?, ?, 'solo', 'solo', 'public_meet_first', true, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, sessionId)
                statement.setObject(2, ownerUserId)
                statement.setString(3, status)
                statement.setTimestamp(4, Timestamp.from(now))
                statement.setTimestamp(5, if (status == "active") Timestamp.from(startsAt) else null)
                statement.setTimestamp(6, Timestamp.from(startsAt))
                statement.setTimestamp(7, Timestamp.from(startsAt.plus(Duration.ofHours(2))))
                statement.setArray(8, connection.createArrayOf("text", lookingFor.toTypedArray()))
                statement.setBoolean(9, verifiedOnly)
                statement.executeUpdate()
            }
        connection.insertParticipant(sessionId, ownerUserId, role = "owner", approval = "approved")
    }
    return sessionId
}

private fun DataSource.insertMediaAsset(
    ownerUserId: UUID,
    assetId: UUID,
    processing: String,
    moderation: String,
) {
    connection.use { connection ->
        connection
            .prepareStatement(
                """
                INSERT INTO media_assets (
                    id, owner_user_id, media_type, storage_provider, storage_bucket,
                    storage_object_key, content_type, byte_size, processing_status, moderation_status, intended_album_kind
                )
                VALUES (?, ?, 'image', 'gcs', 'pynapli-local-media', ?, 'image/jpeg', 1024, ?, ?, 'profile')
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, assetId)
                statement.setObject(2, ownerUserId)
                statement.setString(3, "media/$assetId")
                statement.setString(4, processing)
                statement.setString(5, moderation)
                statement.executeUpdate()
            }
    }
}

private fun DataSource.insertActiveSoloSessionWithPhoto(
    ownerUserId: UUID,
    photoAssetId: UUID,
) {
    val sessionId = UUID.randomUUID()
    val now = Instant.now()
    connection.use { connection ->
        connection
            .prepareStatement(
                """
                INSERT INTO tonight_sessions (
                    id, created_by_user_id, mode, intent, host_mode, photo_media_asset_id,
                    map_visible, status, created_at, started_at, expires_at
                )
                VALUES (?, ?, 'solo', 'solo', 'public_meet_first', ?, true, 'active', ?, ?, ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, sessionId)
                statement.setObject(2, ownerUserId)
                statement.setObject(3, photoAssetId)
                statement.setTimestamp(4, Timestamp.from(now))
                statement.setTimestamp(5, Timestamp.from(now))
                statement.setTimestamp(6, Timestamp.from(now.plus(Duration.ofHours(2))))
                statement.executeUpdate()
            }
        connection.insertParticipant(sessionId, ownerUserId, role = "owner", approval = "approved")
    }
}

private object FakeMediaResolver : MediaAssetUrlResolver {
    override fun publicContentUrl(mediaAssetId: UUID): String = "https://media.example/$mediaAssetId"
}

private fun DataSource.seedDiscoverableUser(
    userId: UUID,
    displayName: String,
    longitude: Double,
    latitude: Double,
    showDistance: Boolean = true,
) {
    connection.use { connection ->
        connection
            .prepareStatement("INSERT INTO users (id, status) VALUES (?, 'active')")
            .use { statement ->
                statement.setObject(1, userId)
                statement.executeUpdate()
            }
        connection
            .prepareStatement(
                """
                INSERT INTO profiles (user_id, display_name, display_age, relationship_context, moderation_status, visibility_status)
                VALUES (?, ?, 30, 'single', 'approved', 'visible')
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, userId)
                statement.setString(2, displayName)
                statement.executeUpdate()
            }
        connection
            .prepareStatement(
                """
                INSERT INTO discovery_settings (user_id, grid_visible, swipe_visible, incognito, show_distance)
                VALUES (?, true, true, false, ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, userId)
                statement.setBoolean(2, showDistance)
                statement.executeUpdate()
            }
        connection
            .prepareStatement(
                """
                INSERT INTO user_locations (user_id, geom, location_source, accuracy_meters)
                VALUES (?, ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography, 'gps', 12)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, userId)
                statement.setDouble(2, longitude)
                statement.setDouble(3, latitude)
                statement.executeUpdate()
            }
    }
}

private fun DataSource.insertActiveSoloSession(
    ownerUserId: UUID,
    intent: String,
    mapVisible: Boolean = true,
    locationPrecision: String = "zone",
): UUID =
    insertSoloSession(
        ownerUserId,
        status = "active",
        expiresInHours = 2,
        intent = intent,
        mapVisible = mapVisible,
        locationPrecision = locationPrecision,
    )

private fun DataSource.insertSoloSession(
    ownerUserId: UUID,
    status: String,
    expiresInHours: Long,
    intent: String = "solo",
    mapVisible: Boolean = true,
    locationPrecision: String = "zone",
): UUID {
    val sessionId = UUID.randomUUID()
    val now = Instant.now()
    connection.use { connection ->
        connection
            .prepareStatement(
                """
                INSERT INTO tonight_sessions (
                    id, created_by_user_id, mode, intent, host_mode, map_visible, status,
                    created_at, started_at, expires_at, location_precision
                )
                VALUES (?, ?, 'solo', ?, 'public_meet_first', ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, sessionId)
                statement.setObject(2, ownerUserId)
                statement.setString(3, intent)
                statement.setBoolean(4, mapVisible)
                statement.setString(5, status)
                statement.setTimestamp(6, Timestamp.from(now))
                statement.setTimestamp(7, Timestamp.from(now))
                statement.setTimestamp(8, Timestamp.from(now.plus(Duration.ofHours(expiresInHours))))
                statement.setString(9, locationPrecision)
                statement.executeUpdate()
            }
        connection.insertParticipant(sessionId, ownerUserId, role = "owner", approval = "approved")
    }
    return sessionId
}

private fun DataSource.markTonightTestUserDeleted(userId: UUID) {
    connection.use { connection ->
        connection.prepareStatement("UPDATE users SET deleted_at = now() WHERE id = ?").use { statement ->
            statement.setObject(1, userId)
            statement.executeUpdate()
        }
    }
}

private fun DataSource.setTonightTestIncognito(userId: UUID) {
    connection.use { connection ->
        connection.prepareStatement("UPDATE discovery_settings SET incognito = true WHERE user_id = ?").use { statement ->
            statement.setObject(1, userId)
            statement.executeUpdate()
        }
    }
}

/** T1: one directory city row (the `travel_places` the "Just my city" placement reads). */
private fun DataSource.insertTonightDirectoryCity(
    name: String,
    latitude: Double,
    longitude: Double,
) {
    connection.use { connection ->
        connection
            .prepareStatement(
                """
                INSERT INTO travel_places (kind, country_code, name, ascii_name, latitude, longitude, population)
                VALUES ('city', 'FR', ?, ?, ?, ?, 100000)
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, name)
                statement.setString(2, name)
                statement.setDouble(3, latitude)
                statement.setDouble(4, longitude)
                statement.executeUpdate()
            }
    }
}

private fun DataSource.insertActiveTogetherSession(
    ownerUserId: UUID,
    partnerUserId: UUID,
    intent: String,
) {
    val sessionId = UUID.randomUUID()
    val now = Instant.now()
    connection.use { connection ->
        connection
            .prepareStatement(
                """
                INSERT INTO tonight_sessions (
                    id, created_by_user_id, mode, intent, host_mode, map_visible, status,
                    created_at, started_at, expires_at
                )
                VALUES (?, ?, 'together', ?, 'public_meet_first', true, 'active', ?, ?, ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, sessionId)
                statement.setObject(2, ownerUserId)
                statement.setString(3, intent)
                statement.setTimestamp(4, Timestamp.from(now))
                statement.setTimestamp(5, Timestamp.from(now))
                statement.setTimestamp(6, Timestamp.from(now.plus(Duration.ofHours(2))))
                statement.executeUpdate()
            }
        connection.insertParticipant(sessionId, ownerUserId, role = "owner", approval = "approved")
        connection.insertParticipant(sessionId, partnerUserId, role = "partner", approval = "approved")
    }
}

private fun java.sql.Connection.insertParticipant(
    sessionId: UUID,
    userId: UUID,
    role: String,
    approval: String,
) {
    prepareStatement(
        """
        INSERT INTO tonight_session_participants (session_id, user_id, role, approval_status, approved_at)
        VALUES (?, ?, ?, ?, now())
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, sessionId)
        statement.setObject(2, userId)
        statement.setString(3, role)
        statement.setString(4, approval)
        statement.executeUpdate()
    }
}

private fun DataSource.setPausedAt(
    ownerUserId: UUID,
    pausedAt: Instant?,
) {
    connection.use { connection ->
        connection
            .prepareStatement(
                """
                UPDATE tonight_sessions
                SET paused_at = ?
                WHERE created_by_user_id = ?
                """.trimIndent(),
            ).use { statement ->
                statement.setTimestamp(1, pausedAt?.let(Timestamp::from))
                statement.setObject(2, ownerUserId)
                statement.executeUpdate()
            }
    }
}

private fun DataSource.insertBlock(
    blockerUserId: UUID,
    blockedUserId: UUID,
) {
    connection.use { connection ->
        connection
            .prepareStatement(
                "INSERT INTO user_blocks (id, blocker_user_id, blocked_user_id) VALUES (?, ?, ?)",
            ).use { statement ->
                statement.setObject(1, UUID.randomUUID())
                statement.setObject(2, blockerUserId)
                statement.setObject(3, blockedUserId)
                statement.executeUpdate()
            }
    }
}

private fun DataSource.insertHidden(
    hiderUserId: UUID,
    hiddenUserId: UUID,
) {
    connection.use { connection ->
        connection
            .prepareStatement(
                "INSERT INTO user_hidden_profiles (id, hider_user_id, hidden_user_id) VALUES (?, ?, ?)",
            ).use { statement ->
                statement.setObject(1, UUID.randomUUID())
                statement.setObject(2, hiderUserId)
                statement.setObject(3, hiddenUserId)
                statement.executeUpdate()
            }
    }
}
