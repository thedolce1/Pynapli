package com.pynapli.app.tonight

import com.pynapli.shared.core.result.AppResult
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class FakeTonightRepository(
    var feed: List<TonightFeedItemUi>,
    private val current: TonightSessionUi?,
) : TonightRepository {
    var lastIntent: String? = "<unset>"
    var feedError: com.pynapli.shared.core.result.AppError? = null
    var endedSessionId: String? = null

    override suspend fun loadFeed(
        radiusMeters: Int,
        intent: String?,
    ): AppResult<List<TonightFeedItemUi>> {
        lastIntent = intent
        feedError?.let { return AppResult.Failure(it) }
        return AppResult.Success(if (intent == null) feed else feed.filter { it.intentRaw == intent })
    }

    override suspend fun loadCurrentSession(): AppResult<TonightSessionUi?> = AppResult.Success(current)

    // Filtered feed: records what was sent; a set gate code fails any request with lifestyle filters.
    var lastFilters: TonightFeedFilters? = null
    var lifestyleGateCode: String? = null

    override suspend fun loadFeed(
        radiusMeters: Int,
        intent: String?,
        filters: TonightFeedFilters,
    ): AppResult<List<TonightFeedItemUi>> {
        lastFilters = filters
        val gate = lifestyleGateCode
        if (gate != null && filters.lifestyleTags.isNotEmpty()) {
            return AppResult.Failure(
                com.pynapli.shared.core.result
                    .AppError(gate, "Forbidden"),
            )
        }
        return loadFeed(radiusMeters, intent)
    }

    var photoOptions: List<TonightPhotoOptionUi> = emptyList()

    override suspend fun loadProfilePhotos(): AppResult<List<TonightPhotoOptionUi>> = AppResult.Success(photoOptions)

    var proposed: com.pynapli.shared.network.dto.ProposeTonightSessionRequestDto? = null
    var approvedId: String? = null
    var declinedId: String? = null
    var proposeResult: TonightSessionUi? = null
    var proposeError: com.pynapli.shared.core.result.AppError? = null

    override suspend fun propose(
        request: com.pynapli.shared.network.dto.ProposeTonightSessionRequestDto,
    ): AppResult<TonightSessionUi> {
        proposed = request
        proposeError?.let { return AppResult.Failure(it) }
        return AppResult.Success(proposeResult ?: current!!)
    }

    override suspend fun approve(sessionId: String): AppResult<TonightSessionUi> {
        approvedId = sessionId
        return AppResult.Success(current!!.copy(status = "active"))
    }

    override suspend fun decline(sessionId: String): AppResult<TonightSessionUi> {
        declinedId = sessionId
        return AppResult.Success(current!!.copy(status = "declined"))
    }

    override suspend fun endSession(sessionId: String): AppResult<TonightSessionUi> {
        endedSessionId = sessionId
        return AppResult.Success(current!!)
    }
}

private fun item(
    id: String,
    intent: String,
): TonightFeedItemUi =
    TonightFeedItemUi(
        sessionId = id,
        userId = "user-$id",
        displayName = "User $id",
        thumbnailUrl = null,
        online = true,
        intent = TonightIntent.fromServer(intent),
        intentRaw = intent,
        hostMode = "public_meet_first",
        note = null,
        photoUrl = null,
        distanceLabel = "800 m",
        distanceMeters = 800,
        zoneKey = "10_20",
        linkedPartner = null,
    )

class PlayingTonightStateHolderTest {
    @Test
    fun aResumeRefetchOnlyRunsWhileTheScreenIsShowingAndKeepsTheFeedOnFailure() =
        runTest {
            val repository = FakeTonightRepository(feed = listOf(item("a", "drinks")), current = null)
            val holder = PlayingTonightStateHolder(repository)
            holder.load()

            repository.feed = listOf(item("a", "drinks"), item("b", "drinks"))
            holder.refreshIfOnScreen()
            assertEquals(
                listOf("a"),
                holder.state.value.feedItems
                    .map { it.sessionId },
            )

            holder.isOnScreen = true
            holder.refreshIfOnScreen()
            assertEquals(
                listOf("a", "b"),
                holder.state.value.feedItems
                    .map { it.sessionId },
            )

            repository.feedError =
                com.pynapli.shared.core.result
                    .AppError(code = "NETWORK", message = "Offline")
            holder.refreshIfOnScreen()
            assertEquals(
                listOf("a", "b"),
                holder.state.value.feedItems
                    .map { it.sessionId },
            )
            assertNull(holder.state.value.errorMessage)
        }

