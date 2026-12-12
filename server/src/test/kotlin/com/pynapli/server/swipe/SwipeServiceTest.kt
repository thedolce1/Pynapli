package com.pynapli.server.swipe

import com.pynapli.server.activity.ActivityEventRecord
import com.pynapli.server.activity.ActivityFeedQuery
import com.pynapli.server.activity.ActivityRepository
import com.pynapli.server.activity.ActivityService
import com.pynapli.server.activity.ActivitySummaryRecord
import com.pynapli.server.activity.AlbumRequestEventRecord
import com.pynapli.server.discovery.DiscoveryFilters
import com.pynapli.server.media.MediaAssetUrlResolver
import com.pynapli.server.notifications.NotificationEventDraft
import com.pynapli.server.notifications.NotificationKind
import com.pynapli.server.notifications.NotificationOutboxRecord
import com.pynapli.server.notifications.NotificationPublisher
import com.pynapli.server.presence.PresenceRepository
import com.pynapli.server.presence.PresenceService
import com.pynapli.server.presence.PresenceState
import com.pynapli.server.safety.AccountRiskStateRecord
import com.pynapli.server.safety.BlockRecord
import com.pynapli.server.safety.BlockRepository
import com.pynapli.server.safety.BlockSummaryRecord
import com.pynapli.server.safety.RiskPolicyService
import com.pynapli.server.subscriptions.IncludedAllowance
import com.pynapli.server.subscriptions.LinkedPartnerSubscriptionRecord
import com.pynapli.server.subscriptions.StoredEntitlementRecord
import com.pynapli.server.subscriptions.SubscriptionRecord
import com.pynapli.server.subscriptions.SubscriptionRepository
import com.pynapli.server.subscriptions.SubscriptionService
import com.pynapli.server.testsupport.denyingRateLimitService
import com.pynapli.shared.network.dto.SubscriptionTier
import com.pynapli.shared.network.dto.SwipeAction
import com.pynapli.shared.network.dto.SwipeActionRequestDto
import com.pynapli.shared.network.dto.SwipeDealbreakerKey
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SwipeServiceTest {
    @Test
    fun likeWithoutPriorIsRecordedButNotMatched() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000001")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000002")
            val repository = InMemorySwipeRepository()
            val service = SwipeService(repository)

            val response =
                service.submitAction(
                    viewer,
                    swipeActionRequest(viewer, target, SwipeAction.LIKE),
                )

            assertTrue(response.recorded)
            assertNull(response.match)
        }

    @Test
    fun mutualLikeReturnsMatch() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000010")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000011")
            val repository = InMemorySwipeRepository()
            val notifications = RecordingNotificationPublisher()
            val service = SwipeService(repository, notificationPublisher = notifications)

            service.submitAction(
                target,
                swipeActionRequest(target, viewer, SwipeAction.LIKE),
            )
            val response =
                service.submitAction(
                    viewer,
                    swipeActionRequest(viewer, target, SwipeAction.LIKE),
                )

            assertTrue(response.recorded)
            val match = assertNotNull(response.match)
            assertEquals(target.toString(), match.matchedUserId)
            // S2-6a: the first like pushes LIKE to viewer; the match pushes MATCH only (no LIKE on top).
            assertEquals(listOf(NotificationKind.LIKE, NotificationKind.MATCH), notifications.events.map { it.kind })
            assertEquals(viewer, notifications.events.first().recipientUserId)
            assertEquals(target, notifications.events.single { it.kind == NotificationKind.MATCH }.recipientUserId)
        }

    @Test
    fun aMatchOpensTheConversationForBoth() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000020")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000021")
            val opened = mutableListOf<Pair<UUID, UUID>>()
            val service =
                SwipeService(
                    InMemorySwipeRepository(),
                    matchConversationOpener = { a, b -> opened += a to b },
                )

            service.submitAction(target, swipeActionRequest(target, viewer, SwipeAction.LIKE))
            assertEquals(emptyList(), opened)
            service.submitAction(viewer, swipeActionRequest(viewer, target, SwipeAction.LIKE))

            assertEquals(listOf(viewer to target), opened)
        }

    @Test
    fun mutualLikeRecordsMatchProductMetric() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-0000000000a0")
            val target = UUID.fromString("00000000-0000-0000-0000-0000000000a1")
            val metrics =
                com.pynapli.server.metrics
                    .ProductMetrics()
            val service = SwipeService(InMemorySwipeRepository(), productMetrics = metrics)

            // A like with no reciprocation does not create a match -> no metric.
            service.submitAction(viewer, swipeActionRequest(viewer, target, SwipeAction.LIKE))
            assertEquals(0, metrics.countFor(com.pynapli.server.metrics.ProductMetrics.MATCH_CREATED))

            // The reciprocating like creates the match -> exactly one metric.
            service.submitAction(target, swipeActionRequest(target, viewer, SwipeAction.LIKE))
            assertEquals(1, metrics.countFor(com.pynapli.server.metrics.ProductMetrics.MATCH_CREATED))
        }

    @Test
    fun likeRecordsLikesYouActivityOnce() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000012")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000013")
            val actionId = UUID.fromString("00000000-0000-0000-0000-000000000014")
            val repository = InMemorySwipeRepository()
            val activityRepository = RecordingActivityRepository()
            val service =
                SwipeService(
                    repository = repository,
                    activityService = ActivityService(activityRepository),
                )
            val request = swipeActionRequest(viewer, target, SwipeAction.LIKE, actionId = actionId)

            service.submitAction(viewer, request)
            service.submitAction(viewer, request)

            assertEquals(listOf(Triple(viewer, target, "swipe_like")), activityRepository.swipeInterests)
        }

    @Test
    fun mutualLikeRecordsMatchActivityForBothUsers() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000015")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000016")
            val repository = InMemorySwipeRepository()
            val activityRepository = RecordingActivityRepository()
            val service =
                SwipeService(
                    repository = repository,
                    activityService = ActivityService(activityRepository),
                )

            service.submitAction(target, swipeActionRequest(target, viewer, SwipeAction.LIKE))
            val response = service.submitAction(viewer, swipeActionRequest(viewer, target, SwipeAction.LIKE))

            val matchId = UUID.fromString(assertNotNull(response.match).matchId)
            assertEquals(
                setOf(
                    Triple(target, viewer, "swipe_like"),
                    Triple(viewer, target, "swipe_like"),
                ),
                activityRepository.swipeInterests.toSet(),
            )
            assertEquals(
                setOf(
                    Triple(viewer, target, matchId),
                    Triple(target, viewer, matchId),
                ),
                activityRepository.matches.toSet(),
            )
        }

    @Test
    fun passDoesNotCreateMatch() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000020")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000021")
            val repository = InMemorySwipeRepository()
            val service = SwipeService(repository)

            service.submitAction(
                target,
                swipeActionRequest(target, viewer, SwipeAction.LIKE),
            )
            val response =
                service.submitAction(
                    viewer,
                    swipeActionRequest(viewer, target, SwipeAction.PASS),
                )

            assertTrue(response.recorded)
            assertNull(response.match)
        }

    @Test
    fun selfTargetIsRejected() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000030")
            val service = SwipeService(InMemorySwipeRepository())

            val error =
                assertFailsWith<SwipeException> {
                    service.submitAction(
                        viewer,
                        swipeActionRequest(viewer, viewer, SwipeAction.LIKE),
                    )
                }

            assertEquals("INVALID_SWIPE_TARGET", error.code)
        }

    @Test
    fun unknownActionIsRejected() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000040")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000041")
            val service = SwipeService(InMemorySwipeRepository())

            val error =
                assertFailsWith<SwipeException> {
                    service.submitAction(
                        viewer,
                        swipeActionRequest(viewer, target, "super_like"),
                    )
                }

            assertEquals("INVALID_SWIPE_ACTION", error.code)
        }

    @Test
    fun ineligibleTargetIsRejectedBeforeRecording() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000045")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000046")
            val repository = InMemorySwipeRepository(ineligibleTargets = setOf(viewer to target))
            val service = SwipeService(repository)

            val error =
                assertFailsWith<SwipeException> {
                    service.submitAction(
                        viewer,
                        swipeActionRequest(viewer, target, SwipeAction.LIKE),
                    )
                }

            assertEquals("INVALID_SWIPE_TARGET", error.code)
            assertEquals(emptyMap(), repository.actionsSnapshot())
        }

    @Test
    fun actionWithoutDeckSessionIsRejectedBeforeRecording() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000245")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000246")
            val repository = InMemorySwipeRepository()
            val service = SwipeService(repository)

            val error =
                assertFailsWith<SwipeException> {
                    service.submitAction(
                        viewer,
                        SwipeActionRequestDto(
                            actionId = UUID.randomUUID().toString(),
                            targetUserId = target.toString(),
                            action = SwipeAction.LIKE,
                        ),
                    )
                }

            assertEquals("INVALID_SWIPE_DECK_SESSION", error.code)
            assertEquals(emptyMap(), repository.actionsSnapshot())
        }

    @Test
    fun actionWithMismatchedCardTokenIsRejectedBeforeRecording() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000247")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000248")
            val otherTarget = UUID.fromString("00000000-0000-0000-0000-000000000249")
            val repository = InMemorySwipeRepository()
            val service = SwipeService(repository)

            val error =
                assertFailsWith<SwipeException> {
                    service.submitAction(
                        viewer,
                        swipeActionRequest(viewer, otherTarget, SwipeAction.LIKE).copy(
                            targetUserId = target.toString(),
                        ),
                    )
                }

            assertEquals("INVALID_SWIPE_CARD_TOKEN", error.code)
            assertEquals(emptyMap(), repository.actionsSnapshot())
        }

    @Test
    fun deckSessionPastTheAcceptanceWindowIsRejectedBeforeRecording() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000250")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000251")
            val repository = InMemorySwipeRepository()
            val issuedAt = Instant.parse("2026-04-28T18:00:00Z")
            val codec = SwipeDeckTokenCodec()
            val service =
                SwipeService(
                    repository = repository,
                    deckTokenCodec = codec,
                    clock = Clock.fixed(issuedAt.plus(Duration.ofHours(24)).plusSeconds(60), ZoneOffset.UTC),
                )

            val error =
                assertFailsWith<SwipeException> {
                    service.submitAction(
                        viewer,
                        swipeActionRequest(viewer, target, SwipeAction.LIKE, issuedAt = issuedAt, deckTokenCodec = codec),
                    )
                }

            assertEquals("STALE_SWIPE_DECK_SESSION", error.code)
            assertEquals(emptyMap(), repository.actionsSnapshot())
        }

    @Test
    fun swipeQueuedPastTheThirtyMinuteSessionIsStillRecorded() =
        runBlocking {
            // Stale deck recovery (S2-1): the session's 30 minutes are over, but its card token is
            // still accepted within the 24-hour window for a target who is still eligible.
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000252")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000253")
            val repository = InMemorySwipeRepository()
            val issuedAt = Instant.parse("2026-04-28T18:00:00Z")
            val codec = SwipeDeckTokenCodec()
            val service =
                SwipeService(
                    repository = repository,
                    deckTokenCodec = codec,
                    clock = Clock.fixed(issuedAt.plus(Duration.ofHours(3)), ZoneOffset.UTC),
                )

            val response =
                service.submitAction(
                    viewer,
                    swipeActionRequest(viewer, target, SwipeAction.LIKE, issuedAt = issuedAt, deckTokenCodec = codec),
                )

            assertEquals(true, response.recorded)
            assertEquals(mapOf((viewer to target) to SwipeAction.LIKE), repository.actionsSnapshot())
        }

    @Test
    fun rateLimitedActionIsRejectedBeforeRecording() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000043")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000044")
            val repository = InMemorySwipeRepository()
            val service =
                SwipeService(
                    repository = repository,
                    rateLimitService = denyingRateLimitService(),
                )

            val error =
                assertFailsWith<SwipeException> {
                    service.submitAction(
                        viewer,
                        swipeActionRequest(viewer, target, SwipeAction.LIKE),
                    )
                }

            assertEquals("RATE_LIMITED", error.code)
            assertEquals(emptyMap(), repository.actionsSnapshot())
        }

    @Test
    fun riskRestrictedActionIsRejectedBeforeRecording() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000049")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000149")
            val repository = InMemorySwipeRepository()
            val service =
                SwipeService(
                    repository = repository,
                    riskPolicyService = restrictedRiskPolicy(),
                )

            val error =
                assertFailsWith<SwipeException> {
                    service.submitAction(
                        viewer,
                        swipeActionRequest(viewer, target, SwipeAction.LIKE),
                    )
                }

            assertEquals("RISK_RESTRICTED", error.code)
            assertEquals(emptyMap(), repository.actionsSnapshot())
        }

    @Test
    fun pineappleLikeWithNoteSpendsOnePineappleLikeAndKeepsTheNote() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000152")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000153")
            val repository = InMemorySwipeRepository(inventory = mapOf((viewer to "pineapple_like") to 1))
            val service =
                SwipeService(
                    repository = repository,
                    subscriptionService = freeSubscriptionService(),
                )

            val response =
                service.submitAction(
                    viewer,
                    swipeActionRequest(
                        viewerUserId = viewer,
                        targetUserId = target,
                        action = SwipeAction.PINEAPPLE_LIKE,
                        noteText = "  Hi, your vibe caught my eye.  ",
                    ),
                )

            assertTrue(response.recorded)
            assertEquals(SwipeAction.PINEAPPLE_LIKE, repository.actionsSnapshot().getValue(viewer to target))
            assertEquals("Hi, your vibe caught my eye.", repository.noteFor(viewer, target))
            assertEquals(0, repository.inventoryRemaining(viewer, "pineapple_like"))
        }

    @Test
    fun idempotentNotedPineappleLikeRetryDoesNotSpendAgain() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000252")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000253")
            val actionId = UUID.fromString("00000000-0000-0000-0000-000000000254")
            val repository = InMemorySwipeRepository(inventory = mapOf((viewer to "pineapple_like") to 2))
            val service =
                SwipeService(
                    repository = repository,
                    subscriptionService = freeSubscriptionService(),
                )
            val request =
                swipeActionRequest(
                    viewerUserId = viewer,
                    targetUserId = target,
                    action = SwipeAction.PINEAPPLE_LIKE,
                    noteText = "Hi, your vibe caught my eye.",
                    actionId = actionId,
                )

            val first = service.submitAction(viewer, request)
            val retry = service.submitAction(viewer, request)

            assertTrue(first.recorded)
            assertTrue(retry.recorded)
            assertEquals(1, repository.inventoryRemaining(viewer, "pineapple_like"))
        }

    @Test
    fun reusedActionIdWithDifferentPayloadIsRejectedBeforeSideEffects() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000255")
            val firstTarget = UUID.fromString("00000000-0000-0000-0000-000000000256")
            val secondTarget = UUID.fromString("00000000-0000-0000-0000-000000000257")
            val actionId = UUID.fromString("00000000-0000-0000-0000-000000000258")
            val repository = InMemorySwipeRepository()
            val service = SwipeService(repository)

            service.submitAction(viewer, swipeActionRequest(viewer, firstTarget, SwipeAction.LIKE, actionId = actionId))
            val error =
                assertFailsWith<SwipeException> {
                    service.submitAction(viewer, swipeActionRequest(viewer, secondTarget, SwipeAction.LIKE, actionId = actionId))
                }

            assertEquals("INVALID_SWIPE_ACTION_ID", error.code)
            assertEquals(mapOf(viewer to firstTarget to SwipeAction.LIKE), repository.actionsSnapshot())
        }

    @Test
    fun noteIsRefusedWhenTheRecipientTurnedPineappleLikeNotesOff() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000154")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000155")
            val repository =
                InMemorySwipeRepository(
                    inventory = mapOf((viewer to "pineapple_like") to 1),
                    notesOffTargets = setOf(target),
                )
            val service = SwipeService(repository = repository, subscriptionService = freeSubscriptionService())

            val error =
                assertFailsWith<SwipeException> {
                    service.submitAction(
                        viewer,
                        swipeActionRequest(viewer, target, SwipeAction.PINEAPPLE_LIKE, noteText = "Hey there"),
                    )
                }

            assertEquals("PINEAPPLE_LIKE_NOTE_NOT_ACCEPTED", error.code)
            assertEquals(emptyMap(), repository.actionsSnapshot())
            assertEquals(1, repository.inventoryRemaining(viewer, "pineapple_like"))

            // The toggle never blocks the like itself.
            val plain = service.submitAction(viewer, swipeActionRequest(viewer, target, SwipeAction.PINEAPPLE_LIKE))
            assertTrue(plain.recorded)
            assertEquals(0, repository.inventoryRemaining(viewer, "pineapple_like"))
        }

    @Test
    fun pineappleLikeNoteOverTheLengthLimitIsRefused() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000160")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000161")
            val repository = InMemorySwipeRepository(inventory = mapOf((viewer to "pineapple_like") to 1))
            val service = SwipeService(repository = repository, subscriptionService = freeSubscriptionService())

            val error =
                assertFailsWith<SwipeException> {
                    service.submitAction(
                        viewer,
                        swipeActionRequest(viewer, target, SwipeAction.PINEAPPLE_LIKE, noteText = "x".repeat(141)),
                    )
                }

            assertEquals("PINEAPPLE_LIKE_NOTE_TOO_LONG", error.code)
            assertEquals(1, repository.inventoryRemaining(viewer, "pineapple_like"))
        }

    @Test
    fun noteOnAPlainLikeAndTheRetiredIntroNoteActionAreRejected() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000162")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000163")
            val repository = InMemorySwipeRepository()
            val service = SwipeService(repository = repository)

            val noteOnLike =
                assertFailsWith<SwipeException> {
                    service.submitAction(viewer, swipeActionRequest(viewer, target, SwipeAction.LIKE, noteText = "Hi"))
                }
            val introNote =
                assertFailsWith<SwipeException> {
                    service.submitAction(viewer, swipeActionRequest(viewer, target, "intro_note", noteText = "Hi"))
                }

            assertEquals("INVALID_SWIPE_ACTION", noteOnLike.code)
            assertEquals("INVALID_SWIPE_ACTION", introNote.code)
            assertEquals(emptyMap(), repository.actionsSnapshot())
        }

    @Test
    fun pineappleLikeConsumesInventoryAndCanCreateMatch() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000156")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000157")
            val repository = InMemorySwipeRepository(inventory = mapOf((viewer to "pineapple_like") to 1))
            val subscriptionRepository =
                StaticSubscriptionRepository.paid(
                    userId = viewer,
                    tier = SubscriptionTier.SOCIAL,
                )
            val service =
                SwipeService(
                    repository = repository,
                    subscriptionService = SubscriptionService(subscriptionRepository),
                )

            service.submitAction(
                target,
                swipeActionRequest(target, viewer, SwipeAction.LIKE),
            )
            val response =
                service.submitAction(
                    viewer,
                    swipeActionRequest(viewer, target, SwipeAction.PINEAPPLE_LIKE),
                )

            assertTrue(response.recorded)
            assertNotNull(response.match)
            assertEquals(SwipeAction.PINEAPPLE_LIKE, repository.actionsSnapshot().getValue(viewer to target))
            assertEquals(0, repository.inventoryRemaining(viewer, "pineapple_like"))
        }

    @Test
    fun pineappleLikeRequiresAvailableInventory() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000158")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000159")
            val repository = InMemorySwipeRepository()
            val service =
                SwipeService(
                    repository = repository,
                    subscriptionService =
                        paidSubscriptionService(
                            userId = viewer,
                            tier = SubscriptionTier.SELECT,
                            pineappleLikes = 0,
                        ),
                )

            val error =
                assertFailsWith<SwipeException> {
                    service.submitAction(
                        viewer,
                        swipeActionRequest(viewer, target, SwipeAction.PINEAPPLE_LIKE),
                    )
                }

            assertEquals("PINEAPPLE_LIKE_INVENTORY_REQUIRED", error.code)
            assertEquals(emptyMap(), repository.actionsSnapshot())
        }

    @Test
    fun deckQueryAcceptsKnownDealbreakerKeys() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000170")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000171")
            val service =
                SwipeService(
                    repository =
                        InMemorySwipeRepository(
                            seededCards =
                                listOf(
                                    SwipeCardRecord(
                                        userId = target,
                                        displayName = "Maya",
                                        displayAge = 31,
                                        thumbnailMediaAssetId = null,
                                        showDistance = true,
                                        distanceMeters = 800.0,
                                    ),
                                ),
                        ),
                )

            val deck =
                service.queryDeck(
                    viewer,
                    SwipeDeckRequestDto(
                        limit = 5,
                        dealbreakers = setOf("age", "distance", "verified", "discoveryStyles", "intents", "linkedOnly"),
                    ),
                )

            // Validation should pass with the canonical key set; the deck returns normally.
            assertEquals(listOf(target.toString()), deck.items.map { it.userId })
        }

    @Test
    fun deckQueryRejectsUnknownDealbreakerKey() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000175")
            val service = SwipeService(InMemorySwipeRepository())

            val error =
                assertFailsWith<SwipeException> {
                    service.queryDeck(
                        viewer,
                        SwipeDeckRequestDto(dealbreakers = setOf("not_a_real_key")),
                    )
                }

            assertEquals("INVALID_SWIPE_FILTER", error.code)
        }

    @Test
    fun deckQueryDefaultsToNoDealbreakers() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000178")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000179")
            val service =
                SwipeService(
                    repository =
                        InMemorySwipeRepository(
                            seededCards =
                                listOf(
                                    SwipeCardRecord(
                                        userId = target,
                                        displayName = "Sam",
                                        displayAge = 30,
                                        thumbnailMediaAssetId = null,
                                        showDistance = true,
                                        distanceMeters = 900.0,
                                    ),
                                ),
                        ),
                )

            // No dealbreakers field set — default empty set should not trigger any validation or behavior change.
            val deck = service.queryDeck(viewer, SwipeDeckRequestDto(limit = 5))

            assertEquals(listOf(target.toString()), deck.items.map { it.userId })
        }

    @Test
    fun deckQuerySpendsItsOwnBudgetAndIsRefusedBeforeRankingOnceSpent() =
        runBlocking {
            // SEC-5 (#40): SWIPE_DECK_QUERY, 720 deals an hour per user, like the Grid's GRID_QUERY.
            val viewer = UUID.fromString("00000000-0000-0000-0000-0000000005a1")
            val counters =
                com.pynapli.server.testsupport
                    .CountingRateLimitRepository()
            val repository = InMemorySwipeRepository()
            val service =
                SwipeService(
                    repository,
                    rateLimitService =
                        com.pynapli.server.safety
                            .RateLimitService(counters),
                )
            val key = "pynapli:rate:${com.pynapli.server.safety.RateLimitedAction.SWIPE_DECK_QUERY}:$viewer"
            counters.counts[key] = 719

            service.queryDeck(viewer, SwipeDeckRequestDto(limit = 5))
            val callsBefore = repository.queryDeckCallCount
            val error = assertFailsWith<SwipeException> { service.queryDeck(viewer, SwipeDeckRequestDto(limit = 5)) }

            assertEquals("RATE_LIMITED", error.code)
            assertEquals(callsBefore, repository.queryDeckCallCount, "a refused deal does no ranking")
            assertEquals(721L, counters.counts[key])
        }

    @Test
    fun deckQueryRelaxesNonDealbreakerFiltersWhenResultIsLow() =
        runBlocking {
            // First pass with intents=[dating] returns only 1 card (simulating few matches).
            // Below the low-water-mark of limit/3 = 4 (since limit=12), and intents is NOT
            // a dealbreaker, so SwipeService should retry with intents relaxed.
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000200")
            val firstPassTarget = UUID.fromString("00000000-0000-0000-0000-000000000201")
            val relaxedTarget1 = UUID.fromString("00000000-0000-0000-0000-000000000202")
            val relaxedTarget2 = UUID.fromString("00000000-0000-0000-0000-000000000203")
            val repository =
                InMemorySwipeRepository(
                    cardsByCall =
                        listOf(
                            listOf(swipeCardRecord(firstPassTarget, "Dating One")),
                            listOf(
                                swipeCardRecord(firstPassTarget, "Dating One"),
                                swipeCardRecord(relaxedTarget1, "Relaxed A"),
                                swipeCardRecord(relaxedTarget2, "Relaxed B"),
                            ),
                        ),
                )
            val service = SwipeService(repository)

            val deck =
                service.queryDeck(
                    viewer,
                    SwipeDeckRequestDto(limit = 12, intents = listOf("dating")),
                )

            // S2-3 review S2: the strict pass, then ONE rank over the whole ladder (the looking-for rung,
            // then the radius rung).
            assertEquals(2, repository.queryDeckCallCount)
            assertEquals(listOf(SwipeDeckRelaxation.LOOKING_FOR, SwipeDeckRelaxation.RADIUS), repository.recordedRelaxationKeys[1])
            // The widest rung has intents cleared.
            assertEquals(setOf("dating"), repository.recordedQueryDeckFilters[0].intents)
            assertEquals(emptySet(), repository.recordedQueryDeckFilters[1].intents)
            // First-pass card stays at head; relaxed cards append; duplicates deduped.
            assertEquals(
                listOf(firstPassTarget, relaxedTarget1, relaxedTarget2).map { it.toString() },
                deck.items.map { it.userId },
            )
            // Only the relaxed cards are marked outside the viewer's filters.
            assertEquals(listOf(false, true, true), deck.items.map { it.outsideYourFilters })
        }

    @Test
    fun deckQueryDoesNotRelaxWhenAllFiltersAreDealbreakers() =
        runBlocking {
            // Per FILTERS_SPEC L317-319, distance is relaxable by default (radius widens when
            // recommendations are low). To suppress relaxation entirely, the user must
            // dealbreaker every active filter -- here intents AND distance.
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000205")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000206")
            val repository =
                InMemorySwipeRepository(
                    seededCards = listOf(swipeCardRecord(target, "OnlyMatch")),
                )
            val service = SwipeService(repository)

            val deck =
                service.queryDeck(
                    viewer,
                    SwipeDeckRequestDto(
                        limit = 12,
                        intents = listOf("dating"),
                        dealbreakers = setOf(SwipeDealbreakerKey.INTENTS, SwipeDealbreakerKey.DISTANCE),
                    ),
                )

            assertEquals(1, repository.queryDeckCallCount)
            assertEquals(listOf(target.toString()), deck.items.map { it.userId })
        }

    @Test
    fun deckQueryRelaxesViaRadiusWhenDistanceIsNotDealbreakerEvenIfOtherFiltersAre() =
        runBlocking {
            // intents=[dating] with intents dealbreaker but distance NOT dealbreaker.
            // Spec L317-319: distance is flexible by default; radius widens to fill the deck.
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000207")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000208")
            val repository =
                InMemorySwipeRepository(
                    cardsByCall =
                        listOf(
                            listOf(swipeCardRecord(target, "First")),
                            listOf(swipeCardRecord(target, "First")),
                        ),
                )
            val service = SwipeService(repository)

            service.queryDeck(
                viewer,
                SwipeDeckRequestDto(
                    radiusMeters = 10_000,
                    limit = 12,
                    intents = listOf("dating"),
                    dealbreakers = setOf(SwipeDealbreakerKey.INTENTS),
                ),
            )

            assertEquals(2, repository.queryDeckCallCount)
            // intents was dealbreaker -> preserved on retry
            assertEquals(setOf("dating"), repository.recordedQueryDeckFilters[1].intents)
            // distance not dealbreaker -> radius doubled, then rounded up to its step (L-09)
            assertEquals(10_000, repository.recordedQueryDeckRadii[0])
            assertEquals(25_000, repository.recordedQueryDeckRadii[1])
        }

    @Test
    fun deckQueryDoesNotRelaxWhenResultMeetsThreshold() =
        runBlocking {
            // First pass returns enough cards (above limit/3); no relaxation.
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000210")
            val targets =
                (0 until 6).map { i ->
                    UUID.fromString("00000000-0000-0000-0000-00000000021$i")
                }
            val repository =
                InMemorySwipeRepository(
                    seededCards = targets.mapIndexed { i, id -> swipeCardRecord(id, "Card $i") },
                )
            val service = SwipeService(repository)

            // limit=12 -> threshold = max(12/3, 3) = 4. First pass returns 6, above threshold.
            val deck = service.queryDeck(viewer, SwipeDeckRequestDto(limit = 12, intents = listOf("dating")))

            assertEquals(1, repository.queryDeckCallCount)
            assertEquals(targets.map { it.toString() }, deck.items.map { it.userId })
        }

    @Test
    fun deckQueryPassesShowEveryoneAndAMatchesYouCursorCannotContinueAnEveryoneDeck() =
        runBlocking {
            // S2-4a: older clients send nothing (Matches you); Everyone reaches the repository, and the
            // deck scope tells the two apart.
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000230")
            val targets = (0 until 8).map { UUID.fromString("00000000-0000-0000-0000-00000000024$it") }
            val repository = InMemorySwipeRepository(seededCards = targets.mapIndexed { i, id -> swipeCardRecord(id, "Card $i") })
            val service = SwipeService(repository)

            val matchesYou = service.queryDeck(viewer, SwipeDeckRequestDto(limit = 3))
            assertEquals(listOf(false), repository.recordedShowEveryone)
            val cursor = requireNotNull(matchesYou.nextCursor)
            val error =
                assertFailsWith<SwipeException> {
                    service.queryDeck(viewer, SwipeDeckRequestDto(limit = 3, cursor = cursor, showEveryone = true))
                }
            assertEquals(SwipeDeckTokenCodec.INVALID_CURSOR, error.code)
            service.queryDeck(viewer, SwipeDeckRequestDto(limit = 3, showEveryone = true))
            assertEquals(true, repository.recordedShowEveryone.last())
            // A non-empty page never asks whether Everyone would show more.
            assertFalse(matchesYou.everyoneWouldShowMore)
        }

    @Test
    fun deckQueryEmptyMatchesYouPageProbesEveryoneOnce() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000231")
            val hidden = UUID.fromString("00000000-0000-0000-0000-000000000232")
            // The Matches-you rank (strict, then the ladder) finds nobody; the Everyone probe finds someone.
            val repository =
                InMemorySwipeRepository(
                    cardsByCall = listOf(emptyList(), emptyList(), listOf(swipeCardRecord(hidden, "Everyone only"))),
                )
            val page = SwipeService(repository).queryDeck(viewer, SwipeDeckRequestDto(limit = 12))
            assertTrue(page.items.isEmpty())
            assertTrue(page.everyoneWouldShowMore)
            assertEquals(listOf(false, false, true), repository.recordedShowEveryone)
        }

    @Test
    fun deckQueryRelaxationPreservesDealbreakerFiltersOnRetry() =
        runBlocking {
            // intents=[dating] flexible, age=30 dealbreaker. Relaxation should clear
            // intents on the second call but keep minimumAge=30.
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000215")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000216")
            val repository =
                InMemorySwipeRepository(
                    cardsByCall =
                        listOf(
                            listOf(swipeCardRecord(target, "OnlyMatch")),
                            listOf(swipeCardRecord(target, "OnlyMatch")),
                        ),
                )
            val service = SwipeService(repository)

            service.queryDeck(
                viewer,
                SwipeDeckRequestDto(
                    limit = 12,
                    minimumAge = 30,
                    intents = listOf("dating"),
                    dealbreakers = setOf(SwipeDealbreakerKey.AGE),
                ),
            )

            // S2-3 review S2: the strict pass, then one rank over the ladder (looking-for, radius).
            assertEquals(2, repository.queryDeckCallCount)
            // First call: full filters
            assertEquals(30, repository.recordedQueryDeckFilters[0].minimumAge)
            assertEquals(setOf("dating"), repository.recordedQueryDeckFilters[0].intents)
            // Second (relaxed) call, widest rung: minimumAge preserved (dealbreaker), intents cleared.
            assertEquals(30, repository.recordedQueryDeckFilters[1].minimumAge)
            assertEquals(emptySet(), repository.recordedQueryDeckFilters[1].intents)
        }

    @Test
    fun deckQueryRelaxationWidensRadiusWhenDistanceIsNotDealbreaker() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000220")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000221")
            val repository =
                InMemorySwipeRepository(
                    cardsByCall =
                        listOf(
                            listOf(swipeCardRecord(target, "First")),
                            listOf(swipeCardRecord(target, "First")),
                        ),
                )
            val service = SwipeService(repository)

            service.queryDeck(
                viewer,
                SwipeDeckRequestDto(radiusMeters = 10_000, limit = 12, intents = listOf("dating")),
            )

            // S2-3 review S2: the strict pass, then one rank over the ladder: the looking-for rung (same
            // radius), then the radius rung.
            assertEquals(2, repository.queryDeckCallCount)
            assertEquals(10_000, repository.recordedQueryDeckRadii[0])
            // Distance is not a dealbreaker -> radius doubles (capped at SWIPE_MAX_RADIUS_METERS = 500_000)
            // and is rounded up to its radius step, as the last rung.
            assertEquals(listOf(10_000, 25_000), repository.recordedRelaxationRadii[1])
            assertEquals(25_000, repository.recordedQueryDeckRadii[1])
        }

    @Test
    fun deckQueryAllowsBasicFiltersForFreeUsers() =
        runBlocking {
            // FILTERS_SPEC L432-440: free tier keeps distance, age, singles/linked/everyone,
            // solo/together/social basics, and verified basics. Age (and linkedOnly,
            // relationshipContexts) must NOT trigger ENTITLEMENT_REQUIRED on free tier.
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000160")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000165")
            val service =
                SwipeService(
                    repository =
                        InMemorySwipeRepository(
                            seededCards =
                                listOf(
                                    SwipeCardRecord(
                                        userId = target,
                                        displayName = "Maya",
                                        displayAge = 37,
                                        thumbnailMediaAssetId = null,
                                        showDistance = true,
                                        distanceMeters = 850.0,
                                    ),
                                ),
                        ),
                    subscriptionService = freeSubscriptionService(),
                )

            val deck = service.queryDeck(viewer, SwipeDeckRequestDto(minimumAge = 35))

            assertEquals(listOf(target.toString()), deck.items.map { it.userId })
            // Basic filters are not advanced; do not signal advancedFiltersApplied to clients.
            assertEquals(false, deck.advancedFiltersApplied)
        }

    @Test
    fun deckQueryAcceptsLifestyleAndLogisticsFiltersForFreeAgeVerifiedUsers() =
        runBlocking<Unit> {
            // Founder decision 2 (2026-11-26): every Swipe filter is free. Lifestyle tags only need an
            // age-verified viewer; no plan is asked for, and shipped clients are told nothing is locked.
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000163")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000164")
            val service =
                SwipeService(
                    repository =
                        InMemorySwipeRepository(
                            seededCards =
                                listOf(
                                    SwipeCardRecord(
                                        userId = target,
                                        displayName = "Maya",
                                        displayAge = 37,
                                        thumbnailMediaAssetId = null,
                                        showDistance = true,
                                        distanceMeters = 850.0,
                                    ),
                                ),
                        ),
                    subscriptionService = freeSubscriptionService(),
                    viewerTrustRepository = FixedAgeVerification(verified = true),
                )

            val deck =
                service.queryDeck(
                    viewer,
                    SwipeDeckRequestDto(lifestyleTags = listOf("soft_swap"), logisticsTags = listOf("hosts")),
                )

            assertEquals(listOf(target.toString()), deck.items.map { it.userId })
            assertEquals(true, deck.advancedFiltersAllowed)
            assertEquals(false, deck.advancedFiltersApplied)
        }

    @Test
    fun deckQueryKeepsTheAgeVerificationGateOnLifestyleFilters() =
        runBlocking<Unit> {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000166")
            val service =
                SwipeService(
                    repository = InMemorySwipeRepository(seededCards = emptyList()),
                    subscriptionService = paidSubscriptionService(viewer, SubscriptionTier.SELECT),
                    viewerTrustRepository = FixedAgeVerification(verified = false),
                )

            val error =
                assertFailsWith<SwipeException> {
                    service.queryDeck(viewer, SwipeDeckRequestDto(lifestyleTags = listOf("soft_swap")))
                }
            assertEquals("AGE_VERIFICATION_REQUIRED", error.code)
            // Logistics is not age-gated.
            service.queryDeck(viewer, SwipeDeckRequestDto(logisticsTags = listOf("hosts")))
        }

    @Test
    fun deckQueryAllowsBasicFiltersForPaidUsersWithoutAdvancedFlag() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000161")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000162")
            val service =
                SwipeService(
                    repository =
                        InMemorySwipeRepository(
                            seededCards =
                                listOf(
                                    SwipeCardRecord(
                                        userId = target,
                                        displayName = "Maya",
                                        displayAge = 37,
                                        thumbnailMediaAssetId = null,
                                        showDistance = true,
                                        distanceMeters = 850.0,
                                    ),
                                ),
                        ),
                    subscriptionService = paidSubscriptionService(viewer, SubscriptionTier.SOCIAL),
                )

            val deck = service.queryDeck(viewer, SwipeDeckRequestDto(minimumAge = 35))

            assertEquals(listOf(target.toString()), deck.items.map { it.userId })
            assertEquals(true, deck.advancedFiltersAllowed)
            // Age is a basic filter (FILTERS_SPEC L432-440) so advancedFiltersApplied stays false
            // even for paid tier. The advanced flag should only flip when lifestyle/logistics
            // tags or other gated filters are present (currently exposed via Grid, not Swipe).
            assertEquals(false, deck.advancedFiltersApplied)
        }

    @Test
    fun repeatedDecisionIsRejectedWithoutChangingOriginalAction() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000047")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000048")
            val repository = InMemorySwipeRepository()
            val service = SwipeService(repository)
            service.submitAction(
                viewer,
                swipeActionRequest(viewer, target, SwipeAction.PASS),
            )

            val error =
                assertFailsWith<SwipeException> {
                    service.submitAction(
                        viewer,
                        swipeActionRequest(viewer, target, SwipeAction.LIKE),
                    )
                }

            assertEquals("INVALID_SWIPE_TARGET", error.code)
            assertEquals(SwipeAction.PASS, repository.actionsSnapshot().getValue(viewer to target))
        }

    @Test
    fun deckQueryWithoutLocationFails() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000050")
            val service = SwipeService(InMemorySwipeRepository(viewerHasLocation = false))

            val error =
                assertFailsWith<SwipeException> {
                    service.queryDeck(viewer, SwipeDeckRequestDto())
                }

            assertEquals("LOCATION_REQUIRED", error.code)
        }

    @Test
    fun deckQueryReturnsCardsAtCoercedLimit() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000060")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000061")
            val repository =
                InMemorySwipeRepository(
                    seededCards =
                        listOf(
                            SwipeCardRecord(
                                userId = target,
                                displayName = "Maya",
                                displayAge = 31,
                                thumbnailMediaAssetId = null,
                                showDistance = true,
                                distanceMeters = 850.0,
                            ),
                        ),
                )
            val service = SwipeService(repository)

            val deck = service.queryDeck(viewer, SwipeDeckRequestDto(limit = 5))

            assertEquals(1, deck.items.size)
            assertEquals(target.toString(), deck.items.single().userId)
            assertEquals("1.0 km", deck.items.single().distanceLabel)
            assertEquals(1_000, deck.items.single().distanceMeters)
        }

    @Test
    fun deckQueryTokensAuthorizeReturnedCardAction() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000260")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000261")
            val repository =
                InMemorySwipeRepository(
                    seededCards =
                        listOf(
                            SwipeCardRecord(
                                userId = target,
                                displayName = "Maya",
                                displayAge = 31,
                                thumbnailMediaAssetId = null,
                                showDistance = true,
                                distanceMeters = 850.0,
                            ),
                        ),
                )
            val service = SwipeService(repository)

            val deck = service.queryDeck(viewer, SwipeDeckRequestDto(limit = 5))
            val card = deck.items.single()
            val response =
                service.submitAction(
                    viewer,
                    SwipeActionRequestDto(
                        actionId = UUID.randomUUID().toString(),
                        deckSessionId = deck.deckSessionId,
                        cardToken = card.rankToken,
                        targetUserId = target.toString(),
                        action = SwipeAction.LIKE,
                    ),
                )

            assertTrue(deck.deckSessionId.isNotBlank())
            assertTrue(deck.generatedAt?.isNotBlank() == true)
            assertTrue(card.rankToken.isNotBlank())
            assertTrue(response.recorded)
            assertEquals(SwipeAction.LIKE, repository.actionsSnapshot().getValue(viewer to target))
        }

    @Test
    fun deckQueryCursorContinuesPersistedSessionWithoutDuplicateCards() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000265")
            val targets =
                listOf(
                    UUID.fromString("00000000-0000-0000-0000-000000000266"),
                    UUID.fromString("00000000-0000-0000-0000-000000000267"),
                    UUID.fromString("00000000-0000-0000-0000-000000000268"),
                )
            val repository =
                InMemorySwipeRepository(
                    seededCards =
                        targets.mapIndexed { index, target ->
                            SwipeCardRecord(
                                userId = target,
                                displayName = "Card ${index + 1}",
                                displayAge = 31,
                                thumbnailMediaAssetId = null,
                                showDistance = true,
                                distanceMeters = 800.0 + index,
                            )
                        },
                )
            val service = SwipeService(repository)

            val firstPage = service.queryDeck(viewer, SwipeDeckRequestDto(limit = 2))
            val secondPage = service.queryDeck(viewer, SwipeDeckRequestDto(limit = 2, cursor = firstPage.nextCursor))

            assertEquals(targets.take(2).map { it.toString() }, firstPage.items.map { it.userId })
            assertNotNull(firstPage.nextCursor)
            assertEquals(listOf(targets.last().toString()), secondPage.items.map { it.userId })
            assertNull(secondPage.nextCursor)
            assertEquals(firstPage.deckSessionId, secondPage.deckSessionId)
        }

    @Test
    fun deckQueryPopulatesOnlineFlagFromPresenceService() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000270")
            val onlineTarget = UUID.fromString("00000000-0000-0000-0000-000000000271")
            val offlineTarget = UUID.fromString("00000000-0000-0000-0000-000000000272")
            val repository =
                InMemorySwipeRepository(
                    seededCards =
                        listOf(
                            SwipeCardRecord(
                                userId = onlineTarget,
                                displayName = "Online",
                                displayAge = 30,
                                thumbnailMediaAssetId = null,
                                showDistance = true,
                                distanceMeters = 800.0,
                            ),
                            SwipeCardRecord(
                                userId = offlineTarget,
                                displayName = "Offline",
                                displayAge = 32,
                                thumbnailMediaAssetId = null,
                                showDistance = true,
                                distanceMeters = 1200.0,
                            ),
                        ),
                )
            val presenceService = PresenceService(StaticPresenceRepository(setOf(onlineTarget)))
            val service = SwipeService(repository, presenceService = presenceService)

            val deck = service.queryDeck(viewer, SwipeDeckRequestDto(limit = 5))

            val byTarget = deck.items.associateBy { it.userId }
            assertTrue(byTarget.getValue(onlineTarget.toString()).online)
            assertEquals(false, byTarget.getValue(offlineTarget.toString()).online)
        }

    @Test
    fun deckQueryPopulatesLinkedPartnerOnlineFromPresenceService() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000280")
            val targetWithOnlinePartner = UUID.fromString("00000000-0000-0000-0000-000000000281")
            val onlinePartner = UUID.fromString("00000000-0000-0000-0000-000000000282")
            val targetWithOfflinePartner = UUID.fromString("00000000-0000-0000-0000-000000000283")
            val offlinePartner = UUID.fromString("00000000-0000-0000-0000-000000000284")
            val repository =
                InMemorySwipeRepository(
                    seededCards =
                        listOf(
                            SwipeCardRecord(
                                userId = targetWithOnlinePartner,
                                displayName = "Alex",
                                displayAge = 30,
                                thumbnailMediaAssetId = null,
                                showDistance = true,
                                distanceMeters = 800.0,
                                linkedPartnerUserId = onlinePartner,
                                linkedPartnerDisplayName = "Jamie",
                            ),
                            SwipeCardRecord(
                                userId = targetWithOfflinePartner,
                                displayName = "Sam",
                                displayAge = 32,
                                thumbnailMediaAssetId = null,
                                showDistance = true,
                                distanceMeters = 1100.0,
                                linkedPartnerUserId = offlinePartner,
                                linkedPartnerDisplayName = "Noa",
                            ),
                        ),
                )
            val presenceService = PresenceService(StaticPresenceRepository(setOf(onlinePartner)))
            val service = SwipeService(repository, presenceService = presenceService)

            val deck = service.queryDeck(viewer, SwipeDeckRequestDto(limit = 5))

            val byTarget = deck.items.associateBy { it.userId }
            val firstCard = byTarget.getValue(targetWithOnlinePartner.toString())
            val secondCard = byTarget.getValue(targetWithOfflinePartner.toString())
            assertEquals(false, firstCard.online)
            assertEquals(true, firstCard.linkedPartner?.online)
            assertEquals(false, secondCard.online)
            assertEquals(false, secondCard.linkedPartner?.online)
        }

    @Test
    fun deckDotsGoThroughTheSwipePresenceGate() =
        runBlocking {
            // S2-7: an online partner the Swipe deck could not show (hidden while travelling, off Swipe)
            // reads offline on the dealt card; the card owner, admitted by the gate, reads online.
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000290")
            val owner = UUID.fromString("00000000-0000-0000-0000-000000000291")
            val hiddenPartner = UUID.fromString("00000000-0000-0000-0000-000000000292")
            val repository =
                InMemorySwipeRepository(
                    seededCards =
                        listOf(
                            SwipeCardRecord(
                                userId = owner,
                                displayName = "Alex",
                                displayAge = 30,
                                thumbnailMediaAssetId = null,
                                showDistance = true,
                                distanceMeters = 800.0,
                                linkedPartnerUserId = hiddenPartner,
                                linkedPartnerDisplayName = "Jamie",
                            ),
                        ),
                )
            val service =
                SwipeService(
                    repository,
                    presenceService = PresenceService(StaticPresenceRepository(setOf(owner, hiddenPartner))),
                    presenceVisibility =
                        com.pynapli.server.presence
                            .PresenceVisibility { it != hiddenPartner },
                )

            val card = service.queryDeck(viewer, SwipeDeckRequestDto(limit = 5)).items.single()

            assertEquals(true, card.online)
            assertEquals(false, card.linkedPartner?.online)
        }

    @Test
    fun deckQueryPropagatesVerifiedFlag() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000320")
            val verifiedTarget = UUID.fromString("00000000-0000-0000-0000-000000000321")
            val unverifiedTarget = UUID.fromString("00000000-0000-0000-0000-000000000322")
            val service =
                SwipeService(
                    repository =
                        InMemorySwipeRepository(
                            seededCards =
                                listOf(
                                    SwipeCardRecord(
                                        userId = verifiedTarget,
                                        displayName = "Verified",
                                        displayAge = 30,
                                        thumbnailMediaAssetId = null,
                                        showDistance = true,
                                        distanceMeters = 800.0,
                                        verified = true,
                                    ),
                                    SwipeCardRecord(
                                        userId = unverifiedTarget,
                                        displayName = "Unverified",
                                        displayAge = 32,
                                        thumbnailMediaAssetId = null,
                                        showDistance = true,
                                        distanceMeters = 1100.0,
                                        verified = false,
                                    ),
                                ),
                        ),
                )

            val deck = service.queryDeck(viewer, SwipeDeckRequestDto(limit = 5))

            val byTarget = deck.items.associateBy { it.userId }
            assertEquals(true, byTarget.getValue(verifiedTarget.toString()).verified)
            assertEquals(false, byTarget.getValue(unverifiedTarget.toString()).verified)
        }

    @Test
    fun deckQueryHydratesPhotoCarouselUrls() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000310")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000311")
            val first = UUID.fromString("00000000-0000-0000-0000-000000000411")
            val second = UUID.fromString("00000000-0000-0000-0000-000000000412")
            val third = UUID.fromString("00000000-0000-0000-0000-000000000413")
            val service =
                SwipeService(
                    repository =
                        InMemorySwipeRepository(
                            seededCards =
                                listOf(
                                    SwipeCardRecord(
                                        userId = target,
                                        displayName = "Maya",
                                        displayAge = 31,
                                        thumbnailMediaAssetId = first,
                                        showDistance = true,
                                        distanceMeters = 800.0,
                                        thumbnailMediaAssetIds = listOf(first, second, third),
                                    ),
                                ),
                        ),
                    mediaAssetUrlResolver = StaticMediaAssetUrlResolver(),
                )

            val deck = service.queryDeck(viewer, SwipeDeckRequestDto(limit = 5))

            val card = deck.items.single()
            assertEquals("https://media.example/$first", card.photoUrl)
            assertEquals(
                listOf(
                    "https://media.example/$first",
                    "https://media.example/$second",
                    "https://media.example/$third",
                ),
                card.photoUrls,
            )
        }

    @Test
    fun deckQueryFallsBackToCoverThumbnailWhenCarouselArrayEmpty() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000314")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000315")
            val cover = UUID.fromString("00000000-0000-0000-0000-000000000415")
            val service =
                SwipeService(
                    repository =
                        InMemorySwipeRepository(
                            seededCards =
                                listOf(
                                    SwipeCardRecord(
                                        userId = target,
                                        displayName = "Sam",
                                        displayAge = 30,
                                        thumbnailMediaAssetId = cover,
                                        showDistance = true,
                                        distanceMeters = 1000.0,
                                    ),
                                ),
                        ),
                    mediaAssetUrlResolver = StaticMediaAssetUrlResolver(),
                )

            val deck = service.queryDeck(viewer, SwipeDeckRequestDto(limit = 5))

            val card = deck.items.single()
            assertEquals("https://media.example/$cover", card.photoUrl)
            assertEquals(listOf("https://media.example/$cover"), card.photoUrls)
        }

    @Test
    fun deckQueryCapsBioAndCarriesTheStructuredTagsNotTheLegacyList() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000290")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000291")
            val longBio = "x".repeat(200)
            val repository =
                InMemorySwipeRepository(
                    seededCards =
                        listOf(
                            SwipeCardRecord(
                                userId = target,
                                displayName = "Maya",
                                displayAge = 31,
                                thumbnailMediaAssetId = null,
                                showDistance = true,
                                distanceMeters = 800.0,
                                bio = "  $longBio  ",
                                lifestyleTags = listOf("soft_swap"),
                                experienceLevel = "experienced",
                                logisticsTags = listOf("can_host"),
                                intents = listOf("dates"),
                            ),
                        ),
                )
            val service = SwipeService(repository)

            val deck = service.queryDeck(viewer, SwipeDeckRequestDto(limit = 5))

            val card = deck.items.single()
            val expectedBio = "x".repeat(120)
            assertEquals(expectedBio, card.shortBio)
            // S2-4b: the structured tags as hydrated; the legacy display list is no longer sent.
            assertEquals(listOf("soft_swap"), card.lifestyleTags)
            assertEquals("experienced", card.experienceLevel)
            assertEquals(listOf("can_host"), card.logisticsTags)
            assertEquals(listOf("dates"), card.intents)
            assertEquals(emptyList(), card.tags)
        }

    @Test
    fun deckQueryDropsBlankBioAndTagsByDefault() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000293")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000294")
            val repository =
                InMemorySwipeRepository(
                    seededCards =
                        listOf(
                            SwipeCardRecord(
                                userId = target,
                                displayName = "Sam",
                                displayAge = 30,
                                thumbnailMediaAssetId = null,
                                showDistance = true,
                                distanceMeters = 900.0,
                                bio = "   ",
                            ),
                        ),
                )
            val service = SwipeService(repository)

            val deck = service.queryDeck(viewer, SwipeDeckRequestDto(limit = 5))

            val card = deck.items.single()
            assertNull(card.shortBio)
            assertEquals(emptyList(), card.tags)
            assertEquals(emptyList(), card.lifestyleTags)
            assertNull(card.experienceLevel)
        }

    @Test
    fun deckQueryDefaultsOnlineFalseWhenPresenceServiceMissing() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000275")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000276")
            val repository =
                InMemorySwipeRepository(
                    seededCards =
                        listOf(
                            SwipeCardRecord(
                                userId = target,
                                displayName = "Maya",
                                displayAge = 31,
                                thumbnailMediaAssetId = null,
                                showDistance = true,
                                distanceMeters = 900.0,
                            ),
                        ),
                )
            val service = SwipeService(repository)

            val deck = service.queryDeck(viewer, SwipeDeckRequestDto(limit = 5))

            assertEquals(false, deck.items.single().online)
        }

    @Test
    fun deckQueryIncludesLinkedPartnerMiniWhenProjected() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000062")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000063")
            val partner = UUID.fromString("00000000-0000-0000-0000-000000000064")
            val partnerMediaAssetId = UUID.fromString("00000000-0000-0000-0000-000000000164")
            val service =
                SwipeService(
                    repository =
                        InMemorySwipeRepository(
                            seededCards =
                                listOf(
                                    SwipeCardRecord(
                                        userId = target,
                                        displayName = "Maya",
                                        displayAge = 31,
                                        thumbnailMediaAssetId = null,
                                        showDistance = true,
                                        distanceMeters = 850.0,
                                        linkedPartnerUserId = partner,
                                        linkedPartnerDisplayName = "Noa",
                                        linkedPartnerThumbnailMediaAssetId = partnerMediaAssetId,
                                    ),
                                ),
                        ),
                    mediaAssetUrlResolver = StaticMediaAssetUrlResolver(),
                )

            val deck = service.queryDeck(viewer, SwipeDeckRequestDto(limit = 5))

            val linkedPartner = deck.items.single().linkedPartner
            assertEquals(partner.toString(), linkedPartner?.userId)
            assertEquals("Noa", linkedPartner?.displayName)
            assertEquals("https://media.example/$partnerMediaAssetId", linkedPartner?.thumbnailUrl)
        }

    @Test
    fun rewindRequiresPaidEntitlement() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000273")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000274")
            val repository =
                InMemorySwipeRepository(
                    seededCards =
                        listOf(
                            SwipeCardRecord(
                                userId = target,
                                displayName = "Maya",
                                displayAge = 31,
                                thumbnailMediaAssetId = null,
                                showDistance = true,
                                distanceMeters = 850.0,
                            ),
                        ),
                )
            val service =
                SwipeService(
                    repository = repository,
                    subscriptionService = freeSubscriptionService(),
                )
            val deck = service.queryDeck(viewer, SwipeDeckRequestDto(limit = 5))
            service.submitAction(
                viewer,
                SwipeActionRequestDto(
                    actionId = UUID.randomUUID().toString(),
                    deckSessionId = deck.deckSessionId,
                    cardToken = deck.items.single().rankToken,
                    targetUserId = target.toString(),
                    action = SwipeAction.PASS,
                ),
            )

            val error =
                assertFailsWith<SwipeException> {
                    service.rewind(viewer)
                }

            assertEquals("ENTITLEMENT_REQUIRED", error.code)
            assertEquals(SwipeAction.PASS, repository.actionsSnapshot().getValue(viewer to target))
        }

    @Test
    fun paidRewindRestoresLatestEligibleCardWithFreshToken() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000275")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000276")
            val repository =
                InMemorySwipeRepository(
                    seededCards =
                        listOf(
                            SwipeCardRecord(
                                userId = target,
                                displayName = "Maya",
                                displayAge = 31,
                                thumbnailMediaAssetId = null,
                                showDistance = true,
                                distanceMeters = 850.0,
                            ),
                        ),
                )
            val service =
                SwipeService(
                    repository = repository,
                    subscriptionService = paidSubscriptionService(viewer, SubscriptionTier.SOCIAL),
                )
            val deck = service.queryDeck(viewer, SwipeDeckRequestDto(limit = 5))
            service.submitAction(
                viewer,
                SwipeActionRequestDto(
                    actionId = UUID.randomUUID().toString(),
                    deckSessionId = deck.deckSessionId,
                    cardToken = deck.items.single().rankToken,
                    targetUserId = target.toString(),
                    action = SwipeAction.PASS,
                ),
            )

            val rewind = service.rewind(viewer)
            val restoredCard = assertNotNull(rewind.card)
            val replay =
                service.submitAction(
                    viewer,
                    SwipeActionRequestDto(
                        actionId = UUID.randomUUID().toString(),
                        deckSessionId = rewind.deckSessionId,
                        cardToken = restoredCard.rankToken,
                        targetUserId = target.toString(),
                        action = SwipeAction.LIKE,
                    ),
                )

            assertTrue(rewind.rewound)
            assertEquals(target.toString(), restoredCard.userId)
            assertTrue(rewind.deckSessionId.isNotBlank())
            assertTrue(restoredCard.rankToken.isNotBlank())
            assertTrue(replay.recorded)
            assertEquals(SwipeAction.LIKE, repository.actionsSnapshot().getValue(viewer to target))
        }

    @Test
    fun paidRewindOfPineappleLikeRefundsConsumedInventoryRow() =
        runBlocking {
            // SWIPE_IMPLEMENTATION_SPEC L716: Pineapple Like inventory-safe rewind. The
            // submit consumes one `premium_inventory` row and the rewind must refund the
            // exact row atomically — otherwise the user pays for a Pineapple Like they
            // chose to take back.
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000301")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000302")
            val repository =
                InMemorySwipeRepository(
                    seededCards =
                        listOf(
                            SwipeCardRecord(
                                userId = target,
                                displayName = "Maya",
                                displayAge = 31,
                                thumbnailMediaAssetId = null,
                                showDistance = true,
                                distanceMeters = 850.0,
                            ),
                        ),
                    inventory = mapOf((viewer to "pineapple_like") to 1),
                )
            val service =
                SwipeService(
                    repository = repository,
                    subscriptionService =
                        paidSubscriptionService(
                            viewer,
                            SubscriptionTier.SELECT,
                        ),
                )
            val deck = service.queryDeck(viewer, SwipeDeckRequestDto(limit = 5))
            service.submitAction(
                viewer,
                SwipeActionRequestDto(
                    actionId = UUID.randomUUID().toString(),
                    deckSessionId = deck.deckSessionId,
                    cardToken = deck.items.single().rankToken,
                    targetUserId = target.toString(),
                    action = SwipeAction.PINEAPPLE_LIKE,
                ),
            )
            // After consume the action carries the inventory id that backed it.
            val consumedInventoryId = repository.consumedInventoryIds.values.single()
            assertTrue(repository.refundedInventoryIds.isEmpty(), "Refund must not fire on submit")

            val rewind = service.rewind(viewer)

            assertTrue(rewind.rewound, "Pineapple Like must be rewindable post-D-phase")
            val restoredCard = assertNotNull(rewind.card)
            assertEquals(target.toString(), restoredCard.userId)
            assertEquals(
                listOf(consumedInventoryId),
                repository.refundedInventoryIds,
                "Rewind must refund the exact premium_inventory row decremented at submit",
            )
        }

    @Test
    fun rewoundActionIdRetryDoesNotReapplyDecision() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000277")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000278")
            val actionId = UUID.fromString("00000000-0000-0000-0000-000000000279")
            val repository =
                InMemorySwipeRepository(
                    seededCards =
                        listOf(
                            SwipeCardRecord(
                                userId = target,
                                displayName = "Maya",
                                displayAge = 31,
                                thumbnailMediaAssetId = null,
                                showDistance = true,
                                distanceMeters = 850.0,
                            ),
                        ),
                )
            val service =
                SwipeService(
                    repository = repository,
                    subscriptionService = paidSubscriptionService(viewer, SubscriptionTier.SELECT),
                )
            val deck = service.queryDeck(viewer, SwipeDeckRequestDto(limit = 5))
            val request =
                SwipeActionRequestDto(
                    actionId = actionId.toString(),
                    deckSessionId = deck.deckSessionId,
                    cardToken = deck.items.single().rankToken,
                    targetUserId = target.toString(),
                    action = SwipeAction.PASS,
                )
            service.submitAction(viewer, request)
            service.rewind(viewer)

            val retry = service.submitAction(viewer, request)

            assertEquals(false, retry.recorded)
            assertEquals(emptyMap(), repository.actionsSnapshot())
        }

    @Test
    fun matchedActionCannotBeRewound() =
        runBlocking {
            val viewer = UUID.fromString("00000000-0000-0000-0000-000000000280")
            val target = UUID.fromString("00000000-0000-0000-0000-000000000281")
            val repository =
                InMemorySwipeRepository(
                    seededCards =
                        listOf(
                            SwipeCardRecord(
                                userId = target,
                                displayName = "Maya",
                                displayAge = 31,
                                thumbnailMediaAssetId = null,
                                showDistance = true,
                                distanceMeters = 850.0,
                            ),
                        ),
                )
            val service =
                SwipeService(
                    repository = repository,
                    subscriptionService = paidSubscriptionService(viewer, SubscriptionTier.SOCIAL),
                )

            service.submitAction(target, swipeActionRequest(target, viewer, SwipeAction.LIKE))
            val deck = service.queryDeck(viewer, SwipeDeckRequestDto(limit = 5))
            service.submitAction(
                viewer,
                SwipeActionRequestDto(
                    actionId = UUID.randomUUID().toString(),
                    deckSessionId = deck.deckSessionId,
                    cardToken = deck.items.single().rankToken,
                    targetUserId = target.toString(),
                    action = SwipeAction.LIKE,
                ),
            )

            val rewind = service.rewind(viewer)

            assertEquals(false, rewind.rewound)
            assertEquals(SwipeAction.LIKE, repository.actionsSnapshot().getValue(viewer to target))
        }
}

