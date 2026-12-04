package com.pynapli.app.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliPill
import com.pynapli.shared.profile.ProfileTaxonomies

/**
 * The five gender chips (S2-4c: gender is required, no self-describe, no "unset"). Shared by the
 * sign-up "Your profile" step and the existing-member "Pick your gender" gate. A tap always selects;
 * tapping the selected chip keeps it. [PynapliPill] carries the hand cursor and the wide-screen height.
 */
@Composable
internal fun GenderChoiceChips(
    selectedKey: String,
    enabled: Boolean,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ProfileTaxonomies.genderOptions.forEach { option ->
            PynapliPill(
                text = option.label,
                selected = option.key == selectedKey,
                onClick = if (enabled) ({ onSelect(option.key) }) else null,
            )
        }
    }
}
