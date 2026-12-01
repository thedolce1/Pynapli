package com.pynapli.app.tonight

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliBottomSheet
import com.pynapli.app.design.PynapliButton
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliPill
import com.pynapli.app.design.PynapliSectionTitle
import com.pynapli.app.design.PynapliShape
import com.pynapli.app.design.PynapliSheetColumn
import com.pynapli.app.design.PynapliSheetTitle
import com.pynapli.app.design.handCursor
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.MoreVert
import com.pynapli.app.design.pynapliIconButtonSize
import com.pynapli.app.design.wideChipHeight
import com.pynapli.app.security.SecureWhileShown
import com.pynapli.shared.distance.formatDistanceForUnit
import com.pynapli.shared.network.dto.TonightVenueKinds
import com.pynapli.shared.settings.AppSettings
import kotlinx.coroutines.launch

/**
 * Tonight T4c venue picker (PLAYING_TONIGHT_SPEC "Venue check-in (T4)"): the active venues near the
 * viewer's own cell, a local filter over them (no server search), the anonymous crowd where there is
 * one, "Report closed" per venue, "Suggest a venue", and the OpenStreetMap licence line. Picking a
 * venue hands it to [onPick] (the confirmation sheet); nothing is sent until the member confirms.
 * Screen-protected while shown ([SecureWhileShown]).
 */
@Composable
fun VenuePickerSheet(
    venueState: TonightVenueState,
    distanceUnit: String,
    onDismiss: () -> Unit,
    onPick: (TonightVenueUi) -> Unit,
    onReportClosed: (String) -> Unit,
    onSearchCities: (String) -> Unit,
    // True when the suggestion was received; the sheet then goes back to the list with the thanks.
    onSuggest: suspend (VenueSuggestionDraft) -> Boolean,
    onDismissMessage: () -> Unit,
) {
    SecureWhileShown()
    val scope = rememberCoroutineScope()
    PynapliBottomSheet(
        onDismiss = onDismiss,
        modifier = Modifier.testTag(VenueSheetTags.PICKER),
    ) {
        var suggesting by remember { mutableStateOf(false) }
        if (suggesting) {
            VenueSuggestBody(
                venueState = venueState,
                onSearchCities = onSearchCities,
                onSubmit = { draft ->
                    scope.launch { if (onSuggest(draft)) suggesting = false }
                },
                onBack = {
                    onDismissMessage()
                    suggesting = false
                },
                onDismissMessage = onDismissMessage,
            )
        } else {
            VenuePickerBody(
                venueState = venueState,
                distanceUnit = distanceUnit,
                onPick = onPick,
                onReportClosed = onReportClosed,
                onOpenSuggest = {
                    onDismissMessage()
                    suggesting = true
                },
                onDismissMessage = onDismissMessage,
            )
        }
    }
}

@Composable
internal fun VenuePickerBody(
    venueState: TonightVenueState,
    distanceUnit: String = AppSettings.UNIT_METRIC,
    onPick: (TonightVenueUi) -> Unit,
    onReportClosed: (String) -> Unit,
    onOpenSuggest: () -> Unit,
    onDismissMessage: () -> Unit = {},
) {
    var filter by remember { mutableStateOf("") }
    val query = filter.trim()
    val listed =
        if (query.isEmpty()) {
            venueState.venues
        } else {
            venueState.venues.filter { venue ->
                venue.name.contains(query, ignoreCase = true) || venue.cityName?.contains(query, ignoreCase = true) == true
            }
        }

    PynapliSheetColumn {
        PynapliSheetTitle(text = "Check in at a venue")
        Text(
            "Only verified members checked in at the same venue can see you there.",
            color = PynapliColors.TextSecondary,
            style = MaterialTheme.typography.bodySmall,
        )

        venueState.message?.let { message -> VenueMessage(message, onDismissMessage) }

        if (venueState.venues.size > 1) {
            OutlinedTextField(
                value = filter,
                onValueChange = { filter = it.take(VENUE_FILTER_MAX) },
                label = { Text("Filter venues") },
                singleLine = true,
                // Club names never go into the keyboard's learned suggestions.
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth().testTag(VenueSheetTags.FILTER),
            )
        }

        when {
            venueState.venuesLoading && venueState.venues.isEmpty() ->
                Box(modifier = Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(22.dp))
                }
            venueState.venuesLoaded && venueState.venues.isEmpty() ->
                Text(
                    "No listed venues near you yet. Know one? Suggest it below.",
                    color = PynapliColors.TextTertiary,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.testTag(VenueSheetTags.EMPTY),
                )
            listed.isEmpty() ->
                Text("No venue matches that.", color = PynapliColors.TextTertiary, style = MaterialTheme.typography.bodySmall)
            else ->
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    listed.forEach { venue ->
                        VenueRow(
                            venue = venue,
                            distanceUnit = distanceUnit,
                            reported = venue.venueId in venueState.reportedClosed,
                            onPick = { onPick(venue) },
                            onReportClosed = { onReportClosed(venue.venueId) },
                        )
                    }
                }
        }

        TextButton(
            onClick = onOpenSuggest,
            modifier = Modifier.testTag(VenueSheetTags.SUGGEST_LINK).handCursor(),
        ) { Text("Suggest a venue") }

        venueState.attribution?.let { attribution ->
            Text(
                attribution,
                color = PynapliColors.TextTertiary,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.testTag(VenueSheetTags.ATTRIBUTION),
            )
        }
    }
}

