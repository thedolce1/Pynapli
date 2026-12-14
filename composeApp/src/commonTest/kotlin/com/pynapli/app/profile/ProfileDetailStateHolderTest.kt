package com.pynapli.app.profile

import com.pynapli.app.grid.GridProfileCardUi
import com.pynapli.app.media.MediaAlbumItemUi
import com.pynapli.app.media.OwnPreviewPhoto
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.BlockSummaryDto
import com.pynapli.shared.network.dto.HiddenProfileSummaryDto
import com.pynapli.shared.network.dto.LinkedPartnerMiniDto
import com.pynapli.shared.network.dto.PublicProfileDto
import com.pynapli.shared.network.dto.ReportDto
import com.pynapli.shared.network.dto.RequestAlbumAccessResponseDto
import com.pynapli.shared.network.dto.SendFlirtResponseDto
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ProfileDetailStateHolderTest {
    @Test
    fun aProfileWhoseLikeIsRevealedOffersLikeBackAndItIsOneIndividualCall() =
        runTest {
            val repository = RecordingPublicProfileRepository(likeBackAvailable = true)
            val stateHolder = ProfileDetailStateHolder(repository)
            stateHolder.open(sampleCard("user-l"))

            assertEquals(LikeBackUi(done = false), stateHolder.state.value.profileLikeBackOffer)
            stateHolder.likeBack()
            stateHolder.likeBack()

            assertEquals(listOf("user-l"), repository.likeBackCalls, "answered once")
            assertEquals(
                true,
                stateHolder.state.value.profileLikeBackOffer
                    ?.done,
            )
            assertEquals("It's a match with User user-l. Say hi in Messages.", stateHolder.state.value.likeBackFeedback)
        }

    @Test
    fun aProfileWithoutARevealedLikeOffersNoLikeBack() =
        runTest {
            val stateHolder = ProfileDetailStateHolder(RecordingPublicProfileRepository(likeBackAvailable = false))
            stateHolder.open(sampleCard("user-n"))

            assertEquals(null, stateHolder.state.value.profileLikeBackOffer)
        }

    @Test
    fun blockOffersNoPartnerWhenTheProfileShowsNone() =
        runTest {
            val repository = RecordingPublicProfileRepository()
            val stateHolder = ProfileDetailStateHolder(repository)
            stateHolder.open(sampleCard("user-s"))

            assertNull(stateHolder.state.value.blockPartnerOffer)
            // A flag without an offer is never sent.
            stateHolder.blockUser(alsoBlockLinkedPartner = true)

            assertEquals(listOf("user-s" to false), repository.blockCalls)
        }

    @Test
    fun blockOffersTheVisiblePartnerUntickedAndSendsTheFlagOnlyWhenTicked() =
        runTest {
            val jo = LinkedPartnerMiniDto(userId = "partner-1", displayName = "Jo")
            val repository = RecordingPublicProfileRepository(linkedPartner = jo)
            val stateHolder = ProfileDetailStateHolder(repository)
            stateHolder.open(sampleCard("user-a"))
            assertEquals(
                "Jo",
                stateHolder.state.value.blockPartnerOffer
                    ?.displayName,
            )

            stateHolder.blockUser()
            assertEquals(listOf("user-a" to false), repository.blockCalls, "the default leaves the partner alone")

            stateHolder.open(sampleCard("user-a"))
            val removed = async { stateHolder.removedProfiles.take(2).toList() }
            runCurrent()
            stateHolder.blockUser(alsoBlockLinkedPartner = true)

            assertEquals(listOf("user-a" to false, "user-a" to true), repository.blockCalls)
            assertEquals(listOf("user-a", "partner-1"), removed.await(), "both tiles leave the lists")
        }

    @Test
    fun aBlockSignalsTheBlockedAndTheirPartnerButAHideSignalsNoBlock() =
        runTest {
            // MC-4 (M20): the inbox drops chats on a block only; a hide (or report) removes the tile but ends no chat.
            val jo = LinkedPartnerMiniDto(userId = "partner-1", displayName = "Jo")
            val stateHolder = ProfileDetailStateHolder(RecordingPublicProfileRepository(linkedPartner = jo))
            val blocked = mutableListOf<String>()
            val collector = launch { stateHolder.blockedUsers.collect { blocked += it } }
            runCurrent()

            stateHolder.open(sampleCard("user-h"))
            stateHolder.hideProfile()
            runCurrent()
            assertEquals(emptyList(), blocked)

            stateHolder.open(sampleCard("user-a"))
            stateHolder.blockUser(alsoBlockLinkedPartner = true)
            stateHolder.notifyBlocked("user-c")
            runCurrent()
            assertEquals(listOf("user-a", "partner-1", "user-c"), blocked)
            collector.cancel()
        }

    @Test
    fun blockNeverOffersToBlockTheViewerThemselves() =
        runTest {
            val repository = RecordingPublicProfileRepository(linkedPartner = LinkedPartnerMiniDto(userId = "me", displayName = "Me"))
            val stateHolder = ProfileDetailStateHolder(repository)
            stateHolder.bindViewer { "me" }
            stateHolder.open(sampleCard("my-partner"))

            assertNull(stateHolder.state.value.blockPartnerOffer)
        }

    @Test
    fun withNoHubProfileTheSessionStillKeepsTheViewerOutOfTheOffer() =
        runTest {
            // Cold start or offline: the Hub's `me` (the viewer tags' source) never loaded, but the session is there.
            val session = MutableStateFlow<String?>("me")
            val repository = RecordingPublicProfileRepository(linkedPartner = LinkedPartnerMiniDto(userId = "me", displayName = "Me"))
            val stateHolder = ProfileDetailStateHolder(repository, viewerTags = { null })
            stateHolder.bindViewer { session.value }

            stateHolder.open(sampleCard("my-partner"))
            assertNull(stateHolder.state.value.blockPartnerOffer)
            stateHolder.blockUser(alsoBlockLinkedPartner = true)

            assertEquals(listOf("my-partner" to false), repository.blockCalls, "the viewer is never sent as a partner to block")
        }

    @Test
    fun sendSparkFromTonightTagsFlirtWithPlayingTonightSource() =
        runTest {
            val repository = RecordingPublicProfileRepository()
            val stateHolder = ProfileDetailStateHolder(repository)

            stateHolder.openFromTonight("user-1")
            stateHolder.sendSpark()

            assertEquals(listOf<Pair<String, String?>>("user-1" to "playing_tonight"), repository.flirtCalls)
        }

    @Test
    fun aReportIsConfirmedThenTheCardLeavesWhenTheSheetCloses() =
        runTest {
            val stateHolder = ProfileDetailStateHolder(RecordingPublicProfileRepository())
            stateHolder.open(sampleCard("user-r"))

            stateHolder.submitReport("spam_or_fake_profile")
            // The confirmation stays readable while the sheet is open.
            assertEquals(ProfileDetailStateHolder.REPORT_CONFIRMATION, stateHolder.state.value.reportFeedback)
            assertEquals(null, stateHolder.state.value.hiddenTargetUserId)

            // Closing hands them to the hide path every surface already handles.
            stateHolder.dismiss()
            assertEquals("user-r", stateHolder.state.value.hiddenTargetUserId)
            assertEquals(false, stateHolder.state.value.visible)
        }

    @Test
    fun reportingAnAlbumSendsItsIdAndKeepsThePersonVisible() =
        runTest {
            val repository = RecordingPublicProfileRepository()
            val stateHolder = ProfileDetailStateHolder(repository)
            stateHolder.open(sampleCard("user-a"))

            stateHolder.submitAlbumReport("album-9", "non_consensual_content")

            assertEquals(listOf(Triple<String, String, String?>("user-a", "album", "album-9")), repository.reportCalls)
            assertEquals(ProfileDetailStateHolder.ALBUM_REPORT_CONFIRMATION, stateHolder.state.value.reportFeedback)
            stateHolder.dismiss()
            assertEquals<String?>(null, stateHolder.state.value.hiddenTargetUserId)
        }

    @Test
    fun sendSparkFromNormalOpenLeavesSourceNull() =
        runTest {
            val repository = RecordingPublicProfileRepository()
            val stateHolder = ProfileDetailStateHolder(repository)

            stateHolder.open(sampleCard("user-2"))
            stateHolder.sendSpark()

            assertEquals(listOf<Pair<String, String?>>("user-2" to null), repository.flirtCalls)
        }

    @Test
    fun normalOpenAfterTonightOpenResetsSource() =
        runTest {
            val repository = RecordingPublicProfileRepository()
            val stateHolder = ProfileDetailStateHolder(repository)

            stateHolder.openFromTonight("user-tonight")
            stateHolder.open(sampleCard("user-grid"))
            stateHolder.sendSpark()

            assertEquals(listOf<Pair<String, String?>>("user-grid" to null), repository.flirtCalls)
        }

    @Test
    fun openOwnPreviewLoadsProfileInReadOnlyMode() =
        runTest {
            val repository = RecordingPublicProfileRepository()
            val stateHolder = ProfileDetailStateHolder(repository)

            stateHolder.openOwnPreview(userId = "me-1", displayName = "Seb", profilePhotoUrl = null)

            val state = stateHolder.state.value
            assertEquals(true, state.isOwnProfile)
            assertEquals("me-1", state.profile?.userId)
            assertEquals("Seb", state.selectedCard?.displayName)
        }

    @Test
    fun normalOpenAfterOwnPreviewClearsOwnProfileFlag() =
        runTest {
            val repository = RecordingPublicProfileRepository()
            val stateHolder = ProfileDetailStateHolder(repository)

            stateHolder.openOwnPreview(
                userId = "me-1",
                displayName = "Seb",
                profilePhotoUrl = null,
                ownPhotos = listOf(OwnPreviewPhoto(url = "https://own/1", beingReviewed = true)),
            )
            stateHolder.open(sampleCard("user-2"))

            assertEquals(false, stateHolder.state.value.isOwnProfile)
            // The owner's pending photos never carry over to someone else's profile.
            assertEquals(emptyList(), stateHolder.state.value.ownPreviewPhotos)
        }

    @Test
    fun ownPreviewCarriesTheOwnersPhotosIncludingOnesBeingReviewed() =
        runTest {
            val stateHolder = ProfileDetailStateHolder(RecordingPublicProfileRepository())
            val photos =
                listOf(
                    OwnPreviewPhoto(url = "https://own/approved", beingReviewed = false),
                    OwnPreviewPhoto(url = "https://own/pending", beingReviewed = true),
                )

            stateHolder.openOwnPreview(userId = "me-1", displayName = "Seb", profilePhotoUrl = null, ownPhotos = photos)

            assertEquals(photos, stateHolder.state.value.ownPreviewPhotos)
        }

    @Test
    fun aNormalOpenIgnoresOwnPreviewPhotos() =
        runTest {
            val stateHolder = ProfileDetailStateHolder(RecordingPublicProfileRepository())

            stateHolder.open(
                sampleCard("user-2"),
                ownPreviewPhotos = listOf(OwnPreviewPhoto(url = "https://own/1", beingReviewed = true)),
            )

            assertEquals(emptyList(), stateHolder.state.value.ownPreviewPhotos)
        }
}