private fun swipeCardRecord(
    userId: UUID,
    displayName: String,
    displayAge: Int? = 30,
    distanceMeters: Double = 1_000.0,
): SwipeCardRecord =
    SwipeCardRecord(
        userId = userId,
        displayName = displayName,
        displayAge = displayAge,
        thumbnailMediaAssetId = null,
        showDistance = true,
        distanceMeters = distanceMeters,
    )

private fun swipeActionRequest(
    viewerUserId: UUID,
    targetUserId: UUID,
    action: String,
    noteText: String? = null,
    actionId: UUID = UUID.randomUUID(),
    issuedAt: Instant = Instant.now(),
    deckTokenCodec: SwipeDeckTokenCodec = SwipeDeckTokenCodec(),
): SwipeActionRequestDto {
    val scopeHash =
        SwipeDeckTokenCodec.deckScopeHash(
            viewerUserId = viewerUserId,
            radiusMeters = 100_000,
            limit = 60,
            filters = DiscoveryFilters(),
        )
    val deckSession =
        deckTokenCodec.issueDeckSession(
            viewerUserId = viewerUserId,
            scopeHash = scopeHash,
            now = issuedAt,
        )
    return SwipeActionRequestDto(
        actionId = actionId.toString(),
        deckSessionId = deckSession.deckSessionId,
        cardToken =
            deckTokenCodec.issueCardToken(
                deckSessionId = deckSession.deckSessionId,
                viewerUserId = viewerUserId,
                targetUserId = targetUserId,
                scopeHash = scopeHash,
                generatedAt = deckSession.generatedAt,
                expiresAt = deckSession.expiresAt,
                position = 0,
            ),
        targetUserId = targetUserId.toString(),
        action = action,
        noteText = noteText,
    )
}

