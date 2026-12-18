package com.pynapli.app.profile

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliPill
import com.pynapli.app.design.PynapliShape
import com.pynapli.app.design.handCursor
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.automirrored.filled.ArrowForward
import com.pynapli.app.design.icons.filled.Check
import com.pynapli.app.design.icons.filled.Person
import com.pynapli.app.grid.Boundary
import com.pynapli.app.grid.BoundaryStance
import com.pynapli.app.grid.GridLinkedPartnerUi
import com.pynapli.app.grid.Intent
import com.pynapli.app.grid.LifestyleGroup
import com.pynapli.app.grid.LifestyleTag
import com.pynapli.app.grid.LogisticsTag
import com.pynapli.app.grid.discoveryTagLabel
import com.pynapli.app.media.rememberCachedImageModel
import com.pynapli.shared.network.dto.LinkedPartnerMiniDto
import com.pynapli.shared.network.dto.ProfileDto
import com.pynapli.shared.network.dto.PublicProfileDto
import com.pynapli.shared.profile.ProfileTagSet
import com.pynapli.shared.profile.ProfileTaxonomies
import com.pynapli.shared.profile.inCommonTags

@Composable
internal fun ProfileFacts(
    profileState: ProfileDetailUiState,
    onOpenLinkedPartner: (GridLinkedPartnerUi) -> Unit = {},
) {
    val card = profileState.selectedCard ?: return
    val profile = profileState.profile ?: return
    val viewerTags = profileState.viewerTags
    // G3-A: the tags the viewer shares come first and are marked "in common". Only what the server
    // sent is reordered; nothing is added, so any lifestyle gating stays exactly as it was.
    val rows =
        remember(profile, viewerTags) {
            lifestyleRows(profile.experienceLevel, profile.lifestyleTags, profile.boundaries, viewerTags)
        }
    val into = remember(rows) { intoTags(rows) }
    val boundaryRows = remember(rows) { rows.filter { it.label in boundaryRowLabels } }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        profile.bio?.takeIf { it.isNotBlank() }?.let { bio ->
            Text(
                text = bio,
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag(ProfileDetailTags.BIO),
            )
        }

        if (into.isNotEmpty()) {
            IntoSection(into)
        }

        if (boundaryRows.isNotEmpty()) {
            LifestyleFactRows(boundaryRows, Modifier.testTag(ProfileDetailTags.BOUNDARIES))
        }

        LinkedPartnerSection(
            linkedPartner = profile.linkedPartner,
            cardLinkedPartner = card.linkedPartner,
            onOpenLinkedPartner = onOpenLinkedPartner,
        )

        MoreAboutMe(profileState = profileState, rows = rows)
    }
}

/** "More about me": the chips, experience and logistics/intent tags, collapsed until tapped. */
@Composable
private fun MoreAboutMe(
    profileState: ProfileDetailUiState,
    rows: List<LifestyleFactRow>,
) {
    val card = profileState.selectedCard ?: return
    val profile = profileState.profile ?: return
    var expanded by remember(profileState.profile?.userId) { mutableStateOf(false) }
    val chips =
        remember(profile, card.linkedPartner) {
            buildList {
                // Age now lives next to the name in the hero; keep it out of the chip row.
                add(discoveryTagLabel(profile.discoveryStyle))
                profile.relationshipContext?.let { add(it.toDisplayLabel()) }
                // One of the five keys (S2-4c); a legacy or unknown value shows nothing.
                profile.gender?.takeIf { it in ProfileTaxonomies.genderKeys }?.let { add(it.toDisplayLabel()) }
                profile.orientation?.let { add(selfDescribableLabel(it, profile.orientationDetail)) }
                if (profile.linkedPartner != null || card.linkedPartner != null) add("Linked")
                // A "linked" relationship context and an actual linked partner both surface the
                // same label; show it once.
            }.distinct()
        }
    val viewerTags = profileState.viewerTags
    val tagChips =
        remember(profile, viewerTags) {
            val shared = inCommonTags(viewerTags, profile.toProfileTagSet())
            val logistics = shared.logisticsTags.map { match -> ProfileTagChip(logisticsTagLabel(match.token), match.inCommon) }
            val intents = shared.intents.map { match -> ProfileTagChip(intentLabel(match.token), match.inCommon) }
            (logistics + intents).sortedBy { !it.inCommon }
        }
    val experienceRows = remember(rows) { rows.filter { it.label == LifestyleGroup.Experience.label } }

    Column(
        modifier = Modifier.fillMaxWidth().testTag(ProfileDetailTags.MORE_ABOUT),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clip(PynapliShape.CardShape)
                    .handCursor()
                    .clickable(role = Role.Button) { expanded = !expanded }
                    .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }
                    .testTag(ProfileDetailTags.MORE_ABOUT_HEADER)
                    .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "More about me",
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = if (expanded) "Hide" else "Show",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelLarge,
            )
        }
        if (expanded) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                chips.forEach { label ->
                    PynapliPill(
                        text = label,
                        selected = false,
                        leading =
                            if (label == "Linked") {
                                {
                                    Icon(
                                        imageVector = Icons.Filled.Person,
                                        contentDescription = null,
                                        tint = PynapliColors.Accent,
                                        modifier = Modifier.size(14.dp),
                                    )
                                }
                            } else {
                                null
                            },
                    )
                }
            }
            if (experienceRows.isNotEmpty()) {
                LifestyleFactRows(experienceRows)
            }
            if (tagChips.isNotEmpty()) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    tagChips.forEach { chip ->
                        ProfileTagPill(text = chip.label, inCommon = chip.inCommon)
                    }
                }
            }
        }
    }
}