    @Test
    fun loadPopulatesFeedAndCurrentSession() =
        runTest {
            val session =
                TonightSessionUi(
                    id = "s1",
                    mode = "solo",
                    intent = TonightIntent.Solo,
                    intentRaw = "solo",
                    hostMode = "hosting",
                    status = "active",
                    expiresAt = "2026-06-03T00:00:00Z",
                )
            val holder =
                PlayingTonightStateHolder(
                    FakeTonightRepository(feed = listOf(item("a", "solo"), item("b", "social")), current = session),
                )

            holder.load()

            val state = holder.state.value
            assertEquals(2, state.feedItems.size)
            assertEquals("s1", state.currentSession?.id)
            assertTrue(!state.isLoading)
        }

    @Test
    fun setIntentFilterReQueriesWithIntent() =
        runTest {
            val repo = FakeTonightRepository(feed = listOf(item("a", "solo"), item("b", "social")), current = null)
            val holder = PlayingTonightStateHolder(repo)
            holder.load()

            holder.setIntentFilter(TonightIntent.Social)

            assertEquals("social", repo.lastIntent)
            assertEquals(TonightIntent.Social, holder.state.value.intentFilter)
            assertEquals(
                listOf("b"),
                holder.state.value.feedItems
                    .map { it.sessionId },
            )
        }

    @Test
    fun endCurrentSessionClearsTheFloater() =
        runTest {
            val session =
                TonightSessionUi(
                    id = "s9",
                    mode = "together",
                    intent = TonightIntent.Together,
                    intentRaw = "together",
                    hostMode = "traveling",
                    status = "active",
                    expiresAt = "2026-06-03T00:00:00Z",
                )
            val repo = FakeTonightRepository(feed = emptyList(), current = session)
            val holder = PlayingTonightStateHolder(repo)
            holder.load()

            holder.endCurrentSession()

            assertEquals("s9", repo.endedSessionId)
            assertNull(holder.state.value.currentSession)
        }

    @Test
    fun proposeSetsCurrentSession() =
        runTest {
            val repo = FakeTonightRepository(feed = emptyList(), current = null)
            repo.proposeResult =
                TonightSessionUi(
                    id = "new",
                    mode = "solo",
                    intent = TonightIntent.Solo,
                    intentRaw = "solo",
                    hostMode = "hosting",
                    status = "active",
                    expiresAt = "2026-06-03T00:00:00Z",
                )
            val holder = PlayingTonightStateHolder(repo)

            holder.propose(
                com.pynapli.shared.network.dto
                    .ProposeTonightSessionRequestDto(mode = "solo", intent = "solo", hostMode = "hosting"),
            )

            assertEquals("solo", repo.proposed?.mode)
            assertEquals(
                "new",
                holder.state.value.currentSession
                    ?.id,
            )
        }

    @Test
    fun declineClearsTheProposedSession() =
        runTest {
            val proposed =
                TonightSessionUi(
                    id = "p1",
                    mode = "together",
                    intent = TonightIntent.Together,
                    intentRaw = "together",
                    hostMode = "hosting",
                    status = "proposed",
                    expiresAt = "2026-06-03T00:00:00Z",
                )
            val repo = FakeTonightRepository(feed = emptyList(), current = proposed)
            val holder = PlayingTonightStateHolder(repo)
            holder.load()

            holder.declineSession()

            assertEquals("p1", repo.declinedId)
            assertNull(holder.state.value.currentSession)
        }

    @Test
    fun loadPopulatesProfilePhotoOptions() =
        runTest {
            val repo = FakeTonightRepository(feed = emptyList(), current = null)
            repo.photoOptions =
                listOf(
                    TonightPhotoOptionUi(assetId = "a1", thumbnailUrl = "https://media.example/a1"),
                    TonightPhotoOptionUi(assetId = "a2", thumbnailUrl = "https://media.example/a2"),
                )
            val holder = PlayingTonightStateHolder(repo)

            holder.load()

            assertEquals(
                listOf("a1", "a2"),
                holder.state.value.photoOptions
                    .map { it.assetId },
            )
        }

