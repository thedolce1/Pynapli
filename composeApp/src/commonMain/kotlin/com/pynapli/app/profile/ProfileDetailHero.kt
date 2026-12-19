package com.pynapli.app.profile

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.pynapli.app.activity.REMOVE_FROM_ACTIVITY_LABEL
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliPlaceholderGradients
import com.pynapli.app.design.PynapliSemantic
import com.pynapli.app.design.PynapliShape
import com.pynapli.app.design.VerifiedBadge
import com.pynapli.app.design.handCursor
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.Block
import com.pynapli.app.design.icons.filled.Close
import com.pynapli.app.design.icons.filled.Flag
import com.pynapli.app.design.icons.filled.MoreVert
import com.pynapli.app.design.icons.filled.PersonAdd
import com.pynapli.app.design.icons.filled.Star
import com.pynapli.app.design.icons.filled.StarBorder
import com.pynapli.app.design.icons.filled.VisibilityOff
import com.pynapli.app.media.BEING_REVIEWED_LABEL
import com.pynapli.app.media.rememberCachedImageModel
import kotlinx.coroutines.launch

@Composable
internal fun ProfileHero(
    displayName: String,
    age: Int?,
    verified: Boolean,
    online: Boolean,
    distanceLabel: String?,
    neighborhood: String?,
    // The photos (heroPhotos) and the pager over them, hoisted so the photo viewer opens on, and
    // hands back, the same page.
    photos: List<HeroPhoto>,
    pagerState: PagerState,
    onDismiss: () -> Unit,
    onHideClick: () -> Unit,
    onBlockClick: () -> Unit,
    onReportClick: () -> Unit,
    isOwnProfile: Boolean = false,
    onInviteProfileLink: (() -> Unit)? = null,
    coupleVerified: Boolean = false,
    // Coarse server bucket ("Active today"); shown only while the person is not online.
    lastActiveLabel: String? = null,
    favorite: Boolean = false,
    // Null hides the star (own profile, or a surface that doesn't offer Favorites).
    onToggleFavorite: (() -> Unit)? = null,
    // Photos change by tapping the left or right half instead of swiping, so a horizontal swipe is
    // free for the Grid's profile pager (GRID_IMPLEMENTATION_SPEC "Profile open").
    photosByTap: Boolean = false,
    // Own preview only: photos the owner can see that others can't yet (moderation pending).
    beingReviewedPhotoUrls: Set<String> = emptySet(),
    // The key the first photo's small Grid version may already be cached under: painted while the
    // original loads, so opening a profile from the Grid shows the face at once.
    firstPhotoPlaceholderCacheKey: String? = null,
    // AC-7 (A20): opened from Activity; null hides the menu item.
    onRemoveFromActivity: (() -> Unit)? = null,
    // Opens the full-screen photo viewer on the current photo; null = photos don't open.
    onOpenPhoto: (() -> Unit)? = null,
) {
    val lastSeen = lastActiveLabel?.takeUnless { online }
    val currentPhoto = pagerState.currentPage
    val tapZones = photosByTap && photos.size > 1
    val photoScope = rememberCoroutineScope()

    // 4:5 portrait at the sheet's full width, capped to a share of the window so the name row and
    // the top of the next section still show on a short phone.
    val windowHeight =
        with(LocalDensity.current) {
            LocalWindowInfo.current.containerSize.height
                .toDp()
        }
    BoxWithConstraints(
        modifier =
            Modifier
                .fillMaxWidth()
                .testTag(ProfileDetailTags.HERO)
                .semantics { if (photos.size > 1) stateDescription = "Photo ${currentPhoto + 1} of ${photos.size}" }
                .background(PynapliPlaceholderGradients.profileHero),
    ) {
        val heroHeight = minOf(maxWidth * HERO_ASPECT_HEIGHT_PER_WIDTH, windowHeight * HERO_MAX_WINDOW_FRACTION)
        Box(modifier = Modifier.fillMaxWidth().height(heroHeight)) {
            if (photos.isNotEmpty()) {
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize(),
                    userScrollEnabled = !photosByTap,
                ) { page ->
                    AsyncImage(
                        model =
                            rememberCachedImageModel(
                                url = photos[page].url,
                                cacheKey = photos[page].cacheKey,
                                placeholderCacheKey = firstPhotoPlaceholderCacheKey?.takeIf { page == 0 && it != photos[0].cacheKey },
                            ),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        // A tap opens the viewer. On the page itself, not an overlay, so the pager keeps its swipe.
                        modifier = Modifier.fillMaxSize().then(if (tapZones || onOpenPhoto == null) Modifier else openPhotoModifier(onOpenPhoto)),
                    )
                }
            }

            // Bottom scrim so the name/meta stay legible over any photo.
            Box(
                modifier =
                    Modifier
                        .matchParentSize()
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Transparent, PynapliColors.OverlayScrimSoft, PynapliColors.PhotoGradientBottom),
                            ),
                        ),
            )

            if (tapZones) {
                // Thirds: previous, open the viewer, next. Under the top-row buttons in z-order, so the
                // star, menu and close keep their taps.
                Row(modifier = Modifier.matchParentSize().testTag(ProfileDetailTags.PHOTO_TAP_ZONES)) {
                    PhotoTapZone(
                        label = "Previous photo",
                        enabled = pagerState.currentPage > 0,
                        onTap = { photoScope.launch { pagerState.scrollToPage(pagerState.currentPage - 1) } },
                    )
                    PhotoTapZone(
                        label = OPEN_PHOTO_LABEL,
                        enabled = onOpenPhoto != null,
                        onTap = { onOpenPhoto?.invoke() },
                    )
                    PhotoTapZone(
                        label = "Next photo",
                        enabled = pagerState.currentPage < photos.lastIndex,
                        onTap = { photoScope.launch { pagerState.scrollToPage(pagerState.currentPage + 1) } },
                    )
                }
            }

            // Carousel pips (only when there is more than one photo).
            if (photos.size > 1) {
                Row(
                    modifier =
                        Modifier
                            .align(Alignment.TopStart)
                            .fillMaxWidth()
                            .padding(start = 12.dp, end = 12.dp, top = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    photos.indices.forEach { index ->
                        Box(
                            modifier =
                                Modifier
                                    .weight(1f)
                                    .height(3.dp)
                                    .clip(PynapliShape.PillShape)
                                    .background(
                                        if (index == currentPhoto) PynapliColors.OnPhotoStroke else PynapliColors.OnPhotoIndicatorInactive,
                                    ),
                        )
                    }
                }
            }

            if (photos.getOrNull(currentPhoto)?.let { it.url in beingReviewedPhotoUrls } == true) {
                Text(
                    text = BEING_REVIEWED_LABEL,
                    color = PynapliColors.OnPhotoPrimary,
                    style = MaterialTheme.typography.labelMedium,
                    modifier =
                        Modifier
                            .align(Alignment.TopStart)
                            .padding(start = 12.dp, top = 22.dp)
                            .clip(PynapliShape.PillShape)
                            .background(PynapliColors.OnPhotoBadgeFill)
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                            .testTag(ProfileDetailTags.BEING_REVIEWED_BADGE),
                )
            }

            Row(
                modifier =
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!isOwnProfile && onToggleFavorite != null) {
                    FavoriteStarButton(favorite = favorite, onToggle = onToggleFavorite)
                }
                if (!isOwnProfile) {
                    ProfileOverflowMenu(
                        onHideClick = onHideClick,
                        onBlockClick = onBlockClick,
                        onReportClick = onReportClick,
                        onInviteProfileLink = onInviteProfileLink,
                        onRemoveFromActivity = onRemoveFromActivity,
                    )
                }

                IconButton(
                    onClick = onDismiss,
                    modifier =
                        Modifier
                            .size(42.dp)
                            .clip(CircleShape)
                            .background(PynapliColors.OverlayScrim)
                            .handCursor(),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = "Close profile",
                        tint = PynapliColors.OnPhotoPrimary,
                    )
                }
            }

            Column(
                modifier =
                    Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = displayName,
                        color = PynapliColors.OnPhotoPrimary,
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    age?.let { value ->
                        Text(
                            text = value.toString(),
                            color = PynapliColors.OnPhotoSecondary,
                            style = MaterialTheme.typography.headlineSmall,
                            // Manrope ships Normal..Bold only (UI-2); Normal is the lightest real weight.
                            fontWeight = FontWeight.Normal,
                        )
                    }
                    if (verified) {
                        VerifiedBadge(size = 18.dp)
                    }
                }

                if (coupleVerified) {
                    // Both linked partners are photo-verified (TRUST_AND_SAFETY_SPEC).
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        modifier = Modifier.semantics(mergeDescendants = true) {},
                    ) {
                        VerifiedBadge(size = 14.dp, contentDescription = null)
                        Text(
                            text = "Verified couple",
                            color = PynapliColors.OnPhotoPrimary,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }

                if (online || lastSeen != null || distanceLabel != null || neighborhood != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        if (online) {
                            Box(
                                modifier =
                                    Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(PynapliSemantic.Online),
                            )
                            Text(
                                text = "Online",
                                color = PynapliSemantic.Online,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        lastSeen?.let { label ->
                            Text(
                                text = label,
                                color = PynapliColors.OnPhotoSecondary,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                modifier = Modifier.testTag(ProfileDetailTags.LAST_SEEN),
                            )
                        }
                        var precededBySegment = online || lastSeen != null
                        distanceLabel?.let {
                            if (precededBySegment) {
                                MetaDivider()
                            }
                            Text(
                                text = it,
                                color = PynapliColors.OnPhotoPrimary,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                            )
                            precededBySegment = true
                        }
                        // User-declared neighborhood ("distance · hood · Online"). Self-described,
                        // never derived from GPS, so it doesn't narrow the person's exact location.
                        neighborhood?.let { hood ->
                            if (precededBySegment) {
                                MetaDivider()
                            }
                            Text(
                                text = hood,
                                color = PynapliColors.OnPhotoPrimary,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                        }
                    }
                }
            }
        }
    }
}

