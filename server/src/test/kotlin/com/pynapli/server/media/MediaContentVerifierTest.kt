package com.pynapli.server.media

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.http.HttpClient
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** SEC-3 findings 26/28/29/30: server-side byte check, metadata-free re-encode, size before load. */
class MediaContentVerifierTest {
    private lateinit var root: Path
    private lateinit var storage: LocalMediaUploadStorage
    private val owner = UUID.fromString("00000000-0000-0000-0000-00000000a001")
    private val assetId = UUID.fromString("20000000-0000-0000-0000-00000000a001")

    @BeforeTest
    fun setUp() {
        root = Files.createTempDirectory("sec3-media")
        storage = LocalMediaUploadStorage(root)
    }

    @AfterTest
    fun tearDown() {
        root.toFile().deleteRecursively()
    }

    @Test
    fun reEncodeStripsExifAndGpsAndServesOnlyTheCleanCopy() =
        runBlocking {
            val withGps = jpegWithGpsExif()
            assertTrue(withGps.containsAscii("Exif"), "fixture must carry an EXIF block")
            val repository = FakeContentCheckRepository(stagedRow())
            storage.saveUpload(assetId.toString(), "image/jpeg", withGps, staged = true, createOnly = true)

            val outcome = verifier(repository).verify(owner, assetId)

            assertEquals(MediaContentOutcome.CLEAN_IMAGE, outcome)
            val served = storage.loadUpload(assetId.toString())
            assertEquals("image/jpeg", served.contentType)
            assertFalse(served.bytes.containsAscii("Exif"), "the clean copy must carry no EXIF")
            assertFalse(served.bytes.hasMarker(0xE1), "no APP1 (EXIF/XMP) segment")
            assertFalse(served.bytes.hasMarker(0xE2), "no APP2 (ICC) segment")
            assertNotNull(ImageIO.read(ByteArrayInputStream(served.bytes)), "still a decodable JPEG")
            // The row now describes the clean copy, and the staged original is gone.
            assertEquals("image/jpeg", repository.recordedType)
            assertEquals(served.bytes.size.toLong(), repository.recordedSize)
            assertNull(storage.stagedSize(assetId))
            assertTrue(repository.stagedKeyCleared)
        }

    @Test
    fun privateAlbumAndChatImagesGetBothPrivateRenditionsFromTheCleanDecode() =
        runBlocking {
            listOf("private", "message").forEachIndexed { index, kind ->
                val id = UUID.fromString("20000000-0000-0000-0000-00000000b00$index")
                val repository = FakeContentCheckRepository(stagedRow(id).copy(intendedAlbumKind = kind))
                storage.saveUpload(id.toString(), "image/jpeg", jpegWithGpsExif(plainJpeg(1_600, 1_200)), staged = true)
                val store = RecordingStore(LocalMediaObjectStore(storage))

                val outcome = StoredMediaContentVerifier(repository, store, LocalMediaObjectDeleter(storage)).verify(owner, id)

                assertEquals(MediaContentOutcome.CLEAN_IMAGE, outcome, kind)
                assertEquals(listOf(mediaPrivateThumbnailObjectKey(id), mediaPrivateViewObjectKey(id)), store.derivedKeys, kind)
                assertEquals(setOf(id), repository.privateRenditionsReady, kind)
                val thumb = ImageIO.read(ByteArrayInputStream(storage.loadPrivateRendition(id.toString(), LocalPrivateRendition.THUMB)))
                val view = ImageIO.read(ByteArrayInputStream(storage.loadPrivateRendition(id.toString(), LocalPrivateRendition.VIEW)))
                assertEquals(480 to 360, thumb.width to thumb.height, kind)
                assertEquals(1_080 to 810, view.width to view.height, kind)
                store.derivedBytes.forEach { bytes ->
                    assertFalse(bytes.containsAscii("Exif"), "no EXIF/GPS in a private rendition ($kind)")
                    assertFalse(bytes.hasMarker(0xE1), "no APP1 segment ($kind)")
                }
                // The clean copy itself is unchanged by the renditions (at most 2048 px, here its own size).
                assertEquals(1_600, ImageIO.read(ByteArrayInputStream(storage.loadUpload(id.toString()).bytes)).width)
            }
        }

