package com.pynapli.server.grid

import com.pynapli.server.discovery.DiscoveryFilters
import com.pynapli.server.presence.GridActiveAgo
import com.pynapli.server.swipe.JdbcSwipeRepository
import com.pynapli.server.testsupport.PynapliTestDatabase
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GridFilterDiscoveryTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        beforeTest {
            PynapliTestDatabase.reset()
        }

        "active boosts rank ahead of distance after discovery filters" {
            runBlocking {
                val viewer = UUID.fromString("00000000-0000-0000-0000-000000000941")
                val nearTarget = UUID.fromString("00000000-0000-0000-0000-000000000942")
                val boostedTarget = UUID.fromString("00000000-0000-0000-0000-000000000943")
                dataSource.insertDiscoverableUser(viewer, "Viewer", age = 38, longitude = -122.0841, latitude = 37.4220)
                dataSource.insertDiscoverableUser(nearTarget, "Near", age = 35, longitude = -122.0836, latitude = 37.4226)
                dataSource.insertDiscoverableUser(boostedTarget, "Boosted", age = 36, longitude = -122.0900, latitude = 37.4280)
                dataSource.insertBoostActivation(boostedTarget)

                val gridCards =
                    JdbcGridRepository(dataSource)
                        .queryNearby(
                            viewerUserId = viewer,
                            radiusMeters = 100_000,
                            limit = 10,
                        ).cards
                val swipeCards =
                    JdbcSwipeRepository(dataSource)
                        .queryDeck(
                            viewerUserId = viewer,
                            radiusMeters = 100_000,
                            limit = 10,
                        ).cards

                assertEquals(listOf(boostedTarget, nearTarget), gridCards.map { it.userId })
                assertEquals(listOf(boostedTarget, nearTarget), swipeCards.map { it.userId })
            }
        }

        "grid query with freshOnly keeps new accounts and new photos that were active today, and the card says so" {
            runBlocking {
                val viewer = UUID.fromString("00000000-0000-0000-0000-000000000d01")
                val newAccount = UUID.fromString("00000000-0000-0000-0000-000000000d02")
                val staleTarget = UUID.fromString("00000000-0000-0000-0000-000000000d03")
                val newPhoto = UUID.fromString("00000000-0000-0000-0000-000000000d04")
                val oldPhoto = UUID.fromString("00000000-0000-0000-0000-000000000d05")
                val newButIdle = UUID.fromString("00000000-0000-0000-0000-000000000d06")
                val now = Instant.now()
                dataSource.insertDiscoverableUser(viewer, "Viewer", age = 38, longitude = -122.0841, latitude = 37.4220)
                dataSource.insertDiscoverableUser(newAccount, "Fern", age = 30, longitude = -122.0836, latitude = 37.4226)
                dataSource.insertDiscoverableUser(staleTarget, "Otto", age = 41, longitude = -122.0838, latitude = 37.4228)
                dataSource.insertDiscoverableUser(newPhoto, "Pia", age = 33, longitude = -122.0839, latitude = 37.4227)
                dataSource.insertDiscoverableUser(oldPhoto, "Quin", age = 34, longitude = -122.0837, latitude = 37.4225)
                dataSource.insertDiscoverableUser(newButIdle, "Rae", age = 35, longitude = -122.0835, latitude = 37.4224)
                // Accounts are created "now" by default. Fern: brand new (and so active today).
                // Otto: 30-day-old account, active an hour ago, no new photo -> not fresh.
                dataSource.setUserCreatedDaysAgo(staleTarget, days = 30)
                dataSource.setLastActive(staleTarget, now.minus(Duration.ofHours(1)))
                // Pia: old account, photo added 2 h ago, active 1 h ago -> fresh.
                dataSource.setUserCreatedDaysAgo(newPhoto, days = 30)
                dataSource.insertApprovedProfilePhoto(newPhoto)
                dataSource.setProfilePhotosAddedHoursAgo(newPhoto, hours = 2)
                dataSource.setLastActive(newPhoto, now.minus(Duration.ofHours(1)))
                // Quin: old account, photo added 30 h ago, active now -> not fresh.
                dataSource.setUserCreatedDaysAgo(oldPhoto, days = 30)
                dataSource.insertApprovedProfilePhoto(oldPhoto)
                dataSource.setProfilePhotosAddedHoursAgo(oldPhoto, hours = 30)
                dataSource.setLastActive(oldPhoto, now)
                // Rae: 2-day-old account (inside 72 h) but last active 30 h ago -> not fresh.
                dataSource.setUserCreatedDaysAgo(newButIdle, days = 2)
                dataSource.setLastActive(newButIdle, now.minus(Duration.ofHours(30)))

                val repository = JdbcGridRepository(dataSource)
                val fresh =
                    repository
                        .queryNearby(
                            viewerUserId = viewer,
                            radiusMeters = 100_000,
                            limit = 12,
                            filters = DiscoveryFilters(freshOnly = true),
                        ).cards

                assertEquals(setOf(newAccount, newPhoto), fresh.map { it.userId }.toSet())
                assertTrue(fresh.all { it.fresh })

                // Without the filter, the card flag follows the same rule.
                val everyone = repository.queryNearby(viewerUserId = viewer, radiusMeters = 100_000, limit = 12).cards
                assertEquals(setOf(newAccount, newPhoto), everyone.filter { it.fresh }.map { it.userId }.toSet())
                assertEquals(5, everyone.size)
            }
        }

        "an old client's recentlyJoinedOnly means Fresh" {
            runBlocking {
                val viewer = UUID.fromString("00000000-0000-0000-0000-000000000d11")
                val newAccount = UUID.fromString("00000000-0000-0000-0000-000000000d12")
                val oldAccount = UUID.fromString("00000000-0000-0000-0000-000000000d13")
                dataSource.insertDiscoverableUser(viewer, "Viewer", age = 38, longitude = -122.0841, latitude = 37.4220)
                dataSource.insertDiscoverableUser(newAccount, "Fern", age = 30, longitude = -122.0836, latitude = 37.4226)
                dataSource.insertDiscoverableUser(oldAccount, "Otto", age = 41, longitude = -122.0838, latitude = 37.4228)
                dataSource.setUserCreatedDaysAgo(oldAccount, days = 5)
                dataSource.setLastActive(oldAccount, Instant.now())

                val cards =
                    GridService(JdbcGridRepository(dataSource))
                        .queryGrid(
                            viewer,
                            com.pynapli.shared.network.dto
                                .GridQueryRequestDto(radiusMeters = 100_000, recentlyJoinedOnly = true),
                        ).items

                // 5 days old was "recently joined" (7 days) but is not Fresh (72 h).
                assertEquals(listOf(newAccount.toString()), cards.map { it.userId })
                assertTrue(cards.single().fresh)
            }
        }

        // One "active" source (GridActivitySql.lastActiveAt): the filter, the card's activeAgo caption
        // and Fresh all read user_last_active. Before, the filter read user_sessions.last_seen_at, so a
        // member with a fresh session row but an old last-active row (or the reverse) disagreed.
        "grid query with activeTodayOnly matches exactly the cards whose caption says active today or sooner" {
            runBlocking {
                val viewer = UUID.fromString("00000000-0000-0000-0000-000000000c01")
                val activeTarget = UUID.fromString("00000000-0000-0000-0000-000000000c02")
                val staleTarget = UUID.fromString("00000000-0000-0000-0000-000000000c03")
                val sessionOnlyTarget = UUID.fromString("00000000-0000-0000-0000-000000000c04")
                val newAccount = UUID.fromString("00000000-0000-0000-0000-000000000c05")
                dataSource.insertDiscoverableUser(viewer, "Viewer", age = 38, longitude = -122.0841, latitude = 37.4220)
                dataSource.insertDiscoverableUser(activeTarget, "Ada", age = 35, longitude = -122.0836, latitude = 37.4226)
                dataSource.insertDiscoverableUser(staleTarget, "Stan", age = 33, longitude = -122.0838, latitude = 37.4228)
                dataSource.insertDiscoverableUser(sessionOnlyTarget, "Sid", age = 31, longitude = -122.0839, latitude = 37.4229)
                dataSource.insertDiscoverableUser(newAccount, "Nell", age = 29, longitude = -122.0837, latitude = 37.4227)
                // Old accounts, so account creation doesn't count as recent activity.
                listOf(activeTarget, staleTarget, sessionOnlyTarget).forEach { dataSource.setUserCreatedDaysAgo(it, days = 60) }
                val now = Instant.now()
                dataSource.setLastActive(activeTarget, now.minusSeconds(3_600)) // ~1h ago
                dataSource.setLastActive(staleTarget, now.minusSeconds(3L * 86_400)) // 3 days ago
                // A session seen just now but last-active 3 days ago: the old filter said "active today".
                dataSource.setLastActive(sessionOnlyTarget, now.minusSeconds(3L * 86_400))
                dataSource.insertSession(sessionOnlyTarget, lastSeenAt = now)
                // newAccount: created just now, no last-active row; counts as active, like the caption.

                val repository = JdbcGridRepository(dataSource)
                val activeToday =
                    repository
                        .queryNearby(viewerUserId = viewer, radiusMeters = 100_000, limit = 10, filters = DiscoveryFilters(activeTodayOnly = true))
                        .cards
                assertEquals(setOf(activeTarget, newAccount), activeToday.map { it.userId }.toSet())

                // Oracle: the captions GridService builds for the unfiltered page.
                val todayOrSooner = setOf(GridActiveAgo.ONLINE, GridActiveAgo.WITHIN_15_MINUTES, GridActiveAgo.WITHIN_1_HOUR, GridActiveAgo.WITHIN_3_HOURS, GridActiveAgo.TODAY)
                val captions =
                    GridService(JdbcGridRepository(dataSource))
                        .queryGrid(
                            viewer,
                            com.pynapli.shared.network.dto
                                .GridQueryRequestDto(radiusMeters = 100_000, limit = 60),
                        ).items
                        .filter { it.activeAgo in todayOrSooner }
                        .map { UUID.fromString(it.userId) }
                        .toSet()
                assertEquals(captions, activeToday.map { it.userId }.toSet())
            }
        }

        "grid query with verifiedOnly excludes unverified profiles" {
            runBlocking {
                val viewer = UUID.fromString("00000000-0000-0000-0000-000000000a01")
                val verifiedTarget = UUID.fromString("00000000-0000-0000-0000-000000000a02")
                val unverifiedTarget = UUID.fromString("00000000-0000-0000-0000-000000000a03")
                dataSource.insertDiscoverableUser(viewer, "Viewer", age = 38, longitude = -122.0841, latitude = 37.4220)
                dataSource.insertDiscoverableUser(verifiedTarget, "Vera", age = 35, longitude = -122.0836, latitude = 37.4226)
                dataSource.insertDiscoverableUser(unverifiedTarget, "Una", age = 33, longitude = -122.0838, latitude = 37.4228)
                dataSource.markProfileVerified(verifiedTarget)

                val repository = JdbcGridRepository(dataSource)
                val unfiltered = repository.queryNearby(viewer, radiusMeters = 100_000, limit = 10).cards
                val verifiedOnly =
                    repository
                        .queryNearby(
                            viewerUserId = viewer,
                            radiusMeters = 100_000,
                            limit = 10,
                            filters = DiscoveryFilters(verifiedOnly = true),
                        ).cards

                assertEquals(setOf(verifiedTarget, unverifiedTarget), unfiltered.map { it.userId }.toSet())
                assertEquals(listOf(verifiedTarget), verifiedOnly.map { it.userId })
            }
        }

        "grid query with intents filters to overlapping intent and excludes empty profiles" {
            runBlocking {
                val viewer = UUID.fromString("00000000-0000-0000-0000-0000000000a1")
                val dating = UUID.fromString("00000000-0000-0000-0000-0000000000a2")
                val events = UUID.fromString("00000000-0000-0000-0000-0000000000a3")
                val noIntent = UUID.fromString("00000000-0000-0000-0000-0000000000a4")
                dataSource.insertDiscoverableUser(viewer, "Viewer", age = 38, longitude = -122.0841, latitude = 37.4220)
                dataSource.insertDiscoverableUser(dating, "Dating", age = 30, longitude = -122.0836, latitude = 37.4226)
                dataSource.insertDiscoverableUser(events, "Events", age = 31, longitude = -122.0838, latitude = 37.4228)
                dataSource.insertDiscoverableUser(noIntent, "Plain", age = 32, longitude = -122.0830, latitude = 37.4230)
                dataSource.setProfileIntents(dating, listOf("dating", "open_to_singles"))
                dataSource.setProfileIntents(events, listOf("events"))

                val repository = JdbcGridRepository(dataSource)
                val datingOnly =
                    repository
                        .queryNearby(
                            viewerUserId = viewer,
                            radiusMeters = 100_000,
                            limit = 10,
                            filters = DiscoveryFilters(intents = setOf("dating")),
                        ).cards
                val openToCouples =
                    repository
                        .queryNearby(
                            viewerUserId = viewer,
                            radiusMeters = 100_000,
                            limit = 10,
                            filters = DiscoveryFilters(intents = setOf("open_to_couples")),
                        ).cards

                assertEquals(listOf(dating), datingOnly.map { it.userId })
                assertTrue(openToCouples.isEmpty(), "Untagged profile should not match an open_to_couples filter")
            }
        }

        "grid Tonight badge and filter come only from live sessions" {
            runBlocking {
                val viewer = UUID.fromString("00000000-0000-0000-0000-000000000f01")
                val session = UUID.fromString("00000000-0000-0000-0000-000000000f02")
                val noTonight = UUID.fromString("00000000-0000-0000-0000-000000000f04")
                dataSource.insertDiscoverableUser(viewer, "Viewer", age = 38, longitude = -122.0841, latitude = 37.4220)
                dataSource.insertDiscoverableUser(session, "Tonight", age = 30, longitude = -122.0836, latitude = 37.4226)
                dataSource.insertDiscoverableUser(noTonight, "Plain", age = 32, longitude = -122.0830, latitude = 37.4230)
                dataSource.insertActiveTonightSession(session)

                val repository = JdbcGridRepository(dataSource, rankCacheTtl = Duration.ZERO)
                val tonightOnly =
                    repository
                        .queryNearby(
                            viewerUserId = viewer,
                            radiusMeters = 100_000,
                            limit = 10,
                            filters = DiscoveryFilters(tonightAvailableOnly = true),
                        ).cards
                val unfiltered = repository.queryNearby(viewer, radiusMeters = 100_000, limit = 10).cards
                val byId = unfiltered.associateBy { it.userId }

                assertEquals(listOf(session), tonightOnly.map { it.userId })
                assertEquals(setOf(session, noTonight), byId.keys)
                assertEquals(true, byId[session]?.tonightActive, "Active session must show the Tonight badge")
                assertEquals(false, byId[noTonight]?.tonightActive)
            }
        }

        "grid query with logisticsTags filters to overlapping tag and excludes untagged profiles" {
            runBlocking {
                val viewer = UUID.fromString("00000000-0000-0000-0000-000000000e01")
                val hosts = UUID.fromString("00000000-0000-0000-0000-000000000e02")
                val travels = UUID.fromString("00000000-0000-0000-0000-000000000e03")
                val untagged = UUID.fromString("00000000-0000-0000-0000-000000000e04")
                dataSource.insertDiscoverableUser(viewer, "Viewer", age = 38, longitude = -122.0841, latitude = 37.4220)
                dataSource.insertDiscoverableUser(hosts, "Hosts", age = 30, longitude = -122.0836, latitude = 37.4226)
                dataSource.insertDiscoverableUser(travels, "Travels", age = 31, longitude = -122.0838, latitude = 37.4228)
                dataSource.insertDiscoverableUser(untagged, "Plain", age = 32, longitude = -122.0830, latitude = 37.4230)
                dataSource.setProfileLogisticsTags(hosts, listOf("hosts", "hotel_friendly"))
                dataSource.setProfileLogisticsTags(travels, listOf("travels"))

                val repository = JdbcGridRepository(dataSource)
                val hostsOnly =
                    repository
                        .queryNearby(
                            viewerUserId = viewer,
                            radiusMeters = 100_000,
                            limit = 10,
                            filters = DiscoveryFilters(logisticsTags = setOf("hosts")),
                        ).cards
                val publicOnly =
                    repository
                        .queryNearby(
                            viewerUserId = viewer,
                            radiusMeters = 100_000,
                            limit = 10,
                            filters = DiscoveryFilters(logisticsTags = setOf("public_meet_first")),
                        ).cards

                assertEquals(listOf(hosts), hostsOnly.map { it.userId })
                assertTrue(publicOnly.isEmpty(), "Untagged profile should not match a public_meet_first filter")
            }
        }

        "grid query with lifestyleTags filters to overlapping tag and excludes untagged profiles" {
            runBlocking {
                val viewer = UUID.fromString("00000000-0000-0000-0000-000000000d01")
                val softSwap = UUID.fromString("00000000-0000-0000-0000-000000000d02")
                val fullSwap = UUID.fromString("00000000-0000-0000-0000-000000000d03")
                val untagged = UUID.fromString("00000000-0000-0000-0000-000000000d04")
                dataSource.insertDiscoverableUser(viewer, "Viewer", age = 38, longitude = -122.0841, latitude = 37.4220)
                dataSource.insertDiscoverableUser(softSwap, "Soft", age = 30, longitude = -122.0836, latitude = 37.4226)
                dataSource.insertDiscoverableUser(fullSwap, "Full", age = 31, longitude = -122.0838, latitude = 37.4228)
                dataSource.insertDiscoverableUser(untagged, "Plain", age = 32, longitude = -122.0830, latitude = 37.4230)
                dataSource.setProfileLifestyleTags(softSwap, listOf("soft_swap", "experienced"))
                dataSource.setProfileLifestyleTags(fullSwap, listOf("full_swap"))

                val repository = JdbcGridRepository(dataSource)
                val softOnly =
                    repository
                        .queryNearby(
                            viewerUserId = viewer,
                            radiusMeters = 100_000,
                            limit = 10,
                            filters = DiscoveryFilters(lifestyleTags = setOf("soft_swap")),
                        ).cards
                val softOrFull =
                    repository
                        .queryNearby(
                            viewerUserId = viewer,
                            radiusMeters = 100_000,
                            limit = 10,
                            filters = DiscoveryFilters(lifestyleTags = setOf("soft_swap", "full_swap")),
                        ).cards
                val anyKink =
                    repository
                        .queryNearby(
                            viewerUserId = viewer,
                            radiusMeters = 100_000,
                            limit = 10,
                            filters = DiscoveryFilters(lifestyleTags = setOf("kink_friendly")),
                        ).cards

                assertEquals(listOf(softSwap), softOnly.map { it.userId })
                assertEquals(setOf(softSwap, fullSwap), softOrFull.map { it.userId }.toSet())
                assertTrue(anyKink.isEmpty(), "Untagged profile should not match a kink_friendly filter")
            }
        }

        "grid query with discoveryStyles filters to matching style" {
            runBlocking {
                val viewer = UUID.fromString("00000000-0000-0000-0000-000000000c01")
                val solo = UUID.fromString("00000000-0000-0000-0000-000000000c02")
                val together = UUID.fromString("00000000-0000-0000-0000-000000000c03")
                val social = UUID.fromString("00000000-0000-0000-0000-000000000c04")
                dataSource.insertDiscoverableUser(viewer, "Viewer", age = 38, longitude = -122.0841, latitude = 37.4220)
                dataSource.insertDiscoverableUser(solo, "Solo", age = 30, longitude = -122.0836, latitude = 37.4226)
                dataSource.insertDiscoverableUser(together, "Together", age = 31, longitude = -122.0838, latitude = 37.4228)
                dataSource.insertDiscoverableUser(social, "Social", age = 32, longitude = -122.0830, latitude = 37.4230)
                dataSource.setProfileDiscoveryStyle(solo, "solo")
                dataSource.setProfileDiscoveryStyle(together, "together")
                dataSource.setProfileDiscoveryStyle(social, "social")

                val repository = JdbcGridRepository(dataSource)
                val soloOnly =
                    repository
                        .queryNearby(
                            viewerUserId = viewer,
                            radiusMeters = 100_000,
                            limit = 10,
                            filters = DiscoveryFilters(discoveryStyles = setOf("solo")),
                        ).cards
                val soloOrTogether =
                    repository
                        .queryNearby(
                            viewerUserId = viewer,
                            radiusMeters = 100_000,
                            limit = 10,
                            filters = DiscoveryFilters(discoveryStyles = setOf("solo", "together")),
                        ).cards

                assertEquals(listOf(solo), soloOnly.map { it.userId })
                assertEquals(setOf(solo, together), soloOrTogether.map { it.userId }.toSet())
            }
        }

        "grid query with genders hard-filters to matching gender" {
            runBlocking {
                val viewer = UUID.fromString("00000000-0000-0000-0000-000000000e01")
                val woman = UUID.fromString("00000000-0000-0000-0000-000000000e02")
                val man = UUID.fromString("00000000-0000-0000-0000-000000000e03")
                val blank = UUID.fromString("00000000-0000-0000-0000-000000000e04")
                dataSource.insertDiscoverableUser(viewer, "Viewer", age = 38, longitude = -122.0841, latitude = 37.4220)
                dataSource.insertDiscoverableUser(woman, "Wanda", age = 30, longitude = -122.0836, latitude = 37.4226)
                dataSource.insertDiscoverableUser(man, "Manny", age = 31, longitude = -122.0838, latitude = 37.4228)
                dataSource.insertDiscoverableUser(blank, "Blank", age = 32, longitude = -122.0830, latitude = 37.4230)
                dataSource.setProfileGender(woman, "woman")
                dataSource.setProfileGender(man, "man")

                val repository = JdbcGridRepository(dataSource)
                val womenOnly =
                    repository
                        .queryNearby(
                            viewerUserId = viewer,
                            radiusMeters = 100_000,
                            limit = 10,
                            filters = DiscoveryFilters(genders = setOf("woman")),
                        ).cards
                val womenOrMen =
                    repository
                        .queryNearby(
                            viewerUserId = viewer,
                            radiusMeters = 100_000,
                            limit = 10,
                            filters = DiscoveryFilters(genders = setOf("woman", "man")),
                        ).cards

                assertEquals(listOf(woman), womenOnly.map { it.userId })
                assertEquals(setOf(woman, man), womenOrMen.map { it.userId }.toSet())
            }
        }

        "grid query with orientations hard-filters to matching orientation" {
            runBlocking {
                val viewer = UUID.fromString("00000000-0000-0000-0000-000000000f01")
                val pan = UUID.fromString("00000000-0000-0000-0000-000000000f02")
                val straight = UUID.fromString("00000000-0000-0000-0000-000000000f03")
                dataSource.insertDiscoverableUser(viewer, "Viewer", age = 38, longitude = -122.0841, latitude = 37.4220)
                dataSource.insertDiscoverableUser(pan, "Pat", age = 30, longitude = -122.0836, latitude = 37.4226)
                dataSource.insertDiscoverableUser(straight, "Sam", age = 31, longitude = -122.0838, latitude = 37.4228)
                dataSource.setProfileOrientation(pan, "pansexual")
                dataSource.setProfileOrientation(straight, "straight")

                val repository = JdbcGridRepository(dataSource)
                val panOnly =
                    repository
                        .queryNearby(
                            viewerUserId = viewer,
                            radiusMeters = 100_000,
                            limit = 10,
                            filters = DiscoveryFilters(orientations = setOf("pansexual")),
                        ).cards

                assertEquals(listOf(pan), panOnly.map { it.userId })
            }
        }

        "grid query with withPhotosOnly excludes profiles without an approved public photo" {
            runBlocking {
                val viewer = UUID.fromString("00000000-0000-0000-0000-0000000a0e01")
                val withPhoto = UUID.fromString("00000000-0000-0000-0000-0000000a0e02")
                val noPhoto = UUID.fromString("00000000-0000-0000-0000-0000000a0e03")
                dataSource.insertDiscoverableUser(viewer, "Viewer", age = 38, longitude = -122.0841, latitude = 37.4220)
                dataSource.insertDiscoverableUser(withPhoto, "Pia", age = 30, longitude = -122.0836, latitude = 37.4226)
                dataSource.insertDiscoverableUser(noPhoto, "Noah", age = 31, longitude = -122.0838, latitude = 37.4228)
                dataSource.insertApprovedProfilePhoto(withPhoto)

                val repository = JdbcGridRepository(dataSource)
                val withPhotosOnly =
                    repository
                        .queryNearby(
                            viewerUserId = viewer,
                            radiusMeters = 100_000,
                            limit = 10,
                            filters = DiscoveryFilters(withPhotosOnly = true),
                        ).cards
                val unfiltered =
                    repository
                        .queryNearby(
                            viewerUserId = viewer,
                            radiusMeters = 100_000,
                            limit = 10,
                            filters = DiscoveryFilters(),
                        ).cards

                assertEquals(listOf(withPhoto), withPhotosOnly.map { it.userId })
                assertEquals(setOf(withPhoto, noPhoto), unfiltered.map { it.userId }.toSet())
            }
        }

        "grid query with facePhotoVerifiedOnly and ageVerifiedOnly each filter to their column" {
            runBlocking {
                val viewer = UUID.fromString("00000000-0000-0000-0000-000000000b01")
                val faceOnly = UUID.fromString("00000000-0000-0000-0000-000000000b02")
                val ageOnly = UUID.fromString("00000000-0000-0000-0000-000000000b03")
                val unverified = UUID.fromString("00000000-0000-0000-0000-000000000b04")
                dataSource.insertDiscoverableUser(viewer, "Viewer", age = 38, longitude = -122.0841, latitude = 37.4220)
                dataSource.insertDiscoverableUser(faceOnly, "Face", age = 30, longitude = -122.0836, latitude = 37.4226)
                dataSource.insertDiscoverableUser(ageOnly, "Age", age = 31, longitude = -122.0838, latitude = 37.4228)
                dataSource.insertDiscoverableUser(unverified, "Plain", age = 32, longitude = -122.0830, latitude = 37.4230)
                dataSource.markFacePhotoVerified(faceOnly)
                dataSource.markAgeVerified(ageOnly)

                val repository = JdbcGridRepository(dataSource)
                val faceFiltered =
                    repository
                        .queryNearby(
                            viewerUserId = viewer,
                            radiusMeters = 100_000,
                            limit = 10,
                            filters = DiscoveryFilters(facePhotoVerifiedOnly = true),
                        ).cards
                val ageFiltered =
                    repository
                        .queryNearby(
                            viewerUserId = viewer,
                            radiusMeters = 100_000,
                            limit = 10,
                            filters = DiscoveryFilters(ageVerifiedOnly = true),
                        ).cards

                assertEquals(listOf(faceOnly), faceFiltered.map { it.userId })
                assertEquals(listOf(ageOnly), ageFiltered.map { it.userId })
            }
        }

        "grid card surfaces tonightActive when the candidate has a live Playing Tonight session" {
            runBlocking {
                val viewer = UUID.fromString("00000000-0000-0000-0000-0000000040a1")
                val playingTonight = UUID.fromString("00000000-0000-0000-0000-0000000040a2")
                val notTonight = UUID.fromString("00000000-0000-0000-0000-0000000040a3")
                dataSource.insertDiscoverableUser(viewer, "Viewer", age = 38, longitude = -122.0841, latitude = 37.4220)
                dataSource.insertDiscoverableUser(playingTonight, "Maya", age = 35, longitude = -122.0836, latitude = 37.4226)
                dataSource.insertDiscoverableUser(notTonight, "Alex", age = 36, longitude = -122.0838, latitude = 37.4228)
                dataSource.insertActiveTonightSession(playingTonight)

                val cards =
                    JdbcGridRepository(dataSource, rankCacheTtl = Duration.ZERO)
                        .queryNearby(viewer, radiusMeters = 100_000, limit = 10)
                        .cards

                val byId = cards.associateBy { it.userId }
                assertEquals(true, byId[playingTonight]?.tonightActive, "Session owner must show tonightActive")
                assertEquals(false, byId[notTonight]?.tonightActive, "Non-session candidate must not show tonightActive")
            }
        }

        "grid tonightAvailableOnly filter returns only individuals with a live session" {
            runBlocking {
                val viewer = UUID.fromString("00000000-0000-0000-0000-0000000040b1")
                val playingTonight = UUID.fromString("00000000-0000-0000-0000-0000000040b2")
                val notTonight = UUID.fromString("00000000-0000-0000-0000-0000000040b3")
                dataSource.insertDiscoverableUser(viewer, "Viewer", age = 38, longitude = -122.0841, latitude = 37.4220)
                dataSource.insertDiscoverableUser(playingTonight, "Maya", age = 35, longitude = -122.0836, latitude = 37.4226)
                dataSource.insertDiscoverableUser(notTonight, "Alex", age = 36, longitude = -122.0838, latitude = 37.4228)
                dataSource.insertActiveTonightSession(playingTonight)

                val cards =
                    JdbcGridRepository(dataSource, rankCacheTtl = Duration.ZERO)
                        .queryNearby(
                            viewer,
                            radiusMeters = 100_000,
                            limit = 10,
                            filters = DiscoveryFilters(tonightAvailableOnly = true),
                        ).cards

                assertEquals(listOf(playingTonight), cards.map { it.userId })
            }
        }

        "T2 grid moon badge and filter: no badge for a session planned for later, verified-only only for verified viewers" {
            runBlocking {
                val viewer = UUID.fromString("00000000-0000-0000-0000-0000000042c1")
                val verifiedOnlyOwner = UUID.fromString("00000000-0000-0000-0000-0000000042c2")
                val laterOwner = UUID.fromString("00000000-0000-0000-0000-0000000042c3")
                val publicOwner = UUID.fromString("00000000-0000-0000-0000-0000000042c4")
                dataSource.insertDiscoverableUser(viewer, "Viewer", age = 38, longitude = -122.0841, latitude = 37.4220)
                dataSource.insertDiscoverableUser(verifiedOnlyOwner, "Vera", age = 31, longitude = -122.0836, latitude = 37.4226)
                dataSource.insertDiscoverableUser(laterOwner, "Lars", age = 33, longitude = -122.0838, latitude = 37.4228)
                dataSource.insertDiscoverableUser(publicOwner, "Pat", age = 34, longitude = -122.0837, latitude = 37.4225)
                dataSource.insertT2GridTonightSession(verifiedOnlyOwner, status = "active", startsAt = Instant.now(), verifiedOnly = true)
                dataSource.insertT2GridTonightSession(
                    laterOwner,
                    status = "scheduled",
                    startsAt = Instant.now().plus(Duration.ofHours(3)),
                    verifiedOnly = false,
                )
                dataSource.insertActiveTonightSession(publicOwner)

                val repository = JdbcGridRepository(dataSource, rankCacheTtl = Duration.ZERO)

                val unverifiedCards = repository.queryNearby(viewer, radiusMeters = 100_000, limit = 10).cards.associateBy { it.userId }
                assertEquals(false, unverifiedCards[verifiedOnlyOwner]?.tonightActive, "verified-only: no badge for an unverified viewer")
                assertEquals(false, unverifiedCards[laterOwner]?.tonightActive, "planned for later: no badge until it starts")
                assertEquals(true, unverifiedCards[publicOwner]?.tonightActive)
                val unverifiedTonight =
                    repository
                        .queryNearby(viewer, radiusMeters = 100_000, limit = 10, filters = DiscoveryFilters(tonightAvailableOnly = true))
                        .cards
                        .map { it.userId }
                assertEquals(listOf(publicOwner), unverifiedTonight)

                dataSource.markGridTestPhotoVerified(viewer)
                val verifiedCards = repository.queryNearby(viewer, radiusMeters = 100_000, limit = 10).cards.associateBy { it.userId }
                assertEquals(true, verifiedCards[verifiedOnlyOwner]?.tonightActive)
                assertEquals(false, verifiedCards[laterOwner]?.tonightActive)
                val verifiedTonight =
                    repository
                        .queryNearby(viewer, radiusMeters = 100_000, limit = 10, filters = DiscoveryFilters(tonightAvailableOnly = true))
                        .cards
                        .map { it.userId }
                        .toSet()
                assertEquals(setOf(verifiedOnlyOwner, publicOwner), verifiedTonight)
            }
        }
    })