@Composable
private fun VenueRow(
    venue: TonightVenueUi,
    distanceUnit: String,
    reported: Boolean,
    onPick: () -> Unit,
    onReportClosed: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(PynapliShape.CardShape)
                .background(PynapliColors.SurfaceRaised)
                .border(1.dp, PynapliColors.Border, PynapliShape.CardShape)
                .handCursor()
                .clickable(onClick = onPick)
                .testTag(VenueSheetTags.venue(venue.venueId))
                .padding(start = 12.dp, top = 10.dp, bottom = 10.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                venue.name,
                color = PynapliColors.TextPrimary,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val details =
                listOfNotNull(
                    tonightVenueKindLabel(venue.kind),
                    venue.cityName,
                    formatDistanceForUnit(venue.distanceBucketMeters, venue.distanceLabel, distanceUnit),
                ).joinToString(" · ")
            Text(details, color = PynapliColors.TextTertiary, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        venue.crowd?.let { crowd ->
            Text(
                tonightVenueCrowdLabel(crowd),
                color = PynapliColors.Accent,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                modifier =
                    Modifier
                        .clip(PynapliShape.PillShape)
                        .background(PynapliColors.Accent.copy(alpha = 0.12f))
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                        .testTag(VenueSheetTags.crowd(venue.venueId)),
            )
        }
        Box {
            IconButton(
                onClick = { menuOpen = true },
                modifier = Modifier.size(pynapliIconButtonSize(36.dp)).testTag(VenueSheetTags.menu(venue.venueId)).handCursor(),
            ) {
                Icon(Icons.Filled.MoreVert, contentDescription = "More for ${venue.name}", tint = PynapliColors.TextSecondary, modifier = Modifier.size(18.dp))
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                DropdownMenuItem(
                    text = { Text(if (reported) "Reported closed" else "Report closed") },
                    enabled = !reported,
                    onClick = {
                        menuOpen = false
                        onReportClosed()
                    },
                    modifier = Modifier.testTag(VenueSheetTags.reportClosed(venue.venueId)).handCursor(enabled = !reported),
                )
            }
        }
    }
}

/** What "Suggest a venue" sends: the city is a place-search id, never coordinates. */
data class VenueSuggestionDraft(
    val name: String,
    val cityPlaceId: String,
    val kind: String,
    val website: String?,
    val note: String?,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun VenueSuggestBody(
    venueState: TonightVenueState,
    onSearchCities: (String) -> Unit,
    onSubmit: (VenueSuggestionDraft) -> Unit,
    onBack: () -> Unit,
    onDismissMessage: () -> Unit = {},
) {
    var name by remember { mutableStateOf("") }
    var cityQuery by remember { mutableStateOf("") }
    var city by remember { mutableStateOf<TonightPlaceOptionUi?>(null) }
    var kind by remember { mutableStateOf<String?>(null) }
    var website by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    val canSend = name.trim().length >= SUGGEST_NAME_MIN && city != null && kind != null && !venueState.isSubmitting

    PynapliSheetColumn {
        PynapliSheetTitle(text = "Suggest a venue")
        Text(
            SUGGEST_PUBLIC_ONLY_COPY,
            color = PynapliColors.TextSecondary,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag(VenueSheetTags.SUGGEST_COPY),
        )

        venueState.message?.let { message -> VenueMessage(message, onDismissMessage) }

        OutlinedTextField(
            value = name,
            onValueChange = { name = it.take(SUGGEST_NAME_MAX) },
            label = { Text("Venue name") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
            modifier = Modifier.fillMaxWidth().testTag(VenueSheetTags.SUGGEST_NAME),
        )

        PynapliSectionTitle("City")
        val chosen = city
        if (chosen != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    listOfNotNull(chosen.primaryText, chosen.secondaryText).joinToString(", "),
                    color = PynapliColors.TextPrimary,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { city = null }, modifier = Modifier.handCursor()) { Text("Change") }
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = cityQuery,
                    onValueChange = { cityQuery = it.take(SUGGEST_CITY_QUERY_MAX) },
                    label = { Text("Search for the city") },
                    singleLine = true,
                    modifier = Modifier.weight(1f).testTag(VenueSheetTags.SUGGEST_CITY),
                )
                TextButton(
                    onClick = { onSearchCities(cityQuery) },
                    enabled = cityQuery.trim().length >= 2,
                    modifier = Modifier.testTag(VenueSheetTags.SUGGEST_CITY_SEARCH).handCursor(enabled = cityQuery.trim().length >= 2),
                ) { Text("Search") }
            }
            if (venueState.placeSearching) {
                CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
            }
            venueState.placeOptions.forEach { option ->
                Text(
                    listOfNotNull(option.primaryText, option.secondaryText).joinToString(", "),
                    color = PynapliColors.TextPrimary,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clip(PynapliShape.CardShape)
                            .handCursor()
                            .clickable { city = option }
                            .padding(vertical = 8.dp, horizontal = 4.dp),
                )
            }
            if (venueState.placeOptions.isNotEmpty()) {
                venueState.placeAttribution?.let { Text(it, color = PynapliColors.TextTertiary, style = MaterialTheme.typography.labelSmall) }
            }
        }

        PynapliSectionTitle("Kind")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // Never a plain nightclub (founder 2026-11-30); the server refuses it too.
            TonightVenueKinds.MEMBER_SUGGESTIBLE.forEach { option ->
                PynapliPill(
                    text = tonightVenueKindLabel(option),
                    selected = kind == option,
                    onClick = { kind = option },
                    modifier = Modifier.wideChipHeight().testTag(VenueSheetTags.suggestKind(option)),
                )
            }
        }

        OutlinedTextField(
            value = website,
            onValueChange = { website = it.take(SUGGEST_WEBSITE_MAX) },
            label = { Text("Website (optional)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag(VenueSheetTags.SUGGEST_WEBSITE),
        )
        OutlinedTextField(
            value = note,
            onValueChange = { note = it.take(SUGGEST_NOTE_MAX) },
            label = { Text("Note for our team (optional)") },
            supportingText = { Text("${note.length}/$SUGGEST_NOTE_MAX") },
            modifier = Modifier.fillMaxWidth().testTag(VenueSheetTags.SUGGEST_NOTE),
        )

        PynapliButton(
            text = if (venueState.isSubmitting) "Sending…" else "Send suggestion",
            onClick = {
                val place = city
                val chosenKind = kind
                if (canSend && place != null && chosenKind != null) {
                    onSubmit(
                        VenueSuggestionDraft(
                            name = name,
                            cityPlaceId = place.placeId,
                            kind = chosenKind,
                            website = website,
                            note = note,
                        ),
                    )
                }
            },
            modifier = Modifier.fillMaxWidth().testTag(VenueSheetTags.SUGGEST_SUBMIT),
        )
        TextButton(onClick = onBack, modifier = Modifier.testTag(VenueSheetTags.SUGGEST_BACK).handCursor()) { Text("Back to venues") }
    }
}

@Composable
internal fun VenueMessage(
    message: String,
    onDismiss: () -> Unit,
) {
    Text(
        message,
        color = PynapliColors.TextPrimary,
        style = MaterialTheme.typography.bodySmall,
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(PynapliShape.CardShape)
                .background(PynapliColors.SurfaceRaised)
                .border(1.dp, PynapliColors.Border, PynapliShape.CardShape)
                .handCursor()
                .clickable(onClick = onDismiss)
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .testTag(VenueSheetTags.MESSAGE),
    )
}

/** Public, non-explicit names for venue kinds (never the OSM tag). */
internal fun tonightVenueKindLabel(kind: String): String =
    when (kind) {
        TonightVenueKinds.SWINGER_CLUB -> "Lifestyle club"
        TonightVenueKinds.LIFESTYLE_BAR -> "Lifestyle bar"
        TonightVenueKinds.SAUNA_CLUB -> "Sauna club"
        TonightVenueKinds.NIGHTCLUB -> "Nightclub"
        TonightVenueKinds.PARTY_VENUE -> "Party venue"
        else -> "Venue"
    }

/** The anonymous crowd bucket as shown: "3+ here". */
internal fun tonightVenueCrowdLabel(crowd: String): String = "$crowd here"

internal const val SUGGEST_PUBLIC_ONLY_COPY = "Public venues only. Private homes and house parties can't be added."

private const val VENUE_FILTER_MAX = 60
private const val SUGGEST_NAME_MIN = 2
private const val SUGGEST_NAME_MAX = 80
private const val SUGGEST_CITY_QUERY_MAX = 80
private const val SUGGEST_WEBSITE_MAX = 200
private const val SUGGEST_NOTE_MAX = 200

internal object VenueSheetTags {
    const val PICKER = "tonight-venue-picker"
    const val FILTER = "tonight-venue-filter"
    const val EMPTY = "tonight-venue-empty"
    const val ATTRIBUTION = "tonight-venue-attribution"
    const val MESSAGE = "tonight-venue-message"
    const val SUGGEST_LINK = "tonight-venue-suggest-link"
    const val SUGGEST_COPY = "tonight-venue-suggest-copy"
    const val SUGGEST_NAME = "tonight-venue-suggest-name"
    const val SUGGEST_CITY = "tonight-venue-suggest-city"
    const val SUGGEST_CITY_SEARCH = "tonight-venue-suggest-city-search"
    const val SUGGEST_WEBSITE = "tonight-venue-suggest-website"
    const val SUGGEST_NOTE = "tonight-venue-suggest-note"
    const val SUGGEST_SUBMIT = "tonight-venue-suggest-submit"
    const val SUGGEST_BACK = "tonight-venue-suggest-back"
    const val CONFIRM = "tonight-checkin-confirm"
    const val CONFIRM_SUBMIT = "tonight-checkin-confirm-submit"
    const val CONFIRM_TOGETHER = "tonight-checkin-confirm-together"
    const val CONFIRM_CITY_PRECISION = "tonight-checkin-confirm-city"
    const val CONFIRM_VERIFY = "tonight-checkin-confirm-verify"
    const val HERE = "tonight-venue-here"
    const val HERE_EMPTY = "tonight-venue-here-empty"
    const val HERE_LIST = "tonight-venue-here-list"
    const val HERE_NOT_YET = "tonight-venue-here-not-yet"
    const val HERE_CHECK_OUT = "tonight-venue-here-check-out"
    const val HERE_APPROVE = "tonight-venue-here-approve"
    const val HERE_DECLINE = "tonight-venue-here-decline"
    const val HERE_REFRESH = "tonight-venue-here-refresh"
    const val ENTRY = "tonight-checkin-entry"
    const val BAR = "tonight-checkin-bar"
    const val BAR_CHECK_OUT = "tonight-checkin-bar-check-out"
    const val BAR_APPROVE = "tonight-checkin-bar-approve"
    const val BAR_DECLINE = "tonight-checkin-bar-decline"

    fun venue(id: String): String = "tonight-venue-$id"

    fun crowd(id: String): String = "tonight-venue-crowd-$id"

    fun menu(id: String): String = "tonight-venue-menu-$id"

    fun reportClosed(id: String): String = "tonight-venue-report-closed-$id"

    fun suggestKind(kind: String): String = "tonight-venue-suggest-kind-$kind"

    fun delay(value: String): String = "tonight-checkin-delay-$value"
}