private const val HERO_ASPECT_HEIGHT_PER_WIDTH = 1.25f
private const val HERO_MAX_WINDOW_FRACTION = 0.55f

internal const val OPEN_PHOTO_LABEL = "Open photo"

/**
 * The whole photo as one "Open photo" button (no ripple over a photo). Like the tap zones it never takes
 * keyboard focus: a mouse click would otherwise pull focus off the Grid pager's surface, and after the
 * viewer closes it lands back here and is dropped, leaving Left/Right dead. Screen readers keep the action.
 */
private fun openPhotoModifier(onOpen: () -> Unit): Modifier =
    Modifier
        .focusProperties { canFocus = false }
        .handCursor()
        .clickable(interactionSource = null, indication = null, onClickLabel = OPEN_PHOTO_LABEL, role = Role.Button, onClick = onOpen)
        .semantics { contentDescription = OPEN_PHOTO_LABEL }

/** A third of the hero photo: a tap moves one photo back or forward, or opens the viewer. */
@Composable
private fun RowScope.PhotoTapZone(
    label: String,
    enabled: Boolean,
    onTap: () -> Unit,
) {
    val interactions = remember { MutableInteractionSource() }
    Box(
        modifier =
            Modifier
                .weight(1f)
                .fillMaxHeight()
                // Never focusable (see openPhotoModifier): the pager surface keeps the arrow keys.
                .focusProperties { canFocus = false }
                .handCursor(enabled = enabled)
                .clickable(
                    interactionSource = interactions,
                    indication = null,
                    enabled = enabled,
                    onClickLabel = label,
                    role = Role.Button,
                    onClick = onTap,
                ).semantics { contentDescription = label },
    )
}

