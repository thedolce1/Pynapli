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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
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
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliButton
import com.pynapli.app.design.PynapliButtonSize
import com.pynapli.app.design.PynapliButtonStyle
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliPill
import com.pynapli.app.design.PynapliSectionTitle
import com.pynapli.app.design.PynapliShape
import com.pynapli.app.design.handCursor
import com.pynapli.shared.network.dto.SafetyMessageKeys
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * "Share my night" (TRUST_AND_SAFETY_SPEC "Safety check-in"): the form when nothing is shared, the
 * live check-in card ("I'm OK", contacts, end) when a night is shared, and any night a linked partner
 * shared with the viewer. One composable for the Playing Tonight safety sheet and the Safety center,
 * on every client. Plain Column (no lazy list) so it can sit inside either.
 */
@Composable
fun SafetyCheckInPanel(
    stateHolder: SafetyCheckInStateHolder,
    modifier: Modifier = Modifier,
    tonightSessionId: String? = null,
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

        val share = state.share
        if (share == null) {
            ShareMyNightForm(
                isSubmitting = state.isMutating,
                contactsAvailable = state.contactsAvailable,
                contactsBlockedReason =
                    when {
                        state.contactsSuspended -> "Email contacts are paused on your account after reports. You can still share with your linked partner."
                        !state.photoVerified -> "Verify your profile photo to add email contacts. It stops anyone using a made-up name in someone's inbox."
                        else -> null
                    },
                onSubmit = { draft -> scope.launch { stateHolder.start(draft.copy(tonightSessionId = tonightSessionId)) } },
            )
        } else {
            LiveNightCard(
                share = share,
                isMutating = state.isMutating,
                onImOk = { next -> scope.launch { stateHolder.imOk(next) } },
                onEndNight = { scope.launch { stateHolder.endNight() } },
                onRemoveContact = { id -> scope.launch { stateHolder.removeContact(id) } },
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
    contactsAvailable: Boolean,
    contactsBlockedReason: String?,
    onSubmit: (SafetyShareDraft) -> Unit,
) {
    var nickname by remember { mutableStateOf("") }
    val contactsAllowed = contactsAvailable && contactsBlockedReason == null
    var minutes by remember { mutableStateOf(60) }
    var withPartner by remember { mutableStateOf(true) }
    var shareArea by remember { mutableStateOf(false) }
    var messageKey by remember { mutableStateOf(SafetyMessageKeys.CHECK_ON_ME) }
    val contacts = remember { mutableStateListOf<SafetyContactDraft>() }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Share my night", color = PynapliColors.TextPrimary, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(
            "Set a check-in time. If you don't tap \"I'm OK\" by then (plus 10 minutes), the people you choose are told, calmly, " +
                "with the message you pick. Nobody sees where you are unless you turn on your area below.",
            color = PynapliColors.TextSecondary,
            style = MaterialTheme.typography.bodySmall,
        )

        Text(
            "Contacts see your profile name, so they know it's really you.",
            color = PynapliColors.TextTertiary,
            style = MaterialTheme.typography.labelSmall,
        )

        PynapliSectionTitle("Check in every")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SafetyCheckInStateHolder.CHECK_IN_PRESETS.forEach { preset ->
                PynapliPill(
                    text = presetLabel(preset),
                    selected = minutes == preset,
                    onClick = { minutes = preset },
                    modifier = Modifier.testTag(SafetyCheckInTags.preset(preset)),
                )
            }
        }

        OutlinedTextField(
            value = nickname,
            onValueChange = { if (it.length <= SAFETY_NAME_MAX) nickname = it },
            label = { Text("Nickname for your partner (optional)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag(SafetyCheckInTags.NAME),
        )

        SafetySwitchRow(
            title = "My linked partner",
            subtitle = "They get a notification now, and if you miss a check-in.",
            checked = withPartner,
            onCheckedChange = { withPartner = it },
            tag = SafetyCheckInTags.PARTNER,
        )

        PynapliSectionTitle("Trusted contacts (up to 3)")
        if (contactsAvailable && contactsBlockedReason != null) {
            Text(contactsBlockedReason, color = PynapliColors.Warning, style = MaterialTheme.typography.labelSmall)
        } else if (contactsAvailable) {
            Text(
                "They get an email with a private link to your check-in status. They don't need Pynapli. You confirm them each night.",
                color = PynapliColors.TextTertiary,
                style = MaterialTheme.typography.labelSmall,
            )
            contacts.forEachIndexed { index, contact ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    OutlinedTextField(
                        value = contact.email,
                        onValueChange = { contacts[index] = contact.copy(email = it.take(SAFETY_EMAIL_MAX)) },
                        label = { Text("Email") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                        modifier = Modifier.fillMaxWidth().testTag(SafetyCheckInTags.contactEmail(index)),
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = contact.nickname,
                            onValueChange = { contacts[index] = contact.copy(nickname = it.take(SAFETY_NAME_MAX)) },
                            label = { Text("Name (only you see it)") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = { contacts.removeAt(index) },
                            modifier = Modifier.handCursor(),
                        ) { Text("Remove") }
                    }
                }
            }
            if (contacts.size < SafetyCheckInStateHolder.MAX_CONTACTS) {
                PynapliButton(
                    text = "Add a contact",
                    onClick = { contacts.add(SafetyContactDraft(email = "")) },
                    modifier = Modifier.testTag(SafetyCheckInTags.ADD_CONTACT),
                    style = PynapliButtonStyle.Secondary,
                    size = PynapliButtonSize.Compact,
                )
            }
        } else {
            Text(
                "Email contacts aren't available yet. You can share with your linked partner.",
                color = PynapliColors.TextTertiary,
                style = MaterialTheme.typography.labelSmall,
            )
        }

        PynapliSectionTitle("If I miss a check-in, tell them")
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SAFETY_MESSAGES.forEach { (key, label) ->
                PynapliPill(
                    text = label,
                    selected = messageKey == key,
                    onClick = { messageKey = key },
                    modifier = Modifier.testTag(SafetyCheckInTags.message(key)),
                )
            }
        }

        SafetySwitchRow(
            title = "Share my area (about 2 km)",
            subtitle = "Tonight only. Contacts see a rough area on their status page, never your exact spot.",
            checked = shareArea,
            onCheckedChange = { shareArea = it },
            tag = SafetyCheckInTags.AREA,
        )

        PynapliButton(
            text = if (isSubmitting) "Sharing…" else "Share my night",
            onClick = {
                if (!isSubmitting) {
                    onSubmit(
                        SafetyShareDraft(
                            nickname = nickname,
                            checkInMinutes = minutes,
                            shareWithPartner = withPartner,
                            contacts = if (contactsAllowed) contacts.toList() else emptyList(),
                            shareArea = shareArea,
                            messageKey = messageKey,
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
    onRemoveContact: (String) -> Unit,
) {
    var nextMinutes by remember(share.id) { mutableStateOf<Int?>(null) }
    val now by produceState(initialValue = nowMillis()) {
        while (true) {
            delay(SAFETY_CLOCK_TICK_MILLIS)
            value = nowMillis()
        }
    }
    val (statusLabel, statusColor) = statusPresentation(share.status)
    val who =
        buildList {
            if (share.partnerIncluded) add("your partner")
            val activeContacts = share.contacts.count { it.state == "active" }
            if (activeContacts > 0) add(if (activeContacts == 1) "your contact" else "your $activeContacts contacts")
        }.joinToString(" and ").ifEmpty { "nobody (no one is set to be told)" }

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
            Text("Sharing as ${share.displayName}", color = PynapliColors.TextSecondary, style = MaterialTheme.typography.bodySmall)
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
                if (!share.alertCovered) {
                    "Your night ends soon, so this last check-in won't alert anyone if you miss it. End your night and start a new one if you need more time."
                } else if (share.status == SafetyStatusUi.Overdue) {
                    "We've let $who know. Tap \"I'm OK\" and we'll tell them you're fine."
                } else {
                    "If you haven't checked in by ${clockLabel(alertAt)}, we'll let $who know."
                }
            Text(line, color = PynapliColors.TextSecondary, style = MaterialTheme.typography.bodySmall)
        }

        PynapliButton(
            text = if (isMutating) "Checking in…" else "I'm OK",
            onClick = { if (!isMutating) onImOk(nextMinutes) },
            modifier = Modifier.fillMaxWidth().testTag(SafetyCheckInTags.IM_OK),
        )
        Text("Next check-in after this one", color = PynapliColors.TextTertiary, style = MaterialTheme.typography.labelSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PynapliPill(text = "Same", selected = nextMinutes == null, onClick = { nextMinutes = null })
            SafetyCheckInStateHolder.CHECK_IN_PRESETS.forEach { preset ->
                PynapliPill(text = presetLabel(preset), selected = nextMinutes == preset, onClick = { nextMinutes = preset })
            }
        }

        if (share.contacts.isNotEmpty()) {
            PynapliSectionTitle("Contacts tonight")
            share.contacts.forEach { contact ->
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(contact.label, color = PynapliColors.TextPrimary, style = MaterialTheme.typography.bodyMedium)
                        Text(contactStateLabel(contact.state), color = PynapliColors.TextTertiary, style = MaterialTheme.typography.labelSmall)
                    }
                    if (contact.state == "active") {
                        TextButton(
                            onClick = { onRemoveContact(contact.id) },
                            enabled = !isMutating,
                            modifier = Modifier.handCursor(enabled = !isMutating),
                        ) { Text("Stop sharing") }
                    }
                }
            }
        }
        if (share.shareWithPartner && !share.partnerIncluded) {
            Text("You're no longer linked with a partner, so no partner will be told.", color = PynapliColors.Warning, style = MaterialTheme.typography.labelSmall)
        }

        PynapliButton(
            text = "End my night",
            onClick = { if (!isMutating) onEndNight() },
            modifier = Modifier.fillMaxWidth().testTag(SafetyCheckInTags.END),
            style = PynapliButtonStyle.Secondary,
        )
        Text(
            "Ending stops the timer and turns every link off. Nights end on their own after 12 hours.",
            color = PynapliColors.TextTertiary,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

@Composable
private fun WatchedNightRow(night: WatchedNightUi) {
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
private fun SafetySwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    tag: String,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = PynapliColors.TextPrimary, style = MaterialTheme.typography.bodyMedium)
            Text(subtitle, color = PynapliColors.TextTertiary, style = MaterialTheme.typography.labelSmall)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange, modifier = Modifier.testTag(tag).handCursor())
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

private fun contactStateLabel(state: String): String =
    when (state) {
        "revoked" -> "Stopped by you"
        "unsubscribed" -> "Asked not to get these emails"
        else -> "Has your link"
    }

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

private val SAFETY_MESSAGES: List<Pair<String, String>> =
    listOf(
        SafetyMessageKeys.CHECK_ON_ME to "Please call or message me",
        SafetyMessageKeys.CALL_ME to "Please try calling me",
        SafetyMessageKeys.CALL_ME_THEN_HELP to "Call me, and get help if you can't reach me",
    )

private const val SAFETY_NAME_MAX = 40
private const val SAFETY_EMAIL_MAX = 254
private const val SAFETY_REFRESH_MILLIS = 60_000L
private const val SAFETY_CLOCK_TICK_MILLIS = 30_000L
private const val SAFETY_NOTICE_MILLIS = 4_000L

internal object SafetyCheckInTags {
    const val PANEL = "safety-panel"
    const val NAME = "safety-name"
    const val PARTNER = "safety-partner"
    const val AREA = "safety-area"
    const val ADD_CONTACT = "safety-add-contact"
    const val SUBMIT = "safety-submit"
    const val LIVE = "safety-live"
    const val STATUS = "safety-status"
    const val IM_OK = "safety-im-ok"
    const val END = "safety-end"

    fun preset(minutes: Int): String = "safety-preset-$minutes"

    fun message(key: String): String = "safety-message-$key"

    fun contactEmail(index: Int): String = "safety-contact-email-$index"
}
