package com.pynapli.server.psync

import com.pynapli.server.activity.ActivityService
import com.pynapli.server.activity.JdbcActivityRepository
import com.pynapli.server.contactblocks.ContactBlockTestGraph
import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.contactblocks.JdbcContactBlockVisibility
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.notifications.JdbcNotificationRepository
import com.pynapli.server.notifications.NotificationService
import com.pynapli.server.profilelink.JdbcProfileLinkRepository
import com.pynapli.server.profilelink.ProfileLinkAcceptOutcome
import com.pynapli.server.safety.JdbcBlockRepository
import com.pynapli.server.safety.JdbcHiddenProfileRepository
import com.pynapli.server.subscriptions.JdbcSubscriptionRepository
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.server.swipe.JdbcMatchCelebrationRepository
import com.pynapli.server.swipe.JdbcMatchSideEffectLiveness
import com.pynapli.server.swipe.JdbcSwipeRepository
import com.pynapli.server.swipe.MatchCelebrationService
import com.pynapli.server.swipe.MatchSideEffectDelivery
import com.pynapli.server.swipe.SwipeService
import com.pynapli.server.swipe.dealtRequest
import com.pynapli.server.swipe.likeWindow
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.testsupport.insertLiveSession
import com.pynapli.shared.network.dto.ActivityEventDto
import com.pynapli.shared.network.dto.CreatePsyncSessionRequestDto
import com.pynapli.shared.network.dto.LikeBackRequestDto
import com.pynapli.shared.network.dto.PsyncActionResponseDto
import com.pynapli.shared.network.dto.RegisterPushDeviceRequestDto
import com.pynapli.shared.network.dto.SubmitPsyncActionRequestDto
import com.pynapli.shared.network.dto.SwipeAction
import com.pynapli.shared.network.dto.SwipeCardDto
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Psync P-7 close-out: P-5 (PSYNC_SPEC "Privacy and retention (P-5)") gaps the reviews flagged, through the
 * real like-back, resolution, recap, Activity and match-moment paths:
 *  - L9a: a Free member's pairSessionId like-back that falls back to an individual like-back (pairNotShown)
 *    charges exactly one like, and none when the card's person is already matched;
 *  - L8: a target hiding from ONE partner ("Hide from people you know") leaves only that partner's recap list;
 *  - L9a at resolution: with the pair hidden from the target, the delivered likes never fold or name the pair,
 *    whichever partner hides the other;
 *  - L9a on R2 with `matches_only`;
 *  - L9b: a couple who unlinked and linked again before the resolution (characterised).
 */
