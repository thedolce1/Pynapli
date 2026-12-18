package com.pynapli.server.media

import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.verification.insertVerificationUser
import com.pynapli.shared.network.dto.CompleteMediaUploadRequestDto
import com.pynapli.shared.network.dto.CreateMediaUploadRequestDto
import kotlinx.coroutines.runBlocking
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import javax.imageio.ImageIO
import javax.sql.DataSource
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Media delivery slice 3: private album and chat photos get two private renditions. The original is
 * owner-only once they exist; a viewer without a grant gets no URL at all; the backfill is resumable
 * and capped; the purge deletes the copies with the asset; the public sweep never touches them.
 */
class MediaPrivateRenditionsIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val mediaRepository = JdbcMediaRepository(dataSource)
    private lateinit var root: Path
    private lateinit var storage: LocalMediaUploadStorage

    @BeforeTest
    fun setUp() {
        PynapliTestDatabase.reset()
        root = Files.createTempDirectory("private-renditions")
        storage = LocalMediaUploadStorage(root)
    }

    @AfterTest
    fun tearDown() {
        root.toFile().deleteRecursively()
    }

    // --- URLs: who gets which copy. ---

    @Test
    fun theOwnerKeepsTheOriginalAGranteeGetsTheCopiesAndANonGranteeGetsNothing() =
        runBlocking<Unit> {
            val owner = dataSource.insertVerificationUser("Owner")
            val grantee = dataSource.insertVerificationUser("Grantee")
            val stranger = dataSource.insertVerificationUser("Stranger")
            val service = mediaService()
            val asset = service.upload(owner, "private")
            val album = mediaRepository.ensureAlbum(owner, "private", "Private album")
            assertNotNull(mediaRepository.grantAlbumAccess(owner, album.albumId, grantee))

            // Not ready yet: everyone allowed falls back to the original, nobody gets a thumbnail.
            val ownerBefore =
                service
                    .listOwnAlbum(owner, "private")
                    .items
                    .single()
                    .mediaAsset
            val granteeBefore =
                service
                    .listPrivateAlbumForViewer(grantee, "$owner")
                    .items
                    .single()
                    .mediaAsset
            assertEquals("orig://$asset", ownerBefore.contentUrl)
            assertNull(ownerBefore.thumbnailUrl)
            assertEquals("orig://$asset", granteeBefore.contentUrl)
            assertNull(granteeBefore.thumbnailUrl)

            markReady(asset)

            val ownerAfter =
                service
                    .listOwnAlbum(owner, "private")
                    .items
                    .single()
                    .mediaAsset
            assertEquals("orig://$asset", ownerAfter.contentUrl, "the owner keeps the original")
            assertEquals("thumb://$asset", ownerAfter.thumbnailUrl)
            val granteeAfter =
                service
                    .listPrivateAlbumForViewer(grantee, "$owner")
                    .items
                    .single()
                    .mediaAsset
            assertEquals("view://$asset", granteeAfter.contentUrl, "a grantee gets the 1080 copy, never the original")
            assertEquals("thumb://$asset", granteeAfter.thumbnailUrl)

            val refused = assertFailsWith<MediaException> { service.listPrivateAlbumForViewer(stranger, "$owner") }
            assertEquals("MEDIA_ALBUM_NOT_FOUND", refused.code)
        }

    @Test
    fun aProfilePhotoIsServedExactlyAsBefore() =
        runBlocking<Unit> {
            val owner = dataSource.insertVerificationUser("Owner")
            val asset = mediaService().upload(owner, "profile")

            val item =
                mediaService()
                    .listOwnAlbum(owner, "profile")
                    .items
                    .single()
                    .mediaAsset

            assertEquals("orig://$asset", item.contentUrl)
            assertNull(item.thumbnailUrl)
            assertNull(readyAt(asset), "a profile photo never gets private renditions")
        }

    // --- Backfill. ---

    @Test
    fun theBackfillRendersEligibleRowsMarksThemReadyAndResumes() =
        runBlocking<Unit> {
            val owner = dataSource.insertVerificationUser("Owner")
            val first = storedAsset(owner, "private")
            val second = storedAsset(owner, "message")
            val profile = storedAsset(owner, "profile")
            val unverified = storedAsset(owner, "private", verified = false)
            val deleted = storedAsset(owner, "private").also { execute("UPDATE media_assets SET deleted_at = now() WHERE id = ?", it) }
            val held = storedAsset(owner, "private").also { execute("UPDATE media_assets SET moderation_status = 'held' WHERE id = ?", it) }
            val backfill = backfill()

            // One per tick: the second tick resumes from the rows alone.
            assertEquals(PrivateRenditionSummary(ready = 1, failed = 0), backfill.runBatch(1))
            assertEquals(PrivateRenditionSummary(ready = 1, failed = 0), backfill.runBatch(1))
            assertEquals(PrivateRenditionSummary(ready = 0, failed = 0), backfill.runBatch(50), "nothing left")

            for (asset in listOf(first, second)) {
                assertNotNull(readyAt(asset))
                val view = ImageIO.read(ByteArrayInputStream(storage.loadPrivateRendition("$asset", LocalPrivateRendition.VIEW)))
                val thumb = ImageIO.read(ByteArrayInputStream(storage.loadPrivateRendition("$asset", LocalPrivateRendition.THUMB)))
                assertEquals(1_080 to 720, view.width to view.height)
                assertEquals(480 to 320, thumb.width to thumb.height)
            }
            for (asset in listOf(profile, unverified, deleted, held)) {
                assertNull(readyAt(asset))
                assertFailsWith<MediaException> { storage.loadPrivateRendition("$asset", LocalPrivateRendition.VIEW) }
            }
        }

    @Test
    fun aTransientOutageNeverRetiresARowButATerminalFailureDoes() =
        runBlocking<Unit> {
            val owner = dataSource.insertVerificationUser("Owner")
            val flaky = storedAsset(owner, "private")
            // Terminal: a copy that can't be decoded, or one that is gone, goes straight to the cap.
            val corrupt = storedAsset(owner, "message", bytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3))
            val missing = storedAsset(owner, "private", bytes = null)
            val outage = OutageStore(LocalMediaObjectStore(storage))
            val backfill = MediaPrivateRenditionBackfill(JdbcMediaPrivateRenditionRepository(dataSource), outage)

            outage.downFor = flaky
            assertEquals(PrivateRenditionSummary(ready = 0, failed = 3), backfill.runBatch(50))
            assertEquals(0, attemptsOf(flaky), "a storage outage never counts toward the cap")
            assertEquals(MediaPrivateRenditionBackfill.MAX_ATTEMPTS, attemptsOf(corrupt))
            assertEquals(MediaPrivateRenditionBackfill.MAX_ATTEMPTS, attemptsOf(missing))
            // A failed row waits 15 minutes, so it can't take a batch slot again right away, however often it fails.
            outage.downFor = null
            assertEquals(PrivateRenditionSummary(ready = 0, failed = 0), backfill.runBatch(50))

            listOf(flaky, corrupt, missing).forEach { execute("UPDATE media_assets SET private_renditions_attempted_at = now() - interval '16 minutes' WHERE id = ?", it) }
            assertEquals(PrivateRenditionSummary(ready = 1, failed = 0), backfill.runBatch(50), "only the transient row is tried again, and now succeeds")
            assertNotNull(readyAt(flaky))
            assertNull(readyAt(corrupt))
            assertNull(readyAt(missing))
        }

    // --- Deletion. ---

    @Test
    fun thePurgeDeletesBothPrivateRenditionsWithTheOriginal() =
        runBlocking<Unit> {
            val owner = dataSource.insertVerificationUser("Owner")
            val chat = storedAsset(owner, "message")
            val album = storedAsset(owner, "private")
            val profile = storedAsset(owner, "profile")
            val removed = storedAsset(owner, "private")
            backfill().runBatch(50)
            assertNotNull(storage.loadPrivateRendition("$chat", LocalPrivateRendition.VIEW))
            listOf(chat, album, profile).forEach { execute("UPDATE media_assets SET deleted_at = now() - interval '40 days' WHERE id = ?", it) }
            // A moderator's removal (the rejected branch) takes the copies too.
            execute("UPDATE media_assets SET moderation_status = 'removed', updated_at = now() - interval '10 days' WHERE id = ?", removed)

            // The keys the purge asks the deleter for: both copies of the private/chat assets, never for a profile photo.
            val recording = RecordingDeleter(LocalMediaObjectDeleter(storage), failRenditions = true)
            val cutoff = Instant.now()
            val held = JdbcMediaCleanupRepository(dataSource, recording).purgeStaleAssets(cutoff, cutoff, cutoff)
            assertEquals(1, held.softDeletedAssets, "only the profile photo goes while a rendition delete fails")
            assertEquals(0, held.rejectedAssets)
            assertTrue(assetExists(chat) && assetExists(album) && assetExists(removed), "a row stays until every object is gone")
            assertEquals(
                setOf(mediaObjectKey(chat), mediaPrivateThumbnailObjectKey(chat), mediaPrivateViewObjectKey(chat)),
                recording.keysFor(chat),
            )
            assertEquals(setOf(mediaObjectKey(profile)), recording.keysFor(profile))

            val purged = JdbcMediaCleanupRepository(dataSource, LocalMediaObjectDeleter(storage)).purgeStaleAssets(cutoff, cutoff, cutoff)
            assertEquals(2, purged.softDeletedAssets)
            assertEquals(1, purged.rejectedAssets)
            for (asset in listOf(chat, album, removed)) {
                assertFalse(assetExists(asset))
                assertNull(storage.servedSize(asset))
                LocalPrivateRendition.entries.forEach { rendition ->
                    assertFailsWith<MediaException> { storage.loadPrivateRendition("$asset", rendition) }
                }
            }
        }

    @Test
    fun theLocalDeleterRemovesOnlyTheRenditionItIsGiven() =
        runBlocking<Unit> {
            val owner = dataSource.insertVerificationUser("Owner")
            val asset = storedAsset(owner, "private")
            backfill().runBatch(50)

            assertTrue(LocalMediaObjectDeleter(storage).delete("local", "b", mediaPrivateThumbnailObjectKey(asset), asset))

            assertFailsWith<MediaException> { storage.loadPrivateRendition("$asset", LocalPrivateRendition.THUMB) }
            assertNotNull(storage.loadPrivateRendition("$asset", LocalPrivateRendition.VIEW))
            assertNotNull(storage.servedSize(asset), "the original stays")
        }

    // --- The public sweep. ---

    @Test
    fun thePublicThumbnailSweepNeverCreatesKeepsOrDeletesAPrivateRendition() =
        runBlocking<Unit> {
            val owner = dataSource.insertVerificationUser("Owner")
            val asset = storedAsset(owner, "private")
            backfill().runBatch(50)
            val view = storage.loadPrivateRendition("$asset", LocalPrivateRendition.VIEW)
            val thumb = storage.loadPrivateRendition("$asset", LocalPrivateRendition.THUMB)
            val sweep = MediaThumbnailService(repository = JdbcMediaThumbnailRepository(dataSource), store = LocalMediaThumbnailStore(storage))

            // Generate: a private photo is never eligible for the public variants.
            assertEquals(ThumbnailOutcome.SKIPPED, sweep.generate(asset))
            // Retire: a stray public marker on it makes the sweep delete the PUBLIC objects only.
            storage.saveThumbnail(asset, byteArrayOf(1))
            storage.saveCard(asset, byteArrayOf(2))
            execute("UPDATE media_assets SET thumbnail_variant = 'v1-thumb-480' WHERE id = ?", asset)
            val summary = sweep.reconcile(backfillLimit = 50, sweepLimit = 50, sweepAfter = null)
            assertEquals(1, summary.retired)
            assertFailsWith<MediaException> { storage.loadThumbnail("$asset") }

            assertTrue(view.contentEquals(storage.loadPrivateRendition("$asset", LocalPrivateRendition.VIEW)), "the 1080 copy is untouched")
            assertTrue(thumb.contentEquals(storage.loadPrivateRendition("$asset", LocalPrivateRendition.THUMB)), "the 480 copy is untouched")
            assertNotNull(readyAt(asset), "and still ready")
        }

    // --- Helpers. ---

    private fun backfill() = MediaPrivateRenditionBackfill(JdbcMediaPrivateRenditionRepository(dataSource), LocalMediaObjectStore(storage))

    private fun mediaService(): MediaService =
        MediaService(
            repository = mediaRepository,
            uploadSigner = StaticMediaUploadSigner("gcs", "media-test", "http://upload.test"),
            mediaAssetUrlResolver = TaggingResolver,
            moderationScanner = AutoApproveMediaModerationScanner(),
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

    /** A verified (or not), ready, approved image of [kind] whose served copy is [bytes] in local storage. */
    private fun storedAsset(
        owner: UUID,
        kind: String,
        verified: Boolean = true,
        bytes: ByteArray? = jpeg(1_620, 1_080),
    ): UUID {
        val id = UUID.randomUUID()
        dataSource.connection.use { connection ->
            connection
                .prepareStatement(
                    "INSERT INTO media_assets (id, owner_user_id, media_type, storage_provider, storage_bucket, storage_object_key, " +
                        "content_type, byte_size, intended_album_kind, processing_status, moderation_status, content_verified_at) " +
                        "VALUES (?, ?, 'image', 'local', 'b', ?, 'image/jpeg', 1, ?, 'ready', 'approved', " +
                        (if (verified) "now()" else "NULL") + ")",
                ).use { statement ->
                    statement.setObject(1, id)
                    statement.setObject(2, owner)
                    statement.setString(3, mediaObjectKey(id))
                    statement.setString(4, kind)
                    statement.executeUpdate()
                }
        }
        if (bytes != null) storage.saveClean(id, "image/jpeg", bytes)
        return id
    }

    private fun markReady(asset: UUID) = execute("UPDATE media_assets SET private_renditions_ready_at = now() WHERE id = ?", asset)

    private fun readyAt(asset: UUID): java.sql.Timestamp? =
        dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT private_renditions_ready_at FROM media_assets WHERE id = ?").use { statement ->
                statement.setObject(1, asset)
                statement.executeQuery().use { rs -> if (rs.next()) rs.getTimestamp(1) else null }
            }
        }

    private fun attemptsOf(asset: UUID): Int =
        dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT private_renditions_attempts FROM media_assets WHERE id = ?").use { statement ->
                statement.setObject(1, asset)
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }
        }

    private fun assetExists(asset: UUID): Boolean =
        dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT 1 FROM media_assets WHERE id = ?").use { statement ->
                statement.setObject(1, asset)
                statement.executeQuery().use { rs -> rs.next() }
            }
        }

    private fun execute(
        sql: String,
        asset: UUID,
    ) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                statement.setObject(1, asset)
                statement.executeUpdate()
            }
        }
    }

    private fun jpeg(
        width: Int,
        height: Int,
    ): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        graphics.color = Color(90, 60, 200)
        graphics.fillRect(0, 0, width, height)
        graphics.dispose()
        return ByteArrayOutputStream().also { ImageIO.write(image, "jpeg", it) }.toByteArray()
    }

    /** Names each rendition in the URL, so a test can tell which object a viewer was given. */
    private object TaggingResolver : MediaAssetUrlResolver {
        override fun publicContentUrl(mediaAssetId: UUID): String = "orig://$mediaAssetId"

        override fun privateThumbnailContentUrl(mediaAssetId: UUID): String = "thumb://$mediaAssetId"

        override fun privateViewContentUrl(mediaAssetId: UUID): String = "view://$mediaAssetId"
    }

    /** Fails reads of [downFor] like a storage outage (an IOException that is not a missing/too-large object). */
    private class OutageStore(
        private val delegate: MediaObjectStore,
    ) : MediaObjectStore by delegate {
        var downFor: UUID? = null

        override suspend fun read(
            storageBucket: String,
            objectKey: String,
            mediaAssetId: UUID,
            maxBytes: Long,
        ): ByteArray {
            if (mediaAssetId == downFor) throw java.io.IOException("media read returned HTTP 503")
            return delegate.read(storageBucket, objectKey, mediaAssetId, maxBytes)
        }
    }

    /** Records each key asked for; [failRenditions] makes a private rendition delete fail like a storage outage. */
    private class RecordingDeleter(
        private val delegate: MediaObjectDeleter,
        private val failRenditions: Boolean,
    ) : MediaObjectDeleter {
        private val keys = mutableMapOf<UUID, MutableSet<String>>()

        fun keysFor(asset: UUID): Set<String> = keys[asset].orEmpty()

        override suspend fun delete(
            storageProvider: String,
            storageBucket: String,
            storageObjectKey: String,
            mediaAssetId: UUID,
        ): Boolean {
            keys.getOrPut(mediaAssetId) { mutableSetOf() } += storageObjectKey
            if (failRenditions && localPrivateRendition(storageObjectKey, mediaAssetId) != null) return false
            return delegate.delete(storageProvider, storageBucket, storageObjectKey, mediaAssetId)
        }
    }
}