private class InMemorySwipeRepository(
    private val viewerHasLocation: Boolean = true,
    private val seededCards: List<SwipeCardRecord> = emptyList(),
    private val ineligibleTargets: Set<Pair<UUID, UUID>> = emptySet(),
    seededMatches: List<MatchRecord> = emptyList(),
    // B3 testability: per-call card overrides for verifying relaxation behavior.
    // When set, queryDeck returns cardsByCall[callIndex] instead of seededCards on
    // that call (callIndex starts at 0). Falls back to seededCards when null or
    // when callIndex >= cardsByCall.size.
    private val cardsByCall: List<List<SwipeCardRecord>>? = null,
    // Paid inventory the actor can spend on a dealt-card swipe, keyed by (user, inventory type).
    // Production spends it inside the record transaction (JdbcSwipeActionSql), so the fake does too.
    inventory: Map<Pair<UUID, String>, Int> = emptyMap(),
    // Recipients who turned "Allow notes with Pineapple Likes" off.
    private val notesOffTargets: Set<UUID> = emptySet(),
) : SwipeRepository {
    private val actions = mutableMapOf<Pair<UUID, UUID>, String>()
    private val inventoryLeft = inventory.toMutableMap()
    private val actionRecords = mutableMapOf<UUID, SwipeActionRecord>()
    private val actionOrder = mutableListOf<UUID>()
    val consumedInventoryIds = mutableMapOf<UUID, UUID>()
    val refundedInventoryIds = mutableListOf<UUID>()
    val travelLocationIds = mutableMapOf<UUID, UUID>()
    private val matches = seededMatches.toMutableList()
    private val now = Instant.parse("2026-04-28T18:00:00Z")
    val recordedQueryDeckFilters = mutableListOf<DiscoveryFilters>()
    val recordedQueryDeckRadii = mutableListOf<Int>()

    // S2-4a: the Everyone switch of each queryDeck call.
    val recordedShowEveryone = mutableListOf<Boolean>()

    // S2-3 review S2: the ladder of each call (empty for a strict pass); filters and radii above are the
    // widest rung's.
    val recordedRelaxationKeys = mutableListOf<List<String>>()
    val recordedRelaxationRadii = mutableListOf<List<Int>>()
    var queryDeckCallCount = 0
        private set

    override suspend fun queryDeck(
        viewerUserId: UUID,
        radiusMeters: Int,
        limit: Int,
        filters: DiscoveryFilters,
        excludedTargetUserIds: Set<UUID>,
        hiddenFromViewerIds: Set<UUID>,
        coViewerUserId: UUID?,
        browseCenter: com.pynapli.server.location.BrowseCenter?,
        rotationDay: java.time.LocalDate?,
        relaxation: List<SwipeRelaxationStep>,
        candidateUserIds: Set<UUID>?,
        orderWindow: Int,
        expectedCellKey: String?,
        showEveryone: Boolean,
        likerPartnerHidesFrom: Set<UUID>,
    ): SwipeDeckResult {
        recordedShowEveryone += showEveryone
        recordedQueryDeckFilters += relaxation.lastOrNull()?.filters ?: filters
        recordedQueryDeckRadii += relaxation.lastOrNull()?.radiusMeters ?: radiusMeters
        recordedRelaxationKeys += relaxation.map { it.key }
        recordedRelaxationRadii += relaxation.map { it.radiusMeters }
        val callIndex = queryDeckCallCount
        queryDeckCallCount += 1
        if (!viewerHasLocation) return SwipeDeckResult(viewerHadLocation = false, cards = emptyList())
        val source = cardsByCall?.getOrNull(callIndex) ?: seededCards
        return SwipeDeckResult(
            viewerHadLocation = true,
            cards =
                source
                    .filterNot { it.userId in excludedTargetUserIds }
                    .filterNot { viewerUserId to it.userId in actions }
                    .take(limit),
        )
    }

    private val deckSessions = mutableMapOf<UUID, SwipeDeckSessionRecord>()
    private val deckCards = mutableListOf<SwipeDeckSessionCardRecord>()
    private val actionedDeckCards = mutableSetOf<Pair<UUID, String>>()

    override suspend fun upsertDeckSession(
        session: SwipeDeckSessionRecord,
        cards: List<SwipeDeckSessionCardRecord>,
    ) {
        deckSessions[session.sessionId] = session
        for (card in cards) {
            if (deckCards.none { it.sessionId == card.sessionId && it.targetUserId == card.targetUserId }) {
                deckCards += card
            }
        }
    }

    override suspend fun findDeckSession(
        sessionId: UUID,
        viewerUserId: UUID,
    ): SwipeDeckSessionRecord? = deckSessions[sessionId]?.takeIf { it.viewerUserId == viewerUserId }

    override suspend fun listDeckSessionTargetIds(sessionId: UUID): Set<UUID> = deckCards.filter { it.sessionId == sessionId }.mapTo(mutableSetOf()) { it.targetUserId }

    override suspend fun isDeckCardActionable(
        sessionId: UUID,
        cardTokenHash: String,
        viewerUserId: UUID,
        targetUserId: UUID,
        now: Instant,
    ): Boolean {
        if (deckSessions.isEmpty()) return true
        val session = deckSessions[sessionId] ?: return false
        return session.viewerUserId == viewerUserId &&
            session.generatedAt.isAfter(now.minus(SwipeDeckTokenCodec.ACTION_ACCEPTANCE_WINDOW)) &&
            sessionId to cardTokenHash !in actionedDeckCards &&
            deckCards.any {
                it.sessionId == sessionId &&
                    it.viewerUserId == viewerUserId &&
                    it.targetUserId == targetUserId &&
                    it.cardTokenHash == cardTokenHash
            }
    }

    override suspend fun markDeckCardActionRecorded(
        sessionId: UUID,
        cardTokenHash: String,
        targetUserId: UUID,
        action: String,
        now: Instant,
    ) {
        actionedDeckCards += sessionId to cardTokenHash
    }

    // S2-6a: actor -> (window start, likes used).
    private val likeWindows = mutableMapOf<UUID, Pair<Instant, Int>>()

    override suspend fun findLikeAllowance(
        actorUserId: UUID,
        cap: SwipeLikeCap,
        now: Instant,
    ): SwipeLikeAllowance {
        val window = likeWindows[actorUserId]?.takeIf { it.first.plus(cap.window).isAfter(now) }
        return if (window == null) {
            SwipeLikeAllowance(remaining = cap.limit)
        } else {
            SwipeLikeAllowance(remaining = (cap.limit - window.second).coerceAtLeast(0))
        }
    }

    fun inventoryRemaining(
        userId: UUID,
        inventoryType: String,
    ): Int = inventoryLeft[userId to inventoryType] ?: 0

    override suspend fun recordSwipeActionAndMarkCard(
        actionId: UUID,
        actorUserId: UUID,
        targetUserId: UUID,
        action: String,
        sessionId: UUID,
        cardTokenHash: String,
        now: Instant,
        noteText: String?,
        travelLocationId: UUID?,
        spendInventory: SwipeInventorySpend?,
        includedAllowance: IncludedAllowance?,
        matchIdFactory: () -> UUID,
        requireMatch: Boolean,
        likeCap: SwipeLikeCap?,
    ): SwipeActionResult {
        // No reach policy is wired over this fake, so nothing asks for a like that must match.
        require(!requireMatch) { "This fake can't record a like on condition that it matches" }
        // S2-6a: the like cap, kept the way the database keeps it (count only a like that lands).
        if (likeCap != null && action == SwipeAction.LIKE) {
            if (findLikeAllowance(actorUserId, likeCap, now).remaining <= 0) {
                return SwipeActionResult(recorded = false, match = null, newlyRecorded = false, likeCapReached = true)
            }
            val result =
                recordSwipeAction(
                    actionId = actionId,
                    actorUserId = actorUserId,
                    targetUserId = targetUserId,
                    action = action,
                    noteText = noteText,
                    consumedInventoryId = null,
                    travelLocationId = travelLocationId,
                    matchIdFactory = matchIdFactory,
                )
            if (result.newlyRecorded) {
                val window = likeWindows[actorUserId]?.takeIf { it.first.plus(likeCap.window).isAfter(now) }
                likeWindows[actorUserId] = (window?.first ?: now) to ((window?.second ?: 0) + 1)
            }
            if (result.recorded) markDeckCardActionRecorded(sessionId, cardTokenHash, targetUserId, action, now)
            return result
        }
        var spentInventoryId: UUID? = null
        if (spendInventory != null) {
            actionRecords[actionId]?.takeIf { it.actorUserId == actorUserId }?.let { existing ->
                return SwipeActionResult(
                    recorded = existing.rewoundAt == null,
                    match = findMatch(existing.actorUserId, existing.targetUserId),
                    newlyRecorded = false,
                )
            }
            val key = actorUserId to spendInventory.inventoryType
            val available = inventoryLeft[key] ?: 0
            if (available <= 0) {
                return SwipeActionResult(recorded = false, match = null, newlyRecorded = false, inventoryUnavailable = true)
            }
            if (actorUserId to targetUserId in actions) {
                return SwipeActionResult(recorded = false, match = null, newlyRecorded = false)
            }
            inventoryLeft[key] = available - 1
            if (spendInventory.storesInventoryId) spentInventoryId = UUID.randomUUID()
        }
        val result =
            recordSwipeAction(
                actionId = actionId,
                actorUserId = actorUserId,
                targetUserId = targetUserId,
                action = action,
                noteText = noteText,
                consumedInventoryId = spentInventoryId,
                travelLocationId = travelLocationId,
                matchIdFactory = matchIdFactory,
            )
        if (result.recorded) markDeckCardActionRecorded(sessionId, cardTokenHash, targetUserId, action, now)
        return result
    }

    override suspend fun isActionTargetEligible(
        viewerUserId: UUID,
        targetUserId: UUID,
        radiusMeters: Int,
    ): Boolean =
        viewerUserId to targetUserId !in ineligibleTargets &&
            viewerUserId to targetUserId !in actions

    override suspend fun targetAcceptsPineappleLikeNotes(targetUserId: UUID): Boolean = targetUserId !in notesOffTargets

    fun noteFor(
        actorUserId: UUID,
        targetUserId: UUID,
    ): String? =
        actionRecords.values
            .firstOrNull { it.actorUserId == actorUserId && it.targetUserId == targetUserId && it.rewoundAt == null }
            ?.noteText

    override suspend fun findSwipeActionById(
        actionId: UUID,
        actorUserId: UUID,
    ): SwipeActionRecord? {
        val record = actionRecords[actionId]?.takeIf { it.actorUserId == actorUserId } ?: return null
        return record.copy(match = findMatch(record.actorUserId, record.targetUserId))
    }

    override suspend fun findLatestRewindableAction(
        viewerUserId: UUID,
        radiusMeters: Int,
        likerPartnerHidesFrom: Set<UUID>,
    ): SwipeRewindCandidateRecord? {
        val record =
            actionOrder
                .asReversed()
                .asSequence()
                .mapNotNull { actionRecords[it] }
                .firstOrNull { record ->
                    record.actorUserId == viewerUserId &&
                        record.rewoundAt == null &&
                        record.action in REWINDABLE_ACTIONS &&
                        findMatch(record.actorUserId, record.targetUserId) == null
                } ?: return null
        val card =
            seededCards.firstOrNull { it.userId == record.targetUserId } ?: SwipeCardRecord(
                userId = record.targetUserId,
                displayName = "Pynapli User",
                displayAge = null,
                thumbnailMediaAssetId = null,
                showDistance = true,
                distanceMeters = 1_000.0,
            )
        return SwipeRewindCandidateRecord(
            actionId = record.actionId,
            targetUserId = record.targetUserId,
            action = record.action,
            card = card,
            consumedInventoryId = consumedInventoryIds[record.actionId],
        )
    }

    override suspend fun recordSwipeAction(
        actionId: UUID,
        actorUserId: UUID,
        targetUserId: UUID,
        action: String,
        noteText: String?,
        consumedInventoryId: UUID?,
        travelLocationId: UUID?,
        matchIdFactory: () -> UUID,
    ): SwipeActionResult {
        actionRecords[actionId]?.takeIf { it.actorUserId == actorUserId }?.let { existing ->
            return SwipeActionResult(
                recorded = true,
                match = findMatch(existing.actorUserId, existing.targetUserId),
                newlyRecorded = false,
            )
        }
        if (actorUserId to targetUserId in actions) {
            return SwipeActionResult(recorded = false, match = null, newlyRecorded = false)
        }
        actions[actorUserId to targetUserId] = action
        val match =
            if (action in POSITIVE_ACTIONS && actions[targetUserId to actorUserId] in POSITIVE_ACTIONS) {
                val (a, b) = canonicalPair(actorUserId, targetUserId)
                matches.firstOrNull { it.userA == a && it.userB == b } ?: MatchRecord(
                    matchId = matchIdFactory(),
                    userA = a,
                    userB = b,
                    createdAt = now,
                ).also { matches.add(it) }
            } else {
                null
            }
        actionRecords[actionId] =
            SwipeActionRecord(
                actionId = actionId,
                actorUserId = actorUserId,
                targetUserId = targetUserId,
                action = action,
                noteText = noteText,
                createdAt = now,
                rewoundAt = null,
                match = match,
            )
        if (consumedInventoryId != null) {
            consumedInventoryIds[actionId] = consumedInventoryId
        }
        if (travelLocationId != null) {
            travelLocationIds[actionId] = travelLocationId
        }
        actionOrder += actionId
        return SwipeActionResult(recorded = true, match = match)
    }

    override suspend fun rewindSwipeAction(
        actionId: UUID,
        actorUserId: UUID,
        targetUserId: UUID,
        session: SwipeDeckSessionRecord,
        card: SwipeDeckSessionCardRecord,
        rewoundAt: Instant,
    ): Boolean {
        val record =
            actionRecords[actionId]
                ?.takeIf { it.actorUserId == actorUserId && it.targetUserId == targetUserId }
                ?: return false
        if (record.rewoundAt != null || record.action !in REWINDABLE_ACTIONS) return false
        if (findMatch(actorUserId, targetUserId) != null) return false
        actionRecords[actionId] = record.copy(rewoundAt = rewoundAt)
        actions.remove(actorUserId to targetUserId)
        // Mirror the production path: refund the consumed inventory row atomically
        // with the action rollback. Tests assert on `refundedInventoryIds`.
        consumedInventoryIds[actionId]?.let { refundedInventoryIds += it }
        upsertDeckSession(session, listOf(card))
        return true
    }

    private fun findMatch(
        actorUserId: UUID,
        targetUserId: UUID,
    ): MatchRecord? {
        val (a, b) = canonicalPair(actorUserId, targetUserId)
        return matches.firstOrNull { it.userA == a && it.userB == b }
    }

    fun actionsSnapshot(): Map<Pair<UUID, UUID>, String> = actions.toMap()

    companion object {
        private val POSITIVE_ACTIONS = setOf(SwipeAction.LIKE, SwipeAction.PINEAPPLE_LIKE)
        private val REWINDABLE_ACTIONS =
            setOf(
                SwipeAction.LIKE,
                SwipeAction.PASS,
                SwipeAction.PINEAPPLE_LIKE,
            )
    }
}

