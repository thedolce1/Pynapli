package com.pynapli.server.media

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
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
            val repository = FakeContentCheckRepository(stagedRow())
            storage.saveUpload(assetId.toString(), "image/jpeg", ByteArray(5_000) { 1 }, staged = true)
            val countingStore = CountingStore(LocalMediaObjectStore(storage))
            val verifier = StoredMediaContentVerifier(repository, countingStore, LocalMediaObjectDeleter(storage), maxImageBytes = 1_000)

            val error = assertFailsWith<MediaException> { verifier.verify(owner, assetId) }

            assertEquals("MEDIA_FILE_TOO_LARGE", error.code)
            assertEquals(0, countingStore.bytesReturned, "nothing was loaded")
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
    fun theLocalThumbnailStoreChecksTheSizeBeforeLoading() =
        runBlocking {
            storage.saveUpload(assetId.toString(), "image/jpeg", ByteArray(5_000) { 1 })
            val store = LocalMediaThumbnailStore(storage, maxOriginalBytes = 1_000)
            assertFailsWith<MediaObjectTooLargeException> {
                store.readOriginal(ThumbnailSource(assetId, "local", "b", mediaObjectKey(assetId), byteSize = 10))
            }
        }

    private fun verifier(repository: FakeContentCheckRepository) =
        StoredMediaContentVerifier(repository, LocalMediaObjectStore(storage), LocalMediaObjectDeleter(storage))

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
        private val row: MediaContentCheckRow,
    ) : MediaContentCheckRepository {
        var recordedType: String? = null
        var recordedSize: Long? = null
        var rejected = false
        var stagedKeyCleared = false

        override suspend fun findContentCheck(
            ownerUserId: UUID,
            mediaAssetId: UUID,
        ) = row.takeIf { it.mediaAssetId == mediaAssetId && it.ownerUserId == ownerUserId }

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
    }

    private class CountingStore(
        private val delegate: MediaObjectStore,
    ) : MediaObjectStore by delegate {
        var bytesReturned = 0

        override suspend fun read(
            storageBucket: String,
            objectKey: String,
            mediaAssetId: UUID,
            maxBytes: Long,
        ): ByteArray = delegate.read(storageBucket, objectKey, mediaAssetId, maxBytes).also { bytesReturned += it.size }
    }

    private fun plainJpeg(): ByteArray {
        val image = BufferedImage(64, 48, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        graphics.color = Color(200, 60, 90)
        graphics.fillRect(0, 0, 64, 48)
        graphics.dispose()
        val out = ByteArrayOutputStream()
        ImageIO.write(image, "jpeg", out)
        return out.toByteArray()
    }

    /** A real JPEG with an APP1 EXIF block holding a GPS IFD (latitude 51°30'26" N). */
    private fun jpegWithGpsExif(): ByteArray {
        val tiff = ByteBuffer.allocate(80)
        tiff.put('M'.code.toByte()).put('M'.code.toByte()).putShort(42).putInt(8)
        // IFD0: one entry, GPSInfo (0x8825) -> GPS IFD at offset 26.
        tiff.putShort(1)
        tiff.putShort(0x8825.toShort()).putShort(4).putInt(1).putInt(26)
        tiff.putInt(0)
        // GPS IFD: GPSLatitudeRef "N", GPSLatitude 3 rationals at offset 56.
        tiff.putShort(2)
        tiff.putShort(1).putShort(2).putInt(2).put('N'.code.toByte()).put(0.toByte()).put(0.toByte()).put(0.toByte())
        tiff.putShort(2).putShort(5).putInt(3).putInt(56)
        tiff.putInt(0)
        tiff.putInt(51).putInt(1).putInt(30).putInt(1).putInt(2600).putInt(100)
        val tiffBytes = tiff.array().copyOf(tiff.position())
        val exif = "Exif".toByteArray() + byteArrayOf(0, 0) + tiffBytes
        val length = exif.size + 2
        val app1 = byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (length shr 8).toByte(), (length and 0xFF).toByte()) + exif
        val jpeg = plainJpeg()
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
