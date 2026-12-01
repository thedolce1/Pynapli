package com.pynapli.server.tonight.checkin

import com.pynapli.server.account.JdbcAccountDataExportArchiver
import com.pynapli.server.contactblocks.ContactBlockTestGraph
import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.grid.insertActiveProfileLink
import com.pynapli.server.grid.insertActiveTravelLocation
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.grid.moveUser
import com.pynapli.server.location.DirectoryPlaceSearchProvider
import com.pynapli.server.location.JdbcTravelPlaceRepository
import com.pynapli.server.metinperson.MetInPersonAccountData
import com.pynapli.server.profilelink.JdbcProfileLinkRepository
import com.pynapli.server.safety.AccountRiskStateRecord
import com.pynapli.server.safety.JdbcBlockRepository
import com.pynapli.server.safety.JdbcHiddenProfileRepository
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.RiskPolicyService
import com.pynapli.server.testsupport.CountingRateLimitRepository
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.tonight.JdbcTonightFeedRepository
import com.pynapli.server.tonight.JdbcTonightSessionRepository
import com.pynapli.server.tonight.TonightFeedService
import com.pynapli.server.tonight.TonightRowVisibility
import com.pynapli.server.tonight.TonightSessionException
import com.pynapli.server.tonight.TonightSessionService
import com.pynapli.server.tonight.venues.JdbcTonightVenueRepository
import com.pynapli.server.tonight.venues.TonightVenueModerationService
import com.pynapli.server.tonight.venues.TonightVenueReportTokens
import com.pynapli.server.tonight.venues.TonightVenueRules
import com.pynapli.server.tonight.venues.TonightVenueService
import com.pynapli.server.tonight.venues.insertCity
import com.pynapli.server.tonight.venues.insertVenue
import com.pynapli.shared.network.dto.ActivityFeedResponseDto
import com.pynapli.shared.network.dto.GridQueryRequestDto
import com.pynapli.shared.network.dto.GridQueryResponseDto
import com.pynapli.shared.network.dto.PublicProfileDto
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import com.pynapli.shared.network.dto.SwipeDeckResponseDto
import com.pynapli.shared.network.dto.TonightCheckInRequestDto
import com.pynapli.shared.network.dto.TonightFeedResponseDto
import com.pynapli.shared.network.dto.TonightVenueCrowdBuckets
import com.pynapli.shared.network.dto.TonightVenueNearbyRequestDto
import com.pynapli.shared.network.dto.UpdateTonightCheckInRequestDto
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.security.SecureRandom
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Tonight T4b venue check-in (PLAYING_TONIGHT_SPEC "Venue check-in (T4)") over the real schema: the
 * check-in gates, the "Here now" roster and its identical empty answer, the crowd buckets, city
 * placement on the feed, no venue on any other surface, every end path deleting the row, the export,
 * the together-session approval flow and its neutral pushes, and the rate limits.
 */
class TonightVenueCheckInIntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        beforeTest {
            PynapliTestDatabase.reset()
        }

        "a solo check-in is live after a jittered delay, forces verified-only, and check-out restores it" {
            runBlocking {
                val world = CheckInWorld(dataSource)
                val venue = dataSource.insertVenue(VENUE_NAME, VENUE_LAT, VENUE_LON, TonightVenueRules.STATUS_ACTIVE)
                val owner = dataSource.member("Olive")
                val session = dataSource.liveSession(owner)
                val start = world.clock.instant()

                val current = world.checkIns.checkIn(owner, TonightCheckInRequestDto(venueId = venue.toString(), delay = "15"))

                val checkIn = assertNotNull(current.session?.checkIn)
                assertEquals(venue.toString(), checkIn.venueId)
                assertEquals(VENUE_NAME, checkIn.venueName)
                assertEquals(TonightCheckInRules.STATUS_LIVE, checkIn.status)
                assertFalse(checkIn.needsYourApproval)
                val delay = Duration.between(start, Instant.parse(checkIn.visibleFrom))
                assertTrue(delay >= Duration.ofMinutes(10) && delay <= Duration.ofMinutes(20), "delay $delay")
                assertTrue(!Instant.parse(checkIn.hardExpiresAt).isAfter(start.plus(Duration.ofHours(6))))
                assertTrue(current.session!!.verifiedOnly, "checking in forces verified-only")
                assertTrue(dataSource.verifiedOnly(session))
                // The owner's own current session carries it too (participants only).
                assertNotNull(
                    world.sessions
                        .current(owner)
                        .session
                        ?.checkIn,
                )

                val after = world.checkIns.checkOut(owner)
                assertNull(after.session?.checkIn)
                assertFalse(dataSource.verifiedOnly(session), "the owner's own choice comes back")
                assertEquals(0, dataSource.checkInRows())
                // Idempotent.
                world.checkIns.checkOut(owner)
            }
        }

        "the delay is about 15 or about 30 minutes with jitter, and never immediate" {
            val random = SecureRandom()
            repeat(500) {
                val fifteen = assertNotNull(TonightCheckInRules.visibilityDelay("15", random))
                assertTrue(fifteen >= Duration.ofMinutes(10) && fifteen <= Duration.ofMinutes(20), "$fifteen")
                val thirty = assertNotNull(TonightCheckInRules.visibilityDelay("30", random))
                assertTrue(thirty >= Duration.ofMinutes(25) && thirty <= Duration.ofMinutes(35), "$thirty")
            }
            listOf(null, "", "0", "now", "5", "45").forEach { assertNull(TonightCheckInRules.visibilityDelay(it, random), "$it") }
            runBlocking {
                val world = CheckInWorld(dataSource)
                val venue = dataSource.insertVenue(VENUE_NAME, VENUE_LAT, VENUE_LON, TonightVenueRules.STATUS_ACTIVE)
                val owner = dataSource.member("Olive")
                dataSource.liveSession(owner)
                world.assertCode("INVALID_TONIGHT_CHECK_IN_DELAY") { world.checkIns.checkIn(owner, TonightCheckInRequestDto(venue.toString(), delay = "0")) }
            }
        }

        "check-in gates: verification, risk, incognito, a live session, the radius by own cell only, an active venue, one at a time" {
            runBlocking {
                val world = CheckInWorld(dataSource)
                val venue = dataSource.insertVenue(VENUE_NAME, VENUE_LAT, VENUE_LON, TonightVenueRules.STATUS_ACTIVE)
                val closed = dataSource.insertVenue("Closed Club", VENUE_LAT, VENUE_LON, TonightVenueRules.STATUS_CLOSED)

                fun request(id: UUID = venue) = TonightCheckInRequestDto(venueId = id.toString(), delay = "30")

                val unverified = dataSource.member("Una", verified = false)
                dataSource.liveSession(unverified)
                world.assertCode("TONIGHT_CHECK_IN_VERIFICATION_REQUIRED") { world.checkIns.checkIn(unverified, request()) }

                val restricted = dataSource.member("Rex")
                dataSource.liveSession(restricted)
                world.restricted += restricted
                world.assertCode("RISK_RESTRICTED") { world.checkIns.checkIn(restricted, request()) }

                val incognito = dataSource.member("Ivy")
                dataSource.liveSession(incognito)
                dataSource.exec("UPDATE discovery_settings SET incognito = true WHERE user_id = ?", incognito)
                world.assertCode("TONIGHT_CHECK_IN_UNAVAILABLE") { world.checkIns.checkIn(incognito, request()) }

                val noSession = dataSource.member("Nina")
                world.assertCode("TONIGHT_CHECK_IN_NO_LIVE_SESSION") { world.checkIns.checkIn(noSession, request()) }

                val planned = dataSource.member("Paul")
                dataSource.liveSession(planned, status = "scheduled", startsIn = Duration.ofHours(2))
                world.assertCode("TONIGHT_CHECK_IN_NO_LIVE_SESSION") { world.checkIns.checkIn(planned, request()) }

                // ~2.2 km away: past the 1.5 km check-in radius.
                val far = dataSource.member("Fay", lonOffset = 0.03)
                dataSource.liveSession(far)
                world.assertCode("TONIGHT_VENUE_TOO_FAR") { world.checkIns.checkIn(far, request()) }

                // Home ~73 km away, Travel point on the venue: the travel point never counts.
                val traveller = dataSource.member("Tia", lonOffset = 1.0)
                dataSource.insertActiveTravelLocation(traveller, "Paris", VENUE_LAT, VENUE_LON)
                dataSource.liveSession(traveller)
                world.assertCode("TONIGHT_VENUE_TOO_FAR") { world.checkIns.checkIn(traveller, request()) }

                val owner = dataSource.member("Olive")
                dataSource.liveSession(owner)
                world.assertCode("TONIGHT_VENUE_NOT_FOUND") { world.checkIns.checkIn(owner, request(closed)) }
                world.assertCode("TONIGHT_VENUE_NOT_FOUND") { world.checkIns.checkIn(owner, request(UUID.randomUUID())) }
                world.assertCode("TONIGHT_VENUE_NOT_FOUND") { world.checkIns.checkIn(owner, TonightCheckInRequestDto("not-a-uuid", "15")) }
                world.checkIns.checkIn(owner, request())
                world.assertCode("TONIGHT_CHECK_IN_ALREADY_ACTIVE") { world.checkIns.checkIn(owner, request()) }
                assertEquals(1, dataSource.checkInRows())
            }
        }

        "the roster is empty before visible_from, then lists co-present members with no location at all" {
            runBlocking {
                val world = CheckInWorld(dataSource)
                val venue = dataSource.insertVenue(VENUE_NAME, VENUE_LAT, VENUE_LON, TonightVenueRules.STATUS_ACTIVE)
                val viewer = dataSource.member("Vic")
                val other = dataSource.member("Bea")
                dataSource.liveSession(viewer)
                val otherSession = dataSource.liveSession(other)
                world.checkIns.checkIn(viewer, TonightCheckInRequestDto(venue.toString(), "15"))
                world.checkIns.checkIn(other, TonightCheckInRequestDto(venue.toString(), "15"))

                world.clock.advance(Duration.ofMinutes(5))
                assertTrue(
                    world.checkIns
                        .roster(viewer, venue.toString())
                        .items
                        .isEmpty(),
                )

                world.clock.advance(Duration.ofMinutes(16))
                val roster = world.checkIns.roster(viewer, venue.toString())
                val row = roster.items.single()
                assertEquals(otherSession.toString(), row.sessionId)
                assertEquals(other.toString(), row.person.userId)
                assertNull(row.person.distanceLabel)
                assertNull(row.person.distanceMeters)
                assertNull(row.person.zoneKey)
                assertNull(row.bubbleKey)
                assertTrue(roster.bubbles.isEmpty())
                val json = world.json.encodeToString(TonightFeedResponseDto.serializer(), roster)
                assertFalse(json.contains(VENUE_NAME), json)
                assertFalse(json.contains(venue.toString()), json)
            }
        }

        "anyone not checked in there gets exactly the same empty roster as a real empty one" {
            runBlocking {
                val world = CheckInWorld(dataSource)
                val venue = dataSource.insertVenue(VENUE_NAME, VENUE_LAT, VENUE_LON, TonightVenueRules.STATUS_ACTIVE)
                val elsewhere = dataSource.insertVenue("Other Club", VENUE_LAT, VENUE_LON + 0.002, TonightVenueRules.STATUS_ACTIVE)
                val alone = dataSource.member("Al")
                val outsider = dataSource.member("Oz")
                val atOther = dataSource.member("Ot")
                dataSource.liveSession(alone)
                dataSource.liveSession(atOther)
                world.checkIns.checkIn(alone, TonightCheckInRequestDto(venue.toString(), "15"))
                world.checkIns.checkIn(atOther, TonightCheckInRequestDto(elsewhere.toString(), "15"))
                world.clock.advance(Duration.ofMinutes(36))

                fun encode(response: TonightFeedResponseDto) = world.json.encodeToString(TonightFeedResponseDto.serializer(), response)
                val realEmpty = encode(world.checkIns.roster(alone, venue.toString()))
                listOf(
                    world.checkIns.roster(outsider, venue.toString()),
                    world.checkIns.roster(atOther, venue.toString()),
                    world.checkIns.roster(outsider, UUID.randomUUID().toString()),
                    world.checkIns.roster(outsider, "not-a-uuid"),
                    world.checkIns.roster(outsider, null),
                ).forEach { assertEquals(realEmpty, encode(it)) }
            }
        }

        "the roster drops blocks both ways, hides, unverified, incognito and restricted owners, and non-mutual matches" {
            runBlocking {
                val world = CheckInWorld(dataSource)
                val venue = dataSource.insertVenue(VENUE_NAME, VENUE_LAT, VENUE_LON, TonightVenueRules.STATUS_ACTIVE)
                val viewer = dataSource.member("Vic")
                dataSource.exec("UPDATE profiles SET gender = 'man' WHERE user_id = ?", viewer)
                val clean = dataSource.member("Clean")
                val blockedByViewer = dataSource.member("B1")
                val blockerOfViewer = dataSource.member("B2")
                val hidden = dataSource.member("Hid")
                val goesUnverified = dataSource.member("Unv")
                val goesIncognito = dataSource.member("Inc")
                val goesRestricted = dataSource.member("Res")
                val wantsCouples = dataSource.member("Cpl")
                listOf(viewer, clean, blockedByViewer, blockerOfViewer, hidden, goesUnverified, goesIncognito, goesRestricted).forEach {
                    dataSource.liveSession(it)
                }
                dataSource.liveSession(wantsCouples, lookingFor = listOf("couple"))
                listOf(viewer, clean, blockedByViewer, blockerOfViewer, hidden, goesUnverified, goesIncognito, goesRestricted, wantsCouples).forEach {
                    world.checkIns.checkIn(it, TonightCheckInRequestDto(venue.toString(), "15"))
                }
                dataSource.exec("INSERT INTO user_blocks (id, blocker_user_id, blocked_user_id) VALUES (?, ?, ?)", UUID.randomUUID(), viewer, blockedByViewer)
                dataSource.exec("INSERT INTO user_blocks (id, blocker_user_id, blocked_user_id) VALUES (?, ?, ?)", UUID.randomUUID(), blockerOfViewer, viewer)
                dataSource.exec("INSERT INTO user_hidden_profiles (id, hider_user_id, hidden_user_id) VALUES (?, ?, ?)", UUID.randomUUID(), viewer, hidden)
                dataSource.exec("UPDATE profiles SET face_photo_verified_at = NULL WHERE user_id = ?", goesUnverified)
                dataSource.exec("UPDATE discovery_settings SET incognito = true WHERE user_id = ?", goesIncognito)
                dataSource.setRiskTier(goesRestricted, "quarantine")
                world.clock.advance(Duration.ofMinutes(36))

                val ids =
                    world.checkIns
                        .roster(viewer, venue.toString())
                        .items
                        .map { it.person.userId }
                assertEquals(listOf(clean.toString()), ids)

                // An unverified viewer gets nothing at all.
                dataSource.exec("UPDATE profiles SET face_photo_verified_at = NULL WHERE user_id = ?", viewer)
                assertTrue(
                    world.checkIns
                        .roster(viewer, venue.toString())
                        .items
                        .isEmpty(),
                )
            }
        }

        "the roster is reciprocal: a session hidden from the map can't read it either" {
            runBlocking {
                val world = CheckInWorld(dataSource)
                val venue = dataSource.insertVenue(VENUE_NAME, VENUE_LAT, VENUE_LON, TonightVenueRules.STATUS_ACTIVE)
                val hiddenFromMap = dataSource.member("Hal")
                val other = dataSource.member("Bea")
                dataSource.liveSession(hiddenFromMap, mapVisible = false)
                dataSource.liveSession(other)
                world.checkIns.checkIn(hiddenFromMap, TonightCheckInRequestDto(venue.toString(), "15"))
                world.checkIns.checkIn(other, TonightCheckInRequestDto(venue.toString(), "15"))
                world.clock.advance(Duration.ofMinutes(36))

                assertTrue(
                    world.checkIns
                        .roster(hiddenFromMap, venue.toString())
                        .items
                        .isEmpty(),
                )
                assertTrue(
                    world.checkIns
                        .roster(other, venue.toString())
                        .items
                        .isEmpty(),
                    "and it is never listed",
                )
            }
        }

        "Hide from people you know: the member the blocker hides from never sees them there" {
            runBlocking {
                val member = hideFromWorld(dataSource, targetEmail = HIDDEN_ADDRESS)
                PynapliTestDatabase.reset()
                val nobody = hideFromWorld(dataSource, targetEmail = "someone.else@example.com")

                assertFalse(member.targetSeesBlocker, "the target must never come across the blocker")
                assertTrue(nobody.targetSeesBlocker, "with nobody bound the roster does list them")
                // What the blocker sees doesn't depend on whether the address belongs to a member.
                assertEquals(nobody.blockerRosterSize, member.blockerRosterSize)
            }
        }

        "a caller who drifts past 3 km gets the empty roster, and the sweep checks them out" {
            runBlocking {
                val world = CheckInWorld(dataSource)
                val venue = dataSource.insertVenue(VENUE_NAME, VENUE_LAT, VENUE_LON, TonightVenueRules.STATUS_ACTIVE)
                val viewer = dataSource.member("Vic")
                val other = dataSource.member("Bea")
                val viewerSession = dataSource.liveSession(viewer)
                dataSource.liveSession(other)
                world.checkIns.checkIn(viewer, TonightCheckInRequestDto(venue.toString(), "15"))
                world.checkIns.checkIn(other, TonightCheckInRequestDto(venue.toString(), "15"))
                world.clock.advance(Duration.ofMinutes(36))
                assertEquals(
                    1,
                    world.checkIns
                        .roster(viewer, venue.toString())
                        .items.size,
                )

                // ~4.4 km east.
                dataSource.moveUser(viewer, VENUE_LON + 0.06, VENUE_LAT)
                assertTrue(
                    world.checkIns
                        .roster(viewer, venue.toString())
                        .items
                        .isEmpty(),
                )
                // The other member no longer sees them either, before any sweep.
                assertTrue(
                    world.checkIns
                        .roster(other, venue.toString())
                        .items
                        .isEmpty(),
                )

                assertEquals(1, world.checkIns.sweep())
                assertEquals(0, dataSource.checkInRows(viewerSession))
                assertEquals(1, dataSource.checkInRows())
                assertFalse(dataSource.verifiedOnly(viewerSession))
            }
        }

        "the feed places a checked-in session by city (even at zone precision), and puts it back after" {
            runBlocking {
                val world = CheckInWorld(dataSource)
                dataSource.insertCity("Paris", "FR", VENUE_LAT, VENUE_LON)
                val venue = dataSource.insertVenue(VENUE_NAME, VENUE_LAT, VENUE_LON, TonightVenueRules.STATUS_ACTIVE)
                val owner = dataSource.member("Olive")
                val viewer = dataSource.member("Wes", lonOffset = 0.004)
                val unverifiedViewer = dataSource.member("Uma", lonOffset = 0.004, verified = false)
                dataSource.liveSession(owner, precision = "zone")

                fun row(feed: TonightFeedResponseDto) = feed.items.single { it.person.userId == owner.toString() }
                val before = row(world.feed.feed(viewer, 50_000, null, 100))
                assertTrue(before.bubbleKey!!.startsWith("z:"), before.bubbleKey)

                world.checkIns.checkIn(owner, TonightCheckInRequestDto(venue.toString(), "30"))
                val during = world.feed.feed(viewer, 50_000, null, 100)
                val placed = row(during)
                assertTrue(placed.bubbleKey!!.startsWith("c:"), placed.bubbleKey)
                assertTrue(placed.person.distanceLabel!!.startsWith("Paris area"), placed.person.distanceLabel)
                val duringJson = world.json.encodeToString(TonightFeedResponseDto.serializer(), during)
                assertFalse(duringJson.contains(VENUE_NAME), duringJson)
                assertFalse(duringJson.contains(venue.toString()), duringJson)
                // Verified-only while checked in: an unverified viewer doesn't see the session at all.
                assertTrue(
                    world.feed
                        .feed(unverifiedViewer, 50_000, null, 100)
                        .items
                        .none { it.person.userId == owner.toString() },
                )

                world.checkIns.checkOut(owner)
                val after = row(world.feed.feed(viewer, 50_000, null, 100))
                assertTrue(after.bubbleKey!!.startsWith("z:"), after.bubbleKey)
                assertTrue(
                    world.feed
                        .feed(unverifiedViewer, 50_000, null, 100)
                        .items
                        .any { it.person.userId == owner.toString() },
                )
            }
        }

        "no feed row, Grid card, profile, swipe card or Activity row carries the venue" {
            runBlocking {
                val world = CheckInWorld(dataSource)
                val graph = world.graph
                val venue = dataSource.insertVenue(VENUE_NAME, VENUE_LAT, VENUE_LON, TonightVenueRules.STATUS_ACTIVE)
                val owner = dataSource.member("Olive")
                val viewer = dataSource.member("Wes", lonOffset = 0.004)
                dataSource.liveSession(owner)
                world.checkIns.checkIn(owner, TonightCheckInRequestDto(venue.toString(), "15"))
                world.clock.advance(Duration.ofMinutes(36))
                graph.activity.sendFlirt(owner, viewer)

                val seen =
                    mapOf(
                        "feed" to world.json.encodeToString(TonightFeedResponseDto.serializer(), world.feed.feed(viewer, 50_000, null, 100)),
                        "grid" to world.json.encodeToString(GridQueryResponseDto.serializer(), graph.grid.queryGrid(viewer, GridQueryRequestDto(radiusMeters = 50_000))),
                        "profile" to world.json.encodeToString(PublicProfileDto.serializer(), graph.profiles.getPublicProfile(viewer, owner)),
                        "swipe" to world.json.encodeToString(SwipeDeckResponseDto.serializer(), graph.swipe.queryDeck(viewer, SwipeDeckRequestDto(radiusMeters = 50_000))),
                        "activity" to world.json.encodeToString(ActivityFeedResponseDto.serializer(), graph.activity.listActivity(viewer)),
                    )
                // Not vacuous: the owner is on the surfaces that always name them to this viewer.
                listOf("feed", "grid", "profile").forEach { surface ->
                    assertTrue(seen.getValue(surface).contains(owner.toString()), "the owner is on $surface")
                }
                seen.forEach { (surface, json) ->
                    assertFalse(json.contains(VENUE_NAME), "$surface carries the venue name: $json")
                    assertFalse(json.contains(venue.toString()), "$surface carries the venue id: $json")
                }
                // The owner's own session does carry it (participants only).
                assertEquals(
                    VENUE_NAME,
                    world.sessions
                        .current(owner)
                        .session
                        ?.checkIn
                        ?.venueName,
                )
            }
        }

        "the crowd is per viewer, bucketed, and never shown below 3 or to unverified viewers" {
            assertNull(TonightVenueCrowdBuckets.of(0))
            assertNull(TonightVenueCrowdBuckets.of(2))
            assertEquals("3+", TonightVenueCrowdBuckets.of(3))
            assertEquals("3+", TonightVenueCrowdBuckets.of(9))
            assertEquals("10+", TonightVenueCrowdBuckets.of(10))
            assertEquals("10+", TonightVenueCrowdBuckets.of(24))
            assertEquals("25+", TonightVenueCrowdBuckets.of(25))
            runBlocking {
                val world = CheckInWorld(dataSource)
                val venue = dataSource.insertVenue(VENUE_NAME, VENUE_LAT, VENUE_LON, TonightVenueRules.STATUS_ACTIVE)
                val quiet = dataSource.insertVenue("Quiet Club", VENUE_LAT, VENUE_LON - 0.002, TonightVenueRules.STATUS_ACTIVE)
                val owners = (1..3).map { dataSource.member("O$it") }
                owners.forEach {
                    dataSource.liveSession(it)
                    world.checkIns.checkIn(it, TonightCheckInRequestDto(venue.toString(), "15"))
                }
                val lone = dataSource.member("Lone")
                dataSource.liveSession(lone)
                world.checkIns.checkIn(lone, TonightCheckInRequestDto(quiet.toString(), "15"))
                val viewer = dataSource.member("Vic", lonOffset = 0.004)
                val blockedViewer = dataSource.member("Bob", lonOffset = 0.004)
                val unverifiedViewer = dataSource.member("Una", lonOffset = 0.004, verified = false)
                dataSource.exec("INSERT INTO user_blocks (id, blocker_user_id, blocked_user_id) VALUES (?, ?, ?)", UUID.randomUUID(), owners.first(), blockedViewer)

                suspend fun crowds(of: UUID): Map<String, String?> =
                    world.venues
                        .nearby(of, TonightVenueNearbyRequestDto())
                        .items
                        .associate { it.venueId to it.crowd }

                // Before anyone's delay has passed: nothing.
                assertNull(crowds(viewer)[venue.toString()])
                world.clock.advance(Duration.ofMinutes(36))
                assertEquals("3+", crowds(viewer)[venue.toString()])
                assertNull(crowds(viewer)[quiet.toString()], "below 3 shows nothing")
                assertNull(crowds(blockedViewer)[venue.toString()], "a viewer blocked by one of them counts one fewer")
                assertNull(crowds(unverifiedViewer)[venue.toString()], "unverified viewers never get a crowd")
                assertTrue(crowds(unverifiedViewer).containsKey(venue.toString()), "the venue itself is still listed")
            }
        }

        "every end path deletes the check-in" {
            runBlocking {
                val world = CheckInWorld(dataSource)
                val venue = dataSource.insertVenue(VENUE_NAME, VENUE_LAT, VENUE_LON, TonightVenueRules.STATUS_ACTIVE)
                var n = 0

                suspend fun checkedIn(): Pair<UUID, UUID> {
                    val owner = dataSource.member("M${n++}")
                    val session = dataSource.liveSession(owner)
                    world.checkIns.checkIn(owner, TonightCheckInRequestDto(venue.toString(), "15"))
                    assertEquals(1, dataSource.checkInRows(session))
                    return owner to session
                }

                checkedIn().let { (owner, session) ->
                    world.checkIns.checkOut(owner)
                    assertEquals(0, dataSource.checkInRows(session), "check-out")
                }
                checkedIn().let { (owner, session) ->
                    world.sessions.end(session, owner)
                    assertEquals(0, dataSource.checkInRows(session), "session end")
                }
                checkedIn().let { (_, session) ->
                    dataSource.exec("UPDATE tonight_sessions SET expires_at = ? WHERE id = ?", Timestamp.from(world.clock.instant().minusSeconds(60)), session)
                    world.sessions.expireStale()
                    assertEquals(0, dataSource.checkInRows(session), "expiry")
                }
                checkedIn().let { (owner, session) ->
                    world.sessions.quickExit(owner)
                    assertEquals(0, dataSource.checkInRows(session), "quick exit")
                }
                checkedIn().let { (_, session) ->
                    world.sessionRepository.systemEndSession(session, world.clock.instant())
                    assertEquals(0, dataSource.checkInRows(session), "partner-offline end")
                }
                checkedIn().let { (owner, session) ->
                    dataSource.connection.use { it.deleteTonightCheckInsOf(owner) }
                    assertEquals(0, dataSource.checkInRows(session), "account deletion")
                }
                checkedIn().let { (_, session) ->
                    // The hard cap: a session that outlives 6 hours still loses its check-in.
                    dataSource.exec("UPDATE tonight_sessions SET expires_at = ? WHERE id = ?", Timestamp.from(world.clock.instant().plus(Duration.ofHours(8))), session)
                    world.clock.advance(Duration.ofHours(6).plusMinutes(1))
                    world.checkIns.sweep()
                    assertEquals(0, dataSource.checkInRows(session), "6-hour cap")
                    world.clock.advance(Duration.ofHours(-6).minusMinutes(1))
                }

                // Unlink: a together session ends, and its check-in with it.
                val owner = dataSource.member("Lin")
                val partner = dataSource.member("Kai")
                dataSource.insertActiveProfileLink(owner, partner)
                val together = dataSource.liveSession(owner, partner = partner)
                world.checkIns.checkIn(owner, TonightCheckInRequestDto(venue.toString(), "15"))
                world.checkIns.approve(partner)
                assertEquals(1, dataSource.checkInRows(together))
                JdbcProfileLinkRepository(dataSource).unlinkCurrent(owner)
                assertEquals(0, dataSource.checkInRows(together), "unlink")

                // The venue closed by an admin: every check-in there goes, and verified-only comes back.
                val (_, atClosing) = checkedIn()
                TonightVenueModerationService(JdbcTonightVenueRepository(dataSource)).close(venue.toString(), "ops-1", "closed for good")
                assertEquals(0, dataSource.checkInRows(atClosing), "venue closed")
                assertFalse(dataSource.verifiedOnly(atClosing))
                assertEquals(0, dataSource.checkInRows())
            }
        }

        "the export lists only the current check-in, and nothing once checked out" {
            runBlocking {
                val world = CheckInWorld(dataSource)
                val venue = dataSource.insertVenue(VENUE_NAME, VENUE_LAT, VENUE_LON, TonightVenueRules.STATUS_ACTIVE)
                val owner = dataSource.member("Olive")
                dataSource.liveSession(owner)
                world.checkIns.checkIn(owner, TonightCheckInRequestDto(venue.toString(), "15"))
                val archiver =
                    JdbcAccountDataExportArchiver(
                        dataSource,
                        contactBlockTokens = ContactBlockTokens.localDevelopment(),
                        metInPersonAccountData = MetInPersonAccountData.localDevelopment(),
                    )

                val during = archiver.buildArchive(owner).bytes.decodeToString()
                assertTrue(during.contains(VENUE_NAME))
                assertTrue(during.contains("deleted when you check out"))

                world.checkIns.checkOut(owner)
                val after = archiver.buildArchive(owner).bytes.decodeToString()
                assertFalse(after.contains(VENUE_NAME), "no venue history after check-out")
                assertFalse(after.contains(venue.toString()))
            }
        }

        "together: pending is invisible, the partner approves or declines, either partner checks out, pushes never name the venue" {
            runBlocking {
                val world = CheckInWorld(dataSource)
                val venue = dataSource.insertVenue(VENUE_NAME, VENUE_LAT, VENUE_LON, TonightVenueRules.STATUS_ACTIVE)
                val owner = dataSource.member("Lin")
                val partner = dataSource.member("Kai")
                val viewer = dataSource.member("Vic")
                dataSource.insertActiveProfileLink(owner, partner)
                world.graph.registerPushDevice(owner)
                world.graph.registerPushDevice(partner)
                val together = dataSource.liveSession(owner, partner = partner)
                dataSource.liveSession(viewer)
                world.checkIns.checkIn(viewer, TonightCheckInRequestDto(venue.toString(), "15"))

                val proposed = world.checkIns.checkIn(owner, TonightCheckInRequestDto(venue.toString(), "15"))
                assertEquals(TonightCheckInRules.STATUS_PENDING_PARTNER, proposed.session?.checkIn?.status)
                assertFalse(proposed.session!!.checkIn!!.needsYourApproval)
                assertTrue(
                    world.sessions
                        .current(partner)
                        .session!!
                        .checkIn!!
                        .needsYourApproval,
                )
                // The proposer can't approve their own proposal.
                world.assertCode("TONIGHT_CHECK_IN_NOT_FOUND") { world.checkIns.approve(owner) }

                world.clock.advance(Duration.ofMinutes(36))
                assertTrue(
                    world.checkIns
                        .roster(viewer, venue.toString())
                        .items
                        .isEmpty(),
                    "pending is invisible",
                )

                world.checkIns.approve(partner)
                assertTrue(
                    world.checkIns
                        .roster(viewer, venue.toString())
                        .items
                        .isEmpty(),
                    "the delay counts again from approval",
                )
                world.clock.advance(Duration.ofMinutes(36))
                assertEquals(
                    listOf(together.toString()),
                    world.checkIns
                        .roster(viewer, venue.toString())
                        .items
                        .map { it.sessionId },
                )
                // The partner (not the session owner) never sees their own session in the roster.
                assertTrue(
                    world.checkIns
                        .roster(partner, venue.toString())
                        .items
                        .none { it.sessionId == together.toString() },
                )

                // Either partner checks out.
                world.checkIns.checkOut(partner)
                assertEquals(0, dataSource.checkInRows(together))

                // A new proposal (past the 30-minute cooldown), declined by the partner.
                world.clearCooldown(owner)
                world.checkIns.checkIn(owner, TonightCheckInRequestDto(venue.toString(), "30"))
                world.checkIns.decline(partner)
                assertEquals(0, dataSource.checkInRows(together))
                world.assertCode("TONIGHT_CHECK_IN_NOT_FOUND") { world.checkIns.decline(partner) }

                // A stale proposal is dropped by the sweep after 15 minutes, neutrally. (A minute later, so
                // its pushes are a new proposal's, not the declined one's.)
                world.clock.advance(Duration.ofMinutes(1))
                world.clearCooldown(owner)
                world.checkIns.checkIn(owner, TonightCheckInRequestDto(venue.toString(), "15"))
                world.clock.advance(Duration.ofMinutes(16))
                world.checkIns.sweep()
                assertEquals(0, dataSource.checkInRows(together))

                val pushes = dataSource.outbox(owner) + dataSource.outbox(partner)
                assertEquals(3, pushes.count { it.startsWith("tonight_check_in_proposed|") }, pushes.toString())
                assertEquals(2, pushes.count { it.startsWith("tonight_check_in_declined|") }, pushes.toString())
                pushes.forEach { push ->
                    assertFalse(push.contains(VENUE_NAME), push)
                    assertFalse(push.contains(venue.toString()), push)
                }
                // Nobody checked in at the venue was pushed anything.
                assertTrue(dataSource.outbox(viewer).isEmpty())
            }
        }

        "the safety toggle is stored on the check-in only" {
            runBlocking {
                val world = CheckInWorld(dataSource)
                val venue = dataSource.insertVenue(VENUE_NAME, VENUE_LAT, VENUE_LON, TonightVenueRules.STATUS_ACTIVE)
                val owner = dataSource.member("Olive")
                dataSource.liveSession(owner)
                world.checkIns.checkIn(owner, TonightCheckInRequestDto(venue.toString(), "15"))
                assertFalse(
                    world.checkIns
                        .update(owner, UpdateTonightCheckInRequestDto(false))
                        .session!!
                        .checkIn!!
                        .shareVenueWithPartner,
                )
                assertTrue(
                    world.checkIns
                        .update(owner, UpdateTonightCheckInRequestDto(true))
                        .session!!
                        .checkIn!!
                        .shareVenueWithPartner,
                )
                world.checkIns.checkOut(owner)
                // Without a check-in the toggle changes nothing.
                assertNull(
                    world.checkIns
                        .update(owner, UpdateTonightCheckInRequestDto(true))
                        .session
                        ?.checkIn,
                )
            }
        }

        "rate limits: a 30-minute cooldown, 6 a day, 60 rosters an hour; check-out is never limited" {
            runBlocking {
                val world = CheckInWorld(dataSource)
                val venue = dataSource.insertVenue(VENUE_NAME, VENUE_LAT, VENUE_LON, TonightVenueRules.STATUS_ACTIVE)
                val owner = dataSource.member("Olive")
                dataSource.liveSession(owner)
                val request = TonightCheckInRequestDto(venue.toString(), "15")

                world.checkIns.checkIn(owner, request)
                world.checkIns.checkOut(owner)
                world.assertCode("RATE_LIMITED") { world.checkIns.checkIn(owner, request) }
                // The refused attempt spent a daily unit too; four more fit after cooldowns.
                repeat(4) {
                    world.clearCooldown(owner)
                    world.checkIns.checkIn(owner, request)
                    world.checkIns.checkOut(owner)
                }
                world.clearCooldown(owner)
                world.assertCode("RATE_LIMITED") { world.checkIns.checkIn(owner, request) }

                // Redis down: leaving still works.
                world.clearCooldown(owner)
                world.rateLimits.counts.clear()
                world.checkIns.checkIn(owner, request)
                world.rateLimits.down = true
                world.checkIns.checkOut(owner)
                world.sessions.quickExit(owner)
                assertEquals(0, dataSource.checkInRows())
                world.rateLimits.down = false

                val reader = dataSource.member("Reed")
                repeat(60) { world.checkIns.roster(reader, venue.toString()) }
                world.assertCode("RATE_LIMITED") { world.checkIns.roster(reader, venue.toString()) }
            }
        }
    })

