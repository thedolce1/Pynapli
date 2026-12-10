package com.pynapli.server.psync

import com.pynapli.server.contactblocks.ContactBlockVisibility
import com.pynapli.server.db.withConnection
import com.pynapli.server.swipe.listUnmatchedUserIds
import java.util.UUID
import javax.sql.DataSource

/**
 * P-4 L4 (S2-7 on Psync): which of [userIds] a viewer may follow live on the Swipe presence surface
 * because they are on the viewer's own live Psync deck. P-1 stopped Psync writing solo `swipe_deck_cards`
 * rows, so the Swipe watch scope (RecentlyDealtLookup) no longer saw Psync cards; this is added to it
 * (ServerDependencies), and kept out of RecentlyDealtLookup's `recentlyDealtAmong` (its `wasRecentlyDealt`,
 * the Viewed Me rule, does read Psync cards since AC-3, so opening a Psync card is not a visit).
 *
 * The bound is what the viewer's deck read shows them now (PsyncDeckCoordinator.buildDeckResponse):
 *
 * - a card of a session the viewer takes part in, still live (active or paused), dealt in the last 24
 *   hours (the Swipe bound);
 * - minus a card no longer valid for the couple (psyncInvalidTargets: Swipe's eligibility rule, a block
 *   either way, a hide or a report by either partner), minus someone hiding from the viewer or from their
 *   session partner ("Hide from people you know", P-5 M8: off the shared deck for both), minus an
 *   unmatched pair (the Swipe lookup's rule);
 * - a partner mini only on such a card, as the dealt snapshot shows it, and only when that partner is still
 *   the owner's linked partner shown to both session partners (P-5 L9a, the deck read's own rule:
 *   psyncLinkedPartnersShownToAll), is not unmatched with, hiding from either partner, blocked either way
 *   by, hidden or reported by the viewer, and passes Swipe's eligibility rule (never looser than the deck
 *   read).
 *
 * The Swipe surface's own presence gate (PresenceVisibility) still applies on top, as for every Swipe id,
 * so a Psync dot is privacy-equivalent to a Swipe dot.
 */
class PsyncPresenceWatchLookup(
    private val dataSource: DataSource,
    private val contactBlockVisibility: ContactBlockVisibility? = null,
) {
    suspend fun liveDeckAmong(
        viewerUserId: UUID,
        userIds: Collection<UUID>,
    ): Set<UUID> {
        val asked = userIds.filterNot { it == viewerUserId }.distinct()
        if (asked.isEmpty()) return emptySet()
        val hiddenFromViewer = contactBlockVisibility?.hiddenFrom(viewerUserId).orEmpty()
        val cards =
            dataSource.withConnection { connection ->
                connection
                    .prepareStatement(
                        """
                        SELECT c.target_user_id,
                               c.card_snapshot -> 'linkedPartner' ->> 'userId' AS partner_user_id,
                               other.user_id AS co_partner_user_id
                        FROM psync_session_participants me
                        JOIN psync_sessions s ON s.id = me.session_id
                        JOIN psync_session_cards c ON c.session_id = s.id
                        LEFT JOIN psync_session_participants other
                          ON other.session_id = s.id
                         AND other.user_id <> me.user_id
                        WHERE me.user_id = ?
                          AND s.status IN ('$PSYNC_STATUS_ACTIVE', '$PSYNC_STATUS_PAUSED')
                          AND c.dealt_at > now() - INTERVAL '24 hours'
                          AND (c.target_user_id = ANY(?::uuid[])
                               OR c.card_snapshot -> 'linkedPartner' ->> 'userId' = ANY(?::text[]))
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setObject(1, viewerUserId)
                        statement.setArray(2, connection.createArrayOf("uuid", asked.toTypedArray()))
                        statement.setArray(3, connection.createArrayOf("text", asked.map { it.toString() }.toTypedArray()))
                        statement.executeQuery().use { rs ->
                            buildList {
                                while (rs.next()) {
                                    add(
                                        LiveCard(
                                            owner = rs.getObject("target_user_id", UUID::class.java),
                                            partner = rs.getString("partner_user_id")?.let { runCatching { UUID.fromString(it) }.getOrNull() },
                                            coPartner = rs.getObject("co_partner_user_id", UUID::class.java),
                                        ),
                                    )
                                }
                            }
                        }
                    }
            }
        if (cards.isEmpty()) return emptySet()
        // P-5 M8: a card of someone hiding from the viewer's session partner is off the shared deck for the
        // viewer too, so it is off the watch as well.
        val hiddenFromCoPartner: Set<UUID> =
            contactBlockVisibility
                ?.let { visibility -> cards.mapNotNull { it.coPartner }.distinct().flatMapTo(HashSet()) { visibility.hiddenFrom(it) } }
                .orEmpty()
        // P-5 L9a: a partner mini only while the deck read would show it to both partners now.
        val shownMinis = HashSet<Pair<UUID, UUID>>()
        for ((coPartner, group) in cards.filter { it.partner != null }.groupBy { it.coPartner }) {
            dataSource
                .psyncLinkedPartnersShownToAll(listOfNotNull(viewerUserId, coPartner), group.map { it.owner })
                .forEach { (owner, partner) -> shownMinis += owner to partner }
        }
        return dataSource.withConnection { connection ->
            val unmatched = connection.listUnmatchedUserIds(viewerUserId)
            // Cards no longer valid for each couple (both partners of that session), as the deck read drops them.
            val invalidOwners =
                cards
                    .groupBy { it.coPartner }
                    .flatMapTo(HashSet()) { (coPartner, group) ->
                        connection.psyncInvalidTargets(listOfNotNull(viewerUserId, coPartner), group.map { it.owner })
                    }
            val partners = cards.mapNotNull { it.partner }
            val invalidPartners = if (partners.isEmpty()) emptySet() else connection.psyncInvalidTargets(listOf(viewerUserId), partners)
            val gone = unmatched + hiddenFromViewer
            buildSet {
                cards.forEach { card ->
                    if (card.owner in invalidOwners || card.owner in gone || card.owner in hiddenFromCoPartner) return@forEach
                    add(card.owner)
                    val partner = card.partner ?: return@forEach
                    if (partner != viewerUserId &&
                        partner !in invalidPartners &&
                        partner !in gone &&
                        partner !in hiddenFromCoPartner &&
                        (card.owner to partner) in shownMinis
                    ) {
                        add(partner)
                    }
                }
            }.filterTo(HashSet()) { it in asked }
        }
    }

    private class LiveCard(
        val owner: UUID,
        val partner: UUID?,
        val coPartner: UUID?,
    )
}
