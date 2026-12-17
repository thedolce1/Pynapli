package com.pynapli.app

import com.pynapli.app.activity.ActivityBannerSignal
import com.pynapli.app.activity.ActivityTabUi
import com.pynapli.shared.network.dto.ActivityEventDto
import com.pynapli.shared.network.dto.ConversationDto
import com.pynapli.shared.network.dto.ConversationParticipantDto
import com.pynapli.shared.settings.AppSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** AC-6 (plan AC-9, founder Q2): a partner's Tonight proposal banners into Activity's Requests tab. */
class AppNotificationsTest {
    private val standard = AppSettings(notificationDetail = AppSettings.NOTIFICATION_STANDARD)
    private val discreet = AppSettings(notificationDetail = AppSettings.NOTIFICATION_DISCREET)

    private val tonightRow =
        ActivityEventDto(
            eventId = "tonight-1",
            type = "tonight_invite",
            actorUserId = "jo",
            actorDisplayName = "Jo",
            occurredAt = "2026-12-12T20:00:00Z",
        )

    @Test
    fun aTonightInviteRowBannersIntoRequestsNamingThePartner() {
        val banner = ActivityBannerSignal(type = "tonight_invite", item = tonightRow).toActivityNotification(standard)

        assertEquals(PynapliTab.Activity, banner.targetTab)
        assertEquals(ActivityTabUi.Requests, banner.activityTab)
        assertEquals("Jo", banner.title)
        assertEquals("invited you to play tonight", banner.body)
    }

    @Test
    fun aTonightInviteDeltaWithNoRowBannersAnonymouslyIntoRequests() {
        val banner = ActivityBannerSignal(type = "tonight_invite", item = null).toActivityNotification(standard)

        assertEquals(PynapliTab.Activity, banner.targetTab)
        assertEquals(ActivityTabUi.Requests, banner.activityTab)
        assertEquals("New activity", banner.title)
        assertEquals("You have a Playing Tonight invite", banner.body)
    }

    @Test
    fun discreetDetailNamesNobody() {
        val banner = ActivityBannerSignal(type = "tonight_invite", item = tonightRow).toActivityNotification(discreet)

        assertEquals("New activity", banner.title)
        assertEquals("Open Activity", banner.body)
        assertEquals(ActivityTabUi.Requests, banner.activityTab)
    }

    @Test
    fun messageBannerCarriesConversationId() {
        val conversation =
            ConversationDto(
                conversationId = "chat-7",
                kind = "direct",
                origin = "grid",
                participants = listOf(ConversationParticipantDto("viewer", "You"), ConversationParticipantDto("maya", "Maya")),
                unreadCount = 1,
                updatedAt = "2026-12-17T20:00:00Z",
            )

        // MC-5 (M28): the tap opens this chat, whatever the detail setting shows.
        assertEquals("chat-7", conversation.toMessageNotification(viewerUserId = "viewer", settings = standard).conversationId)
        val discreetBanner = conversation.toMessageNotification(viewerUserId = "viewer", settings = discreet)
        assertEquals("chat-7", discreetBanner.conversationId)
        assertEquals(PynapliTab.Messages, discreetBanner.targetTab)
        assertNull(ActivityBannerSignal(type = "tonight_invite", item = tonightRow).toActivityNotification(standard).conversationId)
    }
}