class PsyncCloseOutP7PrivacyIntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        beforeTest {
            PynapliTestDatabase.reset()
        }

        // ---- The P-3b like-back family (seeded session, SwipeService) ------------------------------------

        val notifications by lazy { NotificationService(JdbcNotificationRepository(dataSource)) }
        val contactTokens = ContactBlockTokens.localDevelopment()

        fun activityService(plans: Boolean) =
            ActivityService(
                JdbcActivityRepository(dataSource, contactBlockTokens = ContactBlockTokens.localDevelopment()),
                subscriptionService = if (plans) SubscriptionService(JdbcSubscriptionRepository(dataSource)) else null,
            )

        // plans = true: the real plans (no subscription row: Free, like cap 50, Likes You reveal 1).
        fun swipeService(plans: Boolean = true) =
            SwipeService(
                repository = JdbcSwipeRepository(dataSource),
                blockRepository = JdbcBlockRepository(dataSource),
                notificationPublisher = notifications,
                subscriptionService = if (plans) SubscriptionService(JdbcSubscriptionRepository(dataSource)) else null,
                activityService = activityService(plans),
                matchSideEffectLiveness = JdbcMatchSideEffectLiveness(dataSource),
                contactBlockVisibility = JdbcContactBlockVisibility(dataSource, contactTokens),
            )

        suspend fun seed(vararg names: String): List<UUID> =
            names.mapIndexed { index, name ->
                UUID.randomUUID().also { id ->
                    dataSource.insertDiscoverableUser(id, name, 30 + index, -79.38 + index * 0.001, 43.65)
                    notifications.registerPushDevice(
                        id,
                        RegisterPushDeviceRequestDto(platform = "android", deviceToken = "fcm-p7p-$id"),
                        dataSource.insertLiveSession(id),
                    )
                }
            }

        // Couple A & B both liked T in one session; resolution delivers both likes and their side effects.
        suspend fun resolveSharedLike(
            a: UUID,
            b: UUID,
            target: UUID,
        ): UUID {
            val sessionId = dataSource.p7pSeedSession(a, b, target)
            val outcome = JdbcPsyncSessionRepository(dataSource).complete(sessionId, b, Instant.now())
            assertIs<PsyncSessionRepository.CompleteOutcome.Completed>(outcome)
            MatchSideEffectDelivery(activityService(plans = false), notifications, null, JdbcMatchSideEffectLiveness(dataSource))
                .deliverNow(outcome.sideEffects.orEmpty()) {}
            return sessionId
        }

        suspend fun flirts(
            viewer: UUID,
            plans: Boolean,
        ): List<ActivityEventDto> = activityService(plans).listActivity(viewer, tabText = "flirts").items

        fun matchesBetween(
            one: UUID,
            two: UUID,
        ): Int = dataSource.p7pCount("SELECT COUNT(*) FROM matches WHERE (user_a = ? AND user_b = ?) OR (user_a = ? AND user_b = ?)", one, two, two, one)

        fun togetherRows(
            sessionId: UUID,
            target: UUID,
        ): Int = dataSource.p7pCount("SELECT COUNT(*) FROM psync_session_matches WHERE session_id = ? AND target_user_id = ? AND kind = 'together'", sessionId, target)

        fun likesUsed(viewer: UUID): Int = dataSource.likeWindow(viewer)?.second ?: 0

        // ---- The P-5 family (real PsyncSessionService) ---------------------------------------------------

        val homeLat = 43.65
        val homeLon = -79.38
        var offset = 0.0

        fun person(name: String): UUID {
            offset += 0.0005
            return UUID.randomUUID().also { dataSource.insertDiscoverableUser(it, name, 33, longitude = homeLon, latitude = homeLat + offset) }
        }

        fun linkedCouple(): Pair<UUID, UUID> {
            val initiator = person("Ivy")
            val partner = person("Pat")
            dataSource.p7pInsertActiveLink(initiator, partner)
            return initiator to partner
        }

        fun activity() = ActivityService(JdbcActivityRepository(dataSource, contactBlockTokens = ContactBlockTokens.localDevelopment()))

        fun service(
            graph: ContactBlockTestGraph,
            candidates: List<UUID>,
        ): PsyncSessionService =
            PsyncSessionService(
                repository = JdbcPsyncSessionRepository(dataSource),
                deckGenerator = P7pRanker(candidates),
                blockRepository = JdbcBlockRepository(dataSource),
                hiddenProfileRepository = JdbcHiddenProfileRepository(dataSource),
                activityService = activity(),
                notificationPublisher = NotificationService(JdbcNotificationRepository(dataSource)),
                matchSideEffectLiveness = JdbcMatchSideEffectLiveness(dataSource),
                contactBlockVisibility = graph.visibility,
            )

        suspend fun PsyncSessionService.dealt(
            initiator: UUID,
            partner: UUID,
        ): UUID {
            val sessionId = UUID.fromString(create(initiator, CreatePsyncSessionRequestDto(deckSize = 10)).id)
            accept(sessionId, partner)
            start(sessionId, initiator)
            start(sessionId, partner)
            return sessionId
        }

        suspend fun PsyncSessionService.actOn(
            sessionId: UUID,
            user: UUID,
            target: UUID,
            action: String,
        ): PsyncActionResponseDto =
            submitAction(
                sessionId,
                user,
                SubmitPsyncActionRequestDto(getDeck(sessionId, user).cards.first { it.card.userId == target.toString() }.cardToken, action),
            )

        // A together match: the target is together-open and already liked [likedAlready].
        fun togetherOpenTarget(
            name: String,
            likedAlready: UUID,
        ): UUID =
            person(name).also { target ->
                dataSource.p7pExec("UPDATE discovery_settings SET together_enabled = true WHERE user_id = ?", target)
                dataSource.p7pExec("INSERT INTO swipe_actions (id, actor_user_id, target_user_id, action) VALUES (?, ?, ?, 'like')", UUID.randomUUID(), target, likedAlready)
            }

        // ---- L9a: the pairNotShown like-back fallback on a Free plan --------------------------------------

        // Pins SwipeService.pairLikeBack's `if (result.pairNotShown) return individualLikeBack(...)` and
        // pairLikeBackTransaction's rollback before consumeSwipeLike: the cap is charged once, by the fallback.
        "L9a: a Free member's cached pairSessionId, once the pair is hidden, charges exactly one like for the individual like-back" {
            runBlocking {
                val (a, b, target) = seed("Ava", "Ben", "Tess")
                val sessionId = resolveSharedLike(a, b, target)
                val card = flirts(target, plans = true).single()
                assertEquals(sessionId.toString(), card.pairSessionId, "folded while both show their partner")

                dataSource.p7pSetPartnerVisibility(a, "hidden")
                // The feed now shows each like on its own; on Free (reveal 1) the newest one is the revealed one.
                val revealed = UUID.fromString(flirts(target, plans = true).first().actorUserId)
                val other = if (revealed == a) b else a
                val usedBefore = likesUsed(target)

                val response = swipeService(plans = true).likeBack(target, LikeBackRequestDto(revealed.toString(), pairSessionId = card.pairSessionId))

                assertEquals(revealed.toString(), response.match?.matchedUserId)
                assertNull(response.pairMatch, "never the couple: no pair like-back and no R2 mirror")
                assertEquals(usedBefore + 1, likesUsed(target), "exactly one like, from the fallback")
                assertEquals(50 - likesUsed(target), response.likesRemaining)
                assertEquals(0, matchesBetween(target, other))
                assertEquals(0, togetherRows(sessionId, target))
            }
        }

        // Pins likeBackTransaction's standing-match early return (no consumeSwipeLike) on the pairNotShown fallback.
        "L9a: the pairNotShown fallback on a card whose person is already matched charges nothing" {
            runBlocking {
                val (a, b, target) = seed("Ava", "Ben", "Tess")
                val sessionId = resolveSharedLike(a, b, target)
                val card = flirts(target, plans = true).single()
                dataSource.p7pSetPartnerVisibility(a, "hidden")
                val revealed = UUID.fromString(flirts(target, plans = true).first().actorUserId)
                dataSource.p7pExec(
                    "INSERT INTO matches (id, user_a, user_b) VALUES (?, LEAST(?::uuid, ?::uuid), GREATEST(?::uuid, ?::uuid))",
                    UUID.randomUUID(),
                    target,
                    revealed,
                    target,
                    revealed,
                )
                assertEquals(revealed.toString(), flirts(target, plans = true).first().actorUserId, "precondition: still the revealed row")
                val usedBefore = likesUsed(target)

                val response = swipeService(plans = true).likeBack(target, LikeBackRequestDto(revealed.toString(), pairSessionId = card.pairSessionId))

                assertEquals(revealed.toString(), response.match?.matchedUserId, "the standing match is returned")
                assertEquals(usedBefore, likesUsed(target), "no like charged")
                assertEquals(50, response.likesRemaining)
                assertEquals(1, matchesBetween(target, revealed))
                assertEquals(0, togetherRows(sessionId, target))
            }
        }

        // ---- L9a on R2 with matches_only (expected values traced from mirrorPsyncPairMatch) --------------

        // Pins psyncPairShownTo being read after upsertMatch in the same transaction (likeBackTransaction ->
        // mirrorPsyncPairMatch): a `matches_only` partner the member has JUST matched shows their partner.
        "R2: the liked partner on matches_only shows the pair once the like matched them, so the other partner is matched too" {
            runBlocking {
                val (a, b, target) = seed("Ava", "Ben", "Tess")
                val sessionId = resolveSharedLike(a, b, target)
                dataSource.p7pSetTogetherEnabled(target)
                dataSource.p7pSetPartnerVisibility(a, "matches_only")
                val service = swipeService(plans = false)

                val response = service.submitAction(target, service.dealtRequest(target, a, SwipeAction.LIKE, UUID.randomUUID()))

                assertEquals(a.toString(), response.match?.matchedUserId)
                assertEquals(b.toString(), response.pairMatch?.matchedUserId)
                assertEquals(1, matchesBetween(target, b))
                assertEquals(1, togetherRows(sessionId, target))
            }
        }

        // Pins mirrorPsyncPairMatch's `if (!psyncPairShownTo(viewerUserId, participants)) return null` for a
        // matches_only partner the member has never matched.
        "R2: the OTHER partner on matches_only, never matched by the member, hides the pair: only the liked partner matches" {
            runBlocking {
                val (a, b, target) = seed("Ava", "Ben", "Tess")
                val sessionId = resolveSharedLike(a, b, target)
                dataSource.p7pSetTogetherEnabled(target)
                dataSource.p7pSetPartnerVisibility(b, "matches_only")
                val service = swipeService(plans = false)

                val response = service.submitAction(target, service.dealtRequest(target, a, SwipeAction.LIKE, UUID.randomUUID()))

                assertEquals(a.toString(), response.match?.matchedUserId)
                assertNull(response.pairMatch)
                assertEquals(0, matchesBetween(target, b))
                assertEquals(0, togetherRows(sessionId, target))
                val bRow = flirts(target, plans = false).single { it.actorUserId == b.toString() }
                assertNull(bRow.pairUserId, "B's like stands on its own")
                assertEquals(true, bRow.likeBackAvailable)
            }
        }

        // ---- L8: a contact hide from one partner only ---------------------------------------------------

        // Pins PsyncRecapBuilder.goneForViewer's `+ hiddenFrom(viewerUserId)` (per viewer, never the partner's).
        "L8: a target hiding from ONE partner leaves only that partner's recap list; counts unchanged" {
            runBlocking {
                val graph = ContactBlockTestGraph(dataSource)
                val (initiator, partner) = linkedCouple()
                val target = togetherOpenTarget("Tess", likedAlready = initiator)
                val svc = service(graph, listOf(target))
                val sessionId = svc.dealt(initiator, partner)
                svc.actOn(sessionId, initiator, target, "like")
                svc.actOn(sessionId, partner, target, "like")
                assertEquals("completed", svc.get(sessionId, initiator).status)

                // A bound hide written directly: through the resolver the together match would exempt the pair
                // (ContactBlockInteractionSql), so this pins only the recap's own filter (a bind that holds).
                dataSource.p7pExec(
                    "INSERT INTO contact_blocks (id, blocker_user_id, email_token, target_token) VALUES (?, ?, ?, ?)",
                    UUID.randomUUID(),
                    target,
                    "email-token-${UUID.randomUUID()}",
                    graph.tokens.targetToken(partner),
                )
                assertEquals(setOf(target), graph.visibility.hiddenFrom(partner))
                assertEquals(emptySet<UUID>(), graph.visibility.hiddenFrom(initiator))

                val hiddenFromRecap = svc.getRecap(sessionId, partner)
                assertTrue(hiddenFromRecap.togetherMatches.isEmpty(), "gone from the list of the partner hidden from")
                val othersRecap = svc.getRecap(sessionId, initiator)
                assertEquals(listOf(target.toString()), othersRecap.togetherMatches.map { it.targetUserId }, "the other partner's list says nothing")
                for (recap in listOf(hiddenFromRecap, othersRecap)) {
                    assertEquals(1, recap.togetherMatchCount, "the count never shrinks")
                    assertEquals(1, recap.bothLikedCount)
                }
            }
        }

        // ---- L9a at resolution: the pair hidden from the target -----------------------------------------

        // Both partners' likes delivered and pending; [hider]'s partner_visibility hides their partner from everyone.
        suspend fun assertPendingPairNeverFolds(hiderIsInitiator: Boolean) {
            val graph = ContactBlockTestGraph(dataSource)
            val (initiator, partner) = linkedCouple()
            val target = person("Lou")
            dataSource.p7pSetPartnerVisibility(if (hiderIsInitiator) initiator else partner, "hidden")
            val svc = service(graph, listOf(target))
            val sessionId = svc.dealt(initiator, partner)
            svc.actOn(sessionId, initiator, target, "like")
            svc.actOn(sessionId, partner, target, "like")
            assertEquals("completed", svc.get(sessionId, initiator).status)

            assertEquals(2, dataSource.p7pCount("SELECT COUNT(*) FROM swipe_actions WHERE psync_session_id = ?", sessionId), "both shared likes delivered")
            val likes = activity().listActivity(target, tabText = "flirts").items
            assertEquals(setOf(initiator.toString(), partner.toString()), likes.mapTo(HashSet()) { it.actorUserId }, "two rows, never one card")
            assertTrue(likes.all { it.pairUserId == null }, "no row names the other partner")
            assertTrue(likes.all { it.pairSessionId == null }, "no row offers the couple's like-back")
        }

        // Pins JdbcActivityFeedSql's pair_user join conditions (ownerShowsPartnerToViewer on actor_settings and
        // on pair_settings): with the partner hiding, the initiator's row fails the pair side, the partner's the actor side.
        "L9a: the partner hiding their partner before resolution: both delivered likes stand alone in Activity, no pairUserId" {
            runBlocking { assertPendingPairNeverFolds(hiderIsInitiator = false) }
        }

        "L9a: the initiator hiding their partner before resolution: both delivered likes stand alone in Activity, no pairUserId" {
            runBlocking { assertPendingPairNeverFolds(hiderIsInitiator = true) }
        }

        // A together-open target already likes the initiator; [hider] hides their partner before the session.
        suspend fun assertOrdinaryMatchWhenPairHidden(likedPartnerHides: Boolean) {
            val graph = ContactBlockTestGraph(dataSource)
            val (initiator, partner) = linkedCouple()
            val target = togetherOpenTarget("Tess", likedAlready = initiator)
            dataSource.p7pSetPartnerVisibility(if (likedPartnerHides) initiator else partner, "hidden")
            val svc = service(graph, listOf(target))
            val sessionId = svc.dealt(initiator, partner)
            svc.actOn(sessionId, initiator, target, "like")
            svc.actOn(sessionId, partner, target, "like")
            assertEquals("completed", svc.get(sessionId, initiator).status)

            assertEquals(0, dataSource.p7pCount("SELECT COUNT(*) FROM psync_session_matches WHERE session_id = ?", sessionId), "no together row")
            assertEquals(1, matchesBetween(initiator, target), "the liked partner's ordinary match")
            assertEquals(0, matchesBetween(partner, target))
            val likes = activity().listActivity(target, tabText = "flirts").items
            assertTrue(likes.any { it.actorUserId == partner.toString() }, "the partner's like is pending in Likes You")
            assertTrue(likes.all { it.pairUserId == null && it.pairSessionId == null }, "never a couple card")
            val moments = MatchCelebrationService(JdbcMatchCelebrationRepository(dataSource)).listUncelebrated(target).items
            // Uncertain fixture assumption: the ordinary match has an uncelebrated moment for the target.
            assertTrue(moments.isNotEmpty(), "the ordinary match has its moment")
            assertTrue(moments.all { it.pairUserId == null }, "the match moment never names the pair")
        }

        // Pins resolveMatches' `target in gates.togetherOpen && psyncPairShownTo(...)` with the LIKED partner hiding:
        // the liked partner's ordinary match, no together row, no pair on the pending like or the match moment.
        "L9a: the partner the target already likes hiding their partner: an ordinary match, the other like pending on its own" {
            runBlocking { assertOrdinaryMatchWhenPairHidden(likedPartnerHides = true) }
        }

        // The same guard with the OTHER partner (the one the target has not liked) hiding their partner.
        "L9a: the partner the target has not liked hiding their partner: an ordinary match, the other like pending on its own" {
            runBlocking { assertOrdinaryMatchWhenPairHidden(likedPartnerHides = false) }
        }

        // ---- L9b: unlinked and linked again before the resolution (characterised) ------------------------

        // Characterises isPartnerLinkActive(session.partnerLinkId) in completePsyncSession: a relink reuses the
        // link rows (JdbcProfileLinkMutationActions: ON CONFLICT (user_id, linked_user_id) DO UPDATE), so the
        // couple reads as linked and the shared like is delivered as usual (PSYNC_SPEC L9b: accepted).
        "L9b: a couple who unlinked and linked again before resolution read as linked: the shared like is delivered and matched" {
            runBlocking {
                val graph = ContactBlockTestGraph(dataSource)
                val (initiator, partner) = linkedCouple()
                val target = togetherOpenTarget("Tess", likedAlready = initiator)
                val later = person("Later")
                val svc = service(graph, listOf(target, later))
                val sessionId = svc.dealt(initiator, partner)
                svc.actOn(sessionId, initiator, target, "like")
                svc.actOn(sessionId, partner, target, "like")
                val linkId = dataSource.p7pUuid("SELECT partner_link_id FROM psync_sessions WHERE id = ?", sessionId)

                val links = JdbcProfileLinkRepository(dataSource)
                assertTrue(links.unlinkCurrent(initiator))
                val invite = links.createInvitation(initiator, partner) { UUID.randomUUID() }
                assertEquals(ProfileLinkAcceptOutcome.Accepted, links.acceptInvitation(partner, invite.linkId) { UUID.randomUUID() })
                assertEquals(
                    1,
                    dataSource.p7pCount("SELECT COUNT(*) FROM user_profile_links WHERE id = ? AND status = 'active' AND unlinked_at IS NULL", linkId),
                    "the session's link row is reused by the relink",
                )
                svc.expireStale()

                assertEquals("completed", dataSource.p7pStrings("SELECT status FROM psync_sessions WHERE id = ?", sessionId).single())
                assertEquals(2, dataSource.p7pCount("SELECT COUNT(*) FROM swipe_actions WHERE psync_session_id = ?", sessionId), "delivered as for a linked couple")
                assertEquals(1, matchesBetween(initiator, target))
                assertEquals(1, matchesBetween(partner, target))
                assertEquals(1, dataSource.p7pCount("SELECT COUNT(*) FROM psync_session_matches WHERE session_id = ? AND kind = 'together'", sessionId))
            }
        }
    })

