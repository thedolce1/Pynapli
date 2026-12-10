package com.pynapli.app.activity

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliShape
import com.pynapli.app.design.handCursor
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.Close
import com.pynapli.app.time.relativeTimeLabel
import com.pynapli.shared.distance.formatDistanceForUnit
import com.pynapli.shared.network.dto.ActivityEventDto

internal const val PLAYING_TONIGHT_SOURCE = "playing_tonight"
internal const val VIA_PLAYING_TONIGHT_TEST_TAG = "activity-via-playing-tonight"

/** AC-7 (A20): the one name for removing a row, on the Requests X and in the profile sheet's menu. */
const val REMOVE_FROM_ACTIVITY_LABEL = "Remove from Activity"

/** A14: what a row's tap does, for screen readers. */
internal const val OPEN_PROFILE_LABEL = "Open profile"

internal object ActivityRowTags {
    fun row(eventId: String): String = "activity-row-$eventId"
}

/** The note a Pineapple Like carried, shown on its row/tile. */
internal const val ACTIVITY_LIKE_NOTE_TEST_TAG = "activity-like-note"

@Composable
internal fun ActivityRow(
    item: ActivityEventDto,
    pendingAction: Boolean,
    distanceUnit: String,
    onAlbumRequestDecision: (String, Boolean) -> Unit,
    onOpenMatch: (ActivityEventDto) -> Unit,
    onOpenPartnerChatInvite: (String) -> Unit,
    onOpenPsync: (String) -> Unit,
    onLikeBack: (ActivityEventDto) -> Unit,
    likedBackEventIds: Set<String>,
    // AC-7 (A20): removes the row with an Undo (ActivityStateHolder.removeFromActivity).
    onRemoveEvent: (String) -> Unit,
    onOpenProfile: (ActivityEventDto) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val distanceLabel =
        formatDistanceForUnit(
            distanceMeters = item.distanceMeters,
            fallbackLabel = item.distanceLabel,
            distanceUnit = distanceUnit,
        )
    val isNew = item.isUnreadBadgeActivity()

    // A14: tapping the row (avatar, name, what they did) opens their profile, as on Grindr. The clickable reads the
    // row as one item; Deny/Grant, invite and X stay their own buttons and take their own taps. The profile fetch is
    // the server's call: one it won't show reads as an error in the sheet.
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .background(
                    if (isNew) {
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.07f)
                    } else {
                        Color.Transparent
                    },
                ).handCursor()
                .clickable(onClickLabel = OPEN_PROFILE_LABEL) { onOpenProfile(item) }
                .testTag(ActivityRowTags.row(item.eventId))
                .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ActivityAvatar(photoUrl = item.actorPhotoUrl, photoCacheKey = item.actorPhotoCacheKey)
        Column(modifier = Modifier.weight(1f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = item.displayNames(),
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (isNew) {
                    ActivityNewPill()
                }
                Text(
                    text = relativeTimeLabel(item.occurredAt),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = item.activityText(),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                distanceLabel?.let { distance ->
                    Text(
                        text = distance,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                    )
                }
            }
            item.noteText?.let { note ->
                Text(
                    text = "\u201C$note\u201D",
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.bodyMedium,
                    fontStyle = FontStyle.Italic,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp).testTag(ACTIVITY_LIKE_NOTE_TEST_TAG),
                )
            }
            if (item.source == PLAYING_TONIGHT_SOURCE) {
                ViaPlayingTonightChip()
            }
            AlbumRequestActions(
                item = item,
                pendingAction = pendingAction,
                onAlbumRequestDecision = onAlbumRequestDecision,
            )
            ActivityPrimaryAction(
                item = item,
                onOpenMatch = onOpenMatch,
                onOpenPartnerChatInvite = onOpenPartnerChatInvite,
                onOpenPsync = onOpenPsync,
                onLikeBack = onLikeBack,
                likedBackEventIds = likedBackEventIds,
                onOpenProfile = onOpenProfile,
            )
        }
        IconButton(
            onClick = { onRemoveEvent(item.eventId) },
            modifier =
                Modifier
                    // Compact 36dp visual, >=48dp touch target.
                    .minimumInteractiveComponentSize()
                    .size(36.dp)
                    .clip(CircleShape)
                    .handCursor(),
        ) {
            Icon(
                imageVector = Icons.Filled.Close,
                contentDescription = REMOVE_FROM_ACTIVITY_LABEL,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/**
 * Small accent caption surfaced when a flirt originated from the Playing Tonight surface
 * (PLAYING_TONIGHT_SPEC: "Activity labels 'via Playing Tonight' where appropriate").
 */
@Composable
private fun ViaPlayingTonightChip() {
    Text(
        text = "via Playing Tonight",
        color = PynapliColors.Accent,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
        modifier =
            Modifier
                .padding(top = 4.dp)
                .clip(PynapliShape.PillShape)
                .background(PynapliColors.Accent.copy(alpha = 0.12f))
                .padding(horizontal = 8.dp, vertical = 2.dp)
                .testTag(VIA_PLAYING_TONIGHT_TEST_TAG),
    )
}