private fun sampleCard(userId: String): GridProfileCardUi =
    GridProfileCardUi(
        id = userId,
        displayName = "User $userId",
        thumbnailUrl = null,
        online = false,
        distanceLabel = null,
    )

private class RecordingPublicProfileRepository(
    private val likeBackAvailable: Boolean = false,
    private val linkedPartner: LinkedPartnerMiniDto? = null,
) : PublicProfileRepository {
    val blockCalls = mutableListOf<Pair<String, Boolean>>()
    val flirtCalls = mutableListOf<Pair<String, String?>>()
    val reportCalls = mutableListOf<Triple<String, String, String?>>()
    val likeBackCalls = mutableListOf<String>()

    override suspend fun likeBack(userId: String): AppResult<com.pynapli.shared.network.dto.SwipeActionResponseDto> {
        likeBackCalls += userId
        return AppResult.Success(
            com.pynapli.shared.network.dto.SwipeActionResponseDto(
                recorded = true,
                match =
                    com.pynapli.shared.network.dto.MatchDto(
                        matchId = "m-$userId",
                        matchedUserId = userId,
                        createdAt = "2026-12-06T00:00:00Z",
                    ),
            ),
        )
    }

    override suspend fun loadProfile(userId: String): AppResult<PublicProfileDto> =
        AppResult.Success(
            PublicProfileDto(
                userId = userId,
                displayName = "User $userId",
                displayAge = 30,
                gender = "woman",
                orientation = "open",
                relationshipContext = "single",
                discoveryStyle = "both",
                allowGridMessages = true,
                allowFlirts = true,
                allowAlbumRequests = true,
                likeBackAvailable = likeBackAvailable,
                linkedPartner = linkedPartner,
            ),
        )

    override suspend fun sendFlirt(
        userId: String,
        source: String?,
    ): AppResult<SendFlirtResponseDto> {
        flirtCalls += userId to source
        return AppResult.Success(SendFlirtResponseDto(sent = true))
    }

    override suspend fun requestAlbumAccess(userId: String): AppResult<RequestAlbumAccessResponseDto> = AppResult.Success(RequestAlbumAccessResponseDto(requested = true))

    override suspend fun loadPrivateAlbum(userId: String): AppResult<List<MediaAlbumItemUi>> = AppResult.Success(emptyList())

    override suspend fun blockUser(
        userId: String,
        reason: String?,
        alsoBlockLinkedPartner: Boolean,
    ): AppResult<BlockSummaryDto> {
        blockCalls += userId to alsoBlockLinkedPartner
        return AppResult.Success(BlockSummaryDto(blockedUserId = userId, reason = reason, createdAt = "2026-06-03T00:00:00Z"))
    }

    override suspend fun hideProfile(userId: String): AppResult<HiddenProfileSummaryDto> = AppResult.Success(HiddenProfileSummaryDto(hiddenUserId = userId, createdAt = "2026-06-03T00:00:00Z"))

    override suspend fun submitReport(
        userId: String,
        targetType: String,
        category: String,
        note: String?,
        targetId: String?,
    ): AppResult<ReportDto> {
        reportCalls += Triple(userId, targetType, targetId)
        return AppResult.Success(
            ReportDto(
                reportId = "report-1",
                reportedUserId = userId,
                targetType = targetType,
                category = category,
                status = "open",
                createdAt = "2026-06-03T00:00:00Z",
            ),
        )
    }
}