    @Test
    fun weeklyLimitSurfacesAnUpgradeMessage() =
        runTest {
            val repo = FakeTonightRepository(feed = emptyList(), current = null)
            repo.proposeError =
                com.pynapli.shared.core.result
                    .AppError("TONIGHT_WEEKLY_LIMIT_REACHED", "limit")
            val holder = PlayingTonightStateHolder(repo)

            holder.propose(
                com.pynapli.shared.network.dto
                    .ProposeTonightSessionRequestDto(mode = "solo", intent = "solo", hostMode = "hosting"),
            )

            assertTrue(
                holder.state.value.errorMessage
                    ?.contains("Upgrade", ignoreCase = true) == true,
            )
            assertNull(holder.state.value.currentSession)
        }

    @Test
    fun feedFiltersAreSentAndAGatedLifestyleFilterIsDroppedNotRetriedForever() =
        runTest {
            val repository = FakeTonightRepository(feed = listOf(item("a", "solo")), current = null)
            val holder = PlayingTonightStateHolder(repository)
            holder.load()

            val boundaries = TonightFeedFilters(boundaryItems = setOf(com.pynapli.app.grid.Boundary.Photos))
            holder.setFeedFilters(boundaries)
            assertEquals(boundaries, repository.lastFilters)
            assertEquals(boundaries, holder.state.value.feedFilters)

            // Not age verified: the server answers 403 AGE_VERIFICATION_REQUIRED (no plan gate since
            // founder decision 2).
            repository.lifestyleGateCode = "AGE_VERIFICATION_REQUIRED"
            holder.setFeedFilters(boundaries.copy(lifestyleTags = setOf(com.pynapli.app.grid.LifestyleTag.SoftSwap)))

            // The gated lifestyle part is dropped (boundaries kept), the reason is shown, and the
            // next refresh succeeds instead of failing on the same filter again.
            assertEquals(boundaries, holder.state.value.feedFilters)
            assertTrue(
                holder.state.value.errorMessage
                    ?.contains("Verify your age") == true,
            )
            holder.refreshSilently()
            assertEquals(boundaries, repository.lastFilters)
        }

    // ---- Tonight T2 ----

    @Test
    fun matchesYouIsTheDefaultAndEveryoneIsSentAndShown() =
        runTest {
            val repository = MatchTonightRepository()
            repository.pages[false] = TonightFeedPageUi(items = emptyList(), viewerPhotoVerified = true, everyoneWouldShowMore = true)
            repository.pages[true] = TonightFeedPageUi(items = listOf(item("a", "solo")))
            val holder = PlayingTonightStateHolder(repository)

            holder.load()
            assertEquals(false, repository.lastShowEveryone)
            assertEquals(false, holder.state.value.showEveryone)
            assertTrue(holder.state.value.everyoneWouldShowMore, "the honest empty state can offer Everyone")
            assertTrue(holder.state.value.viewerPhotoVerified)

            holder.setShowEveryone(true)
            assertEquals(true, repository.lastShowEveryone)
            assertTrue(holder.state.value.showEveryone)
            assertEquals(
                listOf("a"),
                holder.state.value.feedItems
                    .map { it.sessionId },
            )
            assertEquals(false, holder.state.value.everyoneWouldShowMore)

            // Later refreshes keep the viewer's choice.
            holder.refreshSilently()
            assertEquals(true, repository.lastShowEveryone)

            holder.setShowEveryone(false)
            assertEquals(false, repository.lastShowEveryone)
            assertTrue(
                holder.state.value.feedItems
                    .isEmpty(),
            )
        }

    @Test
    fun aPartnerApprovingAPlannedSessionSaysItIsSetForLater() =
        runTest {
            val repository = MatchTonightRepository()
            repository.current = session(status = "proposed")
            val holder = PlayingTonightStateHolder(repository)
            holder.load()

            repository.current = session(status = "scheduled", startsAt = "2026-11-30T22:00:00Z")
            holder.refreshSession()
            assertEquals(
                true,
                holder.state.value.currentSession
                    ?.isScheduled,
            )
            assertEquals("Your partner joined. You're set for later tonight.", holder.state.value.notice)
            assertTrue(holder.shouldWatchPartner(viewerUserId = "owner"))

            repository.current = session(status = "active", startsAt = "2026-11-30T22:00:00Z")
            holder.refreshSession()
            assertEquals("You're live on Playing Tonight.", holder.state.value.notice)
        }