private val intoRowLabels = listOf(LifestyleGroup.Swap, LifestyleGroup.Room, LifestyleGroup.Other).map { it.label }
private val boundaryRowLabels = BoundaryStance.entries.map { it.label }

/** How many "Into" tags show before the "Show all" pill. */
internal const val INTO_COLLAPSED_COUNT = 10

/** The Swap, Room and Other tags of [rows] (not experience, not boundaries), in-common ones first. */
internal fun intoTags(rows: List<LifestyleFactRow>): List<ProfileTagChip> =
    rows
        .filter { it.label in intoRowLabels }
        .flatMap { row -> row.values.map { ProfileTagChip(it, it in row.inCommon) } }
        .sortedBy { !it.inCommon }

/** "Into": the person's lifestyle tags, the first [INTO_COLLAPSED_COUNT] until "Show all" is tapped. */
@Composable
internal fun IntoSection(tags: List<ProfileTagChip>) {
    var showAll by remember(tags) { mutableStateOf(false) }
    val shown = if (showAll) tags else tags.take(INTO_COLLAPSED_COUNT)
    Column(
        modifier = Modifier.fillMaxWidth().testTag(ProfileDetailTags.INTO),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = "Into",
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            shown.forEach { chip -> ProfileTagPill(text = chip.label, inCommon = chip.inCommon) }
            if (!showAll && tags.size > INTO_COLLAPSED_COUNT) {
                PynapliPill(
                    text = "Show all",
                    selected = false,
                    onClick = { showAll = true },
                    modifier = Modifier.testTag(ProfileDetailTags.INTO_SHOW_ALL),
                )
            }
        }
    }
}

private fun selfDescribableLabel(
    key: String,
    detail: String?,
): String =
    if (key == ProfileTaxonomies.SELF_DESCRIBE) {
        detail?.takeIf { it.isNotBlank() } ?: "Self-described"
    } else {
        key.toDisplayLabel()
    }

/** One labeled row of the profile's "Lifestyle" block (e.g. "Swap" -> ["Soft swap"]). */
internal data class LifestyleFactRow(
    val label: String,
    val values: List<String>,
    // The [values] the viewer's own profile shares (they are listed first).
    val inCommon: Set<String> = emptySet(),
)

/** A logistics or intent chip on the profile, and whether the viewer shares it. */
internal data class ProfileTagChip(
    val label: String,
    val inCommon: Boolean,
)

/** The peek's tags as the shared in-common rule reads them. */
internal fun PublicProfileDto.toProfileTagSet(): ProfileTagSet = ProfileTagSet(lifestyleTags = lifestyleTags, experienceLevel = experienceLevel, logisticsTags = logisticsTags, intents = intents)

/** The viewer's own saved tags (the Profile Hub's loaded profile). */
internal fun ProfileDto.toProfileTagSet(): ProfileTagSet = ProfileTagSet(lifestyleTags = lifestyleTags, experienceLevel = experienceLevel, logisticsTags = logisticsTags, intents = intents)

/**
 * A profile tag pill. One the viewer shares draws brighter (the neutral text colour, never the
 * premium gold) with a small check, and screen readers hear "In common" after its label.
 */
@Composable
private fun ProfileTagPill(
    text: String,
    inCommon: Boolean,
) {
    if (!inCommon) {
        PynapliPill(text = text, selected = false)
        return
    }
    val highlight = MaterialTheme.colorScheme.onSurface
    PynapliPill(
        text = text,
        selected = true,
        accent = highlight,
        leading = {
            Icon(
                imageVector = Icons.Filled.Check,
                contentDescription = null,
                tint = highlight,
                modifier = Modifier.size(12.dp),
            )
        },
        modifier =
            Modifier
                .semantics(mergeDescendants = true) { stateDescription = IN_COMMON_DESCRIPTION }
                .testTag(ProfileDetailTags.IN_COMMON),
    )
}

internal const val IN_COMMON_DESCRIPTION = "In common"

/**
 * The person's own lifestyle answers, grouped swinger-first: experience, swap, room, other terms,
 * then boundaries split into "Ask first" and "Not for me". Unknown tokens are dropped.
 */
