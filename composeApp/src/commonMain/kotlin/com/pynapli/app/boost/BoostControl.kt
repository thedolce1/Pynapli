package com.pynapli.app.boost

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliBottomSheet
import com.pynapli.app.design.PynapliButton
import com.pynapli.app.design.PynapliButtonStyle
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliHeaderActionButton
import com.pynapli.app.design.PynapliHeaderTokens
import com.pynapli.app.design.PynapliShape
import com.pynapli.app.design.PynapliWindowSizeClass
import com.pynapli.app.design.closeOnEscape
import com.pynapli.app.design.currentPynapliWindowSizeClass
import com.pynapli.app.design.handCursor
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.Bolt
import com.pynapli.shared.network.dto.BoostReportDto
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

internal object BoostTestTags {
    const val CONTROL: String = "grid-boost-control"
    const val COUNTDOWN: String = "grid-boost-countdown"
    const val SHEET: String = "boost-sheet"
    const val USE_BOOST: String = "boost-sheet-use"
    const val GET_BOOST: String = "boost-sheet-get"
    const val OPEN_REPORT: String = "boost-sheet-report"
    const val REPORT_SHEET: String = "boost-report-sheet"
    const val REPORT_SUMMARY: String = "boost-report-summary"
    const val BOOST_AGAIN: String = "boost-report-again"
}

/**
 * The Grid header's Boost control: a gold bolt, or "Boosted · 23:14" while a Boost runs, and the
 * sheet it opens (use a Boost, or get one from the store). One composable for phone, tablet,
 * desktop and web. [onGetBoost] opens the existing plans/store sheet on its Boost row.
 */
@OptIn(ExperimentalTime::class)
@Composable
fun GridBoostControl(
    stateHolder: BoostStateHolder,
    onGetBoost: () -> Unit,
) {
    val state by stateHolder.state.collectAsState()
    val scope = rememberCoroutineScope()

    // First show, and again after a sign-out cleared it for the next account.
    LaunchedEffect(stateHolder, state.loaded) {
        if (!state.loaded) stateHolder.load()
    }

    // Ticks once a second only while a Boost runs.
    val secondsLeft by produceState<Long?>(initialValue = boostSecondsLeft(state.activeEndsAt, Clock.System.now()), state.activeEndsAt) {
        val endsAt = state.activeEndsAt
        value = boostSecondsLeft(endsAt, Clock.System.now())
        if (endsAt == null) return@produceState
        while (true) {
            val left = boostSecondsLeft(endsAt, Clock.System.now())
            value = left
            if (left == null) {
                // Outside this producer: the refetch changes activeEndsAt, which restarts (cancels) it.
                scope.launch { stateHolder.onCountdownEnded() }
                break
            }
            delay(1_000)
        }
    }

    // Opens at once with what is known, then refetches (a failed first load, or a Boost bought or
    // started on another device).
    val openBoostSheet: () -> Unit = {
        stateHolder.openSheet()
        scope.launch { stateHolder.load() }
    }
    val running = secondsLeft
    if (running != null) {
        BoostCountdownPill(
            label = boostCountdownLabel(running),
            onClick = openBoostSheet,
        )
    } else {
        PynapliHeaderActionButton(
            icon = Icons.Filled.Bolt,
            contentDescription = if (state.available > 0) "Boost: ${state.available} available" else "Boost",
            onClick = openBoostSheet,
            modifier = Modifier.testTag(BoostTestTags.CONTROL),
            tint = PynapliColors.Accent,
        )
    }

    if (state.sheetVisible) {
        BoostSheet(
            state = state,
            secondsLeft = running,
            onUseBoost = { scope.launch { stateHolder.useBoost() } },
            onGetBoost = {
                stateHolder.dismissSheet()
                onGetBoost()
            },
            onDismiss = stateHolder::dismissSheet,
            onOpenReport =
                if (state.report != null) {
                    { scope.launch { stateHolder.openReport() } }
                } else {
                    null
                },
        )
    }

    val report = state.report
    if (state.reportSheetVisible && report != null) {
        BoostReportSheet(
            report = report,
            onBoostAgain = { scope.launch { stateHolder.boostAgain() } },
            onDismiss = { scope.launch { stateHolder.dismissReport() } },
        )
    }
}

