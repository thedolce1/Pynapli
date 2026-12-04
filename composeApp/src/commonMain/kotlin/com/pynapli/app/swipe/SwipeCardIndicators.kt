package com.pynapli.app.swipe

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliShape
import com.pynapli.app.design.VerifiedBadge
import com.pynapli.app.design.handCursor
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.CheckCircle
import com.pynapli.app.design.icons.filled.Person
import com.pynapli.app.design.icons.filled.Star
import com.pynapli.app.grid.PartnerMarkCaption
import com.pynapli.app.media.rememberCachedImageModel

@Composable
internal fun PhotoCarouselIndicators(
    count: Int,
    currentPage: Int,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .testTag(SwipeTestTags.PHOTO_CAROUSEL_INDICATORS),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        repeat(count) { index ->
            val active = index == currentPage
            Box(
                modifier =
                    Modifier
                        .weight(1f)
                        .height(3.dp)
                        .clip(PynapliShape.PillShape)
                        .background(if (active) PynapliColors.OnPhotoStroke else PynapliColors.OnPhotoIndicatorInactive),
            )
        }
    }
}

@Composable
internal fun SwipeOnlineDot(modifier: Modifier = Modifier) {
    Box(
        modifier =
            modifier
                .testTag(SwipeTestTags.ONLINE_DOT)
                .size(10.dp)
                .clip(CircleShape)
                .background(PynapliColors.Success)
                .border(1.dp, PynapliColors.Black, CircleShape)
                .semantics { contentDescription = "Online" },
    )
}

@Composable
internal fun SwipeVerifiedBadge(modifier: Modifier = Modifier) {
    Icon(
        imageVector = Icons.Filled.CheckCircle,
        contentDescription = "Verified",
        tint = PynapliColors.Info,
        modifier =
            modifier
                .testTag(SwipeTestTags.VERIFIED_BADGE)
                .size(18.dp),
    )
}

