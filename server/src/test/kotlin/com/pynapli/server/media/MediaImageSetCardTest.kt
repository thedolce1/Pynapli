package com.pynapli.server.media

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * S2-5b: full-size public profile-photo surfaces get the card rendition when it is ready, else the
 * original, and the key always names the bytes of the URL next to it.
 */
class MediaImageSetCardTest {
    private val urls = LocalMediaAssetUrlResolver("http://media.test")
    private val photo = UUID.randomUUID()

    @Test
    fun aReadyCardIsServedWithItsVariantKey() {
        val images = MediaImageSet(urls, readyThumbnails = setOf(photo), readyCards = setOf(photo))

        val card = assertNotNull(images.card(photo))

        assertEquals("http://media.test/v1/media/uploads/local/$photo/card", card.url)
        assertEquals("$photo:v1-card-1080", card.cacheKey)
    }

    @Test
    fun withoutAReadyCardTheOriginalIsServedWithTheOriginalKey() {
        // A thumbnail alone (made before S2-5b) does not make a card.
        val images = MediaImageSet(urls, readyThumbnails = setOf(photo))

        val card = assertNotNull(images.card(photo))

        assertEquals("http://media.test/v1/media/uploads/local/$photo", card.url)
        assertEquals("$photo:orig", card.cacheKey)
        assertEquals(images.original(photo), card)
    }

    @Test
    fun aResolverWithoutACardRouteFallsBackToTheOriginal() {
        val noCardRoute =
            object : MediaAssetUrlResolver {
                override fun publicContentUrl(mediaAssetId: UUID): String = "https://cdn.test/media/$mediaAssetId"
            }
        val images = MediaImageSet(noCardRoute, readyThumbnails = setOf(photo), readyCards = setOf(photo))

        val card = assertNotNull(images.card(photo))

        assertEquals("https://cdn.test/media/$photo", card.url)
        assertEquals("$photo:orig", card.cacheKey)
    }

    @Test
    fun noPhotoAndNoResolverMeanNoImage() {
        assertNull(MediaImageSet(urls, emptySet()).card(null))
        assertNull(MediaImageSet.originalsOnly(null).card(photo))
    }

    @Test
    fun theOriginalsOnlySetNeverServesACard() {
        assertEquals("$photo:orig", assertNotNull(MediaImageSet.originalsOnly(urls).card(photo)).cacheKey)
    }
}
