package com.pynapli.server.swipe

import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.SwipeAction
import kotlinx.coroutines.runBlocking
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Partner minis on Swipe (and so Psync, which deals through the same hydration) carry the partner's
 * own age and gender mark exactly as the Grid tile does: only with a partner this viewer may see.
 */
class SwipePartnerMarksIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
    }

    private data class Couple(
        val viewer: UUID,
        val owner: UUID,
        val partner: UUID,
    )

    private fun couple(): Couple {
        val couple = Couple(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())
        dataSource.insertDiscoverableUser(couple.viewer, "Viewer", 35, -79.38, 43.65)
        dataSource.insertDiscoverableUser(couple.owner, "Owner", 34, -79.381, 43.651)
        dataSource.insertDiscoverableUser(couple.partner, "Partner", 33, -79.382, 43.652)
        dataSource.marksSql("UPDATE profiles SET gender = 'woman' WHERE user_id = ?", couple.partner)
        dataSource.marksSql(
            "INSERT INTO user_profile_links (id, user_id, linked_user_id, status, accepted_at) VALUES (?, ?, ?, 'active', now())",
            UUID.randomUUID(),
            couple.owner,
            couple.partner,
        )
        return couple
    }

    private fun dealt(
        viewer: UUID,
        owner: UUID,
    ): DeckHydration? = dataSource.connection.use { it.hydrateDeckCards(viewerUserId = viewer, userIds = listOf(owner)) }[owner]

    @Test
    fun aDealtCardCarriesThePartnersOwnMarksOnlyUnderThePartnerGate() =
        runBlocking {
            val (viewer, owner, partner) = couple()

            val shown = assertNotNull(dealt(viewer, owner))
            assertEquals(partner, shown.linkedPartnerUserId)
            assertEquals(33, shown.linkedPartnerAge)
            assertEquals("woman", shown.linkedPartnerGender)

            // The owner hides their partner: no mini, so no marks either.
            dataSource.marksSql("UPDATE discovery_settings SET partner_visibility = 'hidden' WHERE user_id = ?", owner)
            val hidden = assertNotNull(dealt(viewer, owner))
            assertNull(hidden.linkedPartnerUserId)
            assertNull(hidden.linkedPartnerAge)
            assertNull(hidden.linkedPartnerGender)

            // Verified only: nothing for an unverified viewer.
            dataSource.marksSql("UPDATE discovery_settings SET partner_visibility = 'verified_only' WHERE user_id = ?", owner)
            assertNull(dealt(viewer, owner)?.linkedPartnerAge)
            dataSource.marksSql("UPDATE profiles SET verified_at = now() WHERE user_id = ?", viewer)
            assertEquals(33, dealt(viewer, owner)?.linkedPartnerAge)

            // An incognito partner is never shown, so never marked.
            dataSource.marksSql("UPDATE discovery_settings SET incognito = true WHERE user_id = ?", partner)
            assertNull(dealt(viewer, owner)?.linkedPartnerGender)
        }

    @Test
    fun theWireCarriesTheMarksInsideTheMiniAndAStrippedPartnerTakesThemWithIt() {
        val card =
            SwipeCardRecord(
                userId = UUID.randomUUID(),
                displayName = "Owner",
                displayAge = 34,
                thumbnailMediaAssetId = null,
                showDistance = false,
                distanceMeters = 0.0,
                linkedPartnerUserId = UUID.randomUUID(),
                linkedPartnerDisplayName = "Partner",
                linkedPartnerAge = 33,
                linkedPartnerGender = "woman",
            )

        val mini = assertNotNull(SwipeDtoMapper(null).cardToDto(card, "t", false, emptySet()).linkedPartner)
        assertEquals(33, mini.age)
        assertEquals("woman", mini.gender)

        // "Hide from people you know": the mini goes, and its marks with it.
        val stripped = card.withoutPartnerIn(setOfNotNull(card.linkedPartnerUserId))
        assertNull(stripped.linkedPartnerAge)
        assertNull(stripped.linkedPartnerGender)
        assertNull(SwipeDtoMapper(null).cardToDto(stripped, "t", false, emptySet()).linkedPartner)
    }

    @Test
    fun aRewoundCardKeepsTheSameMarksAsWhenItWasDealt() =
        runBlocking {
            val (viewer, owner, _) = couple()
            JdbcSwipeRepository(dataSource).recordSwipeAction(UUID.randomUUID(), viewer, owner, SwipeAction.LIKE)

            val rewound = assertNotNull(dataSource.connection.use { it.findLatestRewindableAction(viewer, radiusMeters = 50_000) }).card
            assertEquals(33, rewound.linkedPartnerAge)
            assertEquals("woman", rewound.linkedPartnerGender)

            dataSource.marksSql("UPDATE discovery_settings SET partner_visibility = 'hidden' WHERE user_id = ?", owner)
            val hidden = assertNotNull(dataSource.connection.use { it.findLatestRewindableAction(viewer, radiusMeters = 50_000) }).card
            assertNull(hidden.linkedPartnerAge)
            assertNull(hidden.linkedPartnerGender)
        }
}

private fun DataSource.marksSql(
    statement: String,
    vararg params: Any,
) {
    connection.use { connection ->
        connection.prepareStatement(statement).use { prepared ->
            params.forEachIndexed { index, value -> prepared.setObject(index + 1, value) }
            prepared.executeUpdate()
        }
    }
}