@Composable
internal fun SwipeVisitingPill(
    modifier: Modifier = Modifier,
    // "Visiting" for active travel, "Visiting 3–5 Dec" for an announced trip (S2-4b, visitingLabel).
    text: String = "Visiting",
) {
    // SWIPE_IMPLEMENTATION_SPEC L348: marks targets who are in the viewer's
    // area via travel mode, not physically local. Subtle pill rather than a
    // hard badge so it reads as context, not a tier signal.
    Text(
        text = text,
        maxLines = 1,
        color = PynapliColors.OnPhotoPrimary,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.SemiBold,
        modifier =
            modifier
                .testTag(SwipeTestTags.VISITING_PILL)
                .clip(PynapliShape.PillShape)
                .background(PynapliColors.WarmBrown.copy(alpha = 0.8f))
                .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

/**
 * S2-2: on a card the server marked beyond the viewer's reach. Context, not a lock: the like is still
 * sent (founder decision 2026-12-02), and the deck line says how far the viewer's reach goes.
 */
@Composable
internal fun SwipeNeedsSelectPill(modifier: Modifier = Modifier) {
    Text(
        text = "Needs Select",
        color = PynapliColors.OnPhotoPrimary,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.SemiBold,
        modifier =
            modifier
                .testTag(SwipeTestTags.NEEDS_SELECT_PILL)
                .clip(PynapliShape.PillShape)
                .background(PynapliColors.Black.copy(alpha = 0.6f))
                .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

/**
 * S2-3: a quiet label on a card the server dealt because the deck ran thin and it relaxed one of the
 * viewer's soft filters (`outsideYourFilters`). Informational only: not clickable.
 */
@Composable
internal fun SwipeOutsideFiltersTag(modifier: Modifier = Modifier) {
    Text(
        text = "Outside your filters",
        color = PynapliColors.OnPhotoPrimary,
        style = MaterialTheme.typography.labelSmall,
        modifier =
            modifier
                .testTag(SwipeTestTags.OUTSIDE_FILTERS_TAG)
                .clip(PynapliShape.PillShape)
                .background(PynapliColors.Black.copy(alpha = 0.45f))
                .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

/**
 * S2-3b: this person sent the viewer a Pineapple Like (Tinder's Super Like model). The sender chose to
 * be seen, so the card says so openly, in the Pineapple Like button's look (gold star). Not clickable.
 */
@Composable
internal fun SwipePineappleBadge(modifier: Modifier = Modifier) {
    Row(
        modifier =
            modifier
                .testTag(SwipeTestTags.PINEAPPLE_BADGE)
                // One announcement for the pill (the star and the label are decoration).
                .clearAndSetSemantics { contentDescription = PINEAPPLE_BADGE_DESCRIPTION }
                .clip(PynapliShape.PillShape)
                .background(PynapliColors.OnPhotoBadgeFill)
                .border(1.dp, PynapliColors.Accent, PynapliShape.PillShape)
                .padding(horizontal = 8.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Filled.Star,
            contentDescription = null,
            tint = PynapliColors.Accent,
            modifier = Modifier.size(14.dp),
        )
        Text(
            text = "Pineapple Like",
            color = PynapliColors.Accent,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

/**
 * S2-3b: the note sent with a Pineapple Like, on the card under its badge (three lines at most; the
 * profile sheet shows it in full). Not clickable: the card's bottom tap zone opens the profile.
 */
@Composable
internal fun SwipePineappleNote(
    note: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = note,
        color = PynapliColors.OnPhotoPrimary,
        style = MaterialTheme.typography.bodySmall,
        maxLines = 3,
        overflow = TextOverflow.Ellipsis,
        modifier =
            modifier
                .testTag(SwipeTestTags.PINEAPPLE_NOTE)
                .widthIn(max = 260.dp)
                .clip(PynapliShape.CardShape)
                .background(PynapliColors.OnPhotoBadgeFill)
                .padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

internal const val PINEAPPLE_BADGE_DESCRIPTION = "Sent you a Pineapple Like"

@Composable
internal fun SwipeLinkedPartnerBadge(
    thumbnailUrl: String?,
    thumbnailCacheKey: String? = null,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    coupleVerified: Boolean = false,
    onClick: (() -> Unit)? = null,
    // The partner's own age and gender mark, "34 · W" (partnerMiniCaption), the Grid tile's look.
    caption: String? = null,
    description: String = "Linked partner",
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        // The couple badge rides on the partner mini, as on the Grid: both partners photo-verified.
        Box {
            SwipeLinkedPartnerCircle(
                thumbnailUrl = thumbnailUrl,
                thumbnailCacheKey = thumbnailCacheKey,
                enabled = enabled,
                onClick = onClick,
                description = description,
            )
            if (coupleVerified) {
                VerifiedBadge(
                    size = 14.dp,
                    contentDescription = "Verified couple",
                    modifier =
                        Modifier
                            .align(Alignment.BottomEnd)
                            .offset(x = 3.dp, y = 3.dp)
                            .testTag(SwipeTestTags.COUPLE_VERIFIED_BADGE)
                            .clip(CircleShape)
                            .background(PynapliColors.OnPhotoBadgeFill),
                )
            }
        }
        if (caption != null) {
            PartnerMarkCaption(caption = caption, tag = SwipeTestTags.LINKED_PARTNER_CAPTION)
        }
    }
}

@Composable
private fun SwipeLinkedPartnerCircle(
    thumbnailUrl: String?,
    thumbnailCacheKey: String?,
    enabled: Boolean,
    onClick: (() -> Unit)?,
    description: String,
) {
    val baseModifier =
        Modifier
            .testTag(SwipeTestTags.LINKED_PARTNER_BADGE)
            .size(34.dp)
            .clip(CircleShape)
    val tappableModifier =
        if (onClick != null && enabled) {
            baseModifier.handCursor().clickable(onClick = onClick)
        } else {
            baseModifier
        }
    Box(
        modifier =
            tappableModifier
                .background(PynapliColors.OnPhotoBadgeFill)
                .border(1.dp, PynapliColors.OnPhotoStroke, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (thumbnailUrl != null) {
            AsyncImage(
                model = rememberCachedImageModel(thumbnailUrl, thumbnailCacheKey),
                contentDescription = description,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Icon(
                imageVector = Icons.Filled.Person,
                contentDescription = description,
                tint = PynapliColors.OnPhotoPrimary,
                modifier = Modifier.size(19.dp),
            )
        }
    }
}
