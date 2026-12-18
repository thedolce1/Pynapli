package com.pynapli.app.messages

import com.pynapli.shared.network.dto.ConversationDto
import com.pynapli.shared.network.dto.ConversationParticipantDto
import com.pynapli.shared.network.dto.MessageDto
import kotlin.test.Test
import kotlin.test.assertEquals

class MessagesInboxFormattingTest {
    @Test
    fun anUncaptionedPhotoPreviewsAsPhoto() {
        assertEquals("Photo", photo(viewOnce = false).previewText(conversation, viewerUserId = "viewer"))
    }

    // MC-6 (M13): a photo with no caption never previews as a blank line, sent or received; and no URL is involved.
    @Test
    fun photoOnlyPreview() {
        val received = photo(viewOnce = false).copy(mediaUrl = "https://media.example/photo-1")
        val sent = photo(viewOnce = false).copy(senderUserId = "viewer")
        assertEquals("Photo", received.previewText(conversation, viewerUserId = "viewer"))
        assertEquals("Photo", sent.previewText(conversation, viewerUserId = "viewer"))
        val blankCaption = photo(viewOnce = false).copy(body = "   ")
        assertEquals("Photo", blankCaption.previewText(conversation, viewerUserId = "viewer"))
    }

    @Test
    fun aViewOncePhotoPreviewsAsViewOncePhoto() {
        assertEquals("View-once photo", photo(viewOnce = true).previewText(conversation, viewerUserId = "viewer"))
    }

    @Test
    fun aCaptionedPhotoAndTextPreviewTheirText() {
        assertEquals("Hi", photo(viewOnce = false).copy(body = "Hi").previewText(conversation, viewerUserId = "viewer"))
        assertEquals("Hello", photo(viewOnce = false).copy(body = "Hello", mediaAssetId = null).previewText(conversation, "viewer"))
    }

    @Test
    fun aDeletedPhotoStillReadsAsDeleted() {
        val deleted = photo(viewOnce = true).copy(deletedAt = "2026-04-24T18:05:00Z")
        assertEquals("Mira deleted a message", deleted.previewText(conversation, viewerUserId = "viewer"))
    }

    private val conversation =
        ConversationDto(
            conversationId = "conversation-1",
            kind = "direct",
            origin = "grid",
            participants = listOf(ConversationParticipantDto("viewer", "You"), ConversationParticipantDto("mira", "Mira")),
            unreadCount = 0,
            updatedAt = "2026-04-24T18:10:00Z",
        )

    private fun photo(viewOnce: Boolean): MessageDto =
        MessageDto(
            messageId = "photo-1",
            conversationId = "conversation-1",
            senderUserId = "mira",
            body = "",
            createdAt = "2026-04-24T18:02:00Z",
            status = "visible",
            deliveryStatus = "sent",
            mediaAssetId = "asset-1",
            viewOnce = viewOnce,
        )
}
