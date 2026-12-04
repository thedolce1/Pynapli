package com.pynapli.app.swipe

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliShape
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.DarkMode
import com.pynapli.app.grid.LifestyleTag
import com.pynapli.app.profile.intentLabel
import com.pynapli.app.profile.logisticsTagLabel
import com.pynapli.shared.network.dto.SwipeCardDto
import com.pynapli.shared.profile.ProfileTagSet
import com.pynapli.shared.profile.ProfileTaxonomies
import com.pynapli.shared.profile.inCommonTags

/** S2-4b: the card's tags as the shared in-common rule reads them (what the peek shows). */
internal fun SwipeCardDto.toProfileTagSet(): ProfileTagSet =
    ProfileTagSet(
        lifestyleTags = lifestyleTags,
        experienceLevel = experienceLevel,
        logisticsTags = logisticsTags,
        intents = intents,
    )

/**
 * S2-4b "In common": the labels of the card's tags the viewer's own profile shares, swinger-first
 * (swap/room and other lifestyle terms, experience, intents, logistics). Only what the server sent is
 * read (shared [inCommonTags]); unknown lifestyle tokens are dropped as on the peek, so the count is
 * of labels that can show. Empty without the viewer's tags (not loaded yet, or a Psync card).
 */
internal fun swipeInCommonLabels(
    viewer: ProfileTagSet?,
    card: SwipeCardDto,
): List<String> {
    if (viewer == null) return emptyList()
    val shared = inCommonTags(viewer.cleaned(), card.toProfileTagSet())
    return buildList {
        shared.lifestyleTags.filter { it.inCommon }.forEach { match -> LifestyleTag.fromServerValue(match.token)?.let { add(it.label) } }
        if (shared.experienceInCommon) LifestyleTag.fromServerValue(card.experienceLevel)?.let { add(it.label) }
        shared.intents.filter { it.inCommon }.forEach { add(intentLabel(it.token)) }
        shared.logisticsTags.filter { it.inCommon }.forEach { add(logisticsTagLabel(it.token)) }
    }.distinct()
}

/** The viewer's own tags cleaned as the server cleans the card's: trimmed, blanks dropped, distinct. */
internal fun ProfileTagSet.cleaned(): ProfileTagSet =
    ProfileTagSet(
        lifestyleTags = lifestyleTags.cleanTags(),
        experienceLevel = experienceLevel?.trim()?.takeIf { it.isNotEmpty() },
        logisticsTags = logisticsTags.cleanTags(),
        intents = intents.cleanTags(),
    )

private fun List<String>.cleanTags(): List<String> = map { it.trim() }.filter { it.isNotEmpty() }.distinct()

/**
 * The card's travel label: active travel keeps "Visiting"; an announced trip into the viewer's area
 * reads "Visiting 3–5 Dec" (the Grid's date format, [tripDateRange]). Null for neither.
 */
internal fun SwipeCardDto.visitingLabel(): String? {
    if (visiting) return "Visiting"
    val from = visitingFrom ?: return null
    return "Visiting ${tripDateRange(from, visitingUntil ?: from)}"
}

/** Screen-reader text for the age and gender mark: "34, woman" (no mark for an unknown key). */
internal fun swipeAgeGenderDescription(
    age: Int?,
    gender: String?,
): String {
    val genderLabel = gender?.takeIf { it in ProfileTaxonomies.genderKeys }?.let { ProfileTaxonomies.genderLabel(it)?.lowercase() }
    return listOfNotNull(age?.toString(), genderLabel).joinToString(", ")
}

/** The most "In common" chips a card shows; the rest is "+N". */
internal const val SWIPE_IN_COMMON_MAX_CHIPS = 3

/** PLAYING_TONIGHT_SPEC: a live session, the Grid tile's moon badge as a small labelled pill. */
@Composable
internal fun SwipeTonightPill(modifier: Modifier = Modifier) {
    Row(
        modifier =
            modifier
                .testTag(SwipeTestTags.TONIGHT_PILL)
                .clip(PynapliShape.PillShape)
                .background(PynapliColors.OnPhotoBadgeFill)
                .border(1.dp, PynapliColors.Accent, PynapliShape.PillShape)
                .padding(horizontal = 7.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Filled.DarkMode,
            contentDescription = null,
            tint = PynapliColors.Accent,
            modifier = Modifier.size(11.dp),
        )
        Text(
            text = "Playing tonight",
            color = PynapliColors.OnPhotoPrimary,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

/** "New": the server's Fresh rule, the Grid tile's gold tag. */
@Composable
internal fun SwipeNewMarker(modifier: Modifier = Modifier) {
    Text(
        text = "New",
        color = PynapliColors.TextInverse,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
        modifier =
            modifier
                .testTag(SwipeTestTags.NEW_MARKER)
                .clip(PynapliShape.PillShape)
                .background(PynapliColors.Accent)
                .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

/**
 * S2-4b "In common" (Tinder Passions / Feeld shared desires): a quiet one-line row in the card footer,
 * up to [SWIPE_IN_COMMON_MAX_CHIPS] chips and "+N". Nothing at all when [labels] is empty. Neutral
 * on-photo chips, never gold: the shared tags are context, not a premium signal.
 */
@Composable
internal fun SwipeInCommonRow(
    labels: List<String>,
    modifier: Modifier = Modifier,
) {
    if (labels.isEmpty()) return
    val shown = labels.take(SWIPE_IN_COMMON_MAX_CHIPS)
    val more = labels.size - shown.size
    Row(
        modifier = modifier.fillMaxWidth().testTag(SwipeTestTags.IN_COMMON_ROW),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "In common",
            color = PynapliColors.OnPhotoSecondary,
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
        )
        shown.forEach { label ->
            SwipeInCommonChip(
                text = label,
                modifier = Modifier.weight(1f, fill = false).testTag(SwipeTestTags.IN_COMMON_CHIP),
            )
        }
        if (more > 0) {
            SwipeInCommonChip(
                text = "+$more",
                modifier =
                    Modifier
                        .testTag(SwipeTestTags.IN_COMMON_MORE)
                        .clearAndSetSemantics { contentDescription = "$more more in common" },
            )
        }
    }
}

@Composable
private fun SwipeInCommonChip(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        color = PynapliColors.OnPhotoPrimary,
        style = MaterialTheme.typography.labelSmall,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier =
            modifier
                .clip(PynapliShape.PillShape)
                .background(PynapliColors.OnPhotoBadgeFill)
                .border(1.dp, PynapliColors.OnPhotoChipStroke, PynapliShape.PillShape)
                .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}
