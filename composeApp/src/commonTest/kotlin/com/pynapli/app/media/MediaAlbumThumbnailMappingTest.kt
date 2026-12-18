package com.pynapli.app.media

import com.pynapli.app.profile.toPrivateAlbumUi
import com.pynapli.shared.network.dto.MediaAlbumItemDto
import com.pynapli.shared.network.dto.MediaAssetDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Media delivery slice 3: album tiles load the server's 480 px copy when there is one, full-size surfaces [MediaAlbumItemUi.mediaUrl]. */
class MediaAlbumThumbnailMappingTest {
    @Test
    fun theOwnersItemCarriesTheThumbnailNextToTheOriginal() {
        val item = dto(contentUrl = "https://media.test/orig", thumbnailUrl = "https://media.test/thumb")

        val ui = item.toUi(MediaAlbumKindUi.Private, mediaUrl = item.mediaAsset.contentUrl, thumbnailUrl = item.mediaAsset.thumbnailUrl)

        assertEquals("https://media.test/orig", ui.mediaUrl)
        assertEquals("https://media.test/thumb", ui.thumbnailUrl)
        assertEquals("https://media.test/thumb", ui.tileUrl, "the grid tile loads the 480 px copy")
    }

    @Test
    fun aViewersPrivateAlbumItemCarriesBothCopies() {
        val item = dto(contentUrl = "https://media.test/view-1080", thumbnailUrl = "https://media.test/thumb")

        val ui = item.toPrivateAlbumUi(mediaUrl = item.mediaAsset.contentUrl, thumbnailUrl = item.mediaAsset.thumbnailUrl)

        assertEquals(MediaAlbumKindUi.Private, ui.albumKind)
        assertEquals("https://media.test/view-1080", ui.mediaUrl)
        assertEquals("https://media.test/thumb", ui.tileUrl)
    }

    @Test
    fun withoutAThumbnailTheTileFallsBackToTheFullSizeUrl() {
        // A profile photo, a copy not made yet, or an older server.
        val item = dto(contentUrl = "https://media.test/orig", thumbnailUrl = null)

        val ui = item.toUi(MediaAlbumKindUi.Profile, mediaUrl = item.mediaAsset.contentUrl, thumbnailUrl = item.mediaAsset.thumbnailUrl)

        assertNull(ui.thumbnailUrl)
        assertEquals("https://media.test/orig", ui.tileUrl)
    }

    private fun dto(
        contentUrl: String?,
        thumbnailUrl: String?,
    ) = MediaAlbumItemDto(
        albumId = "album-1",
        mediaAsset =
            MediaAssetDto(
                mediaAssetId = "asset-1",
                ownerUserId = "owner-1",
                mediaType = "image",
                contentType = "image/jpeg",
                byteSize = 1_000,
                moderationStatus = "approved",
                processingStatus = "ready",
                createdAt = "2026-12-18T00:00:00Z",
                updatedAt = "2026-12-18T00:00:00Z",
                contentUrl = contentUrl,
                thumbnailUrl = thumbnailUrl,
            ),
        sortOrder = 0,
        addedAt = "2026-12-18T00:00:00Z",
    )
}
