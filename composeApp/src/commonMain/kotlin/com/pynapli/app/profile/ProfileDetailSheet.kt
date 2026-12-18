package com.pynapli.app.profile

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliBottomSheet
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliShape
import com.pynapli.app.design.PynapliSheetScaffold
import com.pynapli.app.design.PynapliSheetTokens
import com.pynapli.app.design.PynapliWideSheetPresentation
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.Check
import com.pynapli.app.design.icons.filled.Star
import com.pynapli.app.design.icons.filled.Visibility
import com.pynapli.app.grid.GridLinkedPartnerUi
import com.pynapli.shared.distance.formatDistanceForUnit
import com.pynapli.shared.presence.LastActiveBucket
import com.pynapli.shared.settings.AppSettings
import kotlinx.coroutines.launch

/** "Like back" offer on a profile (from Likes You, or the profile's own, P-3b R6); [done] once answered. */
data class LikeBackUi(
    val done: Boolean,
    // What the answer said ("It's a match with Maya."), shown under the button.
    val feedback: String? = null,
)

enum class ProfileDetailActionMode {
    Grid,
    SwipeUnmatched,
    SwipeMatched,
}

data class ProfileLinkActionState(
    val label: String,
    val enabled: Boolean,
    val isSubmitting: Boolean,
    val feedbackMessage: String? = null,
    val errorMessage: String? = null,
    // The plain "invite to link" offer: shown in the profile's More menu rather than next to
    // Message/Spark, since almost nobody you browse is your partner.
    val offeredInMenu: Boolean = false,
)

@Composable
fun ProfileDetailSheet(
    state: ProfileDetailUiState,
    onDismiss: () -> Unit,
    onMessage: () -> Unit,
    onSpark: () -> Unit,
    onRequestAlbum: () -> Unit,
    onViewPrivateAlbum: () -> Unit,
    onHide: () -> Unit,
    onBlock: (BlockChoice) -> Unit,
    onReport: (category: String, note: String?) -> Unit,
    actionMode: ProfileDetailActionMode = ProfileDetailActionMode.Grid,
    isSwipeSubmitting: Boolean = false,
    onSwipePass: () -> Unit = {},
    onSwipeLike: () -> Unit = {},
    profileLinkAction: ProfileLinkActionState? = null,
    onInviteProfileLink: () -> Unit = {},
    onOpenLinkedPartner: (GridLinkedPartnerUi) -> Unit = {},
    distanceUnit: String = AppSettings.UNIT_METRIC,
    onReportAlbum: ((albumId: String, category: String) -> Unit)? = null,
    // Private Favorites star in the hero; null on surfaces that don't offer it.
    onToggleFavorite: (() -> Unit)? = null,
    // Offered when the sheet was opened from a like in Likes You; null otherwise.
    likeBack: LikeBackUi? = null,
    onLikeBack: () -> Unit = {},
    // S2-3b: this person sent the viewer a Pineapple Like (Swipe only): the sheet says so, with the
    // full note when there is one (the card shows three lines).
    pineappleLike: Boolean = false,
    pineappleNote: String? = null,
    // AC-7 (A20): "Remove from Activity" in the More menu; null (hidden) unless opened from an Activity row or tile.
    onRemoveFromActivity: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    if (state.selectedCard == null) return
    PynapliBottomSheet(
        onDismiss = onDismiss,
        modifier = modifier,
        // Wide windows show the peek as a right-anchored inspector so the grid or
        // conversation behind stays visible (WEB_PWA_GAMEPLAN.md W2.2).
        widePresentation = PynapliWideSheetPresentation.SidePanel,
        // SEC-3 finding 47: profile photos and the private-album preview stay out of screenshots,
        // recordings and the recents thumbnail (Android FLAG_SECURE; a deterrent elsewhere).
        secure = true,
    ) {
        ProfileDetailContent(
            state = state,
            onDismiss = onDismiss,
            onMessage = onMessage,
            onSpark = onSpark,
            onRequestAlbum = onRequestAlbum,
            onViewPrivateAlbum = onViewPrivateAlbum,
            onHide = onHide,
            onBlock = onBlock,
            onReport = onReport,
            actionMode = actionMode,
            isSwipeSubmitting = isSwipeSubmitting,
            onSwipePass = onSwipePass,
            onSwipeLike = onSwipeLike,
            profileLinkAction = profileLinkAction,
            onInviteProfileLink = onInviteProfileLink,
            onOpenLinkedPartner = onOpenLinkedPartner,
            distanceUnit = distanceUnit,
            onReportAlbum = onReportAlbum,
            onToggleFavorite = onToggleFavorite,
            likeBack = likeBack,
            onLikeBack = onLikeBack,
            pineappleLike = pineappleLike,
            pineappleNote = pineappleNote,
            onRemoveFromActivity = onRemoveFromActivity,
        )
    }
}

