package com.pynapli.server.swipe

import com.pynapli.server.activity.ActivityService
import com.pynapli.server.activity.activityNotificationPayload
import com.pynapli.server.messaging.MatchConversationOpener
import com.pynapli.server.messaging.PsyncGroupConversationOpener
import com.pynapli.server.messaging.PsyncGroupOpening
import com.pynapli.server.notifications.NotificationEventDraft
import com.pynapli.server.notifications.NotificationKind
import com.pynapli.server.notifications.NotificationPublisher
import com.pynapli.server.profiling.profile
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import java.util.UUID

/**
 * Performs [MatchSideEffect]s. Every step is idempotent (Activity rows are unique per pair and type,
 * the match conversation is get-or-create, the push carries an idempotency key), so the drainer may
 * repeat a delivery the request had already half done.
 */
class MatchSideEffectDelivery(
    private val activityService: ActivityService?,
    private val notificationPublisher: NotificationPublisher?,
    private val matchConversationOpener: MatchConversationOpener?,
    // S2-1: an effect that no longer holds (the pair unmatched, the match row gone) is skipped and
    // counted as delivered, so a delivery racing an unmatch never brings the match back. Null: always live.
    private val liveness: MatchSideEffectLiveness? = null,
    // P-8: a Psync together match opens one group (couple + target) instead of two 1:1s. Null: always the 1:1.
    private val psyncGroupOpener: PsyncGroupConversationOpener? = null,
) {
    private val logger = LoggerFactory.getLogger(MatchSideEffectDelivery::class.java)

    /**
     * Delivers one effect; throws when a step fails, so the outbox keeps it for a retry. [likePushOwed]
     * false: a like whose match is announced in the same batch, so the MATCH push covers it (the drainer
     * leaves it true and [MatchSideEffectLiveness.isLikePushLive] finds the match row instead).
     */
    suspend fun deliver(
        effect: MatchSideEffect,
        likePushOwed: Boolean = true,
    ) {
        if (liveness?.isLive(effect) == false) {
            logger.info("Match side effect {} ({}) skipped: no longer live", effect.id, effect.kind)
            return
        }
        when (effect.kind) {
            MatchSideEffectKind.SWIPE_INTEREST -> {
                val eventType = requireNotNull(effect.eventType) { "swipe_interest side effect without an event type" }
                val shown =
                    profile("swipe.action.activity") {
                        activityService?.recordSwipeInterest(
                            actorUserId = effect.actorUserId,
                            targetUserId = effect.targetUserId,
                            eventType = eventType,
                            pairUserId = effect.pairUserId,
                            pairSessionId = effect.pairSessionId,
                        )
                    }
                // S2-6a: the like push follows the Likes You row's gate (block, unmatch, risk hold).
                if (likePushOwed && shown != false) deliverLikePush(effect, eventType)
            }
            MatchSideEffectKind.MATCH -> deliverMatch(effect, requireNotNull(effect.matchId) { "match side effect without a match" })
        }
    }

    private suspend fun deliverMatch(
        effect: MatchSideEffect,
        matchId: UUID,
    ) {
        // The match belongs in both people's Messages (new-matches rail) straight away. P-8 (F2): a match that
        // is half of a recorded Psync together match opens the couple's ONE group with the target instead of
        // a 1:1 (keyed on the together row, never on pairSessionId, which ordinary Psync matches carry too);
        // when the group can't be made, each still-live pair of the trio gets its ordinary 1:1, so a valid
        // match always reaches Messages. Opened BEFORE the Activity row (P-8): Activity's match row names the
        // group (ActivityEventDto.conversationId) and can't open it itself, so a match row never exists ahead of
        // the opener's attempt; a failure here leaves the whole effect (Activity row included) to the retry.
        profile("swipe.action.matchConversation") {
            when (val opening = psyncGroupOpener?.openForTogetherMatch(effect.actorUserId, effect.targetUserId)) {
                is PsyncGroupOpening.Opened -> Unit
                is PsyncGroupOpening.Refused ->
                    opening.livePairs.forEach { (a, b) -> matchConversationOpener?.openForMatch(a, b) }
                PsyncGroupOpening.NotTogether, null -> matchConversationOpener?.openForMatch(effect.actorUserId, effect.targetUserId)
            }
        }
        profile("swipe.action.activity") {
            activityService?.recordMatch(effect.actorUserId, effect.targetUserId, matchId)
        }
        profile("swipe.action.notify") {
            // The strict enqueue: a failed push write throws, so this effect stays in the outbox and
            // the drainer retries it instead of the push being silently lost.
            notificationPublisher?.enqueueOrThrow(
                NotificationEventDraft(
                    recipientUserId = effect.targetUserId,
                    actorUserId = effect.actorUserId,
                    kind = NotificationKind.MATCH,
                    subjectId = matchId,
                    // P-3 (M4): a Psync together match is two matches for the target: one push between them.
                    idempotencyKey = effect.pairSessionId?.let { psyncTargetPushKey(it, effect.targetUserId) } ?: "match:$matchId:${effect.targetUserId}",
                    payload =
                        mapOf(
                            // Matches live in the Messages new-matches rail, not an Activity tab.
                            "target" to "messages",
                            "activityEventType" to "match",
                            "matchId" to matchId.toString(),
                            "matchedUserId" to effect.actorUserId.toString(),
                        ),
                ),
            )
        }
    }

    /**
     * S2-6a like push, for a Swipe or Psync like (Likes You row just written). Skipped when the like made
     * a match (the MATCH push covers it, like-backs included), or no longer holds at delivery (rewound or
     * retired, blocked or unmatched, either account gone, banned or quarantined:
     * [MatchSideEffectLiveness.isLikePushLive], checked again when the push is sent). LIKE is at most one
     * per recipient per 4 h and PINEAPPLE_LIKE throttled per sender (NotificationPolicy), so the idempotency key
     * below is replaced by the throttle bucket's. The payload routes to Activity's Flirts tab and never
     * names the liker (paid Likes You reveal): no actor id, no subject; the sender drops `actorUserId`.
     */
    private suspend fun deliverLikePush(
        effect: MatchSideEffect,
        eventType: String,
    ) {
        val publisher = notificationPublisher ?: return
        if (liveness?.isLikePushLive(effect) == false) return
        val kind = if (eventType == "pineapple_like") NotificationKind.PINEAPPLE_LIKE else NotificationKind.LIKE
        profile("swipe.action.notify") {
            publisher.enqueueOrThrow(
                NotificationEventDraft(
                    recipientUserId = effect.targetUserId,
                    actorUserId = effect.actorUserId,
                    kind = kind,
                    subjectId = null,
                    // P-3 (M4): a Psync session's likes and matches share one push per target (the first
                    // delivered wins), so the key is kept rather than replaced by the throttle bucket; the
                    // like throttle still applies. Swipe: per effect, replaced by the throttle bucket.
                    idempotencyKey = effect.pairSessionId?.let { psyncTargetPushKey(it, effect.targetUserId) } ?: "$kind:${effect.id}",
                    payload = activityNotificationPayload(eventType = eventType),
                    bucketed = effect.pairSessionId == null,
                ),
            )
        }
    }

    /**
     * The fast path: delivers [effects] in order straight after the commit that recorded them, then
     * reports the delivered ones to [markDelivered]. A failure is logged and left in the outbox for
     * the drainer; it never fails the request, whose like or match already stands.
     */
    suspend fun deliverNow(
        effects: List<MatchSideEffect>,
        markDelivered: suspend (List<UUID>) -> Unit,
    ) {
        if (effects.isEmpty()) return
        val delivered = mutableListOf<UUID>()
        val matchedPairs =
            effects
                .filter { it.kind == MatchSideEffectKind.MATCH }
                .flatMap { listOf(it.actorUserId to it.targetUserId, it.targetUserId to it.actorUserId) }
                .toSet()
        for (effect in effects) {
            try {
                deliver(effect, likePushOwed = effect.actorUserId to effect.targetUserId !in matchedPairs)
                delivered += effect.id
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                logger.warn("Match side effect {} ({}) left for the drainer: {}", effect.id, effect.kind, error.javaClass.simpleName)
            }
        }
        if (delivered.isEmpty()) return
        try {
            markDelivered(delivered)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // Harmless: the drainer will redeliver them, and delivery is idempotent.
            logger.warn("Could not mark {} match side effect(s) delivered: {}", delivered.size, error.javaClass.simpleName)
        }
    }
}