private const val VENUE_NAME = "Club Nyx Velvet"
private const val VENUE_LAT = 48.8566
private const val VENUE_LON = 2.3522
private const val HIDDEN_ADDRESS = "riley.hidden@example.com"

/** The services a checked-in member touches, wired as ServerDependencies wires them, on a test clock. */
private class CheckInWorld(
    dataSource: DataSource,
) {
    val graph = ContactBlockTestGraph(dataSource)
    val clock = CheckInTestClock(Instant.now())
    val rateLimits = CountingRateLimitRepository()
    val restricted = mutableSetOf<UUID>()
    val json = Json { encodeDefaults = true }
    val sessionRepository = JdbcTonightSessionRepository(dataSource)
    private val feedRepository = JdbcTonightFeedRepository(dataSource)
    private val blocks = JdbcBlockRepository(dataSource)
    private val hides = JdbcHiddenProfileRepository(dataSource)
    val checkIns =
        TonightCheckInService(
            repository = JdbcTonightCheckInRepository(dataSource),
            sessionRepository = sessionRepository,
            feedRepository = feedRepository,
            rowVisibility =
                TonightRowVisibility(
                    presenceService = null,
                    mediaAssetUrlResolver = null,
                    blockRepository = blocks,
                    hiddenProfileRepository = hides,
                    contactBlockVisibility = graph.visibility,
                ),
            rateLimitService = RateLimitService(rateLimits),
            notificationPublisher = graph.notifications,
            riskPolicyService =
                RiskPolicyService(loadRiskState = { id ->
                    if (id in restricted) AccountRiskStateRecord(id, 90, "quarantine", null, null, Instant.now()) else null
                }),
            clock = clock,
            random = java.util.Random(7),
        )
    val sessions =
        TonightSessionService(
            repository = sessionRepository,
            subscriptionService = null,
            clock = clock,
            checkInHooks = checkIns,
        )
    val feed =
        TonightFeedService(
            repository = feedRepository,
            blockRepository = blocks,
            hiddenProfileRepository = hides,
            clock = clock,
            contactBlockVisibility = graph.visibility,
        )
    val venues =
        TonightVenueService(
            repository = JdbcTonightVenueRepository(dataSource),
            placeSearchProvider = DirectoryPlaceSearchProvider(JdbcTravelPlaceRepository(dataSource)),
            reportTokens = TonightVenueReportTokens("test-venue-report-key"),
            rateLimitService = null,
            crowd = checkIns,
        )

    /** The 30-minute cooldown has passed (counters never expire in tests). */
    fun clearCooldown(userId: UUID) {
        rateLimits.counts.remove("pynapli:rate:tonight_check_in_cooldown:$userId")
    }

    suspend fun assertCode(
        code: String,
        block: suspend () -> Unit,
    ) {
        val error = assertFailsWith<TonightSessionException> { block() }
        assertEquals(code, error.code)
    }
}