/**
 * One profile's hero, facts and pinned actions, plus its confirm dialogs: the body of
 * [ProfileDetailSheet] and of each page of the Grid's profile pager ([GridProfileBrowser]).
 * [composer] replaces the Message button with an inline "Say something…" field when grid messaging
 * is allowed; [onVerifyToMessage] offers photo verification when the server says that is what
 * stands in the way. [photosByTap] frees the horizontal swipe for the pager.
 */
@Composable
internal fun ProfileDetailContent(
    state: ProfileDetailUiState,
    onDismiss: () -> Unit,
    onMessage: () -> Unit,
    onSpark: () -> Unit,
    onRequestAlbum: () -> Unit,
    onViewPrivateAlbum: () -> Unit,
    onHide: () -> Unit,
    onBlock: (BlockChoice) -> Unit,
    onReport: (category: String, note: String?) -> Unit,
    actionMode: ProfileDetailActionMode = ProfileDetailActionMode.Grid,
    isSwipeSubmitting: Boolean = false,
    onSwipePass: () -> Unit = {},
    onSwipeLike: () -> Unit = {},
    profileLinkAction: ProfileLinkActionState? = null,
    onInviteProfileLink: () -> Unit = {},
    onOpenLinkedPartner: (GridLinkedPartnerUi) -> Unit = {},
    distanceUnit: String = AppSettings.UNIT_METRIC,
    onReportAlbum: ((albumId: String, category: String) -> Unit)? = null,
    onToggleFavorite: (() -> Unit)? = null,
    likeBack: LikeBackUi? = null,
    onLikeBack: () -> Unit = {},
    composer: ProfileComposerUi? = null,
    onVerifyToMessage: (() -> Unit)? = null,
    photosByTap: Boolean = false,
    pineappleLike: Boolean = false,
    pineappleNote: String? = null,
    onRemoveFromActivity: (() -> Unit)? = null,
    // Called once the photo viewer has closed (not via Message), so the host can take keyboard focus back.
    onPhotoViewerClosed: () -> Unit = {},
) {
    val card = state.selectedCard ?: return
    val profile = state.profile
    val displayName = profile?.displayName ?: card.displayName
    val distanceLabel =
        formatDistanceForUnit(
            distanceMeters = profile?.distanceMeters ?: card.distanceMeters,
            fallbackLabel = profile?.distanceLabel ?: card.distanceLabel,
            distanceUnit = distanceUnit,
        )
    val profilePhotoUrl = profile?.profilePhotoUrl ?: card.thumbnailUrl
    var showBlockConfirm by remember { mutableStateOf(false) }
    var showHideConfirm by remember { mutableStateOf(false) }
    var showReportDialog by remember { mutableStateOf(false) }
    var reportAlbumId by remember { mutableStateOf<String?>(null) }
    val sidePadding = PynapliSheetTokens.ContentHorizontalPadding

    // Own preview shows the owner's own photos, including ones still being reviewed (labelled),
    // which the public profile leaves out until they are approved. G2-2: the server's stable keys
    // (never the owner's own preview, which has none).
    val ownPreview = state.ownPreviewPhotos.isNotEmpty()
    val photos =
        heroPhotos(
            photoUrls = state.ownPreviewPhotos.map { it.url }.ifEmpty { profile?.photoUrls.orEmpty() },
            profilePhotoUrl = profilePhotoUrl,
            photoCacheKeys = if (ownPreview) emptyList() else profile?.photoCacheKeys.orEmpty(),
            profilePhotoCacheKey = if (profile?.profilePhotoUrl != null) profile.profilePhotoCacheKey else card.thumbnailCacheKey,
        )
    val heroPager = rememberPagerState(pageCount = { photos.size.coerceAtLeast(1) })
    val heroScope = rememberCoroutineScope()
    var photoViewerOpen by remember { mutableStateOf(false) }
    val composerFocus = remember { FocusRequester() }
    val currentOnPhotoViewerClosed by rememberUpdatedState(onPhotoViewerClosed)
    // Where keyboard focus goes once the viewer has closed: the composer's field (its Message) or back to
    // the host. The viewer's window holds focus until it has gone, and on the web focus settles a few frames
    // later, so this asks again over several frames (asking for focus already held is a no-op).
    var afterPhotoViewer by remember { mutableStateOf<(() -> Unit)?>(null) }
    LaunchedEffect(afterPhotoViewer, photoViewerOpen) {
        val then = afterPhotoViewer ?: return@LaunchedEffect
        if (photoViewerOpen) return@LaunchedEffect
        repeat(FOCUS_HANDBACK_FRAMES) {
            withFrameNanos { }
            then()
        }
        // Last: clearing it restarts this effect.
        afterPhotoViewer = null
    }
    val viewerMessage =
        viewerMessageTarget(
            actionMode = actionMode,
            profileLoaded = profile != null,
            isOwnProfile = state.isOwnProfile,
            allowGridMessages = profile?.allowGridMessages == true,
            hasComposer = composer != null,
        )

    // Present every profile peek (Grid, Swipe, Activity, Messages, hub preview) at one
    // consistent near-full height with primary actions pinned to the bottom edge, so short
    // profiles (or a sheet that opened mid-load) feel the same as rich ones and the buttons
    // never float mid-sheet (the #126 gap). One scaffold = one profile experience everywhere.
    PynapliSheetScaffold(
        // Zero so the hero photo runs edge to edge; the body below and the footer add it back.
        horizontalPadding = 0.dp,
        footer =
            if (profile != null && !state.isOwnProfile) {
                {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(start = sidePadding, end = sidePadding, top = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        when (actionMode) {
                            ProfileDetailActionMode.Grid -> {
                                likeBack?.let { offer -> LikeBackAction(done = offer.done, onLikeBack = onLikeBack, feedback = offer.feedback) }
                                ProfileActions(
                                    allowGridMessages = profile.allowGridMessages,
                                    allowFlirts = profile.allowFlirts,
                                    allowAlbumRequests = profile.allowAlbumRequests,
                                    privateAlbumAccessStatus = profile.privateAlbumAccessStatus,
                                    isSendingFlirt = state.isSendingFlirt,
                                    isRequestingAlbum = state.isRequestingAlbum,
                                    isLoadingPrivateAlbum = state.isLoadingPrivateAlbum,
                                    flirtFeedback = state.flirtFeedback,
                                    albumFeedback = state.albumFeedback,
                                    profileLinkAction = profileLinkAction,
                                    onMessage = onMessage,
                                    onSpark = onSpark,
                                    onRequestAlbum = onRequestAlbum,
                                    onViewPrivateAlbum = onViewPrivateAlbum,
                                    onInviteProfileLink = onInviteProfileLink,
                                    composer = composer,
                                    messagingUnavailableReason = profile.messagingUnavailableReason,
                                    onVerifyToMessage = onVerifyToMessage,
                                    composerFocusRequester = composerFocus,
                                )
                            }

                            ProfileDetailActionMode.SwipeUnmatched -> {
                                SwipeProfileActions(
                                    isSubmitting = isSwipeSubmitting,
                                    onPass = onSwipePass,
                                    onLike = onSwipeLike,
                                )
                            }

                            ProfileDetailActionMode.SwipeMatched -> {
                                MatchedSwipeProfileActions(onMessage = onMessage)
                            }
                        }
                    }
                }
            } else {
                null
            },
    ) {
        ProfileHero(
            displayName = displayName,
            age = profile?.displayAge,
            verified = profile?.verified == true,
            // Server-computed, and only meaningful while the partner mini is visible.
            coupleVerified = profile?.coupleVerified == true && profile.linkedPartner != null,
            // Prefer the server-hydrated presence on the fetched profile (accurate from any
            // entry point, including Activity/Hub where the synthesized card has online=false);
            // fall back to the card's flag while the profile is still loading.
            online = profile?.online ?: card.online,
            distanceLabel = distanceLabel,
            neighborhood = profile?.neighborhood,
            photos = photos,
            pagerState = heroPager,
            beingReviewedPhotoUrls =
                state.ownPreviewPhotos
                    .filter { it.beingReviewed }
                    .map { it.url }
                    .toSet(),
            // The Grid tile's key, so the first page paints the cached small photo while the original loads.
            firstPhotoPlaceholderCacheKey =
                if (!ownPreview) profile?.profilePhotoThumbnailCacheKey ?: card.thumbnailCacheKey else null,
            onDismiss = onDismiss,
            onHideClick = { showHideConfirm = true },
            onBlockClick = { showBlockConfirm = true },
            onReportClick = { showReportDialog = true },
            isOwnProfile = state.isOwnProfile,
            onInviteProfileLink =
                profileLinkAction
                    ?.takeIf { it.offeredInMenu && it.enabled && !it.isSubmitting }
                    ?.let { onInviteProfileLink },
            lastActiveLabel = LastActiveBucket.labelFor(profile?.lastActive),
            favorite = profile?.favorite == true,
            onToggleFavorite = onToggleFavorite?.takeIf { profile != null },
            photosByTap = photosByTap,
            onRemoveFromActivity = onRemoveFromActivity,
            onOpenPhoto = { photoViewerOpen = true }.takeIf { photos.isNotEmpty() },
        )
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = sidePadding),
            verticalArrangement = Arrangement.spacedBy(PynapliSheetTokens.SectionSpacing),
        ) {
            if (pineappleLike) PineappleLikeSection(note = pineappleNote?.takeIf { it.isNotBlank() })

            when {
                state.isLoading -> {
                    Box(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(vertical = 20.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                    }
                }

                state.errorMessage != null -> {
                    Text(
                        text = state.errorMessage,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }

                profile != null -> {
                    profile.metInPersonBadgeUi()?.let { badge -> MetInPersonBadgeRow(badge) }
                    ProfileFacts(profileState = state, onOpenLinkedPartner = onOpenLinkedPartner)
                    if (state.isOwnProfile) {
                        OwnProfilePreviewNote()
                    }
                    state.reportFeedback?.let { feedback ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Check,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = feedback,
                                color = MaterialTheme.colorScheme.primary,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    PrivateAlbumPreview(
                        items = state.privateAlbumItems,
                        isLoading = state.isLoadingPrivateAlbum,
                        onReportAlbum = onReportAlbum?.let { { albumId -> reportAlbumId = albumId } },
                    )
                }
            }
        }
    }

    if (photoViewerOpen && photos.isNotEmpty()) {
        ProfilePhotoViewer(
            photos = photos,
            initialPage = heroPager.currentPage,
            // Every page, so the hero is on the viewer's photo whichever way it closes (button, back, Esc, drag).
            onPageChange = { page -> if (page != heroPager.currentPage) heroScope.launch { heroPager.scrollToPage(page) } },
            onDismiss = {
                photoViewerOpen = false
                afterPhotoViewer = { currentOnPhotoViewerClosed() }
            },
            onMessage =
                when (viewerMessage) {
                    ViewerMessageTarget.None -> null
                    ViewerMessageTarget.Message -> {
                        {
                            photoViewerOpen = false
                            onMessage()
                        }
                    }
                    ViewerMessageTarget.FocusComposer -> {
                        {
                            photoViewerOpen = false
                            afterPhotoViewer = { runCatching { composerFocus.requestFocus() } }
                        }
                    }
                },
        )
    }

    if (showBlockConfirm) {
        BlockConfirmDialog(
            displayName = displayName,
            isBlocking = state.isBlocking,
            onConfirm = { choice ->
                showBlockConfirm = false
                onBlock(choice)
            },
            onDismiss = { showBlockConfirm = false },
            linkedPartnerName = state.blockPartnerOffer?.let { it.displayName?.takeIf(String::isNotBlank) ?: "their partner" },
        )
    }

    if (showHideConfirm) {
        HideProfileConfirmDialog(
            displayName = displayName,
            isHiding = state.isHiding,
            onConfirm = {
                showHideConfirm = false
                onHide()
            },
            onDismiss = { showHideConfirm = false },
        )
    }

    reportAlbumId?.let { albumId ->
        ReportCategoryDialog(
            isSubmitting = state.isReporting,
            title = "Report this album",
            onSubmit = { category, _ ->
                reportAlbumId = null
                onReportAlbum?.invoke(albumId, category)
            },
            onDismiss = { reportAlbumId = null },
        )
    }

    if (showReportDialog) {
        ReportCategoryDialog(
            isSubmitting = state.isReporting,
            onSubmit = { category, note ->
                showReportDialog = false
                onReport(category, note)
            },
            onDismiss = { showReportDialog = false },
        )
    }
}

/** Read-only footer shown when a viewer previews their OWN public profile from the Hub. */
@Composable
private fun OwnProfilePreviewNote() {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = Icons.Filled.Visibility,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = "This is how your profile looks to others. Tap close when you're done.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
    }
}

/** S2-3b: the Pineapple Like this person sent the viewer, with its full note when there is one (from Swipe). */
@Composable
private fun PineappleLikeSection(note: String?) {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .testTag(PROFILE_PINEAPPLE_LIKE_TAG)
                .clip(PynapliShape.CardShape)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.Star,
                contentDescription = null,
                tint = PynapliColors.Accent,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = "Sent you a Pineapple Like",
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
            )
        }
        if (note != null) {
            Text(
                text = note,
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag(PROFILE_PINEAPPLE_NOTE_TAG),
            )
        }
    }
}

// Frames over which focus is handed back after the photo viewer closes (see afterPhotoViewer).
private const val FOCUS_HANDBACK_FRAMES = 10

internal const val PROFILE_PINEAPPLE_LIKE_TAG = "profile-pineapple-like"
internal const val PROFILE_PINEAPPLE_NOTE_TAG = "profile-pineapple-note"