    @Test
    fun aProfileImageGetsNoPrivateRenditions() =
        runBlocking {
            val repository = FakeContentCheckRepository(stagedRow().copy(intendedAlbumKind = "profile"))
            storage.saveUpload(assetId.toString(), "image/jpeg", plainJpeg(1_600, 1_200), staged = true)
            val store = RecordingStore(LocalMediaObjectStore(storage))

            assertEquals(MediaContentOutcome.CLEAN_IMAGE, StoredMediaContentVerifier(repository, store, LocalMediaObjectDeleter(storage)).verify(owner, assetId))

            assertTrue(store.derivedKeys.isEmpty())
            assertTrue(repository.privateRenditionsReady.isEmpty())
        }

    @Test
    fun aFailedRenditionWriteNeverFailsTheUploadAndLeavesTheCopiesUnready() =
        runBlocking {
            val repository = FakeContentCheckRepository(stagedRow().copy(intendedAlbumKind = "private"))
            storage.saveUpload(assetId.toString(), "image/jpeg", plainJpeg(), staged = true)
            val store = RecordingStore(LocalMediaObjectStore(storage), failDerived = true)

            val outcome = StoredMediaContentVerifier(repository, store, LocalMediaObjectDeleter(storage)).verify(owner, assetId)

            assertEquals(MediaContentOutcome.CLEAN_IMAGE, outcome)
            assertFalse(repository.rejected)
            assertEquals("image/jpeg", repository.recordedType, "the clean copy is recorded")
            assertNotNull(storage.servedSize(assetId))
            assertTrue(repository.privateRenditionsReady.isEmpty(), "left for the backfill")
            assertTrue(repository.claimed.isNotEmpty(), "the claim is not released as for a failed check")
        }

    @Test
    fun aPolyglotsAppendedPayloadNeverReachesTheServedCopy() =
        runBlocking {
            val payload = "<html><script>alert(document.cookie)</script></html>"
            val polyglot = plainJpeg() + payload.toByteArray()
            storage.saveUpload(assetId.toString(), "image/jpeg", polyglot, staged = true)

            verifier(FakeContentCheckRepository(stagedRow())).verify(owner, assetId)

            assertFalse(storage.loadUpload(assetId.toString()).bytes.containsAscii("<script>"))
        }

    @Test
    fun aNonImageIsRefusedRemovedAndItsStagedBytesDeleted() =
        runBlocking {
            val repository = FakeContentCheckRepository(stagedRow())
            storage.saveUpload(assetId.toString(), "image/jpeg", "<html><body>phish</body></html>".toByteArray(), staged = true)

            val error = assertFailsWith<MediaException> { verifier(repository).verify(owner, assetId) }

            assertEquals("INVALID_MEDIA_CONTENT", error.code)
            assertTrue(repository.rejected)
            assertNull(storage.stagedSize(assetId))
            assertNull(storage.servedSize(assetId), "nothing is ever written to the served key")
        }

    @Test
    fun aJpegSignatureThatDoesNotDecodeIsRefused() =
        runBlocking {
            val repository = FakeContentCheckRepository(stagedRow())
            val fake = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()) + "not really a jpeg".toByteArray()
            storage.saveUpload(assetId.toString(), "image/jpeg", fake, staged = true)

            val error = assertFailsWith<MediaException> { verifier(repository).verify(owner, assetId) }