internal fun lifestyleRows(
    experienceLevel: String?,
    lifestyleTags: List<String>,
    boundaries: List<String>,
    // The viewer's own tags: shared ones go first in each row and are flagged. Null flags nothing.
    viewerTags: ProfileTagSet? = null,
): List<LifestyleFactRow> =
    buildList {
        val shared = inCommonTags(viewerTags, ProfileTagSet(lifestyleTags = lifestyleTags, experienceLevel = experienceLevel))
        val tags = shared.lifestyleTags.mapNotNull { match -> LifestyleTag.fromServerValue(match.token)?.let { tag -> tag to match.inCommon } }
        LifestyleTag.fromServerValue(experienceLevel)?.let { tag ->
            val sharedLabels = if (shared.experienceInCommon) setOf(tag.label) else emptySet()
            add(LifestyleFactRow(LifestyleGroup.Experience.label, listOf(tag.label), inCommon = sharedLabels))
        }
        listOf(LifestyleGroup.Swap, LifestyleGroup.Room, LifestyleGroup.Other).forEach { group ->
            val inGroup = tags.filter { (tag, _) -> tag.group == group }
            if (inGroup.isNotEmpty()) {
                val sharedLabels = inGroup.filter { (_, inCommon) -> inCommon }.mapTo(LinkedHashSet()) { (tag, _) -> tag.label }
                add(LifestyleFactRow(group.label, inGroup.map { (tag, _) -> tag.label }, inCommon = sharedLabels))
            }
        }
        val stances = BoundaryStance.parse(boundaries)
        BoundaryStance.entries.forEach { stance ->
            val labels = Boundary.entries.filter { stances[it] == stance }.map { it.label }
            if (labels.isNotEmpty()) add(LifestyleFactRow(stance.label, labels))
        }
    }

@Composable
private fun LifestyleFactRows(
    rows: List<LifestyleFactRow>,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        rows.forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = row.label,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.width(88.dp),
                )
                FlowRow(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    row.values.forEach { value -> ProfileTagPill(text = value, inCommon = value in row.inCommon) }
                }
            }
        }
    }
}

/**
 * Partner preview line: the linked partner's OWN orientation, experience and swap/room, as
 * declared on their own account ("Bisexual · Experienced · Soft swap"). Null when none is set.
 */
internal fun partnerPreviewSummary(partner: LinkedPartnerMiniDto?): String? {
    partner ?: return null
    val parts =
        buildList {
            partner.orientation?.let { add(selfDescribableLabel(it, partner.orientationDetail)) }
            LifestyleTag.fromServerValue(partner.experienceLevel)?.let { add(it.label) }
            partner.lifestyleTags.mapNotNull { LifestyleTag.fromServerValue(it) }.forEach { add(it.label) }
        }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

internal fun logisticsTagLabel(value: String): String = LogisticsTag.entries.firstOrNull { it.serverValue == value }?.label ?: value.toDisplayLabel()

internal fun intentLabel(value: String): String = Intent.entries.firstOrNull { it.serverValue == value }?.label ?: value.toDisplayLabel()

@Composable
internal fun LinkedPartnerSection(
    linkedPartner: LinkedPartnerMiniDto?,
    cardLinkedPartner: GridLinkedPartnerUi?,
    onOpenLinkedPartner: (GridLinkedPartnerUi) -> Unit,
) {
    val partnerUserId = linkedPartner?.userId ?: cardLinkedPartner?.userId ?: return
    val displayName =
        linkedPartner?.displayName
            ?: cardLinkedPartner?.displayName
            ?: "Profile ${partnerUserId.take(8)}"
    val thumbnailUrl = linkedPartner?.thumbnailUrl ?: cardLinkedPartner?.thumbnailUrl
    // G2-2: the key that belongs to whichever URL was chosen.
    val thumbnailCacheKey = if (linkedPartner?.thumbnailUrl != null) linkedPartner.thumbnailCacheKey else cardLinkedPartner?.thumbnailCacheKey
    val partner =
        GridLinkedPartnerUi(
            userId = partnerUserId,
            displayName = displayName,
            thumbnailUrl = thumbnailUrl,
            thumbnailCacheKey = thumbnailCacheKey,
        )

    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .testTag(ProfileDetailTags.PARTNER)
                .clip(PynapliShape.CardShape)
                .handCursor()
                .clickable { onOpenLinkedPartner(partner) }
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.65f), PynapliShape.CardShape)
                .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier =
                Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.background)
                    .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (thumbnailUrl != null) {
                AsyncImage(
                    model = rememberCachedImageModel(thumbnailUrl, thumbnailCacheKey),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    imageVector = Icons.Filled.Person,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = "Linked with",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
            )
            Text(
                text = displayName,
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            partnerPreviewSummary(linkedPartner)?.let { summary ->
                Text(
                    text = summary,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag(ProfileDetailTags.PARTNER_SUMMARY),
                )
            }
        }
        Icon(
            imageVector = Icons.AutoMirrored.Filled.ArrowForward,
            contentDescription = "Open linked partner profile",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
    }
}

private fun String.toDisplayLabel(): String =
    split('_').joinToString(" ") { part ->
        part.take(1).uppercase() + part.drop(1)
    }