private class StaticBlockRepository(
    private val relatedByUser: Map<UUID, Set<UUID>>,
) : BlockRepository {
    override suspend fun block(
        blockerUserId: UUID,
        blockedUserId: UUID,
        reason: String?,
        blockIdFactory: () -> UUID,
    ): BlockRecord = throw UnsupportedOperationException("not used")

    override suspend fun unblock(
        blockerUserId: UUID,
        blockedUserId: UUID,
    ): Boolean = false

    override suspend fun listBlocks(blockerUserId: UUID): List<BlockSummaryRecord> = emptyList()

    override suspend fun isBlockedEitherWay(
        userIdA: UUID,
        userIdB: UUID,
    ): Boolean =
        relatedByUser[userIdA]?.contains(userIdB) == true ||
            relatedByUser[userIdB]?.contains(userIdA) == true

    override suspend fun listBlockedRelatedUserIds(userId: UUID): Set<UUID> = relatedByUser[userId].orEmpty()
}

private fun restrictedRiskPolicy(tier: String = "quarantine"): RiskPolicyService =
    RiskPolicyService { userId ->
        AccountRiskStateRecord(
            userId = userId,
            score = 70,
            tier = tier,
            lastEventAt = Instant.parse("2026-04-28T18:00:00Z"),
            lastReviewedAt = null,
            updatedAt = Instant.parse("2026-04-28T18:00:00Z"),
        )
    }