            assertEquals("INVALID_MEDIA_CONTENT", error.code)
            assertTrue(repository.rejected)
        }

    @Test
    fun webpAndGifAreRefused() =
        runBlocking {
            val webp = "RIFF".toByteArray() + byteArrayOf(0, 0, 0, 0) + "WEBPVP8 ".toByteArray()
            storage.saveUpload(assetId.toString(), "image/png", webp, staged = true)
            val webpError = assertFailsWith<MediaException> { verifier(FakeContentCheckRepository(stagedRow())).verify(owner, assetId) }
            assertEquals("UNSUPPORTED_MEDIA_FORMAT", webpError.code)

            val gifAsset = UUID.fromString("20000000-0000-0000-0000-00000000a002")
            storage.saveUpload(gifAsset.toString(), "image/png", "GIF89a....".toByteArray(), staged = true)
            val gifError =
                assertFailsWith<MediaException> {
                    verifier(FakeContentCheckRepository(stagedRow(gifAsset))).verify(owner, gifAsset)
                }
            assertEquals("INVALID_MEDIA_CONTENT", gifError.code)
        }

    @Test
    fun anOversizedUploadIsRefusedFromItsSizeBeforeItIsLoaded() =
        runBlocking {
            // Every byte read of the local store goes through openRead: a store that loaded the file
            // before checking its size would open it.
            var opens = 0
            val counted =
                LocalMediaUploadStorage(
                    root,
                    openRead = { path ->
                        opens++
                        Files.newInputStream(path)
                    },
                )
            val repository = FakeContentCheckRepository(stagedRow())
            counted.saveUpload(assetId.toString(), "image/jpeg", ByteArray(5_000) { 1 }, staged = true)
            val verifier = StoredMediaContentVerifier(repository, LocalMediaObjectStore(counted), LocalMediaObjectDeleter(counted), maxImageBytes = 1_000)

            val error = assertFailsWith<MediaException> { verifier.verify(owner, assetId) }

            assertEquals("MEDIA_FILE_TOO_LARGE", error.code)
            assertEquals(0, opens, "the file was never opened, let alone loaded")
        }

    @Test
    fun theBoundedReadNeverAsksForMoreThanTheCapPlusOneByte() {
        // A stream that fails the test if anything reads past maxBytes + 1 (a readAllBytes would).
        val maxBytes = 1_000L
        val stream =
            object : java.io.InputStream() {
                var served = 0L

                override fun read(): Int {
                    check(served < maxBytes + 1) { "read past the cap" }
                    served++
                    return 1
                }

                override fun read(
                    buffer: ByteArray,
                    offset: Int,
                    length: Int,
                ): Int {
                    if (length == 0) return 0
                    val allowed = (maxBytes + 1 - served).toInt()
                    check(allowed > 0) { "read past the cap" }
                    val count = minOf(length, allowed)
                    buffer.fill(1, offset, offset + count)
                    served += count
                    return count
                }
            }

        assertFailsWith<MediaObjectTooLargeException> { readBounded(stream, maxBytes) }
        assertEquals(maxBytes + 1, stream.served)
    }

    @Test
    fun aSecondConcurrentCheckNeitherReadsNorWrites(): Unit =
        runBlocking {
            storage.saveUpload(assetId.toString(), "image/jpeg", plainJpeg(), staged = true)
            val repository = FakeContentCheckRepository(stagedRow())
            repository.claimAvailable = false // another check holds the row

            val error = assertFailsWith<MediaException> { verifier(repository).verify(owner, assetId) }

            assertEquals("MEDIA_PROCESSING_UNAVAILABLE", error.code)
            assertNull(storage.servedSize(assetId), "the clean copy is written by the claim holder only")
            assertNull(repository.recordedType)
            assertNotNull(storage.stagedSize(assetId), "the staged upload is left for the claim holder")
        }

    @Test
    fun aCheckThatLostTheClaimToAFinishedOneReportsItClean() =
        runBlocking {
            val repository = FakeContentCheckRepository(stagedRow())
            repository.claimAvailable = false
            // The other check finished between our first read and our claim.
            repository.rowAfterClaimRefused = stagedRow().copy(verifiedAt = Instant.now(), uploadObjectKey = null)

            assertEquals(MediaContentOutcome.CLEAN_IMAGE, verifier(repository).verify(owner, assetId))
            assertNull(repository.recordedType)
        }

    @Test
    fun theCleanCopyWriteIsCreateOnlyAndAnExistingCopyIsRecordedNotReplaced(): Unit =
        runBlocking {
            // An earlier check of this same staged upload wrote the clean copy and crashed before recording.
            storage.saveUpload(assetId.toString(), "image/jpeg", plainJpeg(), staged = true)
            val earlier = plainJpeg()
            storage.saveClean(assetId, "image/jpeg", earlier)
            val repository = FakeContentCheckRepository(stagedRow())

            assertEquals(MediaContentOutcome.CLEAN_IMAGE, verifier(repository).verify(owner, assetId))

            assertTrue(storage.loadUpload(assetId.toString()).bytes.contentEquals(earlier), "an existing clean copy is never overwritten")
            assertEquals("image/jpeg", repository.recordedType)
            assertNull(storage.stagedSize(assetId))
            assertFailsWith<MediaObjectAlreadyExistsException> {
                LocalMediaObjectStore(storage).write("b", mediaObjectKey(assetId), assetId, byteArrayOf(1), "image/jpeg")
            }
        }

    @Test
    fun aRetryableFailureReleasesTheClaim() =
        runBlocking {
            val repository = FakeContentCheckRepository(stagedRow())

            assertFailsWith<MediaException> { verifier(repository).verify(owner, assetId) } // not uploaded yet

            assertFalse(assetId in repository.claimed, "the client can upload and complete again at once")
            storage.saveUpload(assetId.toString(), "image/jpeg", plainJpeg(), staged = true)
            assertEquals(MediaContentOutcome.CLEAN_IMAGE, verifier(repository).verify(owner, assetId))
        }

    @Test
    fun thePermitIsTakenBeforeTheStagedUploadIsRead() =
        runBlocking {
            val second = UUID.fromString("20000000-0000-0000-0000-00000000a004")
            storage.saveUpload(assetId.toString(), "image/jpeg", plainJpeg(), staged = true)
            storage.saveUpload(second.toString(), "image/jpeg", plainJpeg(), staged = true)
            val gate = CompletableDeferred<Unit>()
            val store = GatedStore(LocalMediaObjectStore(storage), gate)
            val verifier = StoredMediaContentVerifier(FakeContentCheckRepository(stagedRow(), stagedRow(second)), store, LocalMediaObjectDeleter(storage), concurrency = 1)

            val first = launch { verifier.verify(owner, assetId) }
            val other = launch { verifier.verify(owner, second) }
            repeat(20) { yield() }
            assertEquals(1, store.readsStarted, "with one permit only one staged original may be in memory")

            gate.complete(Unit)
            first.join()
            other.join()
            assertEquals(2, store.readsStarted)
        }

    @Test
    fun aVerifiedRowIsNotProcessedAgainAndALegacyRowIsLeftAlone() =
        runBlocking {
            val verified = FakeContentCheckRepository(stagedRow().copy(verifiedAt = Instant.now(), uploadObjectKey = null))
            assertEquals(MediaContentOutcome.CLEAN_IMAGE, verifier(verified).verify(owner, assetId))
            assertNull(verified.recordedType)

            val legacy = FakeContentCheckRepository(stagedRow().copy(checkRequired = false, uploadObjectKey = null))
            assertEquals(MediaContentOutcome.LEGACY_UNCHECKED, verifier(legacy).verify(owner, assetId))
        }

    @Test
    fun aMissingUploadIsNotARejection() =
        runBlocking {
            val repository = FakeContentCheckRepository(stagedRow())
            val error = assertFailsWith<MediaException> { verifier(repository).verify(owner, assetId) }
            assertEquals("MEDIA_UPLOAD_NOT_FOUND", error.code)
            assertFalse(repository.rejected)
        }

    @Test
    fun aVideoNeedsAContainerSignatureAndIsHeld() =
        runBlocking {
            val mp4 = byteArrayOf(0, 0, 0, 0x18) + "ftypmp42".toByteArray() + ByteArray(64)
            storage.saveUpload(assetId.toString(), "video/mp4", mp4)
            val video = stagedRow().copy(mediaType = "video", contentType = "video/mp4", checkRequired = false, uploadObjectKey = null)
            assertEquals(MediaContentOutcome.VIDEO_HELD, verifier(FakeContentCheckRepository(video)).verify(owner, assetId))

            val htmlVideoId = UUID.fromString("20000000-0000-0000-0000-00000000a003")
            storage.saveUpload(htmlVideoId.toString(), "video/mp4", "<html>not a video</html>".toByteArray())
            val repository = FakeContentCheckRepository(video.copy(mediaAssetId = htmlVideoId))
            val error = assertFailsWith<MediaException> { verifier(repository).verify(owner, htmlVideoId) }
            assertEquals("INVALID_MEDIA_CONTENT", error.code)
            assertTrue(repository.rejected)
        }

    @Test
    fun theHttpReaderRefusesAnOversizedBodyFromItsLengthAndCapsAChunkedOne() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/declared") { exchange ->
            runCatching {
                exchange.sendResponseHeaders(200, 50_000_000)
                val chunk = ByteArray(64 * 1024)
                repeat(800) { exchange.responseBody.write(chunk) }
            }
            exchange.close()
        }
        server.createContext("/chunked") { exchange ->
            runCatching {
                exchange.sendResponseHeaders(200, 0)
                val chunk = ByteArray(64 * 1024)
                repeat(800) { exchange.responseBody.write(chunk) }
            }
            exchange.close()
        }
        server.start()
        try {
            val client = HttpClient.newHttpClient()
            val base = "http://127.0.0.1:${server.address.port}"
            assertFailsWith<MediaObjectTooLargeException> { client.getBounded("$base/declared", Duration.ofSeconds(10), maxBytes = 1_024) }
            assertFailsWith<MediaObjectTooLargeException> { client.getBounded("$base/chunked", Duration.ofSeconds(10), maxBytes = 1_024) }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun theLocalThumbnailStoreChecksTheSizeBeforeLoading(): Unit =
        runBlocking {
            var opens = 0
            val counted =
                LocalMediaUploadStorage(
                    root,
                    openRead = { path ->
                        opens++
                        Files.newInputStream(path)
                    },
                )
            counted.saveUpload(assetId.toString(), "image/jpeg", ByteArray(5_000) { 1 })
            val store = LocalMediaThumbnailStore(counted, maxOriginalBytes = 1_000)
            assertFailsWith<MediaObjectTooLargeException> {
                store.readOriginal(ThumbnailSource(assetId, "local", "b", mediaObjectKey(assetId), byteSize = 10))
            }
            assertEquals(0, opens, "the original was never opened, let alone loaded")
        }

    private fun verifier(repository: FakeContentCheckRepository) = StoredMediaContentVerifier(repository, LocalMediaObjectStore(storage), LocalMediaObjectDeleter(storage))

    private fun stagedRow(id: UUID = assetId) =
        MediaContentCheckRow(
            mediaAssetId = id,
            ownerUserId = owner,
            mediaType = "image",
            storageProvider = "local",
            storageBucket = "b",
            storageObjectKey = mediaObjectKey(id),
            uploadObjectKey = mediaUploadObjectKey(id),
            contentType = "image/jpeg",
            byteSize = 1,
            pixelWidth = null,
            pixelHeight = null,
            checkRequired = true,
            verifiedAt = null,
            processingStatus = "pending_upload",
            moderationStatus = "pending",
            deletedAt = null,
        )

    private class FakeContentCheckRepository(
        vararg rows: MediaContentCheckRow,
    ) : MediaContentCheckRepository {
        private val rows = rows.toList()
        var recordedType: String? = null
        var recordedSize: Long? = null
        var rejected = false
        var stagedKeyCleared = false
        val privateRenditionsReady = mutableSetOf<UUID>()

        /** False: another check holds every row's claim. */
        var claimAvailable = true
        var rowAfterClaimRefused: MediaContentCheckRow? = null
        private var claimRefused = false
        val claimed = mutableSetOf<UUID>()

        override suspend fun findContentCheck(
            ownerUserId: UUID,
            mediaAssetId: UUID,
        ): MediaContentCheckRow? {
            val row = (if (claimRefused) rowAfterClaimRefused else null) ?: rows.firstOrNull { it.mediaAssetId == mediaAssetId }
            return row?.takeIf { it.ownerUserId == ownerUserId }
        }

        override suspend fun claimContentCheck(
            ownerUserId: UUID,
            mediaAssetId: UUID,
        ): Boolean {
            if (!claimAvailable || mediaAssetId in claimed) {
                claimRefused = true
                return false
            }
            claimed += mediaAssetId
            return true
        }

        override suspend fun releaseContentCheck(mediaAssetId: UUID): Boolean = claimed.remove(mediaAssetId)

        override suspend fun recordContentVerified(
            ownerUserId: UUID,
            mediaAssetId: UUID,
            contentType: String,
            byteSize: Long,
            pixelWidth: Int?,
            pixelHeight: Int?,
        ): Boolean {
            recordedType = contentType
            recordedSize = byteSize
            return true
        }

        override suspend fun markContentRejected(
            ownerUserId: UUID,
            mediaAssetId: UUID,
        ): Boolean {
            rejected = true
            return true
        }

        override suspend fun clearUploadObjectKey(mediaAssetId: UUID): Boolean {
            stagedKeyCleared = true
            return true
        }

        override suspend fun markPrivateRenditionsReady(mediaAssetId: UUID): Boolean {
            privateRenditionsReady += mediaAssetId
            return true
        }
    }

    /** Counts reads that started and holds each one until [gate] opens. */
    private class GatedStore(
        private val delegate: MediaObjectStore,
        private val gate: CompletableDeferred<Unit>,
    ) : MediaObjectStore by delegate {
        var readsStarted = 0

        override suspend fun read(
            storageBucket: String,
            objectKey: String,
            mediaAssetId: UUID,
            maxBytes: Long,
        ): ByteArray {
            readsStarted++
            gate.await()
            return delegate.read(storageBucket, objectKey, mediaAssetId, maxBytes)
        }
    }

    /** Captures the private rendition writes; [failDerived] makes each one fail like a storage outage. */
    private class RecordingStore(
        private val delegate: MediaObjectStore,
        private val failDerived: Boolean = false,
    ) : MediaObjectStore by delegate {
        val derivedKeys = mutableListOf<String>()
        val derivedBytes = mutableListOf<ByteArray>()

        override suspend fun writeDerived(
            storageBucket: String,
            objectKey: String,
            mediaAssetId: UUID,
            bytes: ByteArray,
        ) {
            if (failDerived) throw java.io.IOException("rendition write returned HTTP 503")
            derivedKeys += objectKey
            derivedBytes += bytes
            delegate.writeDerived(storageBucket, objectKey, mediaAssetId, bytes)
        }
    }

    private fun plainJpeg(
        width: Int = 64,
        height: Int = 48,
    ): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        graphics.color = Color(200, 60, 90)
        graphics.fillRect(0, 0, width, height)
        graphics.dispose()
        val out = ByteArrayOutputStream()
        ImageIO.write(image, "jpeg", out)
        return out.toByteArray()
    }

    /** A real JPEG with an APP1 EXIF block holding a GPS IFD (latitude 51°30'26" N). */
    private fun jpegWithGpsExif(jpeg: ByteArray = plainJpeg()): ByteArray {
        val tiff = ByteBuffer.allocate(80)
        tiff
            .put('M'.code.toByte())
            .put('M'.code.toByte())
            .putShort(42)
            .putInt(8)
        // IFD0: one entry, GPSInfo (0x8825) -> GPS IFD at offset 26.
        tiff.putShort(1)
        tiff
            .putShort(0x8825.toShort())
            .putShort(4)
            .putInt(1)
            .putInt(26)
        tiff.putInt(0)
        // GPS IFD: GPSLatitudeRef "N", GPSLatitude 3 rationals at offset 56.
        tiff.putShort(2)
        tiff
            .putShort(1)
            .putShort(2)
            .putInt(2)
            .put('N'.code.toByte())
            .put(0.toByte())
            .put(0.toByte())
            .put(0.toByte())
        tiff
            .putShort(2)
            .putShort(5)
            .putInt(3)
            .putInt(56)
        tiff.putInt(0)
        tiff
            .putInt(51)
            .putInt(1)
            .putInt(30)
            .putInt(1)
            .putInt(2600)
            .putInt(100)
        val tiffBytes = tiff.array().copyOf(tiff.position())
        val exif = "Exif".toByteArray() + byteArrayOf(0, 0) + tiffBytes
        val length = exif.size + 2
        val app1 = byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (length shr 8).toByte(), (length and 0xFF).toByte()) + exif
        // Right after SOI (FFD8).
        return jpeg.copyOfRange(0, 2) + app1 + jpeg.copyOfRange(2, jpeg.size)
    }

    private fun ByteArray.containsAscii(text: String): Boolean = String(this, Charsets.ISO_8859_1).contains(text)

    private fun ByteArray.hasMarker(marker: Int): Boolean {
        // Walk the header segments until SOS.
        var offset = 2
        while (offset + 4 <= size) {
            if (this[offset].toInt() and 0xFF != 0xFF) return false
            val code = this[offset + 1].toInt() and 0xFF
            if (code == marker) return true
            if (code == 0xDA) return false
            val length = ((this[offset + 2].toInt() and 0xFF) shl 8) or (this[offset + 3].toInt() and 0xFF)
            offset += 2 + length
        }
        return false
    }
}