/** Deals [candidates] in order, with no partner minis. */
private class P7pRanker(
    private val candidates: List<UUID>,
) : PsyncDeckGenerator {
    override suspend fun rankCandidates(
        viewerUserId: UUID,
        filters: SwipeDeckRequestDto,
        limit: Int,
    ): List<SwipeCardDto> =
        candidates.take(limit).map { id ->
            SwipeCardDto(
                userId = id.toString(),
                displayName = "Candidate ${id.toString().take(4)}",
                rankToken = "rank:$id",
            )
        }
}

/** An active Psync session of [a] and [b] (linked) over one card, [target], liked by both. */
private fun DataSource.p7pSeedSession(
    a: UUID,
    b: UUID,
    target: UUID,
): UUID {
    p7pInsertActiveLink(a, b)
    val linkId = p7pUuid("SELECT id FROM user_profile_links WHERE user_id = ? AND linked_user_id = ?", a, b)
    val sessionId = UUID.randomUUID()
    p7pExec(
        "INSERT INTO psync_sessions (id, partner_link_id, initiator_user_id, status, deck_size, expires_at, started_at) " +
            "VALUES (?, ?, ?, 'active', 10, now() + interval '1 hour', now())",
        sessionId,
        linkId,
        a,
    )
    p7pExec(
        "INSERT INTO psync_session_participants (session_id, user_id, role, consent_status, approved) " +
            "VALUES (?, ?, 'initiator', 'accepted', true), (?, ?, 'partner', 'accepted', true)",
        sessionId,
        a,
        sessionId,
        b,
    )
    p7pExec(
        "INSERT INTO psync_session_cards (id, session_id, position, target_user_id, card_token_hash, card_snapshot) " +
            "VALUES (?, ?, 0, ?, 'card-token-hash', '{}'::jsonb)",
        UUID.randomUUID(),
        sessionId,
        target,
    )
    for (liker in listOf(a, b)) {
        p7pExec(
            "INSERT INTO psync_session_actions (id, session_id, actor_user_id, target_user_id, action) VALUES (?, ?, ?, ?, 'like')",
            UUID.randomUUID(),
            sessionId,
            liker,
            target,
        )
    }
    return sessionId
}

