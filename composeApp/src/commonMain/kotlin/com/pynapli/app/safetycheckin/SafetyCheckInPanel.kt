package com.pynapli.app.safetycheckin

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliButton
import com.pynapli.app.design.PynapliButtonStyle
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliPill
import com.pynapli.app.design.PynapliSectionTitle
import com.pynapli.app.design.PynapliShape
import com.pynapli.app.design.PynapliSwitch
import com.pynapli.app.design.handCursor
import com.pynapli.app.security.SecureWhileShown
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * "Share my night" (TRUST_AND_SAFETY_SPEC "Safety check-in"), in-app only: the form when nothing is
 * shared, the live check-in card ("I'm OK", end) when a night is shared with the linked partner, and
 * any night the partner shared with the viewer. One composable for the Playing Tonight safety sheet and
 * the Safety center, on every client. Plain Column (no lazy list) so it can sit inside either.
 */
@Composable
fun SafetyCheckInPanel(
    stateHolder: SafetyCheckInStateHolder,
    modifier: Modifier = Modifier,
    tonightSessionId: String? = null,
    // Tonight T4c: null unless the viewer is checked in at a venue; then the "Share the venue with my
    // partner" switch shows with this value (off by default on the server).
    shareVenueWithPartner: Boolean? = null,
    onShareVenueWithPartnerChange: (Boolean) -> Unit = {},
) {
    val state by stateHolder.state.collectAsState()
    val scope = rememberCoroutineScope()

    LaunchedEffect(stateHolder) { if (!stateHolder.state.value.loaded) stateHolder.load() }
    // The status changes with the clock (ok -> due -> overdue) and when a partner checks in: refetch
    // quietly while there is something to watch. The server stays the authority for the status.
    val watching = state.share != null || state.watching.isNotEmpty()
    LaunchedEffect(watching) {
        while (watching) {
            delay(SAFETY_REFRESH_MILLIS)
            stateHolder.refreshSilently()
        }
    }
    state.notice?.let { notice ->
        LaunchedEffect(notice) {
            delay(SAFETY_NOTICE_MILLIS)
            stateHolder.clearNotice()
        }
    }

    Column(
        modifier = modifier.fillMaxWidth().testTag(SafetyCheckInTags.PANEL),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        state.errorMessage?.let { message ->
            SafetyMessageBand(message = message, isError = true, onDismiss = stateHolder::clearError)
        }
        state.notice?.let { message ->
            SafetyMessageBand(message = message, isError = false, onDismiss = stateHolder::clearNotice)
        }

        // T4c: only while checked in, and only with a linked partner to show it to.
        if (shareVenueWithPartner != null && (!state.loaded || state.hasLinkedPartner)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Share the venue with my partner", color = PynapliColors.TextPrimary, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Your linked partner's safety view shows where you're checked in, until you check out. Nobody else sees it.",
                        color = PynapliColors.TextTertiary,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                PynapliSwitch(
                    checked = shareVenueWithPartner,
                    onCheckedChange = onShareVenueWithPartnerChange,
                    modifier = Modifier.testTag(SafetyCheckInTags.SHARE_VENUE),
                )
            }
        }

        val share = state.share
        if (share != null) {
            LiveNightCard(
                share = share,
                isMutating = state.isMutating,
                onImOk = { next -> scope.launch { stateHolder.imOk(next) } },
                onEndNight = { scope.launch { stateHolder.endNight() } },
            )
        } else {
            ShareMyNightForm(
                isSubmitting = state.isMutating,
                // Without a linked partner the night is a personal timer: no partner-only options.
                withPartner = !state.loaded || state.hasLinkedPartner,
                onSubmit = { draft -> scope.launch { stateHolder.start(draft.copy(tonightSessionId = tonightSessionId)) } },
            )
        }

        if (state.watching.isNotEmpty()) {
            PynapliSectionTitle("Your partner's night")
            state.watching.forEach { night -> WatchedNightRow(night) }
        }
    }
}