private class CheckInTestClock(
    private var now: Instant,
) : Clock() {
    fun advance(duration: Duration) {
        now = now.plus(duration)
    }

    override fun instant(): Instant = now

    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock = this
}

private data class HideFromWorld(
    val targetSeesBlocker: Boolean,
    val blockerRosterSize: Int,
)

/**
 * Blocker A adds an address to "Hide from people you know"; X's verified address is [targetEmail]. Both
 * are checked in at the venue. Returns whether X's roster lists A, and how many rows A's roster has.
 */
private suspend fun hideFromWorld(
    dataSource: DataSource,
    targetEmail: String,
): HideFromWorld {
    val world = CheckInWorld(dataSource)
    val venue = dataSource.insertVenue(VENUE_NAME, VENUE_LAT, VENUE_LON, TonightVenueRules.STATUS_ACTIVE)
    val blocker = dataSource.member("Alex")
    val target = dataSource.member("Sam")
    world.graph.verifyAddress(blocker, "alex@example.com")
    world.graph.verifyAddress(target, targetEmail)
    world.graph.contactBlocks.add(blocker, HIDDEN_ADDRESS)
    world.graph.resolver.resolveRecent()
    dataSource.liveSession(blocker)
    dataSource.liveSession(target)
    world.checkIns.checkIn(blocker, TonightCheckInRequestDto(venue.toString(), "15"))
    world.checkIns.checkIn(target, TonightCheckInRequestDto(venue.toString(), "15"))
    world.clock.advance(Duration.ofMinutes(36))
    val targetSees =
        world.checkIns
            .roster(target, venue.toString())
            .items
            .any { it.person.userId == blocker.toString() }
    return HideFromWorld(
        targetSeesBlocker = targetSees,
        blockerRosterSize =
            world.checkIns
                .roster(blocker, venue.toString())
                .items.size,
    )
}