private class StaticMediaAssetUrlResolver : MediaAssetUrlResolver {
    override fun publicContentUrl(mediaAssetId: UUID): String = "https://media.example/$mediaAssetId"
}

private class RecordingNotificationPublisher : NotificationPublisher {
    val events = mutableListOf<NotificationEventDraft>()

    override suspend fun enqueue(notification: NotificationEventDraft): NotificationOutboxRecord? {
        events += notification
        return null
    }
}

private class RecordingActivityRepository : ActivityRepository {
    val swipeInterests = mutableListOf<Triple<UUID, UUID, String>>()
    val matches = mutableListOf<Triple<UUID, UUID, UUID>>()

    override suspend fun recordProfileView(
        viewerUserId: UUID,
        targetUserId: UUID,
    ): Boolean = true

    override suspend fun recordFlirt(
        senderUserId: UUID,
        targetUserId: UUID,
        source: String?,
    ): Boolean = true

    override suspend fun recordAlbumRequest(
        requesterUserId: UUID,
        targetUserId: UUID,
    ): Boolean = true

    override suspend fun recordSwipeInterest(
        actorUserId: UUID,
        targetUserId: UUID,
        eventType: String,
        metadataJson: String,
    ): Boolean {
        swipeInterests += Triple(actorUserId, targetUserId, eventType)
        return true
    }