// ── The form ────────────────────────────────────────────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ShareMyNightForm(
    isSubmitting: Boolean,
    withPartner: Boolean,
    onSubmit: (SafetyShareDraft) -> Unit,
) {
    var nickname by remember { mutableStateOf("") }
    var minutes by remember { mutableStateOf(60) }
    var shareArea by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            if (withPartner) "Share my night" else "Check-in timer",
            color = PynapliColors.TextPrimary,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            if (withPartner) {
                "Your linked partner sees your check-ins in the app. If you don't tap \"I'm OK\" by your check-in time " +
                    "(plus 10 minutes), they get a notification. Nobody outside Pynapli is contacted."
            } else {
                SOLO_TIMER_COPY
            },
            color = PynapliColors.TextSecondary,
            style = MaterialTheme.typography.bodySmall,
        )

        PynapliSectionTitle("Check in every")
        FlowRow(
            modifier = Modifier.selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SafetyCheckInStateHolder.CHECK_IN_PRESETS.forEach { preset ->
                PynapliPill(
                    text = presetLabel(preset),
                    selected = minutes == preset,
                    onClick = { minutes = preset },
                    selectionRole = Role.RadioButton,
                    modifier = Modifier.testTag(SafetyCheckInTags.preset(preset)),
                )
            }
        }

        if (withPartner) {
            OutlinedTextField(
                value = nickname,
                onValueChange = { if (it.length <= SAFETY_NAME_MAX) nickname = it },
                label = { Text("Nickname for your partner (optional)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag(SafetyCheckInTags.NAME),
            )

            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Share my area with my partner (about 2 km)", color = PynapliColors.TextPrimary, style = MaterialTheme.typography.bodyMedium)
                    Text("Tonight only. A rough area, or just your city, never your exact spot.", color = PynapliColors.TextTertiary, style = MaterialTheme.typography.labelSmall)
                }
                PynapliSwitch(checked = shareArea, onCheckedChange = { shareArea = it }, modifier = Modifier.testTag(SafetyCheckInTags.AREA))
            }
        }

        PynapliButton(
            text =
                when {
                    isSubmitting -> "Starting…"
                    withPartner -> "Share my night"
                    else -> "Start my timer"
                },
            onClick = {
                if (!isSubmitting) {
                    onSubmit(
                        SafetyShareDraft(
                            checkInMinutes = minutes,
                            nickname = if (withPartner) nickname else "",
                            shareArea = withPartner && shareArea,
                        ),
                    )
                }
            },
            modifier = Modifier.fillMaxWidth().testTag(SafetyCheckInTags.SUBMIT),
        )
    }
}

