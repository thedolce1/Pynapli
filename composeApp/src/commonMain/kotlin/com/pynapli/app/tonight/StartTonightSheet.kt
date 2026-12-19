package com.pynapli.app.tonight

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.pynapli.app.design.PynapliBottomSheet
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliPill
import com.pynapli.app.design.PynapliSectionTitle
import com.pynapli.app.design.PynapliShape
import com.pynapli.app.design.PynapliSheetColumn
import com.pynapli.app.design.PynapliSheetTitle
import com.pynapli.app.design.PynapliSwitch
import com.pynapli.app.design.handCursor
import com.pynapli.shared.network.dto.ProposeTonightSessionRequestDto
import com.pynapli.shared.network.dto.TONIGHT_PRECISION_CITY
import com.pynapli.shared.network.dto.TONIGHT_PRECISION_ZONE

private const val MAX_NOTE = 100

private enum class TonightMode(
    val server: String,
    val label: String,
) {
    Solo("solo", "Solo"),
    Together("together", "Together"),
}

private enum class TonightHostMode(
    val server: String,
    val label: String,
) {
    PublicMeetFirst("public_meet_first", "Public meet first"),
    Hosting("hosting", "Hosting"),
    Traveling("traveling", "Traveling"),
}

/**
 * T1: how precisely others see the session on the Tonight map. Both choices are at least as coarse
 * as the ~2 km zone (the server refuses anything finer); there is no exact-location option.
 */
internal enum class TonightPrecision(
    val server: String,
    val label: String,
    val explanation: String,
) {
    Zone(
        TONIGHT_PRECISION_ZONE,
        "About 2 km",
        "Others see you in the bubble for your ~2 km area, with everyone else there. Never your spot.",
    ),
    City(
        TONIGHT_PRECISION_CITY,
        "Just my city",
        "On the Tonight map and list, others see you in your city's bubble, not which part of town. Your Grid profile still shows your usual distance.",
    ),
}

/** The floater's short name for a session's map precision. */
internal fun precisionLabel(server: String): String = TonightPrecision.entries.firstOrNull { it.server == server }?.label ?: TonightPrecision.Zone.label

/**
 * Start-session sheet (PT-5). Builds a [ProposeTonightSessionRequestDto] for solo (live
 * immediately) or together (proposed → partner approves). Intent options follow the mode: solo
 * can't pick "together" and vice-versa. An optional session photo can be picked from the viewer's
 * already-approved profile photos (so it shows immediately; the server feed gate still requires
 * approval, which profile photos already have).
 */
