package com.pynapli.server.media

import com.pynapli.server.profile.PublicProfileRecord
import com.pynapli.server.profile.toDto
import com.pynapli.server.swipe.SwipeCardRecord
import com.pynapli.server.swipe.SwipeDtoMapper
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.verification.insertVerificationUser
import com.pynapli.shared.network.dto.CompleteMediaUploadRequestDto
import com.pynapli.shared.network.dto.CreateMediaUploadRequestDto
import kotlinx.coroutines.runBlocking
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.imageio.ImageIO
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * G2-2 ticket 1 (TRUST_AND_SAFETY_SPEC "Photo pre-screening"): a grid thumbnail exists only for an
 * approved, live public profile photo. Held, pending, private and removed media never get one, and a
 * photo that stops being eligible loses its object. S2-5b: the same holds for the card rendition,
 * made by the same job and retired with the thumbnail.
 */
class MediaThumbnailIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val repository = JdbcMediaThumbnailRepository(dataSource)
    private val store = FakeThumbnailStore()
    private val thumbnails = MediaThumbnailService(repository = repository, store = store)

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
        store.objects.clear()
        store.cards.clear()
        store.originals.clear()
        store.reads.clear()
        store.thumbnailWrites.set(0)
        store.beforeWrite = {}
        store.beforeDelete = {}
        store.failWriteCard = false
        store.failDeleteCard = false
        store.failDeleteThumbnail = false
    }

    @Test
    fun anApprovedProfilePhotoGetsAThumbnailThatResolvesAsTheTileImage() =
        runBlocking {
            val owner = dataSource.insertVerificationUser("Owner")
            val asset = mediaService(flagged = false).upload(owner, "profile")

            assertEquals(ThumbnailOutcome.READY, thumbnails.generate(asset))

            assertTrue(store.objects.containsKey(asset))
            assertEquals(setOf(asset), repository.readyAmong(listOf(asset), MediaThumbnails.VARIANT))
            val images = MediaImageResolver(LocalMediaAssetUrlResolver("http://media.test"), repository).forAssets(listOf(asset))
            val tile = assertNotNull(images.tile(asset))
            assertEquals("http://media.test/v1/media/uploads/local/$asset/thumb", tile.url)
            assertEquals("$asset:v1-thumb-480", tile.cacheKey)
            // Full-size surfaces keep the original.
            assertEquals("$asset:orig", assertNotNull(images.original(asset)).cacheKey)
            assertEquals("$asset:v1-thumb-480", images.thumbnailCacheKey(asset))
        }

    @Test
    fun aHeldProfilePhotoNeverGetsAThumbnail() =
        runBlocking {
            val owner = dataSource.insertVerificationUser("Owner")
            val held = mediaService(flagged = true).upload(owner, "profile")

            assertEquals(ThumbnailOutcome.SKIPPED, thumbnails.generate(held))
            thumbnails.reconcile(backfillLimit = 50, sweepLimit = 50, sweepAfter = null)

            assertTrue(store.objects.isEmpty())
            assertTrue(store.cards.isEmpty())
            assertTrue(repository.readyAmong(listOf(held), MediaThumbnails.VARIANT).isEmpty())
            assertNull(variantOf(held))
            // The tile falls back to the original, which the photo projection doesn't serve anyway.
            val images = MediaImageResolver(LocalMediaAssetUrlResolver("http://media.test"), repository).forAssets(listOf(held))
            assertEquals("$held:orig", assertNotNull(images.tile(held)).cacheKey)
        }

    @Test
    fun privateAlbumMediaNeverGetsAThumbnail() =
        runBlocking {
            val owner = dataSource.insertVerificationUser("Owner")
            val privatePhoto = mediaService(flagged = false).upload(owner, "private")
            assertEquals("approved", statusOf(privatePhoto).second, "test setup: private photos are approved on upload")

            assertEquals(ThumbnailOutcome.SKIPPED, thumbnails.generate(privatePhoto))
            thumbnails.reconcile(backfillLimit = 50, sweepLimit = 50, sweepAfter = null)

            assertTrue(store.objects.isEmpty())
            assertTrue(store.cards.isEmpty())
            assertNull(variantOf(privatePhoto))
        }

    @Test
    fun theUploadHookSchedulesOnlyApprovedProfilePhotos() =
        runBlocking {
            val owner = dataSource.insertVerificationUser("Owner")
            val told = mutableListOf<UUID>()
            val clean = mediaService(flagged = false, listener = { told += it }).upload(owner, "profile")
            mediaService(flagged = true, listener = { told += it }).upload(owner, "profile")
            mediaService(flagged = false, listener = { told += it }).upload(owner, "private")

            assertEquals(listOf(clean), told)
        }

    @Test
    fun theBackfillMakesMissingThumbnailsOnceAndIsIdempotent() =
        runBlocking {
            val owner = dataSource.insertVerificationUser("Owner")
            val media = mediaService(flagged = false)
            val first = media.upload(owner, "profile")
            val second = media.upload(owner, "profile")

            val run = thumbnails.reconcile(backfillLimit = 50, sweepLimit = 50, sweepAfter = null)
            val again = thumbnails.reconcile(backfillLimit = 50, sweepLimit = 50, sweepAfter = null)

            assertEquals(2, run.generated)
            assertEquals(0, again.generated)
            assertEquals(setOf(first, second), store.objects.keys)
        }

    @Test
    fun theBackfillIsBoundedPerTick() =
        runBlocking {
            val owner = dataSource.insertVerificationUser("Owner")
            val media = mediaService(flagged = false)
            repeat(3) { media.upload(owner, "profile") }

            val run = thumbnails.reconcile(backfillLimit = 2, sweepLimit = 50, sweepAfter = null)

            assertEquals(2, run.generated)
            assertEquals(2, store.objects.size)
        }

    @Test
    fun aRemovedPhotoLosesItsThumbnailOnTheNextSweepAndIsNeverServedMeanwhile() =
        runBlocking {
            val owner = dataSource.insertVerificationUser("Owner")
            val asset = mediaService(flagged = false).upload(owner, "profile")
            thumbnails.generate(asset)

            setModerationStatus(asset, "removed")
            // Served nowhere from the moment it is removed, before any sweep.
            assertTrue(repository.readyAmong(listOf(asset), MediaThumbnails.VARIANT).isEmpty())

            val sweep = thumbnails.reconcile(backfillLimit = 50, sweepLimit = 50, sweepAfter = null)

            assertEquals(1, sweep.retired)
            assertFalse(store.objects.containsKey(asset))
            assertFalse(store.cards.containsKey(asset), "the card rendition goes with the thumbnail")
            assertNull(variantOf(asset))
            assertFalse(cardReady(asset))
        }

    @Test
    fun aPhotoTakenOutOfTheProfileAlbumOrDeletedLosesItsThumbnail() =
        runBlocking {
            val owner = dataSource.insertVerificationUser("Owner")
            val media = mediaService(flagged = false)
            val takenOut = media.upload(owner, "profile")
            val deleted = media.upload(owner, "profile")
            thumbnails.reconcile(backfillLimit = 50, sweepLimit = 50, sweepAfter = null)
            assertEquals(setOf(takenOut, deleted), store.objects.keys)

            execute("UPDATE media_album_items SET removed_at = now() WHERE media_asset_id = ?", takenOut)
            execute("UPDATE media_assets SET deleted_at = now() WHERE id = ?", deleted)
            thumbnails.reconcile(backfillLimit = 50, sweepLimit = 50, sweepAfter = null)

            assertTrue(store.objects.isEmpty())
            assertTrue(store.cards.isEmpty())
            assertNull(variantOf(takenOut))
            assertNull(variantOf(deleted))
        }

    @Test
    fun aHiddenProfileAlbumRetiresItsThumbnailsAndGetsNoNewOnes() =
        runBlocking {
            val owner = dataSource.insertVerificationUser("Owner")
            val media = mediaService(flagged = false)
            val shown = media.upload(owner, "profile")
            thumbnails.reconcile(backfillLimit = 50, sweepLimit = 50, sweepAfter = null)
            assertTrue(store.objects.containsKey(shown))
            // Approved but not made yet when the album is hidden.
            val later = media.upload(owner, "profile")

            // The owner hides the whole profile album: no photo of it shows, so no thumbnail stands.
            execute("UPDATE media_albums SET visibility_status = 'hidden' WHERE owner_user_id = ? AND kind = 'profile'", owner)
            assertTrue(repository.readyAmong(listOf(shown), MediaThumbnails.VARIANT).isEmpty(), "never served once hidden")
            thumbnails.reconcile(backfillLimit = 50, sweepLimit = 50, sweepAfter = null)

            assertFalse(store.objects.containsKey(shown))
            assertNull(variantOf(shown))
            // And a photo of the hidden album that had none yet gets none (the backfill above skipped it too).
            assertEquals(ThumbnailOutcome.SKIPPED, thumbnails.generate(later))
            assertTrue(store.objects.isEmpty())
        }

    @Test
    fun aRemovalThatLandsWhileTheThumbnailIsBeingWrittenNeverLeavesOneStanding() =
        runBlocking {
            val owner = dataSource.insertVerificationUser("Owner")
            val asset = mediaService(flagged = false).upload(owner, "profile")
            // A moderator removes the photo between the claim and the ready mark.
            store.beforeWrite = { id -> setModerationStatus(id, "removed") }

            assertEquals(ThumbnailOutcome.RETIRED, thumbnails.generate(asset))

            assertFalse(store.objects.containsKey(asset))
            assertFalse(store.cards.containsKey(asset), "no half-written card stands either")
            assertNull(variantOf(asset))
            assertTrue(repository.readyAmong(listOf(asset), MediaThumbnails.VARIANT).isEmpty())
        }

    @Test
    fun anOriginalImageIoCannotReadIsTerminalAndKeepsTheOriginal() =
        runBlocking {
            val owner = dataSource.insertVerificationUser("Owner")
            val asset = mediaService(flagged = false).upload(owner, "profile")
            store.originals[asset] = "RIFF....WEBP".toByteArray()

            assertEquals(ThumbnailOutcome.UNRENDERABLE, thumbnails.generate(asset))
            val later = thumbnails.reconcile(backfillLimit = 50, sweepLimit = 50, sweepAfter = null)

            assertEquals(0, later.generated + later.failed, "a terminal failure is not retried")
            assertTrue(store.objects.isEmpty())
            assertTrue(store.cards.isEmpty())
            assertNull(variantOf(asset))
        }

    @Test
    fun oneGenerationReadsTheOriginalOnceWritesTheThumbnailAndTheCardAndMarksBothReady() =
        runBlocking {
            val owner = dataSource.insertVerificationUser("Owner")
            val asset = mediaService(flagged = false).upload(owner, "profile")

            assertEquals(ThumbnailOutcome.READY, thumbnails.generate(asset))

            assertEquals(1, store.reads[asset], "one read of the original renders both")
            assertTrue(store.objects.containsKey(asset))
            assertTrue(store.cards.containsKey(asset))
            assertTrue(cardReady(asset))
            assertEquals(ReadyRenditions(setOf(asset), setOf(asset)), repository.readyRenditionsAmong(listOf(asset), MediaThumbnails.VARIANT))
            val images = resolver().forAssets(listOf(asset))
            val card = assertNotNull(images.card(asset))
            assertEquals("http://media.test/v1/media/uploads/local/$asset/card", card.url)
            assertEquals("$asset:v1-card-1080", card.cacheKey)
            // The tile and the placeholder key are unchanged.
            assertEquals("$asset:v1-thumb-480", assertNotNull(images.tile(asset)).cacheKey)
            assertEquals("$asset:v1-thumb-480", images.thumbnailCacheKey(asset))
            assertEquals("$asset:orig", assertNotNull(images.original(asset)).cacheKey)
        }

    @Test
    fun theBackfillAddsTheCardToAPhotoThatOnlyHasAThumbnailAndLeavesTheThumbnailAlone() =
        runBlocking {
            val owner = dataSource.insertVerificationUser("Owner")
            val asset = mediaService(flagged = false).upload(owner, "profile")
            thumbnails.generate(asset)
            // As made before S2-5b: a ready thumbnail and no card.
            execute("UPDATE media_assets SET card_ready_at = NULL, card_variant = NULL WHERE id = ?", asset)
            store.cards.clear()
            store.thumbnailWrites.set(0)
            val thumbnailBytes = store.objects.getValue(asset)
            val before = resolver().forAssets(listOf(asset))
            assertEquals("$asset:orig", assertNotNull(before.card(asset)).cacheKey, "no card yet: the original")
            assertEquals("$asset:v1-thumb-480", assertNotNull(before.tile(asset)).cacheKey, "the thumbnail keeps serving")

            val run = thumbnails.reconcile(backfillLimit = 50, sweepLimit = 50, sweepAfter = null)
            val again = thumbnails.reconcile(backfillLimit = 50, sweepLimit = 50, sweepAfter = null)

            assertEquals(1, run.generated)
            assertEquals(0, again.generated)
            assertTrue(store.cards.containsKey(asset))
            assertEquals(0, store.thumbnailWrites.get(), "the cached thumbnail object is not rewritten")
            assertTrue(thumbnailBytes.contentEquals(store.objects.getValue(asset)))
            assertEquals("$asset:v1-card-1080", assertNotNull(resolver().forAssets(listOf(asset)).card(asset)).cacheKey)
        }

    @Test
    fun anUnrenderableCardBackfillIsTerminalButKeepsTheReadyThumbnailRetirable() =
        runBlocking {
            val owner = dataSource.insertVerificationUser("Owner")
            val asset = mediaService(flagged = false).upload(owner, "profile")
            thumbnails.generate(asset)
            execute("UPDATE media_assets SET card_ready_at = NULL, card_variant = NULL WHERE id = ?", asset)
            store.cards.clear()
            store.originals[asset] = "RIFF....WEBP".toByteArray()

            assertEquals(ThumbnailOutcome.UNRENDERABLE, thumbnails.generate(asset))

            assertTrue(store.objects.containsKey(asset), "the thumbnail still stands")
            assertEquals(MediaThumbnails.VARIANT, variantOf(asset), "and the reconciler can still find it")
            assertEquals(ReadyRenditions(setOf(asset), emptySet()), repository.readyRenditionsAmong(listOf(asset), MediaThumbnails.VARIANT))
            val later = thumbnails.reconcile(backfillLimit = 50, sweepLimit = 50, sweepAfter = null)
            assertEquals(0, later.generated + later.failed, "a terminal failure is not retried")

            setModerationStatus(asset, "removed")
            thumbnails.reconcile(backfillLimit = 50, sweepLimit = 50, sweepAfter = null)
            assertTrue(store.objects.isEmpty())
            assertNull(variantOf(asset))
        }

    @Test
    fun aHalfWrittenCardOfAPhotoRemovedMeanwhileIsRetiredByTheSweep() =
        runBlocking {
            // A zero lease: the crashed generator's claim is stale at once, so the sweep may clean up.
            val shortLease = JdbcMediaThumbnailRepository(dataSource, leaseSeconds = 0)
            val service = MediaThumbnailService(repository = shortLease, store = store)
            val owner = dataSource.insertVerificationUser("Owner")
            val asset = mediaService(flagged = false).upload(owner, "profile")
            // A generator claimed and wrote the card, then died before marking anything ready.
            val source = assertNotNull(shortLease.claim(asset, MediaThumbnails.VARIANT))
            store.writeCard(source, byteArrayOf(1, 2, 3))
            setModerationStatus(asset, "removed")

            service.reconcile(backfillLimit = 50, sweepLimit = 50, sweepAfter = null)

            assertTrue(store.cards.isEmpty())
            assertTrue(store.objects.isEmpty())
            assertNull(variantOf(asset))
        }

    @Test
    fun aCardOnlyBackfillThatLosesTheRaceWithARemovalLeavesNeitherObjectStanding() =
        runBlocking {
            val owner = dataSource.insertVerificationUser("Owner")
            val asset = mediaService(flagged = false).upload(owner, "profile")
            thumbnails.generate(asset)
            // As made before S2-5b: a ready thumbnail and no card.
            execute("UPDATE media_assets SET card_ready_at = NULL, card_variant = NULL WHERE id = ?", asset)
            store.cards.clear()
            store.thumbnailWrites.set(0)
            // A moderator removes the photo between the claim and the ready mark of the card backfill.
            store.beforeWrite = { id -> setModerationStatus(id, "removed") }

            assertEquals(ThumbnailOutcome.RETIRED, thumbnails.generate(asset))

            assertEquals(0, store.thumbnailWrites.get(), "the card backfill wrote no thumbnail")
            assertFalse(store.cards.containsKey(asset), "the card it wrote is deleted")
            assertFalse(store.objects.containsKey(asset), "and the thumbnail goes with it")
            assertNull(variantOf(asset))
            assertNull(cardVariantOf(asset))
            assertFalse(thumbnailReady(asset))
            assertFalse(cardReady(asset))
        }

    @Test
    fun aCardAnOlderReplicaDoesNotKnowAboutIsStillRetiredByTheWalk() =
        runBlocking {
            val owner = dataSource.insertVerificationUser("Owner")
            val asset = mediaService(flagged = false).upload(owner, "profile")
            thumbnails.generate(asset)
            setModerationStatus(asset, "removed")
            // A replica from before V148 sweeps first: it deletes the thumbnail and clears its columns.
            olderReplicaRetiresTheThumbnail(asset)
            assertTrue(store.cards.containsKey(asset), "test setup: the card object still stands")
            assertEquals(MediaCardRenditions.VARIANT, cardVariantOf(asset), "and its marker survived")

            val sweep = thumbnails.reconcile(backfillLimit = 50, sweepLimit = 50, sweepAfter = null)

            assertEquals(1, sweep.retired)
            assertFalse(store.cards.containsKey(asset))
            assertNull(cardVariantOf(asset))
            assertFalse(cardReady(asset))
        }

    @Test
    fun aCardLeftReadyByAnOlderReplicasSweepIsNotServedAndIsRemadeOnceThePhotoIsBack() =
        runBlocking {
            val owner = dataSource.insertVerificationUser("Owner")
            val asset = mediaService(flagged = false).upload(owner, "profile")
            thumbnails.generate(asset)
            setModerationStatus(asset, "removed")
            olderReplicaRetiresTheThumbnail(asset)
            // Approved again: eligible, card_ready_at still set, no thumbnail.
            setModerationStatus(asset, "approved")
            assertTrue(cardReady(asset), "test setup: the older replica left card_ready_at")

            assertEquals(ReadyRenditions.NONE, repository.readyRenditionsAmong(listOf(asset), MediaThumbnails.VARIANT))
            assertEquals("$asset:orig", assertNotNull(resolver().forAssets(listOf(asset)).card(asset)).cacheKey)

            val run = thumbnails.reconcile(backfillLimit = 50, sweepLimit = 50, sweepAfter = null)

            assertEquals(1, run.generated, "the backfill picks up a card without a ready thumbnail")
            assertTrue(store.objects.containsKey(asset))
            assertTrue(store.cards.containsKey(asset))
            assertEquals(ReadyRenditions(setOf(asset), setOf(asset)), repository.readyRenditionsAmong(listOf(asset), MediaThumbnails.VARIANT))
        }

    @Test
    fun aPhotoApprovedAgainWhileTheSweepRetiresItKeepsItsMarkersLosesReadinessAndIsRemade() =
        runBlocking {
            val owner = dataSource.insertVerificationUser("Owner")
            val asset = mediaService(flagged = false).upload(owner, "profile")
            thumbnails.generate(asset)
            setModerationStatus(asset, "removed")
            // The walk read the row as ineligible; the photo is approved again before the row is cleared.
            var reapproved = false
            store.beforeDelete = { id ->
                if (!reapproved) {
                    reapproved = true
                    setModerationStatus(id, "approved")
                }
            }

            val sweep = thumbnails.reconcile(backfillLimit = 50, sweepLimit = 50, sweepAfter = null)

            assertEquals(0, sweep.retired, "the row is not forgotten")
            assertTrue(store.objects.isEmpty())
            assertTrue(store.cards.isEmpty())
            assertEquals(MediaThumbnails.VARIANT, variantOf(asset), "a generator may write again: the markers stay")
            assertEquals(MediaCardRenditions.VARIANT, cardVariantOf(asset))
            assertFalse(thumbnailReady(asset), "nothing deleted is served")
            assertFalse(cardReady(asset))
            assertEquals(ReadyRenditions.NONE, repository.readyRenditionsAmong(listOf(asset), MediaThumbnails.VARIANT))

            store.beforeDelete = {}
            val again = thumbnails.reconcile(backfillLimit = 50, sweepLimit = 50, sweepAfter = null)

            assertEquals(1, again.generated, "the backfill makes both again")
            assertTrue(store.objects.containsKey(asset))
            assertTrue(store.cards.containsKey(asset))
            assertEquals(ReadyRenditions(setOf(asset), setOf(asset)), repository.readyRenditionsAmong(listOf(asset), MediaThumbnails.VARIANT))
        }

    @Test
    fun aGeneratorWhoseClaimARetireReleasedCannotMarkReady() =
        runBlocking {
            val owner = dataSource.insertVerificationUser("Owner")
            val asset = mediaService(flagged = false).upload(owner, "profile")
            assertNotNull(repository.claim(asset, MediaThumbnails.VARIANT))
            // A retire that found the photo eligible (it may have deleted what this generator wrote).
            assertFalse(repository.clearVariant(asset))

            assertFalse(repository.markReady(asset, MediaThumbnails.VARIANT))
            assertFalse(thumbnailReady(asset))
            assertEquals(MediaThumbnails.VARIANT, variantOf(asset))
            assertTrue(asset in repository.listMissing(50), "the backfill takes it again")
        }

    @Test
    fun aFailedDeleteOfEitherObjectKeepsBothMarkers() =
        runBlocking {
            val owner = dataSource.insertVerificationUser("Owner")
            val asset = mediaService(flagged = false).upload(owner, "profile")
            thumbnails.generate(asset)
            setModerationStatus(asset, "removed")

            store.failDeleteCard = true
            assertEquals(0, thumbnails.reconcile(backfillLimit = 50, sweepLimit = 50, sweepAfter = null).retired)
            assertTrue(store.cards.containsKey(asset))
            assertEquals(MediaThumbnails.VARIANT, variantOf(asset))
            assertEquals(MediaCardRenditions.VARIANT, cardVariantOf(asset))

            store.failDeleteCard = false
            store.failDeleteThumbnail = true
            store.objects[asset] = byteArrayOf(1)
            assertEquals(0, thumbnails.reconcile(backfillLimit = 50, sweepLimit = 50, sweepAfter = null).retired)
            assertTrue(store.objects.containsKey(asset))
            assertEquals(MediaThumbnails.VARIANT, variantOf(asset))
            assertEquals(MediaCardRenditions.VARIANT, cardVariantOf(asset))

            store.failDeleteThumbnail = false
            assertEquals(1, thumbnails.reconcile(backfillLimit = 50, sweepLimit = 50, sweepAfter = null).retired)
            assertTrue(store.objects.isEmpty())
            assertTrue(store.cards.isEmpty())
            assertNull(variantOf(asset))
            assertNull(cardVariantOf(asset))
        }

    @Test
    fun aCardWriteFailureDuringACardBackfillIsRetriedAndTheThumbnailKeepsServing() =
        runBlocking {
            val owner = dataSource.insertVerificationUser("Owner")
            val asset = mediaService(flagged = false).upload(owner, "profile")
            thumbnails.generate(asset)
            execute("UPDATE media_assets SET card_ready_at = NULL, card_variant = NULL WHERE id = ?", asset)
            store.cards.clear()
            store.failWriteCard = true

            assertEquals(ThumbnailOutcome.RETRY, thumbnails.generate(asset))

            assertEquals(1, attemptsOf(asset))
            assertTrue(store.objects.containsKey(asset))
            assertEquals(ReadyRenditions(setOf(asset), emptySet()), repository.readyRenditionsAmong(listOf(asset), MediaThumbnails.VARIANT))
            assertEquals("$asset:v1-thumb-480", assertNotNull(resolver().forAssets(listOf(asset)).tile(asset)).cacheKey)
            // The write may have committed though it reported failure: the card marker stays.
            assertEquals(MediaCardRenditions.VARIANT, cardVariantOf(asset))
        }

    @Test
    fun aFreshPhotoWhoseCardWriteFailsKeepsBothMarkersUntilTheSweepRetiresIt() =
        runBlocking {
            val owner = dataSource.insertVerificationUser("Owner")
            val asset = mediaService(flagged = false).upload(owner, "profile")
            store.failWriteCard = true

            assertEquals(ThumbnailOutcome.RETRY, thumbnails.generate(asset))

            assertTrue(store.objects.containsKey(asset), "test setup: the thumbnail was written")
            assertEquals(MediaThumbnails.VARIANT, variantOf(asset))
            assertEquals(MediaCardRenditions.VARIANT, cardVariantOf(asset))
            assertFalse(thumbnailReady(asset))
            assertTrue(repository.readyRenditionsAmong(listOf(asset), MediaThumbnails.VARIANT).thumbnails.isEmpty())

            setModerationStatus(asset, "removed")
            thumbnails.reconcile(backfillLimit = 50, sweepLimit = 50, sweepAfter = null)

            assertTrue(store.objects.isEmpty())
            assertNull(variantOf(asset))
            assertNull(cardVariantOf(asset))
        }

    @Test
    fun eligibleRenditionsTellAnIneligiblePhotoFromOneWithNothingReady() =
        runBlocking {
            val owner = dataSource.insertVerificationUser("Owner")
            val media = mediaService(flagged = false)
            val ready = media.upload(owner, "profile")
            val notYet = media.upload(owner, "profile")
            val removed = media.upload(owner, "profile")
            thumbnails.generate(ready)
            setModerationStatus(removed, "removed")

            val status = repository.eligibleRenditionsAmong(listOf(ready, notYet, removed), MediaThumbnails.VARIANT)

            assertEquals(setOf(ready, notYet), status.eligible)
            assertEquals(ReadyRenditions(setOf(ready), setOf(ready)), status.ready)
        }

    @Test
    fun aSwipeCardAndTheProfilePagerServeCardKeysWhenReadyAndOriginalsOtherwise() =
        runBlocking {
            val owner = dataSource.insertVerificationUser("Owner")
            val media = mediaService(flagged = false)
            val ready = media.upload(owner, "profile")
            val notYet = media.upload(owner, "profile")
            thumbnails.generate(ready)
            val urls = LocalMediaAssetUrlResolver("http://media.test")
            val mapper = SwipeDtoMapper(urls, MediaImageResolver(urls, repository))
            val record =
                SwipeCardRecord(
                    userId = owner,
                    displayName = "Owner",
                    displayAge = 34,
                    thumbnailMediaAssetId = ready,
                    thumbnailMediaAssetIds = listOf(ready, notYet),
                    showDistance = false,
                    distanceMeters = 0.0,
                )

            val dto = mapper.cardToDto(record, "t", false, emptySet(), images = mapper.imagesFor(listOf(record)))

            assertEquals(listOf("$ready:v1-card-1080", "$notYet:orig"), dto.photoCacheKeys)
            assertEquals(
                listOf("http://media.test/v1/media/uploads/local/$ready/card", "http://media.test/v1/media/uploads/local/$notYet"),
                dto.photoUrls,
            )
            assertEquals(dto.photoUrls.first(), dto.photoUrl)
            assertEquals("$ready:v1-thumb-480", dto.photoThumbnailCacheKey, "the placeholder is still the Grid thumbnail")

            val profile =
                PublicProfileRecord(
                    userId = owner,
                    displayName = "Owner",
                    profilePhotoMediaAssetId = ready,
                    profilePhotoMediaAssetIds = listOf(ready, notYet),
                    displayAge = 34,
                    gender = null,
                    orientation = null,
                    relationshipContext = null,
                    discoveryStyle = "open",
                    distanceMeters = null,
                    privateAlbumAccessStatus = "none",
                    allowGridMessages = true,
                    allowFlirts = true,
                    allowAlbumRequests = true,
                ).toDto(urls, resolver().forAssets(listOf(ready, notYet)))
            assertEquals("$ready:v1-card-1080", profile.profilePhotoCacheKey)
            assertEquals("http://media.test/v1/media/uploads/local/$ready/card", profile.profilePhotoUrl)
            assertEquals(listOf("$ready:v1-card-1080", "$notYet:orig"), profile.photoCacheKeys)
            assertEquals("$ready:v1-thumb-480", profile.profilePhotoThumbnailCacheKey)

            // Once the photo is removed, nothing serves its card (the projection would drop it too).
            setModerationStatus(ready, "removed")
            assertEquals("$ready:orig", assertNotNull(resolver().forAssets(listOf(ready)).card(ready)).cacheKey)
        }

    private fun cardVariantOf(assetId: UUID): String? = stringColumn("card_variant", assetId)

    private fun thumbnailReady(assetId: UUID): Boolean = stringColumn("thumbnail_ready_at", assetId) != null

    private fun attemptsOf(assetId: UUID): Int = stringColumn("thumbnail_attempts", assetId)!!.toInt()

    private fun stringColumn(
        column: String,
        assetId: UUID,
    ): String? =
        dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT $column::text FROM media_assets WHERE id = ?").use { statement ->
                statement.setObject(1, assetId)
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getString(1)
                }
            }
        }

    /** What a replica from before V148 does when it retires a thumbnail: it knows nothing of the card. */
    private fun olderReplicaRetiresTheThumbnail(assetId: UUID) {
        store.objects.remove(assetId)
        execute("UPDATE media_assets SET thumbnail_variant = NULL, thumbnail_ready_at = NULL, thumbnail_claimed_at = NULL WHERE id = ?", assetId)
    }

    private fun resolver(): MediaImageResolver = MediaImageResolver(LocalMediaAssetUrlResolver("http://media.test"), repository)

    private fun cardReady(assetId: UUID): Boolean =
        dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT card_ready_at IS NOT NULL FROM media_assets WHERE id = ?").use { statement ->
                statement.setObject(1, assetId)
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getBoolean(1)
                }
            }
        }

    private fun mediaService(
        flagged: Boolean,
        listener: ProfilePhotoApprovedListener? = null,
    ): MediaService =
        MediaService(
            repository = JdbcMediaRepository(dataSource),
            uploadSigner = StaticMediaUploadSigner("gcs", "media-test", "http://upload.test"),
            mediaAssetUrlResolver = LocalMediaAssetUrlResolver("http://media.test"),
            moderationScanner =
                CloudVisionMediaModerationScanner(
                    client = {
                        SafeSearchAnnotation(
                            adult = if (flagged) "POSSIBLE" else "VERY_UNLIKELY",
                            racy = "LIKELY",
                            violence = "VERY_UNLIKELY",
                        )
                    },
                ),
            profilePhotoApproved = listener,
        )

    private suspend fun MediaService.upload(
        owner: UUID,
        albumKind: String,
    ): UUID {
        val slot =
            createUploadSlot(
                owner,
                CreateMediaUploadRequestDto(albumKind = albumKind, mediaType = "image", contentType = "image/jpeg", byteSize = 1_000),
            )
        completeUpload(owner, slot.mediaAsset.mediaAssetId, CompleteMediaUploadRequestDto(albumId = slot.album.albumId))
        return UUID.fromString(slot.mediaAsset.mediaAssetId)
    }

    private fun setModerationStatus(
        assetId: UUID,
        status: String,
    ) {
        dataSource.connection.use { connection ->
            connection.prepareStatement("UPDATE media_assets SET moderation_status = ? WHERE id = ?").use { statement ->
                statement.setString(1, status)
                statement.setObject(2, assetId)
                statement.executeUpdate()
            }
        }
    }

    private fun execute(
        sql: String,
        assetId: UUID,
    ) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                statement.setObject(1, assetId)
                statement.executeUpdate()
            }
        }
    }

    private fun variantOf(assetId: UUID): String? =
        dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT thumbnail_variant FROM media_assets WHERE id = ?").use { statement ->
                statement.setObject(1, assetId)
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getString(1)
                }
            }
        }

    private fun statusOf(assetId: UUID): Pair<String, String> =
        dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT processing_status, moderation_status FROM media_assets WHERE id = ?").use { statement ->
                statement.setObject(1, assetId)
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getString(1) to rs.getString(2)
                }
            }
        }

    /** In-memory storage: a real JPEG as every original unless a test sets one. */
    private class FakeThumbnailStore : MediaThumbnailStore {
        val objects = ConcurrentHashMap<UUID, ByteArray>()
        val cards = ConcurrentHashMap<UUID, ByteArray>()
        val originals = ConcurrentHashMap<UUID, ByteArray>()
        val reads = ConcurrentHashMap<UUID, Int>()
        val thumbnailWrites =
            java.util.concurrent.atomic
                .AtomicInteger()
        var beforeWrite: (UUID) -> Unit = {}
        var beforeDelete: (UUID) -> Unit = {}
        var failWriteCard = false
        var failDeleteCard = false
        var failDeleteThumbnail = false

        override fun supports(storageProvider: String): Boolean = true

        override suspend fun readOriginal(source: ThumbnailSource): ByteArray {
            reads.merge(source.mediaAssetId, 1) { a, b -> a + b }
            return originals[source.mediaAssetId] ?: SAMPLE_JPEG
        }

        override suspend fun writeThumbnail(
            source: ThumbnailSource,
            bytes: ByteArray,
        ) {
            beforeWrite(source.mediaAssetId)
            thumbnailWrites.incrementAndGet()
            objects[source.mediaAssetId] = bytes
        }

        override suspend fun writeCard(
            source: ThumbnailSource,
            bytes: ByteArray,
        ) {
            beforeWrite(source.mediaAssetId)
            if (failWriteCard) throw java.io.IOException("card write failed")
            cards[source.mediaAssetId] = bytes
        }

        override suspend fun deleteCard(
            storageProvider: String,
            storageBucket: String,
            mediaAssetId: UUID,
        ): Boolean {
            beforeDelete(mediaAssetId)
            if (failDeleteCard) return false
            cards.remove(mediaAssetId)
            return true
        }

        override suspend fun deleteThumbnail(
            storageProvider: String,
            storageBucket: String,
            mediaAssetId: UUID,
        ): Boolean {
            beforeDelete(mediaAssetId)
            if (failDeleteThumbnail) return false
            objects.remove(mediaAssetId)
            return true
        }

        companion object {
            val SAMPLE_JPEG: ByteArray =
                ByteArrayOutputStream()
                    .also { ImageIO.write(BufferedImage(900, 1200, BufferedImage.TYPE_INT_RGB), "jpeg", it) }
                    .toByteArray()
        }
    }
}
