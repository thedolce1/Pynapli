package com.pynapli.server.media

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ThumbnailRendererTest {
    private val renderer = ThumbnailRenderer()

    @Test
    fun aPortraitOriginalShrinksToTheLongestEdgeKeepingItsAspect() {
        val thumbnail = renderer.render(jpeg(width = 1080, height = 1440))

        assertEquals(360, thumbnail.width)
        assertEquals(480, thumbnail.height)
        val decoded = ImageIO.read(ByteArrayInputStream(thumbnail.bytes))
        assertEquals(360, decoded.width)
        assertEquals(480, decoded.height)
    }

    @Test
    fun aSmallOriginalIsNeverUpscaled() {
        val thumbnail = renderer.render(png(width = 200, height = 100))

        assertEquals(200, thumbnail.width)
        assertEquals(100, thumbnail.height)
    }

    @Test
    fun theOutputIsAJpegWithNoExifCarriedOver() {
        val withExif = withExifOrientation(jpeg(width = 800, height = 600), orientation = 1)
        assertTrue(withExif.containsExifSegment(), "test setup: the input carries EXIF")

        val thumbnail = renderer.render(withExif)

        assertEquals(0xFF, thumbnail.bytes[0].toInt() and 0xFF)
        assertEquals(0xD8, thumbnail.bytes[1].toInt() and 0xFF)
        assertFalse(thumbnail.bytes.containsExifSegment(), "EXIF (GPS, camera, time) must be stripped")
    }

    @Test
    fun exifOrientationSixIsAppliedSoTheThumbnailIsUpright() {
        // A phone stores a portrait shot as landscape pixels plus "rotate 90 clockwise".
        val stored = withExifOrientation(jpeg(width = 1440, height = 1080, leftHalf = Color.RED), orientation = 6)

        val thumbnail = renderer.render(stored)

        assertEquals(360, thumbnail.width)
        assertEquals(480, thumbnail.height)
        // The stored image's left half (red) ends up on top after a clockwise turn.
        val decoded = ImageIO.read(ByteArrayInputStream(thumbnail.bytes))
        val top = Color(decoded.getRGB(180, 40))
        val bottom = Color(decoded.getRGB(180, 440))
        assertTrue(top.red > 180 && top.blue < 90, "top should be red, was $top")
        assertTrue(bottom.blue > 180 && bottom.red < 90, "bottom should be blue, was $bottom")
    }

    @Test
    fun theCardRenditionShrinksTheLongestEdgeTo1080AndTheThumbnailTo480FromOneCall() {
        // A 15 MB-class camera original: 3000 x 4000 portrait.
        val renditions = renderer.renderRenditions(jpeg(width = 3_000, height = 4_000))

        assertEquals(810, renditions.card.width)
        assertEquals(1_080, renditions.card.height)
        val decodedCard = ImageIO.read(ByteArrayInputStream(renditions.card.bytes))
        assertEquals(810, decodedCard.width)
        assertEquals(1_080, decodedCard.height)
        val thumbnail = assertNotNull(renditions.thumbnail)
        assertEquals(360, thumbnail.width)
        assertEquals(480, thumbnail.height)
    }

    @Test
    fun theCleanCopyAndBothPrivateRenditionsComeFromOneCallUprightAndWithoutExif() {
        // Slice 3: a 3000x2250 landscape stored with "rotate 90 clockwise" -> 2250x3000 portrait.
        val stored = withExifOrientation(jpeg(width = 3_000, height = 2_250, leftHalf = Color.RED), orientation = 6)
        assertTrue(stored.containsExifSegment(), "test setup: the input carries EXIF")

        val rendered = renderer.renderCleanWithPrivate(stored)

        assertEquals(1_536, rendered.clean.width)
        assertEquals(2_048, rendered.clean.height)
        val renditions = assertNotNull(rendered.renditions)
        assertEquals(810, renditions.view.width)
        assertEquals(1_080, renditions.view.height)
        assertEquals(360, renditions.thumbnail.width)
        assertEquals(480, renditions.thumbnail.height)
        listOf(rendered.clean, renditions.view, renditions.thumbnail).forEach { image ->
            assertFalse(image.bytes.containsExifSegment(), "EXIF (GPS, camera, time) must be stripped")
            val decoded = ImageIO.read(ByteArrayInputStream(image.bytes))
            assertEquals(image.width, decoded.width)
            // Upright: the stored left half (red) is on top.
            val top = Color(decoded.getRGB(decoded.width / 2, decoded.height / 12))
            assertTrue(top.red > 180 && top.blue < 90, "top should be red, was $top")
        }
    }

    @Test
    fun thePrivateRenditionsOfASmallCopyAreNeverUpscaled() {
        val renditions = renderer.renderPrivate(jpeg(width = 640, height = 400))

        assertEquals(640, renditions.view.width)
        assertEquals(400, renditions.view.height)
        assertEquals(480, renditions.thumbnail.width)
        assertEquals(300, renditions.thumbnail.height)
    }

    @Test
    fun aLandscapeOriginalIsCappedOnItsLongSide() {
        val card = renderer.renderRenditions(jpeg(width = 2_160, height = 1_440)).card

        assertEquals(1_080, card.width)
        assertEquals(720, card.height)
    }

    @Test
    fun aSmallOriginalIsNeverUpscaledForTheCardButReEncodedAtItsOwnSize() {
        val original = jpeg(width = 640, height = 800)

        val card = renderer.renderRenditions(original).card

        assertEquals(640, card.width)
        assertEquals(800, card.height)
        val decoded = ImageIO.read(ByteArrayInputStream(card.bytes))
        assertEquals(640, decoded.width)
        assertEquals(800, decoded.height)
    }

    @Test
    fun theCardIsAJpegWithNoExifCarriedOver() {
        val withExif = withExifOrientation(jpeg(width = 1_600, height = 1_200), orientation = 1)
        assertTrue(withExif.containsExifSegment(), "test setup: the input carries EXIF")

        val renditions = renderer.renderRenditions(withExif)

        assertEquals(0xFF, renditions.card.bytes[0].toInt() and 0xFF)
        assertEquals(0xD8, renditions.card.bytes[1].toInt() and 0xFF)
        assertFalse(renditions.card.bytes.containsExifSegment(), "EXIF (GPS, camera, time) must be stripped from the card")
        assertFalse(assertNotNull(renditions.thumbnail).bytes.containsExifSegment(), "and from the thumbnail")
    }

    @Test
    fun exifOrientationSixIsAppliedToTheCardSoItIsUpright() {
        val stored = withExifOrientation(jpeg(width = 1_440, height = 1_080, leftHalf = Color.RED), orientation = 6)

        val card = renderer.renderRenditions(stored).card

        // 1440 x 1080 stored: capped to 1080 x 810, then turned upright.
        assertEquals(810, card.width)
        assertEquals(1_080, card.height)
        val decoded = ImageIO.read(ByteArrayInputStream(card.bytes))
        val top = Color(decoded.getRGB(405, 100))
        val bottom = Color(decoded.getRGB(405, 980))
        assertTrue(top.red > 180 && top.blue < 90, "top should be red, was $top")
        assertTrue(bottom.blue > 180 && bottom.red < 90, "bottom should be blue, was $bottom")
    }

    @Test
    fun aCardBackfillSkipsTheThumbnail() {
        val renditions = renderer.renderRenditions(jpeg(width = 1_080, height = 1_440), includeThumbnail = false)

        assertNull(renditions.thumbnail)
        assertEquals(1_080, maxOf(renditions.card.width, renditions.card.height))
    }

    @Test
    fun theCardRecipeIsV1Card1080AtQuality82() {
        assertEquals("v1-card-1080", MediaCardRenditions.VARIANT)
        assertEquals(1_080, MediaCardRenditions.MAX_EDGE_PX)
        assertEquals(0.82f, MediaCardRenditions.JPEG_QUALITY)
        val id = java.util.UUID.randomUUID()
        assertEquals("$id:v1-card-1080", MediaCardRenditions.cardCacheKey(id))
        assertEquals("media/$id/v1-card-1080.jpg", mediaCardObjectKey(id))
        // The thumbnail's key and object stay exactly as clients cached them.
        assertEquals("media/$id/v1-thumb-480.jpg", mediaThumbnailObjectKey(id))
    }

    @Test
    fun unreadableBytesAreRefusedForRenditionsToo() {
        val error = assertFailsWith<ThumbnailRenderException> { renderer.renderRenditions("not an image".toByteArray()) }

        assertEquals("UNSUPPORTED_FORMAT", error.reason)
    }

    @Test
    fun orientationReadsAsUprightWhenThereIsNoExif() {
        assertEquals(1, ExifOrientation.read(jpeg(width = 10, height = 10)))
        assertEquals(1, ExifOrientation.read(png(width = 10, height = 10)))
        assertEquals(1, ExifOrientation.read(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x00)))
    }

    @Test
    fun tooManyPixelsIsRefusedBeforeDecoding() {
        val small = ThumbnailRenderer(maxSourcePixels = 1_000)

        val error = assertFailsWith<ThumbnailRenderException> { small.render(jpeg(width = 100, height = 100)) }

        assertEquals("TOO_MANY_PIXELS", error.reason)
    }

    @Test
    fun bytesNoReaderUnderstandsAreRefused() {
        val error = assertFailsWith<ThumbnailRenderException> { renderer.render("not an image".toByteArray()) }

        assertEquals("UNSUPPORTED_FORMAT", error.reason)
    }

    @Test
    fun onlyJpegAndPngAreReadEvenWhenTheJdkHasAReaderForTheFormat() {
        // The JDK reads all three; the renderer must not.
        listOf("gif", "bmp", "tiff").forEach { format ->
            val bytes = encoded(format, width = 40, height = 30)
            assertTrue(bytes.isNotEmpty(), "test setup: the JDK can write $format")

            val error = assertFailsWith<ThumbnailRenderException>(format) { renderer.render(bytes) }

            assertEquals("UNSUPPORTED_FORMAT", error.reason, format)
        }
    }

    @Test
    fun theDefaultPixelCapIsTwentyFourMegapixels() {
        assertEquals(24_000_000L, ThumbnailRenderer.DEFAULT_MAX_SOURCE_PIXELS)
    }

    @Test
    fun anOversizedHeaderIsRefusedBeforeAnyPixelIsDecoded() {
        // A PNG header claiming 6000 x 5000 (30 MP) with no pixel data at all: if the renderer tried to
        // decode it would fail with DECODE_FAILED, so TOO_MANY_PIXELS proves the header-only check.
        val error = assertFailsWith<ThumbnailRenderException> { renderer.render(pngHeaderOnly(width = 6_000, height = 5_000)) }

        assertEquals("TOO_MANY_PIXELS", error.reason)
    }

    @Test
    fun justUnderTheCapIsNotRefusedForSize() {
        // 4800 x 5000 = 24 MP exactly: allowed past the size check (it then fails to decode: no pixels).
        val error = assertFailsWith<ThumbnailRenderException> { renderer.render(pngHeaderOnly(width = 4_800, height = 5_000)) }

        assertTrue(error.reason.startsWith("DECODE_FAILED"), error.reason)
    }

    private fun encoded(
        format: String,
        width: Int,
        height: Int,
    ): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        return ByteArrayOutputStream().also { ImageIO.write(image, format, it) }.toByteArray()
    }

    /** PNG signature + IHDR (8-bit RGB) + IEND, no IDAT: a valid header and no pixels. */
    private fun pngHeaderOnly(
        width: Int,
        height: Int,
    ): ByteArray {
        fun chunk(
            type: String,
            data: ByteArray,
        ): ByteArray {
            val typeBytes = type.toByteArray(Charsets.US_ASCII)
            val crc =
                java.util.zip
                    .CRC32()
                    .apply { update(typeBytes + data) }
                    .value
            return java.nio.ByteBuffer
                .allocate(12 + data.size)
                .putInt(data.size)
                .put(typeBytes)
                .put(data)
                .putInt(crc.toInt())
                .array()
        }
        val ihdr =
            java.nio.ByteBuffer
                .allocate(13)
                .putInt(width)
                .putInt(height)
                .put(8.toByte()) // bit depth
                .put(2.toByte()) // colour type RGB
                .put(0.toByte()) // compression
                .put(0.toByte()) // filter
                .put(0.toByte()) // interlace
                .array()
        val signature = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        return signature + chunk("IHDR", ihdr) + chunk("IEND", ByteArray(0))
    }

    private fun jpeg(
        width: Int,
        height: Int,
        leftHalf: Color = Color.BLUE,
    ): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        graphics.color = Color.BLUE
        graphics.fillRect(0, 0, width, height)
        graphics.color = leftHalf
        graphics.fillRect(0, 0, width / 2, height)
        graphics.dispose()
        return ByteArrayOutputStream().also { ImageIO.write(image, "jpeg", it) }.toByteArray()
    }

    private fun png(
        width: Int,
        height: Int,
    ): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }

    /** Splices a minimal big-endian EXIF APP1 (IFD0 with one Orientation entry) right after SOI. */
    private fun withExifOrientation(
        jpeg: ByteArray,
        orientation: Int,
    ): ByteArray {
        val tiff =
            byteArrayOf(
                'M'.code.toByte(),
                'M'.code.toByte(),
                0,
                42, // big-endian TIFF header
                0,
                0,
                0,
                8, // IFD0 at offset 8
                0,
                1, // one entry
                0x01,
                0x12, // tag 0x0112 Orientation
                0,
                3, // type SHORT
                0,
                0,
                0,
                1, // count 1
                0,
                orientation.toByte(),
                0,
                0, // value
                0,
                0,
                0,
                0, // no next IFD
            )
        val payload = "Exif".toByteArray() + byteArrayOf(0, 0) + tiff
        val length = payload.size + 2
        val segment = byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (length shr 8).toByte(), length.toByte()) + payload
        return jpeg.copyOfRange(0, 2) + segment + jpeg.copyOfRange(2, jpeg.size)
    }

    private fun ByteArray.containsExifSegment(): Boolean {
        val marker = "Exif".toByteArray()
        return (0..size - marker.size).any { start -> marker.indices.all { this[start + it] == marker[it] } }
    }
}