    @Test
    fun aLaterRowCarriesItsStartAndIsLabelledInTheViewersZone() {
        val dto =
            com.pynapli.shared.network.dto.TonightFeedItemDto(
                sessionId = "s1",
                mode = "solo",
                intent = "solo",
                hostMode = "hosting",
                person =
                    com.pynapli.shared.network.dto
                        .TonightFeedPersonDto(userId = "u1", displayName = "Lou"),
                startsAt = "2026-11-30T21:00:00Z",
            )
        val row = dto.toUi()
        assertTrue(row.isLater)
        assertEquals("Later · 21:00", tonightLaterLabel(row.startsAt!!, kotlinx.datetime.TimeZone.UTC))
        assertEquals("Later · 23:30", tonightLaterLabel(row.startsAt!!, kotlinx.datetime.FixedOffsetTimeZone(kotlinx.datetime.UtcOffset(hours = 2, minutes = 30))))
        assertEquals(false, dto.copy(startsAt = null).toUi().isLater)
    }

    @OptIn(kotlin.time.ExperimentalTime::class)
    @Test
    fun startChoicesAreNowThenTheNextFullHours() {
        val now =
            kotlin.time.Instant
                .parse("2026-11-30T20:17:42Z")
                .toEpochMilliseconds()
        val choices = tonightStartChoices(nowMillis = now, zone = kotlinx.datetime.TimeZone.UTC, count = 3)
        assertEquals(listOf("Now", "21:00", "22:00", "23:00"), choices.map { it.label })
        assertNull(choices.first().isoInstant)
        assertEquals("2026-11-30T21:00:00Z", choices[1].isoInstant)
    }
}

private fun session(
    status: String,
    startsAt: String? = null,
): TonightSessionUi =
    TonightSessionUi(
        id = "s-t2",
        mode = "together",
        intent = TonightIntent.Together,
        intentRaw = "together",
        hostMode = "hosting",
        status = status,
        expiresAt = "2026-12-01T02:00:00Z",
        participants =
            listOf(
                TonightParticipantUi(userId = "owner", displayName = "Owner", role = "owner", approvalStatus = "approved"),
                TonightParticipantUi(
                    userId = "partner",
                    displayName = "Partner",
                    role = "partner",
                    approvalStatus = if (status == "proposed") "pending" else "approved",
                ),
            ),
        startsAt = startsAt,
    )

/** T2 fake: answers "Matches you" and "Everyone" with their own pages and records which was asked. */
private class MatchTonightRepository : TonightRepository {
    val pages = mutableMapOf<Boolean, TonightFeedPageUi>()
    var lastShowEveryone: Boolean? = null
    var current: TonightSessionUi? = null

    override suspend fun loadFeed(
        radiusMeters: Int,
        intent: String?,
    ): AppResult<List<TonightFeedItemUi>> = AppResult.Success(pages[false]?.items.orEmpty())

    override suspend fun loadFeedPage(
        radiusMeters: Int,
        intent: String?,
        filters: TonightFeedFilters,
        showEveryone: Boolean,
    ): AppResult<TonightFeedPageUi> {
        lastShowEveryone = showEveryone
        return AppResult.Success(pages[showEveryone] ?: TonightFeedPageUi(items = emptyList()))
    }

    override suspend fun loadCurrentSession(): AppResult<TonightSessionUi?> = AppResult.Success(current)

    override suspend fun loadProfilePhotos(): AppResult<List<TonightPhotoOptionUi>> = AppResult.Success(emptyList())

    override suspend fun propose(request: com.pynapli.shared.network.dto.ProposeTonightSessionRequestDto): AppResult<TonightSessionUi> = AppResult.Success(current!!)

    override suspend fun approve(sessionId: String): AppResult<TonightSessionUi> = AppResult.Success(current!!)

    override suspend fun decline(sessionId: String): AppResult<TonightSessionUi> = AppResult.Success(current!!)

    override suspend fun endSession(sessionId: String): AppResult<TonightSessionUi> = AppResult.Success(current!!)
}
