package com.pynapli.app.grid

import com.pynapli.app.messages.originLabel
import com.pynapli.app.profilelink.ProfileLinksUiState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProfileActionLabelsTest {
    @Test
    fun invitingAStrangerToLinkLivesInTheMoreMenuNotTheMainButtons() {
        val action = ProfileLinksUiState().profileLinkActionFor(targetUserId = "them", viewerUserId = "me")

        assertEquals("Invite to link as partners", action?.label)
        assertTrue(action!!.offeredInMenu)
    }

    @Test
    fun aSendingInviteStaysVisibleAsAStatus() {
        val action =
            ProfileLinksUiState(submittingTargetUserIds = setOf("them"))
                .profileLinkActionFor(targetUserId = "them", viewerUserId = "me")

        assertEquals("Sending invite", action?.label)
        assertFalse(action!!.offeredInMenu)
    }

    @Test
    fun discoveryStyleReadsAsAPhrase() {
        assertEquals("Open to both", discoveryTagLabel("both"))
        assertEquals("Ask in chat", discoveryTagLabel("ask_in_chat"))
    }

    @Test
    fun onlyNotableConversationOriginsGetAChip() {
        assertEquals("Match", "swipe".originLabel())
        assertEquals("Psync match", "psync".originLabel())
        assertNull("grid".originLabel())
    }

    @Test
    fun retiredOrUnknownOriginsGetNoChip() {
        // MC-7 (P1): the retired intro_note origin and any value a newer server sends render as a plain row.
        assertNull("intro_note".originLabel())
        assertNull("event".originLabel())
        assertNull("".originLabel())
    }
}