@Composable
fun StartTonightSheet(
    isSubmitting: Boolean,
    photoOptions: List<TonightPhotoOptionUi>,
    onDismiss: () -> Unit,
    onSubmit: (ProposeTonightSessionRequestDto) -> Unit,
    // T2: the viewer may set "verified only" only once photo-verified (the server checks it too), and
    // the hint links to the existing photo verification when the shell offers it.
    viewerPhotoVerified: Boolean = false,
    onOpenPhotoVerification: (() -> Unit)? = null,
) {
    PynapliBottomSheet(
        onDismiss = onDismiss,
        modifier = Modifier.testTag(StartTonightTags.SHEET),
    ) {
        StartTonightSheetBody(
            isSubmitting = isSubmitting,
            photoOptions = photoOptions,
            onSubmit = onSubmit,
            viewerPhotoVerified = viewerPhotoVerified,
            onOpenPhotoVerification = onOpenPhotoVerification,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun StartTonightSheetBody(
    isSubmitting: Boolean,
    photoOptions: List<TonightPhotoOptionUi>,
    onSubmit: (ProposeTonightSessionRequestDto) -> Unit,
    viewerPhotoVerified: Boolean = false,
    onOpenPhotoVerification: (() -> Unit)? = null,
    // T2 "When" choices; null = "Now" and the next full hours on this device's clock.
    startChoices: List<TonightStartChoice>? = null,
) {
    val whenChoices = remember(startChoices) { startChoices ?: tonightStartChoices() }
    var startChoice by remember { mutableStateOf(0) }
    var lookingFor by remember { mutableStateOf(emptySet<TonightLookingFor>()) }
    var verifiedOnly by remember { mutableStateOf(false) }
    // Never send a switch the server would refuse.
    if (!viewerPhotoVerified && verifiedOnly) verifiedOnly = false
    var mode by remember { mutableStateOf(TonightMode.Solo) }
    var intent by remember { mutableStateOf(TonightIntent.Solo) }
    var hostMode by remember { mutableStateOf(TonightHostMode.PublicMeetFirst) }
    var durationHours by remember { mutableStateOf(2) }
    var note by remember { mutableStateOf("") }
    var mapVisible by remember { mutableStateOf(true) }
    var precision by remember { mutableStateOf(TonightPrecision.Zone) }
    var selectedPhotoId by remember { mutableStateOf<String?>(null) }

    // Intent options depend on the structural mode (server rejects mismatches).
    val intentOptions =
        if (mode == TonightMode.Solo) {
            listOf(TonightIntent.Solo, TonightIntent.Social, TonightIntent.Event)
        } else {
            listOf(TonightIntent.Together, TonightIntent.Social, TonightIntent.Event)
        }
    if (intent !in intentOptions) intent = intentOptions.first()

    PynapliSheetColumn {
        PynapliSheetTitle(text = "Start a session")

        SectionLabel("Mode")
        ChipRow {
            TonightMode.entries.forEach { m ->
                SelectableChip(label = m.label, selected = mode == m, tag = StartTonightTags.mode(m.server)) { mode = m }
            }
        }

        SectionLabel("Intent")
        ChipRow {
            intentOptions.forEach { i ->
                SelectableChip(label = i.label, selected = intent == i, tag = StartTonightTags.intent(i.serverValue)) { intent = i }
            }
        }

        SectionLabel("Hosting")
        ChipRow {
            TonightHostMode.entries.forEach { h ->
                SelectableChip(label = h.label, selected = hostMode == h, tag = StartTonightTags.host(h.server)) { hostMode = h }
            }
        }

        SectionLabel("Window")
        ChipRow {
            listOf(1, 2, 4).forEach { hrs ->
                SelectableChip(label = "${hrs}h", selected = durationHours == hrs, tag = StartTonightTags.duration(hrs)) { durationHours = hrs }
            }
        }

        // T2 "Plan later tonight": now, or a full hour up to six hours ahead (server limit: 12 hours).
        SectionLabel("When")
        ChipRow {
            whenChoices.forEachIndexed { index, choice ->
                SelectableChip(label = choice.label, selected = startChoice == index, tag = StartTonightTags.start(index)) { startChoice = index }
            }
        }
        if (whenChoices.getOrNull(startChoice)?.isoInstant != null) {
            Text(
                text = "You'll show as \"Later\" in the Tonight list, not on the map, until it starts. The window counts from then.",
                color = PynapliColors.TextTertiary,
                style = androidx.compose.material3.MaterialTheme.typography.labelSmall,
                modifier = Modifier.testTag(StartTonightTags.LATER_COPY),
            )
        }

        // T2 "Looking for": none picked = anyone. The server decides who is who, from each profile.
        SectionLabel("Looking for")
        ChipRow(oneOf = false) {
            TonightLookingFor.entries.forEach { kind ->
                SelectableChip(
                    label = kind.label,
                    selected = kind in lookingFor,
                    tag = StartTonightTags.lookingFor(kind.serverValue),
                    role = Role.Checkbox,
                ) {
                    lookingFor = if (kind in lookingFor) lookingFor - kind else lookingFor + kind
                }
            }
        }
        Text(
            text =
                if (lookingFor.isEmpty()) {
                    "Anyone. Pick who you're looking for to be matched with them first."
                } else {
                    "Matched with ${lookingFor.sortedBy { it.ordinal }.joinToString(", ") { it.label.lowercase() }} first. " +
                        "Others can still find you under Everyone and on the Grid."
                },
            color = PynapliColors.TextTertiary,
            style = androidx.compose.material3.MaterialTheme.typography.labelSmall,
            modifier = Modifier.testTag(StartTonightTags.LOOKING_FOR_COPY),
        )

        // T2 "Verified only": free; the owner must be photo-verified themselves.
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "Only photo-verified members can see this",
                    color = if (viewerPhotoVerified) PynapliColors.TextPrimary else PynapliColors.TextTertiary,
                    style = androidx.compose.material3.MaterialTheme.typography.bodyMedium,
                )
                if (!viewerPhotoVerified) {
                    Text(
                        "Verify your photo to use this",
                        color = PynapliColors.TextTertiary,
                        style = androidx.compose.material3.MaterialTheme.typography.labelSmall,
                        modifier = Modifier.testTag(StartTonightTags.VERIFY_HINT),
                    )
                }
            }
            if (!viewerPhotoVerified && onOpenPhotoVerification != null) {
                TextButton(
                    onClick = onOpenPhotoVerification,
                    modifier = Modifier.testTag(StartTonightTags.VERIFY_LINK).handCursor(),
                ) { Text("Verify") }
            }
            PynapliSwitch(
                checked = verifiedOnly,
                onCheckedChange = { verifiedOnly = it },
                enabled = viewerPhotoVerified,
                modifier = Modifier.testTag(StartTonightTags.VERIFIED_ONLY),
            )
        }

        OutlinedTextField(
            value = note,
            onValueChange = { if (it.length <= MAX_NOTE) note = it },
            label = { Text("Note (optional)") },
            supportingText = { Text("${note.length}/$MAX_NOTE") },
            singleLine = false,
            keyboardOptions = KeyboardOptions.Default,
            modifier = Modifier.fillMaxWidth().testTag(StartTonightTags.NOTE),
        )

        if (photoOptions.isNotEmpty()) {
            SectionLabel("Session photo (optional)")
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .testTag(StartTonightTags.PHOTO_ROW),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                photoOptions.forEach { option ->
                    val selected = option.assetId == selectedPhotoId
                    Box(
                        modifier =
                            Modifier
                                .size(64.dp)
                                .clip(PynapliShape.CardShape)
                                .background(PynapliColors.SurfaceRaised)
                                .border(
                                    width = if (selected) 2.dp else 1.dp,
                                    color = if (selected) PynapliColors.Accent else PynapliColors.Border,
                                    shape = PynapliShape.CardShape,
                                ).handCursor()
                                .clickable { selectedPhotoId = if (selected) null else option.assetId }
                                .testTag(StartTonightTags.photo(option.assetId)),
                    ) {
                        option.thumbnailUrl?.let { url ->
                            AsyncImage(
                                model = url,
                                contentDescription = "Session photo option",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize().clip(PynapliShape.CardShape),
                            )
                        }
                    }
                }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Show on the zone map", color = PynapliColors.TextPrimary, style = androidx.compose.material3.MaterialTheme.typography.bodyMedium)
                Text("Always approximate — never your exact spot", color = PynapliColors.TextTertiary, style = androidx.compose.material3.MaterialTheme.typography.labelSmall)
            }
            PynapliSwitch(checked = mapVisible, onCheckedChange = { mapVisible = it }, modifier = Modifier.testTag(StartTonightTags.MAP_VISIBLE))
        }

        if (mapVisible) {
            // T1 (founder 2026-11-30): precision may only be coarser than the zone, never finer.
            SectionLabel("How others see you on the map")
            ChipRow {
                TonightPrecision.entries.forEach { p ->
                    SelectableChip(label = p.label, selected = precision == p, tag = StartTonightTags.precision(p.server)) { precision = p }
                }
            }
            Text(
                text = precision.explanation,
                color = PynapliColors.TextSecondary,
                style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag(StartTonightTags.PRECISION_COPY),
            )
            Text(
                text = "If you hide your distance, you're in the Tonight list only, not on the map.",
                color = PynapliColors.TextTertiary,
                style = androidx.compose.material3.MaterialTheme.typography.labelSmall,
            )
        }

        Button(
            onClick = {
                onSubmit(
                    ProposeTonightSessionRequestDto(
                        mode = mode.server,
                        intent = intent.serverValue,
                        hostMode = hostMode.server,
                        note = note.trim().ifEmpty { null },
                        durationHours = durationHours,
                        mapVisible = mapVisible,
                        photoMediaAssetId = selectedPhotoId,
                        locationPrecision = precision.server,
                        startsAt = tonightStartAtSubmit(whenChoices.getOrNull(startChoice)?.isoInstant),
                        lookingFor = lookingFor.sortedBy { it.ordinal }.map { it.serverValue },
                        verifiedOnly = verifiedOnly && viewerPhotoVerified,
                    ),
                )
            },
            enabled = !isSubmitting,
            modifier = Modifier.fillMaxWidth().testTag(StartTonightTags.SUBMIT).handCursor(enabled = !isSubmitting),
        ) {
            val later = whenChoices.getOrNull(startChoice)?.takeIf { it.isoInstant != null }
            Text(
                when {
                    mode == TonightMode.Together -> "Propose to partner"
                    later != null -> "Plan for ${later.label}"
                    else -> "Go live"
                },
            )
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    PynapliSectionTitle(text)
}

/** A row of chips; a one-of row (the default) is a `selectableGroup` for screen readers. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChipRow(
    oneOf: Boolean = true,
    content: @Composable FlowRowScope.() -> Unit,
) {
    FlowRow(
        modifier = if (oneOf) Modifier.selectableGroup() else Modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

/**
 * A Start Tonight choice (UI-6: a [PynapliPill], was a stock Material FilterChip). One-of by default
 * (`Role.RadioButton`); "Looking for" is multi-select (`Role.Checkbox`). Each is tapped once, so the
 * toggle tick stays on.
 */
@Composable
private fun SelectableChip(
    label: String,
    selected: Boolean,
    tag: String,
    role: Role = Role.RadioButton,
    onClick: () -> Unit,
) {
    PynapliPill(
        text = label,
        selected = selected,
        onClick = onClick,
        selectionRole = role,
        modifier = Modifier.testTag(tag),
    )
}

internal object StartTonightTags {
    const val SHEET = "tonight-start-sheet"
    const val NOTE = "tonight-start-note"
    const val MAP_VISIBLE = "tonight-start-map-visible"
    const val SUBMIT = "tonight-start-submit"
    const val PHOTO_ROW = "tonight-start-photo-row"
    const val PRECISION_COPY = "tonight-start-precision-copy"
    const val LATER_COPY = "tonight-start-later-copy"
    const val LOOKING_FOR_COPY = "tonight-start-looking-for-copy"
    const val VERIFIED_ONLY = "tonight-start-verified-only"
    const val VERIFY_HINT = "tonight-start-verify-hint"
    const val VERIFY_LINK = "tonight-start-verify-link"

    fun start(index: Int): String = "tonight-start-when-$index"

    fun lookingFor(value: String): String = "tonight-start-looking-for-$value"

    fun precision(value: String): String = "tonight-start-precision-$value"

    fun photo(assetId: String): String = "tonight-start-photo-$assetId"

    fun mode(value: String): String = "tonight-start-mode-$value"

    fun intent(value: String): String = "tonight-start-intent-$value"

    fun host(value: String): String = "tonight-start-host-$value"

    fun duration(hours: Int): String = "tonight-start-duration-$hours"
}
