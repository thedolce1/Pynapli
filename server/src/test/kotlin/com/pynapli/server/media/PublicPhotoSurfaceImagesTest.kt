package com.pynapli.server.media

import com.pynapli.server.messaging.ConversationParticipantRecord
import com.pynapli.server.messaging.ConversationRecord
import com.pynapli.server.messaging.MessagingDtoMapper
import com.pynapli.server.messaging.MessagingFeatureAccess
import com.pynapli.server.profilelink.ProfileLinkRecord
import com.pynapli.server.profilelink.ProfileLinkRepository
import com.pynapli.server.profilelink.ProfileLinkService
import com.pynapli.server.profilelink.ProfileLinksSummaryRecord
import com.pynapli.server.swipe.MatchCelebrationRepository
import com.pynapli.server.swipe.MatchCelebrationService
import com.pynapli.server.swipe.UncelebratedMatchRecord
import com.pynapli.server.tonight.TonightFeedRow
import com.pynapli.server.tonight.TonightRowVisibility
import com.pynapli.server.tonight.TonightViewerExclusions
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Public profile photos on the match moment, Tonight rows, profile links and conversation avatars use
 * the Grid thumbnail when it is ready (so the CDN can cache it) and the original when it is not, from
 * one readiness lookup per response.
 */
class PublicPhotoSurfaceImagesTest {
    private val urls = LocalMediaAssetUrlResolver("http://media.test")
    private val ready = UUID.fromString("00000000-0000-0000-0000-00000000a001")
    private val notReady = UUID.fromString("00000000-0000-0000-0000-00000000a002")
    private val alsoReady = UUID.fromString("00000000-0000-0000-0000-00000000a003")
    private val now = Instant.parse("2026-12-18T20:00:00Z")
    private val thumbnails =
        mockk<MediaThumbnailRepository> {
            coEvery { readyRenditionsAmong(any(), any()) } answers {
                ReadyRenditions(firstArg<Collection<UUID>>().toSet() intersect setOf(ready, alsoReady), emptySet())
            }
        }
    private val images = MediaImageResolver(urls, thumbnails)

    private fun thumb(id: UUID) = "http://media.test/v1/media/uploads/local/$id/thumb"

    private fun original(id: UUID) = "http://media.test/v1/media/uploads/local/$id"

    private fun assertOneLookup() = coVerify(exactly = 1) { thumbnails.readyRenditionsAmong(any(), any()) }

    @Test
    fun matchMomentUsesThumbnails() =
        runBlocking {
            val viewer = UUID.randomUUID()
            val repository =
                mockk<MatchCelebrationRepository> {
                    coEvery { listUncelebrated(viewer, any(), any()) } returns
                        listOf(UncelebratedMatchRecord(UUID.randomUUID(), UUID.randomUUID(), "Sam", notReady, now))
                    coEvery { firstProfilePhoto(viewer) } returns ready
                }
            val service = MatchCelebrationService(repository, urls, clock = Clock.fixed(now, ZoneOffset.UTC), mediaImages = images)

            val response = service.listUncelebrated(viewer)

            assertEquals(thumb(ready), response.viewerPhotoUrl)
            assertEquals(original(notReady), response.items.single().matchedPhotoUrl)
            assertOneLookup()
        }

    @Test
    fun tonightRowsUseThumbnailsAndThePartnerMiniCarriesItsKey() =
        runBlocking {
            val visibility = TonightRowVisibility(null, urls, null, null, null, mediaImages = images)
            val row =
                TonightFeedRow(
                    sessionId = UUID.randomUUID(),
                    mode = "together",
                    intent = "social",
                    hostMode = "none",
                    note = null,
                    photoMediaAssetId = ready,
                    ownerUserId = UUID.randomUUID(),
                    ownerDisplayName = "Alex",
                    ownerShowDistance = false,
                    ownerDistanceMeters = 0.0,
                    ownerThumbnailMediaAssetId = notReady,
                    ownerZoneX = 0,
                    ownerZoneY = 0,
                    partnerUserId = UUID.randomUUID(),
                    partnerDisplayName = "Jo",
                    partnerThumbnailMediaAssetId = alsoReady,
                )
            val rows = listOf(row)

            val item =
                visibility
                    .toItems(rows, TonightViewerExclusions(emptySet(), emptySet()), emptyMap(), withLocation = false, images = visibility.imagesFor(rows))
                    .single()

            assertEquals(thumb(ready), item.photoUrl)
            assertEquals(original(notReady), item.person.thumbnailUrl)
            assertEquals(thumb(alsoReady), item.linkedPartner?.thumbnailUrl)
            assertEquals(MediaThumbnails.thumbnailCacheKey(alsoReady), item.linkedPartner?.thumbnailCacheKey)
            assertOneLookup()
        }

    @Test
    fun profileLinkAvatarsUseThumbnails() =
        runBlocking {
            val viewer = UUID.randomUUID()

            fun link(photo: UUID) = ProfileLinkRecord(UUID.randomUUID(), UUID.randomUUID(), "Kim", photo, "pending", "incoming", now, null, null)
            val repository =
                mockk<ProfileLinkRepository> {
                    coEvery { getSummary(viewer) } returns ProfileLinksSummaryRecord(null, listOf(link(ready)), listOf(link(notReady)))
                }
            val service = ProfileLinkService(repository, urls, mediaImages = images)

            val summary = service.getSummary(viewer)

            assertEquals(thumb(ready), summary.incomingInvites.single().otherPhotoUrl)
            assertEquals(original(notReady), summary.outgoingInvites.single().otherPhotoUrl)
            assertOneLookup()
        }

    @Test
    fun conversationAvatarsUseThumbnailsForAWholePage() =
        runBlocking {
            val viewer = UUID.randomUUID()

            fun conversation(photo: UUID) =
                ConversationRecord(
                    conversationId = UUID.randomUUID(),
                    kind = "direct",
                    origin = "direct",
                    participants =
                        listOf(
                            ConversationParticipantRecord(userId = viewer, displayName = "Me"),
                            ConversationParticipantRecord(userId = UUID.randomUUID(), displayName = "Them", profilePhotoMediaAssetId = photo),
                        ),
                    lastMessage = null,
                    updatedAt = now,
                )
            val mapper = MessagingDtoMapper(MessagingFeatureAccess(null), messageMediaGateway = null, mediaImages = images)

            val page = mapper.toDtos(listOf(conversation(ready), conversation(notReady)), viewer)

            assertEquals(thumb(ready), page[0].participants[1].photoUrl)
            assertEquals(original(notReady), page[1].participants[1].photoUrl)
            assertEquals(null, page[0].participants[0].photoUrl)
            assertOneLookup()
        }
}