// ── The live night ──────────────────────────────────────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LiveNightCard(
    share: SafetyShareUi,
    isMutating: Boolean,
    onImOk: (Int?) -> Unit,
    onEndNight: () -> Unit,
) {
    var nextMinutes by remember(share.id) { mutableStateOf<Int?>(null) }
    val now by produceState(initialValue = nowMillis()) {
        while (true) {
            delay(SAFETY_CLOCK_TICK_MILLIS)
            value = nowMillis()
        }
    }
    val (statusLabel, statusColor) = statusPresentation(share.status)

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(PynapliShape.CardShape)
                .background(PynapliColors.SurfaceRaised)
                .border(1.dp, statusColor.copy(alpha = 0.45f), PynapliShape.CardShape)
                .padding(14.dp)
                .testTag(SafetyCheckInTags.LIVE),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = statusLabel,
                color = statusColor,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                modifier =
                    Modifier
                        .clip(PynapliShape.PillShape)
                        .background(statusColor.copy(alpha = 0.12f))
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite }
                        .testTag(SafetyCheckInTags.STATUS),
            )
            Text(
                if (share.partnerIncluded) "Shared with your partner" else "Personal timer",
                color = PynapliColors.TextSecondary,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        share.lastCheckInAtMillis?.let {
            Text("Last check-in ${clockLabel(it)}", color = PynapliColors.TextPrimary, style = MaterialTheme.typography.bodyMedium)
        }
        share.checkInDueAtMillis?.let { due ->
            Text(
                "Next check-in due ${clockLabel(due)} · ${dueCountdown(due, now)}",
                color = PynapliColors.TextPrimary,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
            )
        }
        share.alertAtMillis?.let { alertAt ->
            val line =
                when {
                    !share.partnerIncluded -> SOLO_TIMER_COPY
                    !share.alertCovered ->
                        "Your night ends soon, so this last check-in won't alert your partner if you miss it. End your night and start a new one if you need more time."
                    share.status == SafetyStatusUi.Overdue -> "We've let your partner know. Tap \"I'm OK\" and we'll tell them you're fine."
                    else -> "If you haven't checked in by ${clockLabel(alertAt)}, we'll let your partner know."
                }
            Text(line, color = PynapliColors.TextSecondary, style = MaterialTheme.typography.bodySmall)
        }

        PynapliButton(
            text = if (isMutating) "Checking in…" else "I'm OK",
            onClick = { if (!isMutating) onImOk(nextMinutes) },
            modifier = Modifier.fillMaxWidth().testTag(SafetyCheckInTags.IM_OK),
        )
        Text("Next check-in after this one", color = PynapliColors.TextTertiary, style = MaterialTheme.typography.labelSmall)
        FlowRow(
            modifier = Modifier.selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PynapliPill(text = "Same", selected = nextMinutes == null, onClick = { nextMinutes = null }, selectionRole = Role.RadioButton)
            SafetyCheckInStateHolder.CHECK_IN_PRESETS.forEach { preset ->
                PynapliPill(
                    text = presetLabel(preset),
                    selected = nextMinutes == preset,
                    onClick = { nextMinutes = preset },
                    selectionRole = Role.RadioButton,
                )
            }
        }

        PynapliButton(
            text = "End my night",
            onClick = { if (!isMutating) onEndNight() },
            modifier = Modifier.fillMaxWidth().testTag(SafetyCheckInTags.END),
            style = PynapliButtonStyle.Secondary,
        )
        Text(
            "Ending stops the timer. Nights end on their own after 12 hours.",
            color = PynapliColors.TextTertiary,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

@Composable
private fun WatchedNightRow(night: WatchedNightUi) {
    // The partner's area line may name a venue (T4c): no screenshots while it is on screen. Hosts that
    // are sheets also request it before their window exists (PynapliBottomSheet `secure`).
    if (night.areaLabel != null) SecureWhileShown()
    val (statusLabel, statusColor) = statusPresentation(night.status)
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(PynapliShape.CardShape)
                .background(PynapliColors.SurfaceRaised)
                .border(1.dp, PynapliColors.Border, PynapliShape.CardShape)
                .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(night.displayName, color = PynapliColors.TextPrimary, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            val times =
                listOfNotNull(
                    night.lastCheckInAtMillis?.let { "Checked in ${clockLabel(it)}" },
                    night.checkInDueAtMillis?.let { "next due ${clockLabel(it)}" },
                ).joinToString(" · ")
            if (times.isNotEmpty()) Text(times, color = PynapliColors.TextTertiary, style = MaterialTheme.typography.labelSmall)
            night.areaLabel?.let { Text(it, color = PynapliColors.TextTertiary, style = MaterialTheme.typography.labelSmall) }
        }
        Text(
            statusLabel,
            color = statusColor,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

@Composable
private fun SafetyMessageBand(
    message: String,
    isError: Boolean,
    onDismiss: () -> Unit,
) {
    val color = if (isError) PynapliColors.Danger else PynapliColors.Success
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(PynapliShape.CardShape)
                .background(color.copy(alpha = 0.1f))
                .border(1.dp, color.copy(alpha = 0.4f), PynapliShape.CardShape)
                .padding(start = 12.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(message, color = PynapliColors.TextPrimary, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        TextButton(onClick = onDismiss, modifier = Modifier.handCursor()) { Text("OK") }
    }
}

// ── formatting ──────────────────────────────────────────────────────────────

private fun statusPresentation(status: SafetyStatusUi): Pair<String, Color> =
    when (status) {
        SafetyStatusUi.Ok -> "OK" to PynapliColors.Success
        SafetyStatusUi.Due -> "Check-in due" to PynapliColors.Warning
        SafetyStatusUi.Overdue -> "Overdue" to PynapliColors.Danger
    }

private fun presetLabel(minutes: Int): String = if (minutes < 60) "$minutes min" else "${minutes / 60} h"

private fun dueCountdown(
    dueMillis: Long,
    nowMillis: Long,
): String {
    val minutes = (dueMillis - nowMillis) / 60_000
    return when {
        minutes > 90 -> "in ${minutes / 60} h ${minutes % 60} min"
        minutes > 0 -> "in $minutes min"
        else -> "now"
    }
}

@OptIn(ExperimentalTime::class)
private fun nowMillis(): Long = Clock.System.now().toEpochMilliseconds()

/** "22:40" on the device's clock. */
@OptIn(ExperimentalTime::class)
internal fun clockLabel(epochMillis: Long): String {
    val time = Instant.fromEpochMilliseconds(epochMillis).toLocalDateTime(TimeZone.currentSystemDefault())
    return "${time.hour.toString().padStart(2, '0')}:${time.minute.toString().padStart(2, '0')}"
}

/** Founder copy (2026-11-30) for a member without a linked partner. */
private const val SOLO_TIMER_COPY = "A personal check-in timer: we'll remind you. Link your partner to share your night with them."

private const val SAFETY_NAME_MAX = 40
private const val SAFETY_REFRESH_MILLIS = 60_000L
private const val SAFETY_CLOCK_TICK_MILLIS = 30_000L
private const val SAFETY_NOTICE_MILLIS = 4_000L

internal object SafetyCheckInTags {
    const val PANEL = "safety-panel"
    const val NAME = "safety-name"
    const val AREA = "safety-area"
    const val SUBMIT = "safety-submit"
    const val LIVE = "safety-live"
    const val STATUS = "safety-status"
    const val IM_OK = "safety-im-ok"
    const val END = "safety-end"
    const val SHARE_VENUE = "safety-share-venue"

    fun preset(minutes: Int): String = "safety-preset-$minutes"
}
