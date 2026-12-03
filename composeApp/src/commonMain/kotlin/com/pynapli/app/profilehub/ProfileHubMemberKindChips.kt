package com.pynapli.app.profilehub

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliPill
import com.pynapli.app.design.wideChipHeight
import com.pynapli.app.tonight.TonightLookingFor

/**
 * S2-4a member-kind chips for "Looking for" (profile) and "Who can like me" (privacy): "Anyone" (no kind
 * selected), then Couples / Single women / Single men / Trans & non-binary (the server's member kinds,
 * labelled as in Playing Tonight). Selecting "Anyone" clears the kinds; deselecting the last kind is
 * "Anyone" again. The server derives which kind a member is, so this only says who they want.
 */
@Composable
internal fun MemberKindChips(
    selected: Set<String>,
    onToggle: (String) -> Unit,
    onAnyone: () -> Unit,
    helper: String,
) {
    FlowRow(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PynapliPill(
            text = MEMBER_KIND_ANYONE_LABEL,
            selected = selected.isEmpty(),
            onClick = onAnyone,
            modifier = Modifier.wideChipHeight(),
        )
        TonightLookingFor.entries.forEach { kind ->
            PynapliPill(
                text = kind.label,
                selected = kind.serverValue in selected,
                onClick = { onToggle(kind.serverValue) },
                modifier = Modifier.wideChipHeight(),
            )
        }
    }
    Text(
        text = helper,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
    )
}

internal const val MEMBER_KIND_ANYONE_LABEL = "Anyone"

internal const val LOOKING_FOR_TITLE = "Looking for"

internal const val LOOKING_FOR_HELPER =
    "Who you want to meet. Swipe shows you people who match, and who are looking for someone like you."

internal const val LIKES_FROM_TITLE = "Who can like me"

internal const val LIKES_FROM_HELPER = "People outside this can't like you on Swipe and won't see you there."

/** The member kinds a chip set may hold (unknown values from a newer server are dropped). */
internal fun Collection<String>.knownMemberKinds(): Set<String> = filterTo(mutableSetOf()) { TonightLookingFor.fromServer(it) != null }
