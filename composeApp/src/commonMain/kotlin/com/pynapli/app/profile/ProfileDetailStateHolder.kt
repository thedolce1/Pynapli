package com.pynapli.app.profile

import com.pynapli.app.grid.GridLinkedPartnerUi
import com.pynapli.app.grid.GridProfileCardUi
import com.pynapli.app.grid.isLockedCard
import com.pynapli.app.media.OwnPreviewPhoto
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.ReportTargetType
import com.pynapli.shared.profile.ProfileTagSet
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** A confirmed change to the viewer's private Favorites. */
data class FavoriteChange(
    val userId: String,
    val favorite: Boolean,
)

class ProfileDetailStateHolder(
    private val repository: PublicProfileRepository,
    /**
     * The viewer's own saved tags (the Profile Hub's loaded profile, no request of its own), read
     * when a profile opens so the peek can show the tags they share first. Null when not loaded.
     */
    private val viewerTags: () -> ProfileTagSet? = { null },
) {
    private val _state = MutableStateFlow(ProfileDetailUiState())
    val state: StateFlow<ProfileDetailUiState> = _state.asStateFlow()

    // MC-2: the signed-in viewer's id, so Block never offers "Also block {partner}" when that partner is the viewer.
    private var viewerUserId: () -> String? = { null }

    /**
     * Wires [viewerUserId] to the auth session, called once by the app graph. The session, not the Profile Hub's
     * loaded `me`: that is null on a cold start or offline, which would let the dialog offer to block yourself.
     */
    fun bindViewer(source: () -> String?) {
        viewerUserId = source
    }

    suspend fun open(
        card: GridProfileCardUi,
        flirtSource: String? = null,
        isOwnProfile: Boolean = false,
        likeBackEventId: String? = null,
        // AC-7 (A20): opened from an Activity row or tile; the sheet offers "Remove from Activity" for it.
        removableActivityEventId: String? = null,
        // Own preview only (openOwnPreview): the owner's photos incl. ones being reviewed.
        ownPreviewPhotos: List<OwnPreviewPhoto> = emptyList(),
        // False for an open from Swipe: it leaves no Viewed Me row (S2-1). Grid, Activity and chat
        // opens keep the default.
        countsAsView: Boolean = true,
    ) {
        // A locked Grid card (Section 3) has no profile for this viewer: its token is not a user id,
        // and the server refuses it anyway. Never fetch, never select it, so block, hide, favourite
        // and message have nothing to act on. Callers route a locked tap to the plans instead.
        if (card.isLockedCard) return
        // Moving on from someone reported in this sheet (the Grid profile pager swipes to the next
        // person without closing) hands them to the same removal path closing would.
        val reportedBefore = _state.value.reportedTargetUserId?.takeIf { it != card.id }
        _state.update {
            ProfileDetailUiState(
                selectedCard = card,
                isLoading = true,
                flirtSource = flirtSource,
                isOwnProfile = isOwnProfile,
                likeBackEventId = likeBackEventId,
                removableActivityEventId = removableActivityEventId,
                ownPreviewPhotos = if (isOwnProfile) ownPreviewPhotos else emptyList(),
                // Previewing yourself, everything would be "in common".
                viewerTags = if (isOwnProfile) null else viewerTags(),
                viewerUserId = viewerUserId(),
            )
        }
        reportedBefore?.let { _removedProfiles.tryEmit(it) }

        val result = if (countsAsView) repository.loadProfile(card.id) else repository.loadProfileFromSwipe(card.id)
        // A newer open (a fast swipe to the next profile) owns the sheet now: drop this answer so
        // one person's profile never shows under another person's card.
        if (_state.value.selectedCard?.id != card.id) return
        when (result) {
            is AppResult.Success -> {
                _state.update { current ->
                    current.copy(
                        profile = result.value,
                        isLoading = false,
                        errorMessage = null,
                    )
                }
            }

            is AppResult.Failure -> {
                _state.update { current ->
                    current.copy(
                        isLoading = false,
                        errorMessage = result.error.message,
                    )
                }
            }
        }
    }

    suspend fun openLinkedPartner(
        partner: GridLinkedPartnerUi,
        flirtSource: String? = null,
        countsAsView: Boolean = true,
    ) {
        open(
            GridProfileCardUi(
                id = partner.userId,
                displayName = partner.displayName ?: "Profile ${partner.userId.take(8)}",
                thumbnailUrl = partner.thumbnailUrl,
                online = false,
                distanceLabel = null,
            ),
            flirtSource = flirtSource,
            countsAsView = countsAsView,
        )
    }

    /**
     * Opens a profile from the Playing Tonight surface so a subsequent flirt is tagged
     * [PLAYING_TONIGHT_SOURCE]. Normal grid/swipe opens leave [ProfileDetailUiState.flirtSource]
     * null, so a later flirt is never mislabeled.
     */
    suspend fun openFromTonight(userId: String) {
        openLinkedPartner(
            GridLinkedPartnerUi(userId = userId),
            flirtSource = PLAYING_TONIGHT_SOURCE,
        )
    }

    /**
     * Opens the viewer's OWN public profile in read-only preview mode (Hub "Preview profile" row),
     * so they can see exactly what other users see. The sheet hides block/hide/report and all
     * outbound actions.
     */
    suspend fun openOwnPreview(
        userId: String,
        displayName: String?,
        profilePhotoUrl: String?,
        ownPhotos: List<OwnPreviewPhoto> = emptyList(),
    ) {
        open(
            GridProfileCardUi(
                id = userId,
                displayName = displayName?.takeIf { it.isNotBlank() } ?: "Your profile",
                thumbnailUrl = profilePhotoUrl,
                online = false,
                distanceLabel = null,
            ),
            isOwnProfile = true,
            ownPreviewPhotos = ownPhotos,
        )
    }

    suspend fun sendSpark() {
        val targetUserId = _state.value.profile?.userId ?: _state.value.selectedCard?.id ?: return
        _state.update { current ->
            current.copy(
                isSendingFlirt = true,
                albumFeedback = null,
                flirtFeedback = null,
                errorMessage = null,
            )
        }

        when (val result = repository.sendFlirt(targetUserId, _state.value.flirtSource)) {
            is AppResult.Success -> {
                _state.update { current ->
                    current.copy(
                        isSendingFlirt = false,
                        flirtFeedback = "Spark sent",
                    )
                }
            }

            is AppResult.Failure -> {
                val selectRequired = result.error.code == DESTINATION_SELECT_REQUIRED
                _state.update { current ->
                    current.copy(
                        isSendingFlirt = false,
                        destinationSelectRequired = selectRequired || current.destinationSelectRequired,
                        // Kept even when the Grid pager shows the upgrade banner: the Swipe and overlay
                        // profile sheets have no banner and must still say why.
                        errorMessage = result.error.message,
                    )
                }
            }
        }
    }

    /**
     * P-3b R6: the profile's own "Like back" (offered when PublicProfileDto.likeBackAvailable): an individual
     * like-back. The answer names who matched: this person, and their partner too when the server answered
     * a Psync couple's shared like as the couple (`pairMatch`).
     */
    suspend fun likeBack() {
        val current = _state.value
        val profile = current.profile ?: return
        if (current.likedBack || current.isLikingBack) return
        _state.update { it.copy(isLikingBack = true, likeBackFeedback = null, errorMessage = null) }
        val result = repository.likeBack(profile.userId)
        // A newer open owns the sheet now: drop this answer.
        if (_state.value.profile?.userId != profile.userId) return
        when (result) {
            is AppResult.Success -> {
                val feedback =
                    when {
                        result.value.match != null && result.value.pairMatch != null ->
                            "It's a match with ${profile.displayName} and their partner. Say hi in Messages."
                        result.value.match != null -> "It's a match with ${profile.displayName}. Say hi in Messages."
                        else -> "You liked ${profile.displayName} back."
                    }
                _state.update { it.copy(isLikingBack = false, likedBack = true, likeBackFeedback = feedback) }
            }

            is AppResult.Failure ->
                _state.update { it.copy(isLikingBack = false, errorMessage = result.error.message) }
        }
    }

    /**
     * Stars or un-stars the open profile (private Favorites). Optimistic: the star flips at once and
     * reverts if the server refuses (cap reached, person gone). The other person is never told.
     */
    suspend fun toggleFavorite() {
        val current = _state.value
        val profile = current.profile ?: return
        if (current.isTogglingFavorite || current.isOwnProfile) return
        val target = !profile.favorite
        _state.update { it.copy(profile = it.profile?.copy(favorite = target), isTogglingFavorite = true, errorMessage = null) }
        when (val result = repository.setFavorite(profile.userId, target)) {
            is AppResult.Success -> {
                _state.update { it.copy(isTogglingFavorite = false) }
                _favoriteChanges.tryEmit(FavoriteChange(profile.userId, target))
            }
            is AppResult.Failure ->
                _state.update {
                    it.copy(
                        profile = it.profile?.takeIf { p -> p.userId == profile.userId }?.copy(favorite = !target) ?: it.profile,
                        isTogglingFavorite = false,
                        errorMessage = result.error.message,
                    )
                }
        }
    }

    private val _favoriteChanges = MutableSharedFlow<FavoriteChange>(extraBufferCapacity = 8)

    private val _removedProfiles = MutableSharedFlow<String>(extraBufferCapacity = 8)

    /**
     * People blocked, hidden or reported from any sheet (Grid, Swipe, Activity, Messages, Psync), so
     * lists kept across tabs (the Grid, Favorites) drop them even when the sheet wasn't theirs.
     */
    val removedProfiles: SharedFlow<String> = _removedProfiles.asSharedFlow()

    private val _blockedUsers = MutableSharedFlow<String>(extraBufferCapacity = 8)

    /**
     * MC-4 (M20): people blocked from any sheet or the 1:1 chat overflow (the partner from "Also block" too). Unlike
     * [removedProfiles] (also hide and report, which leave chats alone), a block ends every chat with them, so the
     * inbox drops those rows, older pages included.
     */
    val blockedUsers: SharedFlow<String> = _blockedUsers.asSharedFlow()

    /**
     * MC-2 (M7): someone blocked outside a profile sheet (the 1:1 chat overflow) leaves the same lists a sheet
     * block clears, through [removedProfiles] and [blockedUsers].
     */
    fun notifyBlocked(userId: String) {
        _removedProfiles.tryEmit(userId)
        _blockedUsers.tryEmit(userId)
    }

    /** Confirmed star/un-star events, so the Favorites view can add or drop a card without a refetch. */
    val favoriteChanges: SharedFlow<FavoriteChange> = _favoriteChanges.asSharedFlow()

    suspend fun requestAlbumAccess() {
        val targetUserId = _state.value.profile?.userId ?: _state.value.selectedCard?.id ?: return
        _state.update { current ->
            current.copy(
                isRequestingAlbum = true,
                flirtFeedback = null,
                albumFeedback = null,
                errorMessage = null,
            )
        }

        when (val result = repository.requestAlbumAccess(targetUserId)) {
            is AppResult.Success -> {
                _state.update { current ->
                    current.copy(
                        isRequestingAlbum = false,
                        profile = current.profile?.copy(privateAlbumAccessStatus = "pending"),
                        albumFeedback = "Album request sent",
                    )
                }
            }

            is AppResult.Failure -> {
                val selectRequired = result.error.code == DESTINATION_SELECT_REQUIRED
                _state.update { current ->
                    current.copy(
                        isRequestingAlbum = false,
                        destinationSelectRequired = selectRequired || current.destinationSelectRequired,
                        errorMessage = result.error.message,
                    )
                }
            }
        }
    }

    suspend fun loadPrivateAlbum() {
        val ownerUserId = _state.value.profile?.userId ?: _state.value.selectedCard?.id ?: return
        _state.update { current ->
            current.copy(
                isLoadingPrivateAlbum = true,
                albumFeedback = null,
                errorMessage = null,
            )
        }

        when (val result = repository.loadPrivateAlbum(ownerUserId)) {
            is AppResult.Success -> {
                _state.update { current ->
                    current.copy(
                        isLoadingPrivateAlbum = false,
                        privateAlbumItems = result.value,
                        profile = current.profile?.copy(privateAlbumAccessStatus = "granted"),
                        albumFeedback = if (result.value.isEmpty()) "Private album is empty" else null,
                    )
                }
            }

            is AppResult.Failure -> {
                _state.update { current ->
                    current.copy(
                        isLoadingPrivateAlbum = false,
                        errorMessage = result.error.message,
                    )
                }
            }
        }
    }

    /**
     * Blocks the person on this sheet. MC-2 (M14): with [alsoBlockLinkedPartner], also their linked partner, but
     * only when the sheet offered it ([ProfileDetailUiState.blockPartnerOffer]); the server applies its own
     * visibility rule again and ignores the flag for a partner the viewer can't see.
     */
    suspend fun blockUser(
        reason: String? = null,
        alsoBlockLinkedPartner: Boolean = false,
    ) {
        val targetUserId = _state.value.profile?.userId ?: _state.value.selectedCard?.id ?: return
        if (_state.value.isBlocking) return
        val alsoBlockedPartnerId =
            _state.value.blockPartnerOffer
                ?.userId
                ?.takeIf { alsoBlockLinkedPartner }

        _state.update { current ->
            current.copy(
                isBlocking = true,
                flirtFeedback = null,
                albumFeedback = null,
                reportFeedback = null,
                errorMessage = null,
            )
        }

        when (val result = repository.blockUser(targetUserId, reason, alsoBlockLinkedPartner = alsoBlockedPartnerId != null)) {
            is AppResult.Success -> {
                _state.update { current ->
                    current.copy(
                        isBlocking = false,
                        blockedTargetUserId = targetUserId,
                    )
                }
                notifyBlocked(targetUserId)
                // The partner's tile and chats leave too; the server's own lists drop them on the next fetch.
                alsoBlockedPartnerId?.let(::notifyBlocked)
            }

            is AppResult.Failure -> {
                _state.update { current ->
                    current.copy(
                        isBlocking = false,
                        errorMessage = result.error.message,
                    )
                }
            }
        }
    }

    suspend fun hideProfile() {
        val targetUserId = _state.value.profile?.userId ?: _state.value.selectedCard?.id ?: return
        if (_state.value.isHiding) return

        _state.update { current ->
            current.copy(
                isHiding = true,
                flirtFeedback = null,
                albumFeedback = null,
                reportFeedback = null,
                errorMessage = null,
            )
        }

        when (val result = repository.hideProfile(targetUserId)) {
            is AppResult.Success -> {
                _state.update { current ->
                    current.copy(
                        isHiding = false,
                        hiddenTargetUserId = targetUserId,
                    )
                }
                _removedProfiles.tryEmit(targetUserId)
            }

            is AppResult.Failure -> {
                _state.update { current ->
                    current.copy(
                        isHiding = false,
                        errorMessage = result.error.message,
                    )
                }
            }
        }
    }

    suspend fun submitReport(
        category: String,
        note: String? = null,
    ) {
        val targetUserId = _state.value.profile?.userId ?: _state.value.selectedCard?.id ?: return
        if (_state.value.isReporting) return

        _state.update { current ->
            current.copy(
                isReporting = true,
                flirtFeedback = null,
                albumFeedback = null,
                reportFeedback = null,
                errorMessage = null,
            )
        }

        when (val result = repository.submitReport(targetUserId, ReportTargetType.PROFILE, category, note)) {
            is AppResult.Success -> {
                _state.update { current ->
                    current.copy(
                        isReporting = false,
                        reportFeedback = REPORT_CONFIRMATION,
                        reportedTargetUserId = targetUserId,
                    )
                }
            }

            is AppResult.Failure -> {
                _state.update { current ->
                    current.copy(
                        isReporting = false,
                        errorMessage = result.error.message,
                    )
                }
            }
        }
    }

    /**
     * Reports a private album the owner shared with this viewer. The server checks the grant and
     * attaches the album's media ids as evidence for moderators. Reporting the album does not hide
     * the person: the viewer may only object to some photos.
     */
    suspend fun submitAlbumReport(
        albumId: String,
        category: String,
    ) {
        val targetUserId = _state.value.profile?.userId ?: _state.value.selectedCard?.id ?: return
        if (_state.value.isReporting) return
        _state.update { it.copy(isReporting = true, reportFeedback = null, errorMessage = null) }
        when (val result = repository.submitReport(targetUserId, ReportTargetType.ALBUM, category, null, targetId = albumId)) {
            is AppResult.Success ->
                _state.update { it.copy(isReporting = false, reportFeedback = ALBUM_REPORT_CONFIRMATION) }
            is AppResult.Failure ->
                _state.update { it.copy(isReporting = false, errorMessage = result.error.message) }
        }
    }

    fun consumeBlockedTargetUserId(): String? {
        val current = _state.value.blockedTargetUserId ?: return null
        _state.update { it.copy(blockedTargetUserId = null) }
        return current
    }

    fun consumeHiddenTargetUserId(): String? {
        val current = _state.value.hiddenTargetUserId ?: return null
        _state.update { it.copy(hiddenTargetUserId = null) }
        return current
    }

    fun dismiss() {
        // Closing after a report hands the reported person to the same "hidden" path the Hide
        // action uses, so every surface drops their card.
        val reported = _state.value.reportedTargetUserId
        _state.value = ProfileDetailUiState(hiddenTargetUserId = reported)
        reported?.let { _removedProfiles.tryEmit(it) }
    }

    companion object {
        const val PLAYING_TONIGHT_SOURCE = "playing_tonight"
        const val ALBUM_REPORT_CONFIRMATION = "Thanks, we'll review these photos."
        const val REPORT_CONFIRMATION = "Thanks, we'll review it. You won't see them in discovery again."
    }
}
