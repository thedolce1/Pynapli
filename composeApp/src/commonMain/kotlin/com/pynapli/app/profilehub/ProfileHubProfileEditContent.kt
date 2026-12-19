package com.pynapli.app.profilehub

import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliLayout
import com.pynapli.app.design.PynapliPill
import com.pynapli.app.design.PynapliShape
import com.pynapli.app.design.PynapliTextField
import com.pynapli.app.design.handCursor
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.CalendarMonth
import com.pynapli.app.design.icons.filled.PhotoLibrary
import com.pynapli.app.grid.Boundary
import com.pynapli.app.grid.BoundaryStance
import com.pynapli.app.grid.Intent
import com.pynapli.app.grid.LifestyleGroup
import com.pynapli.app.grid.LifestyleTag
import com.pynapli.app.grid.LogisticsTag
import com.pynapli.app.media.BEING_REVIEWED_SHORT_LABEL
import com.pynapli.app.media.MediaAlbumCaps
import com.pynapli.app.media.MediaAlbumItemUi
import com.pynapli.shared.profile.ProfileTaxonomies
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

@Composable
internal fun ProfileEditContent(
    state: ProfileHubUiState,
    onBack: () -> Unit,
    onDisplayNameChanged: (String) -> Unit,
    onBirthdateChanged: (String) -> Unit,
    onBioChanged: (String) -> Unit,
    onNeighborhoodChanged: (String) -> Unit,
    onGenderChanged: (String) -> Unit,
    onOrientationChanged: (String) -> Unit,
    onOrientationDetailChanged: (String) -> Unit,
    onRelationshipContextChanged: (String) -> Unit,
    onDiscoveryStyleChanged: (String) -> Unit,
    onToggleLifestyleTag: (String) -> Unit,
    onExperienceLevelChanged: (String) -> Unit,
    onBoundaryStanceChanged: (item: String, stance: String) -> Unit,
    onToggleLogisticsTag: (String) -> Unit,
    onToggleIntent: (String) -> Unit,
    onSave: () -> Unit,
    onDismissError: () -> Unit,
    onManagePhotos: () -> Unit,
    profilePhotos: List<MediaAlbumItemUi>,
    modifier: Modifier = Modifier,
    // S2-4a "Looking for".
    onToggleLookingFor: (String) -> Unit = {},
    onLookingForAnyone: () -> Unit = {},
    // S2-4c: the locked gender's "Contact support" link.
    onContactSupport: () -> Unit = {},
) {
    val ageVerified = state.me?.profile?.ageVerified == true

    Column(
        modifier =
            modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background),
    ) {
        ProfileHubTopBar(
            title = "Edit profile",
            onBack = onBack,
            modifier = Modifier.padding(horizontal = 16.dp),
        )

        LazyColumn(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .weight(1f),
            contentPadding = PaddingValues(start = PynapliLayout.ScreenPadding, end = PynapliLayout.ScreenPadding, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            state.errorMessage?.let { message ->
                item {
                    ProfileHubMessageBand(
                        message = message,
                        isError = true,
                        onDismiss = onDismissError,
                    )
                }
            }

            item {
                ProfileHubSection("Photos") {
                    ProfilePhotosEditRow(
                        photos = profilePhotos,
                        onManagePhotos = onManagePhotos,
                    )
                }
            }

            item {
                ProfileHubSection("Basics") {
                    ProfileTextField(
                        value = state.draft.displayName,
                        onValueChange = onDisplayNameChanged,
                        label = "Display name",
                    )
                    BirthdateField(
                        value = state.draft.birthdate,
                        onValueChange = onBirthdateChanged,
                        locked = state.birthdateLocked,
                        errorMessage = state.birthdateError,
                    )
                    ProfileTextField(
                        value = state.draft.relationshipContext,
                        onValueChange = onRelationshipContextChanged,
                        label = "Relationship context",
                    )
                }
            }

            item {
                ProfileHubSection("About you") {
                    ProfileTextField(
                        value = state.draft.bio,
                        onValueChange = onBioChanged,
                        label = "Bio",
                        // Trimmed, like the limit: a long bio already stored shows in full and only an edit
                        // that is still over it turns the field red (the input itself is never cut).
                        supportingText =
                            "${state.draft.bio.trim().length} of ${ProfileTaxonomies.BIO_MAX_LENGTH}" +
                                if (state.bioNeedsShortening) ". $BIO_TOO_LONG_MESSAGE" else "",
                        isError = state.bioNeedsShortening,
                        singleLine = false,
                        minLines = 3,
                    )
                    ProfileTextField(
                        value = state.draft.neighborhood,
                        onValueChange = onNeighborhoodChanged,
                        label = "Neighborhood",
                        supportingText = "Shown on your profile (e.g. Mission). Optional.",
                    )
                }
            }

            item {
                // Required (S2-4c): one of the five, no unset; saving without one shows GENDER_REQUIRED_MESSAGE.
                // Setting it is free; changing it is allowed once in the app, then it is read-only.
                ProfileHubSection("Gender") {
                    if (state.genderLocked) {
                        KeyChipFlow(
                            options = ProfileTaxonomies.genderOptions.filter { it.key == state.savedGender },
                            selectedKey = state.savedGender,
                            onSelected = {},
                            enabled = false,
                        )
                        GenderNote(GENDER_LOCKED_NOTE)
                        TextButton(
                            onClick = onContactSupport,
                            modifier = Modifier.padding(horizontal = 4.dp).handCursor(),
                        ) {
                            Text("Contact support")
                        }
                    } else {
                        KeyChipFlow(
                            options = ProfileTaxonomies.genderOptions,
                            selectedKey = state.draft.gender,
                            onSelected = onGenderChanged,
                        )
                        if (state.savedGender.isNotEmpty()) GenderNote(GENDER_CHANGE_ONCE_NOTE)
                    }
                }
            }

            item {
                ProfileHubSection("Orientation") {
                    KeyChipFlow(
                        options = ProfileTaxonomies.orientationOptions,
                        selectedKey = state.draft.orientation,
                        onSelected = onOrientationChanged,
                    )
                    if (state.draft.orientation == ProfileTaxonomies.SELF_DESCRIBE) {
                        ProfileTextField(
                            value = state.draft.orientationDetail,
                            onValueChange = onOrientationDetailChanged,
                            label = "Describe your orientation",
                            supportingText = "Shown on your profile; not used by filters.",
                        )
                    }
                }
            }

            item {
                ProfileHubSection("Discovery style") {
                    discoveryStyleOptions.forEach { option ->
                        DiscoveryStyleRow(
                            label = option.label,
                            value = option.value,
                            selected = state.draft.discoveryStyle == option.value,
                            onSelected = onDiscoveryStyleChanged,
                        )
                    }
                }
            }

            item {
                // S2-4a: who you want to meet; Swipe's "Matches you" uses it both ways.
                ProfileHubSection(LOOKING_FOR_TITLE) {
                    MemberKindChips(
                        selected = state.draft.lookingFor,
                        onToggle = onToggleLookingFor,
                        onAnyone = onLookingForAnyone,
                        helper = LOOKING_FOR_HELPER,
                    )
                }
            }

            item {
                ProfileHubSection("Intents") {
                    TagChipFlow(
                        options = Intent.entries.map { it.serverValue to it.label },
                        selected = state.draft.intents,
                        onToggle = onToggleIntent,
                    )
                }
            }

            item {
                // Swinger-first, all optional: experience (one), swap, room, then broader terms.
                // Each linked partner sets their own on their own account.
                ProfileHubSection("Lifestyle") {
                    if (ageVerified) {
                        EditGroupLabel("Experience")
                        TagChipFlow(
                            options = LifestyleTag.inGroup(LifestyleGroup.Experience).map { it.serverValue to it.label },
                            selected = setOf(state.draft.experienceLevel),
                            onToggle = onExperienceLevelChanged,
                        )
                        listOf(LifestyleGroup.Swap, LifestyleGroup.Room, LifestyleGroup.Other).forEach { group ->
                            EditGroupLabel(group.label)
                            TagChipFlow(
                                options = LifestyleTag.inGroup(group).map { it.serverValue to it.label },
                                selected = state.draft.lifestyleTags,
                                onToggle = onToggleLifestyleTag,
                            )
                        }
                    } else {
                        // PROFILE_SETTINGS_SPEC: high-sensitivity lifestyle terms are
                        // age-gated; the server rejects them for unverified accounts.
                        Text(
                            text = "Verify your age to add lifestyle tags.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }
            }

            item {
                ProfileHubSection("Boundaries") {
                    Text(
                        text = "Optional. Let people know what to ask about first, or what isn't for you.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    )
                    val stances = BoundaryStance.parse(state.draft.boundaries)
                    Boundary.entries.forEach { boundary ->
                        EditGroupLabel(boundary.label)
                        TagChipFlow(
                            options = BoundaryStance.entries.map { it.serverValue to it.label },
                            selected = setOfNotNull(stances[boundary]?.serverValue),
                            onToggle = { stance -> onBoundaryStanceChanged(boundary.serverValue, stance) },
                        )
                    }
                }
            }

            item {
                ProfileHubSection("Logistics") {
                    TagChipFlow(
                        options = LogisticsTag.entries.map { it.serverValue to it.label },
                        selected = state.draft.logisticsTags,
                        onToggle = onToggleLogisticsTag,
                    )
                }
            }
        }

        ProfileHubSaveButton(
            label = "Save profile",
            isSaving = state.isSaving,
            onSave = onSave,
        )
    }
}

@Composable
private fun EditGroupLabel(text: String) {
    Text(
        text = text,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.labelLarge,
        modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 6.dp),
    )
}

@Composable
private fun GenderNote(text: String) {
    Text(
        text = text,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
    )
}

/** S2-4c gender lock copy. */
internal const val GENDER_CHANGE_ONCE_NOTE = "You can change this once. After that, contact support."
internal const val GENDER_LOCKED_NOTE = "Contact support to change your gender."

@Composable
private fun KeyChipFlow(
    options: List<ProfileTaxonomies.Option>,
    selectedKey: String,
    onSelected: (String) -> Unit,
    enabled: Boolean = true,
) {
    FlowRow(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        options.forEach { option ->
            PynapliPill(
                text = option.label,
                selected = option.key == selectedKey,
                onClick = if (enabled) ({ onSelected(option.key) }) else null,
            )
        }
    }
}

@Composable
private fun TagChipFlow(
    options: List<Pair<String, String>>,
    selected: Set<String>,
    onToggle: (String) -> Unit,
) {
    FlowRow(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        options.forEach { (value, label) ->
            PynapliPill(
                text = label,
                selected = value in selected,
                onClick = { onToggle(value) },
            )
        }
    }
}

/**
 * Birthdate field backed by a Material date picker rather than a free-text "YYYY-MM-DD" entry:
 * fewer mistakes, and a familiar calendar. Stores the ISO value the server expects; renders a
 * friendly label. The whole field is a tap target that opens the picker.
 *
 * SEC-1 review: [locked] (age verification confirmed the date) shows it read-only with no picker and a
 * "contact support" hint. [errorMessage] is the server's refusal of a change, shown under the field.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BirthdateField(
    value: String,
    onValueChange: (String) -> Unit,
    locked: Boolean = false,
    errorMessage: String? = null,
) {
    var showPicker by remember { mutableStateOf(false) }
    val parsed = remember(value) { value.takeIf { it.isNotBlank() }?.let { runCatching { LocalDate.parse(it) }.getOrNull() } }

    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 5.dp),
    ) {
        PynapliTextField(
            value = parsed?.let { formatBirthdate(it) } ?: "",
            onValueChange = {},
            // Read-only, not disabled: the date keeps the normal text colour. The overlay below takes
            // the taps and the keyboard focus, so the field itself never takes focus.
            readOnly = true,
            singleLine = true,
            label = "Birthdate",
            placeholder = "Select your birthdate",
            trailingIcon = if (locked) null else ({ Icon(Icons.Filled.CalendarMonth, contentDescription = null) }),
            supportingText = if (errorMessage == null && locked) "Contact support to change your birthdate" else null,
            errorText = errorMessage,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .focusProperties { canFocus = false }
                    // Screen readers get one stop: with an overlay it owns the name, the error and the action
                    // (a read-only field's own click is a no-op); a locked field is announced as not editable.
                    .then(if (locked) Modifier.semantics { disabled() } else Modifier.clearAndSetSemantics {}),
        )
        // A read-only field takes no click, so an overlay opens the picker for the whole field.
        // A locked (age-verified) birthdate has no overlay: nothing to pick.
        if (!locked) {
            Box(
                modifier =
                    Modifier
                        .matchParentSize()
                        .clip(PynapliShape.CardShape)
                        .handCursor()
                        .semantics {
                            contentDescription = "Birthdate, " + (parsed?.let { formatBirthdate(it) } ?: "not set")
                            if (errorMessage != null) error(errorMessage)
                        }.clickable(onClickLabel = "Choose birthdate", role = Role.Button) { showPicker = true },
            )
        }
    }

    if (showPicker && !locked) {
        val initialMillis = parsed?.atStartOfDayIn(TimeZone.UTC)?.toEpochMilliseconds()
        val pickerState = rememberDatePickerState(initialSelectedDateMillis = initialMillis)
        DatePickerDialog(
            onDismissRequest = { showPicker = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        pickerState.selectedDateMillis?.let { millis ->
                            val date = Instant.fromEpochMilliseconds(millis).toLocalDateTime(TimeZone.UTC).date
                            onValueChange(date.toString())
                        }
                        showPicker = false
                    },
                    modifier = Modifier.handCursor(),
                ) {
                    Text("OK")
                }
            },
            dismissButton = {
                TextButton(onClick = { showPicker = false }, modifier = Modifier.handCursor()) { Text("Cancel") }
            },
        ) {
            DatePicker(state = pickerState)
        }
    }
}

/**
 * Photos at the top of Edit profile so "your profile" is one flow. Shows the current profile
 * photos (Main first) and routes heavy editing — add, drag-to-reorder, set-as-main, delete — to
 * the album manager rather than duplicating it here.
 */
@Composable
private fun ProfilePhotosEditRow(
    photos: List<MediaAlbumItemUi>,
    onManagePhotos: () -> Unit,
) {
    val visible = photos.take(MediaAlbumCaps.PROFILE_PHOTO_CAP)
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (visible.isEmpty()) {
            Text(
                text = "Add photos so people can see you.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        } else {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                visible.forEachIndexed { index, item ->
                    PhotoThumbnail(item = item, isPrimary = index == 0)
                }
            }
            if (visible.any { it.isBeingReviewed }) {
                Text(
                    text = "Photos marked \"$BEING_REVIEWED_SHORT_LABEL\" are only visible to you until they're approved.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        TextButton(
            onClick = onManagePhotos,
            contentPadding = PaddingValues(0.dp),
            modifier = Modifier.handCursor(),
        ) {
            Icon(
                imageVector = Icons.Filled.PhotoLibrary,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(if (visible.isEmpty()) "Add photos" else "Manage photos")
        }
    }
}

@Composable
private fun PhotoThumbnail(
    item: MediaAlbumItemUi,
    isPrimary: Boolean,
) {
    Box(
        modifier =
            Modifier
                .size(64.dp)
                .clip(PynapliShape.CardShape)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .border(1.dp, MaterialTheme.colorScheme.outline, PynapliShape.CardShape),
    ) {
        if (item.isOwnerVisibleImage) {
            AsyncImage(
                model = item.mediaUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (isPrimary) {
            Text(
                text = "Main",
                color = MaterialTheme.colorScheme.onPrimary,
                style = MaterialTheme.typography.labelSmall,
                modifier =
                    Modifier
                        .align(Alignment.TopStart)
                        .padding(3.dp)
                        .clip(PynapliShape.PillShape)
                        .background(MaterialTheme.colorScheme.primary)
                        .padding(horizontal = 6.dp, vertical = 1.dp),
            )
        }
        if (item.isBeingReviewed) {
            Text(
                text = BEING_REVIEWED_SHORT_LABEL,
                color = PynapliColors.OnPhotoPrimary,
                style = MaterialTheme.typography.labelSmall,
                textAlign = TextAlign.Center,
                maxLines = 2,
                modifier =
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .background(PynapliColors.OnPhotoBadgeFill)
                        .padding(horizontal = 2.dp, vertical = 1.dp),
            )
        }
    }
}

private val MONTH_ABBREVIATIONS =
    listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

private fun formatBirthdate(date: LocalDate): String = "${MONTH_ABBREVIATIONS[date.month.ordinal]} ${date.day}, ${date.year}"