private fun javax.sql.DataSource.markGridTestPhotoVerified(userId: UUID) {
    connection.use { connection ->
        connection
            .prepareStatement("UPDATE profiles SET face_photo_verified_at = now(), verified_at = now() WHERE user_id = ?")
            .use { statement ->
                statement.setObject(1, userId)
                statement.executeUpdate()
            }
    }
}

/** A solo Tonight session with the T2 columns (V139). */
private fun javax.sql.DataSource.insertT2GridTonightSession(
    userId: UUID,
    status: String,
    startsAt: Instant,
    verifiedOnly: Boolean,
) {
    val sessionId = UUID.randomUUID()
    connection.use { connection ->
        connection
            .prepareStatement(
                """
                INSERT INTO tonight_sessions (
                    id, created_by_user_id, mode, intent, host_mode, map_visible,
                    status, created_at, started_at, starts_at, expires_at, verified_only
                )
                VALUES (?, ?, 'solo', 'solo', 'public_meet_first', true, ?, now(), ?, ?, ?, ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, sessionId)
                statement.setObject(2, userId)
                statement.setString(3, status)
                statement.setTimestamp(4, if (status == "active") java.sql.Timestamp.from(startsAt) else null)
                statement.setTimestamp(5, java.sql.Timestamp.from(startsAt))
                statement.setTimestamp(6, java.sql.Timestamp.from(startsAt.plus(Duration.ofHours(2))))
                statement.setBoolean(7, verifiedOnly)
                statement.executeUpdate()
            }
        connection
            .prepareStatement(
                """
                INSERT INTO tonight_session_participants (session_id, user_id, role, approval_status, approved_at)
                VALUES (?, ?, 'owner', 'approved', now())
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, sessionId)
                statement.setObject(2, userId)
                statement.executeUpdate()
            }
    }
}