/** "Boosted · 23:14" (phones: "23:14", so the location pill keeps its room). */
@Composable
private fun BoostCountdownPill(
    label: String,
    onClick: () -> Unit,
) {
    val compact = currentPynapliWindowSizeClass() == PynapliWindowSizeClass.Compact
    Row(
        modifier =
            Modifier
                .minimumInteractiveComponentSize()
                .height(PynapliHeaderTokens.ActionButtonSize)
                .clip(PynapliShape.PillShape)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .handCursor()
                .clickable(onClickLabel = "Boost details", role = Role.Button, onClick = onClick)
                .padding(horizontal = 12.dp)
                .semantics { contentDescription = "Boosted, $label left" }
                .testTag(BoostTestTags.COUNTDOWN),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector = Icons.Filled.Bolt,
            contentDescription = null,
            tint = PynapliColors.Accent,
            modifier = Modifier.size(PynapliHeaderTokens.ActionIconSize),
        )
        Text(
            text = if (compact) label else "Boosted · $label",
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Clip,
        )
    }
}

@Composable
private fun BoostSheet(
    state: BoostUiState,
    secondsLeft: Long?,
    onUseBoost: () -> Unit,
    onGetBoost: () -> Unit,
    onDismiss: () -> Unit,
    // The latest Boost's report; null when the viewer never boosted.
    onOpenReport: (() -> Unit)? = null,
) {
    PynapliBottomSheet(onDismiss = onDismiss, modifier = Modifier.testTag(BoostTestTags.SHEET)) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .closeOnEscape(onDismiss)
                    .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(
                    imageVector = Icons.Filled.Bolt,
                    contentDescription = null,
                    tint = PynapliColors.Accent,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = if (secondsLeft != null) "Boosted · ${boostCountdownLabel(secondsLeft)} left" else "Boost",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Text(
                text =
                    when {
                        secondsLeft != null -> "You're shown first to people nearby, in the Grid and in Swipe, until your Boost ends."
                        state.available > 0 && !state.needsBoost ->
                            "Be shown first to people nearby, in the Grid and in Swipe. " +
                                "You have ${state.available} Boost${if (state.available == 1) "" else "s"}."
                        else -> "Be shown first to people nearby, in the Grid and in Swipe. You don't have a Boost right now."
                    },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            state.message?.let { message ->
                Text(text = message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
            }
            state.errorMessage?.let { error ->
                Text(text = error, style = MaterialTheme.typography.bodyMedium, color = PynapliColors.Danger)
            }
            when {
                secondsLeft != null -> Unit
                state.available > 0 && !state.needsBoost ->
                    PynapliButton(
                        text = if (state.isActivating) "Turning on" else "Use a Boost now",
                        onClick = { if (!state.isActivating) onUseBoost() },
                        modifier = Modifier.fillMaxWidth().testTag(BoostTestTags.USE_BOOST),
                    )
                else ->
                    PynapliButton(
                        text = "Get a Boost",
                        onClick = onGetBoost,
                        modifier = Modifier.fillMaxWidth().testTag(BoostTestTags.GET_BOOST),
                    )
            }
            onOpenReport?.let { open ->
                PynapliButton(
                    text = if (secondsLeft != null) "See how it's going" else "See your last Boost",
                    onClick = open,
                    style = PynapliButtonStyle.Secondary,
                    modifier = Modifier.fillMaxWidth().testTag(BoostTestTags.OPEN_REPORT),
                )
            }
            PynapliButton(
                text = "Close",
                onClick = onDismiss,
                style = PynapliButtonStyle.Secondary,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** "Your Boost: 42 views, 6 Sparks, 3 new chats", with "Boost again" through the ordinary flow. */
@Composable
private fun BoostReportSheet(
    report: BoostReportDto,
    onBoostAgain: () -> Unit,
    onDismiss: () -> Unit,
) {
    PynapliBottomSheet(onDismiss = onDismiss, modifier = Modifier.testTag(BoostTestTags.REPORT_SHEET)) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .closeOnEscape(onDismiss)
                    .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(
                    imageVector = Icons.Filled.Bolt,
                    contentDescription = null,
                    tint = PynapliColors.Accent,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = if (report.active) "Your Boost so far" else "Your Boost",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Text(
                text = report.summaryLine(),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.testTag(BoostTestTags.REPORT_SUMMARY),
            )
            BoostReportRow(label = "People who viewed you", value = report.profileViews)
            BoostReportRow(label = "Sparks", value = report.sparks)
            BoostReportRow(label = "Likes", value = report.likes)
            BoostReportRow(label = "New chats", value = report.newConversations)
            Text(
                text = "Counts only. Views come from people who show in Viewed lists, as in Activity.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!report.active) {
                PynapliButton(
                    text = "Boost again",
                    onClick = onBoostAgain,
                    modifier = Modifier.fillMaxWidth().testTag(BoostTestTags.BOOST_AGAIN),
                )
            }
            PynapliButton(
                text = "Close",
                onClick = onDismiss,
                style = PynapliButtonStyle.Secondary,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun BoostReportRow(
    label: String,
    value: Int,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(text = label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            text = value.toString(),
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}
