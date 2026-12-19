package com.pynapli.app.grid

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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliPill
import com.pynapli.app.design.PynapliSectionTitle
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.Lock

@Composable
internal fun SectionTitle(text: String) {
    PynapliSectionTitle(text)
}

/**
 * A sheet filter chip. Every filter is free (founder decision 2, 2026-11-26), so none carries a lock.
 * A multi-select toggle by default (`Role.Checkbox`; one-of rows pass `Role.RadioButton` inside a
 * `selectableGroup()`; null for an action such as a saved preset), with its selected state for screen readers; silent, because members
 * tap a dozen of these in a row (UI-6 keeps haptics restrained in the long filter sheets).
 */
@Composable
internal fun SheetToggleChip(
    label: String,
    active: Boolean,
    role: Role? = Role.Checkbox,
    onClick: () -> Unit,
) {
    PynapliPill(
        text = label,
        selected = active,
        onClick = onClick,
        selectionRole = role,
        hapticFeedback = false,
    )
}

@Composable
internal fun ComingSoonSection(message: String) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = Icons.Filled.Lock,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