private fun DataSource.p7pSetTogetherEnabled(userId: UUID) =
    p7pExec(
        """
        INSERT INTO discovery_settings (user_id, together_enabled) VALUES (?, true)
        ON CONFLICT (user_id) DO UPDATE SET together_enabled = true
        """.trimIndent(),
        userId,
    )

/** P-5 L9a: [userId]'s partner_visibility ('public', 'verified_only', 'matches_only' or 'hidden'). */
private fun DataSource.p7pSetPartnerVisibility(
    userId: UUID,
    visibility: String,
) = p7pExec(
    """
    INSERT INTO discovery_settings (user_id, partner_visibility) VALUES (?, ?)
    ON CONFLICT (user_id) DO UPDATE SET partner_visibility = EXCLUDED.partner_visibility
    """.trimIndent(),
    userId,
    visibility,
)

/** An active link as production leaves it: one row each way, accepted at the same instant. */
private fun DataSource.p7pInsertActiveLink(
    userId: UUID,
    linkedUserId: UUID,
) = p7pExec(
    """
    INSERT INTO user_profile_links (id, user_id, linked_user_id, status, accepted_at)
    VALUES (?, ?, ?, 'active', now()), (?, ?, ?, 'active', now())
    """.trimIndent(),
    UUID.randomUUID(),
    userId,
    linkedUserId,
    UUID.randomUUID(),
    linkedUserId,
    userId,
)

private fun DataSource.p7pExec(
    sql: String,
    vararg params: Any,
) {
    connection.use { connection ->
        connection.prepareStatement(sql).use { statement ->
            params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeUpdate()
        }
    }
}

private fun DataSource.p7pCount(
    sql: String,
    vararg params: Any,
): Int =
    connection.use { connection ->
        connection.prepareStatement(sql).use { statement ->
            params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }
    }

private fun DataSource.p7pStrings(
    sql: String,
    vararg params: Any,
): List<String> =
    connection.use { connection ->
        connection.prepareStatement(sql).use { statement ->
            params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }
    }

private fun DataSource.p7pUuid(
    sql: String,
    vararg params: Any,
): UUID =
    connection.use { connection ->
        connection.prepareStatement(sql).use { statement ->
            params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getObject(1, UUID::class.java)
            }
        }
    }