internal object ProfileDetailTags {
    const val FAVORITE = "profile-detail-favorite"
    const val PHOTO_TAP_ZONES = "profile-detail-photo-tap-zones"
    const val LAST_SEEN = "profile-detail-last-seen"
    const val LIKE_BACK = "profile-detail-like-back"
    const val LIKE_BACK_FEEDBACK = "profile-detail-like-back-feedback"
    const val HERO = "profile-detail-hero"
    const val BIO = "profile-detail-bio"
    const val INTO = "profile-detail-into"
    const val INTO_SHOW_ALL = "profile-detail-into-show-all"
    const val BOUNDARIES = "profile-detail-boundaries"
    const val PARTNER = "profile-detail-partner"
    const val MORE_ABOUT = "profile-detail-more-about"
    const val MORE_ABOUT_HEADER = "profile-detail-more-about-header"
    const val IN_COMMON = "profile-detail-in-common"
    const val PARTNER_SUMMARY = "profile-detail-partner-summary"
    const val BEING_REVIEWED_BADGE = "profile-detail-being-reviewed"
}

/** Private Favorites star (GRID_IMPLEMENTATION_SPEC "Favorites"): the other person is never told. */
@Composable
private fun FavoriteStarButton(
    favorite: Boolean,
    onToggle: () -> Unit,
) {
    IconButton(
        onClick = onToggle,
        modifier =
            Modifier
                .size(42.dp)
                .clip(CircleShape)
                .background(PynapliColors.OverlayScrim)
                .handCursor()
                .testTag(ProfileDetailTags.FAVORITE),
    ) {
        Icon(
            imageVector = if (favorite) Icons.Filled.Star else Icons.Filled.StarBorder,
            contentDescription = if (favorite) "Remove from Favorites" else "Add to Favorites",
            tint = if (favorite) PynapliColors.Accent else PynapliColors.OnPhotoPrimary,
        )
    }
}