    override suspend fun recordMatch(
        recipientUserId: UUID,
        actorUserId: UUID,
        matchId: UUID,
    ): Boolean {
        matches += Triple(recipientUserId, actorUserId, matchId)
        return true
    }

    override suspend fun recordPartnerChatInvite(
        inviterUserId: UUID,
        inviteeUserId: UUID,
        conversationId: UUID,
    ): Boolean = true

    override suspend fun getAlbumRequestEvent(
        recipientUserId: UUID,
        eventId: UUID,
    ): AlbumRequestEventRecord? = null

    override suspend fun listActivity(query: ActivityFeedQuery): List<ActivityEventRecord> = emptyList()

    override suspend fun getActivitySummary(recipientUserId: UUID): ActivitySummaryRecord =
        ActivitySummaryRecord(
            profileViewCount = 0,
            flirtCount = 0,
            likeCount = 0,
            albumRequestCount = 0,
            partnerInviteCount = 0,
            latestBadgeOccurredAt = null,
        )

    override suspend fun markActivityEventsSeen(
        recipientUserId: UUID,
        eventIds: Set<UUID>,
    ): Int = 0

    override suspend fun dismissActivityEvent(
        recipientUserId: UUID,
        eventId: UUID,
    ): Boolean = false
}

private fun freeSubscriptionService(): SubscriptionService = SubscriptionService(StaticSubscriptionRepository())