/** A discoverable member at the venue (offset east by [lonOffset] degrees), photo-verified by default. */
private fun DataSource.member(
    name: String,
    lonOffset: Double = 0.001,
    verified: Boolean = true,
): UUID {
    val id = UUID.randomUUID()
    insertDiscoverableUser(id, name, 35, VENUE_LON + lonOffset, VENUE_LAT)
    if (verified) exec("UPDATE profiles SET face_photo_verified_at = now(), verified_at = now() WHERE user_id = ?", id)
    return id
}

/** A live session (or a planned one), solo or together with [partner]; returns its id. */
private fun DataSource.liveSession(
    owner: UUID,
    partner: UUID? = null,
    precision: String = "zone",
    lookingFor: List<String> = emptyList(),
    status: String = "active",
    startsIn: Duration = Duration.ZERO,
    mapVisible: Boolean = true,
): UUID {
    val id = UUID.randomUUID()
    val now = Instant.now()
    val startsAt = now.plus(startsIn)
    connection.use { connection ->
        connection
            .prepareStatement(
                """
                INSERT INTO tonight_sessions (
                    id, created_by_user_id, mode, intent, host_mode, map_visible, status,
                    created_at, started_at, starts_at, expires_at, location_precision, looking_for, verified_only
                )
                VALUES (?, ?, ?, ?, 'public_meet_first', ?, ?, ?, ?, ?, ?, ?, ?, false)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, id)
                statement.setObject(2, owner)
                statement.setString(3, if (partner == null) "solo" else "together")
                statement.setString(4, if (partner == null) "solo" else "together")
                statement.setBoolean(5, mapVisible)
                statement.setString(6, status)
                statement.setTimestamp(7, Timestamp.from(now))
                statement.setTimestamp(8, if (status == "active") Timestamp.from(startsAt) else null)
                statement.setTimestamp(9, Timestamp.from(startsAt))
                statement.setTimestamp(10, Timestamp.from(startsAt.plus(Duration.ofHours(2))))
                statement.setString(11, precision)
                statement.setArray(12, connection.createArrayOf("text", lookingFor.toTypedArray()))
                statement.executeUpdate()
            }
        val participants = listOfNotNull(owner to "owner", partner?.let { it to "partner" })
        participants.forEach { (userId, role) ->
            connection
                .prepareStatement(
                    """
                    INSERT INTO tonight_session_participants (session_id, user_id, role, approval_status, approved_at)
                    VALUES (?, ?, ?, 'approved', now())
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, id)
                    statement.setObject(2, userId)
                    statement.setString(3, role)
                    statement.executeUpdate()
                }
        }
    }
    return id
}