/** Mid-dot "·" separator between profile meta segments (online · distance · hood). */
@Composable
private fun MetaDivider() {
    Text(
        text = "·",
        color = PynapliColors.OnPhotoPrimary,
        style = MaterialTheme.typography.bodyMedium,
    )
}

@Composable
private fun ProfileOverflowMenu(
    onHideClick: () -> Unit,
    onBlockClick: () -> Unit,
    onReportClick: () -> Unit,
    onInviteProfileLink: (() -> Unit)?,
    onRemoveFromActivity: (() -> Unit)? = null,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(
            onClick = { expanded = true },
            modifier =
                Modifier
                    .size(42.dp)
                    .clip(CircleShape)
                    .background(PynapliColors.OverlayScrim)
                    .handCursor(),
        ) {
            Icon(
                imageVector = Icons.Filled.MoreVert,
                contentDescription = "More options",
                tint = PynapliColors.OnPhotoPrimary,
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            onRemoveFromActivity?.let { remove ->
                DropdownMenuItem(
                    text = { Text(REMOVE_FROM_ACTIVITY_LABEL) },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    },
                    onClick = {
                        expanded = false
                        remove()
                    },
                    modifier = Modifier.handCursor(),
                )
            }
            onInviteProfileLink?.let { invite ->
                DropdownMenuItem(
                    text = { Text("Invite to link as partners") },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Filled.PersonAdd,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    },
                    onClick = {
                        expanded = false
                        invite()
                    },
                    modifier = Modifier.handCursor(),
                )
            }
            DropdownMenuItem(
                text = { Text("Hide") },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Filled.VisibilityOff,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                },
                onClick = {
                    expanded = false
                    onHideClick()
                },
                modifier = Modifier.handCursor(),
            )
            DropdownMenuItem(
                text = { Text("Block") },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Filled.Block,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                    )
                },
                onClick = {
                    expanded = false
                    onBlockClick()
                },
                modifier = Modifier.handCursor(),
            )
            DropdownMenuItem(
                text = { Text("Report") },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Filled.Flag,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                },
                onClick = {
                    expanded = false
                    onReportClick()
                },
                modifier = Modifier.handCursor(),
            )
        }
    }
}