private fun paidSubscriptionService(
    userId: UUID,
    tier: String,
    pineappleLikes: Int = 0,
): SubscriptionService = SubscriptionService(StaticSubscriptionRepository.paid(userId, tier, pineappleLikes))

private class StaticSubscriptionRepository(
    private val own: Map<UUID, SubscriptionRecord> = emptyMap(),
    pineappleLikes: Map<UUID, Int> = emptyMap(),
) : SubscriptionRepository {
    private val pineappleLikeInventory = pineappleLikes.toMutableMap()

    override suspend fun findBestActiveOwnSubscription(
        userId: UUID,
        now: Instant,
    ): SubscriptionRecord? = own[userId]

    override suspend fun findBestActiveLinkedPartnerSubscription(
        userId: UUID,
        now: Instant,
    ): LinkedPartnerSubscriptionRecord? = null

    override suspend fun findBestActiveStoredEntitlement(
        userId: UUID,
        now: Instant,
    ): StoredEntitlementRecord? = null

    override suspend fun consumePineappleLikeInventory(
        userId: UUID,
        now: Instant,
    ): Boolean {
        val available = pineappleLikeInventory[userId] ?: 0
        if (available <= 0) return false
        pineappleLikeInventory[userId] = available - 1
        return true
    }

    companion object {
        fun paid(
            userId: UUID,
            tier: String,
            pineappleLikes: Int = 0,
        ): StaticSubscriptionRepository =
            StaticSubscriptionRepository(
                own =
                    mapOf(
                        userId to
                            SubscriptionRecord(
                                subscriptionId = UUID.randomUUID(),
                                userId = userId,
                                tier = tier,
                                status = "active",
                                currentPeriodStart = Instant.parse("2026-05-01T00:00:00Z"),
                                currentPeriodEnd = Instant.parse("2026-06-01T00:00:00Z"),
                            ),
                    ),
                pineappleLikes = mapOf(userId to pineappleLikes),
            )
    }
}

private class StaticPresenceRepository(
    private val onlineIds: Set<UUID>,
) : PresenceRepository {
    override suspend fun heartbeat(userId: UUID): PresenceState = PresenceState(online = true, expiresInSeconds = 300)

    override suspend fun onlineUserIds(userIds: Collection<UUID>): Set<UUID> = userIds.filterTo(mutableSetOf()) { it in onlineIds }
}

private class FixedAgeVerification(
    private val verified: Boolean,
) : com.pynapli.server.grid.GridViewerTrustRepository {
    override suspend fun isAgeVerified(userId: UUID): Boolean = verified
}