private fun DataSource.setRiskTier(
    userId: UUID,
    tier: String,
) {
    exec("INSERT INTO account_risk_states (user_id, score, tier, last_event_at, updated_at) VALUES (?, 90, ?, now(), now())", userId, tier)
}

private fun DataSource.exec(
    sql: String,
    vararg params: Any?,
) {
    connection.use { connection ->
        connection.prepareStatement(sql).use { statement ->
            params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeUpdate()
        }
    }
}

private fun DataSource.checkInRows(sessionId: UUID? = null): Int =
    connection.use { connection ->
        val sql =
            if (sessionId == null) {
                "SELECT count(*) FROM tonight_venue_check_ins"
            } else {
                "SELECT count(*) FROM tonight_venue_check_ins WHERE session_id = ?"
            }
        connection.prepareStatement(sql).use { statement ->
            sessionId?.let { statement.setObject(1, it) }
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }
    }

private fun DataSource.verifiedOnly(sessionId: UUID): Boolean =
    connection.use { connection ->
        connection.prepareStatement("SELECT verified_only FROM tonight_sessions WHERE id = ?").use { statement ->
            statement.setObject(1, sessionId)
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getBoolean(1)
            }
        }
    }

/** Each outbox row for [recipient] as "kind|title|body|payload". */
private fun DataSource.outbox(recipient: UUID): List<String> =
    connection.use { connection ->
        connection
            .prepareStatement("SELECT kind, title, body, payload::text FROM notification_outbox WHERE recipient_user_id = ? ORDER BY created_at")
            .use { statement ->
                statement.setObject(1, recipient)
                statement.executeQuery().use { rs ->
                    buildList { while (rs.next()) add("${rs.getString(1)}|${rs.getString(2)}|${rs.getString(3)}|${rs.getString(4)}") }
                }
            }
    }
