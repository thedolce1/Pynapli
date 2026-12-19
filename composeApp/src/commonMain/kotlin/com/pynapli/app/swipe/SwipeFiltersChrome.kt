package com.pynapli.app.swipe

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliPill
import com.pynapli.app.design.PynapliSectionIntro
import com.pynapli.app.design.PynapliSectionTitle
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.Lock

@Composable
internal fun SectionIntro(text: String) {
    PynapliSectionIntro(text)
}

@Composable
internal fun SectionTitle(text: String) {
    PynapliSectionTitle(text)
}

@Composable
internal fun SectionHeader(
    title: String,
    dealbreakerKey: String,
    eligible: Boolean,
    locked: Boolean,
    onLockChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        DealbreakerLockChip(
            dealbreakerKey = dealbreakerKey,
            eligible = eligible,
            locked = locked,
            onClick = { onLockChange(!locked) },
        )
    }
}

@Composable
internal fun SubsectionHeader(
    title: String,
    dealbreakerKey: String,
    eligible: Boolean,
    locked: Boolean,
    onLockChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        DealbreakerLockChip(
            dealbreakerKey = dealbreakerKey,
            eligible = eligible,
            locked = locked,
            onClick = { onLockChange(!locked) },
        )
    }
}

/**
 * Inline "Lock" toggle per FILTERS_SPEC L354-371. Disabled when the underlying
 * filter is inactive so the user can't lock something that isn't set — the
 * spec's "clear and reversible" rule.
 *
 * When locked, this filter is sent in `SwipeDeckRequestDto.dealbreakers` and the
 * server treats it as a hard gate (skips it from B3 relaxation).
 *
 * UI-6: a [PynapliPill] checkbox-role toggle (was a Material FilterChip). Locked is the gold pill
 * with a gold lock icon, so it reads as a hard gate at a glance; ineligible is the disabled pill
 * (hairline edge, tertiary label, no taps, arrow cursor). Locking ticks even in this long sheet: it
 * is a deliberate commitment, not one chip in a run of filter taps.
 */
@Composable
private fun DealbreakerLockChip(
    dealbreakerKey: String,
    eligible: Boolean,
    locked: Boolean,
    onClick: () -> Unit,
) {
    PynapliPill(
        text = if (locked) "Locked" else "Lock",
        selected = locked,
        onClick = onClick,
        enabled = eligible,
        selectionRole = Role.Checkbox,
        leading =
            if (locked) {
                {
                    Icon(
                        imageVector = Icons.Filled.Lock,
                        contentDescription = null,
                        tint = PynapliColors.Accent,
                        modifier = Modifier.size(14.dp),
                    )
                }
            } else {
                null
            },
        modifier = Modifier.testTag(SwipeFilterTags.dealbreakerTag(dealbreakerKey)),
    )
}

@Composable
internal fun ComingSoonSection(message: String) {
    Text(
        text = message,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun SwipeSheetChip(
    label: String,
    active: Boolean,
    role: Role? = Role.Checkbox,
    onClick: () -> Unit,
) {
    // A multi-select toggle by default (Role.RadioButton inside a selectableGroup() row for one-of rows, null for an
    // action such as a saved preset), silent like the Grid sheet's chips (UI-6: haptics restrained in long sheets).
    PynapliPill(
        text = label,
        selected = active,
        onClick = onClick,
        selectionRole = role,
        hapticFeedback = false,
    )
}

internal object SwipeFilterTags {
    const val SHEET = "swipe-filters-sheet"
    const val AGE_SECTION = "swipe-filters-age-section"
    const val APPLY = "swipe-filters-sheet-apply"
    const val CLEAR_ALL = "swipe-filters-sheet-clear-all"
    const val OPEN_SHEET = "swipe-filters-open-sheet"
    const val LIFESTYLE_AGE_GATE = "swipe-filters-lifestyle-age-gate"
    const val SAVED_PRESETS = "swipe-filters-saved-presets"
    const val SAVED_VERIFICATION = "swipe-filters-saved-verification"
    const val SAVED_VERIFICATION_VERIFY = "swipe-filters-saved-verification-verify"
    const val SAVE_PRESET_NAME = "swipe-filters-save-preset-name"
    const val SAVE_PRESET_SUBMIT = "swipe-filters-save-preset-submit"

    // S2-4a "Matches you / Everyone".
    const val MATCHES_YOU = "swipe-filters-matches-you"
    const val EVERYONE = "swipe-filters-everyone"

    fun dealbreakerTag(key: String): String = "swipe-filters-dealbreaker-$key"
}
